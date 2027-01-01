package me.rerere.rikkihub.data.distill

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.GenerationTrace
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.datastore.SettingsStore

/**
 * Pre-resolved outbound target & message payload for a [ForgeRequest], allowing
 * [DistillSessionService] to acquire global permits once before transitioning a step to
 * `RUNNING` and executing without nested semaphore re-acquisition or transport drift.
 */
internal data class PreparedForgeTarget(
    val target: DistillResolvedTarget,
    val assembled: DistillGeneration.MessageInput,
) {
    val isCli: Boolean get() = target.transport == DistillTransportMode.AGY_STREAM
}

/**
 * Single-layer concurrency pool enforcing global Forge outbound limits
 * (total API permits and nested CLI sub-permits) without re-entrant locking.
 */
internal class ForgePermitPool(
    maxApiConcurrency: Int = MAX_API_CONCURRENCY,
    maxCliConcurrency: Int = MAX_CLI_CONCURRENCY,
) {
    private val apiPermits = Semaphore(maxApiConcurrency)
    private val cliPermits = Semaphore(maxCliConcurrency)

    suspend fun <T> withGlobalPermit(isCli: Boolean, block: suspend () -> T): T =
        if (isCli) {
            apiPermits.withPermit {
                cliPermits.withPermit { block() }
            }
        } else {
            apiPermits.withPermit { block() }
        }

    companion object {
        const val MAX_API_CONCURRENCY = 4
        const val MAX_CLI_CONCURRENCY = 2
    }
}

/**
 * Executes a single frozen [ForgeRequest] under global Forge concurrency limits
 * (at most 4 concurrent API requests total, at most 2 concurrent AGY CLI requests).
 *
 * Each outbound call uses an isolated [GenerationTrace] with `withoutPings = true` and
 * `sendOnce = true`, and delegates provider wrapping / usage accounting to [DistillGeneration]
 * so `usage_record` is written at most once per attempt.
 */
internal class ForgeExecutor(
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder?,
    private val settingsStore: SettingsStore,
    private val inputs: DistillTrialInputs,
    private val permitPool: ForgePermitPool = sharedPermitPool,
) {
    fun resolveTarget(
        request: ForgeRequest,
        nonStream: Boolean = false,
    ): PreparedForgeTarget {
        val conditions = request.conditions ?: throw ForgeFailure(DistillErrorCodes.MODEL_UNAVAILABLE, 400)
        val resolved = try {
            inputs.resolve(settingsStore.settingsFlow.value, conditions)
        } catch (e: TrialFailure) {
            throw e.toForgeFailure()
        }
        val target = (if (nonStream && resolved.transport == DistillTransportMode.API_STREAM) {
            resolved.copy(
                transport = DistillTransportMode.API_NON_STREAM,
                selectionSnapshot = resolved.selectionSnapshot.copy(streamOverride = false),
            )
        } else {
            resolved
        }).independentRequest()

        val assembled = toMessageInput(request)
        return PreparedForgeTarget(target = target, assembled = assembled)
    }

    suspend fun <T> withGlobalPermit(isCli: Boolean, block: suspend () -> T): T =
        permitPool.withGlobalPermit(isCli, block)

    /**
     * Executes an already-resolved [PreparedForgeTarget] WITHOUT acquiring any permit.
     * Callers MUST hold a single outer permit from [withGlobalPermit].
     */
    suspend fun executePrepared(
        prepared: PreparedForgeTarget,
        capture: DistillAttemptCapture,
    ): DistillGenerationOutcome {
        currentCoroutineContext().ensureActive()
        val existingTrace = currentCoroutineContext()[GenerationTrace]
        val trace = if (existingTrace?.sendOnce == true) {
            existingTrace
        } else {
            GenerationTrace(
                withoutPings = existingTrace?.withoutPings ?: true,
                sendOnce = true,
            )
        }
        return withContext(trace) {
            DistillGeneration.executeMessages(
                target = prepared.target,
                assembled = prepared.assembled,
                providerManager = providerManager,
                usageRecorder = usageRecorder,
                capture = capture,
            )
        }
    }

    suspend fun execute(
        request: ForgeRequest,
        capture: DistillAttemptCapture,
        nonStream: Boolean = false,
    ): DistillGenerationOutcome {
        currentCoroutineContext().ensureActive()
        val prepared = resolveTarget(request, nonStream = nonStream)
        return withGlobalPermit(prepared.isCli) {
            executePrepared(prepared, capture)
        }
    }

    private fun toMessageInput(request: ForgeRequest): DistillGeneration.MessageInput {
        if (request.messages.isNotEmpty()) {
            val syntheticFlags = request.question?.messages?.takeIf { it.size == request.messages.size }
            val uiMessages = request.messages.mapIndexed { index, msg ->
                val role = when (msg.role.trim().lowercase()) {
                    "system" -> MessageRole.SYSTEM
                    "user" -> MessageRole.USER
                    "assistant" -> MessageRole.ASSISTANT
                    else -> throw ForgeFailure("forge_invalid_message_role", 400)
                }
                val ui = when (role) {
                    MessageRole.SYSTEM -> UIMessage.system(msg.text)
                    MessageRole.USER -> UIMessage.user(msg.text)
                    MessageRole.ASSISTANT -> UIMessage.assistant(msg.text)
                    MessageRole.TOOL -> throw ForgeFailure("forge_invalid_message_role", 400)
                }
                val isSynthetic = syntheticFlags?.get(index)?.synthetic ?: (role == MessageRole.SYSTEM)
                ui.copy(isSynthetic = isSynthetic)
            }
            val sourceMessage = uiMessages.lastOrNull { it.role == MessageRole.USER && !it.isSynthetic }
                ?: uiMessages.lastOrNull { it.role == MessageRole.USER }
                ?: throw ForgeFailure("forge_empty_request", 400)
            return DistillGeneration.MessageInput(
                messages = uiMessages,
                sourceMessageId = sourceMessage.id,
                sourceText = sourceMessage.toRawText(),
            )
        }

        if (request.user.isBlank()) {
            throw ForgeFailure("forge_empty_request", 400)
        }
        val userMessage = UIMessage.user(request.user)
        val uiMessages = buildList {
            if (request.system.isNotBlank()) {
                add(UIMessage.system(request.system).copy(isSynthetic = true))
            }
            add(userMessage)
        }
        return DistillGeneration.MessageInput(
            messages = uiMessages,
            sourceMessageId = userMessage.id,
            sourceText = request.user,
        )
    }

    companion object {
        private val sharedPermitPool = ForgePermitPool()
    }
}

internal fun TrialFailure.toForgeFailure(): ForgeFailure {
    val status = when (code) {
        "trial_assistant_missing",
        DistillErrorCodes.STYLE_NOT_FOUND,
        -> 404

        "trial_model_changed",
        "trial_revision_conflict",
        DistillErrorCodes.RESTORE_GENERATION_CHANGED,
        DistillErrorCodes.OPERATION_CONFLICT,
        -> 409

        else -> 400
    }
    return ForgeFailure(code, status)
}

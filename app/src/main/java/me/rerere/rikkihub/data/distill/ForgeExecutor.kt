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
) {
    suspend fun execute(
        request: ForgeRequest,
        capture: DistillAttemptCapture,
        nonStream: Boolean = false,
    ): DistillGenerationOutcome {
        currentCoroutineContext().ensureActive()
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
        val isCli = target.transport == DistillTransportMode.AGY_STREAM
        return withGlobalPermit(isCli) {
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
            withContext(trace) {
                DistillGeneration.executeMessages(
                    target = target,
                    assembled = assembled,
                    providerManager = providerManager,
                    usageRecorder = usageRecorder,
                    capture = capture,
                )
            }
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

    private suspend inline fun <T> withGlobalPermit(isCli: Boolean, block: () -> T): T =
        if (isCli) {
            apiPermits.withPermit {
                cliPermits.withPermit { block() }
            }
        } else {
            apiPermits.withPermit { block() }
        }

    companion object {
        private const val MAX_API_CONCURRENCY = 4
        private const val MAX_CLI_CONCURRENCY = 2
        private val apiPermits = Semaphore(MAX_API_CONCURRENCY)
        private val cliPermits = Semaphore(MAX_CLI_CONCURRENCY)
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

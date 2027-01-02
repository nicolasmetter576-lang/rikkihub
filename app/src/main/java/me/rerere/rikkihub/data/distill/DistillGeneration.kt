package me.rerere.rikkihub.data.distill

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.UsageAccumulator
import me.rerere.ai.core.UsageUpdate
import me.rerere.ai.provider.GenerationTrace
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.defaultTextSessionId
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.classifyProviderFinishReason
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.isContextLengthError
import me.rerere.rikkihub.data.ai.ProviderSpendLimitException
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.ai.UsageSource
import me.rerere.rikkihub.data.ai.UsageTag
import me.rerere.rikkihub.data.ai.wrapOrSelf
import me.rerere.rikkihub.data.cli.AcpException
import me.rerere.rikkihub.data.cli.AgyDraftSlice
import me.rerere.rikkihub.data.cli.AgyProviderAttempt
import me.rerere.rikkihub.data.cli.CliContentSafetyException
import me.rerere.rikkihub.data.cli.CliContextBudgetException
import me.rerere.rikkihub.data.cli.CliHandoffException
import me.rerere.rikkihub.data.cli.CliImageException
import me.rerere.rikkihub.data.cli.CliInputTooLargeException
import me.rerere.rikkihub.data.cli.CliOutputTruncatedException
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.cli.CliSourceException
import me.rerere.rikkihub.data.cli.CliStepLimitException
import me.rerere.rikkihub.data.cli.CliToolsUnavailableException
import me.rerere.rikkihub.data.cli.isAgyInputBudgetError
import me.rerere.rikkihub.data.cli.isAgyOutputLimitError
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.acceptsSavedSelection
import me.rerere.rikkihub.data.datastore.chatEffort
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.datastore.getCurrentAssistant
import me.rerere.rikkihub.data.datastore.getCurrentChatModel
import me.rerere.rikkihub.data.siwc.SiwcFailure
import me.rerere.rikkihub.service.backgroundTextGenerationParams
import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.uuid.Uuid

/**
 * Finite, localizable reason codes emitted by distillation generation and job lifecycle.
 * Raw gateway response bodies, exception messages, headers, and URLs are never forwarded.
 */
object DistillErrorCodes {
    const val NO_MODEL = "no_model"
    const val MODEL_UNAVAILABLE = "model_unavailable"
    const val PROVIDER_DISABLED = "provider_unavailable"
    const val SIWC_PHONE_CHAT_ONLY = "siwc_phone_chat_only"
    const val STYLE_NOT_FOUND = "style_not_found"
    const val JOB_NOT_FOUND = "job_not_found"
    const val STYLE_REVISION_CONFLICT = "style_revision_conflict"
    const val SOURCE_MISMATCH = "source_mismatch"
    const val JOB_ALREADY_ACTIVE = "job_already_active"
    const val OPERATION_CONFLICT = "operation_conflict"
    const val EMPTY_SOURCE = "empty_source"
    const val SOURCE_UNAVAILABLE = "source_unavailable"

    /** A batch may already have been processed; continuing needs the user's consent to send it again. */
    const val BATCH_UNCONFIRMED = "batch_unconfirmed"
    const val EMPTY_SELECTION = "empty_selection"
    const val RANGES_NEED_REVIEW = "ranges_need_review"
    const val SELECTION_WORK_INVALID = "selection_work_invalid"
    const val INVALID_MATERIAL_MODE = "invalid_material_mode"
    const val NO_TARGET_BLOCKS = "no_target_blocks"
    const val SPEND_LIMIT_REACHED = "spend_limit_reached"
    const val INPUT_TOO_LARGE = "input_too_large"
    const val CONTEXT_BUDGET_EXCEEDED = "context_budget_exceeded"
    const val STREAM_INCOMPATIBLE = "stream_incompatible"
    const val OUTPUT_TRUNCATED = "output_truncated"
    const val CONTENT_FILTERED = "content_filter"
    const val STEP_LIMIT_REACHED = "step_limit_reached"
    const val OUTPUT_INCOMPLETE = "output_incomplete"
    const val UNCONFIRMED_RESULT = "unconfirmed_result"
    const val EMPTY_OUTPUT = "empty_output"
    const val INPUT_PARTIAL = "input_partial"
    const val INPUT_ZERO = "input_zero"
    const val CLI_ENV_UNBOUND = "cli_env_unbound"
    const val CLI_AUTH_REQUIRED = "cli_auth_required"
    const val CLI_CHOICE_UNCONFIRMED = "cli_choice_unconfirmed"
    const val CLI_FAILED = "cli_failed"
    const val RATE_LIMITED = "rate_limited"
    const val AUTH_FAILED = "auth_error"
    const val HTTP_ERROR = "http_error"
    const val NETWORK_TIMEOUT = "timeout"
    const val NETWORK_ERROR = "network_error"
    const val STOPPED_BY_USER = "stopped_by_user"
    const val PAUSED_BY_USER = "paused_by_user"
    const val PROCESS_INTERRUPTED = "process_interrupted"
    const val RESTORE_GENERATION_CHANGED = "restore_generation_changed"
    const val UNKNOWN_ERROR = "unknown_error"
}

/** Transport mode actually used by a distillation attempt. */
@Serializable
enum class DistillTransportMode {
    @SerialName("api_stream")
    API_STREAM,

    @SerialName("api_non_stream")
    API_NON_STREAM,

    @SerialName("agy_stream")
    AGY_STREAM,
}

/**
 * Verified or unverified source-input receipt verdict for a single attempt.
 *
 * Kept strictly separate from compaction / budget notices and from output completion so an
 * unverified AGY sensitive-path receipt never masks notices or blocks normal adoption.
 */
@Serializable
data class DistillInputReceipt(
    val status: DistillReceiptStatus = DistillReceiptStatus.NOT_APPLICABLE,
    val totalBytes: Long? = null,
    val retainedBytes: Long? = null,
    val attempted: Boolean = false,
) {
    /** True only when transient evidence explicitly proved missing or partial input bytes. */
    val isVerifiedIncomplete: Boolean
        get() = status == DistillReceiptStatus.PARTIAL || status == DistillReceiptStatus.ZERO
}

/**
 * AGY CLI transient notices captured separately from [DistillInputReceipt].
 *
 * Compaction (`compacted` / `currentSummary` / `historySummary`) and budget errors
 * (`budgetError` / `noAnswerRequest`) are reported independently so UI layers can render
 * unverified source receipt, compaction, and budget errors side by side without masking.
 */
@Serializable
data class DistillAgyNotices(
    val compacted: Boolean = false,
    val currentSummary: Boolean = false,
    val historySummary: Boolean = false,
    val budgetError: Boolean = false,
    val noAnswerRequest: Boolean = false,
) {
    val hasCompactionNotice: Boolean
        get() = compacted || currentSummary || historySummary

    val hasAnyNotice: Boolean
        get() = hasCompactionNotice || budgetError || noAnswerRequest
}

/** Classified sanitized failure info without raw gateway bodies, headers, or URLs. */
@Serializable
data class DistillClassifiedError(
    val errorCode: String,
    val httpStatus: Int? = null,
    val canRetryNonStream: Boolean = false,
    val isTruncation: Boolean = false,
    val isUnconfirmed: Boolean = false,
)

/** Resolved effective target for one distillation run. */
data class DistillResolvedTarget(
    val model: Model,
    val parentProvider: ProviderSetting,
    val effectiveProvider: ProviderSetting,
    val params: TextGenerationParams,
    val transport: DistillTransportMode,
    val selectionSnapshot: DistillModelSelection,
    val usedFallbackChatModel: Boolean,
) {
    internal fun independentRequest(): DistillResolvedTarget {
        val session = defaultTextSessionId(params.customHeaders)
        return copy(params = params.copy(defaultSessionId = session, sessionId = session))
    }
}

sealed interface DistillModelResolution {
    data class Ready(val target: DistillResolvedTarget) : DistillModelResolution

    data class Unavailable(
        val errorCode: String,
        val selectionSnapshot: DistillModelSelection,
        val explicitModelRequested: Boolean,
    ) : DistillModelResolution
}

/** Live mutable capture updated during a single attempt so `finally` always sees exact state on cancel/error. */
class DistillAttemptCapture {
    /** What ended the attempt early; null when the service finished its answer. */
    @Volatile
    var error: Throwable? = null
        internal set

    @Volatile
    var visibleText: String = ""
        internal set

    @Volatile
    var finishReasonRaw: String? = null
        internal set

    @Volatile
    var receivedFinishChunk: Boolean = false
        internal set

    @Volatile
    var finishResponseId: String? = null
        internal set

    @Volatile
    var usage: DistillJobUsage = DistillJobUsage()
        internal set

    @Volatile
    var receipt: DistillInputReceipt = DistillInputReceipt()
        internal set

    @Volatile
    var notices: DistillAgyNotices = DistillAgyNotices()
        internal set

    @Volatile
    var resetCount: Int = 0
        internal set
}

/** Final outcome of a single distillation attempt (never auto-retried). */
data class DistillGenerationOutcome(
    val status: DistillJobStatus,
    val visibleText: String,
    val finishReasonRaw: String?,
    val stopReason: MessageStopReason?,
    val outputConfirmed: Boolean,
    val usage: DistillJobUsage,
    val receipt: DistillInputReceipt,
    val notices: DistillAgyNotices,
    val transport: DistillTransportMode,
    val errorCode: String? = null,
    val errorHttpStatus: Int? = null,
    val canRetryNonStream: Boolean = false,
) {
    /**
     * Whether a first-time extraction result may automatically populate the initial current style.
     *
     * Note: [DistillReceiptStatus.UNVERIFIED] (expected on AGY sensitive path) does NOT block
     * normal completion or initial adoption; only verified incomplete input ([PARTIAL]/[ZERO]),
     * abnormal stop reasons, unconfirmed finish, empty text, pause/stop, or errors block it.
     */
    val canAutoApplyFirstExtract: Boolean
        get() = status == DistillJobStatus.COMPLETED &&
            outputConfirmed &&
            stopReason == null &&
            !receipt.isVerifiedIncomplete &&
            !notices.budgetError &&
            visibleText.isNotBlank() &&
            errorCode == null
}

/** Callbacks emitted during a single streaming attempt. */
interface DistillStreamCallbacks {
    suspend fun onTextDelta(fullText: String, usage: DistillJobUsage) {}
    suspend fun onUsage(usage: DistillJobUsage) {}
    suspend fun onReset(usage: DistillJobUsage) {}
}

/**
 * Pure generation engine for Distillation Phase 1.
 *
 * Owns:
 * - Model/provider resolution without silent fallback when explicit selection is invalid or SIWC,
 * - Single-attempt execution across API stream, API non-stream, and AGY CLI sensitive stream,
 * - Exact single-wrap `UsageRecorder.wrapOrSelf` with `UsageSource.DISTILL`,
 * - Transient AGY input receipt verification & separate CLI notice extraction,
 * - Finish reason classification (`classifyProviderFinishReason` + `CliOutputTruncatedException`),
 * - Sanitized error code mapping without leaking response bodies, headers, URLs, or private text.
 */
object DistillGeneration {

    fun providerTypeTag(provider: ProviderSetting): String = when (provider) {
        is ProviderSetting.OpenAI -> "openai"
        is ProviderSetting.Google -> "google"
        is ProviderSetting.Claude -> "claude"
        is ProviderSetting.Codex -> "codex"
        is ProviderSetting.Siwc -> "siwc"
        is ProviderSetting.Devin -> "devin"
        is ProviderSetting.Antigravity -> "antigravity"
        is ProviderSetting.AntigravityCli -> "antigravity_cli"
    }

    /**
     * Resolve effective provider, model, effort, and transport for a distillation run.
     *
     * Rules:
     * 1. Explicit model selection priority: [requestSelection] -> [styleSelection] -> [configDefaultSelection].
     * 2. Only falls back to the current chat model when NO explicit model was specified anywhere.
     * 3. If an explicit model is missing or disabled, returns [DistillModelResolution.Unavailable]
     *    instead of silently switching models.
     * 4. SIWC is never borrowed for independent distillation; returns [DistillErrorCodes.SIWC_PHONE_CHAT_ONLY].
     * 5. All paths force `sensitiveContent = true` and `tools = emptyList()`.
     */
    fun resolveTarget(
        settings: Settings,
        requestSelection: DistillModelSelection? = null,
        styleSelection: DistillModelSelection? = null,
        configDefaultSelection: DistillModelSelection? = null,
    ): DistillModelResolution {
        val currentAssistant = settings.getCurrentAssistant()

        val explicitSource: DistillModelSelection? = when {
            !requestSelection?.modelId.isNullOrBlank() -> requestSelection
            !styleSelection?.modelId.isNullOrBlank() -> styleSelection
            !configDefaultSelection?.modelId.isNullOrBlank() -> configDefaultSelection
            else -> null
        }

        val streamOverride: Boolean? = requestSelection?.streamOverride
            ?: styleSelection?.streamOverride
            ?: configDefaultSelection?.streamOverride

        val explicitEffort: String? = when {
            requestSelection?.thinkingEffort != null -> requestSelection.thinkingEffort
            !requestSelection?.modelId.isNullOrBlank() -> null
            styleSelection?.thinkingEffort != null -> styleSelection.thinkingEffort
            !styleSelection?.modelId.isNullOrBlank() -> null
            configDefaultSelection?.thinkingEffort != null -> configDefaultSelection.thinkingEffort
            else -> null
        }

        val usedFallbackChatModel = explicitSource == null
        val model: Model? = if (explicitSource != null) {
            findExplicitModel(
                providers = settings.providers,
                rawModelId = explicitSource.modelId.orEmpty(),
                rawProviderId = explicitSource.providerId,
            )
        } else {
            settings.getCurrentChatModel()
        }

        if (model == null) {
            val code = if (explicitSource != null) DistillErrorCodes.MODEL_UNAVAILABLE else DistillErrorCodes.NO_MODEL
            val fallbackSnapshot = explicitSource?.copy(streamOverride = streamOverride)
                ?: DistillModelSelection(streamOverride = streamOverride)
            return DistillModelResolution.Unavailable(
                errorCode = code,
                selectionSnapshot = fallbackSnapshot,
                explicitModelRequested = explicitSource != null,
            )
        }

        val parentProvider = settings.providers.firstOrNull { provider ->
            provider.models.any { it.id == model.id }
        }
        if (parentProvider == null) {
            return DistillModelResolution.Unavailable(
                errorCode = DistillErrorCodes.MODEL_UNAVAILABLE,
                selectionSnapshot = DistillModelSelection(
                    providerId = explicitSource?.providerId,
                    providerType = explicitSource?.providerType,
                    providerName = explicitSource?.providerName,
                    modelId = model.id.toString(),
                    modelName = model.displayName.ifBlank { model.modelId },
                    thinkingEffort = explicitEffort,
                    streamOverride = streamOverride,
                ),
                explicitModelRequested = explicitSource != null,
            )
        }

        val effectiveProvider = model.findProvider(settings.providers, checkOverwrite = true)
            ?: parentProvider

        val effectiveCliEffort = if (effectiveProvider is ProviderSetting.AntigravityCli) {
            explicitEffort?.takeIf { it.isNotBlank() }
                ?: (if (usedFallbackChatModel) settings.chatEffort(currentAssistant) else null)
                ?: effectiveProvider.catalog[model.modelId]?.defaultEffortId
        } else {
            null
        }

        val effectiveReasoningLevel = if (effectiveProvider is ProviderSetting.AntigravityCli) {
            ReasoningLevel.OFF
        } else {
            parseReasoningLevel(explicitEffort)
                ?: if (ModelAbility.REASONING in model.abilities) ReasoningLevel.AUTO else ReasoningLevel.OFF
        }

        val displayEffort = when (effectiveProvider) {
            is ProviderSetting.AntigravityCli -> effectiveCliEffort
            else -> if (explicitEffort != null || ModelAbility.REASONING in model.abilities) {
                effectiveReasoningLevel.effort
            } else {
                null
            }
        }

        val snapshot = DistillModelSelection(
            providerId = parentProvider.id.toString(),
            providerType = providerTypeTag(effectiveProvider),
            providerName = effectiveProvider.name.ifBlank { parentProvider.name },
            modelId = model.id.toString(),
            modelName = model.displayName.ifBlank { model.modelId },
            thinkingEffort = displayEffort,
            streamOverride = streamOverride,
        )

        if (parentProvider is ProviderSetting.Siwc || effectiveProvider is ProviderSetting.Siwc) {
            return DistillModelResolution.Unavailable(
                errorCode = DistillErrorCodes.SIWC_PHONE_CHAT_ONLY,
                selectionSnapshot = snapshot,
                explicitModelRequested = explicitSource != null,
            )
        }

        if (!parentProvider.acceptsSavedSelection ||
            (effectiveProvider !is ProviderSetting.AntigravityCli && !effectiveProvider.enabled)
        ) {
            return DistillModelResolution.Unavailable(
                errorCode = DistillErrorCodes.PROVIDER_DISABLED,
                selectionSnapshot = snapshot,
                explicitModelRequested = explicitSource != null,
            )
        }

        if (effectiveProvider is ProviderSetting.AntigravityCli && effectiveProvider.hostId == null) {
            return DistillModelResolution.Unavailable(
                errorCode = DistillErrorCodes.CLI_ENV_UNBOUND,
                selectionSnapshot = snapshot,
                explicitModelRequested = explicitSource != null,
            )
        }

        val transport = when {
            effectiveProvider is ProviderSetting.AntigravityCli -> DistillTransportMode.AGY_STREAM
            (streamOverride ?: currentAssistant.streamOutput) -> DistillTransportMode.API_STREAM
            else -> DistillTransportMode.API_NON_STREAM
        }

        val cleanModel = if (model.tools.isEmpty()) model else model.copy(tools = emptySet())
        val params = backgroundTextGenerationParams(
            model = cleanModel,
            conversationId = null,
            reasoningLevel = effectiveReasoningLevel,
        ).copy(
            tools = emptyList(),
            cliEffort = effectiveCliEffort,
            cliBackground = false,
            cliOptionalTools = true,
            pureTextWithoutTools = true,
            sensitiveContent = true,
            requestConversationTitle = false,
        )

        return DistillModelResolution.Ready(
            DistillResolvedTarget(
                model = cleanModel,
                parentProvider = parentProvider,
                effectiveProvider = effectiveProvider,
                params = params,
                transport = transport,
                selectionSnapshot = snapshot,
                usedFallbackChatModel = usedFallbackChatModel,
            ),
        )
    }

    internal data class MessageInput(
        val messages: List<UIMessage>,
        val sourceMessageId: Uuid,
        val sourceText: String,
        val sourcePartIndex: Int = 0,
        val sourceTextStart: Int = 0,
    )

    /**
     * Execute exactly one distillation request (no automatic retry).
     *
     * Wraps the raw provider ONCE with `usageRecorder.wrapOrSelf(..., UsageTag(UsageSource.DISTILL))`.
     * Cancellation continues propagating after [capture] is populated in `finally`.
     */
    suspend fun executeSingleAttempt(
        target: DistillResolvedTarget,
        assembled: DistillAssembledPrompt,
        providerManager: ProviderManager,
        usageRecorder: UsageRecorder?,
        capture: DistillAttemptCapture = DistillAttemptCapture(),
        callbacks: DistillStreamCallbacks = object : DistillStreamCallbacks {},
    ): DistillGenerationOutcome = executeMessages(
        target = target,
        assembled = MessageInput(
            assembled.messages, assembled.sourceMessageId, assembled.sourceText,
            assembled.sourcePartIndex, assembled.sourceTextStart,
        ),
        providerManager = providerManager,
        usageRecorder = usageRecorder,
        capture = capture,
        callbacks = callbacks,
    )

    internal suspend fun executeMessages(
        target: DistillResolvedTarget,
        assembled: MessageInput,
        providerManager: ProviderManager,
        usageRecorder: UsageRecorder?,
        capture: DistillAttemptCapture = DistillAttemptCapture(),
        callbacks: DistillStreamCallbacks = object : DistillStreamCallbacks {},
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
            executeTyped(
                providerSetting = target.effectiveProvider,
                target = target,
                assembled = assembled,
                providerManager = providerManager,
                usageRecorder = usageRecorder,
                capture = capture,
                callbacks = callbacks,
            )
        }
    }

    private suspend fun <T : ProviderSetting> executeTyped(
        providerSetting: T,
        target: DistillResolvedTarget,
        assembled: MessageInput,
        providerManager: ProviderManager,
        usageRecorder: UsageRecorder?,
        capture: DistillAttemptCapture,
        callbacks: DistillStreamCallbacks,
    ): DistillGenerationOutcome {
        if (providerSetting is ProviderSetting.Siwc) {
            return DistillGenerationOutcome(
                status = DistillJobStatus.FAILED,
                visibleText = "",
                finishReasonRaw = null,
                stopReason = null,
                outputConfirmed = false,
                usage = DistillJobUsage(),
                receipt = DistillInputReceipt(status = DistillReceiptStatus.NOT_APPLICABLE),
                notices = DistillAgyNotices(),
                transport = target.transport,
                errorCode = DistillErrorCodes.SIWC_PHONE_CHAT_ONLY,
            )
        }

        val isAgy = providerSetting is ProviderSetting.AntigravityCli
        val agyAttempt = if (isAgy) {
            val draftSlice = assembled.sourceText.takeIf { it.isNotEmpty() }?.let { text ->
                AgyDraftSlice(
                    messageId = assembled.sourceMessageId,
                    start = assembled.sourceTextStart,
                    text = text,
                    part = assembled.sourcePartIndex,
                )
            }
            AgyProviderAttempt(
                conversationId = null,
                allowGlobalArchive = false,
                requireEvidence = true,
                draftSlice = draftSlice,
            )
        } else {
            null
        }

        val visibleBuffer = StringBuilder()
        val usageTracker = DistillUsageTracker()
        var finishReasonRaw: String? = null
        var finishResponseId: String? = null
        var receivedFinishChunk = false
        var terminalError: Throwable? = null
        var apiAttempted = false
        capture.error = null

        fun refreshCapture() {
            capture.visibleText = visibleBuffer.toString()
            capture.finishReasonRaw = finishReasonRaw
            capture.finishResponseId = finishResponseId
            capture.receivedFinishChunk = receivedFinishChunk
            capture.usage = usageTracker.snapshot()
            if (isAgy && agyAttempt != null) {
                capture.receipt = verifyAgyInputReceipt(
                    isAgyProvider = true,
                    attempted = agyAttempt.attempted,
                    inputs = agyAttempt.input,
                    expectedAttemptId = finishResponseId,
                    expectedMessageId = assembled.sourceMessageId,
                    expectedPart = assembled.sourcePartIndex,
                    expectedText = assembled.sourceText,
                )
                capture.notices = extractAgyNotices(agyAttempt.cliNotices)
            } else {
                capture.receipt = DistillInputReceipt(
                    status = DistillReceiptStatus.NOT_APPLICABLE,
                    attempted = apiAttempted,
                )
                capture.notices = DistillAgyNotices()
            }
        }

        try {
            val rawProvider: Provider<T> = providerManager.getProviderByType(providerSetting)
            // Wrap ONCE with UsageSource.DISTILL; never write a second record to usage_record.
            val provider: Provider<T> = usageRecorder.wrapOrSelf(
                rawProvider,
                UsageTag(source = UsageSource.DISTILL),
            )
            when (target.transport) {
                DistillTransportMode.AGY_STREAM -> {
                    val attempt = requireNotNull(agyAttempt)
                    withContext(attempt) {
                        provider.streamText(providerSetting, assembled.messages, target.params)
                    }.flowOn(attempt).collect { chunk ->
                        when (chunk) {
                            is StreamChunk.TextDelta -> {
                                if (chunk.text.isNotEmpty()) {
                                    visibleBuffer.append(chunk.text)
                                    val text = visibleBuffer.toString()
                                    capture.visibleText = text
                                    callbacks.onTextDelta(text, usageTracker.snapshot())
                                }
                            }
                            is StreamChunk.Usage -> {
                                usageTracker.update(chunk.update)
                                val currentUsage = usageTracker.snapshot()
                                capture.usage = currentUsage
                                callbacks.onUsage(currentUsage)
                            }
                            is StreamChunk.Reset -> {
                                // Clear only current attempt's temporary text & finish status;
                                // preserve accumulated usage across internal resets.
                                visibleBuffer.clear()
                                finishReasonRaw = null
                                finishResponseId = null
                                receivedFinishChunk = false
                                capture.visibleText = ""
                                capture.finishReasonRaw = null
                                capture.finishResponseId = null
                                capture.receivedFinishChunk = false
                                capture.resetCount += 1
                                callbacks.onReset(usageTracker.snapshot())
                            }
                            is StreamChunk.Finish -> {
                                finishReasonRaw = chunk.finishReason
                                finishResponseId = chunk.responseId
                                receivedFinishChunk = true
                                capture.finishReasonRaw = finishReasonRaw
                                capture.finishResponseId = finishResponseId
                                capture.receivedFinishChunk = true
                            }
                            else -> Unit
                        }
                    }
                }

                DistillTransportMode.API_STREAM -> {
                    apiAttempted = true
                    provider.streamText(providerSetting, assembled.messages, target.params).collect { chunk ->
                        when (chunk) {
                            is StreamChunk.TextDelta -> {
                                if (chunk.text.isNotEmpty()) {
                                    visibleBuffer.append(chunk.text)
                                    val text = visibleBuffer.toString()
                                    capture.visibleText = text
                                    callbacks.onTextDelta(text, usageTracker.snapshot())
                                }
                            }
                            is StreamChunk.Usage -> {
                                usageTracker.update(chunk.update)
                                val currentUsage = usageTracker.snapshot()
                                capture.usage = currentUsage
                                callbacks.onUsage(currentUsage)
                            }
                            is StreamChunk.Reset -> {
                                visibleBuffer.clear()
                                finishReasonRaw = null
                                finishResponseId = null
                                receivedFinishChunk = false
                                capture.visibleText = ""
                                capture.finishReasonRaw = null
                                capture.finishResponseId = null
                                capture.receivedFinishChunk = false
                                capture.resetCount += 1
                                callbacks.onReset(usageTracker.snapshot())
                            }
                            is StreamChunk.Finish -> {
                                finishReasonRaw = chunk.finishReason
                                finishResponseId = chunk.responseId
                                receivedFinishChunk = true
                                capture.finishReasonRaw = finishReasonRaw
                                capture.finishResponseId = finishResponseId
                                capture.receivedFinishChunk = true
                            }
                            else -> Unit
                        }
                    }
                }

                DistillTransportMode.API_NON_STREAM -> {
                    apiAttempted = true
                    val result: TextGenerationResult = provider.generateText(
                        providerSetting = providerSetting,
                        messages = assembled.messages,
                        params = target.params,
                    )
                    val text = extractVisibleText(result.message)
                    visibleBuffer.append(text)
                    finishReasonRaw = result.finishReason
                    finishResponseId = result.id.takeIf { it.isNotBlank() }
                    receivedFinishChunk = true
                    usageTracker.setFromResult(result.usage, result.hasCompleteUsage)
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            terminalError = error
            capture.error = error
        } finally {
            refreshCapture()
        }

        val exchange = currentCoroutineContext()[GenerationTrace]?.exchange
        return classifyOutcome(
            visibleText = capture.visibleText,
            finishReasonRaw = capture.finishReasonRaw,
            receivedFinishChunk = capture.receivedFinishChunk,
            usage = capture.usage,
            receipt = capture.receipt,
            notices = capture.notices,
            transport = target.transport,
            error = terminalError,
            exchange = exchange,
        )
    }

    /**
     * Extract only visible text parts from a non-streaming [UIMessage], excluding reasoning,
     * tool calls, and internal protocol parts.
     */
    fun extractVisibleText(message: UIMessage): String =
        message.parts
            .filterIsInstance<UIMessagePart.Text>()
            .map { it.text }
            .filter { it.isNotEmpty() }
            .joinToString("\n")

    /**
     * Pure verification of AGY transient input receipts (`AgyProviderAttempt.input`).
     *
     * Rules:
     * - Matches strictly on `attempt` (when known), `call == "initial"`, `kind == "text"`,
     *   exact `messageId`, `part`, UTF-8 `totalBytes`, and SHA-256 digest of [expectedText].
     * - Only marks [DistillReceiptStatus.VERIFIED_FULL] when all fields match and
     *   `retainedBytes == totalBytes`.
     * - Explicit `0` -> [DistillReceiptStatus.ZERO]; `0 < retained < total` -> [DistillReceiptStatus.PARTIAL].
     * - Missing, mismatched, ambiguous, or `retainedBytes == null` -> [DistillReceiptStatus.UNVERIFIED]
     *   (the expected outcome on the sensitive AGY path).
     * - Never infers full delivery from `attempted`, usage, `end_turn`, model echo, or empty summary.
     */
    fun verifyAgyInputReceipt(
        isAgyProvider: Boolean,
        attempted: Boolean,
        inputs: List<UIMessage.CliInput>,
        expectedAttemptId: String?,
        expectedMessageId: Uuid,
        expectedPart: Int,
        expectedText: String,
    ): DistillInputReceipt {
        if (!isAgyProvider) {
            return DistillInputReceipt(
                status = DistillReceiptStatus.NOT_APPLICABLE,
                totalBytes = null,
                retainedBytes = null,
                attempted = attempted,
            )
        }
        val expectedBytes = expectedText.encodeToByteArray().size.toLong()
        if (expectedBytes <= 0L) {
            return DistillInputReceipt(
                status = DistillReceiptStatus.UNVERIFIED,
                totalBytes = 0L,
                retainedBytes = null,
                attempted = attempted,
            )
        }
        if (!attempted || inputs.isEmpty()) {
            return DistillInputReceipt(
                status = DistillReceiptStatus.UNVERIFIED,
                totalBytes = expectedBytes,
                retainedBytes = null,
                attempted = attempted,
            )
        }

        val expectedSha256 = CliPrompts.hash(expectedText)
        val matching = inputs.filter { row ->
            row.attempt.isNotBlank() &&
                (expectedAttemptId.isNullOrBlank() || row.attempt == expectedAttemptId) &&
                row.call == "initial" &&
                row.kind == "text" &&
                row.messageId == expectedMessageId &&
                row.part == expectedPart &&
                row.totalBytes == expectedBytes &&
                row.sha256 == expectedSha256
        }

        if (matching.isEmpty()) {
            return DistillInputReceipt(
                status = DistillReceiptStatus.UNVERIFIED,
                totalBytes = expectedBytes,
                retainedBytes = null,
                attempted = attempted,
            )
        }

        val distinctAttempts = matching.mapTo(HashSet()) { it.attempt }
        if (distinctAttempts.size != 1) {
            return DistillInputReceipt(
                status = DistillReceiptStatus.UNVERIFIED,
                totalBytes = expectedBytes,
                retainedBytes = null,
                attempted = attempted,
            )
        }

        val retainedValues = matching.map { it.retainedBytes }
        if (retainedValues.any { it == null }) {
            return DistillInputReceipt(
                status = DistillReceiptStatus.UNVERIFIED,
                totalBytes = expectedBytes,
                retainedBytes = null,
                attempted = attempted,
            )
        }

        val distinctRetained = retainedValues.filterNotNull().distinct()
        if (distinctRetained.size != 1) {
            return DistillInputReceipt(
                status = DistillReceiptStatus.UNVERIFIED,
                totalBytes = expectedBytes,
                retainedBytes = null,
                attempted = attempted,
            )
        }

        val retained = distinctRetained.single()
        if (retained < 0L || retained > expectedBytes) {
            return DistillInputReceipt(
                status = DistillReceiptStatus.UNVERIFIED,
                totalBytes = expectedBytes,
                retainedBytes = null,
                attempted = attempted,
            )
        }

        val status = when {
            retained == expectedBytes -> DistillReceiptStatus.VERIFIED_FULL
            retained == 0L -> DistillReceiptStatus.ZERO
            else -> DistillReceiptStatus.PARTIAL
        }
        return DistillInputReceipt(
            status = status,
            totalBytes = expectedBytes,
            retainedBytes = retained,
            attempted = attempted,
        )
    }

    /** Extract compaction and budget notices without modifying or masking [DistillInputReceipt]. */
    fun extractAgyNotices(cliNotices: List<UIMessage.CliNotice>): DistillAgyNotices {
        if (cliNotices.isEmpty()) return DistillAgyNotices()
        var compacted = false
        var currentSummary = false
        var historySummary = false
        var budgetError = false
        var noAnswerRequest = false
        for (notice in cliNotices) {
            when (notice.kind) {
                "compacted" -> compacted = true
                "current_summary" -> currentSummary = true
                "history_summary" -> historySummary = true
                "budget_error" -> budgetError = true
                "no_answer_request" -> noAnswerRequest = true
            }
        }
        return DistillAgyNotices(
            compacted = compacted,
            currentSummary = currentSummary,
            historySummary = historySummary,
            budgetError = budgetError,
            noAnswerRequest = noAnswerRequest,
        )
    }

    /**
     * Returns true when the request left the device (`sent == true`) and the connection or stream
     * ended without a verifiable HTTP error response, so the upstream service may have processed
     * and billed it. Never treats explicit 4xx/5xx or context-length refusals as answer-lost.
     */
    fun isAnswerLost(
        error: Throwable,
        errorCode: String?,
        exchange: GenerationTrace.Exchange?,
    ): Boolean {
        if (generateSequence(error) { it.cause }.take(16).any { it is GenerationTrace.IncompleteStream }) return true
        if (exchange == null || !exchange.sent) return false
        return when (exchange.status) {
            null -> exchange.failure != null || error is IOException
            in 200..299 -> (exchange.failure != null || error is IOException) && (
                errorCode == null ||
                    errorCode == DistillErrorCodes.NETWORK_ERROR ||
                    errorCode == DistillErrorCodes.NETWORK_TIMEOUT ||
                    errorCode == DistillErrorCodes.UNCONFIRMED_RESULT ||
                    errorCode == DistillErrorCodes.STREAM_INCOMPATIBLE
                )
            else -> false
        }
    }

    /**
     * Classify every terminal branch of a single attempt.
     *
     * Uses [classifyProviderFinishReason] for both streaming and non-streaming finish reasons,
     * handles [CliOutputTruncatedException], separates [DistillInputReceipt] from output completion
     * and AGY compaction/budget notices, and preserves unknown gateway finish values without
     * misclassifying them as truncation.
     */
    fun classifyOutcome(
        visibleText: String,
        finishReasonRaw: String?,
        receivedFinishChunk: Boolean,
        usage: DistillJobUsage,
        receipt: DistillInputReceipt,
        notices: DistillAgyNotices,
        transport: DistillTransportMode,
        error: Throwable?,
        exchange: GenerationTrace.Exchange? = null,
    ): DistillGenerationOutcome {
        val stopReason = classifyProviderFinishReason(finishReasonRaw)

        fun filtered() = DistillGenerationOutcome(
            status = if (visibleText.isNotBlank()) DistillJobStatus.PARTIAL else DistillJobStatus.FAILED,
            visibleText = visibleText,
            finishReasonRaw = finishReasonRaw,
            stopReason = MessageStopReason.CONTENT_FILTER,
            outputConfirmed = false,
            usage = usage,
            receipt = receipt,
            notices = notices,
            transport = transport,
            errorCode = DistillErrorCodes.CONTENT_FILTERED,
            canRetryNonStream = false,
        )

        fun stepLimit() = DistillGenerationOutcome(
            status = if (visibleText.isNotBlank()) DistillJobStatus.PARTIAL else DistillJobStatus.FAILED,
            visibleText = visibleText,
            finishReasonRaw = finishReasonRaw,
            stopReason = MessageStopReason.STEP_LIMIT,
            outputConfirmed = false,
            usage = usage,
            receipt = receipt,
            notices = notices,
            transport = transport,
            errorCode = if (visibleText.isNotBlank()) null else DistillErrorCodes.STEP_LIMIT_REACHED,
            canRetryNonStream = false,
        )

        // 1. Explicit error thrown by provider or transport.
        if (error != null) {
            val classified = classifyError(
                error = error,
                transport = transport,
                notices = notices,
                hasPartialText = visibleText.isNotBlank(),
                exchange = exchange,
            )
            if (classified.errorCode == DistillErrorCodes.CONTENT_FILTERED) return filtered()
            if (classified.errorCode == DistillErrorCodes.STEP_LIMIT_REACHED) return stepLimit()
            val status = when {
                classified.isTruncation -> DistillJobStatus.TRUNCATED
                classified.isUnconfirmed -> DistillJobStatus.NEEDS_VERIFICATION
                else -> DistillJobStatus.FAILED
            }
            val effectiveStopReason = if (classified.isTruncation) MessageStopReason.MAX_TOKENS else stopReason
            return DistillGenerationOutcome(
                status = status,
                visibleText = visibleText,
                finishReasonRaw = finishReasonRaw,
                stopReason = effectiveStopReason,
                outputConfirmed = false,
                usage = usage,
                receipt = receipt,
                notices = notices,
                transport = transport,
                errorCode = classified.errorCode,
                errorHttpStatus = classified.httpStatus,
                canRetryNonStream = classified.canRetryNonStream,
            )
        }

        // 2. AGY budget error notice without a thrown exception.
        if (notices.budgetError) {
            return DistillGenerationOutcome(
                status = DistillJobStatus.FAILED,
                visibleText = visibleText,
                finishReasonRaw = finishReasonRaw,
                stopReason = stopReason,
                outputConfirmed = false,
                usage = usage,
                receipt = receipt,
                notices = notices,
                transport = transport,
                errorCode = DistillErrorCodes.CONTEXT_BUDGET_EXCEEDED,
            )
        }

        // 3. Classified abnormal provider finish reasons (shared by stream & non-stream).
        when (stopReason) {
            MessageStopReason.MAX_TOKENS -> return DistillGenerationOutcome(
                status = DistillJobStatus.TRUNCATED,
                visibleText = visibleText,
                finishReasonRaw = finishReasonRaw,
                stopReason = MessageStopReason.MAX_TOKENS,
                outputConfirmed = false,
                usage = usage,
                receipt = receipt,
                notices = notices,
                transport = transport,
                errorCode = DistillErrorCodes.OUTPUT_TRUNCATED,
            )

            MessageStopReason.CONTENT_FILTER -> return filtered()

            MessageStopReason.STEP_LIMIT -> return stepLimit()

            MessageStopReason.INCOMPLETE -> return DistillGenerationOutcome(
                status = if (visibleText.isNotBlank()) DistillJobStatus.PARTIAL else DistillJobStatus.FAILED,
                visibleText = visibleText,
                finishReasonRaw = finishReasonRaw,
                stopReason = MessageStopReason.INCOMPLETE,
                outputConfirmed = false,
                usage = usage,
                receipt = receipt,
                notices = notices,
                transport = transport,
                errorCode = if (visibleText.isNotBlank()) null else DistillErrorCodes.OUTPUT_INCOMPLETE,
            )

            null -> Unit
        }

        // 4. Missing definite finish signal -> unconfirmed result (never auto-complete).
        if (!hasDefiniteFinishSignal(receivedFinishChunk, finishReasonRaw, transport)) {
            return DistillGenerationOutcome(
                status = DistillJobStatus.NEEDS_VERIFICATION,
                visibleText = visibleText,
                finishReasonRaw = finishReasonRaw,
                stopReason = null,
                outputConfirmed = false,
                usage = usage,
                receipt = receipt,
                notices = notices,
                transport = transport,
                errorCode = DistillErrorCodes.UNCONFIRMED_RESULT,
                canRetryNonStream = transport == DistillTransportMode.API_STREAM,
            )
        }

        // 5. Verified incomplete source input (ZERO / PARTIAL) is reported separately from UNVERIFIED.
        if (receipt.status == DistillReceiptStatus.ZERO || receipt.status == DistillReceiptStatus.PARTIAL) {
            val hasText = visibleText.isNotBlank()
            val code = when {
                hasText -> null
                receipt.status == DistillReceiptStatus.ZERO -> DistillErrorCodes.INPUT_ZERO
                else -> DistillErrorCodes.INPUT_PARTIAL
            }
            return DistillGenerationOutcome(
                status = if (hasText) DistillJobStatus.PARTIAL else DistillJobStatus.FAILED,
                visibleText = visibleText,
                finishReasonRaw = finishReasonRaw,
                stopReason = null,
                outputConfirmed = true,
                usage = usage,
                receipt = receipt,
                notices = notices,
                transport = transport,
                errorCode = code,
            )
        }

        // 6. Definite finish signal with empty visible output -> failed (no automatic retry).
        if (visibleText.isBlank()) {
            return DistillGenerationOutcome(
                status = DistillJobStatus.FAILED,
                visibleText = visibleText,
                finishReasonRaw = finishReasonRaw,
                stopReason = null,
                outputConfirmed = true,
                usage = usage,
                receipt = receipt,
                notices = notices,
                transport = transport,
                errorCode = DistillErrorCodes.EMPTY_OUTPUT,
                canRetryNonStream = transport == DistillTransportMode.API_STREAM,
            )
        }

        // 7. Clean completion (including unknown gateway finish values and AGY UNVERIFIED receipt).
        return DistillGenerationOutcome(
            status = DistillJobStatus.COMPLETED,
            visibleText = visibleText,
            finishReasonRaw = finishReasonRaw,
            stopReason = null,
            outputConfirmed = true,
            usage = usage,
            receipt = receipt,
            notices = notices,
            transport = transport,
            errorCode = null,
        )
    }

    /**
     * Map any provider/transport throwable to a sanitized localizable reason code and optional
     * HTTP status code. Never exposes raw response text, exception messages, headers, or URLs.
     */
    fun classifyError(
        error: Throwable,
        transport: DistillTransportMode,
        notices: DistillAgyNotices = DistillAgyNotices(),
        hasPartialText: Boolean = false,
        exchange: GenerationTrace.Exchange? = null,
    ): DistillClassifiedError {
        val chain = generateSequence(error) { it.cause }.take(8).toList()

        // Specific AGY CLI terminal failure subclasses (before generic context length / CliSourceException).
        for (item in chain) {
            when (item) {
                is CliContentSafetyException -> return DistillClassifiedError(
                    errorCode = DistillErrorCodes.CONTENT_FILTERED,
                )
                is CliOutputTruncatedException -> return DistillClassifiedError(
                    errorCode = DistillErrorCodes.OUTPUT_TRUNCATED,
                    isTruncation = true,
                )
                is CliStepLimitException -> return DistillClassifiedError(
                    errorCode = DistillErrorCodes.STEP_LIMIT_REACHED,
                )
                is CliContextBudgetException -> return DistillClassifiedError(
                    errorCode = DistillErrorCodes.CONTEXT_BUDGET_EXCEEDED,
                )
            }
        }

        // Spend guard block.
        if (chain.any { it is ProviderSpendLimitException }) {
            return DistillClassifiedError(errorCode = DistillErrorCodes.SPEND_LIMIT_REACHED)
        }

        // SIWC phone_chat_only guard.
        val siwc = chain.filterIsInstance<SiwcFailure>().firstOrNull()
        if (siwc != null) {
            val code = if (siwc.code == "phone_chat_only") {
                DistillErrorCodes.SIWC_PHONE_CHAT_ONLY
            } else {
                DistillErrorCodes.AUTH_FAILED
            }
            return DistillClassifiedError(errorCode = code)
        }

        // Input size / context budget errors (kept separate from receipt status and compaction).
        if (chain.any { it is CliInputTooLargeException }) {
            return DistillClassifiedError(errorCode = DistillErrorCodes.INPUT_TOO_LARGE)
        }
        if (notices.budgetError || error.isContextLengthError()) {
            return DistillClassifiedError(errorCode = DistillErrorCodes.CONTEXT_BUDGET_EXCEEDED)
        }

        // AGY CLI specific errors.
        val acpError = chain.filterIsInstance<AcpException>().firstOrNull()
        if (acpError != null) {
            val code = if (acpError.code == AcpException.AUTH_REQUIRED) {
                DistillErrorCodes.CLI_AUTH_REQUIRED
            } else {
                DistillErrorCodes.CLI_FAILED
            }
            return DistillClassifiedError(errorCode = code)
        }
        val cliSource = chain.filterIsInstance<CliSourceException>().firstOrNull()
        if (cliSource != null) {
            val msg = cliSource.message.orEmpty()
            return when {
                msg.isAgyOutputLimitError() -> DistillClassifiedError(
                    errorCode = DistillErrorCodes.OUTPUT_TRUNCATED,
                    isTruncation = true,
                )
                msg.isAgyInputBudgetError() ||
                    msg.contains("无法放入模型的上下文") ||
                    msg.contains("context", ignoreCase = true) && msg.contains("budget", ignoreCase = true) ->
                    DistillClassifiedError(errorCode = DistillErrorCodes.CONTEXT_BUDGET_EXCEEDED)
                msg.contains("绑定本机 CLI 环境") ->
                    DistillClassifiedError(errorCode = DistillErrorCodes.CLI_ENV_UNBOUND)
                msg.contains("请登录") || msg.contains("auth", ignoreCase = true) ->
                    DistillClassifiedError(errorCode = DistillErrorCodes.CLI_AUTH_REQUIRED)
                msg.contains("未确认型号") || msg.contains("ACP option not confirmed") || msg.contains("思考档位") ->
                    DistillClassifiedError(errorCode = DistillErrorCodes.CLI_CHOICE_UNCONFIRMED)
                else -> DistillClassifiedError(errorCode = DistillErrorCodes.CLI_FAILED)
            }
        }
        if (chain.any { it is CliHandoffException || it is CliToolsUnavailableException || it is CliImageException }) {
            return DistillClassifiedError(errorCode = DistillErrorCodes.CLI_FAILED)
        }

        // Incomplete stream (ended without terminal finish event).
        if (chain.any { it is GenerationTrace.IncompleteStream }) {
            val suggestNonStream = transport == DistillTransportMode.API_STREAM
            val sentBeforeDrop = exchange?.sent == true
            val wireFailed = exchange?.failure != null
            return if (!hasPartialText && suggestNonStream && !wireFailed) {
                DistillClassifiedError(
                    errorCode = DistillErrorCodes.STREAM_INCOMPATIBLE,
                    canRetryNonStream = true,
                    isUnconfirmed = sentBeforeDrop,
                )
            } else {
                DistillClassifiedError(
                    errorCode = DistillErrorCodes.UNCONFIRMED_RESULT,
                    canRetryNonStream = suggestNonStream,
                    isUnconfirmed = true,
                )
            }
        }

        // HTTP / upstream status errors.
        val httpError = chain.filterIsInstance<HttpException>().firstOrNull()
        val upstreamError = chain.filterIsInstance<GenerationTrace.UpstreamFailure>().firstOrNull()
        val httpStatus = (httpError?.statusCode ?: upstreamError?.code)?.takeIf { it in 100..599 }

        if (transport == DistillTransportMode.API_STREAM && isStreamIncompatibility(chain, httpStatus, hasPartialText)) {
            return DistillClassifiedError(
                errorCode = DistillErrorCodes.STREAM_INCOMPATIBLE,
                httpStatus = httpStatus,
                canRetryNonStream = true,
            )
        }

        if (httpStatus != null) {
            val code = when (httpStatus) {
                401, 403 -> DistillErrorCodes.AUTH_FAILED
                429 -> DistillErrorCodes.RATE_LIMITED
                else -> DistillErrorCodes.HTTP_ERROR
            }
            return DistillClassifiedError(
                errorCode = code,
                httpStatus = httpStatus,
                canRetryNonStream = transport == DistillTransportMode.API_STREAM && httpStatus in setOf(400, 405, 406, 415, 422, 501),
            )
        }

        if (httpError != null || upstreamError != null) {
            return DistillClassifiedError(
                errorCode = if (transport == DistillTransportMode.API_STREAM && !hasPartialText) {
                    DistillErrorCodes.STREAM_INCOMPATIBLE
                } else {
                    DistillErrorCodes.HTTP_ERROR
                },
                canRetryNonStream = transport == DistillTransportMode.API_STREAM,
            )
        }

        // Network & timeout errors.
        val lostAfterSend = exchange != null && exchange.sent &&
            (exchange.status == null || exchange.status in 200..299)
        if (chain.any { it is SocketTimeoutException }) {
            return DistillClassifiedError(
                errorCode = DistillErrorCodes.NETWORK_TIMEOUT,
                canRetryNonStream = transport == DistillTransportMode.API_STREAM,
                isUnconfirmed = lostAfterSend,
            )
        }
        if (chain.any { it is IOException }) {
            return DistillClassifiedError(
                errorCode = DistillErrorCodes.NETWORK_ERROR,
                canRetryNonStream = transport == DistillTransportMode.API_STREAM,
                isUnconfirmed = lostAfterSend,
            )
        }

        return DistillClassifiedError(
            errorCode = DistillErrorCodes.UNKNOWN_ERROR,
            canRetryNonStream = transport == DistillTransportMode.API_STREAM && !hasPartialText,
            isUnconfirmed = lostAfterSend && exchange.failure != null,
        )
    }

    internal fun hasDefiniteFinishSignal(
        receivedFinishChunk: Boolean,
        finishReasonRaw: String?,
        transport: DistillTransportMode,
    ): Boolean {
        if (transport != DistillTransportMode.API_NON_STREAM && !receivedFinishChunk) return false
        val trimmed = finishReasonRaw?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        if (trimmed.equals("unknown", ignoreCase = true) || trimmed.equals("null", ignoreCase = true)) {
            return false
        }
        return true
    }

    private fun isStreamIncompatibility(
        chain: List<Throwable>,
        httpStatus: Int?,
        hasPartialText: Boolean,
    ): Boolean {
        if (hasPartialText) return false
        // OkHttp EventSources fails with null statusCode when a non-SSE 200 JSON body is returned.
        val hasUnstatusedHttpError = httpStatus == null && chain.any { it is HttpException }
        if (hasUnstatusedHttpError) return true
        val statusAllowsStreamReject = httpStatus == null || httpStatus in setOf(400, 405, 406, 415, 422, 501)
        if (!statusAllowsStreamReject) return false
        if (chain.any { it is SerializationException }) return true
        return chain.any { error ->
            val msg = error.message?.lowercase() ?: return@any false
            "text/event-stream" in msg ||
                "content-type" in msg ||
                "content type" in msg ||
                "event-stream" in msg ||
                "event stream" in msg ||
                "sse" in msg ||
                ("stream" in msg && ("not support" in msg || "unsupported" in msg || "disabled" in msg || "false" in msg || "invalid" in msg))
        }
    }

    private fun findExplicitModel(
        providers: List<ProviderSetting>,
        rawModelId: String,
        rawProviderId: String?,
    ): Model? {
        val trimmed = rawModelId.trim()
        if (trimmed.isEmpty()) return null
        val targetProviderUuid = rawProviderId?.trim()?.let { Uuid.parseOrNull(it) }
        val targetModelUuid = Uuid.parseOrNull(trimmed)
        if (targetModelUuid != null) {
            if (targetProviderUuid != null) {
                return providers.firstOrNull { it.id == targetProviderUuid }
                    ?.models?.firstOrNull { it.id == targetModelUuid }
            }
            for (provider in providers) {
                provider.models.firstOrNull { it.id == targetModelUuid }?.let { return it }
            }
            return null
        }
        if (targetProviderUuid != null) {
            return providers.firstOrNull { it.id == targetProviderUuid }
                ?.models?.firstOrNull { it.modelId == trimmed }
        }
        val matches = providers.flatMap { provider ->
            provider.models.filter { it.modelId == trimmed }
        }
        return matches.singleOrNull()
    }

    private fun parseReasoningLevel(raw: String?): ReasoningLevel? {
        val normalized = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        return ReasoningLevel.entries.firstOrNull { level ->
            level.name.equals(normalized, ignoreCase = true) ||
                level.effort.equals(normalized, ignoreCase = true)
        }
    }
}

/**
 * Local per-attempt usage tracker mirroring [UsageAccumulator] semantics while preserving
 * explicit zero, partial, complete, and unknown states for job UI display.
 */
internal class DistillUsageTracker {
    private val accumulator = UsageAccumulator()
    private var sawPrompt = false
    private var sawCompletion = false
    private var sawCached = false
    private var sawTotal = false
    private var nonStreamExplicitZero: Boolean? = null
    private var nonStreamUsage: TokenUsage? = null
    private var nonStreamComplete: Boolean? = null

    fun update(update: UsageUpdate) {
        if (update.promptTokens != null && update.promptTokens!! >= 0) sawPrompt = true
        if (update.completionTokens != null && update.completionTokens!! >= 0) sawCompletion = true
        if (update.cachedTokens != null && update.cachedTokens!! >= 0) sawCached = true
        if (update.totalTokens != null && update.totalTokens!! >= 0) sawTotal = true
        accumulator.update(update)
    }

    fun setFromResult(usage: TokenUsage?, hasCompleteUsage: Boolean?) {
        nonStreamUsage = usage
        nonStreamComplete = hasCompleteUsage
        nonStreamExplicitZero = if (usage != null) {
            usage.promptTokens == 0 &&
                usage.completionTokens == 0 &&
                usage.cachedTokens == 0 &&
                usage.totalTokens == 0
        } else {
            null
        }
    }

    fun snapshot(): DistillJobUsage {
        val direct = nonStreamUsage
        if (direct != null) {
            val complete = nonStreamComplete == true
            val isZero = nonStreamExplicitZero == true
            val state = when {
                isZero && nonStreamComplete != false -> DistillUsageState.ZERO
                complete -> DistillUsageState.COMPLETE
                else -> DistillUsageState.PARTIAL
            }
            return DistillJobUsage(
                promptTokens = direct.promptTokens.toLong(),
                completionTokens = direct.completionTokens.toLong(),
                cachedTokens = direct.reportedCacheRead?.toLong(),
                totalTokens = direct.totalTokens.toLong(),
                state = state,
            )
        }

        val snap = accumulator.snapshot ?: return DistillJobUsage(state = DistillUsageState.UNKNOWN)
        val prompt = if (sawPrompt) snap.promptTokens.toLong() else null
        val completion = if (sawCompletion) snap.completionTokens.toLong() else null
        val cached = if (sawCached) snap.cachedTokens.toLong() else null
        val total = when {
            sawTotal -> snap.totalTokens.toLong()
            sawPrompt && sawCompletion -> snap.totalTokens.toLong()
            else -> null
        }
        val allZero = (prompt ?: 0L) == 0L &&
            (completion ?: 0L) == 0L &&
            (cached ?: 0L) == 0L &&
            (total ?: 0L) == 0L
        val state = when {
            accumulator.hasCompleteUsage -> if (allZero) DistillUsageState.ZERO else DistillUsageState.COMPLETE
            allZero && (sawTotal || (sawPrompt && sawCompletion)) -> DistillUsageState.ZERO
            else -> DistillUsageState.PARTIAL
        }
        return DistillJobUsage(
            promptTokens = prompt,
            completionTokens = completion,
            cachedTokens = cached,
            totalTokens = total,
            state = state,
        )
    }
}

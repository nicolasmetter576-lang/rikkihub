package me.rerere.ai.provider.stream

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.AIAvatar
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.google.StreamedArgumentsFallbackException
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.ModelSnapshot
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.ThinkTagClosedCache
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.classifyProviderFinishReason
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.ui.handleTextGenerationResult
import me.rerere.ai.ui.isTemporaryImagePreview
import me.rerere.ai.ui.transformThinkTags
import org.slf4j.LoggerFactory
import kotlin.time.Clock
import kotlin.time.TimeSource

data class SingleStepConfig(
    val stream: Boolean = true,
    val applyThinkTagTransform: Boolean = true,
    val enableRateLimitRetry: Boolean = true,
    val rateLimitRetryPolicy: RateLimitRetryPolicy = RateLimitRetryPolicy(),
    val enableNetworkRetry: Boolean = true,
    val networkRetryPolicy: NetworkRetryPolicy = NetworkRetryPolicy(),
    val previewCoalesceMs: Long = DEFAULT_STREAM_PREVIEW_COALESCE_MS,
    val previewSettleMs: Long = DEFAULT_STREAM_PREVIEW_SETTLE_MS,
    val cancelRetention: CancelledRetentionPolicy = CancelledRetentionPolicy.ALWAYS_VISIBLE_OR_REASONING,
    val hasRetainableContent: (UIMessage) -> Boolean = ::hasVisibleOrReasoningContent,
    val onImageSnapshot: (suspend (StreamChunk.ImageSnapshot) -> Result<UIMessagePart.Image>)? = null,
    /** 当模型使用 providerOverwrite 时，由调用方传入归属供应商头像（providerOverwrite 本身不存头像）。 */
    val ownerProviderAvatar: AIAvatar? = null,
)

data class SingleStepResult(
    val messages: List<UIMessage>,
    val assistantMessage: UIMessage,
    val usage: TokenUsage?,
    val hasCompleteUsage: Boolean,
    val finishReason: String?,
    val stopReason: MessageStopReason?,
    val conversationTitle: String?,
    val generationTimeMs: Long,
)

fun hasVisibleOrReasoningContent(message: UIMessage): Boolean = message.parts.any { part ->
    when (part) {
        is UIMessagePart.Text -> part.text.isNotBlank()
        is UIMessagePart.Image -> !part.isTemporaryImagePreview() && part.url.isNotBlank()
        is UIMessagePart.Reasoning -> part.reasoning.isNotBlank()
        else -> false
    }
}

/**
 * Pure-JVM single-step text generation executor composing [StreamAttemptCollector],
 * [RateLimitRetryPolicy]/[NetworkRetryPolicy], and [transformThinkTags].
 */
class SingleStepStreamExecutor(
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private val logger = LoggerFactory.getLogger(SingleStepStreamExecutor::class.java)

    suspend fun <T : ProviderSetting> execute(
        provider: Provider<T>,
        providerSetting: T,
        model: Model,
        history: List<UIMessage>,
        initialAssistant: UIMessage,
        params: TextGenerationParams,
        config: SingleStepConfig = SingleStepConfig(),
        onPreview: suspend (List<UIMessage>, settled: Boolean) -> Unit = { _, _ -> },
        onRetryStatus: (String?) -> Unit = {},
        onCancelledRetained: suspend (List<UIMessage>) -> Unit = {},
    ): SingleStepResult {
        val hasExistingTail = history.lastOrNull()?.let {
            it.id == initialAssistant.id && it.role == MessageRole.ASSISTANT
        } == true
        val prefixHistory = if (hasExistingTail) history.dropLast(1) else history
        val stepBase = if (hasExistingTail) history.last() else null
        val responseBase = initialAssistant.copy(
            modelId = initialAssistant.modelId ?: model.id,
            usage = null,
            generationTimeMs = null,
            lastUsage = null,
            finishedAt = null,
            usageComplete = false,
            stopReason = null,
        )

        var rateLimitRetries = 0
        var networkRetries = 0
        var statusShown = false

        fun clearRetryStatus() {
            if (statusShown) {
                statusShown = false
                onRetryStatus(null)
            }
        }

        try {
            if (config.stream) {
                val collector = StreamAttemptCollector(timeSource)
                val thinkTagCache = if (config.applyThinkTagTransform) ThinkTagClosedCache() else null
                var disableStreamedToolArguments = false

                while (true) {
                    currentCoroutineContext().ensureActive()
                    thinkTagCache?.clear()
                    var failureState: StreamAttemptFailure? = null

                    fun buildDecoratedMessages(
                        assistant: UIMessage,
                        elapsedMs: Long,
                        hasCompleteUsage: Boolean,
                        stepFinished: Boolean,
                        finishReason: String?,
                        generationFinishedForThink: Boolean,
                        useThinkCache: Boolean,
                    ): List<UIMessage> {
                        var decorated = assistant
                            .withStepStats(
                                stepBase = stepBase,
                                stepTimeMillis = elapsedMs,
                                hasCompleteUsage = hasCompleteUsage,
                                stepFinished = stepFinished,
                            )
                            .stampModelSnapshot(model, config.ownerProviderAvatar ?: providerSetting.avatar)
                        if (stepFinished) {
                            val finishedAt = decorated.finishedAt
                                ?: Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
                            decorated = decorated.finishReasoning().copy(
                                finishedAt = finishedAt,
                                stopReason = classifyProviderFinishReason(finishReason) ?: decorated.stopReason,
                            )
                        }
                        if (config.applyThinkTagTransform) {
                            decorated = listOf(decorated).transformThinkTags(
                                now = Clock.System.now(),
                                generationFinished = generationFinishedForThink,
                                closedCache = if (useThinkCache) thinkTagCache else null,
                            ).single()
                            if (generationFinishedForThink) {
                                decorated = decorated.finishReasoning()
                            }
                        }
                        return CombinedStepMessages(prefixHistory, decorated)
                    }

                    try {
                        val started = timeSource.markNow()
                        val attemptParams = if (disableStreamedToolArguments) {
                            params.copy(allowStreamedToolArguments = false)
                        } else {
                            params
                        }
                        val stream = provider.streamText(
                            providerSetting = providerSetting,
                            messages = history,
                            params = attemptParams,
                        )
                        val outcome = collector.collectAttempt(
                            stream = stream,
                            model = model,
                            responseBase = responseBase,
                            publishPreview = true,
                            previewCoalesceMs = config.previewCoalesceMs,
                            previewSettleMs = config.previewSettleMs,
                            cancelRetention = config.cancelRetention,
                            hasRetainableContent = config.hasRetainableContent,
                            onImageSnapshot = config.onImageSnapshot,
                            onPreview = onPreview,
                            onCancelledRetained = onCancelledRetained,
                            onChunkReceived = { clearRetryStatus() },
                            formatSnapshot = { snap, elapsedMs, hasCompleteUsage, mode ->
                                val finishThink = mode == StreamSnapshotMode.CANCELLED_RETAINED
                                buildDecoratedMessages(
                                    assistant = snap.last(),
                                    elapsedMs = elapsedMs,
                                    hasCompleteUsage = hasCompleteUsage,
                                    stepFinished = false,
                                    finishReason = null,
                                    generationFinishedForThink = finishThink,
                                    useThinkCache = mode == StreamSnapshotMode.PREVIEW,
                                )
                            },
                            onFailure = { failureState = it },
                        )
                        val requestElapsedMs = started.elapsedNow().inWholeMilliseconds
                        clearRetryStatus()
                        val generationTimeMs = outcome.firstChunkElapsedMs ?: requestElapsedMs
                        val finalMessages = buildDecoratedMessages(
                            assistant = outcome.messages.last(),
                            elapsedMs = generationTimeMs,
                            hasCompleteUsage = outcome.hasCompleteUsage,
                            stepFinished = true,
                            finishReason = outcome.finishReason,
                            generationFinishedForThink = true,
                            useThinkCache = false,
                        )
                        val finalAssistant = finalMessages.last()
                        return SingleStepResult(
                            messages = finalMessages,
                            assistantMessage = finalAssistant,
                            usage = outcome.usage,
                            hasCompleteUsage = outcome.hasCompleteUsage,
                            finishReason = outcome.finishReason,
                            stopReason = finalAssistant.stopReason,
                            conversationTitle = outcome.conversationTitle,
                            generationTimeMs = generationTimeMs,
                        )
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Throwable) {
                        val failure = failureState
                        val effectiveError = failure?.error ?: error
                        if (effectiveError is StreamedArgumentsFallbackException) {
                            disableStreamedToolArguments = true
                        }
                        if (failure?.isCallbackError == true || effectiveError.hasProtocolErrorCause()) {
                            throw effectiveError
                        }

                        val partial = failure?.partialMessages
                        if (partial != null && config.hasRetainableContent(partial.last())) {
                            try {
                                onPreview(partial, true)
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (publishError: Throwable) {
                                logger.warn("SingleStepStreamExecutor: publishing failed attempt tail failed", publishError)
                            }
                        }

                        val rateLimitWait = nextRateLimitWaitMs(
                            error = effectiveError,
                            retries = rateLimitRetries,
                            enabled = config.enableRateLimitRetry,
                            policy = config.rateLimitRetryPolicy,
                        )
                        if (rateLimitWait != null) {
                            val (statusCode, waitMs) = rateLimitWait
                            rateLimitRetries++
                            val waitSec = (waitMs + 999L) / 1000L
                            statusShown = true
                            onRetryStatus(
                                "HTTP $statusCode rate limited, retrying in ${waitSec}s " +
                                    "($rateLimitRetries/${config.rateLimitRetryPolicy.maxRetries})"
                            )
                            logger.warn(
                                "SingleStepStreamExecutor: rate limited (HTTP {}), retrying in {}ms ({}/{})",
                                statusCode,
                                waitMs,
                                rateLimitRetries,
                                config.rateLimitRetryPolicy.maxRetries,
                            )
                            delay(waitMs)
                            continue
                        }

                        if (shouldRetryNetwork(
                                error = effectiveError,
                                retryCount = networkRetries,
                                policy = config.networkRetryPolicy,
                                enabled = config.enableNetworkRetry,
                            )
                        ) {
                            val waitMs = computeNetworkRetryDelayMs(config.networkRetryPolicy, networkRetries)
                            networkRetries++
                            statusShown = true
                            onRetryStatus(
                                "Network error, retrying ($networkRetries/${config.networkRetryPolicy.maxRetries})"
                            )
                            logger.warn(
                                "SingleStepStreamExecutor: network error, retrying in {}ms ({}/{})",
                                waitMs,
                                networkRetries,
                                config.networkRetryPolicy.maxRetries,
                            )
                            delay(waitMs)
                            continue
                        }

                        throw effectiveError
                    }
                }
            } else {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    try {
                        val started = timeSource.markNow()
                        val result = provider.generateText(
                            providerSetting = providerSetting,
                            messages = history,
                            params = params,
                        )
                        val elapsedMs = started.elapsedNow().inWholeMilliseconds
                        clearRetryStatus()
                        val hasCompleteUsage = result.hasCompleteUsage ?: (result.usage != null)
                        val merged = listOf(responseBase).handleTextGenerationResult(
                            result = result,
                            model = model,
                            newStep = stepBase != null,
                        ).single()
                        var finalAssistant = merged
                            .copy(id = responseBase.id, usage = result.usage)
                            .withStepStats(
                                stepBase = stepBase,
                                stepTimeMillis = elapsedMs,
                                hasCompleteUsage = hasCompleteUsage,
                                stepFinished = true,
                            )
                            .stampModelSnapshot(model, config.ownerProviderAvatar ?: providerSetting.avatar)
                            .finishReasoning()
                            .let { msg ->
                                val stopReason = classifyProviderFinishReason(result.finishReason)
                                if (stopReason != null) msg.copy(stopReason = stopReason) else msg
                            }
                        if (config.applyThinkTagTransform) {
                            finalAssistant = listOf(finalAssistant).transformThinkTags(
                                now = Clock.System.now(),
                                generationFinished = true,
                            ).single().finishReasoning()
                        }
                        val finalMessages = CombinedStepMessages(prefixHistory, finalAssistant)
                        return SingleStepResult(
                            messages = finalMessages,
                            assistantMessage = finalAssistant,
                            usage = result.usage,
                            hasCompleteUsage = hasCompleteUsage,
                            finishReason = result.finishReason,
                            stopReason = finalAssistant.stopReason,
                            conversationTitle = result.conversationTitle,
                            generationTimeMs = elapsedMs,
                        )
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Throwable) {
                        if (error.hasProtocolErrorCause()) {
                            throw error
                        }

                        val rateLimitWait = nextRateLimitWaitMs(
                            error = error,
                            retries = rateLimitRetries,
                            enabled = config.enableRateLimitRetry,
                            policy = config.rateLimitRetryPolicy,
                        )
                        if (rateLimitWait != null) {
                            val (statusCode, waitMs) = rateLimitWait
                            rateLimitRetries++
                            val waitSec = (waitMs + 999L) / 1000L
                            statusShown = true
                            onRetryStatus(
                                "HTTP $statusCode rate limited, retrying in ${waitSec}s " +
                                    "($rateLimitRetries/${config.rateLimitRetryPolicy.maxRetries})"
                            )
                            logger.warn(
                                "SingleStepStreamExecutor: rate limited (HTTP {}), retrying in {}ms ({}/{})",
                                statusCode,
                                waitMs,
                                rateLimitRetries,
                                config.rateLimitRetryPolicy.maxRetries,
                            )
                            delay(waitMs)
                            continue
                        }

                        if (shouldRetryNetwork(
                                error = error,
                                retryCount = networkRetries,
                                policy = config.networkRetryPolicy,
                                enabled = config.enableNetworkRetry,
                            )
                        ) {
                            val waitMs = computeNetworkRetryDelayMs(config.networkRetryPolicy, networkRetries)
                            networkRetries++
                            statusShown = true
                            onRetryStatus(
                                "Network error, retrying ($networkRetries/${config.networkRetryPolicy.maxRetries})"
                            )
                            logger.warn(
                                "SingleStepStreamExecutor: network error, retrying in {}ms ({}/{})",
                                waitMs,
                                networkRetries,
                                config.networkRetryPolicy.maxRetries,
                            )
                            delay(waitMs)
                            continue
                        }

                        throw error
                    }
                }
            }
        } finally {
            clearRetryStatus()
        }
    }

    private suspend fun nextRateLimitWaitMs(
        error: Throwable,
        retries: Int,
        enabled: Boolean,
        policy: RateLimitRetryPolicy,
    ): Pair<Int, Long>? {
        if (!enabled || retries >= policy.maxRetries) return null
        val limited = rateLimitedStatus(error) ?: return null
        currentCoroutineContext().ensureActive()
        return limited.statusCode to computeRateLimitDelayMs(policy, limited, retries)
    }
}

private fun Throwable.hasProtocolErrorCause(): Boolean =
    generateSequence(this) { it.cause }.take(8).any { it is ToolStreamProtocolException }

private fun UIMessage.stampModelSnapshot(model: Model, providerAvatar: AIAvatar? = null): UIMessage =
    if (modelId == model.id && modelSnapshot == null) {
        copy(
            modelSnapshot = ModelSnapshot(
                modelId = model.modelId,
                displayName = model.displayName,
                avatar = model.avatar,
                providerAvatar = providerAvatar,
            )
        )
    } else {
        this
    }

private class CombinedStepMessages(
    private val history: List<UIMessage>,
    private val reply: UIMessage,
) : AbstractList<UIMessage>(), RandomAccess {
    override val size: Int = history.size + 1
    override fun get(index: Int): UIMessage = if (index == size - 1) reply else history[index]
}

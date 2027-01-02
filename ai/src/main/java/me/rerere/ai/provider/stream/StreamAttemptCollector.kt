package me.rerere.ai.provider.stream

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.IMAGE_STAGE_PENDING
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.ui.imageStageMetadata
import me.rerere.ai.ui.withoutTemporaryImagePreviews
import org.slf4j.LoggerFactory
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Minimum interval between coalesced streaming previews (first frame & structural barriers bypass). */
const val DEFAULT_STREAM_PREVIEW_COALESCE_MS = 20L

/** Idle period after the last preview flush before publishing a settled preview pass. */
const val DEFAULT_STREAM_PREVIEW_SETTLE_MS = 200L

enum class CancelledRetentionPolicy {
    /** Android 既有契约：仅非预览模式且含非空文本/已落盘图片时触发取消保留 */
    WHEN_NO_LIVE_PREVIEW,

    /** Desktop 契约：无论是否推送预览，只要含非空文本、图片或思考内容均保留并 finishReasoning() */
    ALWAYS_VISIBLE_OR_REASONING,
}

enum class StreamSnapshotMode {
    PREVIEW,
    CANCELLED_RETAINED,
    INTERRUPTED_FAILURE,
}

data class StreamAttemptOutcome(
    val messages: List<UIMessage>,
    val usage: TokenUsage?,
    val hasCompleteUsage: Boolean,
    val finishReason: String?,
    val conversationTitle: String?,
    val hasIngested: Boolean,
    val firstChunkElapsedMs: Long?,
    val requestElapsedMs: Long,
    val imageFailureCount: Int = 0,
    val lastImageFailure: Throwable? = null,
)

data class StreamAttemptFailure(
    val error: Throwable,
    val isCallbackError: Boolean,
    val hasIngested: Boolean,
    val partialMessages: List<UIMessage>?,
    val usage: TokenUsage?,
    val hasCompleteUsage: Boolean,
    val firstChunkElapsedMs: Long?,
    val requestElapsedMs: Long,
    val imageFailureCount: Int = 0,
    val lastImageFailure: Throwable? = null,
)

class StreamAttemptCollector(
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private val logger = LoggerFactory.getLogger(StreamAttemptCollector::class.java)

    private class CallbackFailure(override val cause: Throwable) : RuntimeException(cause)

    class Pending {
        private val frames = ArrayDeque<StreamChunk>()

        fun tracks(frame: StreamChunk): Boolean = when (frame) {
            is StreamChunk.TextStart, is StreamChunk.TextDelta, is StreamChunk.TextEnd,
            is StreamChunk.ReasoningStart, is StreamChunk.ReasoningDelta, is StreamChunk.ReasoningEnd,
            is StreamChunk.Reset, is StreamChunk.Usage -> true
            else -> false
        }

        @Synchronized
        fun offered(frame: StreamChunk) {
            if (tracks(frame)) frames.addLast(frame)
        }

        @Synchronized
        internal fun ingested(frame: StreamChunk) {
            if (tracks(frame) && frames.isNotEmpty()) frames.removeFirst()
        }

        @Synchronized
        internal fun takeTail(): List<StreamChunk> =
            frames.toList().also { frames.clear() }
    }

    suspend fun collectAttempt(
        stream: Flow<StreamChunk>,
        model: Model,
        responseBase: UIMessage,
        publishPreview: Boolean,
        previewCoalesceMs: Long = DEFAULT_STREAM_PREVIEW_COALESCE_MS,
        previewSettleMs: Long = DEFAULT_STREAM_PREVIEW_SETTLE_MS,
        cancelRetention: CancelledRetentionPolicy,
        hasRetainableContent: (UIMessage) -> Boolean,
        onImageSnapshot: (suspend (StreamChunk.ImageSnapshot) -> Result<UIMessagePart.Image>)? = null,
        onPreview: suspend (List<UIMessage>, settled: Boolean) -> Unit,
        onCancelledRetained: suspend (List<UIMessage>) -> Unit = {},
        onChunkReceived: () -> Unit = {},
        formatSnapshot: (
            snapshot: List<UIMessage>,
            firstChunkElapsedMs: Long,
            hasCompleteUsage: Boolean,
            mode: StreamSnapshotMode,
        ) -> List<UIMessage> = { snapshot, _, _, _ -> snapshot },
        shouldSuppressFinish: ((
            finish: StreamChunk.Finish,
            currentMessage: UIMessage?,
            imageFailureCount: Int,
        ) -> Boolean)? = null,
        ignoreLeadingNonVisibleChunks: Boolean = false,
        onReset: (suspend (List<UIMessage>) -> UIMessage?)? = null,
        pending: Pending? = null,
        onFailure: ((StreamAttemptFailure) -> Unit)? = null,
    ): StreamAttemptOutcome {
        val streamChunkHandler = StreamChunkHandler(model)
        var versionBase = responseBase
        var attemptMessages = listOf(versionBase)
        var attemptFinishReason: String? = null
        var attemptConversationTitle: String? = null
        val started = timeSource.markNow()
        var firstChunk: TimeMark? = null
        val flushMutex = Mutex()
        val previewScopeJob = SupervisorJob(currentCoroutineContext()[Job])
        val previewScope = CoroutineScope(currentCoroutineContext() + previewScopeJob)
        var hasIngested = false
        var dirty = false
        var hasFlushedVisibleDelta = false
        var lastFlushMark: TimeMark? = null
        var trailingFlushJob: Job? = null
        var settleJob: Job? = null
        var handlingError: Throwable? = null
        var callbackFailed = false
        var imageFailureCount = 0
        var lastImageFailure: Throwable? = null
        val seenImageSlots = mutableSetOf<String>()

        suspend fun restartLocked(
            retain: suspend (List<UIMessage>) -> UIMessage?,
            ackPending: Boolean,
        ) {
            withContext(NonCancellable) {
                trailingFlushJob?.cancel()
                settleJob?.cancel()
                trailingFlushJob = null
                settleJob = null
                val next = if (hasIngested) {
                    val raw = streamChunkHandler.snapshot()
                    attemptMessages = raw
                    val clean = raw.last().withoutTemporaryImagePreviews()
                    val partial = formatSnapshot(
                        raw.replaceLastMessage(clean),
                        firstChunk?.elapsedNow()?.inWholeMilliseconds ?: 0L,
                        streamChunkHandler.hasCompleteUsage,
                        StreamSnapshotMode.INTERRUPTED_FAILURE,
                    )
                    try {
                        retain(partial)
                    } catch (error: Throwable) {
                        callbackFailed = true
                        throw error
                    }
                } else {
                    null
                }
                if (next != null) versionBase = next
                attemptMessages = streamChunkHandler.restartVersion(versionBase)
                attemptFinishReason = null
                attemptConversationTitle = null
                seenImageSlots.clear()
                imageFailureCount = 0
                lastImageFailure = null
                hasIngested = false
                hasFlushedVisibleDelta = false
                dirty = false
                lastFlushMark = null
                if (ackPending) pending?.ingested(StreamChunk.Reset)
            }
        }

        suspend fun flushPreviewLocked() {
            if (!publishPreview || !dirty) return
            attemptMessages = streamChunkHandler.snapshot()
            lastFlushMark = timeSource.markNow()
            val elapsedMs = firstChunk?.elapsedNow()?.inWholeMilliseconds ?: 0L
            val published = formatSnapshot(
                attemptMessages,
                elapsedMs,
                streamChunkHandler.hasCompleteUsage,
                StreamSnapshotMode.PREVIEW,
            )
            onPreview(published, false)
            dirty = false
            settleJob?.cancel()
            settleJob = previewScope.launch {
                delay(previewSettleMs)
                flushMutex.withLock {
                    if (dirty || handlingError != null) return@withLock
                    try {
                        onPreview(published, true)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (err: Throwable) {
                        handlingError = err
                    }
                }
            }
        }

        suspend fun finishCancellationProtected() {
            withContext(NonCancellable) {
                previewScopeJob.cancel()
                previewScopeJob.join()
                var drainFailed = false
                if (pending != null && handlingError == null && !callbackFailed) {
                    flushMutex.withLock {
                        val tail = pending.takeTail()
                        for (frame in tail) {
                            if (!pending.tracks(frame)) continue
                            if (firstChunk == null) firstChunk = timeSource.markNow()
                            if (frame is StreamChunk.Reset) {
                                if (onReset != null) {
                                    try {
                                        restartLocked(onReset, ackPending = false)
                                    } catch (resetError: Throwable) {
                                        drainFailed = true
                                        logger.warn("collectAttempt: onReset failed while draining cancelled tail", resetError)
                                        break
                                    }
                                    continue
                                } else {
                                    seenImageSlots.clear()
                                    imageFailureCount = 0
                                    lastImageFailure = null
                                }
                            }
                            streamChunkHandler.ingest(attemptMessages, frame)
                            val isVisibleDelta = frame.hasNonEmptyDelta()
                            if (ignoreLeadingNonVisibleChunks && !hasIngested && !isVisibleDelta) {
                                continue
                            }
                            hasIngested = true
                        }
                    }
                }
                val shouldAttemptRetain = !drainFailed && !callbackFailed && hasIngested && when (cancelRetention) {
                    CancelledRetentionPolicy.WHEN_NO_LIVE_PREVIEW -> !publishPreview
                    CancelledRetentionPolicy.ALWAYS_VISIBLE_OR_REASONING -> true
                }
                if (shouldAttemptRetain) {
                    val retained = flushMutex.withLock {
                        val snap = streamChunkHandler.snapshot()
                        val cleaned = snap.last().withoutTemporaryImagePreviews()
                        if (hasRetainableContent(cleaned)) {
                            val elapsedMs = firstChunk?.elapsedNow()?.inWholeMilliseconds ?: 0L
                            formatSnapshot(
                                snap.replaceLastMessage(cleaned.finishReasoning()),
                                elapsedMs,
                                streamChunkHandler.hasCompleteUsage,
                                StreamSnapshotMode.CANCELLED_RETAINED,
                            )
                        } else {
                            null
                        }
                    }
                    if (retained != null) {
                        try {
                            onCancelledRetained(retained)
                        } catch (publishError: Throwable) {
                            logger.warn("collectAttempt: publishing cancelled retained snapshot failed", publishError)
                        }
                    }
                }
                dirty = false
            }
        }

        try {
            stream.collect { chunk ->
                if (chunk is StreamChunk.ImageSnapshot && !chunk.isTemporaryPreview && onImageSnapshot != null) {
                    try {
                        flushMutex.withLock {
                            handlingError?.let { throw it }
                            if (firstChunk == null) firstChunk = timeSource.markNow()
                            onChunkReceived()
                            if (chunk.id !in seenImageSlots) {
                                streamChunkHandler.ingest(
                                    attemptMessages,
                                    StreamChunk.ImageStart(
                                        id = chunk.id,
                                        mimeType = chunk.mimeType?.takeIf { it.isNotBlank() } ?: "image/png",
                                        metadata = imageStageMetadata(IMAGE_STAGE_PENDING),
                                    ),
                                )
                                seenImageSlots += chunk.id
                                hasIngested = true
                            }
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Throwable) {
                        callbackFailed = true
                        throw CallbackFailure(error)
                    }

                    // Run image decoding/disk IO outside flushMutex so stream ingestion is never stalled.
                    val persistedResult = try {
                        withContext(Dispatchers.IO) {
                            onImageSnapshot.invoke(chunk)
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Throwable) {
                        Result.failure(error)
                    }

                    try {
                        flushMutex.withLock {
                            handlingError?.let { throw it }
                            val persistedPart = persistedResult.getOrNull()
                                ?.takeIf { it.url.isNotBlank() && !it.url.startsWith("data:") }
                            if (persistedPart != null && streamChunkHandler.replaceImagePart(chunk.id, persistedPart)) {
                                hasIngested = true
                                dirty = true
                            } else {
                                imageFailureCount++
                                lastImageFailure = persistedResult.exceptionOrNull()
                                    ?: IllegalStateException("Failed to persist generated image")
                                logger.warn(
                                    "collectAttempt: image persistence failed for slot={} ({})",
                                    chunk.id,
                                    lastImageFailure?.javaClass?.simpleName,
                                )
                                streamChunkHandler.removeImagePart(chunk.id)
                                seenImageSlots.remove(chunk.id)
                                hasIngested = true
                                dirty = true
                            }
                            if (publishPreview) {
                                trailingFlushJob?.cancel()
                                trailingFlushJob = null
                                flushPreviewLocked()
                            }
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Throwable) {
                        callbackFailed = true
                        throw CallbackFailure(error)
                    }
                    return@collect
                }

                try {
                    flushMutex.withLock {
                        handlingError?.let { throw it }
                        if (firstChunk == null) firstChunk = timeSource.markNow()
                        onChunkReceived()
                        if (chunk is StreamChunk.Reset && onReset != null) {
                            restartLocked(onReset, ackPending = true)
                            return@withLock
                        }
                        when (chunk) {
                            is StreamChunk.Reset -> {
                                seenImageSlots.clear()
                                imageFailureCount = 0
                                lastImageFailure = null
                            }

                            is StreamChunk.ImageStart -> seenImageSlots += chunk.id
                            is StreamChunk.ImageDelta -> seenImageSlots += chunk.id
                            is StreamChunk.ImageSnapshot -> seenImageSlots += chunk.id

                            is StreamChunk.Finish -> {
                                attemptFinishReason = chunk.finishReason
                                attemptConversationTitle = chunk.conversationTitle
                            }

                            else -> Unit
                        }

                        if (chunk is StreamChunk.Finish && shouldSuppressFinish != null) {
                            val currentMessage = if (!hasIngested) {
                                null
                            } else {
                                val snap = streamChunkHandler.snapshot()
                                attemptMessages = snap
                                snap.last()
                            }
                            if (shouldSuppressFinish(chunk, currentMessage, imageFailureCount)) {
                                trailingFlushJob?.cancel()
                                trailingFlushJob = null
                                settleJob?.cancel()
                                settleJob = null
                                dirty = false
                                return@withLock
                            }
                        }

                        streamChunkHandler.ingest(attemptMessages, chunk)
                        pending?.ingested(chunk)
                        val isVisibleDelta = chunk.hasNonEmptyDelta()
                        if (ignoreLeadingNonVisibleChunks && !hasIngested && !isVisibleDelta) {
                            return@withLock
                        }
                        hasIngested = true
                        dirty = true

                        if (publishPreview) {
                            val flushMark = lastFlushMark
                            val shouldFlushNow = flushMark == null ||
                                (!hasFlushedVisibleDelta && isVisibleDelta) ||
                                chunk.isImmediatePreviewBarrier() ||
                                flushMark.elapsedNow().inWholeMilliseconds >= previewCoalesceMs

                            if (shouldFlushNow) {
                                trailingFlushJob?.cancel()
                                trailingFlushJob = null
                                if (isVisibleDelta) hasFlushedVisibleDelta = true
                                flushPreviewLocked()
                            } else if (trailingFlushJob?.isActive != true) {
                                val elapsedMs = flushMark.elapsedNow().inWholeMilliseconds
                                val waitMs = (previewCoalesceMs - elapsedMs).coerceAtLeast(1L)
                                trailingFlushJob = previewScope.launch {
                                    delay(waitMs)
                                    flushMutex.withLock {
                                        if (!dirty || handlingError != null) return@withLock
                                        try {
                                            flushPreviewLocked()
                                        } catch (cancel: CancellationException) {
                                            throw cancel
                                        } catch (err: Throwable) {
                                            handlingError = err
                                        }
                                    }
                                }
                            }
                        }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    callbackFailed = true
                    throw CallbackFailure(error)
                }
            }

            val requestElapsedMs = started.elapsedNow().inWholeMilliseconds
            val firstChunkElapsedMs = firstChunk?.elapsedNow()?.inWholeMilliseconds
            previewScopeJob.cancel()
            previewScopeJob.join()
            flushMutex.withLock {
                handlingError?.let {
                    callbackFailed = true
                    throw CallbackFailure(it)
                }
                attemptMessages = if (hasIngested) {
                    streamChunkHandler.snapshot()
                } else {
                    val latestUsage = streamChunkHandler.usage
                    if (latestUsage != null) {
                        attemptMessages.replaceLastMessage(
                            attemptMessages.last().copy(usage = latestUsage)
                        )
                    } else {
                        attemptMessages
                    }
                }
                dirty = false
            }
            attemptMessages = attemptMessages.replaceLastMessage(
                attemptMessages.last().withoutTemporaryImagePreviews()
            )
            return StreamAttemptOutcome(
                messages = attemptMessages,
                usage = streamChunkHandler.usage,
                hasCompleteUsage = streamChunkHandler.hasCompleteUsage,
                finishReason = attemptFinishReason,
                conversationTitle = attemptConversationTitle,
                hasIngested = hasIngested,
                firstChunkElapsedMs = firstChunkElapsedMs,
                requestElapsedMs = requestElapsedMs,
                imageFailureCount = imageFailureCount,
                lastImageFailure = lastImageFailure,
            )
        } catch (error: CancellationException) {
            finishCancellationProtected()
            throw error
        } catch (error: Throwable) {
            val requestElapsedMs = started.elapsedNow().inWholeMilliseconds
            val firstChunkElapsedMs = firstChunk?.elapsedNow()?.inWholeMilliseconds
            withContext(NonCancellable) {
                previewScopeJob.cancel()
                previewScopeJob.join()
            }

            val isCallbackError: Boolean
            val effectiveError: Throwable
            val backgroundError = handlingError
            when {
                error is CallbackFailure -> {
                    isCallbackError = true
                    effectiveError = error.cause
                }

                backgroundError != null -> {
                    isCallbackError = true
                    effectiveError = backgroundError
                }

                else -> {
                    isCallbackError = false
                    effectiveError = error
                }
            }

            if (!currentCoroutineContext().isActive && !isCallbackError) {
                finishCancellationProtected()
                currentCoroutineContext().ensureActive()
                throw CancellationException("Stream attempt cancelled during failure cleanup").apply {
                    initCause(effectiveError)
                }
            }

            withContext(NonCancellable) {
                val partialMessages = if (!isCallbackError && hasIngested) {
                    flushMutex.withLock {
                        val snap = streamChunkHandler.snapshot()
                        val cleaned = snap.replaceLastMessage(snap.last().withoutTemporaryImagePreviews())
                        formatSnapshot(
                            cleaned,
                            firstChunkElapsedMs ?: 0L,
                            streamChunkHandler.hasCompleteUsage,
                            StreamSnapshotMode.INTERRUPTED_FAILURE,
                        )
                    }
                } else {
                    null
                }
                dirty = false
                onFailure?.invoke(
                    StreamAttemptFailure(
                        error = effectiveError,
                        isCallbackError = isCallbackError,
                        hasIngested = hasIngested,
                        partialMessages = partialMessages,
                        usage = streamChunkHandler.usage,
                        hasCompleteUsage = streamChunkHandler.hasCompleteUsage,
                        firstChunkElapsedMs = firstChunkElapsedMs,
                        requestElapsedMs = requestElapsedMs,
                        imageFailureCount = imageFailureCount,
                        lastImageFailure = lastImageFailure,
                    )
                )
            }
            throw effectiveError
        }
    }
}

fun StreamChunk.hasNonEmptyDelta(): Boolean = when (this) {
    is StreamChunk.TextDelta -> text.isNotEmpty()
    is StreamChunk.ReasoningDelta -> text.isNotEmpty()
    is StreamChunk.ToolCallDelta -> toolNameDelta.isNotEmpty() || inputDelta.isNotEmpty()
    is StreamChunk.ImageDelta -> data.isNotEmpty()
    else -> false
}

fun StreamChunk.isImmediatePreviewBarrier(): Boolean = when (this) {
    is StreamChunk.Reset,
    is StreamChunk.ReasoningEnd,
    is StreamChunk.ToolCallIdAssigned,
    is StreamChunk.ToolCallEnd,
    is StreamChunk.ToolCallOutput,
    is StreamChunk.ServerToolStart,
    is StreamChunk.ServerToolInputEnd,
    is StreamChunk.ServerToolEnd,
    is StreamChunk.ImageSnapshot,
    is StreamChunk.ImageEnd -> true

    else -> false
}

internal fun List<UIMessage>.replaceLastMessage(newLast: UIMessage): List<UIMessage> {
    if (isEmpty()) return listOf(newLast)
    if (last() === newLast) return this
    val out = ArrayList<UIMessage>(size)
    for (i in 0 until lastIndex) {
        out.add(this[i])
    }
    out.add(newLast)
    return out
}

package me.rerere.rikkihub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.cli.AcpParts
import kotlin.time.Clock
import kotlin.time.Instant

internal const val CLI_FRAME_WINDOW_MS = 24L
private const val NO_DEADLINE = Long.MIN_VALUE

/**
 * File-level ACP text coalescing buffer (zero capture of `completeCliSegment` locals to keep
 * coroutine state machines compact on Android 16 Debug).
 *
 * Lock order across the entire CLI segment is strictly `session -> lock`:
 * - [offerText] acquires only [lock] to append into [AcpParts.TextRuns], releases [lock], and
 *   triggers an immediate first-frame flush (acquiring `session -> lock`) or wakes [pump].
 * - [flushLocked], [freezeLocked], [sealLocked], and [drainIntoLocked] run while holding
 *   [session] first and [lock] second, never suspending or acquiring [session] inside [lock].
 */
internal class CliFrameBuffer(
    private val session: ConversationSession,
    private val owner: Job?,
    private val lock: Any,
    private val publishDrainedLocked: (applyText: (UIMessage) -> UIMessage) -> Unit,
    private val windowMs: Long = CLI_FRAME_WINDOW_MS,
    private val monoNanos: () -> Long = System::nanoTime,
    private val wallNow: () -> Instant = { Clock.System.now() },
    private val awaitMs: suspend (Long) -> Unit = { ms -> delay(ms) },
) {
    internal enum class Phase { OPEN, FROZEN, SEALED }

    internal enum class OfferOutcome {
        /** Not an agent text/thought chunk; caller must drain and fold synchronously. */
        NON_TEXT,
        /** Text/thought chunk accepted into the buffer (or flushed immediately if first visible frame). */
        ACCEPTED,
        /** Buffer is FROZEN or SEALED; late text/thought chunk rejected. */
        REJECTED,
    }

    private val runs = AcpParts.TextRuns()
    private val wakeup = Channel<Unit>(Channel.CONFLATED)
    private var phase = Phase.OPEN
    private var firstVisibleFlushed = false
    private var deadlineNanos = NO_DEADLINE

    val drainToken: Any = Any()

    /**
     * Offers one ACP `session/update` to the text buffer.
     *
     * The very first visible text frame is always flushed immediately (establishing `publishedBy`
     * and `replyMessageId` before returning, closing the `runIsolatedRevision` + `markStopped`
     * race). Subsequent text chunks coalesce until the monotonic 24ms deadline fires.
     */
    fun offerText(update: JsonObject, now: Instant = wallNow()): OfferOutcome {
        var flushImmediately = false
        var signalPump = false
        synchronized(lock) {
            if (phase != Phase.OPEN) {
                val kind = (update["sessionUpdate"] as? JsonPrimitive)?.content
                return if (kind == "agent_message_chunk" || kind == "agent_thought_chunk") {
                    OfferOutcome.REJECTED
                } else {
                    OfferOutcome.NON_TEXT
                }
            }
            if (!runs.offer(update, now)) return OfferOutcome.NON_TEXT
            if (!runs.dirty) return OfferOutcome.ACCEPTED
            if (!firstVisibleFlushed) {
                flushImmediately = true
                deadlineNanos = NO_DEADLINE
            } else if (deadlineNanos == NO_DEADLINE) {
                deadlineNanos = monoNanos() + windowMs * 1_000_000L
                signalPump = true
            }
        }
        if (flushImmediately) {
            flushFromOutside()
        } else if (signalPump) {
            wakeup.trySend(Unit)
        }
        return OfferOutcome.ACCEPTED
    }

    /**
     * Caller MUST hold both [session] and [lock] (in `session -> lock` order).
     * Drains any buffered text runs through [publishDrainedLocked].
     */
    fun flushLocked(): Boolean {
        if (!runs.dirty) {
            deadlineNanos = NO_DEADLINE
            return false
        }
        deadlineNanos = NO_DEADLINE
        firstVisibleFlushed = true
        publishDrainedLocked { base -> runs.drainInto(base) }
        return true
    }

    /**
     * Linearization point invoked synchronously by [ConversationSession.markStopped] while holding
     * [session], BEFORE `stoppedJob` is set. Transitions `OPEN -> FROZEN`, rejecting all later
     * text chunks and draining already accepted text through the unstopped publish path.
     */
    fun freezeLocked() {
        synchronized(lock) {
            if (phase != Phase.OPEN) return
            phase = Phase.FROZEN
            deadlineNanos = NO_DEADLINE
            if (runs.dirty) {
                firstVisibleFlushed = true
                publishDrainedLocked { base -> runs.drainInto(base) }
            }
        }
        wakeup.close()
    }

    /**
     * Caller MUST hold [session] monitor.
     * Transitions `OPEN`/`FROZEN` -> `SEALED`, draining open text when [drainIfOpen] is true.
     * Sealing blocks only future [offerText] calls; post-prompt metadata/recovery `publish { ... }`
     * continues to work normally.
     */
    fun sealLocked(drainIfOpen: Boolean = true) {
        synchronized(lock) {
            val wasOpen = phase == Phase.OPEN
            phase = Phase.SEALED
            deadlineNanos = NO_DEADLINE
            if (wasOpen && drainIfOpen && runs.dirty) {
                firstVisibleFlushed = true
                publishDrainedLocked { base -> runs.drainInto(base) }
            } else {
                runs.clear()
            }
        }
        wakeup.close()
    }

    /** Synchronous flush barrier preserving `session -> lock` lock order. */
    fun flushFromOutside() {
        synchronized(session) {
            synchronized(lock) {
                if (phase == Phase.OPEN && (owner == null || owner.isActive) && !session.stopped(owner)) {
                    flushLocked()
                }
            }
        }
    }

    /**
     * Caller MUST hold both [session] and [lock]. Drains buffered text into [base] so a structural
     * event or external transform commits together with preceding text in a single publish.
     */
    fun drainIntoLocked(base: UIMessage): UIMessage {
        if (!runs.dirty) {
            deadlineNanos = NO_DEADLINE
            return base
        }
        deadlineNanos = NO_DEADLINE
        firstVisibleFlushed = true
        return runs.drainInto(base)
    }

    fun currentPhaseLocked(): Phase = phase

    internal fun installDrain(): Boolean {
        val job = owner ?: return true
        return session.installCliDrain(job, drainToken, ::freezeLocked)
    }

    suspend fun pump() {
        try {
            while (true) {
                val received = wakeup.receiveCatching()
                if (received.isClosed) break
                while (true) {
                    val waitMs = synchronized(lock) {
                        if (phase != Phase.OPEN) return@pump
                        if (!runs.dirty) {
                            deadlineNanos = NO_DEADLINE
                            return@synchronized -1L
                        }
                        val deadline = deadlineNanos
                        if (deadline == NO_DEADLINE) return@synchronized 0L
                        val remainingNanos = deadline - monoNanos()
                        if (remainingNanos <= 0L) 0L
                        else ((remainingNanos + 999_999L) / 1_000_000L).coerceAtLeast(1L)
                    }
                    if (waitMs < 0L) break
                    if (waitMs > 0L) {
                        awaitMs(waitMs)
                        continue
                    }
                    val keepGoing = synchronized(session) {
                        synchronized(lock) {
                            if (phase != Phase.OPEN || (owner != null && !owner.isActive) || session.stopped(owner)) {
                                false
                            } else {
                                val deadline = deadlineNanos
                                if (runs.dirty && (deadline == NO_DEADLINE || monoNanos() >= deadline)) {
                                    flushLocked()
                                }
                                runs.dirty
                            }
                        }
                    }
                    if (!keepGoing) break
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        }
    }

    /**
     * Runs [block] with this buffer registered on [session] and [pump] running as a structured
     * child coroutine. Always seals/drains, stops/joins the pump, and unregisters on exit.
     */
    suspend fun <T> runWithPump(block: suspend () -> T): T = coroutineScope {
        val registered = installDrain()
        if (!registered) {
            synchronized(session) { sealLocked(drainIfOpen = false) }
        }
        val pumpJob = if (registered) {
            launch(start = CoroutineStart.UNDISPATCHED) { pump() }
        } else null
        try {
            block()
        } finally {
            withContext(NonCancellable) {
                try {
                    synchronized(session) { sealLocked(drainIfOpen = true) }
                } finally {
                    pumpJob?.cancel()
                    pumpJob?.join()
                    session.removeCliDrain(drainToken)
                }
            }
        }
    }
}

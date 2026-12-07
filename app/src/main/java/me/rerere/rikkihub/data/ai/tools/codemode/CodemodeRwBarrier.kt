package me.rerere.rikkihub.data.ai.tools.codemode

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Marks a coroutine that already holds a parent [CodemodeRwBarrier] exclusive permit
 * (e.g., a writable nested subagent) so its child tool calls inherit the permit without
 * re-entering the barrier and self-deadlocking.
 */
internal class CodemodeExclusivePermitElement(
    val barrierId: Long,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CodemodeExclusivePermitElement>
}

/**
 * Marks that the current coroutine is inside a Codemode script call stack,
 * preventing nested `subagent -> codemode` indirect recursion.
 */
object CodemodeExecutionElement : AbstractCoroutineContextElement(Key) {
    object Key : CoroutineContext.Key<CodemodeExecutionElement>
}

/**
 * Strict FIFO Readers-Writer barrier for nested tool execution inside a single Codemode script.
 *
 * - Contiguous read-only calls run concurrently up to [maxParallelReaders].
 * - An arriving exclusive/write call waits until all earlier reads complete, then runs alone
 *   while blocking later reads and writes until it finishes (`read1 -> writeA -> read2` never overlap).
 * - Writable subagents acquire the exclusive permit once and propagate [CodemodeExclusivePermitElement]
 *   so child writes execute under the inherited permit without re-acquiring the barrier.
 * - Read-only subagents run under a read permit additionally capped by [subagentSemaphore].
 */
class CodemodeRwBarrier(
    maxParallelReaders: Int = 4,
    maxConcurrentReadOnlySubagents: Int = 2,
) {
    private val barrierId = nextBarrierId.incrementAndGet()
    private val readerSlots = Semaphore(maxParallelReaders.coerceAtLeast(1))
    private val subagentSemaphore = Semaphore(maxConcurrentReadOnlySubagents.coerceAtLeast(1))

    private sealed class Waiter {
        val granted = CompletableDeferred<Unit>()
        var cancelled = false
        class Reader : Waiter()
        class Writer : Waiter()
    }

    private val stateLock = ReentrantLock()
    private val queue = ArrayDeque<Waiter>()
    private var activeReaders = 0
    private var activeWriter = false

    suspend fun <T> withReadPermit(block: suspend () -> T): T {
        if (currentCoroutineContext()[CodemodeExclusivePermitElement]?.barrierId == barrierId) {
            return block()
        }
        val waiter = Waiter.Reader()
        enqueueAndTryGrant(waiter)
        try {
            awaitGrantOrCancel(waiter)
            return readerSlots.withPermit { block() }
        } finally {
            releaseReadIfGranted(waiter)
        }
    }

    suspend fun <T> withWritePermit(block: suspend () -> T): T {
        if (currentCoroutineContext()[CodemodeExclusivePermitElement]?.barrierId == barrierId) {
            return block()
        }
        val waiter = Waiter.Writer()
        enqueueAndTryGrant(waiter)
        try {
            awaitGrantOrCancel(waiter)
            return withContext(CodemodeExclusivePermitElement(barrierId)) { block() }
        } finally {
            releaseWriteIfGranted(waiter)
        }
    }

    suspend fun <T> withReadOnlySubagentPermit(block: suspend () -> T): T =
        withReadPermit {
            subagentSemaphore.withPermit { block() }
        }

    private fun enqueueAndTryGrant(waiter: Waiter) {
        stateLock.withLock {
            queue.addLast(waiter)
            drainQueueLocked()
        }
    }

    private suspend fun awaitGrantOrCancel(waiter: Waiter) {
        try {
            waiter.granted.await()
        } catch (t: Throwable) {
            stateLock.withLock {
                if (!waiter.granted.isCompleted) {
                    waiter.cancelled = true
                    queue.remove(waiter)
                    drainQueueLocked()
                }
            }
            throw t
        }
    }

    private fun releaseReadIfGranted(waiter: Waiter) {
        if (!waiter.granted.isCompleted) return
        stateLock.withLock {
            if (!waiter.cancelled) {
                waiter.cancelled = true
                activeReaders = (activeReaders - 1).coerceAtLeast(0)
                drainQueueLocked()
            }
        }
    }

    private fun releaseWriteIfGranted(waiter: Waiter) {
        if (!waiter.granted.isCompleted) return
        stateLock.withLock {
            if (!waiter.cancelled) {
                waiter.cancelled = true
                activeWriter = false
                drainQueueLocked()
            }
        }
    }

    private fun drainQueueLocked() {
        while (queue.isNotEmpty()) {
            val head = queue.first()
            if (head.cancelled) {
                queue.removeFirst()
                continue
            }
            when (head) {
                is Waiter.Reader -> {
                    if (activeWriter) return
                    queue.removeFirst()
                    activeReaders++
                    head.granted.complete(Unit)
                }
                is Waiter.Writer -> {
                    if (activeWriter || activeReaders > 0) return
                    queue.removeFirst()
                    activeWriter = true
                    head.granted.complete(Unit)
                    return
                }
            }
        }
    }

    companion object {
        private val nextBarrierId = java.util.concurrent.atomic.AtomicLong(0L)
    }
}

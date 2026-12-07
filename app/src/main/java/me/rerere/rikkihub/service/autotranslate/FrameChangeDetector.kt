package me.rerere.rikkihub.service.autotranslate

import kotlin.math.abs

internal data class FrameHash(
    val hi: Long,
    val lo: Long,
    val meanLuma: Int,
    val quadLuma: Int,
) {
    fun hammingDistance(other: FrameHash): Int =
        java.lang.Long.bitCount(hi xor other.hi) + java.lang.Long.bitCount(lo xor other.lo)

    fun maxQuadLumaDiff(other: FrameHash): Int {
        var maxDiff = 0
        for (shift in 0..24 step 8) {
            val a = (quadLuma ushr shift) and 0xFF
            val b = (other.quadLuma ushr shift) and 0xFF
            val d = abs(a - b)
            if (d > maxDiff) maxDiff = d
        }
        return maxDiff
    }

    fun isSimilar(other: FrameHash): Boolean =
        hammingDistance(other) <= SIMILAR_MAX_HAMMING &&
            abs(meanLuma - other.meanLuma) <= SIMILAR_MAX_LUMA_DIFF &&
            maxQuadLumaDiff(other) <= SIMILAR_MAX_QUAD_DIFF

    fun isDifferent(other: FrameHash): Boolean =
        hammingDistance(other) >= DIFFERENT_MIN_HAMMING ||
            abs(meanLuma - other.meanLuma) >= DIFFERENT_MIN_LUMA_DIFF ||
            maxQuadLumaDiff(other) >= DIFFERENT_MIN_QUAD_DIFF

    companion object {
        const val GRID_COLS = 9
        const val GRID_ROWS = 16
        const val SIMILAR_MAX_HAMMING = 3
        const val DIFFERENT_MIN_HAMMING = 5
        const val SIMILAR_MAX_LUMA_DIFF = 6
        const val DIFFERENT_MIN_LUMA_DIFF = 10
        const val SIMILAR_MAX_QUAD_DIFF = 8
        const val DIFFERENT_MIN_QUAD_DIFF = 14

        /**
         * Computes a 128-bit vertical-dense horizontal gradient dHash (9x16 grayscale grid)
         * plus global mean luma and 2x2 quadrant mean lumas from ARGB_8888 pixels.
         */
        fun compute(pixels: IntArray, width: Int, height: Int): FrameHash {
            require(width > 0 && height > 0) { "Frame dimensions must be positive" }
            require(pixels.size >= width * height) { "Pixel buffer too small" }

            val grid = IntArray(GRID_COLS * GRID_ROWS)
            var totalLuma = 0L
            val quadSums = LongArray(4)
            val quadCounts = IntArray(4)

            for (gy in 0 until GRID_ROWS) {
                val y0 = (gy * height) / GRID_ROWS
                val y1 = (((gy + 1) * height) / GRID_ROWS).coerceAtLeast(y0 + 1).coerceAtMost(height)
                val qRow = if (gy < GRID_ROWS / 2) 0 else 2
                for (gx in 0 until GRID_COLS) {
                    val x0 = (gx * width) / GRID_COLS
                    val x1 = (((gx + 1) * width) / GRID_COLS).coerceAtLeast(x0 + 1).coerceAtMost(width)
                    val qIdx = qRow + if (gx < GRID_COLS / 2) 0 else 1

                    var sum = 0L
                    var count = 0
                    val stepY = ((y1 - y0) / 4).coerceAtLeast(1)
                    val stepX = ((x1 - x0) / 4).coerceAtLeast(1)
                    var y = y0
                    while (y < y1) {
                        val rowOff = y * width
                        var x = x0
                        while (x < x1) {
                            val argb = pixels[rowOff + x]
                            val r = (argb ushr 16) and 0xFF
                            val g = (argb ushr 8) and 0xFF
                            val b = argb and 0xFF
                            sum += ((77 * r + 150 * g + 29 * b) ushr 8)
                            count++
                            x += stepX
                        }
                        y += stepY
                    }
                    val cellLuma = if (count > 0) (sum / count).toInt() else 0
                    grid[gy * GRID_COLS + gx] = cellLuma
                    totalLuma += cellLuma
                    quadSums[qIdx] += cellLuma
                    quadCounts[qIdx]++
                }
            }

            var hi = 0L
            var lo = 0L
            var bitIdx = 0
            for (gy in 0 until GRID_ROWS) {
                val rowOff = gy * GRID_COLS
                for (gx in 0 until (GRID_COLS - 1)) {
                    val bit = if (grid[rowOff + gx] > grid[rowOff + gx + 1]) 1L else 0L
                    if (bit != 0L) {
                        if (bitIdx < 64) {
                            hi = hi or (1L shl bitIdx)
                        } else {
                            lo = lo or (1L shl (bitIdx - 64))
                        }
                    }
                    bitIdx++
                }
            }

            val mean = (totalLuma / (GRID_COLS * GRID_ROWS)).toInt().coerceIn(0, 255)
            var packedQuad = 0
            for (i in 0 until 4) {
                val qMean = if (quadCounts[i] > 0) (quadSums[i] / quadCounts[i]).toInt().coerceIn(0, 255) else 0
                packedQuad = packedQuad or (qMean shl (i * 8))
            }
            return FrameHash(hi = hi, lo = lo, meanLuma = mean, quadLuma = packedQuad)
        }
    }
}

internal sealed interface FrameDecision {
    data object KeepInFlight : FrameDecision
    data class CancelInFlightAndWait(val newFrameEpoch: Long) : FrameDecision
    data object SkipUnchanged : FrameDecision
    data object RestoreCommitted : FrameDecision
    data object Backoff : FrameDecision
    data object ClearStaleAndWait : FrameDecision
    data object WaitStabilize : FrameDecision
    data class Process(val frameEpoch: Long) : FrameDecision
}

/**
 * Dual-baseline stability & change detector:
 * - Compares against `lastSampledHash` (stability) and `lastCommittedHash` (real change) so `A -> B -> B`
 *   is never missed.
 * - Handles `A -> B -> A` cleanly by tracking `overlayVisibleForCommitted` and emitting [FrameDecision.RestoreCommitted]
 *   instead of leaving the overlay permanently blank.
 * - Enforces at most one in-flight job, advancing [frameEpoch] immediately whenever a candidate is invalidated
 *   or replaced so stale async results can never overwrite newer frames.
 */
internal class FrameChangeDetector(
    private val initialBackoffMs: Long = 3_000L,
    private val maxBackoffMs: Long = 15_000L,
) {
    private var lastSampledHash: FrameHash? = null
    private var lastCommittedHash: FrameHash? = null
    private var overlayVisibleForCommitted: Boolean = false
    private var inFlightHash: FrameHash? = null
    private var failedHash: FrameHash? = null
    private var consecutiveFailures: Int = 0
    private var nextRetryAtMs: Long = 0L

    var frameEpoch: Long = 0L
        private set

    fun evaluate(currentHash: FrameHash, nowMs: Long, hasCommittedSnapshot: Boolean): FrameDecision {
        // 1. If a recognition/translation job is currently in flight
        val activeInFlight = inFlightHash
        if (activeInFlight != null) {
            return if (currentHash.isDifferent(activeInFlight)) {
                frameEpoch++
                inFlightHash = null
                overlayVisibleForCommitted = false
                lastSampledHash = currentHash
                FrameDecision.CancelInFlightAndWait(frameEpoch)
            } else {
                lastSampledHash = currentHash
                FrameDecision.KeepInFlight
            }
        }

        // 2. If screen matches the last fully committed frame
        val committed = lastCommittedHash
        if (committed != null && !currentHash.isDifferent(committed)) {
            lastSampledHash = currentHash
            if (overlayVisibleForCommitted) {
                return FrameDecision.SkipUnchanged
            }
            if (hasCommittedSnapshot) {
                overlayVisibleForCommitted = true
                return FrameDecision.RestoreCommitted
            }
            // Committed snapshot no longer available; fall through as fresh frame
            lastCommittedHash = null
        }

        // 3. Failure backoff check (micro-jitter within similarity does not reset backoff)
        val failed = failedHash
        if (failed != null) {
            if (!currentHash.isDifferent(failed)) {
                if (nowMs < nextRetryAtMs) {
                    lastSampledHash = currentHash
                    return FrameDecision.Backoff
                }
                val prevSampled = lastSampledHash
                lastSampledHash = currentHash
                if (prevSampled != null && currentHash.isSimilar(prevSampled)) {
                    frameEpoch++
                    inFlightHash = currentHash
                    return FrameDecision.Process(frameEpoch)
                }
                return FrameDecision.WaitStabilize
            } else {
                // Screen genuinely moved to a new scene; clear failure backoff
                failedHash = null
                consecutiveFailures = 0
                nextRetryAtMs = 0L
            }
        }

        // 4. Unified stability gate (handles initial double-sample and A -> B -> B)
        val prevSampled = lastSampledHash
        lastSampledHash = currentHash
        if (prevSampled != null && currentHash.isSimilar(prevSampled)) {
            frameEpoch++
            inFlightHash = currentHash
            return FrameDecision.Process(frameEpoch)
        }

        if (overlayVisibleForCommitted) {
            overlayVisibleForCommitted = false
            return FrameDecision.ClearStaleAndWait
        }
        return FrameDecision.WaitStabilize
    }

    fun markCommitted(hash: FrameHash, expectedFrameEpoch: Long): Boolean {
        if (expectedFrameEpoch != frameEpoch) return false
        inFlightHash = null
        failedHash = null
        consecutiveFailures = 0
        nextRetryAtMs = 0L
        lastCommittedHash = hash
        overlayVisibleForCommitted = true
        return true
    }

    fun markFailed(hash: FrameHash, expectedFrameEpoch: Long, nowMs: Long): Boolean {
        if (expectedFrameEpoch != frameEpoch) return false
        inFlightHash = null
        val sameFailed = failedHash?.let { !hash.isDifferent(it) } == true
        consecutiveFailures = if (sameFailed) (consecutiveFailures + 1).coerceAtMost(8) else 1
        failedHash = hash
        val shift = (consecutiveFailures - 1).coerceIn(0, 4)
        val backoff = (initialBackoffMs shl shift).coerceAtMost(maxBackoffMs)
        nextRetryAtMs = nowMs + backoff
        return true
    }

    /**
     * Advances [frameEpoch] and invalidates any in-flight job & overlay visibility while preserving
     * full reset semantics (used on re-select, pause, rotation, config change).
     */
    fun reset(): Long {
        frameEpoch++
        lastSampledHash = null
        lastCommittedHash = null
        overlayVisibleForCommitted = false
        inFlightHash = null
        failedHash = null
        consecutiveFailures = 0
        nextRetryAtMs = 0L
        return frameEpoch
    }

    fun hasSeenSample(): Boolean = lastSampledHash != null
}

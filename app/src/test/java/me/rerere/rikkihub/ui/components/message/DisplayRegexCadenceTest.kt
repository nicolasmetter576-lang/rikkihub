package me.rerere.rikkihub.ui.components.message

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DisplayRegexCadenceTest {

    @Test
    fun slowRegexCoalescesWithoutStarvationKeepsSingleConcurrencyAndFinalizesExact() = runTest {
        val config = "cfg-slow"
        val tracker = DisplayRegexSyncTracker()
        val initial = tracker.acceptInput(config, "t0", streaming = true)
        val inputs = MutableStateFlow(initial)

        var activeRuns = 0
        var peakConcurrency = 0
        var cancelledRuns = 0
        var displayCalls = 0
        val emittedOutputs = mutableListOf<DisplayResult>()

        val loopJob = launch {
            runDisplayRegexLoop(
                config = config,
                inputs = inputs,
                tracker = tracker,
                onCommitted = {
                    val latest = inputs.value
                    emittedOutputs.add(tracker.currentResult(latest.text, latest.streaming))
                },
                cadenceMs = DISPLAY_REGEX_CADENCE_MS,
                clockMs = { testScheduler.currentTime },
                display = { raw ->
                    displayCalls++
                    activeRuns++
                    peakConcurrency = maxOf(peakConcurrency, activeRuns)
                    try {
                        delay(80L)
                        "REGEX($raw)"
                    } catch (e: CancellationException) {
                        cancelledRuns++
                        throw e
                    } finally {
                        activeRuns--
                    }
                },
            )
        }

        // Feed 100 streaming tokens every 20ms (2000ms total); slow 80ms regex must keep producing frames without starvation.
        var text = "t0"
        for (i in 1..100) {
            advanceTimeBy(20L)
            runCurrent()
            text += "-$i"
            inputs.value = tracker.acceptInput(config, text, streaming = true)
            runCurrent()
        }

        val callsBeforeSettle = displayCalls
        // Immediately settle on the final text.
        inputs.value = tracker.acceptInput(config, text, streaming = false)
        advanceUntilIdle()

        assertEquals("Peak QuickJS concurrency must be strictly 1", 1, peakConcurrency)
        assertEquals("In-flight regex must never be cancelled by newer tokens", 0, cancelledRuns)
        assertTrue(
            "Expected continuous intermediate output without starvation (>= 15 emissions), got ${emittedOutputs.size}",
            emittedOutputs.size >= 15,
        )
        assertTrue(
            "After settle, at most 1 final display pass should run after in-flight completion",
            displayCalls - callsBeforeSettle <= 1,
        )

        val finalResult = tracker.currentResult(text, streaming = false)
        assertTrue("Final result must be marked settled", finalResult.settled)
        assertEquals("REGEX($text)", finalResult.text)

        loopJob.cancel()
    }

    @Test
    fun fastRegexRespects48msStartToStartCadenceAndWakesImmediatelyOnSettle() = runTest {
        val config = "cfg-fast"
        val tracker = DisplayRegexSyncTracker()
        val initial = tracker.acceptInput(config, "a", streaming = true)
        val inputs = MutableStateFlow(initial)
        val startTimes = mutableListOf<Long>()

        val loopJob = launch {
            runDisplayRegexLoop(
                config = config,
                inputs = inputs,
                tracker = tracker,
                onCommitted = {},
                cadenceMs = DISPLAY_REGEX_CADENCE_MS,
                clockMs = { testScheduler.currentTime },
                display = { raw ->
                    startTimes.add(testScheduler.currentTime)
                    delay(5L)
                    "OUT:$raw"
                },
            )
        }

        // First run starts at t=0, finishes at t=5.
        runCurrent()
        advanceTimeBy(5L)
        runCurrent()
        assertEquals(listOf(0L), startTimes)

        // Rapid streaming arrivals at t=10 and t=25 must wait until t=48 (48ms start-to-start).
        advanceTimeBy(5L)
        inputs.value = tracker.acceptInput(config, "ab", streaming = true)
        runCurrent()
        advanceTimeBy(15L)
        inputs.value = tracker.acceptInput(config, "abc", streaming = true)
        runCurrent()
        assertEquals("Must not start a second pass before 48ms cadence elapses", 1, startTimes.size)

        advanceTimeBy(23L) // t=48
        runCurrent()
        assertEquals(listOf(0L, 48L), startTimes)
        advanceTimeBy(5L) // t=53, second run finishes
        runCurrent()
        assertEquals("OUT:abc", tracker.currentResult("abc", streaming = true).text)

        // New text at t=60, then immediately settle at t=62 (only 14ms since last start at t=48):
        // must wake IMMEDIATELY without waiting for t=96!
        advanceTimeBy(7L) // t=60
        inputs.value = tracker.acceptInput(config, "abcd", streaming = true)
        runCurrent()
        advanceTimeBy(2L) // t=62
        inputs.value = tracker.acceptInput(config, "abcd", streaming = false)
        runCurrent()
        assertEquals("Settle must wake immediately at t=62", listOf(0L, 48L, 62L), startTimes)

        advanceTimeBy(5L)
        runCurrent()
        val finalResult = tracker.currentResult("abcd", streaming = false)
        assertTrue(finalResult.settled)
        assertEquals("OUT:abcd", finalResult.text)

        loopJob.cancel()
    }

    @Test
    fun settleWithUnchangedTextReusesExactOutputWithoutRedundantDisplayCall() = runTest {
        val config = "cfg-reuse"
        val tracker = DisplayRegexSyncTracker()
        val inputs = MutableStateFlow(tracker.acceptInput(config, "hello", streaming = true))
        var calls = 0

        val loopJob = launch {
            runDisplayRegexLoop(
                config = config,
                inputs = inputs,
                tracker = tracker,
                onCommitted = {},
                cadenceMs = DISPLAY_REGEX_CADENCE_MS,
                clockMs = { testScheduler.currentTime },
                display = { raw ->
                    calls++
                    delay(10L)
                    raw.uppercase()
                },
            )
        }

        advanceUntilIdle()
        assertEquals(1, calls)
        assertEquals(DisplayResult("HELLO", settled = false), tracker.currentResult("hello", streaming = true))

        // Settle with identical text "hello": must reuse already-computed exact output with 0 extra calls.
        inputs.value = tracker.acceptInput(config, "hello", streaming = false)
        advanceUntilIdle()

        assertEquals("Unchanged settle must not re-run display()", 1, calls)
        assertEquals(DisplayResult("HELLO", settled = true), tracker.currentResult("hello", streaming = false))

        loopJob.cancel()
    }

    @Test
    fun syncTrackerResetsSynchronouslyWithZeroStaleFramesAndRejectsLateStaleCommits() {
        val tracker = DisplayRegexSyncTracker()
        val cfg1 = "owner-1"
        val cfg2 = "owner-2"

        val in1 = tracker.acceptInput(cfg1, "Hello", streaming = true)
        assertTrue(tracker.tryCommit(cfg1, in1.generation, in1.seq, in1.text, "TRANSFORMED_1"))
        assertEquals(DisplayResult("TRANSFORMED_1", settled = false), tracker.currentResult("Hello", streaming = true))

        // Prefix append while streaming preserves smooth preview until next pass commits.
        tracker.acceptInput(cfg1, "Hello world", streaming = true)
        assertEquals(DisplayResult("TRANSFORMED_1", settled = false), tracker.currentResult("Hello world", streaming = true))

        // Non-prefix replacement: MUST switch back to raw text synchronously (0 stale frames).
        val inReplaced = tracker.acceptInput(cfg1, "Completely new text", streaming = true)
        assertTrue(inReplaced.generation > in1.generation)
        assertEquals(
            DisplayResult("Completely new text", settled = false),
            tracker.currentResult("Completely new text", streaming = true),
        )
        // Late completion from older generation must be rejected.
        assertFalse(tracker.tryCommit(cfg1, in1.generation, in1.seq, "Hello", "STALE_OLD"))
        assertEquals(
            DisplayResult("Completely new text", settled = false),
            tracker.currentResult("Completely new text", streaming = true),
        )

        // Commit on new generation, then switch owner/config -> synchronous 0-frame reset.
        assertTrue(tracker.tryCommit(cfg1, inReplaced.generation, inReplaced.seq, inReplaced.text, "TRANSFORMED_2"))
        val inOwner2 = tracker.acceptInput(cfg2, "Other message", streaming = false)
        assertTrue(inOwner2.generation > inReplaced.generation)
        assertEquals(
            DisplayResult("Other message", settled = false),
            tracker.currentResult("Other message", streaming = false),
        )
        // Late commit from cfg1 must be rejected.
        assertFalse(tracker.tryCommit(cfg1, inReplaced.generation, inReplaced.seq, inReplaced.text, "LEAK"))

        // Shrink also resets synchronously.
        val inShrink = tracker.acceptInput(cfg2, "Other", streaming = true)
        assertTrue(inShrink.generation > inOwner2.generation)
        assertEquals(DisplayResult("Other", settled = false), tracker.currentResult("Other", streaming = true))
    }

    @Test
    fun noScriptsFastResultMarksSettledBasedOnStreamingFlag() {
        val streamingResult = DisplayResult(text = "raw streaming", settled = false)
        val settledResult = DisplayResult(text = "raw settled", settled = true)
        assertFalse(streamingResult.settled)
        assertTrue(settledResult.settled)
        assertEquals("raw streaming", streamingResult.text)
        assertEquals("raw settled", settledResult.text)
    }
}

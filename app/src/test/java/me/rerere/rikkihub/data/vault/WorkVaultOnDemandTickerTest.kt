package me.rerere.rikkihub.data.vault

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies S3 on-demand scheduling in [WorkVault]:
 * - 0 refresh ticks when the vault is empty or has no eligible `continuous` links.
 * - Pending `ONCE` links still recover once on startup without starting a 45s polling loop.
 * - Adding a `continuous` link activates 45s ticks; pausing or removing it stops the ticker immediately.
 * - Stopping the ticker never cancels an in-flight refresh commit.
 * - `clean()` runs on a content-gated hourly due timer, coalesces edits without pushing back the deadline,
 *   and cancels cleanly when the vault becomes empty.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WorkVaultOnDemandTickerTest {

    private fun entry(
        id: String = UUID.randomUUID().toString(),
        name: String = "doc.md",
        trashed: Boolean = false,
        links: List<VaultLink> = emptyList(),
    ): VaultEntry = VaultEntry(
        id = id,
        parentId = null,
        name = name,
        folder = false,
        createdAt = 1_000L,
        modifiedAt = 1_000L,
        trashed = trashed,
        versions = listOf(
            VaultVersion(
                id = UUID.randomUUID().toString(),
                createdAt = 1_000L,
                size = 4L,
                hash = "a".repeat(64),
                chunks = listOf("a".repeat(64)),
                source = "user",
                number = 1,
            ),
        ),
        links = links,
    )

    private fun link(
        mode: VaultMode,
        status: LinkStatus = LinkStatus.SYNCED,
        incoming: VaultVersion? = null,
        propagateDelete: Boolean = false,
    ): VaultLink = VaultLink(
        id = UUID.randomUUID().toString(),
        workspaceId = "ws-1",
        path = "notes/doc.md",
        mode = mode,
        identity = "id-1",
        base = "a".repeat(64),
        status = status,
        incoming = incoming,
        propagateDelete = propagateDelete,
    )

    @Test
    fun emptyVaultAndNonContinuousVaultHaveZero45sTicksOver24Hours() = runTest {
        val state = MutableStateFlow(VaultState())
        val refreshes = AtomicInteger(0)
        val cleans = AtomicInteger(0)
        val controller = VaultMaintenanceController(
            scope = this,
            stateFlow = state,
            onRefresh = { refreshes.incrementAndGet() },
            onClean = { cleans.incrementAndGet() },
            clock = { testScheduler.currentTime },
        )
        try {
            controller.start()
            runCurrent()

            // Empty vault over 24h -> 0 refresh ticks, 0 clean runs.
            advanceTimeBy(24L * 3_600_000L)
            runCurrent()
            assertEquals(0, refreshes.get())
            assertEquals(0, cleans.get())

            // Non-empty vault with only COPY and synced ONCE links -> STILL 0 refresh ticks over 24h.
            state.value = VaultState(
                entries = listOf(
                    entry(links = listOf(link(VaultMode.COPY), link(VaultMode.ONCE, LinkStatus.SYNCED))),
                ),
            )
            runCurrent()
            advanceTimeBy(24L * 3_600_000L)
            runCurrent()
            assertEquals(0, refreshes.get())
            assertEquals(24, cleans.get())
        } finally {
            controller.stop()
        }
    }

    @Test
    fun pendingOnceLinkRunsOnceOnStartupRecoveryWithout45sPolling() = runTest {
        val state = MutableStateFlow(
            VaultState(
                entries = listOf(
                    entry(links = listOf(link(VaultMode.ONCE, LinkStatus.PENDING))),
                ),
            ),
        )
        val refreshes = AtomicInteger(0)
        val controller = VaultMaintenanceController(
            scope = this,
            stateFlow = state,
            onRefresh = { refreshes.incrementAndGet() },
            onClean = {},
            clock = { testScheduler.currentTime },
        )
        try {
            assertFalse(state.value.hasEligibleContinuousLinks())
            assertTrue(state.value.hasPendingOnceLinks())
            controller.start()
            runCurrent()
            assertEquals("pending ONCE link must recover once on startup", 1, refreshes.get())

            // Advancing 24h must NOT poll ONCE links every 45s.
            advanceTimeBy(24L * 3_600_000L)
            runCurrent()
            assertEquals(1, refreshes.get())
        } finally {
            controller.stop()
        }
    }

    @Test
    fun continuousLinkActivates45sTickerAndPausingOrRemovingStopsIt() = runTest {
        val docId = UUID.randomUUID().toString()
        val state = MutableStateFlow(VaultState(entries = listOf(entry(id = docId))))
        val refreshes = AtomicInteger(0)
        val controller = VaultMaintenanceController(
            scope = this,
            stateFlow = state,
            onRefresh = { refreshes.incrementAndGet() },
            onClean = {},
            clock = { testScheduler.currentTime },
        )
        try {
            controller.start()
            runCurrent()

            // No continuous link yet -> 0 ticks over 5 minutes.
            advanceTimeBy(5L * 60_000L)
            runCurrent()
            assertEquals(0, refreshes.get())

            // Add a continuous TWO_WAY link -> ticks fire every 45s.
            val continuous = link(VaultMode.TWO_WAY, LinkStatus.SYNCED)
            state.value = VaultState(entries = listOf(entry(id = docId, links = listOf(continuous))))
            runCurrent()
            advanceTimeBy(135_000L)
            runCurrent()
            assertEquals(3, refreshes.get())

            // Pause link (CONFLICT) -> ticker stops completely.
            state.value = VaultState(
                entries = listOf(entry(id = docId, links = listOf(continuous.copy(status = LinkStatus.CONFLICT)))),
            )
            runCurrent()
            advanceTimeBy(10L * 60_000L)
            runCurrent()
            assertEquals(3, refreshes.get())

            // Resume link -> ticker resumes.
            state.value = VaultState(entries = listOf(entry(id = docId, links = listOf(continuous))))
            runCurrent()
            advanceTimeBy(45_000L)
            runCurrent()
            assertEquals(4, refreshes.get())

            // Remove link -> ticker stops again.
            state.value = VaultState(entries = listOf(entry(id = docId, links = emptyList())))
            runCurrent()
            advanceTimeBy(10L * 60_000L)
            runCurrent()
            assertEquals(4, refreshes.get())
        } finally {
            controller.stop()
        }
    }

    @Test
    fun stoppingContinuousTickerDoesNotCancelInFlightRefresh() = runTest {
        val startedRefresh = CompletableDeferred<Unit>()
        val releaseRefresh = CompletableDeferred<Unit>()
        val completedRefresh = AtomicBoolean(false)
        val state = MutableStateFlow(
            VaultState(entries = listOf(entry(links = listOf(link(VaultMode.PUBLISH, LinkStatus.SYNCED))))),
        )
        val controller = VaultMaintenanceController(
            scope = this,
            stateFlow = state,
            onRefresh = {
                startedRefresh.complete(Unit)
                releaseRefresh.await()
                completedRefresh.set(true)
            },
            onClean = {},
            clock = { testScheduler.currentTime },
        )
        try {
            controller.start()
            runCurrent()
            advanceTimeBy(45_000L)
            runCurrent()
            assertTrue(startedRefresh.isCompleted)

            // Remove continuous link while refresh is mid-flight: upstream ticker stops, in-flight commit finishes.
            state.value = VaultState()
            runCurrent()
            releaseRefresh.complete(Unit)
            runCurrent()
            assertTrue("in-flight refresh must not be cancelled when ticker turns off", completedRefresh.get())
        } finally {
            controller.stop()
        }
    }

    @Test
    fun cleanSchedulerRunsOnContentCoalescesEditsAndCancelsWhenEmpty() = runTest {
        val state = MutableStateFlow(VaultState())
        val cleans = AtomicInteger(0)
        val controller = VaultMaintenanceController(
            scope = this,
            stateFlow = state,
            onRefresh = {},
            onClean = { cleans.incrementAndGet() },
            clock = { testScheduler.currentTime },
        )
        try {
            controller.start()
            runCurrent()

            // Stay empty for 2 hours -> 0 cleans.
            advanceTimeBy(2L * 3_600_000L)
            runCurrent()
            assertEquals(0, cleans.get())

            // Become non-empty at t = 2h -> clean scheduled for t = 2h + 45s.
            val docId = UUID.randomUUID().toString()
            state.value = VaultState(entries = listOf(entry(id = docId, name = "v1.md")))
            runCurrent()

            // Multiple edits within the 45s window must coalesce and NOT push back the deadline.
            advanceTimeBy(20_000L)
            runCurrent()
            repeat(5) { idx ->
                state.value = VaultState(entries = listOf(entry(id = docId, name = "v${idx + 2}.md")))
                runCurrent()
                advanceTimeBy(1_000L)
                runCurrent()
            }
            // Only 20s remain to reach the original 45s deadline (20s + 5s + 20s = 45s).
            advanceTimeBy(20_000L)
            runCurrent()
            assertEquals("first clean must fire at original 45s deadline despite intervening edits", 1, cleans.get())

            // Subsequent clean runs hourly even with edits in between.
            advanceTimeBy(30L * 60_000L)
            state.value = VaultState(entries = listOf(entry(id = docId, name = "mid-hour.md")))
            runCurrent()
            assertEquals(1, cleans.get())
            advanceTimeBy(30L * 60_000L)
            runCurrent()
            assertEquals(2, cleans.get())

            // Emptying the vault cancels the scheduled hourly clean timer.
            state.value = VaultState()
            runCurrent()
            advanceTimeBy(5L * 3_600_000L)
            runCurrent()
            assertEquals(2, cleans.get())
        } finally {
            controller.stop()
        }
    }
}

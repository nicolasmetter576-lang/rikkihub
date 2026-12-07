package me.rerere.rikkihub.ui.pages.extensions.workspace

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.rerere.workspace.WorkspaceTextSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Group 5 (1B-6) regression tests for remote editor polling conflict/adopt state machine.
 */
class WorkspaceFileEditorRemotePollTest {
    private val rev1 = "1".repeat(64)
    private val rev2 = "2".repeat(64)

    private fun state(
        loading: Boolean = false,
        loadError: Boolean = false,
        saving: Boolean = false,
        editable: Boolean = true,
        chapterLocked: Boolean = false,
        loadedFileMatches: Boolean = true,
        validBaseline: Boolean = true,
        dirty: Boolean = false,
        baselineRevision: String? = rev1,
        revisionEpoch: Long = 1L,
        autoSavePaused: Boolean = false,
    ) = RemoteEditorPollState(
        loading = loading,
        loadError = loadError,
        saving = saving,
        editable = editable,
        chapterLocked = chapterLocked,
        loadedFileMatches = loadedFileMatches,
        validBaseline = validBaseline,
        dirty = dirty,
        baselineRevision = baselineRevision,
        revisionEpoch = revisionEpoch,
        autoSavePaused = autoSavePaused,
    )

    @Test
    fun `1B-6 pollRemoteEditorOnce rethrows CancellationException without triggering conflict`() = runBlocking {
        var conflicts = 0
        var adopts = 0
        try {
            pollRemoteEditorOnce(
                snapshotState = { state(dirty = true) },
                checkChanged = { throw CancellationException("cancelled poll") },
                onAdoptClean = { adopts++ },
                onConflict = { conflicts++ },
            )
            fail("Expected CancellationException to propagate")
        } catch (_: CancellationException) {
            // expected
        }
        assertEquals(0, conflicts)
        assertEquals(0, adopts)
    }

    @Test
    fun `1B-6 pollRemoteEditorOnce skips false conflict when autosave advances baseline mid-poll`() = runBlocking {
        var current = state(dirty = true, baselineRevision = rev1, revisionEpoch = 1L)
        var conflicts = 0
        var adopts = 0

        pollRemoteEditorOnce(
            snapshotState = { current },
            checkChanged = { expected ->
                assertEquals(rev1, expected)
                // Simulate local autosave completing while poll was in flight.
                current = current.copy(baselineRevision = rev2, revisionEpoch = 3L)
                WorkspaceTextSnapshot("autosaved text", rev2)
            },
            onAdoptClean = { adopts++ },
            onConflict = { conflicts++ },
        )

        assertEquals(0, conflicts)
        assertEquals(0, adopts)
    }

    @Test
    fun `1B-6 pollRemoteEditorOnce skips false conflict on R1-R2-R1 ABA edit via revisionEpoch`() = runBlocking {
        var current = state(dirty = true, baselineRevision = rev1, revisionEpoch = 1L)
        var conflicts = 0
        var adopts = 0

        pollRemoteEditorOnce(
            snapshotState = { current },
            checkChanged = {
                // Baseline returned to rev1 via save+revert, but epoch advanced.
                current = current.copy(baselineRevision = rev1, revisionEpoch = 5L)
                WorkspaceTextSnapshot("intermediate rev2", rev2)
            },
            onAdoptClean = { adopts++ },
            onConflict = { conflicts++ },
        )

        assertEquals(0, conflicts)
        assertEquals(0, adopts)
    }

    @Test
    fun `1B-6 pollRemoteEditorOnce skips conflict when saving or chapterLocked or read-only`() = runBlocking {
        val blockedStates = listOf(
            state(dirty = true, saving = true),
            state(dirty = true, chapterLocked = true),
            state(dirty = true, editable = false),
            state(dirty = true, autoSavePaused = true),
        )
        var conflicts = 0
        var checkCalls = 0
        for (s in blockedStates) {
            pollRemoteEditorOnce(
                snapshotState = { s },
                checkChanged = {
                    checkCalls++
                    WorkspaceTextSnapshot("pc edit", rev2)
                },
                onAdoptClean = { fail("Should not adopt when dirty") },
                onConflict = { conflicts++ },
            )
        }
        assertEquals(0, checkCalls)
        assertEquals(0, conflicts)

        // Also verify lock arriving mid-poll blocks conflict.
        var midPollState = state(dirty = true)
        pollRemoteEditorOnce(
            snapshotState = { midPollState },
            checkChanged = {
                midPollState = midPollState.copy(chapterLocked = true)
                WorkspaceTextSnapshot("pc edit", rev2)
            },
            onAdoptClean = { fail("Should not adopt when dirty") },
            onConflict = { conflicts++ },
        )
        assertEquals(0, conflicts)
    }

    @Test
    fun `1B-6 pollRemoteEditorOnce triggers conflict on genuine PC edit while dirty`() = runBlocking {
        var conflicts = 0
        var adopts = 0

        pollRemoteEditorOnce(
            snapshotState = { state(dirty = true, baselineRevision = rev1, revisionEpoch = 2L) },
            checkChanged = { WorkspaceTextSnapshot("pc edit", rev2) },
            onAdoptClean = { adopts++ },
            onConflict = { conflicts++ },
        )

        assertEquals(1, conflicts)
        assertEquals(0, adopts)
    }

    @Test
    fun `1B-6 pollRemoteEditorOnce adopts remote text when clean and adoptDiskText clears pause`() = runBlocking {
        val vm = WorkspaceEditorDraftViewModel()
        vm.adoptDiskText("initial", rev1)
        vm.autoSavePause = WorkspaceEditorAutoSavePause.FAILED
        val epochBefore = vm.revisionEpoch

        var adopted: WorkspaceTextSnapshot? = null
        pollRemoteEditorOnce(
            snapshotState = {
                state(
                    dirty = false,
                    baselineRevision = vm.baselineRevision,
                    revisionEpoch = vm.revisionEpoch,
                    autoSavePaused = vm.autoSavePause != null,
                )
            },
            checkChanged = { WorkspaceTextSnapshot("updated from pc", rev2) },
            onAdoptClean = { snap ->
                adopted = snap
                vm.adoptDiskText(snap.content, snap.revision)
            },
            onConflict = { fail("Clean editor must adopt rather than conflict") },
        )

        assertEquals("updated from pc", adopted?.content)
        assertEquals("updated from pc", vm.textState.text.toString())
        assertEquals(rev2, vm.baselineRevision)
        assertNull("adoptDiskText must clear stale autoSavePause", vm.autoSavePause)
        assertTrue("adoptDiskText must bump revisionEpoch", vm.revisionEpoch > epochBefore)
    }
}

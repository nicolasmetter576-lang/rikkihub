package me.rerere.rikkihub.data.workspace

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.workspace.ssh.FolderTransferProgress
import me.rerere.workspace.ssh.PushbackMode
import me.rerere.workspace.ssh.SshTarget
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File

/** Conversion and sync-back as the App runs them: real repository gate, real SFTP server, real directories. */
class WorkspaceLocalConversionTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    private lateinit var rig: LocalConversionRig

    @Before
    fun setUp() {
        rig = LocalConversionRig(tmp.root)
    }

    @After
    fun tearDown() = rig.close()

    private fun rigTest(block: suspend LocalConversionRig.() -> Unit) = runBlocking { rig.block() }

    @Test
    fun `preflight of a workspace created bound, with no local directory yet, reports the real free space`() = rigTest {
        remoteWorkspace()
        pcFile("a.md", "from PC")
        assertFalse(manager.workspaceDir("w").exists())

        val preflight = conversion.preflight("w")
        assertEquals(1, preflight.fileCount)
        assertTrue(preflight.freeBytes > 0)
    }

    @Test
    fun `conversion switches to local, saves the phone's earlier content aside and keeps a baseline`() = rigTest {
        remoteWorkspace()
        File(files(), "phone-only.txt").apply { parentFile.mkdirs(); writeText("written before binding") }
        File(manager.workspaceDir("w"), "history/marker").apply { parentFile.mkdirs(); writeText("old history") }
        pcFile("a.md", "from PC")
        pcFile("src/b.kt", "code")

        val state = convert()
        assertEquals(WorkspaceTransferState.Status.DONE, state.status)
        val report = checkNotNull(state.conversion)
        assertEquals(2, report.downloadedFiles)
        assertEquals("Novel (before)", report.savedAsideName)

        val ws = repository.getById("w")!!
        assertFalse(ws.remoteEnabled)
        assertEquals("from PC", File(files(), "a.md").readText())
        assertEquals("code", File(files(), "src/b.kt").readText())
        assertFalse(File(files(), "phone-only.txt").exists())
        assertTrue(File(manager.workspaceDir("w"), "convert-baseline.json").isFile)
        assertFalse(File(manager.workspaceDir("w"), "convert-staging").exists())
        assertFalse(File(manager.workspaceDir("w"), "history").exists())

        val aside = repository.list().single { it.id != "w" }
        assertEquals("Novel (before)", aside.name)
        assertFalse(aside.remoteEnabled)
        assertEquals("written before binding", File(files(aside.root), "phone-only.txt").readText())
        assertEquals("old history", File(manager.workspaceDir(aside.root), "history/marker").readText())
        assertTrue(conversion.hasBaseline(ws))
        assertEquals("from PC", File(pc, "a.md").readText())
    }

    @Test
    fun `a book conversion brings the mirror's history along and drops the mirror`() = rigTest {
        remoteWorkspace(book = true)
        pcFile(".book/book.json", """{"format":"rikkihub-book","version":1,"items":[]}""")
        pcFile("ch1.md", "第一章")
        synced.pull("w")
        val mirrorDir = synced.filesDir("w").parentFile
        File(mirrorDir, "history/marker").apply { parentFile.mkdirs(); writeText("book history") }

        assertEquals(WorkspaceTransferState.Status.DONE, convert().status)
        assertEquals("第一章", File(files(), "ch1.md").readText())
        assertEquals("book history", File(manager.workspaceDir("w"), "history/marker").readText())
        assertFalse(mirrorDir.exists())
        // Nothing was on the phone before binding: no extra workspace.
        assertEquals(1, repository.list().size)
    }

    @Test
    fun `a connection edited during the download stops the switch and clears the staging tree`() = rigTest {
        remoteWorkspace()
        pcFile("a.md", "x")
        var calls = 0
        savedTarget = { SshTarget(if (++calls >= 2) config.copy(remotePath = "/elsewhere") else config, secret) }
        val state = convert()
        assertEquals(WorkspaceTransferState.Status.STOPPED, state.status)
        assertEquals(WorkspaceTransferState.ERROR_CONFIG_CHANGED, state.error)
        assertTrue(repository.getById("w")!!.remoteEnabled)
        assertFalse(File(manager.workspaceDir("w"), "convert-staging").exists())
    }

    @Test
    fun `a failure half way through the switch puts everything back`() = rigTest {
        remoteWorkspace()
        File(files(), "phone-only.txt").apply { parentFile.mkdirs(); writeText("keep me") }
        pcFile("a.md", "x")
        // A non-empty folder where the baseline goes makes the last step of the switch fail.
        File(manager.workspaceDir("w"), "convert-baseline.json/blocker").apply { parentFile.mkdirs(); writeText("") }

        val state = convert()
        assertEquals(WorkspaceTransferState.Status.STOPPED, state.status)
        assertTrue(repository.getById("w")!!.remoteEnabled)
        assertEquals(1, repository.list().size)
        assertEquals("keep me", File(files(), "phone-only.txt").readText())
        assertEquals("x", File(manager.workspaceDir("w"), "convert-staging/files/a.md").readText())
    }

    @Test
    fun `cancelling keeps the staging tree and the PC binding`() = rigTest {
        remoteWorkspace()
        repeat(30) { pcFile("f$it.txt", "content $it".repeat(2000)) }
        conversion.startConversion("w", true)
        withTimeout(30_000) {
            conversion.states.first { (it["w"]?.doneFiles ?: 0) >= 1 && it["w"]?.phase == FolderTransferProgress.Phase.DOWNLOADING }
        }
        conversion.cancel("w")
        val state = awaitDone()
        assertEquals(WorkspaceTransferState.ERROR_CANCELLED, state.error)
        assertTrue(repository.getById("w")!!.remoteEnabled)
        assertTrue(File(manager.workspaceDir("w"), "convert-staging/manifest.json").isFile)

        assertEquals(WorkspaceTransferState.Status.DONE, convert().status)
        repeat(30) { assertEquals("content $it".repeat(2000), File(files(), "f$it.txt").readText()) }
    }

    @Test
    fun `sync and reconnect uploads the phone edits, rebinds and drops the phone copy`() = rigTest {
        remoteWorkspace()
        pcFile("a.md", "v1")
        pcFile("old.md", "o")
        convert()
        phoneEdit("a.md", "edited offline")
        phoneEdit("new.md", "written offline")
        File(files(), "old.md").delete()
        assertTrue(conversion.hasLocalChanges("w"))

        val preview = conversion.previewPushback("w", PushbackMode.SYNC_AND_RECONNECT)
        assertEquals(setOf("UPLOAD_MODIFIED:a.md", "UPLOAD_NEW:new.md", "DELETE_REMOTE:old.md"), preview.items.map { it.id }.toSet())
        conversion.startPushback("w", preview.previewId, emptySet())
        val state = awaitDone()
        assertEquals(true, state.pushback?.reconnected)

        assertEquals("edited offline", File(pc, "a.md").readText())
        assertEquals("written offline", File(pc, "new.md").readText())
        assertFalse(File(pc, "old.md").exists())
        val ws = repository.getById("w")!!
        assertTrue(ws.remoteEnabled)
        assertTrue(files().list().isNullOrEmpty())
        assertFalse(File(manager.workspaceDir("w"), "convert-baseline.json").exists())
    }

    @Test
    fun `unchecked items reconnect but keep the phone copy and baseline`() = rigTest {
        remoteWorkspace()
        pcFile("a.md", "v1")
        pcFile("b.md", "v1")
        convert()
        phoneEdit("a.md", "a2")
        phoneEdit("b.md", "b2")
        val preview = conversion.previewPushback("w", PushbackMode.SYNC_AND_RECONNECT)
        conversion.startPushback("w", preview.previewId, setOf("UPLOAD_MODIFIED:b.md"))
        val state = awaitDone()
        assertEquals(1, state.pushback?.uncheckedCount)
        assertEquals(true, state.pushback?.reconnected)
        assertTrue(repository.getById("w")!!.remoteEnabled)
        assertEquals("a2", File(pc, "a.md").readText())
        assertEquals("v1", File(pc, "b.md").readText())
        assertEquals("b2", File(files(), "b.md").readText())
        assertTrue(File(manager.workspaceDir("w"), "convert-baseline.json").isFile)
    }

    @Test
    fun `a failed item keeps the workspace local`() = rigTest {
        remoteWorkspace()
        pcFile("a.md", "v1")
        convert()
        phoneEdit("a.md", "previewed")
        val preview = conversion.previewPushback("w", PushbackMode.SYNC_AND_RECONNECT)
        phoneEdit("a.md", "edited again after the preview")
        conversion.startPushback("w", preview.previewId, emptySet())
        val state = awaitDone()
        assertEquals(1, state.pushback?.failedCount)
        assertEquals(false, state.pushback?.reconnected)
        assertFalse(repository.getById("w")!!.remoteEnabled)
        assertEquals("v1", File(pc, "a.md").readText())
    }

    @Test
    fun `sync only leaves the workspace local with both sides equal`() = rigTest {
        remoteWorkspace()
        pcFile("a.md", "v1")
        pcFile("pc.md", "p1")
        convert()
        phoneEdit("a.md", "phone")
        pcFile("pc.md", "PC changed")
        val preview = conversion.previewPushback("w", PushbackMode.SYNC_ONLY)
        conversion.startPushback("w", preview.previewId, emptySet())
        awaitDone()
        assertFalse(repository.getById("w")!!.remoteEnabled)
        assertEquals("phone", File(pc, "a.md").readText())
        assertEquals("PC changed", File(files(), "pc.md").readText())
        assertFalse(conversion.hasLocalChanges("w"))
        assertTrue(conversion.previewPushback("w", PushbackMode.SYNC_ONLY).items.isEmpty())
    }

    @Test
    fun `a book reconnect moves files and history back as the mirror and the next pull converges`() = rigTest {
        remoteWorkspace(book = true)
        pcFile(".book/book.json", """{"format":"rikkihub-book","version":1,"items":[]}""")
        pcFile("ch1.md", "第一章")
        convert()
        File(manager.workspaceDir("w"), "history/marker").apply { parentFile.mkdirs(); writeText("kept") }
        assertFalse(conversion.hasLocalChanges("w"))
        conversion.reconnect("w", discardLocalCopy = true)

        assertTrue(repository.getById("w")!!.remoteEnabled)
        val mirrorDir = synced.filesDir("w").parentFile
        assertEquals("kept", File(mirrorDir, "history/marker").readText())
        assertEquals("第一章", File(synced.filesDir("w"), "ch1.md").readText())
        pcFile("ch2.md", "第二章")
        synced.pull("w")
        assertEquals("第二章", File(synced.filesDir("w"), "ch2.md").readText())
        assertEquals("kept", File(mirrorDir, "history/marker").readText())
    }

    @Test
    fun `a preview cannot be started twice`() = rigTest {
        remoteWorkspace()
        pcFile("a.md", "v1")
        convert()
        phoneEdit("a.md", "a2")
        val preview = conversion.previewPushback("w", PushbackMode.SYNC_ONLY)
        conversion.startPushback("w", preview.previewId, emptySet())
        awaitDone()
        try {
            conversion.startPushback("w", preview.previewId, emptySet())
            throw AssertionError("expected an expired preview")
        } catch (_: WorkspacePreviewExpiredException) {
        }
    }
}

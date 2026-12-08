package me.rerere.workspace.ssh

import me.rerere.workspace.WorkspaceChange
import me.rerere.workspace.WorkspaceChanges
import me.rerere.workspace.WorkspaceLockedException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CancellationException

class SshFolderTransferTest {
    @get:Rule
    val server = SshTestServerRule()

    @get:Rule
    val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(60)

    private lateinit var work: File
    private lateinit var pc: File
    private lateinit var phone: File
    private lateinit var manifest: File
    private lateinit var temp: File
    private lateinit var pool: SshConnectionPool
    private lateinit var transfer: SshFolderTransfer
    private var now = 1_800_000_000_000L

    private fun target(remotePath: String = "/proj", host: String = "127.0.0.1") = SshTarget(
        config = SshEndpointConfig(
            host = host,
            port = server.port,
            username = "tester",
            remotePath = remotePath,
            trustedFingerprint = server.fingerprint,
        ),
        secret = SshSecret.Password("secret123"),
    )

    @Before
    fun setUp() {
        work = Files.createTempDirectory("folder-transfer-").toFile()
        pc = File(server.rootDir, "proj").apply { mkdirs() }
        phone = File(work, "staging/files")
        manifest = File(work, "staging/manifest.json")
        temp = File(work, "tmp")
        pool = SshConnectionPool({ null })
        val sshBackend = SshWorkspaceBackend(pool, me.rerere.workspace.LocalWorkspaceBackend(
            me.rerere.workspace.WorkspaceManager(File(work, "ws")),
            me.rerere.workspace.RootfsInstaller(me.rerere.workspace.WorkspaceManager(File(work, "ws"))),
            temp,
            null,
        ), temp)
        transfer = SshFolderTransfer(pool, sshBackend, clock = { now }, reconnectDelayMs = 0)
    }

    @After
    fun tearDown() {
        WorkspaceChanges.observers = emptyList()
        pool.closeAll()
        work.deleteRecursively()
    }

    private fun pcFile(rel: String, text: String, mtimeSec: Long? = null) = File(pc, rel).apply {
        parentFile.mkdirs()
        writeText(text)
        mtimeSec?.let { setLastModified(it * 1000) }
    }

    private fun phoneFile(rel: String, text: String) = File(phone, rel).apply {
        parentFile.mkdirs()
        writeText(text)
        // Edits happen well after the conversion, as they would on a phone.
        setLastModified(lastModified() + 60_000)
    }

    private fun convert(excludeNodeModules: Boolean = true): FolderDownloadReport =
        transfer.downloadToStaging(target(), phone, manifest, temp, excludeNodeModules, freeBytes = { Long.MAX_VALUE })

    private fun plan(mode: PushbackMode, baseline: FolderBaseline? = FolderBaseline.readOrNull(manifest), t: SshTarget = target()) =
        transfer.planPushback(t, phone, baseline, mode, temp)

    private fun execute(plan: PushbackPlan, unchecked: Set<String> = emptySet()) =
        transfer.executePushback(target(), phone, temp, plan, unchecked, manifest)

    private fun PushbackPlan.actions() = items.associate { it.path to it.action }

    // ---- conversion ------------------------------------------------------------------------------------------------

    @Test
    fun `download copies the tree with mtimes, keeps git, skips node_modules and records the baseline`() {
        pcFile("a.txt", "alpha", mtimeSec = 1_700_000_000)
        pcFile("src/deep/b.kt", "beta")
        pcFile(".git/HEAD", "ref: main")
        pcFile("node_modules/x/index.js", "nm")
        File(pc, "empty").mkdirs()

        val preflight = transfer.preflight(target())
        assertEquals(3, preflight.fileCount)
        assertEquals(listOf("node_modules"), preflight.nodeModulesDirs)
        assertEquals(5L, preflight.topLevelBytes["a.txt"])

        val report = convert()
        assertEquals("alpha", File(phone, "a.txt").readText())
        assertEquals(1_700_000_000_000L, File(phone, "a.txt").lastModified())
        assertEquals("beta", File(phone, "src/deep/b.kt").readText())
        assertEquals("ref: main", File(phone, ".git/HEAD").readText())
        assertTrue(File(phone, "empty").isDirectory)
        assertFalse(File(phone, "node_modules").exists())
        val entry = report.baseline.entries.getValue("a.txt")
        assertEquals(5L, entry.remoteSize)
        assertEquals(1_700_000_000L, entry.remoteMtimeSec)
        assertEquals("8ed3f6ad685b959ead7022518e1af76cd816f8e8ec7ccdda1ed4018e8f2223f8", entry.sha256)
        assertTrue(report.baseline.entries.getValue("empty").isDirectory)
        assertTrue(report.failed.isEmpty() && report.vanished.isEmpty() && report.stillChanging.isEmpty())
    }

    @Test
    fun `node_modules is downloaded when the user asks for it`() {
        pcFile("node_modules/x/index.js", "nm")
        convert(excludeNodeModules = false)
        assertEquals("nm", File(phone, "node_modules/x/index.js").readText())
    }

    @Test
    fun `symlinks and unreadable files are skipped and reported`() {
        pcFile("ok.txt", "ok")
        Files.createSymbolicLink(File(pc, "link").toPath(), File(pc, "ok.txt").toPath())
        val secret = pcFile("secret.txt", "s")
        assertTrue(secret.setReadable(false, false))
        try {
            val report = convert()
            assertEquals(FolderSkipReason.SYMLINK, report.baseline.skipped["link"])
            assertEquals(FolderSkipReason.PERMISSION_DENIED, report.baseline.skipped["secret.txt"])
            assertFalse(File(phone, "secret.txt").exists())
            assertFalse(Files.exists(File(phone, "link").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
            assertEquals("ok", File(phone, "ok.txt").readText())
        } finally {
            secret.setReadable(true, false)
        }
    }

    @Test
    fun `a cancelled download resumes without fetching finished files again`() {
        repeat(6) { pcFile("f$it.txt", "content $it") }
        // checkCancelled runs once at the round start, then before each file: the 5th call is before the 4th file.
        var calls = 0
        try {
            transfer.downloadToStaging(
                target(), phone, manifest, temp, true, { Long.MAX_VALUE },
                checkCancelled = { if (++calls == 5) throw CancellationException() },
            )
            fail("expected cancellation")
        } catch (_: CancellationException) {
        }
        assertEquals(3, FolderBaseline.readOrNull(manifest)!!.entries.count { it.value.complete })

        var resumedTotal = -1
        val report = transfer.downloadToStaging(
            target(), phone, manifest, temp, true, { Long.MAX_VALUE },
            onProgress = { if (it.phase == FolderTransferProgress.Phase.DOWNLOADING && resumedTotal < 0) resumedTotal = it.totalFiles },
        )
        assertEquals(3, resumedTotal)
        assertEquals(6, report.baseline.entries.size)
        repeat(6) { assertEquals("content $it", File(phone, "f$it.txt").readText()) }
    }

    @Test
    fun `a manifest made with another node_modules choice is discarded`() {
        pcFile("a.txt", "a")
        convert(excludeNodeModules = true)
        File(phone, "stray.txt").writeText("left from the old staging")
        convert(excludeNodeModules = false)
        assertFalse(File(phone, "stray.txt").exists())
        assertEquals("a", File(phone, "a.txt").readText())
    }

    @Test
    fun `catch-up picks up files added, changed and deleted on the PC during the download`() {
        pcFile("keep.txt", "keep")
        pcFile("change.txt", "v1")
        pcFile("gone.txt", "bye")
        var scans = 0
        val report = transfer.downloadToStaging(
            target(), phone, manifest, temp, true, { Long.MAX_VALUE },
            onProgress = {
                if (it.phase == FolderTransferProgress.Phase.SCANNING && ++scans == 2) {
                    pcFile("new.txt", "new")
                    pcFile("change.txt", "version two")
                    File(pc, "gone.txt").delete()
                }
            },
        )
        assertEquals("new", File(phone, "new.txt").readText())
        assertEquals("version two", File(phone, "change.txt").readText())
        assertFalse(File(phone, "gone.txt").exists())
        assertEquals(listOf("gone.txt"), report.vanished)
        assertTrue(report.stillChanging.isEmpty())
        assertEquals(setOf("keep.txt", "change.txt", "new.txt"), report.baseline.entries.keys)
    }

    @Test
    fun `a file that keeps changing is reported and its last download kept`() {
        pcFile("log.txt", "x")
        var scans = 0
        val report = transfer.downloadToStaging(
            target(), phone, manifest, temp, true, { Long.MAX_VALUE },
            onProgress = {
                if (it.phase == FolderTransferProgress.Phase.SCANNING) pcFile("log.txt", "x".repeat(++scans + 1))
            },
        )
        assertEquals(listOf("log.txt"), report.stillChanging)
        assertTrue(File(phone, "log.txt").readText().startsWith("xx"))
        assertTrue("log.txt" in report.baseline.entries)
    }

    @Test
    fun `not enough space stops before downloading`() {
        pcFile("a.txt", "a")
        try {
            transfer.downloadToStaging(target(), phone, manifest, temp, true, freeBytes = { 0L })
            fail("expected NO_SPACE")
        } catch (e: FolderTransferException) {
            assertEquals(FolderTransferException.Reason.NO_SPACE, e.reason)
            assertTrue(e.requiredBytes > 200L * 1024 * 1024)
        }
        assertFalse(File(phone, "a.txt").exists())
    }

    @Test
    fun `a missing PC folder fails the conversion`() {
        try {
            transfer.downloadToStaging(target("/nope"), phone, manifest, temp, true, { Long.MAX_VALUE })
            fail("expected REMOTE_ROOT_MISSING")
        } catch (e: FolderTransferException) {
            assertEquals(FolderTransferException.Reason.REMOTE_ROOT_MISSING, e.reason)
        }
    }

    // ---- sync back: classification rules ---------------------------------------------------------------------------

    @Test
    fun `rule 1 - phone unchanged, PC changed - pulled only when syncing without reconnect`() {
        pcFile("changed.txt", "v1")
        pcFile("deleted.txt", "d")
        convert()
        pcFile("changed.txt", "PC v2")
        File(pc, "deleted.txt").delete()
        pcFile("pc-new.txt", "fresh")

        assertTrue(plan(PushbackMode.SYNC_AND_RECONNECT).isEmpty)
        assertFalse(transfer.hasLocalChanges(phone, FolderBaseline.readOrNull(manifest)!!))

        val p = plan(PushbackMode.SYNC_ONLY)
        assertEquals(
            mapOf("changed.txt" to PushbackAction.PULL, "deleted.txt" to PushbackAction.DELETE_LOCAL, "pc-new.txt" to PushbackAction.PULL),
            p.actions(),
        )
        assertTrue(execute(p).fullySynced)
        assertEquals("PC v2", File(phone, "changed.txt").readText())
        assertEquals("fresh", File(phone, "pc-new.txt").readText())
        assertFalse(File(phone, "deleted.txt").exists())
        assertTrue(plan(PushbackMode.SYNC_ONLY).isEmpty)
    }

    @Test
    fun `rule 2 - phone changed or created, PC untouched - uploaded with the phone mtime`() {
        pcFile("doc.md", "v1")
        convert()
        val edited = phoneFile("doc.md", "phone edit")
        phoneFile("notes/new.md", "brand new")
        assertTrue(transfer.hasLocalChanges(phone, FolderBaseline.readOrNull(manifest)!!))

        val p = plan(PushbackMode.SYNC_AND_RECONNECT)
        assertEquals(
            mapOf("doc.md" to PushbackAction.UPLOAD_MODIFIED, "notes/new.md" to PushbackAction.UPLOAD_NEW),
            p.actions(),
        )
        val result = execute(p)
        assertTrue(result.fullySynced)
        assertEquals("phone edit", File(pc, "doc.md").readText())
        assertEquals("brand new", File(pc, "notes/new.md").readText())
        assertEquals(edited.lastModified() / 1000, File(pc, "doc.md").lastModified() / 1000)
        assertTrue(plan(PushbackMode.SYNC_ONLY).isEmpty)
    }

    @Test
    fun `rule 3 - both changed to the same content - settled without a transfer`() {
        pcFile("same.txt", "v1")
        convert()
        phoneFile("same.txt", "agreed v2")
        pcFile("same.txt", "agreed v2")
        val p = plan(PushbackMode.SYNC_ONLY)
        assertTrue(p.isEmpty)
        execute(p)
        assertTrue(plan(PushbackMode.SYNC_ONLY).isEmpty)
    }

    @Test
    fun `rule 3 - both changed differently - PC keeps its version, phone version becomes a conflict copy on both sides`() {
        pcFile("ch1.md", "v1")
        convert()
        phoneFile("ch1.md", "phone version")
        pcFile("ch1.md", "PC version!")
        val p = plan(PushbackMode.SYNC_AND_RECONNECT)
        assertEquals(mapOf("ch1.md" to PushbackAction.CONFLICT), p.actions())

        val outcome = execute(p).outcomes.single()
        assertEquals(PushbackOutcome.Status.CONFLICT_COPY, outcome.status)
        val copy = outcome.conflictCopy!!
        assertEquals("ch1.sync-conflict-20270115-080000-rikkihub.md", copy)
        assertEquals("PC version!", File(pc, "ch1.md").readText())
        assertEquals("phone version", File(pc, copy).readText())
        assertEquals("PC version!", File(phone, "ch1.md").readText())
        assertEquals("phone version", File(phone, copy).readText())
        assertTrue(plan(PushbackMode.SYNC_ONLY).isEmpty)
    }

    @Test
    fun `rule 4 - phone deleted, PC untouched - deleted on the PC`() {
        pcFile("old.txt", "o")
        convert()
        File(phone, "old.txt").delete()
        val p = plan(PushbackMode.SYNC_AND_RECONNECT)
        assertEquals(mapOf("old.txt" to PushbackAction.DELETE_REMOTE), p.actions())
        assertTrue(execute(p).fullySynced)
        assertFalse(File(pc, "old.txt").exists())
    }

    @Test
    fun `rule 5 - phone deleted, PC changed - PC kept, pulled back when syncing only`() {
        pcFile("x.txt", "v1")
        convert()
        File(phone, "x.txt").delete()
        pcFile("x.txt", "PC edit")
        assertTrue(plan(PushbackMode.SYNC_AND_RECONNECT).isEmpty)
        val p = plan(PushbackMode.SYNC_ONLY)
        assertEquals(mapOf("x.txt" to PushbackAction.PULL), p.actions())
        execute(p)
        assertEquals("PC edit", File(phone, "x.txt").readText())
        assertEquals("PC edit", File(pc, "x.txt").readText())
    }

    @Test
    fun `rule 6 - deleted on both sides - nothing to do and the baseline forgets it`() {
        pcFile("both.txt", "b")
        convert()
        File(phone, "both.txt").delete()
        File(pc, "both.txt").delete()
        val p = plan(PushbackMode.SYNC_ONLY)
        assertTrue(p.isEmpty)
        val result = execute(p)
        assertNull(result.baseline.entries["both.txt"])
    }

    @Test
    fun `rule 7 - a file replaced by a folder on the phone becomes delete plus create`() {
        pcFile("thing", "was a file")
        convert()
        File(phone, "thing").delete()
        phoneFile("thing/inside.txt", "now a folder")
        val p = plan(PushbackMode.SYNC_AND_RECONNECT)
        assertEquals(PushbackAction.DELETE_REMOTE, p.items.first { it.path == "thing" }.action)
        assertEquals(PushbackAction.UPLOAD_NEW, p.items.first { it.path == "thing/inside.txt" }.action)
        assertTrue(execute(p).fullySynced)
        assertEquals("now a folder", File(pc, "thing/inside.txt").readText())
    }

    @Test
    fun `rule 8 - empty folders are created, deleted folders removed only when empty on the PC`() {
        pcFile("drop/a.txt", "a")
        pcFile("busy/a.txt", "a")
        convert()
        File(phone, "fresh/empty").mkdirs()
        File(phone, "drop").deleteRecursively()
        File(phone, "busy").deleteRecursively()
        pcFile("busy/pc-added.txt", "PC added this")

        val p = plan(PushbackMode.SYNC_AND_RECONNECT)
        val actions = p.items.map { it.path to it.action }.toSet()
        assertTrue("fresh/empty" to PushbackAction.CREATE_REMOTE_DIR in actions)
        assertTrue("drop" to PushbackAction.DELETE_REMOTE_DIR in actions)
        assertTrue("busy" to PushbackAction.DELETE_REMOTE_DIR in actions)
        val result = execute(p)
        assertTrue(File(pc, "fresh/empty").isDirectory)
        assertFalse(File(pc, "drop").exists())
        assertEquals("PC added this", File(pc, "busy/pc-added.txt").readText())
        assertEquals(
            PushbackOutcome.Status.KEPT_REMOTE,
            result.outcomes.first { it.item.path == "busy" && it.item.action == PushbackAction.DELETE_REMOTE_DIR }.status,
        )
    }

    // ---- sync back: baseline edge cases ----------------------------------------------------------------------------

    @Test
    fun `another PC folder means an empty baseline - same names conflict and nothing is deleted`() {
        pcFile("a.txt", "a")
        convert()
        File(server.rootDir, "other").mkdirs()
        File(server.rootDir, "other/a.txt").writeText("other PC content")
        File(server.rootDir, "other/pc-only.txt").writeText("keep me")
        File(phone, "a.txt").writeText("phone a")
        val other = target("/other")
        val p = transfer.planPushback(other, phone, FolderBaseline.readOrNull(manifest), PushbackMode.SYNC_AND_RECONNECT, temp)
        assertEquals(mapOf("a.txt" to PushbackAction.CONFLICT), p.actions())
        transfer.executePushback(other, phone, temp, p, emptySet(), manifest)
        assertEquals("other PC content", File(server.rootDir, "other/a.txt").readText())
        assertEquals("keep me", File(server.rootDir, "other/pc-only.txt").readText())
    }

    @Test
    fun `excluded node_modules and skipped symlinks are never compared`() {
        pcFile("node_modules/lib/x.js", "PC lib")
        pcFile("real.txt", "r")
        Files.createSymbolicLink(File(pc, "link").toPath(), File(pc, "real.txt").toPath())
        convert()
        phoneFile("node_modules/lib/x.js", "phone build output")
        phoneFile("link", "phone file under the symlink's name")
        assertFalse(transfer.hasLocalChanges(phone, FolderBaseline.readOrNull(manifest)!!))
        assertTrue(plan(PushbackMode.SYNC_ONLY).isEmpty)
        assertEquals("PC lib", File(pc, "node_modules/lib/x.js").readText())
    }

    @Test
    fun `a PC change after the preview turns an overwrite into a conflict copy and keeps a delete from happening`() {
        pcFile("edit.txt", "v1")
        pcFile("del.txt", "v1")
        convert()
        phoneFile("edit.txt", "phone")
        File(phone, "del.txt").delete()
        val p = plan(PushbackMode.SYNC_AND_RECONNECT)
        assertEquals(mapOf("edit.txt" to PushbackAction.UPLOAD_MODIFIED, "del.txt" to PushbackAction.DELETE_REMOTE), p.actions())

        pcFile("edit.txt", "PC raced ahead")
        pcFile("del.txt", "PC raced too")
        val result = execute(p)
        assertEquals("PC raced ahead", File(pc, "edit.txt").readText())
        assertEquals("PC raced too", File(pc, "del.txt").readText())
        val byPath = result.outcomes.associateBy { it.item.path }
        assertEquals(PushbackOutcome.Status.CONFLICT_COPY, byPath.getValue("edit.txt").status)
        assertEquals("phone", File(pc, byPath.getValue("edit.txt").conflictCopy!!).readText())
        assertEquals(PushbackOutcome.Status.KEPT_REMOTE, byPath.getValue("del.txt").status)
    }

    @Test
    fun `a phone edit after the preview fails the item instead of uploading unseen content`() {
        pcFile("a.txt", "v1")
        convert()
        phoneFile("a.txt", "previewed")
        val p = plan(PushbackMode.SYNC_AND_RECONNECT)
        phoneFile("a.txt", "edited again after preview")
        val outcome = execute(p).outcomes.single()
        assertEquals(PushbackOutcome.Status.FAILED, outcome.status)
        assertEquals(PushbackOutcome.REASON_LOCAL_CHANGED, outcome.reason)
        assertEquals("v1", File(pc, "a.txt").readText())
    }

    @Test
    fun `a new phone file whose name appears on the PC after the preview becomes a conflict copy`() {
        convert()
        phoneFile("Readme.md", "phone")
        val p = plan(PushbackMode.SYNC_AND_RECONNECT)
        assertEquals(mapOf("Readme.md" to PushbackAction.UPLOAD_NEW), p.actions())
        pcFile("Readme.md", "appeared on PC")
        val outcome = execute(p).outcomes.single()
        assertEquals(PushbackOutcome.Status.CONFLICT_COPY, outcome.status)
        assertEquals("appeared on PC", File(pc, "Readme.md").readText())
    }

    @Test
    fun `unchecked items keep their old baseline and show up again`() {
        pcFile("a.txt", "a")
        pcFile("b.txt", "b")
        convert()
        phoneFile("a.txt", "a2")
        phoneFile("b.txt", "b2")
        val p = plan(PushbackMode.SYNC_AND_RECONNECT)
        val result = execute(p, unchecked = setOf("UPLOAD_MODIFIED:b.txt"))
        assertFalse(result.fullySynced)
        assertEquals(1, result.uncheckedCount)
        assertEquals("a2", File(pc, "a.txt").readText())
        assertEquals("b", File(pc, "b.txt").readText())
        assertEquals(mapOf("b.txt" to PushbackAction.UPLOAD_MODIFIED), plan(PushbackMode.SYNC_AND_RECONNECT).actions())
    }

    @Test
    fun `a final-draft lock refusing a pull leaves both sides and the baseline untouched`() {
        pcFile("locked.md", "v1")
        convert()
        pcFile("locked.md", "PC v2")
        WorkspaceChanges.observers = listOf({ change ->
            if (change is WorkspaceChange.Overwrite) throw WorkspaceLockedException("locked")
        })
        val outcome = execute(plan(PushbackMode.SYNC_ONLY)).outcomes.single()
        assertEquals(PushbackOutcome.Status.LOCKED, outcome.status)
        assertEquals("v1", File(phone, "locked.md").readText())
        assertEquals("PC v2", File(pc, "locked.md").readText())
        WorkspaceChanges.observers = emptyList()
        assertEquals(mapOf("locked.md" to PushbackAction.PULL), plan(PushbackMode.SYNC_ONLY).actions())
    }

    @Test
    fun `phone-side writes are announced to the change observer before they happen`() {
        pcFile("a.md", "v1")
        pcFile("gone.md", "g")
        convert()
        pcFile("a.md", "PC v2")
        File(pc, "gone.md").delete()
        val seen = mutableListOf<String>()
        WorkspaceChanges.observers = listOf({ change ->
            when (change) {
                is WorkspaceChange.Overwrite -> seen += "overwrite:${change.file.name}:${String(change.file.readBytes())}"
                is WorkspaceChange.Delete -> seen += "delete:${change.file.name}"
                else -> Unit
            }
        })
        execute(plan(PushbackMode.SYNC_ONLY))
        assertEquals(listOf("delete:gone.md", "overwrite:a.md:v1"), seen)
    }

    @Test
    fun `the conflict name follows Syncthing for extensions, dot files and plain names`() {
        val t = 1_800_000_000_000L
        assertEquals("dir/a.sync-conflict-20270115-080000-rikkihub.txt", SshFolderTransfer.conflictName("dir/a.txt", t))
        assertEquals(".sync-conflict-20270115-080000-rikkihub.bashrc", SshFolderTransfer.conflictName(".bashrc", t))
        assertEquals("Makefile.sync-conflict-20270115-080000-rikkihub-2", SshFolderTransfer.conflictName("Makefile", t, 2))
    }

    @Test
    fun `the baseline is saved even when the run is cancelled half way`() {
        pcFile("a.txt", "a")
        pcFile("b.txt", "b")
        convert()
        phoneFile("a.txt", "a2")
        phoneFile("b.txt", "b2")
        val p = plan(PushbackMode.SYNC_ONLY)
        var calls = 0
        try {
            transfer.executePushback(target(), phone, temp, p, emptySet(), manifest,
                checkCancelled = { if (++calls == 2) throw CancellationException() })
            fail("expected cancellation")
        } catch (_: CancellationException) {
        }
        val again = plan(PushbackMode.SYNC_ONLY)
        assertEquals(1, again.items.size)
        assertNotNull(again.items.single().path)
    }
}

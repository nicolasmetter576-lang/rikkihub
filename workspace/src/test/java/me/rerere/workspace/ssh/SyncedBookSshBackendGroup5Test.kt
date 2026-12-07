package me.rerere.workspace.ssh

import kotlinx.coroutines.runBlocking
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellRequest
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.workspaceRevision
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Group 5 regression tests for:
 * - 1B-6: lightweight single-file checkFileChanged on SyncedBookSshBackend & SshWorkspaceBackend
 *   (no full-tree scan, single-lstat steady state, single-file mirror convergence, transport error propagation)
 * - 1B-5: SshPtySession.resize surfaces disconnect as IOException instead of swallowing silently.
 */
class SyncedBookSshBackendGroup5Test {
    @get:Rule
    val server = SshTestServerRule()

    private lateinit var localBase: File
    private lateinit var tempRoot: File
    private lateinit var localBackend: LocalWorkspaceBackend
    private lateinit var pool: SshConnectionPool
    private lateinit var sshBackend: SshWorkspaceBackend
    private lateinit var syncedBackend: SyncedBookSshBackend
    private val clockMs = AtomicLong(10_000L)

    @Before
    fun setUp() {
        localBase = Files.createTempDirectory("book-g5-local-ws-").toFile()
        tempRoot = Files.createTempDirectory("book-g5-temp-").toFile()
        val manager = WorkspaceManager(localBase)
        localBackend = LocalWorkspaceBackend(manager, RootfsInstaller(manager), tempRoot, null)
        pool = SshConnectionPool({ root ->
            when (root) {
                "book1" -> SshTarget(
                    config = SshEndpointConfig(
                        host = "127.0.0.1",
                        port = server.port,
                        username = "tester",
                        authType = SshAuthType.PASSWORD,
                        remotePath = "/novel",
                        trustedFingerprint = server.fingerprint,
                    ),
                    secret = SshSecret.Password("secret123"),
                    isBookMode = true,
                )
                "ws1" -> SshTarget(
                    config = SshEndpointConfig(
                        host = "127.0.0.1",
                        port = server.port,
                        username = "tester",
                        authType = SshAuthType.PASSWORD,
                        remotePath = "/proj",
                        trustedFingerprint = server.fingerprint,
                    ),
                    secret = SshSecret.Password("secret123"),
                    isBookMode = false,
                )
                else -> null
            }
        })
        sshBackend = SshWorkspaceBackend(pool, localBackend, tempRoot)
        syncedBackend = SyncedBookSshBackend(pool, sshBackend, localBackend, monotonicMs = { clockMs.get() })
        File(server.rootDir, "novel").mkdirs()
        File(server.rootDir, "proj").mkdirs()
    }

    @After
    fun tearDown() {
        server.rootDir.walkTopDown().forEach {
            runCatching { it.setReadable(true, false) }
            runCatching { it.setWritable(true, false) }
        }
        pool.closeAll()
        localBase.deleteRecursively()
        tempRoot.deleteRecursively()
    }

    @Test
    fun `1B-6 SyncedBookSshBackend checkFileChanged hits zero-download single-lstat fast path without full-tree sync`() = runBlocking {
        val remoteNovel = File(server.rootDir, "novel")
        val remoteChapter = File(remoteNovel, "chapter1.md").apply { writeText("v1") }
        val rev1 = workspaceRevision("v1".toByteArray())

        // Initial pull observes chapter1.md at t=10_000ms.
        assertEquals("v1", syncedBackend.readTextSnapshot("book1", "chapter1.md", WorkspaceStorageArea.FILES).content)

        // Add an unrelated file on PC to verify checkFileChanged NEVER triggers a full-tree pull.
        File(remoteNovel, "other").mkdirs()
        File(remoteNovel, "other/unpulled.md").writeText("must not be pulled by single-file poll")

        // Advance monotonic clock past RACY_STABLE_MS (2_500ms); one verification read promotes obs to verifiedStable.
        clockMs.addAndGet(3_000L)
        assertNull(syncedBackend.checkFileChanged("book1", "chapter1.md", rev1, WorkspaceStorageArea.FILES))

        // Revoke read permission on remoteChapter while keeping parent dir searchable:
        // lstat still succeeds, whereas downloading bytes would fail with permission denied.
        assertTrue(remoteChapter.setReadable(false, false))
        try {
            assertNull(
                "Steady-state checkFileChanged must return null via single lstat without downloading bytes",
                syncedBackend.checkFileChanged("book1", "chapter1.md", rev1, WorkspaceStorageArea.FILES),
            )
        } finally {
            remoteChapter.setReadable(true, false)
        }

        val mirror = syncedBackend.filesDir("book1")
        assertFalse(
            "Single-file checkFileChanged must not scan/pull unrelated remote files",
            File(mirror, "other/unpulled.md").exists(),
        )
    }

    @Test
    fun `1B-6 SyncedBookSshBackend checkFileChanged converges edited target file without pulling unrelated files`() = runBlocking {
        val remoteNovel = File(server.rootDir, "novel")
        val remoteChapter = File(remoteNovel, "chapter1.md").apply { writeText("v1") }
        val rev1 = workspaceRevision("v1".toByteArray())

        assertEquals("v1", syncedBackend.readTextSnapshot("book1", "chapter1.md", WorkspaceStorageArea.FILES).content)

        val replacedContents = CopyOnWriteArrayList<String>()
        val pulledRoots = CopyOnWriteArrayList<String>()
        syncedBackend.beforePullReplaces = { file -> replacedContents += file.readText() }
        syncedBackend.onRemotePulled = { root -> pulledRoots += root }

        // Edit target file on PC and create an unrelated file on PC.
        remoteChapter.writeText("v2 edited on pc")
        File(remoteNovel, "other").mkdirs()
        File(remoteNovel, "other/new.md").writeText("unrelated")

        val snap = syncedBackend.checkFileChanged("book1", "chapter1.md", rev1, WorkspaceStorageArea.FILES)
        assertNotNull("Expected changed snapshot", snap)
        assertEquals("v2 edited on pc", snap!!.content)
        val rev2 = workspaceRevision("v2 edited on pc".toByteArray())
        assertEquals(rev2, snap.revision)

        val mirror = syncedBackend.filesDir("book1")
        assertEquals("v2 edited on pc", File(mirror, "chapter1.md").readText())
        assertEquals(listOf("v1"), replacedContents.toList())
        assertEquals(listOf("book1"), pulledRoots.toList())
        assertFalse("Unrelated file must not be pulled", File(mirror, "other/new.md").exists())

        // Polling again with the new revision reports no change.
        assertNull(syncedBackend.checkFileChanged("book1", "chapter1.md", rev2, WorkspaceStorageArea.FILES))
    }

    @Test
    fun `1B-6 SyncedBookSshBackend checkFileChanged converges remote deletion in mirror and notifies listeners`() = runBlocking {
        val remoteNovel = File(server.rootDir, "novel")
        val remoteChapter = File(remoteNovel, "chapter1.md").apply { writeText("v1") }
        val rev1 = workspaceRevision("v1".toByteArray())

        assertEquals("v1", syncedBackend.readTextSnapshot("book1", "chapter1.md", WorkspaceStorageArea.FILES).content)

        val replacedContents = CopyOnWriteArrayList<String>()
        val pulledRoots = CopyOnWriteArrayList<String>()
        syncedBackend.beforePullReplaces = { file -> replacedContents += file.readText() }
        syncedBackend.onRemotePulled = { root -> pulledRoots += root }

        assertTrue(remoteChapter.delete())
        assertNull(syncedBackend.checkFileChanged("book1", "chapter1.md", rev1, WorkspaceStorageArea.FILES))

        val mirror = syncedBackend.filesDir("book1")
        assertFalse("Mirror file must be removed when PC deletes target", File(mirror, "chapter1.md").exists())
        assertEquals(listOf("v1"), replacedContents.toList())
        assertEquals(listOf("book1"), pulledRoots.toList())
    }

    @Test
    fun `1B-6 SshWorkspaceBackend checkFileChanged returns null on missing file without evicting session and throws on disconnect`() {
        val remoteProj = File(server.rootDir, "proj")
        val remoteNote = File(remoteProj, "note.md").apply { writeText("hello") }
        val rev1 = workspaceRevision("hello".toByteArray())

        val s1 = pool.withSftp("ws1") { sftp, _ -> sftp.session }
        assertNull(sshBackend.checkFileChanged("ws1", "note.md", rev1, WorkspaceStorageArea.FILES))

        // Missing file -> null, healthy SSH session preserved.
        assertNull(sshBackend.checkFileChanged("ws1", "missing.md", rev1, WorkspaceStorageArea.FILES))
        val s2 = pool.withSftp("ws1") { sftp, _ -> sftp.session }
        assertSame("Healthy session must be reused after missing file check", s1, s2)

        // PC edit -> returns updated snapshot.
        remoteNote.writeText("hello-v2")
        val snap = sshBackend.checkFileChanged("ws1", "note.md", rev1, WorkspaceStorageArea.FILES)
        assertEquals("hello-v2", snap?.content)

        // Force-disconnect underlying SSH session; checkFileChanged must propagate error and pool must evict.
        s2.disconnect()
        try {
            sshBackend.checkFileChanged("ws1", "note.md", rev1, WorkspaceStorageArea.FILES)
            fail("Expected checkFileChanged to throw on disconnected SSH session")
        } catch (_: Throwable) {
            // expected: transport error must not be masked as null
        }

        val s3 = pool.withSftp("ws1") { sftp, _ -> sftp.session }
        assertNotSame("Disconnected session must be evicted so next call reconnects cleanly", s2, s3)
    }

    @Test
    fun `1B-5 SshPtySession resize throws IOException when remote channel is disconnected`() = runBlocking {
        val pty = sshBackend.openShell("ws1", WorkspaceShellRequest(rows = 24, columns = 80))
        try {
            // Live channel resize succeeds.
            pty.resize(40, 100)

            // Terminate the remote shell so channel disconnects without calling pty.close().
            pty.write("exit 0\n".toByteArray())
            assertTrue("Expected remote shell to exit", pty.awaitClosed(5_000L))

            try {
                pty.resize(50, 120)
                fail("Expected IOException when resizing a disconnected SSH PTY channel")
            } catch (_: IOException) {
                // expected
            }
        } finally {
            pty.close()
        }
    }
}

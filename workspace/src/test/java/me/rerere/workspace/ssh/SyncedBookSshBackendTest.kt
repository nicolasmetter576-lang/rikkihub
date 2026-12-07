package me.rerere.workspace.ssh

import kotlinx.coroutines.runBlocking
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceFileRevisionConflictException
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceMountSelection
import me.rerere.workspace.WorkspaceStorageArea
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SyncedBookSshBackendTest {
    @get:Rule
    val server = SshTestServerRule()

    private lateinit var localBase: File
    private lateinit var tempRoot: File
    private lateinit var localBackend: LocalWorkspaceBackend
    private lateinit var pool: SshConnectionPool
    private lateinit var sshBackend: SshWorkspaceBackend
    private lateinit var syncedBackend: SyncedBookSshBackend
    private var remotePath = "/novel"

    @Before
    fun setUp() {
        localBase = Files.createTempDirectory("book-local-ws-").toFile()
        tempRoot = Files.createTempDirectory("book-temp-").toFile()
        val manager = WorkspaceManager(localBase)
        localBackend = LocalWorkspaceBackend(manager, RootfsInstaller(manager), tempRoot, null)
        pool = SshConnectionPool({ root ->
            if (root != "book1") null
            else SshTarget(
                config = SshEndpointConfig(
                    host = "127.0.0.1",
                    port = server.port,
                    username = "tester",
                    authType = SshAuthType.PASSWORD,
                    remotePath = remotePath,
                    trustedFingerprint = server.fingerprint,
                ),
                secret = SshSecret.Password("secret123"),
                isBookMode = true,
            )
        })
        sshBackend = SshWorkspaceBackend(pool, localBackend, tempRoot)
        syncedBackend = SyncedBookSshBackend(pool, sshBackend, localBackend)
        File(server.rootDir, "novel").mkdirs()
    }

    @After
    fun tearDown() {
        pool.closeAll()
        localBase.deleteRecursively()
        tempRoot.deleteRecursively()
    }

    @Test
    fun `uninitialized PC folder rejects auto-creation until manually initialized`() = runBlocking {
        File(server.rootDir, "novel/ch1.md").writeText("# Chapter 1\nHello")

        // Reading normal files works before book initialization.
        val entries = syncedBackend.listFiles("book1", "", WorkspaceStorageArea.FILES)
        assertEquals(listOf("ch1.md"), entries.map { it.name })

        // Opening with requireManifest = true must fail without creating .book/book.json on PC.
        try {
            syncedBackend.withWriteThrough("book1", requireManifest = true) {
                fail("Should not invoke block when uninitialized")
            }
            fail("Expected RemoteBookUninitializedException")
        } catch (_: RemoteBookUninitializedException) {
            // expected
        }
        assertFalse(File(server.rootDir, "novel/.book/book.json").exists())

        // Manual initialization pulls existing files and pushes .book/book.json to PC.
        syncedBackend.initializeBook("book1") { filesDir ->
            assertEquals("# Chapter 1\nHello", File(filesDir, "ch1.md").readText())
            File(filesDir, ".book/chapters").mkdirs()
            File(filesDir, ".book/branches").mkdirs()
            File(filesDir, ".book/book.json").writeText("{\"format\":\"rikkihub-book\",\"version\":1,\"items\":[]}")
        }
        assertTrue(File(server.rootDir, "novel/.book/book.json").isFile)

        // Now requireManifest = true succeeds.
        val openedContent = syncedBackend.withWriteThrough("book1", requireManifest = true) { filesDir ->
            File(filesDir, "ch1.md").readText()
        }
        assertEquals("# Chapter 1\nHello", openedContent)
    }

    @Test
    fun `bidirectional sync detects PC edits, writes phone edits to PC, and deletes safely`() = runBlocking {
        val remoteNovel = File(server.rootDir, "novel")
        File(remoteNovel, ".book").mkdirs()
        File(remoteNovel, ".book/book.json").writeText("{\"format\":\"rikkihub-book\",\"version\":1,\"items\":[]}")
        val remoteCh1 = File(remoteNovel, "ch1.md")
        remoteCh1.writeText("v1 on pc")

        val pulled = syncedBackend.readTextSnapshot("book1", "ch1.md", WorkspaceStorageArea.FILES)
        assertEquals("v1 on pc", pulled.content)

        // Same-size PC edit in same mtime second must be detected on next pull/CAS write.
        val mtime = remoteCh1.lastModified()
        remoteCh1.writeText("v2 on pc")
        remoteCh1.setLastModified(mtime)

        try {
            syncedBackend.writeTextWithRevision("book1", "ch1.md", "phone edit", pulled.revision)
            fail("Expected conflict after PC edit")
        } catch (_: WorkspaceFileRevisionConflictException) {
            // expected
        }

        val latest = syncedBackend.readTextSnapshot("book1", "ch1.md", WorkspaceStorageArea.FILES)
        assertEquals("v2 on pc", latest.content)

        syncedBackend.writeTextWithRevision("book1", "ch1.md", "v3 from phone", latest.revision)
        assertEquals("v3 from phone", remoteCh1.readText())

        // Deleting workspace on phone leaves PC files intact.
        syncedBackend.deleteWorkspace("book1")
        assertTrue(remoteCh1.isFile)
        assertEquals("v3 from phone", remoteCh1.readText())
    }

    @Test
    fun `binding or re-pointing a remote book never touches the local files area`() = runBlocking {
        val localFiles = localBackend.filesDir("book1").apply { mkdirs() }
        File(localFiles, ".book").mkdirs()
        File(localFiles, ".book/book.json").writeText("{\"format\":\"rikkihub-book\",\"version\":1,\"items\":[]}")
        File(localFiles, "local-ch1.md").writeText("written on the phone")
        File(server.rootDir, "novel/pc-ch1.md").writeText("written on the pc")

        assertEquals(listOf("pc-ch1.md"), syncedBackend.listFiles("book1", "", WorkspaceStorageArea.FILES).map { it.name })
        assertEquals("written on the phone", File(localFiles, "local-ch1.md").readText())
        assertTrue(File(localFiles, ".book/book.json").isFile)

        File(server.rootDir, "other").mkdirs()
        File(server.rootDir, "other/b.md").writeText("other book")
        remotePath = "/other"
        pool.evict("book1")
        assertEquals(listOf("b.md"), syncedBackend.listFiles("book1", "", WorkspaceStorageArea.FILES).map { it.name })
        assertEquals("written on the phone", File(localFiles, "local-ch1.md").readText())
        assertTrue(File(server.rootDir, "novel/pc-ch1.md").isFile)
    }

    @Test
    fun `guest paths inside the PC folder resolve to the mirror, never to the phone files area`() {
        File(localBackend.filesDir("book1").apply { mkdirs() }, "ch1.md").writeText("phone copy")
        File(server.rootDir, "novel/ch1.md").writeText("pc copy")
        val mounts = WorkspaceMountSelection()

        for (guest in listOf("/workspace/ch1.md", "/novel/ch1.md")) {
            assertTrue(guest, syncedBackend.rootfsStat("book1", guest, mounts).isFile)
            val resolved = syncedBackend.resolveRootfsFile("book1", guest, mounts)
            assertEquals(guest, File(syncedBackend.filesDir("book1"), "ch1.md").canonicalFile, resolved?.canonicalFile)
            assertEquals(guest, "pc copy", resolved?.readText())
        }
        assertEquals("phone copy", File(localBackend.filesDir("book1"), "ch1.md").readText())
    }
}

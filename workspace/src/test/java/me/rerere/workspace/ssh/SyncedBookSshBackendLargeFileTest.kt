package me.rerere.workspace.ssh

import kotlinx.coroutines.runBlocking
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceFileOperationException
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceStorageArea
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

class SyncedBookSshBackendLargeFileTest {
    @get:Rule
    val server = SshTestServerRule()

    private lateinit var localBase: File
    private lateinit var tempRoot: File
    private lateinit var localBackend: LocalWorkspaceBackend
    private lateinit var pool: SshConnectionPool
    private lateinit var sshBackend: SshWorkspaceBackend
    private lateinit var syncedBackend: SyncedBookSshBackend

    @Before
    fun setUp() {
        localBase = Files.createTempDirectory("book-1a13-local-").toFile()
        tempRoot = Files.createTempDirectory("book-1a13-temp-").toFile()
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
                    remotePath = "/novel",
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
    fun `1A-13 pushing a file exceeding 16MB sync limit must fail fast with CONTENT_TOO_LARGE instead of uploading then breaking pull`(): Unit = runBlocking {
        val remoteNovel = File(server.rootDir, "novel")
        File(remoteNovel, "ch1.md").writeText("hello")
        val oversized = File(tempRoot, "huge.bin")
        RandomAccessFile(oversized, "rw").use { raf ->
            raf.setLength(16L * 1024 * 1024 + 1024L)
        }

        try {
            oversized.inputStream().use { ins ->
                syncedBackend.importFile(
                    root = "book1",
                    destinationPath = "",
                    area = WorkspaceStorageArea.FILES,
                    fileName = "huge.bin",
                    inputStream = ins,
                )
            }
            fail("Expected CONTENT_TOO_LARGE when pushing a >16MB file to synced remote book")
        } catch (e: WorkspaceFileOperationException) {
            assertEquals(WorkspaceFileOperationException.CONTENT_TOO_LARGE, e.code)
        }

        // Oversized file must not have been uploaded to PC or left behind in the local mirror.
        assertFalse("Oversized file must not land on PC", File(remoteNovel, "huge.bin").exists())
        assertFalse(
            "Oversized file must not remain in local mirror after rejected push",
            File(localBackend.filesDir("book1.remote"), "huge.bin").exists(),
        )
    }

    @Test
    fun `1A-13 same-size replacement preserving old mtime still pushes to PC without false hash cache hit`(): Unit = runBlocking {
        val remoteNovel = File(server.rootDir, "novel")
        val remoteFile = File(remoteNovel, "ch1.md").apply { writeText("AAAA") }
        val oldTime = System.currentTimeMillis() - 60_000L
        remoteFile.setLastModified(oldTime)

        // Initial pull populates mirror + localHashCache.
        assertEquals("AAAA", syncedBackend.readTextSnapshot("book1", "ch1.md", WorkspaceStorageArea.FILES).content)
        val mirrorFile = File(localBackend.filesDir("book1.remote"), "ch1.md")
        mirrorFile.setLastModified(oldTime)

        // Overwrite with same size AND explicitly preserve the old mtime (simulating copy/extract).
        syncedBackend.withWriteThrough("book1") { filesDir ->
            val target = File(filesDir, "ch1.md")
            target.writeText("BBBB")
            target.setLastModified(oldTime)
        }

        assertEquals("Same-size edit with preserved old mtime must push to PC", "BBBB", remoteFile.readText())
    }

    @Test
    fun `1A-13 PC file growing beyond 16MB removes stale local mirror copy instead of showing outdated content`(): Unit = runBlocking {
        val remoteNovel = File(server.rootDir, "novel")
        val remoteFile = File(remoteNovel, "appendix.bin").apply { writeText("small-v1") }
        assertEquals("small-v1", syncedBackend.readTextSnapshot("book1", "appendix.bin", WorkspaceStorageArea.FILES).content)
        val mirrorFile = File(localBackend.filesDir("book1.remote"), "appendix.bin")
        org.junit.Assert.assertTrue(mirrorFile.isFile)

        // PC file grows beyond 16 MiB.
        RandomAccessFile(remoteFile, "rw").use { raf ->
            raf.setLength(16L * 1024 * 1024 + 4096L)
        }

        syncedBackend.pull("book1")
        assertFalse("Stale local mirror copy must be removed when PC file exceeds 16 MiB", mirrorFile.exists())
    }
}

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
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Group 3 regression tests for 1A-8 (write-through push failure normalization, delete error propagation,
 * divergence healing) and 1A-9 (file <-> directory replacement on both pull and push).
 */
class SyncedBookSshBackendGroup3Test {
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
        localBase = Files.createTempDirectory("book-g3-local-ws-").toFile()
        tempRoot = Files.createTempDirectory("book-g3-temp-").toFile()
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
        server.rootDir.walkTopDown().forEach { runCatching { it.setWritable(true, false) } }
        pool.closeAll()
        localBase.deleteRecursively()
        tempRoot.deleteRecursively()
    }

    @Test
    fun `1A-8 mid-push failure wraps SSH error and next pull heals dirty file and orphan without silent divergence`() = runBlocking {
        val remoteNovel = File(server.rootDir, "novel")
        val remoteSub = File(remoteNovel, "sub").apply { mkdirs() }
        val remoteA = File(remoteNovel, "a.md").apply { writeText("a-v1") }
        val remoteB = File(remoteSub, "b.md").apply { writeText("b-v1") }
        // Keep anchor.md at current mtime while sub/b.md is 60s older so anchorMtimeSec - 2 > b.mTime
        // and the subsequent pull truly hits the non-racy unchangedMeta branch.
        File(remoteNovel, "anchor.md").writeText("anchor")
        val oldTime = System.currentTimeMillis() - 60_000L
        remoteA.setLastModified(oldTime)
        remoteB.setLastModified(oldTime)

        assertEquals("b-v1", syncedBackend.readTextSnapshot("book1", "sub/b.md", WorkspaceStorageArea.FILES).content)

        // Make remote sub directory read-only so uploading sub/b.md & sub/c.md fails during push.
        assertTrue(remoteSub.setWritable(false, false))
        try {
            try {
                syncedBackend.withWriteThrough("book1") { filesDir ->
                    File(filesDir, "a.md").writeText("a-v2")
                    File(filesDir, "sub/b.md").writeText("b-v2-dirty")
                    File(filesDir, "sub/c.md").writeText("c-orphan")
                }
                fail("Expected WorkspaceFileOperationException when remote push fails")
            } catch (e: WorkspaceFileOperationException) {
                assertEquals(WorkspaceFileOperationException.FILE_IO_ERROR, e.code)
            }
        } finally {
            remoteSub.setWritable(true, false)
        }

        // Next pull must NOT leave local sub/b.md silently diverged at "b-v2-dirty" nor keep orphan sub/c.md.
        assertEquals("b-v1", syncedBackend.readTextSnapshot("book1", "sub/b.md", WorkspaceStorageArea.FILES).content)
        val mirrorFiles = syncedBackend.filesDir("book1")
        assertFalse("Orphan unpushed file sub/c.md must be reconciled away on next pull", File(mirrorFiles, "sub/c.md").exists())
    }

    @Test
    fun `1A-8 push delete failure is propagated as FILE_IO_ERROR instead of silently swallowed`() = runBlocking {
        val remoteNovel = File(server.rootDir, "novel")
        val remoteLocked = File(remoteNovel, "locked").apply { mkdirs() }
        val remoteDel = File(remoteLocked, "keep.md").apply { writeText("must stay") }

        assertEquals("must stay", syncedBackend.readTextSnapshot("book1", "locked/keep.md", WorkspaceStorageArea.FILES).content)

        assertTrue(remoteLocked.setWritable(false, false))
        try {
            try {
                syncedBackend.deleteFile("book1", "locked/keep.md", recursive = false, area = WorkspaceStorageArea.FILES)
                fail("Expected deleteFile to fail when remote SFTP rm is denied")
            } catch (e: WorkspaceFileOperationException) {
                assertEquals(WorkspaceFileOperationException.FILE_IO_ERROR, e.code)
            }
        } finally {
            remoteLocked.setWritable(true, false)
        }

        assertTrue("Remote file must still exist after failed delete", remoteDel.isFile)
        // Next pull must restore the file in local mirror rather than pretending it was deleted.
        assertEquals("must stay", syncedBackend.readTextSnapshot("book1", "locked/keep.md", WorkspaceStorageArea.FILES).content)
    }

    @Test
    fun `1A-9 pull handles file-to-directory and directory-to-file replacement cleanly`() = runBlocking {
        val remoteNovel = File(server.rootDir, "novel")
        File(remoteNovel, "f2d").writeText("was a file")
        File(remoteNovel, "d2f/nested").mkdirs()
        File(remoteNovel, "d2f/nested/inner.md").writeText("was inside dir")

        syncedBackend.pull("book1")
        val mirror = syncedBackend.filesDir("book1")
        assertTrue(File(mirror, "f2d").isFile)
        assertTrue(File(mirror, "d2f/nested/inner.md").isFile)

        // Swap on PC: file f2d -> dir f2d/child.md; dir d2f -> file d2f.
        assertTrue(File(remoteNovel, "f2d").delete())
        File(remoteNovel, "f2d").mkdirs()
        File(remoteNovel, "f2d/child.md").writeText("now a dir child")
        assertTrue(File(remoteNovel, "d2f").deleteRecursively())
        File(remoteNovel, "d2f").writeText("now a regular file")

        assertTrue(syncedBackend.pull("book1"))
        assertTrue(File(mirror, "f2d").isDirectory)
        assertEquals("now a dir child", File(mirror, "f2d/child.md").readText())
        assertTrue(File(mirror, "d2f").isFile)
        assertEquals("now a regular file", File(mirror, "d2f").readText())
    }

    @Test
    fun `1A-9 push handles file-to-directory and directory-to-file replacement cleanly`() = runBlocking {
        val remoteNovel = File(server.rootDir, "novel")
        File(remoteNovel, "f2d").writeText("remote file")
        File(remoteNovel, "d2f/nested").mkdirs()
        File(remoteNovel, "d2f/nested/inner.md").writeText("remote nested")

        syncedBackend.pull("book1")

        syncedBackend.withWriteThrough("book1") { filesDir ->
            assertTrue(File(filesDir, "f2d").delete())
            File(filesDir, "f2d").mkdirs()
            File(filesDir, "f2d/child.md").writeText("pushed child")

            assertTrue(File(filesDir, "d2f").deleteRecursively())
            File(filesDir, "d2f").writeText("pushed file")
        }

        assertTrue(File(remoteNovel, "f2d").isDirectory)
        assertEquals("pushed child", File(remoteNovel, "f2d/child.md").readText())
        assertTrue(File(remoteNovel, "d2f").isFile)
        assertEquals("pushed file", File(remoteNovel, "d2f").readText())

        // Subsequent pull must stay clean and consistent.
        syncedBackend.pull("book1")
        val mirror = syncedBackend.filesDir("book1")
        assertEquals("pushed child", File(mirror, "f2d/child.md").readText())
        assertEquals("pushed file", File(mirror, "d2f").readText())
    }

    @Test
    fun `1A-9 case-only file rename on push preserves newly cased file`() = runBlocking {
        val remoteNovel = File(server.rootDir, "novel")
        File(remoteNovel, "ChapterOne.md").writeText("hello")
        syncedBackend.pull("book1")

        syncedBackend.withWriteThrough("book1") { filesDir ->
            assertTrue(File(filesDir, "ChapterOne.md").delete())
            File(filesDir, "chapterone.md").writeText("hello")
        }

        assertFalse(File(remoteNovel, "ChapterOne.md").exists())
        assertTrue(File(remoteNovel, "chapterone.md").isFile)
        assertEquals("hello", File(remoteNovel, "chapterone.md").readText())
    }

    @Test
    fun `1A-8 deleting directory with unsynced remote entry refuses blind recursive delete`() = runBlocking {
        val remoteNovel = File(server.rootDir, "novel")
        val dir = File(remoteNovel, "folder").apply { mkdirs() }
        File(dir, "ch1.md").writeText("chapter")
        val gitDir = File(dir, ".git").apply { mkdirs() }
        val gitHead = File(gitDir, "HEAD").apply { writeText("ref: refs/heads/main\n") }

        syncedBackend.pull("book1")

        try {
            syncedBackend.deleteFile("book1", "folder", recursive = true, area = WorkspaceStorageArea.FILES)
            fail("Expected deleteFile to refuse deleting remote dir containing unsynced .git")
        } catch (e: WorkspaceFileOperationException) {
            assertEquals(WorkspaceFileOperationException.FILE_IO_ERROR, e.code)
        }
        assertTrue("Unsynced .git/HEAD on PC must never be wiped", gitHead.isFile)
    }
}

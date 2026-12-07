package me.rerere.workspace.ssh

import kotlinx.coroutines.runBlocking
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceTransferMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RoutingWorkspaceBackendTest {
    @get:Rule
    val server = SshTestServerRule()

    private lateinit var localBase: File
    private lateinit var tempRoot: File
    private lateinit var localBackend: LocalWorkspaceBackend
    private lateinit var pool: SshConnectionPool
    private lateinit var routing: RoutingWorkspaceBackend

    @Before
    fun setUp() {
        localBase = Files.createTempDirectory("routing-local-ws-").toFile()
        tempRoot = Files.createTempDirectory("routing-temp-").toFile()
        val manager = WorkspaceManager(localBase)
        localBackend = LocalWorkspaceBackend(manager, RootfsInstaller(manager), tempRoot, null)
        File(server.rootDir, "pc").mkdirs()
        File(server.rootDir, "novel").mkdirs()
        pool = SshConnectionPool({ root ->
            val remotePath = when (root) {
                "remote" -> "/pc"
                "book" -> "/novel"
                else -> return@SshConnectionPool null
            }
            SshTarget(
                config = SshEndpointConfig(
                    host = "127.0.0.1",
                    port = server.port,
                    username = "tester",
                    authType = SshAuthType.PASSWORD,
                    remotePath = remotePath,
                    trustedFingerprint = server.fingerprint,
                ),
                secret = SshSecret.Password("secret123"),
                isBookMode = root == "book",
            )
        })
        val ssh = SshWorkspaceBackend(pool, localBackend, tempRoot)
        routing = RoutingWorkspaceBackend(
            local = localBackend,
            ssh = ssh,
            syncedBook = SyncedBookSshBackend(pool, ssh, localBackend),
            selector = { root ->
                when (root) {
                    "remote" -> WorkspaceBackendKind.SSH_DIRECT
                    "book" -> WorkspaceBackendKind.SSH_SYNCED_BOOK
                    else -> WorkspaceBackendKind.LOCAL
                }
            },
        )
        localBackend.ensureWorkspace("phone")
    }

    @After
    fun tearDown() {
        pool.closeAll()
        localBase.deleteRecursively()
        tempRoot.deleteRecursively()
    }

    private fun fillFolder(dir: File, count: Int) {
        File(dir, "nested").mkdirs()
        File(dir, "nested/deep.md").writeText("deep")
        repeat(count) { File(dir, "f%04d.md".format(it)).writeText("file $it") }
    }

    private fun relativeFiles(dir: File): Set<String> =
        dir.walkTopDown().filter { it.isFile }.map { it.relativeTo(dir).invariantSeparatorsPath }.toSet()

    @Test
    fun `moving a folder over 500 entries from the phone to the pc keeps every file`() = runBlocking {
        val source = File(localBackend.filesDir("phone"), "big").apply { mkdirs() }
        fillFolder(source, 520)
        val expected = relativeFiles(source)

        val item = routing.transferFiles("phone", listOf("big"), "remote", "", WorkspaceTransferMode.MOVE) {}.items.single()

        assertNull(item.error)
        assertEquals(expected, relativeFiles(File(server.rootDir, "pc/big")))
        assertFalse(source.exists())
    }

    @Test
    fun `moving a folder over 500 entries from the pc to the phone keeps every file`() = runBlocking {
        val source = File(server.rootDir, "pc/big").apply { mkdirs() }
        fillFolder(source, 520)
        val expected = relativeFiles(source)

        val item = routing.transferFiles("remote", listOf("big"), "phone", "", WorkspaceTransferMode.MOVE) {}.items.single()

        assertNull(item.error)
        assertEquals(expected, relativeFiles(File(localBackend.filesDir("phone"), "big")))
        assertFalse(source.exists())
    }

    @Test
    fun `cross-backend copy of a folder and its own child copies the folder once`() = runBlocking {
        val source = File(localBackend.filesDir("phone"), "dir").apply { mkdirs() }
        File(source, "a.md").writeText("a")

        val result = routing.transferFiles("phone", listOf("dir", "dir/a.md"), "remote", "", WorkspaceTransferMode.COPY) {}

        assertEquals(listOf("dir"), result.items.map { it.source })
        assertTrue(File(server.rootDir, "pc/dir/a.md").isFile)
        assertFalse(File(server.rootDir, "pc/a.md").exists())
    }

    @Test
    fun `a folder over 500 entries moves into a remote book and back out of it intact`() = runBlocking {
        val source = File(localBackend.filesDir("phone"), "big").apply { mkdirs() }
        fillFolder(source, 520)
        val expected = relativeFiles(source)

        val inward = routing.transferFiles("phone", listOf("big"), "book", "", WorkspaceTransferMode.MOVE) {}.items.single()
        assertNull(inward.error)
        assertEquals(expected, relativeFiles(File(server.rootDir, "novel/big")))
        assertEquals(expected, relativeFiles(File(routing.filesDir("book"), "big")))
        assertFalse(source.exists())

        val outward = routing.transferFiles("book", listOf("big"), "phone", "", WorkspaceTransferMode.MOVE) {}.items.single()
        assertNull(outward.error)
        assertEquals(expected, relativeFiles(File(localBackend.filesDir("phone"), "big")))
        assertFalse(File(server.rootDir, "novel/big").exists())
    }
}

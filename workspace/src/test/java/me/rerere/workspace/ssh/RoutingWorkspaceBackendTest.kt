package me.rerere.workspace.ssh

import kotlinx.coroutines.runBlocking
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceMountSelection
import me.rerere.workspace.WorkspaceSearchMatch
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

            )
        })
        val ssh = SshWorkspaceBackend(pool, localBackend, tempRoot)
        routing = RoutingWorkspaceBackend(
            local = localBackend,
            ssh = ssh,
            selector = { root ->
                when (root) {
                    "remote" -> WorkspaceBackendKind.SSH_DIRECT
                    "book" -> WorkspaceBackendKind.SSH_DIRECT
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

    private val fileRoots
        get() = mapOf("phone" to localBackend.filesDir("phone"), "remote" to server.rootDir.resolve("pc"))

    @Test
    fun `listing and matching paths include every entry in a large directory`() {
        val names = (1..601).map { "第 " + it.toString().padStart(3, '0') + " 章.md" }
        val listings = fileRoots.flatMap { (root, files) ->
            val dir = files.resolve("卷 一").apply { mkdir() }
            for (name in names) dir.resolve(name).createNewFile()
            listOf(
                "$root list" to routing.listFiles(root, "卷 一"),
                "$root glob" to routing.glob(root, "**/*.md"),
                "$root listRootfs" to routing.listRootfs(root, "/workspace/卷 一", WorkspaceMountSelection()),
            )
        }
        assertEquals(listings.associate { it.first to names.size }, listings.associate { it.first to it.second.size })
        for ((source, entries) in listings) assertEquals(source, names, entries.map { it.name }.sorted())
    }

    @Test
    fun `grep returns all matching lines across files`() {
        val matches = fileRoots.mapValues { (root, files) ->
            files.resolve("a.md").writeText("场景 1\r\n".repeat(101))
            files.resolve("b.md").writeText("开头\n场景 2")
            files.resolve("draft.txt").writeText("场景 3")
            routing.grep(root, """场景 \d""", regex = true, includeGlob = "*.md")
        }
        assertEquals(mapOf("phone" to 102, "remote" to 102), matches.mapValues { it.value.size })
        for ((root, hits) in matches) {
            assertEquals(root, (1..101).toList(), hits.filter { it.path == "a.md" }.map { it.line })
            assertEquals(root, WorkspaceSearchMatch("b.md", 2, "场景 2"), hits.single { it.path == "b.md" })
        }
    }

    @Test
    fun `grep skips binary files without losing text hits in the same folder`() {
        for ((root, files) in fileRoots) {
            files.resolve("a.md").writeText("match\n")
            files.resolve("b.bin").writeText("match\n".repeat(2048) + "\u0000")
            files.resolve("c.md").writeText("another MATCH")
            assertEquals(root, listOf("a.md", "c.md"), routing.grep(root, "match").map { it.path }.sorted())
        }
    }

    @Test
    fun `grep reads a large file through its final unterminated line`() {
        val name = "卷 ?*.md"
        val matches = fileRoots.mapValues { (root, files) ->
            files.resolve(name).writeText(("x".repeat(1022) + "\r\n").repeat(1024) + "收尾🎯")
            files.resolve("卷 1.md").writeText("收尾")
            routing.grep(root, "收尾", path = name)
        }
        val last = WorkspaceSearchMatch(name, 1025, "收尾🎯")
        assertEquals(fileRoots.mapValues { listOf(last) }, matches)
    }

    @Test
    fun `listed names preserve exact whitespace when reading on both backends`() {
        for ((root, files) in fileRoots) {
            val dir = files.resolve("稿子").apply { mkdirs() }
            val names = listOf("卷一.md", "卷一.md ", "卷\n二.md", "卷三?.md", "卷*四.md")
            names.forEachIndexed { index, name -> dir.resolve(name).writeText("chapter $index") }
            val mounts = WorkspaceMountSelection(filesScope = "稿子")
            val entries = routing.listRootfs(root, "/workspace/稿子", mounts)
            assertEquals(root, names.toSet(), entries.map { it.name }.toSet())
            for (entry in entries) {
                val content = routing.readRootfsFileBounded(root, entry.path, 200L, mounts) { it.reader().readText() }
                assertEquals("$root ${entry.name}", "chapter ${names.indexOf(entry.name)}", content)
            }
        }
    }

    @Test
    fun `model writes over two MiB and range reads pass eight MiB on both backends`() {
        val mounts = WorkspaceMountSelection()
        val body = "abcde\n".repeat(1_500_000) + "最后一行🎯"
        val expected = body.encodeToByteArray()
        for ((root, files) in fileRoots) {
            val path = "/workspace/long.md"
            routing.writeRootfsText(root, path, body, overwrite = true, mounts = mounts)
            assertTrue(root, expected.contentEquals(files.resolve("long.md").readBytes()))
            val count = routing.readRootfsFileBounded(root, path, Int.MAX_VALUE.toLong(), mounts) { input ->
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                }
                total
            }
            assertEquals(root, expected.size, count)
        }
    }

    @Test
    fun `large text opens and still matches the revision after saving`() {
        val text = ("文字".repeat(100) + "\n").repeat(1800)
        for ((root, files) in fileRoots) {
            val path = "长稿.md"
            files.resolve(path).writeText(text)
            assertTrue(root, routing.readText(root, path) == text)
            val snapshot = routing.readTextSnapshot(root, path)
            assertTrue(root, snapshot.content == text)
            val saved = routing.writeTextWithRevision(root, path, text + "完", snapshot.revision)
            val reopened = routing.readTextSnapshot(root, path)
            assertEquals(root, saved.revision, reopened.revision)
            assertTrue(root, reopened.content == text + "完")
        }
    }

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
    fun `a folder over 500 entries moves into a previously mirrored directory and back through direct SFTP`() = runBlocking {
        val source = File(localBackend.filesDir("phone"), "big").apply { mkdirs() }
        fillFolder(source, 520)
        val expected = relativeFiles(source)

        val inward = routing.transferFiles("phone", listOf("big"), "book", "", WorkspaceTransferMode.MOVE) {}.items.single()
        assertNull(inward.error)
        assertEquals(expected, relativeFiles(File(server.rootDir, "novel/big")))
        assertFalse(File(localBackend.filesDir("book"), "big").exists())
        assertFalse(source.exists())

        val outward = routing.transferFiles("book", listOf("big"), "phone", "", WorkspaceTransferMode.MOVE) {}.items.single()
        assertNull(outward.error)
        assertEquals(expected, relativeFiles(File(localBackend.filesDir("phone"), "big")))
        assertFalse(File(server.rootDir, "novel/big").exists())
    }
}

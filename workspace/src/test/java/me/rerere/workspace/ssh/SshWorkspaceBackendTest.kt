package me.rerere.workspace.ssh

import kotlinx.coroutines.runBlocking
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceFileAlreadyExistsException
import me.rerere.workspace.WorkspaceFileRevisionConflictException
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceMountSelection
import me.rerere.workspace.WorkspaceShellRequest
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.WorkspaceSubprocessRequest
import me.rerere.workspace.WorkspaceTransferMode
import me.rerere.workspace.WorkspaceTextWriteGuard
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipInputStream

class SshWorkspaceBackendTest {
    @get:Rule
    val server = SshTestServerRule()

    private lateinit var localBase: File
    private lateinit var tempRoot: File
    private lateinit var localBackend: LocalWorkspaceBackend
    private var currentTarget: SshTarget? = null
    private lateinit var pool: SshConnectionPool
    private lateinit var sshBackend: SshWorkspaceBackend

    @Before
    fun setUp() {
        localBase = Files.createTempDirectory("ssh-local-ws-").toFile()
        tempRoot = Files.createTempDirectory("ssh-temp-").toFile()
        val manager = WorkspaceManager(localBase)
        localBackend = LocalWorkspaceBackend(manager, RootfsInstaller(manager), tempRoot, null)
        pool = SshConnectionPool({ root -> if (root == "ws1") currentTarget else null })
        sshBackend = SshWorkspaceBackend(pool, localBackend, tempRoot)
    }

    @After
    fun tearDown() {
        pool.closeAll()
        localBase.deleteRecursively()
        tempRoot.deleteRecursively()
    }

    private fun passwordTarget(remotePath: String = "/", fp: String? = server.fingerprint): SshTarget = SshTarget(
        config = SshEndpointConfig(
            host = "127.0.0.1",
            port = server.port,
            username = "tester",
            authType = SshAuthType.PASSWORD,
            remotePath = remotePath,
            trustedFingerprint = fp,
        ),
        secret = SshSecret.Password("secret123"),
    )

    @Test
    fun `browsing the remote root includes directories past the first 500`() {
        val names = (1..501).map { "dir" + it.toString().padStart(3, '0') }
        names.forEach { server.rootDir.resolve(it).mkdir() }
        val target = passwordTarget()
        val result = pool.probeAndBrowse(target.config, target.secret, acceptNewHostKey = false, browsePath = "/")
        assertEquals(names.size, result.directories.size)
        assertEquals(names, result.directories.map { it.name })
    }

    @Test
    fun `listed names with significant edge spaces never open or save their neighbors`() {
        currentTarget = passwordTarget()
        val area = WorkspaceStorageArea.FILES
        val files = linkedMapOf("卷一.md" to "normal", "卷一.md " to "trailing", " 卷一.md" to "leading")
        for ((name, text) in files) server.rootDir.resolve(name).writeText(text)
        val entries = sshBackend.listFiles("ws1", "", area)
        assertEquals(files.keys, entries.map { it.path }.toSet())
        for (entry in entries) {
            val name = entry.path
            val snapshot = sshBackend.readTextSnapshot("ws1", name, area)
            assertEquals(name, files.getValue(name), snapshot.content)
            val out = ByteArrayOutputStream()
            sshBackend.exportFile("ws1", name, area, out)
            assertEquals(name, snapshot.content, out.toString(Charsets.UTF_8.name()))
            sshBackend.writeTextWithRevision("ws1", name, "saved " + snapshot.content, snapshot.revision, null)
        }
        for ((name, text) in files) assertEquals(name, "saved $text", server.rootDir.resolve(name).readText())
        assertEquals("saved normal", sshBackend.readTextSnapshot("ws1", "   卷一.md   ", area).content)
        sshBackend.writeRootfsText("ws1", "/workspace/卷一.md ", "from tool", true, WorkspaceMountSelection(), false)
        assertEquals("from tool", server.rootDir.resolve("卷一.md ").readText())
        assertEquals("saved normal", server.rootDir.resolve("卷一.md").readText())
    }

    @Test
    fun `streaming grep preserves trailing empty matches and CRLF line numbers`() {
        currentTarget = passwordTarget()
        server.rootDir.resolve("empty.md").createNewFile()
        server.rootDir.resolve("text.md").writeText("a\r\n\r\nb\rc\n")
        val hits = sshBackend.grep("ws1", "^$", regex = true)
        assertEquals(listOf("empty.md" to 1, "text.md" to 2, "text.md" to 5), hits.map { it.path to it.line })
    }

    @Test
    fun `probe and browse verifies TOFU and rejects changed host key`() {
        File(server.rootDir, "projects/alpha").mkdirs()
        File(server.rootDir, "projects/beta").mkdirs()

        val probe = pool.probeAndBrowse(
            config = passwordTarget(fp = null).config,
            secret = SshSecret.Password("secret123"),
            acceptNewHostKey = true,
            browsePath = "/projects",
        )
        assertEquals(server.fingerprint, probe.fingerprint)
        assertEquals(listOf("alpha", "beta"), probe.directories.map { it.name })

        // Connecting without trusting fingerprint must fail before auth.
        currentTarget = passwordTarget(fp = null)
        try {
            sshBackend.listFiles("ws1", "", WorkspaceStorageArea.FILES)
            fail("Expected SshHostKeyUntrustedException")
        } catch (_: SshHostKeyUntrustedException) {
            // expected
        }

        // Rotating server host key must raise SshHostKeyChangedException.
        val oldFp = server.fingerprint
        val newFp = server.rotateHostKey()
        currentTarget = passwordTarget(fp = oldFp)
        try {
            sshBackend.listFiles("ws1", "", WorkspaceStorageArea.FILES)
            fail("Expected SshHostKeyChangedException")
        } catch (e: SshHostKeyChangedException) {
            assertEquals(oldFp, e.expectedFingerprint)
            assertEquals(newFp, e.actualFingerprint)
        }
    }

    @Test
    fun `private key authentication connects and lists files`() {
        val kp = SshTestServerRule.generateEd25519KeyPair()
        server.acceptedPublicKey = kp.public
        File(server.rootDir, "hello.md").writeText("hi ssh")

        currentTarget = SshTarget(
            config = SshEndpointConfig(
                host = "127.0.0.1",
                port = server.port,
                username = "tester",
                authType = SshAuthType.PRIVATE_KEY,
                remotePath = "/",
                trustedFingerprint = server.fingerprint,
            ),
            secret = SshSecret.PrivateKey(SshTestServerRule.toOpenSshPem(kp)),
        )
        assertEquals("hi ssh", sshBackend.readText("ws1", "hello.md"))

        pool.evict("ws1")
        currentTarget = currentTarget!!.copy(secret = SshSecret.PrivateKey(SshTestServerRule.toPkcs8Pem(kp)))
        assertEquals("hi ssh", sshBackend.readText("ws1", "hello.md"))
    }

    @Test
    fun `a guarded upload rechecks remote bytes before replacing the original`() {
        currentTarget = passwordTarget()
        val file = File(server.rootDir, "chapter.txt").apply { writeText("Base") }
        val baseline = sshBackend.readTextSnapshot("ws1", file.name).revision
        val stamp = file.lastModified()
        val guard = WorkspaceTextWriteGuard(
            validate = {},
            beforeWrite = { _, _, _ ->
                file.writeText("Edit")
                file.setLastModified(stamp)
            },
            written = { fail("The concurrent edit was overwritten") },
        )
        val failure = runCatching {
            sshBackend.writeTextWithRevision("ws1", file.name, "Reply", baseline, guard)
        }.exceptionOrNull()
        assertTrue(failure.toString(), failure is WorkspaceFileRevisionConflictException)
        assertEquals("Edit", file.readText())
        assertEquals(listOf(file.name), server.rootDir.list()!!.toList())
    }

    @Test
    fun `CAS write preserves CRLF and BOM and rejects same-second external edit`() {
        currentTarget = passwordTarget()
        val pcFile = File(server.rootDir, "note.txt")
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        pcFile.writeBytes(bom + "line1\r\nline2\r\n".toByteArray())

        val snap = sshBackend.readTextSnapshot("ws1", "note.txt", WorkspaceStorageArea.FILES)
        assertEquals("line1\nline2\n", snap.content)

        // Same-size external edit with identical mtime second must still trigger conflict via SHA-256.
        val mtime = pcFile.lastModified()
        pcFile.writeBytes(bom + "line1\r\nlineX\r\n".toByteArray())
        pcFile.setLastModified(mtime)

        try {
            sshBackend.writeTextWithRevision("ws1", "note.txt", "line1\nphone\n", snap.revision)
            fail("Expected revision conflict")
        } catch (_: WorkspaceFileRevisionConflictException) {
            // expected
        }

        // Refresh and write cleanly, preserving BOM and CRLF.
        val snap2 = sshBackend.readTextSnapshot("ws1", "note.txt", WorkspaceStorageArea.FILES)
        val saved = sshBackend.writeTextWithRevision("ws1", "note.txt", "line1\nphone\n", snap2.revision)
        assertEquals(snap2.revision != saved.revision, true)
        val raw = pcFile.readBytes()
        assertTrue(raw.copyOfRange(0, 3).contentEquals(bom))
        assertEquals("line1\r\nphone\r\n", String(raw, 3, raw.size - 3))
    }

    @Test
    fun `CRUD, glob, grep, archive, and filesScope confinement enforce boundaries`() = runBlocking {
        File(server.rootDir, "proj/sub").mkdirs()
        File(server.rootDir, "proj/a.txt").writeText("alpha needle\nsecond line")
        File(server.rootDir, "proj/sub/b.md").writeText("needle inside sub")
        File(server.rootDir, "secret.txt").writeText("outside scope")
        currentTarget = passwordTarget(remotePath = "/proj")

        // Exclusive creation
        sshBackend.createFile("ws1", "c.txt", "created")
        try {
            sshBackend.createFile("ws1", "c.txt", "dup")
            fail("Expected WorkspaceFileAlreadyExistsException")
        } catch (_: WorkspaceFileAlreadyExistsException) {
            // expected
        }

        // Glob & grep
        assertEquals(listOf("sub/b.md"), sshBackend.glob("ws1", "**/*.md").map { it.path })
        val matches = sshBackend.grep("ws1", "needle")
        assertEquals(2, matches.size)

        // Path traversal refused
        try {
            sshBackend.readText("ws1", "../secret.txt")
            fail("Expected traversal failure")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        // filesScope confinement
        val scopedMounts = WorkspaceMountSelection(filesScope = "sub")
        assertTrue(sshBackend.rootfsStat("ws1", "/workspace/sub/b.md", scopedMounts).exists)
        try {
            sshBackend.rootfsStat("ws1", "/workspace/a.txt", scopedMounts)
            fail("Expected filesScope refusal")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        // Export ZIP
        val zipOut = ByteArrayOutputStream()
        val zipRes = sshBackend.exportArchive("ws1", listOf("sub", "a.txt"), WorkspaceStorageArea.FILES, zipOut)
        assertEquals(2, zipRes.fileCount)
        val entries = mutableListOf<String>()
        ZipInputStream(zipOut.toByteArray().inputStream()).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                entries += e.name
            }
        }
        assertTrue("sub/b.md" in entries && "a.txt" in entries)

        // Move & delete workspace never touches PC root
        sshBackend.transferFiles("ws1", listOf("a.txt"), "ws1", "sub", WorkspaceTransferMode.COPY)
        assertTrue(File(server.rootDir, "proj/sub/a.txt").isFile)
        assertTrue(sshBackend.deleteWorkspace("ws1"))
        assertTrue(File(server.rootDir, "proj/sub/a.txt").isFile)
    }

    @Test
    fun `executeCommand, openSubprocess, and openShell work on remote server`() = runBlocking {
        File(server.rootDir, "work").mkdirs()
        currentTarget = passwordTarget(remotePath = "/work")

        val cmdRes = sshBackend.executeCommand("ws1", "pwd && echo ok-exec")
        assertEquals(0, cmdRes.exitCode)
        assertTrue(cmdRes.stdout.contains("ok-exec"))

        val sub = sshBackend.openSubprocess("ws1", WorkspaceSubprocessRequest(command = listOf("sh", "-c", "cat; echo done")))
        sub.stdin.write("hello-pipe\n".toByteArray())
        sub.stdin.close()
        assertEquals(0, sub.awaitExit())
        val subOut = sub.stdout.bufferedReader().readText()
        assertTrue(subOut.contains("hello-pipe") && subOut.contains("done"))
        sub.close()

        val pty = sshBackend.openShell("ws1", WorkspaceShellRequest(rows = 24, columns = 80))
        pty.write("echo pty-alive\nexit\n".toByteArray())
        assertEquals(0, pty.awaitExit())
        val buf = ByteArray(4096)
        val sb = StringBuilder()
        while (true) {
            val n = pty.read(buf)
            if (n <= 0) break
            sb.append(String(buf, 0, n))
        }
        assertNotNull(sb.toString())
        assertFalse(sb.isEmpty())
        pty.close()
    }

    @Test
    fun `names with glob characters address exactly one file`() {
        val dir = File(server.rootDir, "glob").apply { mkdirs() }
        File(dir, "Why?.md").writeText("question")
        File(dir, "Whya.md").writeText("sibling a")
        File(dir, "Whyb.md").writeText("sibling b")
        File(dir, "draft*.txt").writeText("star")
        File(dir, "draft1.txt").writeText("draft one")
        File(dir, "sub?").mkdirs()
        File(dir, "sub?/inner.md").writeText("inner")
        File(dir, "sub?/back\\slash*.md").writeText("backslash")
        File(dir, "subx").mkdirs()
        File(dir, "subx/keep.md").writeText("keep")
        File(dir, "only1.md").writeText("must survive")
        currentTarget = passwordTarget(remotePath = "/glob")

        // A missing name with a wildcard must not resolve to (and delete) the one file it happens to match.
        assertFalse(sshBackend.deleteFile("ws1", "only?.md", recursive = false, area = WorkspaceStorageArea.FILES))
        assertEquals("must survive", File(dir, "only1.md").readText())

        assertTrue(sshBackend.deleteFile("ws1", "Why?.md", recursive = false, area = WorkspaceStorageArea.FILES))
        assertFalse(File(dir, "Why?.md").exists())
        assertEquals("sibling a", File(dir, "Whya.md").readText())
        assertEquals("sibling b", File(dir, "Whyb.md").readText())

        assertEquals("star", sshBackend.readText("ws1", "draft*.txt"))
        assertEquals(listOf("back\\slash*.md", "inner.md"), sshBackend.listFiles("ws1", "sub?", WorkspaceStorageArea.FILES).map { it.name })

        sshBackend.moveFile("ws1", "draft*.txt", "final.txt", overwrite = false)
        assertEquals("star", File(dir, "final.txt").readText())
        assertEquals("draft one", File(dir, "draft1.txt").readText())

        assertTrue(sshBackend.deleteFile("ws1", "sub?", recursive = true, area = WorkspaceStorageArea.FILES))
        assertFalse(File(dir, "sub?").exists())
        assertEquals("keep", File(dir, "subx/keep.md").readText())
    }
}

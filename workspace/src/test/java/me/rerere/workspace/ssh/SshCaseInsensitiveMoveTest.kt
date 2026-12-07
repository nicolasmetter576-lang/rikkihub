package me.rerere.workspace.ssh

import com.google.common.jimfs.Configuration
import com.google.common.jimfs.Jimfs
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceStorageArea
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.FileSystem
import java.nio.file.Files
import java.nio.file.Path

/** A PC folder on a case-insensitive file system (Windows, default macOS), served from an in-memory macOS-style file system. */
class SshCaseInsensitiveMoveTest {
    private lateinit var fs: FileSystem
    private lateinit var pc: Path
    private lateinit var sshd: SshServer
    private lateinit var pool: SshConnectionPool
    private lateinit var ssh: SshWorkspaceBackend
    private lateinit var localBase: File

    @Before
    fun setUp() {
        fs = Jimfs.newFileSystem(Configuration.osX().toBuilder().setAttributeViews("basic", "owner", "posix", "unix").build())
        pc = Files.createDirectories(fs.getPath("/pc"))
        localBase = Files.createTempDirectory("ci-move-").toFile()
        sshd = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = SimpleGeneratorHostKeyProvider(File(localBase, "hostkey.ser").toPath())
            passwordAuthenticator = PasswordAuthenticator { user, pass, _ -> user == "tester" && pass == "secret" }
            subsystemFactories = listOf(SftpSubsystemFactory.Builder().build())
            fileSystemFactory = VirtualFileSystemFactory(pc)
        }
        sshd.start()
        var config = SshEndpointConfig(
            host = "127.0.0.1",
            port = sshd.port,
            username = "tester",
            authType = SshAuthType.PASSWORD,
            remotePath = "/",
            trustedFingerprint = null,
        )
        val secret = SshSecret.Password("secret")
        pool = SshConnectionPool({ root -> if (root == "ws") SshTarget(config, secret) else null })
        config = config.copy(trustedFingerprint = pool.probeAndBrowse(config, secret, acceptNewHostKey = true).fingerprint)
        val manager = WorkspaceManager(File(localBase, "workspaces"))
        ssh = SshWorkspaceBackend(pool, LocalWorkspaceBackend(manager, RootfsInstaller(manager), localBase, null), File(localBase, "tmp"))
    }

    @After
    fun tearDown() {
        pool.closeAll()
        runCatching { sshd.stop(true) }
        fs.close()
        localBase.deleteRecursively()
    }

    private fun names(): List<String> = Files.list(pc).use { list -> list.map { it.fileName.toString() }.sorted().toList() }

    @Test
    fun `a case-only rename keeps the file whether or not overwrite is allowed`() {
        Files.writeString(pc.resolve("chapter1.md"), "chapter one")
        Files.createDirectories(pc.resolve("notes"))
        Files.writeString(pc.resolve("notes/a.md"), "note")

        ssh.moveFile("ws", "chapter1.md", "Chapter1.md", overwrite = true)
        assertEquals(listOf("Chapter1.md", "notes"), names())
        assertEquals("chapter one", Files.readString(pc.resolve("Chapter1.md")))

        ssh.moveFile("ws", "Chapter1.md", "CHAPTER1.md", overwrite = false)
        assertEquals(listOf("CHAPTER1.md", "notes"), names())

        ssh.moveFile("ws", "notes", "Notes", overwrite = true)
        assertEquals(listOf("CHAPTER1.md", "Notes"), names())
        assertEquals("note", Files.readString(pc.resolve("Notes/a.md")))
    }

    @Test
    fun `overwriting another file replaces it only once the move succeeded`() {
        Files.writeString(pc.resolve("a.md"), "new")
        Files.writeString(pc.resolve("b.md"), "old")

        ssh.moveFile("ws", "a.md", "b.md", overwrite = true)

        assertEquals(listOf("b.md"), names())
        assertEquals("new", Files.readString(pc.resolve("b.md")))
        assertFalse(ssh.stat("ws", "a.md", WorkspaceStorageArea.FILES).exists)
    }
}

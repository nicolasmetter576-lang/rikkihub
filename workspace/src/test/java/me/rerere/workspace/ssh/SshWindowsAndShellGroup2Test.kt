package me.rerere.workspace.ssh

import kotlinx.coroutines.runBlocking
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceMountSelection
import me.rerere.workspace.WorkspaceShellRequest
import me.rerere.workspace.WorkspaceSubprocessRequest
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.command.CommandFactory
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.server.shell.ShellFactory
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.PublicKey
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class SshWindowsAndShellGroup2Test {
    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val server = SshTestServerRule()

    @Test
    fun `1A-7 normalizeRemoteBase and joinRemote preserve Windows drive root trailing slash`() {
        assertEquals("C:/", SshRemotePaths.normalizeRemoteBase("C:/"))
        assertEquals("/C:/", SshRemotePaths.normalizeRemoteBase("/C:/"))
        assertEquals("C:/", SshRemotePaths.normalizeRemoteBase("C:\\"))
        assertEquals("C:/", SshRemotePaths.normalizeRemoteBase("C:"))
        assertEquals("/C:/", SshRemotePaths.normalizeRemoteBase("/C:"))
        assertEquals("C:/novel/ch1.md", SshRemotePaths.joinRemote("C:/", "novel/ch1.md"))
        assertEquals("/C:/novel/ch1.md", SshRemotePaths.joinRemote("/C:/", "novel/ch1.md"))
        assertEquals(
            "novel/ch1.md",
            SshRemotePaths.resolveRemoteRelativeFromGuestPath("/C:/", "/C:/novel/ch1.md", null),
        )
        assertEquals("", SshRemotePaths.resolveRemoteRelativeFromGuestPath("/C:/", "/C:/", null))
        assertEquals("/C:/", SshRemotePaths.parentRemotePath("/C:/novel"))
        assertEquals(null, SshRemotePaths.parentRemotePath("/C:/"))
        assertEquals("C:/", SshRemotePaths.parentRemotePath("C:/novel"))
        assertEquals(null, SshRemotePaths.parentRemotePath("C:/"))
        assertEquals("/", SshRemotePaths.parentRemotePath("/novel"))
        assertEquals(null, SshRemotePaths.parentRemotePath("/"))

        assertTrue(SshRemotePaths.isAbsoluteRemotePath("/home/alice/proj"))
        assertTrue(SshRemotePaths.isAbsoluteRemotePath("C:/novel"))
        assertTrue(SshRemotePaths.isAbsoluteRemotePath("/C:/"))
        assertTrue(SshRemotePaths.isAbsoluteRemotePath("C:\\"))
        assertFalse(SshRemotePaths.isAbsoluteRemotePath("~"))
        assertFalse(SshRemotePaths.isAbsoluteRemotePath("~/novel"))
        assertFalse(SshRemotePaths.isAbsoluteRemotePath("novel"))
        assertFalse(SshRemotePaths.isAbsoluteRemotePath("C:"))
        assertFalse(SshRemotePaths.isAbsoluteRemotePath("C:novel"))
        assertFalse(SshRemotePaths.isAbsoluteRemotePath("/home/../etc"))

        // PowerShell quoting escapes ASCII and curly single quotes.
        assertEquals("'it''s a ’’book’’'", SshRemotePaths.powerShellQuote("it's a ’book’"))

        // Shell probe parser handles multi-line PowerShell 5.1/7, cmd.exe, POSIX, and fish/unknown.
        assertEquals(
            RemoteShellKind.WINDOWS_POWERSHELL,
            SshConnectionPool.parseRemoteShellProbeOutput("RIKKI_CMD:%COMSPEC%\r\nRIKKI_PS:System.Collections.Hashtable\r\n"),
        )
        assertEquals(
            RemoteShellKind.WINDOWS_POWERSHELL,
            SshConnectionPool.parseRemoteShellProbeOutput("RIKKI_CMD:%COMSPEC%\nRIKKI_PS:PSVersionHashTable\n"),
        )
        assertEquals(
            RemoteShellKind.WINDOWS_CMD,
            SshConnectionPool.parseRemoteShellProbeOutput("RIKKI_CMD:C:\\Windows\\system32\\cmd.exe RIKKI_PS:\$PSVersionTable\r\n"),
        )
        assertEquals(
            RemoteShellKind.POSIX,
            SshConnectionPool.parseRemoteShellProbeOutput("RIKKI_CMD:%COMSPEC% RIKKI_PS:\n"),
        )
        assertEquals(
            RemoteShellKind.UNKNOWN,
            SshConnectionPool.parseRemoteShellProbeOutput("RIKKI_CMD:%COMSPEC%\n"),
        )
    }

    @Test
    fun `1A-7 POSIX wrapRemoteCommand groups compound commands so failed cd never runs fallback in HOME`() {
        val localBase = tmp.newFolder("ws-posix-group")
        val tempRoot = tmp.newFolder("tmp-posix-group")
        val manager = WorkspaceManager(localBase)
        val localBackend = LocalWorkspaceBackend(manager, RootfsInstaller(manager), tempRoot, null)
        val target = SshTarget(
            config = SshEndpointConfig(
                host = "127.0.0.1",
                port = server.port,
                username = "tester",
                authType = SshAuthType.PASSWORD,
                remotePath = "/does-not-exist-dir-xyz",
                trustedFingerprint = server.fingerprint,
            ),
            secret = SshSecret.Password("secret123"),
        )
        val pool = SshConnectionPool({ if (it == "ws1") target else null })
        val sshBackend = SshWorkspaceBackend(pool, localBackend, tempRoot)
        try {
            val result = sshBackend.executeCommand(
                root = "ws1",
                command = "echo OK || echo FALLBACK_RAN; echo AFTER_SEMI\necho SECOND_LINE",
                cwd = "",
                timeoutMillis = 10_000,
                stdin = null,
                mounts = WorkspaceMountSelection(),
                shellCompatibilityMode = false,
            )
            assertTrue("cd failure must produce non-zero exit code, got ${result.exitCode}", result.exitCode != 0)
            assertFalse("|| fallback must NOT run when cd fails, stdout=${result.stdout}", result.stdout.contains("FALLBACK_RAN"))
            assertFalse("; tail must NOT run when cd fails, stdout=${result.stdout}", result.stdout.contains("AFTER_SEMI"))
            assertFalse("newline tail must NOT run when cd fails, stdout=${result.stdout}", result.stdout.contains("SECOND_LINE"))
        } finally {
            pool.closeAll()
        }
    }

    @Test
    fun `1A-7 simulated Windows PowerShell OpenSSH receives Set-Location and call operator without cmd or POSIX syntax`() = runBlocking {
        val recordedExec = Collections.synchronizedList(mutableListOf<String>())
        val recordedShellInput = StringBuilder()
        val shellInputLatch = CountDownLatch(1)
        val (sshd, fp) = startSimulatedWindowsServer(
            probeStdout = "RIKKI_CMD:%COMSPEC% RIKKI_PS:System.Collections.Hashtable\r\n",
            recordedExec = recordedExec,
            onShellChunk = { chunk ->
                synchronized(recordedShellInput) { recordedShellInput.append(chunk) }
                if (chunk.contains("\n")) shellInputLatch.countDown()
            },
        )
        val localBase = tmp.newFolder("ws-win-ps")
        val tempRoot = tmp.newFolder("tmp-win-ps")
        val manager = WorkspaceManager(localBase)
        val localBackend = LocalWorkspaceBackend(manager, RootfsInstaller(manager), tempRoot, null)
        val target = SshTarget(
            config = SshEndpointConfig(
                host = "127.0.0.1",
                port = sshd.port,
                username = "tester",
                authType = SshAuthType.PASSWORD,
                remotePath = "/C:/Users/alice/novel",
                trustedFingerprint = fp,
            ),
            secret = SshSecret.Password("secret123"),
        )
        val pool = SshConnectionPool({ if (it == "ws-ps") target else null })
        val sshBackend = SshWorkspaceBackend(pool, localBackend, tempRoot)
        try {
            sshBackend.executeCommand(
                root = "ws-ps",
                command = "Get-ChildItem",
                cwd = "",
                timeoutMillis = 5_000,
                stdin = null,
                mounts = WorkspaceMountSelection(),
                shellCompatibilityMode = false,
            )
            val execCmd = recordedExec.last()
            assertFalse("PowerShell must not receive cmd.exe 'cd /d': $execCmd", execCmd.contains("cd /d"))
            assertTrue("PowerShell exec should use Set-Location -LiteralPath: $execCmd", execCmd.contains("Set-Location -LiteralPath"))

            val sub = sshBackend.openSubprocess(
                root = "ws-ps",
                request = WorkspaceSubprocessRequest(command = listOf("node", "script name.js")),
            )
            sub.awaitExit()
            sub.close()
            val subCmd = recordedExec.last()
            assertFalse("PowerShell subprocess must not contain POSIX exec: $subCmd", subCmd.contains("exec "))
            assertFalse("PowerShell subprocess must not contain cmd.exe cd /d: $subCmd", subCmd.contains("cd /d"))
            assertTrue("PowerShell subprocess should invoke with & operator: $subCmd", subCmd.contains("& 'node' 'script name.js'"))

            val pty = sshBackend.openShell(
                root = "ws-ps",
                request = WorkspaceShellRequest(rows = 24, columns = 80),
            )
            try {
                assertTrue("Shell should receive initial cd command", shellInputLatch.await(3, TimeUnit.SECONDS))
                val initCd = synchronized(recordedShellInput) { recordedShellInput.toString() }
                assertFalse("PowerShell PTY must not send cmd.exe 'cd /d': $initCd", initCd.contains("cd /d"))
                assertTrue("PowerShell PTY should send Set-Location -LiteralPath: $initCd", initCd.contains("Set-Location -LiteralPath"))
            } finally {
                pty.close()
            }
        } finally {
            pool.closeAll()
            runCatching { sshd.stop(true) }
        }
    }

    @Test
    fun `1A-7 simulated Windows cmd OpenSSH subprocess does not send POSIX exec or single quotes`() = runBlocking {
        val recordedExec = Collections.synchronizedList(mutableListOf<String>())
        val (sshd, fp) = startSimulatedWindowsServer(
            probeStdout = "RIKKI_CMD:C:\\Windows\\system32\\cmd.exe RIKKI_PS:\$PSVersionTable\r\n",
            recordedExec = recordedExec,
            onShellChunk = {},
        )
        val localBase = tmp.newFolder("ws-win-cmd")
        val tempRoot = tmp.newFolder("tmp-win-cmd")
        val manager = WorkspaceManager(localBase)
        val localBackend = LocalWorkspaceBackend(manager, RootfsInstaller(manager), tempRoot, null)
        val target = SshTarget(
            config = SshEndpointConfig(
                host = "127.0.0.1",
                port = sshd.port,
                username = "tester",
                authType = SshAuthType.PASSWORD,
                remotePath = "C:/",
                trustedFingerprint = fp,
            ),
            secret = SshSecret.Password("secret123"),
        )
        val pool = SshConnectionPool({ if (it == "ws-cmd") target else null })
        val sshBackend = SshWorkspaceBackend(pool, localBackend, tempRoot)
        try {
            val sub = sshBackend.openSubprocess(
                root = "ws-cmd",
                request = WorkspaceSubprocessRequest(command = listOf("python", "hello world.py")),
            )
            sub.awaitExit()
            sub.close()
            val subCmd = recordedExec.last()
            assertFalse("Windows cmd subprocess must not use POSIX 'exec': $subCmd", subCmd.contains("exec "))
            assertFalse("Windows cmd subprocess must not wrap args in POSIX single quotes: $subCmd", subCmd.contains("'python'"))
            assertTrue("Windows cmd drive root must preserve C:\\: $subCmd", subCmd.contains("cd /d \"C:\\\""))
        } finally {
            pool.closeAll()
            runCatching { sshd.stop(true) }
        }
    }

    private fun startSimulatedWindowsServer(
        probeStdout: String,
        recordedExec: MutableList<String>,
        onShellChunk: (String) -> Unit,
    ): Pair<SshServer, String> {
        val rootDir = tmp.newFolder("win-root-${System.nanoTime()}")
        val hostKeyFile = File(tmp.newFolder("win-key-${System.nanoTime()}"), "hostkey.ser")
        val keyProvider = SimpleGeneratorHostKeyProvider(hostKeyFile.toPath())
        val fp = sshHostKeyFingerprint(encodeSshPublicKey(keyProvider.loadKeys(null).first().public))
        val sshd = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = keyProvider
            passwordAuthenticator = PasswordAuthenticator { user, pass, _ -> user == "tester" && pass == "secret123" }
            subsystemFactories = listOf(SftpSubsystemFactory.Builder().build())
            fileSystemFactory = VirtualFileSystemFactory(rootDir.toPath())
            commandFactory = CommandFactory { _, command ->
                RecordedFakeCommand(
                    command = command,
                    stdoutText = if (command.contains("RIKKI_CMD:")) probeStdout else "ok\r\n",
                    recorded = recordedExec,
                )
            }
            shellFactory = ShellFactory { RecordedFakeShell(onShellChunk) }
        }
        sshd.start()
        return sshd to fp
    }

    private class RecordedFakeCommand(
        private val command: String,
        private val stdoutText: String,
        private val recorded: MutableList<String>,
    ) : Command {
        private var out: OutputStream? = null
        private var cb: ExitCallback? = null
        override fun setInputStream(`in`: InputStream?) = Unit
        override fun setOutputStream(out: OutputStream?) { this.out = out }
        override fun setErrorStream(err: OutputStream?) = Unit
        override fun setExitCallback(callback: ExitCallback?) { this.cb = callback }
        override fun start(channel: ChannelSession?, env: Environment?) {
            recorded += command
            thread(isDaemon = true) {
                runCatching {
                    out?.write(stdoutText.toByteArray(StandardCharsets.UTF_8))
                    out?.flush()
                }
                cb?.onExit(0)
            }
        }
        override fun destroy(channel: ChannelSession?) = Unit
    }

    private class RecordedFakeShell(
        private val onChunk: (String) -> Unit,
    ) : Command {
        private var input: InputStream? = null
        private var cb: ExitCallback? = null
        @Volatile
        private var running = true
        override fun setInputStream(`in`: InputStream?) { this.input = `in` }
        override fun setOutputStream(out: OutputStream?) = Unit
        override fun setErrorStream(err: OutputStream?) = Unit
        override fun setExitCallback(callback: ExitCallback?) { this.cb = callback }
        override fun start(channel: ChannelSession?, env: Environment?) {
            thread(isDaemon = true) {
                val buf = ByteArray(1024)
                try {
                    while (running) {
                        val n = input?.read(buf) ?: -1
                        if (n < 0) break
                        if (n > 0) onChunk(String(buf, 0, n, StandardCharsets.UTF_8))
                    }
                } catch (_: Throwable) {
                } finally {
                    cb?.onExit(0)
                }
            }
        }
        override fun destroy(channel: ChannelSession?) {
            running = false
        }
    }

    private fun encodeSshPublicKey(pub: PublicKey): ByteArray {
        val buffer = org.apache.sshd.common.util.buffer.ByteArrayBuffer()
        buffer.putRawPublicKey(pub)
        return buffer.compactData
    }
}

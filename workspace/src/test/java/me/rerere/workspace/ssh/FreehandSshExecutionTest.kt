package me.rerere.workspace.ssh

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.apache.sshd.server.command.CommandFactory
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.UUID

class FreehandSshExecutionTest {
    @get:Rule val server = SshTestServerRule()
    private val local = Files.createTempDirectory("freehand-test").toFile()
    private val target by lazy {
        SshTarget(SshEndpointConfig("127.0.0.1", server.port, "tester", remotePath = "/project",
            trustedFingerprint = server.fingerprint), SshSecret.Password(server.acceptedPassword))
    }
    private val pool = SshConnectionPool({ target })
    private val backend = WorkspaceManager(local).let {
        SshWorkspaceBackend(pool, LocalWorkspaceBackend(it, RootfsInstaller(it), local, null), local)
    }

    @After fun cleanup() {
        pool.closeAll()
        local.deleteRecursively()
    }

    @Test fun quotesCommandExactlyOnceAndRefusesMissingWorkingDirectory() {
        val cwd = File(local, "工作 ' 目录").apply { mkdir() }
        val exchange = "/tmp/x ' y\nabc"
        val script = """printf '%s\n' "${'$'}FREEHAND_DIR" "${'$'}PWD" '$(not-interpolated)'"""
        fun run(dir: File) = ProcessBuilder("sh", "-c",
            freehandRemoteCommand(exchange, dir.path, "/bin/bash", script)).start()
        val ok = run(cwd)
        assertEquals("$exchange\n$cwd\n$(not-interpolated)\n", ok.inputStream.bufferedReader().readText())
        assertEquals(0, ok.waitFor())
        assertEquals(126, run(File(local, "missing")).waitFor())
    }

    @Test fun scopedAndInvalidDirectoriesCannotStart() {
        val token = UUID.randomUUID().toString()
        assertThrows(IllegalArgumentException::class.java) {
            backend.FreehandRemote("id", target.config, "sub", "sub", token)
        }
        assertThrows(IllegalArgumentException::class.java) {
            backend.FreehandRemote("id", target.config, "/workspace/../escape", null, token)
        }
    }

    @Test fun posixExecAndSftpSeeTheSameBatchWithoutAcceptEnv() = runBlocking {
        File(server.rootDir, "tmp").mkdir()
        val sub = File(server.rootDir, "project/sub dir").apply { mkdirs() }
        val original = server.sshd.commandFactory
        // The fixture virtualizes SFTP and the first cd. Map positional path arguments into the same test root.
        server.sshd.commandFactory = CommandFactory { channel, command ->
            val mapped = command.lines().mapIndexed { index, line ->
                if (index == 0 && line.startsWith("cd '")) line
                else line.replace("'/project/", "'${server.rootDir}/project/")
                    .replace("'/tmp/rikkihub-freehand-", "'${server.rootDir}/tmp/rikkihub-freehand-")
            }.joinToString("\n")
            original.createCommand(channel, mapped)
        }
        val remote = backend.FreehandRemote("id", target.config, "sub dir", null, UUID.randomUUID().toString())
        remote.preflight()
        remote.create()
        try {
            remote.upload("transcript.json", "old".byteInputStream(), 3)
            val process = remote.start("""cat "${'$'}FREEHAND_DIR/transcript.json"; printf 'new' > "${'$'}FREEHAND_DIR/transcript.json"; printf 'err' >&2; exit 8""")
            process.stdin.close()
            assertEquals(8, withTimeout(5000) { process.awaitExit() })
            assertEquals("old", process.stdout.bufferedReader().readText())
            assertEquals("err", process.stderr.bufferedReader().readText())
            assertEquals("new", remote.download("${remote.directory}/transcript.json", 32).decodeToString())
            sub.delete()
            assertThrows(Exception::class.java) { remote.start("echo no") }
        } finally {
            remote.cleanup()
        }
        Unit
    }

    @Test fun disconnectedChannelDoesNotManufactureAnExitCode() = runBlocking {
        val opened = pool.openExecChannel("id")
        val process = SshSubprocess(opened.channel, opened::connect, opened::release, "exec sleep 10")
        process.stdin.close()
        opened.channel.disconnect()
        assertEquals(-1, withTimeout(5000) { process.awaitExit() })
        assertFalse(process.isAlive)
    }

    @Test fun realSftpExchangeUsesOnlyVerifiedTargetAndBoundedFiles() {
        File(server.rootDir, "tmp").mkdir()
        File(server.rootDir, "project").mkdir()
        val token = UUID.randomUUID().toString()
        val remote = backend.FreehandRemote("id", target.config, null, null, token)
        remote.create()
        val bytes = "中文*.json".toByteArray()
        remote.upload("transcript.json", bytes.inputStream(), bytes.size.toLong())
        assertArrayEquals(bytes, remote.download("${remote.directory}/transcript.json", 128))
        assertThrows(Exception::class.java) { remote.download("${remote.directory}/transcript.json", 2) }
        assertThrows(Exception::class.java) { remote.download("/etc/passwd", 512) }
        val full = "正文🌕".repeat(850_000).encodeToByteArray()
        remote.upload("transcript.json", full.inputStream(), full.size.toLong())
        val copy = File(local, "readback.json")
        copy.outputStream().use { remote.download("${remote.directory}/transcript.json", it) }
        assertArrayEquals(full, copy.readBytes())
        assertThrows(Exception::class.java) { copy.outputStream().use { remote.download("/etc/passwd", it) } }
        val changed = backend.FreehandRemote("id", target.config.copy(username = "other"), null, null, token)
        assertThrows(Exception::class.java) { changed.cleanup() }
        remote.cleanup()
        assertFalse(File(server.rootDir, remote.directory).exists())
    }
}

package me.rerere.workspace.ssh

import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.command.CommandFactory
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.server.shell.ProcessShellFactory
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.junit.rules.ExternalResource
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.util.Base64
import kotlin.concurrent.thread

/**
 * Embedded Apache MINA SSHD server for real SSH/SFTP/Shell/Exec unit tests.
 */
class SshTestServerRule : ExternalResource() {
    lateinit var rootDir: File
        private set
    lateinit var sshd: SshServer
        private set
    lateinit var hostKeyFile: File
        private set
    lateinit var fingerprint: String
        private set

    var acceptedPassword: String = "secret123"
    var acceptedPublicKey: PublicKey? = null

    val port: Int get() = sshd.port

    override fun before() {
        rootDir = Files.createTempDirectory("sshd-test-root-").toFile()
        val hostDir = Files.createTempDirectory("sshd-hostkey-").toFile()
        hostKeyFile = File(hostDir, "hostkey.ser")

        val keyProvider = SimpleGeneratorHostKeyProvider(hostKeyFile.toPath())
        val keys = keyProvider.loadKeys(null)
        val pubBytes = encodeSshPublicKey(keys.first().public)
        fingerprint = sshHostKeyFingerprint(pubBytes)

        sshd = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = keyProvider
            passwordAuthenticator = PasswordAuthenticator { username, password, _ ->
                username == "tester" && password == acceptedPassword
            }
            publickeyAuthenticator = PublickeyAuthenticator { username, key, _ ->
                username == "tester" && acceptedPublicKey != null &&
                    (key == acceptedPublicKey || key.encoded.contentEquals(acceptedPublicKey?.encoded))
            }
            subsystemFactories = listOf(SftpSubsystemFactory.Builder().build())
            fileSystemFactory = VirtualFileSystemFactory(rootDir.toPath())
            shellFactory = ProcessShellFactory("/bin/sh", "-i")
            commandFactory = CommandFactory { _, command ->
                ShellExecCommand(command, rootDir)
            }
        }
        sshd.start()
    }

    override fun after() {
        runCatching { sshd.stop(true) }
        runCatching { rootDir.deleteRecursively() }
        runCatching { hostKeyFile.parentFile?.deleteRecursively() }
    }

    fun rotateHostKey(): String {
        hostKeyFile.delete()
        val keyProvider = SimpleGeneratorHostKeyProvider(hostKeyFile.toPath())
        val keys = keyProvider.loadKeys(null)
        sshd.keyPairProvider = keyProvider
        fingerprint = sshHostKeyFingerprint(encodeSshPublicKey(keys.first().public))
        return fingerprint
    }

    companion object {
        fun generateEd25519KeyPair(): KeyPair {
            val gen = KeyPairGenerator.getInstance("Ed25519")
            return gen.generateKeyPair()
        }

        fun toOpenSshPem(keyPair: KeyPair): String {
            val param = org.bouncycastle.crypto.util.PrivateKeyFactory.createKey(keyPair.private.encoded)
            val blob = org.bouncycastle.crypto.util.OpenSSHPrivateKeyUtil.encodePrivateKey(param)
            val base64 = Base64.getMimeEncoder(70, "\n".toByteArray()).encodeToString(blob)
            return "-----BEGIN OPENSSH PRIVATE KEY-----\n$base64\n-----END OPENSSH PRIVATE KEY-----\n"
        }

        fun toPkcs8Pem(keyPair: KeyPair): String {
            val base64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(keyPair.private.encoded)
            return "-----BEGIN PRIVATE KEY-----\n$base64\n-----END PRIVATE KEY-----\n"
        }

        private fun encodeSshPublicKey(pub: PublicKey): ByteArray {
            val buffer = org.apache.sshd.common.util.buffer.ByteArrayBuffer()
            buffer.putRawPublicKey(pub)
            return buffer.compactData
        }
    }
}

private class ShellExecCommand(
    private val command: String,
    private val cwd: File,
) : Command {
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private var err: OutputStream? = null
    private var callback: ExitCallback? = null
    @Volatile
    private var process: Process? = null

    override fun setInputStream(`in`: InputStream) { input = `in` }
    override fun setOutputStream(out: OutputStream) { output = out }
    override fun setErrorStream(err: OutputStream) { this.err = err }
    override fun setExitCallback(callback: ExitCallback) { this.callback = callback }

    override fun start(channel: ChannelSession, env: Environment) {
        val remappedCommand = Regex("""cd '(/[^']*)'""").replace(command) { m ->
            val virt = m.groupValues[1].trimEnd('/')
            val real = if (virt.isEmpty()) cwd.absolutePath else File(cwd, virt.removePrefix("/")).absolutePath
            "cd '$real'"
        }
        val pb = ProcessBuilder("/bin/sh", "-c", remappedCommand)
            .directory(cwd)
            .apply {
                env.env.forEach { (k, v) -> environment()[k] = v }
            }
        val proc = pb.start()
        process = proc

        val inThread = thread(isDaemon = true) {
            runCatching {
                input?.use { src -> proc.outputStream.use { dst -> src.copyTo(dst) } }
            }
        }
        val outThread = thread(isDaemon = true) {
            runCatching {
                proc.inputStream.use { src -> output?.let { dst -> src.copyTo(dst); dst.flush() } }
            }
        }
        val errThread = thread(isDaemon = true) {
            runCatching {
                proc.errorStream.use { src -> err?.let { dst -> src.copyTo(dst); dst.flush() } }
            }
        }

        thread(isDaemon = true) {
            val code = proc.waitFor()
            inThread.join(300)
            outThread.join(500)
            errThread.join(500)
            callback?.onExit(code)
        }
    }

    override fun destroy(channel: ChannelSession) {
        runCatching { process?.destroyForcibly() }
    }
}

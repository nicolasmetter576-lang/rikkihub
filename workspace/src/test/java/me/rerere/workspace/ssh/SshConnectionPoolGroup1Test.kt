package me.rerere.workspace.ssh

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.SftpException
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.keyboard.InteractiveChallenge
import org.apache.sshd.server.auth.keyboard.KeyboardInteractiveAuthenticator
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.server.session.ServerSession
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.ServerSocket
import java.security.PublicKey
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class SshConnectionPoolGroup1Test {
    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val standardServer = SshTestServerRule()

    private fun startKeyboardInteractiveServer(
        promptText: String,
        echo: Boolean = false,
        acceptedPassword: String = "pam-secret-123",
    ): Pair<SshServer, String> {
        val rootDir = tmp.newFolder("ki-root-${System.nanoTime()}")
        File(rootDir, "docs").mkdirs()
        val hostKeyFile = File(tmp.newFolder("ki-key-${System.nanoTime()}"), "hostkey.ser")
        val keyProvider = SimpleGeneratorHostKeyProvider(hostKeyFile.toPath())
        val keys = keyProvider.loadKeys(null)
        val fp = sshHostKeyFingerprint(encodeSshPublicKey(keys.first().public))
        val attempts = AtomicInteger(0)

        val sshd = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = keyProvider
            // Disable plain password auth so the server behaves like macOS Remote Login / PAM-only Linux.
            passwordAuthenticator = null
            keyboardInteractiveAuthenticator = object : KeyboardInteractiveAuthenticator {
                override fun generateChallenge(
                    session: ServerSession,
                    username: String,
                    lang: String?,
                    subMethods: String?,
                ): InteractiveChallenge {
                    return InteractiveChallenge().apply {
                        interactionName = "PAM Auth"
                        interactionInstruction = "Authenticate"
                        addPrompt(promptText, echo)
                    }
                }

                override fun authenticate(
                    session: ServerSession,
                    username: String,
                    responses: List<String>,
                ): Boolean {
                    attempts.incrementAndGet()
                    return username == "tester" && responses.size == 1 && responses[0] == acceptedPassword
                }
            }
            subsystemFactories = listOf(SftpSubsystemFactory.Builder().build())
            fileSystemFactory = VirtualFileSystemFactory(rootDir.toPath())
        }
        sshd.start()
        return sshd to fp
    }

    @Test
    fun `1A-6 keyboard interactive auth succeeds for standard Password prompt`() {
        val (sshd, fp) = startKeyboardInteractiveServer(promptText = "Password: ")
        val pool = SshConnectionPool(targetProvider = { null })
        try {
            val result = pool.probeAndBrowse(
                config = SshEndpointConfig(
                    host = "127.0.0.1",
                    port = sshd.port,
                    username = "tester",
                    authType = SshAuthType.PASSWORD,
                    remotePath = "/",
                    trustedFingerprint = fp,
                ),
                secret = SshSecret.Password("pam-secret-123"),
                acceptNewHostKey = false,
            )
            assertEquals(fp, result.fingerprint)
            assertEquals(listOf("docs"), result.directories.map { it.name })
        } finally {
            pool.closeAll()
            runCatching { sshd.stop(true) }
        }
    }

    @Test
    fun `1A-6 keyboard interactive auth succeeds for localized custom prompt`() {
        val (sshd, fp) = startKeyboardInteractiveServer(promptText = "请输入系统密码：")
        val pool = SshConnectionPool(targetProvider = { null })
        try {
            val result = pool.probeAndBrowse(
                config = SshEndpointConfig(
                    host = "127.0.0.1",
                    port = sshd.port,
                    username = "tester",
                    authType = SshAuthType.PASSWORD,
                    remotePath = "/",
                    trustedFingerprint = fp,
                ),
                secret = SshSecret.Password("pam-secret-123"),
                acceptNewHostKey = false,
            )
            assertEquals(fp, result.fingerprint)
            assertEquals(listOf("docs"), result.directories.map { it.name })
        } finally {
            pool.closeAll()
            runCatching { sshd.stop(true) }
        }
    }

    @Test
    fun `1A-6 keyboard interactive auth rejects echo-enabled OTP prompt without sending password`() {
        val seenResponses = AtomicReference<List<String>?>(null)
        val rootDir = tmp.newFolder("ki-otp-${System.nanoTime()}")
        val hostKeyFile = File(tmp.newFolder("ki-otp-key-${System.nanoTime()}"), "hostkey.ser")
        val keyProvider = SimpleGeneratorHostKeyProvider(hostKeyFile.toPath())
        val fp = sshHostKeyFingerprint(encodeSshPublicKey(keyProvider.loadKeys(null).first().public))
        val sshd = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = keyProvider
            passwordAuthenticator = null
            keyboardInteractiveAuthenticator = object : KeyboardInteractiveAuthenticator {
                override fun generateChallenge(
                    session: ServerSession,
                    username: String,
                    lang: String?,
                    subMethods: String?,
                ): InteractiveChallenge = InteractiveChallenge().apply {
                    addPrompt("Verification code: ", true)
                }

                override fun authenticate(
                    session: ServerSession,
                    username: String,
                    responses: List<String>,
                ): Boolean {
                    seenResponses.set(responses)
                    return false
                }
            }
            subsystemFactories = listOf(SftpSubsystemFactory.Builder().build())
            fileSystemFactory = VirtualFileSystemFactory(rootDir.toPath())
        }
        sshd.start()
        val pool = SshConnectionPool(targetProvider = { null })
        try {
            try {
                pool.probeAndBrowse(
                    config = SshEndpointConfig(
                        host = "127.0.0.1",
                        port = sshd.port,
                        username = "tester",
                        authType = SshAuthType.PASSWORD,
                        remotePath = "/",
                        trustedFingerprint = fp,
                    ),
                    secret = SshSecret.Password("pam-secret-123"),
                    acceptNewHostKey = false,
                )
                fail("Expected SshAuthenticationException")
            } catch (_: SshAuthenticationException) {
                // expected
            }
            val captured = seenResponses.get().orEmpty()
            assertTrue("Password must never be sent to an echo-enabled prompt", captured.none { it == "pam-secret-123" })
        } finally {
            pool.closeAll()
            runCatching { sshd.stop(true) }
        }
    }

    @Test
    fun `1A-10 evict does not block on an in-flight slow connect`() {
        val accepted = CountDownLatch(1)
        val releaseSocket = CountDownLatch(1)
        val serverSocket = ServerSocket(0)
        val acceptor = thread(isDaemon = true) {
            runCatching {
                val client = serverSocket.accept()
                accepted.countDown()
                releaseSocket.await(10, TimeUnit.SECONDS)
                runCatching { client.close() }
            }
        }
        val target = SshTarget(
            config = SshEndpointConfig(
                host = "127.0.0.1",
                port = serverSocket.localPort,
                username = "tester",
                authType = SshAuthType.PASSWORD,
                remotePath = "/",
                trustedFingerprint = "SHA256:dummy",
            ),
            secret = SshSecret.Password("secret123"),
        )
        val pool = SshConnectionPool(
            targetProvider = { if (it == "ws-hang") target else null },
            connectTimeoutMs = 4_000,
        )
        val connectDone = CountDownLatch(1)
        val connector = thread(isDaemon = true) {
            runCatching { pool.withSftp("ws-hang") { _, _ -> Unit } }
            connectDone.countDown()
        }
        try {
            assertTrue("TCP connect should reach silent server", accepted.await(3, TimeUnit.SECONDS))
            val startNs = System.nanoTime()
            pool.evict("ws-hang")
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
            assertTrue("evict must not block on slow connect, took ${elapsedMs}ms", elapsedMs < 500L)
        } finally {
            releaseSocket.countDown()
            runCatching { serverSocket.close() }
            connectDone.await(5, TimeUnit.SECONDS)
            connector.join(1_000)
            acceptor.join(1_000)
            pool.closeAll()
        }
    }

    @Test
    fun `1A-10 evict during connect prevents stale session from entering pool`() {
        val authEntered = CountDownLatch(1)
        val allowAuthFinish = CountDownLatch(1)
        val authCalls = AtomicInteger(0)
        val rootDir = tmp.newFolder("stale-root-${System.nanoTime()}")
        val hostKeyFile = File(tmp.newFolder("stale-key-${System.nanoTime()}"), "hostkey.ser")
        val keyProvider = SimpleGeneratorHostKeyProvider(hostKeyFile.toPath())
        val fp = sshHostKeyFingerprint(encodeSshPublicKey(keyProvider.loadKeys(null).first().public))
        val sshd = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = keyProvider
            passwordAuthenticator = PasswordAuthenticator { user, pass, _ ->
                if (authCalls.incrementAndGet() == 1) {
                    authEntered.countDown()
                    allowAuthFinish.await(5, TimeUnit.SECONDS)
                }
                user == "tester" && pass == "secret123"
            }
            subsystemFactories = listOf(SftpSubsystemFactory.Builder().build())
            fileSystemFactory = VirtualFileSystemFactory(rootDir.toPath())
        }
        sshd.start()
        val target = SshTarget(
            config = SshEndpointConfig(
                host = "127.0.0.1",
                port = sshd.port,
                username = "tester",
                authType = SshAuthType.PASSWORD,
                remotePath = "/",
                trustedFingerprint = fp,
            ),
            secret = SshSecret.Password("secret123"),
        )
        val pool = SshConnectionPool(targetProvider = { if (it == "ws1") target else null })
        val firstSessionRef = AtomicReference<Any?>(null)
        val firstDone = CountDownLatch(1)
        val t1 = thread(isDaemon = true) {
            runCatching {
                pool.withSftp("ws1") { sftp, _ -> firstSessionRef.set(sftp.session) }
            }
            firstDone.countDown()
        }
        try {
            assertTrue(authEntered.await(3, TimeUnit.SECONDS))
            pool.evict("ws1")
            allowAuthFinish.countDown()
            assertTrue(firstDone.await(5, TimeUnit.SECONDS))

            val secondSession = pool.withSftp("ws1") { sftp, _ -> sftp.session }
            assertEquals("Evicted connect must not populate pool; second call must reconnect", 2, authCalls.get())
            if (firstSessionRef.get() != null) {
                assertNotSame(firstSessionRef.get(), secondSession)
            }
        } finally {
            allowAuthFinish.countDown()
            t1.join(1_000)
            pool.closeAll()
            runCatching { sshd.stop(true) }
        }
    }

    @Test
    fun `1A-10 withSftp evicts PoolEntry on connection loss and keeps healthy session on SFTP app error`() {
        val target = SshTarget(
            config = SshEndpointConfig(
                host = "127.0.0.1",
                port = standardServer.port,
                username = "tester",
                authType = SshAuthType.PASSWORD,
                remotePath = "/",
                trustedFingerprint = standardServer.fingerprint,
            ),
            secret = SshSecret.Password("secret123"),
        )
        val pool = SshConnectionPool(targetProvider = { if (it == "ws1") target else null })
        try {
            val s1 = pool.withSftp("ws1") { sftp, _ -> sftp.session }

            // Normal SFTP application error (missing file) must NOT tear down the healthy SSH session.
            try {
                pool.withSftp("ws1") { _, _ ->
                    throw SftpException(ChannelSftp.SSH_FX_NO_SUCH_FILE, "missing")
                }
                fail("Expected SftpException")
            } catch (_: Throwable) {
                // expected
            }
            val s2 = pool.withSftp("ws1") { sftp, _ -> sftp.session }
            assertSame("Healthy session should be reused after SSH_FX_NO_SUCH_FILE", s1, s2)

            // Connection-level SFTP failure MUST evict the PoolEntry so next call establishes a fresh session.
            try {
                pool.withSftp("ws1") { _, _ ->
                    throw SftpException(ChannelSftp.SSH_FX_CONNECTION_LOST, "connection lost")
                }
                fail("Expected connection error")
            } catch (_: Throwable) {
                // expected
            }
            val s3 = pool.withSftp("ws1") { sftp, _ -> sftp.session }
            assertNotSame("Dead PoolEntry must be evicted on SSH_FX_CONNECTION_LOST", s2, s3)
        } finally {
            pool.closeAll()
        }
    }

    private fun encodeSshPublicKey(pub: PublicKey): ByteArray {
        val buffer = org.apache.sshd.common.util.buffer.ByteArrayBuffer()
        buffer.putRawPublicKey(pub)
        return buffer.compactData
    }
}

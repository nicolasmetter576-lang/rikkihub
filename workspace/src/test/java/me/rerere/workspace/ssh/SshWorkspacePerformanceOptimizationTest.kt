package me.rerere.workspace.ssh

import com.jcraft.jsch.ChannelSftp
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceFileRevisionConflictException
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceMountSelection
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.workspaceRevision
import org.apache.sshd.common.file.nativefs.NativeFileSystemFactory
import org.apache.sshd.common.util.buffer.ByteArrayBuffer
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.command.CommandFactory
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.server.session.ServerSession
import org.apache.sshd.sftp.common.SftpConstants
import org.apache.sshd.sftp.server.FileHandle
import org.apache.sshd.sftp.server.SftpEventListener
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class SshWorkspacePerformanceOptimizationTest {
    private lateinit var tempBase: File
    private lateinit var localBase: File
    private lateinit var tempRoot: File
    private lateinit var remoteRoot: File
    private lateinit var localBackend: LocalWorkspaceBackend

    @Before
    fun setUp() {
        tempBase = Files.createTempDirectory("ssh-perf-opt-").toFile()
        localBase = File(tempBase, "local-ws").apply { mkdirs() }
        tempRoot = File(tempBase, "local-tmp").apply { mkdirs() }
        remoteRoot = File(tempBase, "remote-root").apply { mkdirs() }
        val manager = WorkspaceManager(localBase)
        localBackend = LocalWorkspaceBackend(manager, RootfsInstaller(manager), tempRoot, null)
    }

    @After
    fun tearDown() {
        runCatching { tempBase.deleteRecursively() }
    }

    private class SftpCounters : SftpEventListener {
        val lstatCount = AtomicInteger(0)
        val statCount = AtomicInteger(0)
        val fileReadCount = AtomicInteger(0)

        override fun received(session: ServerSession, type: Int, id: Int) {
            when (type) {
                SftpConstants.SSH_FXP_LSTAT -> lstatCount.incrementAndGet()
                SftpConstants.SSH_FXP_STAT -> statCount.incrementAndGet()
            }
        }

        override fun reading(
            session: ServerSession,
            remoteHandle: String,
            localHandle: FileHandle,
            offset: Long,
            data: ByteArray,
            dataOffset: Int,
            dataLen: Int,
        ) {
            fileReadCount.incrementAndGet()
        }

        fun reset() {
            lstatCount.set(0)
            statCount.set(0)
            fileReadCount.set(0)
        }
    }

    private class NativeSshHarness(
        val sshd: SshServer,
        val fingerprint: String,
        val counters: SftpCounters,
        val recordedExecs: MutableList<String>,
    ) : AutoCloseable {
        val port: Int get() = sshd.port
        override fun close() {
            runCatching { sshd.stop(true) }
        }
    }

    private fun startNativeSshServer(
        enableExec: Boolean = true,
        customCommandFactory: ((String) -> Command)? = null,
    ): NativeSshHarness {
        val hostKeyFile = File(tempBase, "hostkey-${System.nanoTime()}.ser")
        val keyProvider = SimpleGeneratorHostKeyProvider(hostKeyFile.toPath())
        val keys = keyProvider.loadKeys(null)
        val buf = ByteArrayBuffer()
        buf.putRawPublicKey(keys.first().public)
        val fp = sshHostKeyFingerprint(buf.compactData)
        val counters = SftpCounters()
        val recordedExecs = Collections.synchronizedList(mutableListOf<String>())

        val sftpFactory = SftpSubsystemFactory.Builder().build().apply {
            addSftpEventListener(counters)
        }

        val sshd = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = keyProvider
            passwordAuthenticator = PasswordAuthenticator { user, pass, _ ->
                user == "tester" && pass == "secret123"
            }
            subsystemFactories = listOf(sftpFactory)
            // Real filesystem view so SFTP and POSIX exec observe identical canonical absolute paths.
            fileSystemFactory = NativeFileSystemFactory.INSTANCE
            if (enableExec) {
                commandFactory = CommandFactory { _, command ->
                    recordedExecs += command
                    customCommandFactory?.invoke(command) ?: LocalPosixExecCommand(command, remoteRoot)
                }
            }
        }
        sshd.start()
        return NativeSshHarness(sshd, fp, counters, recordedExecs)
    }

    private fun targetFor(harness: NativeSshHarness, remotePath: String = remoteRoot.canonicalPath): SshTarget =
        SshTarget(
            config = SshEndpointConfig(
                host = "127.0.0.1",
                port = harness.port,
                username = "tester",
                authType = SshAuthType.PASSWORD,
                remotePath = remotePath,
                trustedFingerprint = harness.fingerprint,
            ),
            secret = SshSecret.Password("secret123"),
        )

    @Test
    fun `publishFile uses remote sha256sum with zero SFTP downloads and caches capability per connection generation`() {
        startNativeSshServer(enableExec = true).use { harness ->
            val target = targetFor(harness)
            val pool = SshConnectionPool({ if (it == "ws1") target else null })
            val backend = SshWorkspaceBackend(pool, localBackend, tempRoot)
            try {
                val initialBytes = "alpha-v1-content\n".repeat(128).toByteArray(StandardCharsets.UTF_8)
                val destFile = File(remoteRoot, "doc 'quote'.txt").apply { writeBytes(initialBytes) }
                val initialHash = workspaceRevision(initialBytes)

                val v2Bytes = "beta-v2-updated-content\n".repeat(256).toByteArray(StandardCharsets.UTF_8)
                val v2Hash = workspaceRevision(v2Bytes)

                harness.counters.reset()
                backend.publishFile(
                    root = "ws1",
                    path = "doc 'quote'.txt",
                    input = ByteArrayInputStream(v2Bytes),
                    expectedHash = initialHash,
                    hash = v2Hash,
                    size = v2Bytes.size.toLong(),
                    resumeId = null,
                )

                assertEquals(String(v2Bytes, StandardCharsets.UTF_8), destFile.readText())
                // All 4 publishFile checkpoints (initial dest, temp, final dest, post-rename dest) must avoid SFTP reads.
                assertEquals(
                    "Expected zero SFTP file reads when remote sha256sum is available",
                    0,
                    harness.counters.fileReadCount.get(),
                )
                val probeCountFirst = harness.recordedExecs.count { it.contains("rikkihub-probe") }
                assertEquals("Capability probe should run once per connection generation", 1, probeCountFirst)

                // Second publish on the same connection generation reuses cached capability (no extra probe).
                val v3Bytes = "gamma-v3-content\n".repeat(128).toByteArray(StandardCharsets.UTF_8)
                val v3Hash = workspaceRevision(v3Bytes)
                harness.counters.reset()
                backend.publishFile(
                    root = "ws1",
                    path = "doc 'quote'.txt",
                    input = ByteArrayInputStream(v3Bytes),
                    expectedHash = v2Hash,
                    hash = v3Hash,
                    size = v3Bytes.size.toLong(),
                    resumeId = null,
                )
                assertEquals(0, harness.counters.fileReadCount.get())
                assertEquals(1, harness.recordedExecs.count { it.contains("rikkihub-probe") })

                // Also verify read-only rootfsFileSha256OrNull hits remote hash with zero SFTP reads.
                harness.counters.reset()
                val sha = backend.rootfsFileSha256OrNull(
                    root = "ws1",
                    path = "/workspace/doc 'quote'.txt",
                    mounts = WorkspaceMountSelection(),
                )
                assertEquals(v3Hash, sha)
                assertEquals(0, harness.counters.fileReadCount.get())

                // After evicting connection, a new connection generation re-probes capability cleanly.
                backend.evictConnection("ws1")
                val shaAfterReconnect = backend.rootfsFileSha256OrNull(
                    root = "ws1",
                    path = "/workspace/doc 'quote'.txt",
                    mounts = WorkspaceMountSelection(),
                )
                assertEquals(v3Hash, shaAfterReconnect)
                assertEquals(2, harness.recordedExecs.count { it.contains("rikkihub-probe") })
            } finally {
                pool.closeAll()
            }
        }
    }

    @Test
    fun `publishFile seamlessly falls back to SFTP streaming on SFTP-only server and on unexpected exec banners`() {
        // Case 1: SFTP-only server (no exec commandFactory).
        startNativeSshServer(enableExec = false).use { sftpOnly ->
            val target = targetFor(sftpOnly)
            val pool = SshConnectionPool({ if (it == "ws-sftp") target else null })
            val backend = SshWorkspaceBackend(pool, localBackend, tempRoot)
            try {
                val orig = "initial-sftp-only".toByteArray(StandardCharsets.UTF_8)
                val next = "updated-sftp-only".toByteArray(StandardCharsets.UTF_8)
                val file = File(remoteRoot, "sftp-only.txt").apply { writeBytes(orig) }
                sftpOnly.counters.reset()

                backend.publishFile(
                    root = "ws-sftp",
                    path = "sftp-only.txt",
                    input = ByteArrayInputStream(next),
                    expectedHash = workspaceRevision(orig),
                    hash = workspaceRevision(next),
                    size = next.size.toLong(),
                    resumeId = null,
                )
                assertEquals("updated-sftp-only", file.readText())
                assertTrue(
                    "SFTP-only server must fall back to streaming SFTP reads",
                    sftpOnly.counters.fileReadCount.get() > 0,
                )
                assertNull(
                    "rootfsFileSha256OrNull must return null when exec is unavailable",
                    backend.rootfsFileSha256OrNull("ws-sftp", "/workspace/sftp-only.txt", WorkspaceMountSelection()),
                )
            } finally {
                pool.closeAll()
            }
        }

        // Case 2: Server emits unexpected MOTD/banner or malformed stdout -> must reject remote output & fall back.
        startNativeSshServer(
            enableExec = true,
            customCommandFactory = { _ -> StaticOutputCommand("Welcome banner!\ne3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855  -\n", 0) },
        ).use { bannerServer ->
            val target = targetFor(bannerServer)
            val pool = SshConnectionPool({ if (it == "ws-banner") target else null })
            val backend = SshWorkspaceBackend(pool, localBackend, tempRoot)
            try {
                val orig = "banner-v1".toByteArray(StandardCharsets.UTF_8)
                val next = "banner-v2".toByteArray(StandardCharsets.UTF_8)
                val file = File(remoteRoot, "banner.txt").apply { writeBytes(orig) }
                bannerServer.counters.reset()

                backend.publishFile(
                    root = "ws-banner",
                    path = "banner.txt",
                    input = ByteArrayInputStream(next),
                    expectedHash = workspaceRevision(orig),
                    hash = workspaceRevision(next),
                    size = next.size.toLong(),
                    resumeId = null,
                )
                assertEquals("banner-v2", file.readText())
                assertTrue(bannerServer.counters.fileReadCount.get() > 0)
            } finally {
                pool.closeAll()
            }
        }

        // Strict output parser unit checks.
        val validHex = "a".repeat(64)
        assertEquals(validHex, SshWorkspaceBackend.parseRemoteSha256Output("$validHex  -\n"))
        assertEquals(validHex, SshWorkspaceBackend.parseRemoteSha256Output("${validHex.uppercase()} -\r\n"))
        assertNull(SshWorkspaceBackend.parseRemoteSha256Output("$validHex  -")) // missing trailing newline
        assertNull(SshWorkspaceBackend.parseRemoteSha256Output("$validHex  filename.txt\n")) // wrong marker
        assertNull(SshWorkspaceBackend.parseRemoteSha256Output("banner\n$validHex  -\n")) // extra line
        assertNull(SshWorkspaceBackend.parseRemoteSha256Output("${"a".repeat(63)}  -\n")) // wrong hex length
    }

    @Test
    fun `publishFile detects same-length same-mtime external edit between upload and final replace`() {
        startNativeSshServer(enableExec = true).use { harness ->
            val target = targetFor(harness)
            val pool = SshConnectionPool({ if (it == "ws1") target else null })
            val backend = SshWorkspaceBackend(pool, localBackend, tempRoot)
            try {
                val origBytes = "AAAA-1111-original".toByteArray(StandardCharsets.UTF_8)
                val editedBytes = "BBBB-1111-external".toByteArray(StandardCharsets.UTF_8)
                assertEquals(origBytes.size, editedBytes.size)
                val newBytes = "CCCC-2222-from-app".toByteArray(StandardCharsets.UTF_8)

                val remoteFile = File(remoteRoot, "conflict.txt").apply { writeBytes(origBytes) }
                val fixedMtime = remoteFile.lastModified()
                val expectedHash = workspaceRevision(origBytes)
                val newHash = workspaceRevision(newBytes)

                // InputStream that triggers a same-length same-mtime external edit on remoteFile mid-upload
                // (after initial dest checkpoint passed, before final dest checkpoint runs).
                val racingInput = object : ByteArrayInputStream(newBytes) {
                    private var mutated = false
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val n = super.read(b, off, len)
                        if (n == -1 && !mutated) {
                            mutated = true
                            remoteFile.writeBytes(editedBytes)
                            remoteFile.setLastModified(fixedMtime)
                        }
                        return n
                    }
                }

                try {
                    backend.publishFile(
                        root = "ws1",
                        path = "conflict.txt",
                        input = racingInput,
                        expectedHash = expectedHash,
                        hash = newHash,
                        size = newBytes.size.toLong(),
                        resumeId = null,
                    )
                    fail("Expected WorkspaceFileRevisionConflictException on same-length same-mtime external edit")
                } catch (_: WorkspaceFileRevisionConflictException) {
                    // expected
                }

                // External modification must remain intact and no leftover temp files.
                assertEquals("BBBB-1111-external", remoteFile.readText())
                assertEquals(listOf("conflict.txt"), remoteRoot.list()!!.toList())
                assertEquals(0, harness.counters.fileReadCount.get())
            } finally {
                pool.closeAll()
            }
        }
    }

    @Test
    fun `cleanupOldTemps strictly matches generated pattern per kind and never cross-deletes or deletes active temps`() {
        // Pure pattern discrimination checks.
        val atomic16 = ".rikkihub-tmp-0123456789abcdef"
        val sibling12 = ".rikkihub-tmp-0123456789ab"
        val resumable64 = ".rikkihub-tmp-" + "a1".repeat(32)
        val userForeign = ".rikkihub-tmp-notes.txt"
        val upperHex16 = ".rikkihub-tmp-0123456789ABCDEF"
        val suffix16 = ".rikkihub-tmp-0123456789abcdef.bak"

        assertTrue(SshWorkspaceBackend.isCleanupCandidateTempName(atomic16, SshWorkspaceBackend.TempFileKind.ATOMIC_16))
        assertFalse(SshWorkspaceBackend.isCleanupCandidateTempName(sibling12, SshWorkspaceBackend.TempFileKind.ATOMIC_16))
        assertFalse(SshWorkspaceBackend.isCleanupCandidateTempName(resumable64, SshWorkspaceBackend.TempFileKind.ATOMIC_16))
        assertFalse(SshWorkspaceBackend.isCleanupCandidateTempName(userForeign, SshWorkspaceBackend.TempFileKind.ATOMIC_16))
        assertFalse(SshWorkspaceBackend.isCleanupCandidateTempName(upperHex16, SshWorkspaceBackend.TempFileKind.ATOMIC_16))
        assertFalse(SshWorkspaceBackend.isCleanupCandidateTempName(suffix16, SshWorkspaceBackend.TempFileKind.ATOMIC_16))

        assertTrue(SshWorkspaceBackend.isCleanupCandidateTempName(sibling12, SshWorkspaceBackend.TempFileKind.SIBLING_12))
        assertFalse(SshWorkspaceBackend.isCleanupCandidateTempName(atomic16, SshWorkspaceBackend.TempFileKind.SIBLING_12))
        assertFalse(SshWorkspaceBackend.isCleanupCandidateTempName(resumable64, SshWorkspaceBackend.TempFileKind.SIBLING_12))

        assertTrue(SshWorkspaceBackend.isCleanupCandidateTempName(resumable64, SshWorkspaceBackend.TempFileKind.RESUMABLE_64))
        assertFalse(SshWorkspaceBackend.isCleanupCandidateTempName(atomic16, SshWorkspaceBackend.TempFileKind.RESUMABLE_64))
        assertFalse(SshWorkspaceBackend.isCleanupCandidateTempName(sibling12, SshWorkspaceBackend.TempFileKind.RESUMABLE_64))

        // Live SFTP cleanup behavior: preserve 24h cutoff, active temp exclusion, symlink refusal, and type isolation.
        startNativeSshServer(enableExec = false).use { harness ->
            val target = targetFor(harness)
            val pool = SshConnectionPool({ if (it == "ws1") target else null })
            val backend = SshWorkspaceBackend(pool, localBackend, tempRoot)
            try {
                val nowSec = System.currentTimeMillis() / 1000L
                val oldMillis = (nowSec - 25 * 3600L) * 1000L
                val freshMillis = (nowSec - 1 * 3600L) * 1000L

                val staleAtomic = File(remoteRoot, atomic16).apply { writeText("stale"); setLastModified(oldMillis) }
                val activeAtomic = File(remoteRoot, ".rikkihub-tmp-fedcba9876543210").apply { writeText("active"); setLastModified(oldMillis) }
                val freshAtomic = File(remoteRoot, ".rikkihub-tmp-1111222233334444").apply { writeText("fresh"); setLastModified(freshMillis) }
                val staleSibling12 = File(remoteRoot, sibling12).apply { writeText("sib12"); setLastModified(oldMillis) }
                val staleResumable64 = File(remoteRoot, resumable64).apply { writeText("res64"); setLastModified(oldMillis) }
                val staleForeign = File(remoteRoot, userForeign).apply { writeText("keep"); setLastModified(oldMillis) }
                val symlinkTarget = File(remoteRoot, "real.txt").apply { writeText("real") }
                val symlinkTemp = File(remoteRoot, ".rikkihub-tmp-aaaa1111bbbb2222")
                Files.createSymbolicLink(symlinkTemp.toPath(), symlinkTarget.toPath())

                pool.withSftp("ws1") { sftp: ChannelSftp, sshTarget ->
                    val dirSftp = backend.sftpPath(sshTarget, "")
                    val activeFull = "${dirSftp.trimEnd('/')}/${activeAtomic.name}"
                    backend.withActiveTempPath(activeFull) {
                        backend.cleanupOldTemps(
                            sftp = sftp,
                            sftpDir = dirSftp,
                            kind = SshWorkspaceBackend.TempFileKind.ATOMIC_16,
                            nowSeconds = nowSec,
                        )
                    }
                }

                assertFalse("Stale 16-hex atomic temp must be deleted", staleAtomic.exists())
                assertTrue("Active 16-hex temp must NOT be deleted", activeAtomic.exists())
                assertTrue("Fresh (<24h) 16-hex temp must NOT be deleted", freshAtomic.exists())
                assertTrue("12-hex sibling temp must NOT be cross-deleted by ATOMIC_16 sweep", staleSibling12.exists())
                assertTrue("64-hex resumable token must NOT be cross-deleted by ATOMIC_16 sweep", staleResumable64.exists())
                assertTrue("Non-matching user file with TMP_PREFIX must NOT be deleted", staleForeign.exists())
                assertTrue("Symlink matching temp name must NOT be deleted", Files.isSymbolicLink(symlinkTemp.toPath()))
                assertTrue("Symlink target must remain intact", symlinkTarget.exists())
            } finally {
                pool.closeAll()
            }
        }
    }

    @Test
    fun `walkRemote reuses SftpATTRS from ls to cut lstat RPCs while preserving sort order and symlink filtering`() {
        startNativeSshServer(enableExec = false).use { harness ->
            val target = targetFor(harness)
            val pool = SshConnectionPool({ if (it == "ws1") target else null })
            val backend = SshWorkspaceBackend(pool, localBackend, tempRoot)
            try {
                // Build a tree: 2 subdirectories + 40 regular files + 1 file symlink + 1 dir symlink + excluded .git
                val dirB = File(remoteRoot, "b_dir").apply { mkdirs() }
                val dirA = File(remoteRoot, "A_dir").apply { mkdirs() }
                val gitDir = File(remoteRoot, ".git").apply { mkdirs() }
                File(gitDir, "config.md").writeText("ignored needle")
                val outsideDir = File(tempBase, "outside-dir").apply { mkdirs() }
                File(outsideDir, "secret.md").writeText("outside needle")

                for (i in 1..20) {
                    File(remoteRoot, "root_%02d.md".format(i)).writeText("root needle $i")
                }
                for (i in 1..10) {
                    File(dirA, "a_%02d.md".format(i)).writeText("a needle $i")
                    File(dirB, "b_%02d.md".format(i)).writeText("b needle $i")
                }
                // Case-tiebreak siblings
                File(remoteRoot, "Alpha.md").writeText("upper")
                File(remoteRoot, "alpha.md").writeText("lower")
                // File and directory symlinks must be filtered out
                Files.createSymbolicLink(File(remoteRoot, "link_file.md").toPath(), File(outsideDir, "secret.md").toPath())
                Files.createSymbolicLink(File(remoteRoot, "link_dir").toPath(), outsideDir.toPath())

                // Warm up connection before measuring.
                backend.stat("ws1", "", WorkspaceStorageArea.FILES)
                harness.counters.reset()

                val globEntries = backend.glob("ws1", "**.md")
                val lstats = harness.counters.lstatCount.get()

                // Expected: 10 in A_dir + 10 in b_dir + 20 root_## + Alpha.md + alpha.md = 42 files; zero symlinks, zero .git.
                assertEquals(42, globEntries.size)
                assertFalse(globEntries.any { it.path.contains("link_file") || it.path.contains("link_dir") || it.path.contains(".git") })

                // Directory-first, then lowercase name, then exact case tiebreak: A_dir/* before b_dir/* before root files.
                val paths = globEntries.map { it.path }
                assertTrue("A_dir entries should precede b_dir entries", paths.indexOf("A_dir/a_01.md") < paths.indexOf("b_dir/b_01.md"))
                assertTrue("Directories should precede root files", paths.indexOf("b_dir/b_10.md") < paths.indexOf("Alpha.md"))
                assertTrue("Case tiebreak should place Alpha.md before alpha.md", paths.indexOf("Alpha.md") < paths.indexOf("alpha.md"))

                // Previously walkRemote issued >= 46 lstat calls (one per file/dir/symlink).
                // With SftpATTRS reuse, only directory recursion boundaries (2 real subdirs) need lstat.
                assertTrue(
                    "Expected lstat RPC count (<= 4) to be drastically below entry count (42+), actual=$lstats",
                    lstats <= 4,
                )

                // Verify grep also skips symlinks and .git with low lstat count.
                harness.counters.reset()
                val matches = backend.grep("ws1", "needle")
                assertEquals(40, matches.size)
                assertFalse(matches.any { it.path.contains("link_") || it.path.contains(".git") })
                assertTrue("Expected <= 4 lstat calls during grep walk, actual=${harness.counters.lstatCount.get()}", harness.counters.lstatCount.get() <= 4)
            } finally {
                pool.closeAll()
            }
        }
    }

    private class LocalPosixExecCommand(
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
            val pb = ProcessBuilder("/bin/sh", "-c", command)
                .directory(cwd)
                .apply { env.env.forEach { (k, v) -> environment()[k] = v } }
            val proc = pb.start()
            process = proc
            val inThread = thread(isDaemon = true) {
                runCatching { input?.use { src -> proc.outputStream.use { dst -> src.copyTo(dst) } } }
            }
            val outThread = thread(isDaemon = true) {
                runCatching { proc.inputStream.use { src -> output?.let { dst -> src.copyTo(dst); dst.flush() } } }
            }
            val errThread = thread(isDaemon = true) {
                runCatching { proc.errorStream.use { src -> err?.let { dst -> src.copyTo(dst); dst.flush() } } }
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

    private class StaticOutputCommand(
        private val stdout: String,
        private val exitCode: Int,
    ) : Command {
        private var output: OutputStream? = null
        private var callback: ExitCallback? = null

        override fun setInputStream(`in`: InputStream) = Unit
        override fun setOutputStream(out: OutputStream) { output = out }
        override fun setErrorStream(err: OutputStream) = Unit
        override fun setExitCallback(callback: ExitCallback) { this.callback = callback }

        override fun start(channel: ChannelSession, env: Environment) {
            thread(isDaemon = true) {
                runCatching {
                    output?.write(stdout.toByteArray(StandardCharsets.UTF_8))
                    output?.flush()
                }
                callback?.onExit(exitCode)
            }
        }

        override fun destroy(channel: ChannelSession) = Unit
    }
}

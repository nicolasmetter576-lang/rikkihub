package me.rerere.workspace.ssh

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.jcraft.jsch.ChannelShell
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.workspace.WorkspacePty
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Interactive SSH shell implementing [WorkspacePty] for persistent bash, Web terminals,
 * and Termux-based App terminals (via an AF_UNIX socketpair FD bridge).
 */
internal class SshPtySession(
    private val channel: ChannelShell,
    private val connectChannel: () -> Unit,
    private val releaseHandle: () -> Unit,
    initialCwd: String,
    rows: Int,
    columns: Int,
    extraEnv: Map<String, String> = emptyMap(),
    private val onExitCallback: (() -> Unit)? = null,
    shellKind: RemoteShellKind = if (SshRemotePaths.isWindowsDrivePath(initialCwd)) RemoteShellKind.WINDOWS_CMD else RemoteShellKind.POSIX,
    requireInitialCwd: Boolean = false,
) : WorkspacePty {
    private val input: InputStream = channel.inputStream
    private val output: OutputStream = channel.outputStream
    private val closed = AtomicBoolean(false)
    private val handleReleased = AtomicBoolean(false)
    private val exitSignal = CompletableDeferred<Int>()
    private val bridgeSocket = AtomicReference<ParcelFileDescriptor?>(null)

    @Volatile
    override var exitCode: Int? = null
        private set

    @Volatile
    override var connectionLost: Boolean = false
        private set

    init {
        channel.setPty(true)
        channel.setPtyType("xterm-256color", columns.coerceAtLeast(1), rows.coerceAtLeast(1), 0, 0)
        extraEnv.forEach { (key, value) ->
            runCatching { channel.setEnv(key, value) }
        }
        connectChannel()

        if (initialCwd.isNotBlank()) {
            val cdCmd = when (shellKind) {
                RemoteShellKind.WINDOWS_POWERSHELL -> {
                    val winPath = SshRemotePaths.toWindowsShellCwd(initialCwd)
                    "Set-Location -LiteralPath ${SshRemotePaths.powerShellQuote(winPath)}\r\n"
                }
                RemoteShellKind.WINDOWS_CMD -> {
                    val winPath = SshRemotePaths.toWindowsShellCwd(initialCwd).replace("\"", "")
                    "cd /d \"$winPath\"\r\n"
                }
                RemoteShellKind.POSIX -> {
                    val quoted = SshRemotePaths.shellQuote(SshRemotePaths.toShellCwd(initialCwd))
                    if (requireInitialCwd) "cd $quoted || exit 1\n" else "cd $quoted\n"
                }
                RemoteShellKind.UNKNOWN -> null
            }
            if (cdCmd != null) {
                if (requireInitialCwd) {
                    output.write(cdCmd.toByteArray(StandardCharsets.UTF_8))
                    output.flush()
                } else {
                    runCatching {
                        output.write(cdCmd.toByteArray(StandardCharsets.UTF_8))
                        output.flush()
                    }
                }
            }
        }

        thread(name = "ssh-pty-wait", isDaemon = true) {
            try {
                while (channel.isConnected && !channel.isClosed) {
                    Thread.sleep(50)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                val code = channel.exitStatus
                exitCode = code
                connectionLost = !closed.get() && code < 0 &&
                    !runCatching { channel.session.isConnected }.getOrDefault(false)
                exitSignal.complete(code)
                closeBridgeSocket()
                releaseOnce()
                runCatching { onExitCallback?.invoke() }
            }
        }
    }

    @Volatile
    private var writing = false

    override suspend fun write(bytes: ByteArray) = withContext(Dispatchers.IO) {
        if (closed.get() || bytes.isEmpty()) return@withContext
        writing = true
        try {
            output.write(bytes)
            output.flush()
        } finally {
            writing = false
        }
    }

    override fun available(): Int {
        if (closed.get()) return 0
        return try {
            input.available()
        } catch (_: Exception) {
            0
        }
    }

    override fun read(buffer: ByteArray): Int {
        if (closed.get()) return -1
        return try {
            input.read(buffer)
        } catch (_: Exception) {
            -1
        }
    }

    override fun resize(rows: Int, columns: Int) {
        if (closed.get()) return
        val connectedBefore = channel.isConnected && !channel.isClosed &&
            runCatching { channel.session.isConnected }.getOrDefault(false)
        if (!connectedBefore) {
            throw IOException("SSH PTY channel is not connected")
        }
        channel.setPtySize(columns.coerceAtLeast(1), rows.coerceAtLeast(1), 0, 0)
        // JSch ChannelSession.setPtySize swallows internal exceptions; verify session/channel stayed alive.
        val connectedAfter = channel.isConnected && !channel.isClosed &&
            runCatching { channel.session.isConnected }.getOrDefault(false)
        if (!closed.get() && !connectedAfter) {
            throw IOException("SSH PTY channel disconnected during resize")
        }
    }

    /** Suspend helper that offloads blocking SSH window-change I/O to [Dispatchers.IO]. */
    suspend fun resizeOnIo(rows: Int, columns: Int) = withContext(Dispatchers.IO) {
        resize(rows, columns)
    }

    /** Suspend helper that offloads blocking SSH channel disconnect to [Dispatchers.IO]. */
    suspend fun closeOnIo() = withContext(Dispatchers.IO) {
        close()
    }

    override suspend fun awaitExit(): Int = exitSignal.await()

    override suspend fun awaitClosed(timeoutMillis: Long): Boolean =
        withTimeoutOrNull(timeoutMillis) { exitSignal.await() } != null

    override fun attachTerminalFd(): ParcelFileDescriptor {
        val fd0 = FileDescriptor()
        val fd1 = FileDescriptor()
        Os.socketpair(OsConstants.AF_UNIX, OsConstants.SOCK_STREAM, 0, fd0, fd1)
        val termuxFd = ParcelFileDescriptor.dup(fd0)
        runCatching { Os.close(fd0) }
        val localSocket = ParcelFileDescriptor.dup(fd1)
        runCatching { Os.close(fd1) }
        bridgeSocket.set(localSocket)

        val socketIn = FileInputStream(localSocket.fileDescriptor)
        val socketOut = FileOutputStream(localSocket.fileDescriptor)

        thread(name = "ssh-pty-pump-up", isDaemon = true) {
            val buf = ByteArray(4096)
            try {
                while (!closed.get() && channel.isConnected) {
                    val count = socketIn.read(buf)
                    if (count < 0) break
                    if (count > 0) {
                        output.write(buf, 0, count)
                        output.flush()
                    }
                }
            } catch (_: Exception) {
            }
        }

        thread(name = "ssh-pty-pump-down", isDaemon = true) {
            val buf = ByteArray(4096)
            try {
                while (!closed.get()) {
                    val count = input.read(buf)
                    if (count < 0) break
                    if (count > 0) {
                        socketOut.write(buf, 0, count)
                        socketOut.flush()
                    }
                }
            } catch (_: Exception) {
            } finally {
                closeBridgeSocket()
            }
        }
        return termuxFd
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Disconnect the SSH channel and bridge socket FIRST so any thread blocked inside
        // output.write() (e.g. full remote SSH window) or input.read() unblocks immediately
        // instead of deadlocking behind output.close().
        closeBridgeSocket()
        // With unread input pending, sshd keeps the remote PTY open after the channel closes, so the
        // foreground program would live on. Only then: signalling a channel that has just ended makes
        // OpenSSH drop the whole shared connection.
        if (writing) runCatching { channel.sendSignal("HUP") }
        runCatching { channel.disconnect() }
        runCatching { output.close() }
        runCatching { input.close() }
        releaseOnce()
    }

    private fun closeBridgeSocket() {
        val pfd = bridgeSocket.getAndSet(null) ?: return
        runCatching { Os.shutdown(pfd.fileDescriptor, OsConstants.SHUT_RDWR) }
        runCatching { pfd.close() }
    }

    private fun releaseOnce() {
        if (handleReleased.compareAndSet(false, true)) {
            releaseHandle()
        }
    }
}

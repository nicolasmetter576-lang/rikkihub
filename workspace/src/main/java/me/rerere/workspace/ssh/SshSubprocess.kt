package me.rerere.workspace.ssh

import com.jcraft.jsch.ChannelExec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.workspace.WorkspaceSubprocess
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

internal class SshSubprocess(
    private val channel: ChannelExec,
    private val connectChannel: () -> Unit,
    private val releaseHandle: () -> Unit,
    command: String,
    extraEnv: Map<String, String> = emptyMap(),
) : WorkspaceSubprocess {
    override val stdin: OutputStream = channel.outputStream
    override val stdout: InputStream = channel.inputStream
    override val stderr: InputStream = channel.errStream

    private val exitSignal = CompletableDeferred<Int>()
    private val closing = AtomicBoolean(false)
    private val released = AtomicBoolean(false)

    @Volatile
    override var exitCode: Int? = null
        private set

    override val isAlive: Boolean get() = exitCode == null

    init {
        channel.setPty(false)
        extraEnv.forEach { (k, v) -> runCatching { channel.setEnv(k, v) } }
        channel.setCommand(command)
        connectChannel()

        thread(name = "ssh-subprocess-wait", isDaemon = true) {
            try {
                while (channel.isConnected && !channel.isClosed) {
                    Thread.sleep(50)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                val code = channel.exitStatus
                exitCode = code
                exitSignal.complete(code)
                releaseOnce()
            }
        }
    }

    override suspend fun awaitExit(): Int = exitSignal.await()

    override suspend fun awaitClosed(timeoutMillis: Long): Boolean =
        withTimeoutOrNull(timeoutMillis) { exitSignal.await() } != null

    override fun close() {
        if (!closing.compareAndSet(false, true)) return
        runCatching { stdin.close() }
        if (exitCode != null) {
            releaseOnce()
            return
        }
        thread(name = "ssh-subprocess-close", isDaemon = true) {
            try {
                if (channel.isClosed) return@thread
                runCatching { channel.sendSignal("TERM") }
                val deadline = System.currentTimeMillis() + (WorkspaceSubprocess.KILL_AFTER_MS - WorkspaceSubprocess.TERM_AFTER_MS)
                while (!channel.isClosed && System.currentTimeMillis() < deadline) {
                    Thread.sleep(50)
                }
                if (!channel.isClosed) {
                    runCatching { channel.sendSignal("KILL") }
                    runCatching { channel.disconnect() }
                }
            } finally {
                releaseOnce()
            }
        }
    }

    private fun releaseOnce() {
        if (released.compareAndSet(false, true)) {
            releaseHandle()
        }
    }
}

internal fun freehandRemoteCommand(directory: String, working: String, bash: String, command: String): String {
    val script = "export FREEHAND_DIR=\"$1\"; cd -- \"$2\" || exit 126; [ \"$(pwd -P)\" = \"$2\" ] || exit 126; exec \"$3\" -c \"$4\""
    return listOf("sh", "-c", script, "sh", directory, working, bash, command).joinToString(" ", transform = SshRemotePaths::shellQuote)
}

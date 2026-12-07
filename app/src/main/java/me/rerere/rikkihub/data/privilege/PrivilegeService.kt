package me.rerere.rikkihub.data.privilege

import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Job
import kotlin.coroutines.coroutineContext

internal enum class PrivilegeBackend { ROOT, SHIZUKU }

internal enum class PrivilegedOp {
    GRANT_OVERLAY_APPOPS, WHITELIST_BATTERY_IDLE, SET_STANDBY_ACTIVE, SYNC_KEEPALIVE_WATCHDOG,
}

internal enum class RootAuthorization { UNCHECKED, CHECKING, GRANTED, UNAVAILABLE }

internal data class PrivilegeStatus(
    val authorization: RootAuthorization = RootAuthorization.UNCHECKED,
    val overlayAllowed: Boolean = false,
    val batteryExempt: Boolean = false,
    val standbyActive: Boolean? = null,
    val watchdogRunning: Boolean? = null,
)

internal class PrivilegeService(
    private val local: PrivilegeLocalStore,
    packageName: String,
    uid: Int,
    private val canDrawOverlays: () -> Boolean,
    private val ignoresBatteryOptimizations: () -> Boolean,
    private val isStandbyActive: () -> Boolean?,
    private val openRoot: () -> RootShell?,
    private val openScreencapProcess: () -> java.lang.Process? = ::buildScreencapProcess,
) {
    internal class RootShell(
        val run: (String) -> List<String>?,
        val close: () -> Unit = {},
    )

    constructor(context: Context, local: PrivilegeLocalStore) : this(
        local,
        context.packageName,
        Process.myUid(),
        { Settings.canDrawOverlays(context) },
        { context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName) },
        {
            if (Build.VERSION.SDK_INT >= 28) {
                context.getSystemService(UsageStatsManager::class.java).appStandbyBucket == UsageStatsManager.STANDBY_BUCKET_ACTIVE
            } else null
        },
        ::buildRootShell,
    )

    private val pkg = packageName.also { require(Regex("^[A-Za-z0-9._]+$").matches(it)) }
    private val userId = uid / 100_000
    private val watchdog = AssistiveWatchdog(pkg, userId, uid, local.file)
    private val mutex = Mutex()
    private var root: RootShell? = null
    @Volatile private var lastUsedAtMs: Long = monotonicMs()
    private val current = MutableStateFlow(PrivilegeStatus())
    val status = current.asStateFlow()

    suspend fun requestRoot(): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val authorized = local.state.value.rootEnabled && getRoot(recheck = true) != null
            refreshLocked()
            authorized
        }
    }

    suspend fun refreshStatus() = withContext(Dispatchers.IO) {
        mutex.withLock { refreshLocked() }
    }

    suspend fun trimIdleRoot(minIdleMs: Long = 15 * 60_000L) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (root != null && monotonicMs() - lastUsedAtMs >= minIdleMs) {
                closeRoot()
            }
        }
    }

    suspend fun execute(op: PrivilegedOp): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val config = local.state.value
            if (op == PrivilegedOp.SYNC_KEEPALIVE_WATCHDOG) {
                val token = config.watchdogToken
                // A previously authorized shell can finish cleanup after the user disables Root.
                val shell = if (token != null) getRoot() else root
                val latestToken = local.state.value.watchdogToken
                if (latestToken != null && latestToken != token) return@withLock false
                val result = shell?.let { watchdog.sync(it, latestToken) }
                if (!local.state.value.rootEnabled) closeRoot()
                refreshLocked()
                return@withLock result?.let { it == (latestToken != null) } ?: (latestToken == null && shell == null)
            }
            if (!config.rootEnabled) return@withLock false
            val shell = getRoot() ?: return@withLock false
            val latest = local.state.value
            if (!latest.rootEnabled || latest.watchdogToken != config.watchdogToken) return@withLock false
            val result = when (op) {
                PrivilegedOp.GRANT_OVERLAY_APPOPS ->
                    shell.run("appops set --user $userId $pkg SYSTEM_ALERT_WINDOW allow") != null && canDrawOverlays()
                PrivilegedOp.WHITELIST_BATTERY_IDLE ->
                    shell.run("dumpsys deviceidle whitelist +$pkg") != null && ignoresBatteryOptimizations()
                PrivilegedOp.SET_STANDBY_ACTIVE ->
                    shell.run("am set-standby-bucket --user $userId $pkg active") != null && (isStandbyActive() != false)
                PrivilegedOp.SYNC_KEEPALIVE_WATCHDOG -> error("Watchdog is handled above")
            }
            refreshLocked(probeWatchdog = false)
            result
        }
    }

    /**
     * Strictly typed in-memory Root screenshot fallback (`su -c screencap -p`).
     * Never writes to flash storage, never logs payload bytes, enforces size/pixel/time budgets,
     * and validates PNG signature, IHDR dimensions, and IEND termination.
     */
    suspend fun captureScreenPngBytes(
        maxBytes: Int = MAX_ROOT_SCREENCAP_BYTES,
        maxPixels: Long = MAX_ROOT_SCREENCAP_PIXELS,
        timeoutMs: Long = ROOT_SCREENCAP_TIMEOUT_MS,
    ): ByteArray? = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!local.state.value.rootEnabled) return@withLock null
            if (getRoot() == null) return@withLock null
            val process = runCatching { openScreencapProcess() }.getOrNull() ?: return@withLock null
            val aborted = AtomicBoolean(false)
            val overflow = AtomicBoolean(false)
            val out = ByteArrayOutputStream(256 * 1024)

            fun killProcess() {
                if (aborted.compareAndSet(false, true)) {
                    runCatching { process.outputStream.close() }
                    runCatching { process.inputStream.close() }
                    runCatching { process.errorStream.close() }
                    runCatching { process.destroyForcibly() }
                }
            }

            val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                if (cause != null) killProcess()
            }

            val stdoutThread = Thread({
                try {
                    val buf = ByteArray(16 * 1024)
                    var total = 0
                    val stream = process.inputStream
                    while (!aborted.get()) {
                        val read = stream.read(buf)
                        if (read < 0) break
                        if (total + read > maxBytes) {
                            overflow.set(true)
                            killProcess()
                            break
                        }
                        out.write(buf, 0, read)
                        total += read
                    }
                } catch (_: Throwable) {
                }
            }, "RikkiHub-RootScreencap-Out").apply { isDaemon = true }

            val stderrThread = Thread({
                try {
                    val buf = ByteArray(1024)
                    var drained = 0
                    val stream = process.errorStream
                    while (!aborted.get() && drained < 4096) {
                        val read = stream.read(buf)
                        if (read < 0) break
                        drained += read
                    }
                } catch (_: Throwable) {
                }
            }, "RikkiHub-RootScreencap-Err").apply { isDaemon = true }

            try {
                stdoutThread.start()
                stderrThread.start()
                val exitCode = withTimeoutOrNull(timeoutMs) {
                    val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
                    if (!finished) null else process.exitValue()
                }
                if (exitCode == null || aborted.get() || overflow.get()) {
                    killProcess()
                    return@withLock null
                }
                stdoutThread.join(500)
                stderrThread.join(500)
                if (stdoutThread.isAlive || exitCode != 0 || overflow.get() || aborted.get()) {
                    killProcess()
                    return@withLock null
                }
                lastUsedAtMs = monotonicMs()
                val bytes = out.toByteArray()
                if (!validateCompletePng(bytes, maxPixels)) null else bytes
            } finally {
                cancelHandle?.dispose()
                if (process.isAlive) {
                    killProcess()
                    runCatching { process.waitFor(500, TimeUnit.MILLISECONDS) }
                }
                runCatching { stdoutThread.join(200) }
                runCatching { stderrThread.join(200) }
            }
        }
    }

    private fun getRoot(recheck: Boolean = false): RootShell? {
        if (!local.state.value.rootEnabled) return null
        if (recheck) closeRoot()
        root?.let {
            lastUsedAtMs = monotonicMs()
            return it
        }
        if (!recheck && current.value.authorization == RootAuthorization.UNAVAILABLE) return null
        current.value = current.value.copy(authorization = RootAuthorization.CHECKING)
        val opened = openRoot()
        if (!local.state.value.rootEnabled) {
            opened?.let {
                watchdog.sync(it, null)
                it.close()
            }
            closeRoot()
            return null
        }
        root = opened
        lastUsedAtMs = monotonicMs()
        current.value = current.value.copy(authorization = if (opened != null) RootAuthorization.GRANTED else RootAuthorization.UNAVAILABLE)
        return opened
    }

    private fun closeRoot() {
        root?.close?.invoke()
        root = null
        current.value = current.value.copy(authorization = RootAuthorization.UNCHECKED)
    }

    private fun refreshLocked(probeWatchdog: Boolean = true) {
        current.value = current.value.copy(
            overlayAllowed = canDrawOverlays(),
            batteryExempt = ignoresBatteryOptimizations(),
            standbyActive = isStandbyActive(),
            watchdogRunning = if (probeWatchdog) {
                root?.let(watchdog::isRunning) ?: if (local.state.value.watchdogToken == null) false else null
            } else current.value.watchdogRunning,
        )
    }

    internal companion object {
        fun monotonicMs(): Long = System.nanoTime() / 1_000_000L

        fun buildRootShell(): RootShell? {
            val shell = runCatching { Shell.Builder.create().setTimeout(10).build() }.getOrNull() ?: return null
            if (!shell.isRoot) {
                runCatching { shell.close() }
                return null
            }
            return RootShell(
                run = { command ->
                    runCatching { shell.newJob().add(command).exec() }
                        .getOrNull()?.takeIf { it.isSuccess }?.out
                },
                close = { runCatching { shell.close() }; Unit },
            )
        }

        fun buildScreencapProcess(): java.lang.Process? =
            runCatching { ProcessBuilder("su", "-c", "screencap -p").start() }.getOrNull()

        const val MAX_ROOT_SCREENCAP_BYTES = 24 * 1024 * 1024
        const val MAX_ROOT_SCREENCAP_PIXELS = 64_000_000L
        const val ROOT_SCREENCAP_TIMEOUT_MS = 5_000L

        internal fun validateCompletePng(bytes: ByteArray, maxPixels: Long = MAX_ROOT_SCREENCAP_PIXELS): Boolean {
            if (bytes.size < 33) return false
            val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            for (i in sig.indices) {
                if (bytes[i] != sig[i]) return false
            }
            var offset = 8
            var sawIhdr = false
            while (offset + 12 <= bytes.size) {
                val len = readInt32Be(bytes, offset)
                if (len < 0) return false
                val dataEnd = offset.toLong() + 8L + len.toLong()
                val chunkEnd = dataEnd + 4L
                if (chunkEnd > bytes.size.toLong()) return false
                val t0 = bytes[offset + 4].toInt() and 0xFF
                val t1 = bytes[offset + 5].toInt() and 0xFF
                val t2 = bytes[offset + 6].toInt() and 0xFF
                val t3 = bytes[offset + 7].toInt() and 0xFF
                if (!sawIhdr) {
                    if (t0 != 'I'.code || t1 != 'H'.code || t2 != 'D'.code || t3 != 'R'.code || len != 13) return false
                    val w = readInt32Be(bytes, offset + 8)
                    val h = readInt32Be(bytes, offset + 12)
                    if (w <= 0 || h <= 0 || w.toLong() * h.toLong() > maxPixels) return false
                    sawIhdr = true
                } else if (t0 == 'I'.code && t1 == 'E'.code && t2 == 'N'.code && t3 == 'D'.code) {
                    return len == 0 && chunkEnd == bytes.size.toLong()
                }
                offset = chunkEnd.toInt()
            }
            return false
        }

        private fun readInt32Be(bytes: ByteArray, offset: Int): Int =
            ((bytes[offset].toInt() and 0xFF) shl 24) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
                (bytes[offset + 3].toInt() and 0xFF)
    }
}

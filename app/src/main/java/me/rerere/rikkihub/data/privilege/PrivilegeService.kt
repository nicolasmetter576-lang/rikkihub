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

    private companion object {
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
    }
}

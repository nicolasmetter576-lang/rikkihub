package me.rerere.rikkihub.data.workspace

import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.workspace.ProotShellRunner
import me.rerere.workspace.RootfsPatcher
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellContext
import me.rerere.workspace.WorkspaceSubprocess
import me.rerere.workspace.WorkspaceSubprocessRequest
import java.io.File
import java.io.InputStream
import java.util.TimeZone

private const val TAG = "WorkspaceEnvSetup"
private const val LOG_LINES = 200
private const val READER_DRAIN_MS = 5_000L
private const val CLOSE_AWAIT_MS = 5_000L
private const val PREF_MIRROR = "workspace_env_mirror"

/** One workspace or shared runtime setup run as App & Web see it; a dismissed or replaced run disappears. */
data class WorkspaceEnvSetupState(
    val workspaceId: String,
    val status: Status,
    val items: Set<WorkspaceEnvItem>,
    val mirror: WorkspaceEnvMirror,
    /** Last `::step` id the script printed. */
    val step: String? = null,
    val log: List<String> = emptyList(),
    val error: String? = null,
) {
    enum class Status { WAITING_ROOTFS, RUNNING, SUCCEEDED, FAILED }

    val active: Boolean get() = status == Status.WAITING_ROOTFS || status == Status.RUNNING
}

class WorkspaceEnvSetupAlreadyRunningException : IllegalStateException("Environment setup already running")

/**
 * Service-level one-click environment setup: runs [WorkspaceEnvSetup.setupScript] in either an
 * isolated workspace rootfs or the global shared Linux runtime (works even with 0 workspaces!).
 * Guarantees PRoot process termination via `awaitClosed()` in `finally` and `cancelRunningAndAwait()`.
 */
class WorkspaceEnvSetupService(
    private val repository: WorkspaceRepository,
    private val rootfsInstallService: WorkspaceRootfsInstallService,
    private val scope: CoroutineScope,
    private val prefs: SharedPreferences,
    private val runtimeManager: WorkspaceRuntimeManager? = null,
    private val nativeLibraryDir: File? = null,
) {
    private val _states = MutableStateFlow<Map<String, WorkspaceEnvSetupState>>(emptyMap())
    val states: StateFlow<Map<String, WorkspaceEnvSetupState>> = _states.asStateFlow()

    private val _envStatuses = MutableStateFlow<Map<String, WorkspaceEnvStatus?>>(emptyMap())
    val envStatuses: StateFlow<Map<String, WorkspaceEnvStatus?>> = _envStatuses.asStateFlow()

    private val jobs = HashMap<String, Job>()

    /** The source picked last time, the default for the next setup. */
    var lastMirror: WorkspaceEnvMirror
        get() = prefs.getString(PREF_MIRROR, null)
            ?.let { name -> WorkspaceEnvMirror.entries.firstOrNull { it.name == name } }
            ?: WorkspaceEnvMirror.OFFICIAL
        set(value) = prefs.edit { putString(PREF_MIRROR, value.name) }

    fun stateForKey(key: String): WorkspaceEnvSetupState? = _states.value[key]

    fun sharedState(): WorkspaceEnvSetupState? = _states.value[WorkspaceRuntimeIds.RUNTIME_KEY_SHARED]

    fun invalidateEnvStatus(key: String) {
        _envStatuses.update { it - key }
    }

    /** Starts a setup on the global shared Linux runtime (zero workspaces required). */
    fun startShared(items: Set<WorkspaceEnvItem>, mirror: WorkspaceEnvMirror) {
        val key = WorkspaceRuntimeIds.RUNTIME_KEY_SHARED
        launchRun(key, items, mirror, WorkspaceEnvSetupState.Status.RUNNING) {
            runSharedSetup(key, items, mirror)
        }
    }

    /** Installs the global shared rootfs, then runs default/selected environment setup on it. */
    fun installSharedThenSetup(
        url: String? = null,
        items: Set<WorkspaceEnvItem>,
        mirror: WorkspaceEnvMirror,
    ) {
        val key = WorkspaceRuntimeIds.RUNTIME_KEY_SHARED
        launchRun(key, items, mirror, WorkspaceEnvSetupState.Status.WAITING_ROOTFS) {
            rootfsInstallService.dismissShared()
            rootfsInstallService.startShared(url = url, mirror = mirror)
            val installState = rootfsInstallService.states.first { it[key]?.installing != true }[key]
            if (installState?.status == RootfsInstallState.STATUS_FAILED || runtimeManager?.isSharedReady() != true) {
                _states.update { it - key }
                return@launchRun
            }
            update(key) { it.copy(status = WorkspaceEnvSetupState.Status.RUNNING) }
            runSharedSetup(key, items, mirror)
        }
    }

    /** Starts a setup on a READY workspace (routes shared workspaces to `"runtime:shared"`). */
    fun start(workspaceId: String, items: Set<WorkspaceEnvItem>, mirror: WorkspaceEnvMirror) {
        scope.launch(Dispatchers.IO) {
            val ws = repository.getById(workspaceId)
            if (ws != null && ws.isSharedRuntime && runtimeManager != null) {
                startShared(items, mirror)
            } else {
                launchRun(workspaceId, items, mirror, WorkspaceEnvSetupState.Status.RUNNING) {
                    runWorkspaceSetup(workspaceId, items, mirror)
                }
            }
        }
    }

    /** Installs the rootfs from [url], then runs the setup if the install ended with a READY rootfs. */
    fun installRootfsThenSetup(workspaceId: String, url: String, items: Set<WorkspaceEnvItem>, mirror: WorkspaceEnvMirror) {
        scope.launch(Dispatchers.IO) {
            val ws = repository.getById(workspaceId)
            if (ws != null && ws.isSharedRuntime && runtimeManager != null) {
                installSharedThenSetup(url = url, items = items, mirror = mirror)
                return@launch
            }
            launchRun(workspaceId, items, mirror, WorkspaceEnvSetupState.Status.WAITING_ROOTFS) {
                rootfsInstallService.dismiss(workspaceId)
                rootfsInstallService.start(workspaceId, url, mirror)
                val installState = rootfsInstallService.states.first { it[workspaceId]?.installing != true }[workspaceId]
                if (installState?.status == RootfsInstallState.STATUS_FAILED || !repository.rootfsReady(workspaceId)) {
                    _states.update { it - workspaceId }
                    return@launchRun
                }
                update(workspaceId) { it.copy(status = WorkspaceEnvSetupState.Status.RUNNING) }
                runWorkspaceSetup(workspaceId, items, mirror)
            }
        }
    }

    fun cancelShared(): Boolean = cancel(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED)

    /** Cancels the run; while it still waits for its rootfs, the install is cancelled too. */
    fun cancel(key: String): Boolean = synchronized(jobs) {
        val job = jobs[key]?.takeIf { it.isActive } ?: return false
        if (_states.value[key]?.status == WorkspaceEnvSetupState.Status.WAITING_ROOTFS) {
            if (key == WorkspaceRuntimeIds.RUNTIME_KEY_SHARED) rootfsInstallService.cancelShared()
            else rootfsInstallService.cancel(key)
        }
        job.cancel(CancellationException("Environment setup cancelled"))
        true
    }

    /** Stops a setup whose script is running (not one still waiting for its own rootfs install). */
    fun cancelRunning(key: String) {
        if (_states.value[key]?.status == WorkspaceEnvSetupState.Status.RUNNING) cancel(key)
    }

    /** Stops a running setup AND awaits job completion (including `process.awaitClosed()` in `finally`). */
    suspend fun cancelRunningAndAwait(key: String) {
        val jobToAwait: Job? = synchronized(jobs) {
            if (_states.value[key]?.status != WorkspaceEnvSetupState.Status.RUNNING) return@synchronized null
            val job = jobs[key]?.takeIf { it.isActive } ?: return@synchronized null
            job.cancel(CancellationException("Environment setup cancelled"))
            job
        }
        if (jobToAwait != null) {
            withTimeoutOrNull(CLOSE_AWAIT_MS + 2_000L) { jobToAwait.join() }
        }
    }

    fun dismissShared() = dismiss(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED)

    /** Clears a finished run once the user has seen it. */
    fun dismiss(key: String) {
        _states.update { states -> if (states[key]?.active == true) states else states - key }
    }

    /** Probes installed components on the global shared Linux runtime (works with 0 workspaces!). */
    suspend fun checkShared(): WorkspaceEnvStatus = withContext(Dispatchers.IO) {
        val rt = runtimeManager ?: error("Shared runtime manager is not configured")
        val libDir = nativeLibraryDir ?: error("Native library directory is not configured")
        rt.ensureSharedCliDirs()
        val lease = rt.coordinator.acquireLease(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED)
        try {
            val runner = ProotShellRunner(nativeLibraryDir = libDir)
            val result = runner.execute(
                WorkspaceShellContext(
                    root = WorkspaceRuntimeIds.SHARED_CLI_HOST_ID,
                    command = WorkspaceEnvSetup.checkScript(),
                    cwd = "",
                    filesDir = rt.setupWorkspaceDir.canonicalFile,
                    linuxDir = rt.sharedLinuxDir.canonicalFile,
                    tempDir = rt.sharedCliTempDir.canonicalFile,
                    workingDir = rt.setupWorkspaceDir.canonicalFile,
                    timeoutMillis = 30_000L,
                    bindMounts = WorkspaceManager.perWorkspaceIsolationBinds(
                        rt.sharedCliTempDir,
                        rt.sharedCliShellStateDir,
                    ),
                    shellCompatibilityMode = rt.currentMeta().shellCompatibilityMode,
                ),
            )
            WorkspaceEnvSetup.parseCheck(result.stdout).also { status ->
                _envStatuses.update { it + (WorkspaceRuntimeIds.RUNTIME_KEY_SHARED to status) }
            }
        } finally {
            lease.close()
        }
    }

    /** What the READY workspace has now (routes shared workspaces to [checkShared]). */
    suspend fun check(workspaceId: String): WorkspaceEnvStatus {
        val ws = repository.getById(workspaceId)
        if (ws != null && ws.isSharedRuntime && runtimeManager != null && nativeLibraryDir != null) {
            return checkShared()
        }
        val result = repository.executeLocalCommand(workspaceId, WorkspaceEnvSetup.checkScript(), timeoutMillis = 30_000)
        return WorkspaceEnvSetup.parseCheck(result.stdout).also { status ->
            _envStatuses.update { it + (workspaceId to status) }
        }
    }

    private fun launchRun(
        key: String,
        items: Set<WorkspaceEnvItem>,
        mirror: WorkspaceEnvMirror,
        status: WorkspaceEnvSetupState.Status,
        block: suspend CoroutineScope.() -> Unit,
    ) {
        lastMirror = mirror
        val initial = WorkspaceEnvSetupState(key, status, WorkspaceEnvSetup.withRequirements(items), mirror)
        synchronized(jobs) {
            if (jobs[key]?.isActive == true) throw WorkspaceEnvSetupAlreadyRunningException()
            _states.update { it + (key to initial) }
            jobs[key] = scope.launch(Dispatchers.IO) {
                try {
                    block()
                } catch (cancelled: CancellationException) {
                    _states.update { it - key }
                    throw cancelled
                } catch (error: Throwable) {
                    Log.w(TAG, "environment setup failed for $key", error)
                    update(key) {
                        it.copy(status = WorkspaceEnvSetupState.Status.FAILED, error = error.message ?: error::class.java.simpleName)
                    }
                } finally {
                    synchronized(jobs) {
                        if (jobs[key] == coroutineContext[Job]) jobs.remove(key)
                    }
                }
            }
        }
    }

    private suspend fun runSharedSetup(key: String, items: Set<WorkspaceEnvItem>, mirror: WorkspaceEnvMirror) {
        val rt = runtimeManager ?: error("Shared runtime manager is not configured")
        val libDir = nativeLibraryDir ?: error("Native library directory is not configured")
        rt.ensureSharedCliDirs()
        val script = WorkspaceEnvSetup.setupScript(items, mirror, TimeZone.getDefault().id)
        val lease = rt.coordinator.acquireLease(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED)
        val process = try {
            WorkspaceSubprocess.start(
                nativeLibraryDir = libDir,
                filesDir = rt.setupWorkspaceDir.canonicalFile,
                linuxDir = rt.sharedLinuxDir.canonicalFile,
                tempDir = rt.sharedCliTempDir.canonicalFile,
                bindMounts = WorkspaceManager.perWorkspaceIsolationBinds(
                    rt.sharedCliTempDir,
                    rt.sharedCliShellStateDir,
                ),
                request = WorkspaceSubprocessRequest(
                    command = listOf("bash", "-c", script),
                    cwd = "/root",
                    shellCompatibilityMode = rt.currentMeta().shellCompatibilityMode,
                    explicitWorkspaceDir = rt.setupWorkspaceDir.canonicalFile,
                ),
                patcher = RootfsPatcher(),
            )
        } catch (t: Throwable) {
            lease.close()
            throw t
        }
        try {
            driveSetupProcess(key, process)
            invalidateEnvStatus(key)
            runCatching { checkShared() }
            rt.refreshSharedSnapshot()
            rt.refreshStorageStatsAsync()
        } finally {
            lease.close()
        }
    }

    private suspend fun runWorkspaceSetup(workspaceId: String, items: Set<WorkspaceEnvItem>, mirror: WorkspaceEnvMirror) {
        val script = WorkspaceEnvSetup.setupScript(items, mirror, TimeZone.getDefault().id)
        val process = repository.openLocalSubprocess(
            workspaceId,
            WorkspaceSubprocessRequest(command = listOf("bash", "-c", script), cwd = "/root"),
        )
        driveSetupProcess(workspaceId, process)
        invalidateEnvStatus(workspaceId)
        runCatching { check(workspaceId) }
        runtimeManager?.refreshStorageStatsAsync()
    }

    private suspend fun driveSetupProcess(key: String, process: WorkspaceSubprocess) {
        // The readers block on the pipes, so they are not children of this job: cancelling must reach
        // the finally (close kills PRoot and awaits exit) instead of waiting for them.
        val readers = listOf(process.stdout, process.stderr).map { stream ->
            scope.launch(Dispatchers.IO) { readLines(key, stream) }
        }
        try {
            runCatching { process.stdin.close() }
            val exitCode = process.awaitExit()
            withTimeoutOrNull(READER_DRAIN_MS) { readers.joinAll() }
            if (exitCode != 0) {
                val step = _states.value[key]?.step
                error("Exit code $exitCode" + (step?.let { " ($it)" }.orEmpty()))
            }
            update(key) { it.copy(status = WorkspaceEnvSetupState.Status.SUCCEEDED) }
        } finally {
            withContext(NonCancellable) {
                process.close()
                // Prove PRoot and its tracees actually exited before releasing lease or returning from cancelRunningAndAwait!
                process.awaitClosed(CLOSE_AWAIT_MS)
            }
        }
    }

    private fun readLines(key: String, stream: InputStream) {
        runCatching {
            stream.bufferedReader().useLines { lines ->
                lines.forEach { raw ->
                    val line = raw.substringAfterLast('\r').trimEnd()
                    if (line.isEmpty()) return@forEach
                    val step = WorkspaceEnvSetup.stepOf(line)
                    update(key) { state ->
                        if (step != null) state.copy(step = step) else state.copy(log = (state.log + line).takeLast(LOG_LINES))
                    }
                }
            }
        }
    }

    private fun update(key: String, transform: (WorkspaceEnvSetupState) -> WorkspaceEnvSetupState) {
        _states.update { states ->
            val current = states[key] ?: return@update states
            states + (key to transform(current))
        }
    }
}

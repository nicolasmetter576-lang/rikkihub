package me.rerere.rikkihub.data.workspace

import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.workspace.RootfsInstallProgress
import me.rerere.workspace.RootfsInstallStage

private const val TAG = "RootfsInstallService"

fun defaultRootfsUrl(
    supportedAbis: List<String> = Build.SUPPORTED_ABIS?.toList().orEmpty(),
    mirror: WorkspaceEnvMirror = WorkspaceEnvMirror.OFFICIAL,
): String = BuiltinUbuntuBaseRootfs.specFor(supportedAbis).urlsFor(mirror).first

/** One workspace's install, as both the App page and the Web page see it. */
@Serializable
data class RootfsInstallState(
    val workspaceId: String,
    /** `installing` or `failed`; a finished install simply disappears (the workspace turns READY). */
    val status: String,
    val url: String,
    val stage: RootfsInstallStage? = null,
    val bytesRead: Long = 0,
    val totalBytes: Long? = null,
    val entriesExtracted: Int = 0,
    val currentEntry: String? = null,
    val error: String? = null,
) {
    val installing: Boolean get() = status == STATUS_INSTALLING

    fun toProgress(): RootfsInstallProgress? = stage?.let {
        RootfsInstallProgress(
            stage = it,
            bytesRead = bytesRead,
            totalBytes = totalBytes,
            entriesExtracted = entriesExtracted,
            currentEntry = currentEntry,
        )
    }

    companion object {
        const val STATUS_INSTALLING = "installing"
        const val STATUS_FAILED = "failed"
    }
}

class RootfsInstallAlreadyRunningException : IllegalStateException("Rootfs install already running")

/**
 * Service-level rootfs installs shared by the App workspace page and the Web API: the
 * download/extract keeps running when the page is left, both sides watch the same [states], and
 * either side can cancel. Before installing it closes the workspace's App terminals, Web
 * terminals and persistent bash ([closeSessions]); [WorkspaceRepository.installRootfs] already
 * marks the workspace INSTALLING, restores it on cancel and marks it BROKEN on failure.
 */
class WorkspaceRootfsInstallService(
    private val repository: WorkspaceRepository,
    private val scope: CoroutineScope,
    private val closeSessions: suspend (workspaceId: String, root: String) -> Unit,
    private val runtimeManager: WorkspaceRuntimeManager? = null,
    private val onRuntimeChanged: (runtimeKey: String) -> Unit = {},
) {
    /**
     * Keyed by `runtimeKey` (`"runtime:shared"` for global shared runtime; legacy `workspaceId` for isolated
     * workspaces so existing observers indexing `states[workspaceId]` keep working seamlessly).
     */
    private val _states = MutableStateFlow<Map<String, RootfsInstallState>>(emptyMap())
    val states: StateFlow<Map<String, RootfsInstallState>> = _states.asStateFlow()

    private val jobs = HashMap<String, Job>()

    fun sharedState(): RootfsInstallState? = _states.value[WorkspaceRuntimeIds.RUNTIME_KEY_SHARED]

    fun stateForKey(key: String): RootfsInstallState? = _states.value[key]

    fun state(workspaceId: String): RootfsInstallState? = _states.value[workspaceId]

    fun stateForWorkspace(workspaceId: String, isSharedRuntime: Boolean): RootfsInstallState? {
        val raw = if (isSharedRuntime) _states.value[WorkspaceRuntimeIds.RUNTIME_KEY_SHARED] else _states.value[workspaceId]
        return raw?.copy(workspaceId = workspaceId)
    }

    /** Starts an install/reinstall of the global shared Linux runtime. */
    suspend fun startShared(
        url: String? = null,
        mirror: WorkspaceEnvMirror = WorkspaceEnvMirror.OFFICIAL,
    ): RootfsInstallState {
        val rtManager = runtimeManager ?: error("Shared runtime manager is not configured")
        val key = WorkspaceRuntimeIds.RUNTIME_KEY_SHARED
        val resolvedUrl = url?.trim()?.takeIf { it.isNotEmpty() } ?: defaultRootfsUrl(mirror = mirror)
        val initial = RootfsInstallState(
            workspaceId = key,
            status = RootfsInstallState.STATUS_INSTALLING,
            url = resolvedUrl,
            stage = RootfsInstallStage.DOWNLOADING,
        )
        synchronized(jobs) {
            if (jobs[key]?.isActive == true) throw RootfsInstallAlreadyRunningException()
            _states.update { it + (key to initial) }
            jobs[key] = scope.launch(Dispatchers.IO) {
                try {
                    rtManager.installShared(url = url, mirror = mirror) { progress ->
                        _states.update { states ->
                            val current = states[key] ?: return@update states
                            states + (key to current.copy(
                                stage = progress.stage,
                                bytesRead = progress.bytesRead,
                                totalBytes = progress.totalBytes,
                                entriesExtracted = progress.entriesExtracted,
                                currentEntry = progress.currentEntry,
                            ))
                        }
                    }
                    _states.update { it - key }
                    onRuntimeChanged(key)
                } catch (cancelled: CancellationException) {
                    _states.update { it - key }
                    throw cancelled
                } catch (error: Throwable) {
                    Log.w(TAG, "shared rootfs install failed", error)
                    _states.update { states ->
                        states + (key to initial.copy(
                            status = RootfsInstallState.STATUS_FAILED,
                            stage = null,
                            error = error.message ?: error::class.java.simpleName,
                        ))
                    }
                } finally {
                    synchronized(jobs) {
                        if (jobs[key] == coroutineContext[Job]) jobs.remove(key)
                    }
                }
            }
        }
        return initial
    }

    /** Starts an install; shared workspaces automatically route to `"runtime:shared"`. */
    suspend fun start(
        workspaceId: String,
        url: String = defaultRootfsUrl(),
        mirror: WorkspaceEnvMirror = WorkspaceEnvMirror.OFFICIAL,
    ): RootfsInstallState {
        val workspace = repository.getById(workspaceId) ?: throw NoSuchElementException("Workspace not found: $workspaceId")
        if (workspace.remoteEnabled) {
            throw IllegalStateException("Rootfs installation is not supported for remote SSH workspaces")
        }
        if (workspace.isSharedRuntime && runtimeManager != null) {
            return startShared(url = url, mirror = mirror).copy(workspaceId = workspaceId)
        }
        val initial = RootfsInstallState(
            workspaceId = workspaceId,
            status = RootfsInstallState.STATUS_INSTALLING,
            url = url,
            stage = RootfsInstallStage.DOWNLOADING,
        )
        synchronized(jobs) {
            if (jobs[workspaceId]?.isActive == true) throw RootfsInstallAlreadyRunningException()
            _states.update { it + (workspaceId to initial) }
            jobs[workspaceId] = scope.launch(Dispatchers.IO) {
                try {
                    closeSessions(workspaceId, workspace.root)
                    repository.installRootfs(workspaceId, url) { progress ->
                        _states.update { states ->
                            val current = states[workspaceId] ?: return@update states
                            states + (workspaceId to current.copy(
                                stage = progress.stage,
                                bytesRead = progress.bytesRead,
                                totalBytes = progress.totalBytes,
                                entriesExtracted = progress.entriesExtracted,
                                currentEntry = progress.currentEntry,
                            ))
                        }
                    }
                    _states.update { it - workspaceId }
                    onRuntimeChanged("ws:$workspaceId")
                } catch (cancelled: CancellationException) {
                    _states.update { it - workspaceId }
                    throw cancelled
                } catch (error: Throwable) {
                    Log.w(TAG, "rootfs install failed for $workspaceId", error)
                    _states.update { states ->
                        states + (workspaceId to initial.copy(
                            status = RootfsInstallState.STATUS_FAILED,
                            stage = null,
                            error = error.message ?: error::class.java.simpleName,
                        ))
                    }
                } finally {
                    synchronized(jobs) {
                        if (jobs[workspaceId] == coroutineContext[Job]) jobs.remove(workspaceId)
                    }
                }
            }
        }
        return initial
    }

    fun cancelShared(): Boolean = cancelByKey(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED)

    /** Cancels a running install (routes shared workspaces to `"runtime:shared"`). */
    fun cancel(workspaceId: String): Boolean {
        if (cancelByKey(workspaceId)) return true
        return false
    }

    fun cancelForWorkspace(workspaceId: String, isSharedRuntime: Boolean): Boolean =
        cancelByKey(if (isSharedRuntime) WorkspaceRuntimeIds.RUNTIME_KEY_SHARED else workspaceId)

    private fun cancelByKey(key: String): Boolean = synchronized(jobs) {
        val job = jobs[key]?.takeIf { it.isActive } ?: return false
        job.cancel(CancellationException("Rootfs install cancelled"))
        true
    }

    fun dismissShared() = dismiss(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED)

    /** Clears a failed state once the user has seen it. */
    fun dismiss(key: String) {
        _states.update { states ->
            if (states[key]?.installing == true) states else states - key
        }
    }
}

package me.rerere.rikkihub.data.workspace

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.book.history.BookHistory
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.ssh.FolderBaseline
import me.rerere.workspace.ssh.FolderDownloadReport
import me.rerere.workspace.ssh.FolderTransferException
import me.rerere.workspace.ssh.FolderTransferProgress
import me.rerere.workspace.ssh.PushbackMode
import me.rerere.workspace.ssh.PushbackPlan
import me.rerere.workspace.ssh.PushbackResult
import me.rerere.workspace.ssh.SshConnectionPool
import me.rerere.workspace.ssh.SshFolderTransfer
import me.rerere.workspace.ssh.SshTarget
import me.rerere.workspace.ssh.SyncedBookSshBackend
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.coroutines.coroutineContext
import kotlin.uuid.Uuid

private const val TAG = "WorkspaceLocalConversion"

/** One workspace's conversion or sync-back task, as both the App and the Web page see it. */
@Serializable
data class WorkspaceTransferState(
    val workspaceId: String,
    val kind: Kind,
    val status: Status,
    val phase: FolderTransferProgress.Phase? = null,
    val doneFiles: Int = 0,
    val totalFiles: Int = 0,
    val doneBytes: Long = 0,
    val totalBytes: Long = 0,
    val currentPath: String? = null,
    /** Why the task stopped: one of the `ERROR_` codes, or an error message. */
    val error: String? = null,
    val requiredBytes: Long = 0,
    val conversion: ConversionReport? = null,
    val pushback: PushbackReport? = null,
) {
    @Serializable
    enum class Kind { CONVERT, PUSHBACK }

    /** STOPPED keeps what was done (staging tree, or the baseline so far): starting again resumes. */
    @Serializable
    enum class Status { RUNNING, STOPPED, DONE }

    companion object {
        const val ERROR_CANCELLED = "cancelled"
        const val ERROR_CONNECTION_LOST = "connection_lost"
        const val ERROR_NO_SPACE = "no_space"
        const val ERROR_REMOTE_ROOT_MISSING = "remote_root_missing"
        const val ERROR_CONFIG_CHANGED = "config_changed"
    }
}

@Serializable
data class ConversionReport(
    val downloadedFiles: Int,
    val skipped: Map<String, String>,
    val vanished: List<String>,
    val stillChanging: List<String>,
    val failed: Map<String, String>,
    /** Name of the workspace the phone's earlier content was saved to, if there was any. */
    val savedAsideName: String? = null,
)

@Serializable
data class PushbackReport(
    val mode: PushbackMode,
    val outcomes: List<PushbackOutcomeDto>,
    val failedCount: Int,
    val uncheckedCount: Int,
    val reconnected: Boolean,
)

@Serializable
data class PushbackOutcomeDto(
    val path: String,
    val action: String,
    val status: String,
    val reason: String? = null,
    val conflictCopy: String? = null,
)

@Serializable
data class ConversionPreflight(
    val fileCount: Int,
    val totalBytes: Long,
    val topLevelBytes: Map<String, Long>,
    val skippedCount: Int,
    val nodeModulesDirs: List<String>,
    val freeBytes: Long,
    /** Files the phone already holds for this workspace (saved aside as a new workspace on conversion). */
    val existingLocalFiles: Int,
    val bookMode: Boolean,
    /** An earlier conversion left a staging tree: starting resumes it. */
    val resumable: Boolean,
)

@Serializable
data class PushbackPreview(
    val previewId: String,
    val mode: PushbackMode,
    val items: List<PushbackItemDto>,
)

@Serializable
data class PushbackItemDto(
    val id: String,
    val path: String,
    val action: String,
    val localSize: Long? = null,
    val localMtimeMs: Long? = null,
    val remoteSize: Long? = null,
    val remoteMtimeSec: Long? = null,
)

class WorkspaceTransferAlreadyRunningException : IllegalStateException("A conversion or sync is already running for this workspace")

class WorkspacePreviewExpiredException : IllegalStateException("The sync preview expired, preview again")

/**
 * "Convert to local" and "sync back to PC" for SSH workspaces (`docs/工作区转为本地与局域网同步-2026-12-08/01-转为本地.md`).
 *
 * Conversion downloads the PC folder into `<root>/convert-staging/` while the workspace keeps working on the PC, then
 * switches inside [WorkspaceRepository.publishRemoteConfigChange]: one last catch-up, the phone's earlier content moves
 * to a new "(before conversion)" workspace, the download becomes `files/` (and a book's history comes along), and the
 * download manifest stays as `convert-baseline.json`. Sync back compares that baseline, the phone and the PC.
 */
class WorkspaceLocalConversion(
    private val repository: WorkspaceRepository,
    /** The saved PC connection, also for a workspace no longer bound to it (A2 keeps it); null when none is saved. */
    private val storedTarget: suspend (workspaceId: String) -> SshTarget?,
    private val pool: SshConnectionPool,
    private val transfer: SshFolderTransfer,
    private val manager: WorkspaceManager,
    private val syncedBook: SyncedBookSshBackend,
    private val bookHistory: BookHistory,
    private val scope: CoroutineScope,
    /** "<name> (before conversion)" in the UI language. */
    private val asideName: (String) -> String,
    /** Holds the process in the foreground while a task runs (`dataSync` service). */
    private val keepAlive: (workspaceId: String) -> AutoCloseable = { AutoCloseable {} },
) {
    private val _states = MutableStateFlow<Map<String, WorkspaceTransferState>>(emptyMap())
    val states: StateFlow<Map<String, WorkspaceTransferState>> = _states.asStateFlow()

    private val jobs = HashMap<String, Job>()

    private class PendingPreview(val workspaceId: String, val plan: PushbackPlan, val target: SshTarget)

    /** Latest preview per workspace: starting a sync needs the preview the user confirmed. */
    private val previews = HashMap<String, Pair<String, PendingPreview>>()

    fun state(workspaceId: String): WorkspaceTransferState? = _states.value[workspaceId]

    /** Whether [workspace] was converted to local and can be synced back (it keeps a baseline). */
    fun hasBaseline(workspace: WorkspaceEntity): Boolean = !workspace.remoteEnabled && baselineFile(workspace.root).isFile

    fun hasUnboundLocalFiles(workspace: WorkspaceEntity): Boolean =
        !workspace.remoteEnabled && !manager.filesDir(workspace.root).list().isNullOrEmpty()

    // ---- conversion ------------------------------------------------------------------------------------------------

    suspend fun preflight(workspaceId: String): ConversionPreflight = withContext(Dispatchers.IO) {
        val workspace = requireWorkspace(workspaceId)
        require(workspace.remoteEnabled) { "Workspace is not bound to a PC" }
        val result = transfer.preflight(requireTarget(workspaceId))
        ConversionPreflight(
            fileCount = result.fileCount,
            totalBytes = result.totalBytes,
            topLevelBytes = result.topLevelBytes,
            skippedCount = result.skipped.size,
            nodeModulesDirs = result.nodeModulesDirs,
            freeBytes = freeSpace(workspace.root),
            existingLocalFiles = manager.filesDir(workspace.root).walkTopDown().count { it.isFile },
            bookMode = workspace.bookMode,
            resumable = manifestFile(workspace.root).isFile,
        )
    }

    fun startConversion(workspaceId: String, excludeNodeModules: Boolean): WorkspaceTransferState =
        launchTask(workspaceId, WorkspaceTransferState.Kind.CONVERT) { report ->
            val workspace = requireWorkspace(workspaceId)
            require(workspace.remoteEnabled) { "Workspace is not bound to a PC" }
            val root = workspace.root
            val target = requireTarget(workspaceId)
            val ctx = coroutineContext
            transfer.downloadToStaging(
                target = target,
                stagingFiles = stagingFilesDir(root),
                manifestFile = manifestFile(root),
                tempDir = stagingTempDir(root),
                excludeNodeModules = excludeNodeModules,
                freeBytes = { freeSpace(root) },
                onProgress = report,
                checkCancelled = { ctx.ensureActive() },
            )
            // The book's history beside the mirror catches up with the PC before it moves.
            if (workspace.bookMode) syncedBook.pull(root)
            var outcome: ConversionReport? = null
            val published = repository.publishRemoteConfigChange(workspaceId, enabled = false) { current ->
                if (requireTarget(workspaceId) != target) {
                    discardStaging(root)
                    throw ConversionConfigChangedException()
                }
                // The gate is sealed: nothing in the App writes to the PC any more, so this last pass is final.
                val final = transfer.downloadToStaging(
                    target = target,
                    stagingFiles = stagingFilesDir(root),
                    manifestFile = manifestFile(root),
                    tempDir = stagingTempDir(root),
                    excludeNodeModules = excludeNodeModules,
                    freeBytes = { Long.MAX_VALUE },
                    catchUpRounds = 0,
                )
                outcome = commitConversion(current, final)
            }
            if (!published) throw NoSuchElementException("Workspace not found: $workspaceId")
            WorkspaceTransferState(workspaceId, WorkspaceTransferState.Kind.CONVERT, WorkspaceTransferState.Status.DONE, conversion = outcome)
        }

    /** Drops an unfinished conversion's staging tree (the "abandon conversion" button). */
    suspend fun abandonConversion(workspaceId: String) {
        cancelAndJoin(workspaceId)
        val workspace = repository.getById(workspaceId) ?: return
        withContext(Dispatchers.IO) { discardStaging(workspace.root) }
        _states.update { it - workspaceId }
    }

    /**
     * Runs inside the publication gate: every step is undone if a later one fails, so the workspace either stays bound to
     * the PC with its phone content untouched, or ends up local with all of it moved.
     */
    private suspend fun commitConversion(workspace: WorkspaceEntity, download: FolderDownloadReport): ConversionReport {
        val root = workspace.root
        val dir = workspaceDir(root)
        val files = manager.filesDir(root)
        val history = File(dir, HISTORY_DIR)
        val mirrorHistory = File(syncedBook.filesDir(root).parentFile, HISTORY_DIR)
        val moves = ArrayDeque<Pair<File, File>>()
        fun move(from: File, to: File) {
            to.parentFile?.mkdirs()
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
            moves.addFirst(from to to)
        }
        bookHistory.flush(workspace.id)
        var aside: WorkspaceEntity? = null
        try {
            val hasPhoneContent = files.list()?.isNotEmpty() == true || history.exists()
            if (hasPhoneContent) {
                // The new workspace's row exists before anything moves: if inserting fails, nothing has moved.
                aside = repository.create(
                    name = uniqueName(asideName(workspace.name)),
                    mode = workspace.mode,
                    bookPromptLanguage = me.rerere.rikkihub.data.ai.tools.BookPromptLanguage.of(workspace.bookPromptLanguage),
                    codemodeMode = workspace.resolvedCodemodeMode,
                    codemodeApproval = workspace.resolvedCodemodeApproval,
                )
                val asideFiles = manager.filesDir(aside.root)
                asideFiles.deleteRecursively()
                if (files.exists()) move(files, asideFiles)
                if (history.exists()) move(history, File(workspaceDir(aside.root), HISTORY_DIR))
            } else {
                files.delete()
            }
            move(stagingFilesDir(root), files)
            if (workspace.bookMode && mirrorHistory.exists()) move(mirrorHistory, history)
            download.baseline.writeTo(baselineFile(root))
        } catch (t: Throwable) {
            moves.forEach { (from, to) -> runCatching { Files.move(to.toPath(), from.toPath(), StandardCopyOption.ATOMIC_MOVE) } }
            files.mkdirs()
            baselineFile(root).delete()
            aside?.let { runCatching { repository.delete(it.id) } }
            throw t
        }
        bookHistory.forget(workspace.id)
        if (workspace.bookMode) runCatching { syncedBook.deleteMirror(root) }
        runCatching { stagingDir(root).deleteRecursively() }
        pool.evict(root)
        return ConversionReport(
            downloadedFiles = download.baseline.entries.count { !it.value.isDirectory },
            skipped = download.baseline.skipped.mapValues { it.value.name },
            vanished = download.vanished,
            stillChanging = download.stillChanging,
            failed = download.failed,
            savedAsideName = aside?.name,
        )
    }

    // ---- sync back -------------------------------------------------------------------------------------------------

    /** Quick phone-only check behind "Reconnect to PC": did anything change since the conversion or the last sync? */
    suspend fun hasLocalChanges(workspaceId: String): Boolean = withContext(Dispatchers.IO) {
        val workspace = requireWorkspace(workspaceId)
        val baseline = FolderBaseline.readOrNull(baselineFile(workspace.root)) ?: return@withContext false
        transfer.hasLocalChanges(manager.filesDir(workspace.root), baseline)
    }

    suspend fun previewPushback(workspaceId: String, mode: PushbackMode): PushbackPreview = withContext(Dispatchers.IO) {
        val workspace = requireWorkspace(workspaceId)
        require(!workspace.remoteEnabled) { "Workspace is still bound to the PC" }
        if (jobs[workspaceId]?.isActive == true) throw WorkspaceTransferAlreadyRunningException()
        val target = requireTarget(workspaceId)
        val root = workspace.root
        val plan = transfer.planPushback(
            target = target,
            filesDir = manager.filesDir(root),
            baseline = FolderBaseline.readOrNull(baselineFile(root)),
            mode = mode,
            tempDir = pushbackTempDir(root).apply { mkdirs() },
        )
        val previewId = Uuid.random().toString()
        synchronized(previews) { previews[workspaceId] = previewId to PendingPreview(workspaceId, plan, target) }
        PushbackPreview(
            previewId = previewId,
            mode = mode,
            items = plan.items.map {
                PushbackItemDto(it.id, it.path, it.action.name, it.localSize, it.localMtimeMs, it.remoteSize, it.remoteMtimeSec)
            },
        )
    }

    /**
     * Carries out the confirmed preview, minus [unchecked] item ids. In [PushbackMode.SYNC_AND_RECONNECT] the workspace is
     * rebound to the PC only if no checked item failed; the phone copy is dropped only if nothing was left unchecked.
     */
    fun startPushback(workspaceId: String, previewId: String, unchecked: Set<String>): WorkspaceTransferState {
        val pending = synchronized(previews) {
            previews[workspaceId]?.takeIf { it.first == previewId }?.second?.also { previews.remove(workspaceId) }
        } ?: throw WorkspacePreviewExpiredException()
        return launchTask(workspaceId, WorkspaceTransferState.Kind.PUSHBACK) { report ->
            val workspace = requireWorkspace(workspaceId)
            require(!workspace.remoteEnabled) { "Workspace is still bound to the PC" }
            val root = workspace.root
            val ctx = coroutineContext
            val result = transfer.executePushback(
                target = pending.target,
                filesDir = manager.filesDir(root),
                tempDir = pushbackTempDir(root).apply { mkdirs() },
                plan = pending.plan,
                unchecked = unchecked,
                baselineFile = baselineFile(root),
                onProgress = report,
                checkCancelled = { ctx.ensureActive() },
            )
            runCatching { pushbackTempDir(root).deleteRecursively() }
            val reconnect = pending.plan.mode == PushbackMode.SYNC_AND_RECONNECT && result.failedCount == 0
            if (reconnect) reconnect(workspaceId, discardLocalCopy = result.uncheckedCount == 0)
            WorkspaceTransferState(
                workspaceId, WorkspaceTransferState.Kind.PUSHBACK, WorkspaceTransferState.Status.DONE,
                pushback = result.toReport(pending.plan.mode, reconnect),
            )
        }
    }

    /**
     * Rebinds a converted workspace to its PC. With [discardLocalCopy] (the PC already has everything) a standard
     * workspace drops its phone copy and baseline, and a book moves its files and history back as the mirror's starting
     * point; otherwise both stay, and the next conversion saves them aside.
     */
    suspend fun reconnect(workspaceId: String, discardLocalCopy: Boolean) {
        if (repository.getById(workspaceId) == null) throw NoSuchElementException("Workspace not found: $workspaceId")
        val published = repository.publishRemoteConfigChange(workspaceId, enabled = true) { ws ->
            requireTarget(workspaceId)
            pool.evict(ws.root)
            if (!discardLocalCopy) return@publishRemoteConfigChange
            val files = manager.filesDir(ws.root)
            if (ws.bookMode) {
                bookHistory.flush(ws.id)
                syncedBook.deleteMirror(ws.root)
                val mirrorFiles = syncedBook.filesDir(ws.root)
                mirrorFiles.parentFile?.mkdirs()
                Files.move(files.toPath(), mirrorFiles.toPath(), StandardCopyOption.ATOMIC_MOVE)
                val history = File(workspaceDir(ws.root), HISTORY_DIR)
                if (history.exists()) {
                    Files.move(history.toPath(), File(mirrorFiles.parentFile, HISTORY_DIR).toPath(), StandardCopyOption.ATOMIC_MOVE)
                }
                bookHistory.forget(ws.id)
            } else {
                files.deleteRecursively()
            }
            files.mkdirs()
            baselineFile(ws.root).delete()
        }
        if (!published) throw NoSuchElementException("Workspace not found: $workspaceId")
    }

    // ---- tasks -----------------------------------------------------------------------------------------------------

    fun cancel(workspaceId: String) {
        synchronized(jobs) { jobs[workspaceId] }?.cancel()
    }

    /** Workspace deletion: stop its task; the staging tree goes away with the workspace directory. */
    suspend fun forget(workspaceId: String) {
        cancelAndJoin(workspaceId)
        synchronized(previews) { previews.remove(workspaceId) }
        _states.update { it - workspaceId }
    }

    fun clearFinished(workspaceId: String) {
        _states.update { states -> if (states[workspaceId]?.status == WorkspaceTransferState.Status.RUNNING) states else states - workspaceId }
    }

    private suspend fun cancelAndJoin(workspaceId: String) {
        synchronized(jobs) { jobs[workspaceId] }?.let { job ->
            job.cancel()
            job.join()
        }
    }

    private fun launchTask(
        workspaceId: String,
        kind: WorkspaceTransferState.Kind,
        body: suspend (report: (FolderTransferProgress) -> Unit) -> WorkspaceTransferState,
    ): WorkspaceTransferState {
        val initial = WorkspaceTransferState(workspaceId, kind, WorkspaceTransferState.Status.RUNNING, FolderTransferProgress.Phase.SCANNING)
        synchronized(jobs) {
            if (jobs[workspaceId]?.isActive == true) throw WorkspaceTransferAlreadyRunningException()
            _states.update { it + (workspaceId to initial) }
            val job = scope.launch(Dispatchers.IO) {
                val report: (FolderTransferProgress) -> Unit = { progress ->
                    _states.update { states ->
                        val current = states[workspaceId] ?: return@update states
                        states + (workspaceId to current.copy(
                            phase = progress.phase,
                            doneFiles = progress.doneFiles,
                            totalFiles = progress.totalFiles,
                            doneBytes = progress.doneBytes,
                            totalBytes = progress.totalBytes,
                            currentPath = progress.currentPath,
                        ))
                    }
                }
                val final = try {
                    keepAlive(workspaceId).use { body(report) }
                } catch (e: CancellationException) {
                    stopped(workspaceId, kind, WorkspaceTransferState.ERROR_CANCELLED)
                } catch (e: FolderTransferException) {
                    Log.w(TAG, "Transfer stopped: ${e.reason}", e)
                    stopped(
                        workspaceId, kind,
                        when (e.reason) {
                            FolderTransferException.Reason.CONNECTION_LOST -> WorkspaceTransferState.ERROR_CONNECTION_LOST
                            FolderTransferException.Reason.NO_SPACE -> WorkspaceTransferState.ERROR_NO_SPACE
                            FolderTransferException.Reason.REMOTE_ROOT_MISSING -> WorkspaceTransferState.ERROR_REMOTE_ROOT_MISSING
                        },
                        requiredBytes = e.requiredBytes,
                    )
                } catch (e: ConversionConfigChangedException) {
                    stopped(workspaceId, kind, WorkspaceTransferState.ERROR_CONFIG_CHANGED)
                } catch (e: Exception) {
                    Log.e(TAG, "Transfer failed", e)
                    stopped(workspaceId, kind, e.message ?: e.javaClass.simpleName)
                }
                _states.update { it + (workspaceId to final) }
                synchronized(jobs) { if (jobs[workspaceId] === coroutineContext[Job]) jobs.remove(workspaceId) }
            }
            jobs[workspaceId] = job
        }
        return initial
    }

    private fun stopped(workspaceId: String, kind: WorkspaceTransferState.Kind, error: String, requiredBytes: Long = 0): WorkspaceTransferState {
        val current = _states.value[workspaceId]
        return (current ?: WorkspaceTransferState(workspaceId, kind, WorkspaceTransferState.Status.STOPPED))
            .copy(status = WorkspaceTransferState.Status.STOPPED, error = error, requiredBytes = requiredBytes)
    }

    private class ConversionConfigChangedException : IllegalStateException("The PC connection settings changed during the conversion")

    // ---- helpers ---------------------------------------------------------------------------------------------------

    private suspend fun requireWorkspace(id: String): WorkspaceEntity =
        repository.getById(id) ?: throw NoSuchElementException("Workspace not found: $id")

    private suspend fun requireTarget(workspaceId: String): SshTarget =
        storedTarget(workspaceId) ?: throw IllegalStateException("No PC connection saved for this workspace")

    private suspend fun uniqueName(base: String): String {
        if (!repository.isNameTaken(base, excludeId = null)) return base
        var n = 2
        while (repository.isNameTaken("$base $n", excludeId = null)) n++
        return "$base $n"
    }

    private fun discardStaging(root: String) {
        stagingDir(root).deleteRecursively()
    }

    private fun workspaceDir(root: String) = manager.workspaceDir(root)

    /** A workspace created bound to a PC may have no directory yet, and a missing directory reports 0 usable bytes. */
    private fun freeSpace(root: String): Long =
        generateSequence(workspaceDir(root)) { it.parentFile }.first { it.exists() }.usableSpace
    private fun stagingDir(root: String) = File(workspaceDir(root), STAGING_DIR)
    private fun stagingFilesDir(root: String) = File(stagingDir(root), "files")
    private fun stagingTempDir(root: String) = File(stagingDir(root), "tmp")
    private fun manifestFile(root: String) = File(stagingDir(root), "manifest.json")
    private fun baselineFile(root: String) = File(workspaceDir(root), BASELINE_FILE)
    private fun pushbackTempDir(root: String) = File(workspaceDir(root), PUSHBACK_TEMP_DIR)

    private fun PushbackResult.toReport(mode: PushbackMode, reconnected: Boolean) = PushbackReport(
        mode = mode,
        outcomes = outcomes.map {
            PushbackOutcomeDto(it.item.path, it.item.action.name, it.status.name, it.reason, it.conflictCopy)
        },
        failedCount = failedCount,
        uncheckedCount = uncheckedCount,
        reconnected = reconnected,
    )

    companion object {
        private const val STAGING_DIR = "convert-staging"
        private const val BASELINE_FILE = "convert-baseline.json"
        private const val PUSHBACK_TEMP_DIR = "pushback-tmp"
        private const val HISTORY_DIR = "history"
    }
}

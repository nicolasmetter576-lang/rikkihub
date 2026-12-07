package me.rerere.rikkihub.data.sync

import android.content.Context
import android.os.StatFs
import android.util.Log
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.db.SQLiteConfiguration
import me.rerere.rikkihub.data.event.AppEvent
import me.rerere.rikkihub.data.event.AppEventBus
import me.rerere.rikkihub.utils.fileSizeToString
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "LocalSnapshotService"

sealed interface LocalSnapshotRunResult {
    data class Created(val entry: LocalSnapshotEntry, val prunedCount: Int) : LocalSnapshotRunResult
    data class Skipped(val reason: LocalSnapshotSkipReason) : LocalSnapshotRunResult
    data class Failed(val message: String) : LocalSnapshotRunResult
}

class InsufficientSnapshotSpaceException(
    val availableBytes: Long,
    val requiredWithFloorBytes: Long,
    message: String = "Insufficient free storage for snapshot",
) : Exception(message)

class LocalSnapshotService(
    private val context: Context,
    private val backupManager: BackupManager,
    private val store: LocalSnapshotStore,
    private val stateStore: BackupDeviceStateStore,
    private val isBusy: () -> LocalSnapshotSkipReason? = { null },
) {
    private val mutex = Mutex()

    private fun liveDatabaseFile(): File = context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME)
    private fun liveSettingsFile(): File = context.preferencesDataStoreFile("settings")
    private fun liveDatabaseBytes(dbFile: File): Long {
        val db = if (dbFile.isFile) dbFile.length() else 0L
        val wal = File(dbFile.path + "-wal").let { if (it.isFile) it.length() else 0L }
        return db + wal
    }

    internal fun readLiveFingerprint(): SnapshotChangeFingerprint =
        SnapshotChangeFingerprint.read(liveDatabaseFile(), liveSettingsFile())

    /**
     * 空闲 `wal_checkpoint(TRUNCATE)` 将 WAL 物理页折叠回主库后调用：
     * 仅当执行前快照指纹已处于 `UNCHANGED`（与 [expectedLastFingerprint] 一致）、折叠后 WAL 为空、
     * 未发生设置变动，且调用方的 [verifyUnchangedAfterRead] 确认折叠期间无并发 DB 写入时，
     * 才将锚点指纹更新为折叠后的新 `stat` 指纹，避免纯 WAL 归并误触发冗余自动快照。
     */
    suspend fun reanchorUnchangedFingerprint(
        expectedLastFingerprint: String? = stateStore.state.value.snapshotRunState.lastFingerprint,
        verifyUnchangedAfterRead: () -> Boolean = { true },
    ): Boolean {
        if (expectedLastFingerprint.isNullOrBlank()) return false
        if (!mutex.tryLock()) return false
        try {
            val previousDecoded = SnapshotChangeFingerprint.decode(expectedLastFingerprint) ?: return false
            if (stateStore.state.value.snapshotRunState.lastFingerprint != expectedLastFingerprint) {
                return false
            }
            val refreshed = withContext(Dispatchers.IO) { readLiveFingerprint() }
            if (refreshed.dbBytes < 0 || refreshed.walBytes != 0L || refreshed.settingsBytes < 0) {
                return false
            }
            if (refreshed.settingsBytes != previousDecoded.settingsBytes ||
                refreshed.settingsModified != previousDecoded.settingsModified
            ) {
                return false
            }
            val stillUnchanged = withContext(Dispatchers.IO) { verifyUnchangedAfterRead() }
            if (!stillUnchanged) return false
            var anchored = false
            stateStore.update { current ->
                if (current.snapshotRunState.lastFingerprint != expectedLastFingerprint) {
                    current
                } else {
                    anchored = true
                    current.copy(
                        snapshotRunState = current.snapshotRunState.copy(
                            lastFingerprint = refreshed.encode(),
                        )
                    )
                }
            }
            return anchored
        } finally {
            mutex.unlock()
        }
    }

    suspend fun list(): List<LocalSnapshotEntry> = withContext(Dispatchers.IO) {
        store.list()
    }

    suspend fun findById(id: String): LocalSnapshotEntry? = withContext(Dispatchers.IO) {
        store.findById(id)
    }

    suspend fun setPinned(id: String, pinned: Boolean) = mutex.withLock {
        withContext(Dispatchers.IO) {
            store.setPinned(id, pinned)
        }
    }

    suspend fun delete(id: String) = mutex.withLock {
        withContext(Dispatchers.IO) {
            store.delete(id)
        }
    }

    suspend fun pruneNow(nowMillis: Long = System.currentTimeMillis()): List<LocalSnapshotEntry> = mutex.withLock {
        withContext(Dispatchers.IO) {
            store.prune(stateStore.state.value.snapshotConfig, nowMillis)
        }
    }

    /** Opens the snapshot source stream under [mutex] so concurrent delete/prune cannot race before fd acquisition. */
    suspend fun <T> withOpenSnapshotStream(id: String, block: suspend (InputStream) -> T): T {
        val stream = mutex.withLock {
            withContext(Dispatchers.IO) {
                val entry = store.findById(id)
                    ?: throw IllegalStateException("Snapshot not found: $id")
                FileInputStream(entry.file)
            }
        }
        return stream.use { block(it) }
    }

    suspend fun runIfDue(nowMillis: Long = System.currentTimeMillis()): LocalSnapshotRunResult {
        if (!mutex.tryLock()) {
            return LocalSnapshotRunResult.Skipped(LocalSnapshotSkipReason.BUSY)
        }
        try {
            val deviceState = stateStore.state.value
            val config = deviceState.snapshotConfig
            val runState = deviceState.snapshotRunState

            val dbFile = liveDatabaseFile()
            val dbBytes = liveDatabaseBytes(dbFile)

            val dueSkip = LocalSnapshotSchedule.dueSkipReason(
                nowMillis = nowMillis,
                config = config,
                state = runState,
                databaseBytes = dbBytes,
            )
            if (dueSkip != null) {
                return LocalSnapshotRunResult.Skipped(dueSkip)
            }

            val firstObserved = runState.firstObservedAtMillis
            if (firstObserved == null) {
                stateStore.update { current ->
                    current.copy(
                        snapshotRunState = current.snapshotRunState.copy(
                            firstObservedAtMillis = nowMillis,
                            lastSkipReason = LocalSnapshotSkipReason.NOT_DUE,
                        )
                    )
                }
                return LocalSnapshotRunResult.Skipped(LocalSnapshotSkipReason.NOT_DUE)
            }
            if (runState.lastSuccessAtMillis == null &&
                firstObserved <= nowMillis &&
                nowMillis - firstObserved < LocalSnapshotSchedule.INITIAL_GRACE_MS
            ) {
                return LocalSnapshotRunResult.Skipped(LocalSnapshotSkipReason.NOT_DUE)
            }

            val externalBusy = isBusy()
            if (externalBusy != null) {
                recordSkip(externalBusy)
                return LocalSnapshotRunResult.Skipped(externalBusy)
            }

            val preFingerprint = withContext(Dispatchers.IO) {
                SnapshotChangeFingerprint.read(dbFile, liveSettingsFile())
            }
            val lastFingerprint = SnapshotChangeFingerprint.decode(runState.lastFingerprint)
            if (preFingerprint.matches(lastFingerprint)) {
                recordSkip(LocalSnapshotSkipReason.UNCHANGED)
                return LocalSnapshotRunResult.Skipped(LocalSnapshotSkipReason.UNCHANGED)
            }

            val availableBytes = availableNoBackupBytes()
            val requiredWithFloor = LocalSnapshotSchedule.estimatedRequiredBytes(dbBytes) +
                LocalSnapshotSchedule.FREE_SPACE_FLOOR_BYTES
            if (availableBytes != null && availableBytes < requiredWithFloor) {
                recordSkip(LocalSnapshotSkipReason.INSUFFICIENT_SPACE)
                return LocalSnapshotRunResult.Skipped(LocalSnapshotSkipReason.INSUFFICIENT_SPACE)
            }

            return try {
                val (entry, pruned) = takeLocked(
                    origin = LocalSnapshotOrigin.AUTOMATIC,
                    pinned = false,
                    prune = true,
                    nowMillis = nowMillis,
                    recordedPreFingerprint = preFingerprint,
                )
                LocalSnapshotRunResult.Created(entry, pruned.size)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                Log.e(TAG, "Automatic local snapshot failed", e)
                val message = e.message?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName
                stateStore.update { current ->
                    current.copy(
                        snapshotRunState = current.snapshotRunState.copy(
                            lastFailureAtMillis = nowMillis,
                            lastFailureMessage = message,
                            failureStreak = current.snapshotRunState.failureStreak + 1,
                            lastSkipReason = null,
                        )
                    )
                }
                LocalSnapshotRunResult.Failed(message)
            }
        } finally {
            mutex.unlock()
        }
    }

    suspend fun take(
        origin: LocalSnapshotOrigin,
        pinned: Boolean = false,
        prune: Boolean = origin != LocalSnapshotOrigin.BEFORE_RESTORE,
        nowMillis: Long = System.currentTimeMillis(),
    ): LocalSnapshotEntry {
        mutex.lock()
        try {
            val dbFile = liveDatabaseFile()
            val dbBytes = liveDatabaseBytes(dbFile)
            val availableBytes = availableNoBackupBytes()
            val requiredWithFloor = LocalSnapshotSchedule.estimatedRequiredBytes(dbBytes) +
                LocalSnapshotSchedule.FREE_SPACE_FLOOR_BYTES
            if (availableBytes != null && availableBytes < requiredWithFloor) {
                throw InsufficientSnapshotSpaceException(
                    availableBytes = availableBytes,
                    requiredWithFloorBytes = requiredWithFloor,
                    message = context.getString(R.string.backup_snapshot_insufficient_space),
                )
            }

            val preFingerprint = if (origin != LocalSnapshotOrigin.BEFORE_RESTORE) {
                withContext(Dispatchers.IO) {
                    SnapshotChangeFingerprint.read(dbFile, liveSettingsFile())
                }
            } else {
                null
            }
            val (entry, _) = takeLocked(
                origin = origin,
                pinned = pinned,
                prune = prune,
                nowMillis = nowMillis,
                recordedPreFingerprint = preFingerprint,
            )
            return entry
        } finally {
            mutex.unlock()
        }
    }

    /**
     * 恢复前自动留底：活库非空时强制留底并 Fail-Closed（失败则抛异常阻止继续恢复）；
     * 全新空库则跳过并返回 null。
     */
    suspend fun createBeforeRestoreIfNonEmpty(): LocalSnapshotEntry? {
        if (!backupManager.hasLiveData()) return null
        return take(
            origin = LocalSnapshotOrigin.BEFORE_RESTORE,
            pinned = true,
            prune = false,
        )
    }

    suspend fun stageUndoRestore(snapshotId: String) = mutex.withLock {
        val entry = withContext(Dispatchers.IO) { store.findById(snapshotId) }
            ?: throw IllegalStateException("Pre-restore snapshot not found: $snapshotId")
        backupManager.stageRestore(
            archive = entry.file,
            includeDatabase = true,
            includeFiles = false,
            metadata = RestoreMetadata(
                source = RestoreSource.UNDO,
                sourceDisplayName = entry.id,
                preRestoreSnapshotId = null,
                archiveAppVersionName = entry.appVersionName,
                archiveDatabaseVersion = entry.databaseSchemaVersion,
            ),
        )
    }

    private suspend fun takeLocked(
        origin: LocalSnapshotOrigin,
        pinned: Boolean,
        prune: Boolean,
        nowMillis: Long,
        recordedPreFingerprint: SnapshotChangeFingerprint?,
    ): Pair<LocalSnapshotEntry, List<LocalSnapshotEntry>> = withContext(Dispatchers.IO) {
        store.sweepIncomplete()
        val prepared = backupManager.createSnapshotArchive()
        val entry = try {
            currentCoroutineContext().ensureActive()
            // Once we commit to publishing the archive on disk, publish + run-state bookkeeping must complete
            // together without skipping stateStore.update on coroutine cancellation.
            withContext(NonCancellable) {
                val published = store.publish(
                    preparedZip = prepared.file,
                    createdAtMillis = nowMillis,
                    origin = origin,
                    pinned = pinned,
                    conversationCount = prepared.conversationCount,
                    messageNodeCount = prepared.messageNodeCount,
                    appVersionName = prepared.appVersionName,
                    appVersionCode = prepared.appVersionCode,
                    databaseSchemaVersion = prepared.databaseSchemaVersion,
                )
                if (recordedPreFingerprint != null) {
                    stateStore.update { current ->
                        current.copy(
                            snapshotRunState = current.snapshotRunState.copy(
                                lastSuccessAtMillis = nowMillis,
                                lastFailureAtMillis = null,
                                lastFailureMessage = null,
                                failureStreak = 0,
                                lastSkipReason = null,
                                // 保存拍照前的指纹，拍照期间的新写入下轮仍能被察觉
                                lastFingerprint = recordedPreFingerprint.encode(),
                            )
                        )
                    }
                }
                published
            }
        } finally {
            prepared.file.delete()
        }
        val pruned = if (prune) {
            withContext(NonCancellable) {
                runCatching {
                    store.prune(stateStore.state.value.snapshotConfig, nowMillis)
                }.onFailure {
                    Log.w(TAG, "Local snapshot prune failed after publish", it)
                }.getOrDefault(emptyList())
            }
        } else {
            emptyList()
        }
        entry to pruned
    }

    private suspend fun recordSkip(reason: LocalSnapshotSkipReason) {
        stateStore.update { current ->
            current.copy(
                snapshotRunState = current.snapshotRunState.copy(lastSkipReason = reason)
            )
        }
    }

    private fun availableNoBackupBytes(): Long? = runCatching {
        val dir = context.noBackupFilesDir
        if (!dir.exists()) dir.mkdirs()
        StatFs(dir.absolutePath).availableBytes
    }.getOrNull()
}

/**
 * 监听 ProcessLifecycleOwner 在前台窗口期触发自动本地快照：
 * 首次进入延迟 8 秒、热切回前台延迟 3 秒、最短检查间距 60 秒；切到后台只取消尚未进入执行阶段的等待任务。
 */
class LocalSnapshotScheduler internal constructor(
    private val appScope: CoroutineScope,
    private val service: LocalSnapshotService,
    private val stateStore: BackupDeviceStateStore,
    private val eventBus: AppEventBus,
    private val context: Context,
    private val launchDelayMs: Long = LAUNCH_DELAY_MS,
    private val resumeDelayMs: Long = RESUME_DELAY_MS,
    private val minimumCheckGapMs: Long = MINIMUM_CHECK_GAP_MS,
    private val elapsedRealtimeMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    constructor(
        appScope: AppScope,
        service: LocalSnapshotService,
        stateStore: BackupDeviceStateStore,
        eventBus: AppEventBus,
        context: Context,
    ) : this(
        appScope = appScope as CoroutineScope,
        service = service,
        stateStore = stateStore,
        eventBus = eventBus,
        context = context,
        launchDelayMs = LAUNCH_DELAY_MS,
        resumeDelayMs = RESUME_DELAY_MS,
        minimumCheckGapMs = MINIMUM_CHECK_GAP_MS,
        elapsedRealtimeMs = { android.os.SystemClock.elapsedRealtime() },
    )

    private val started = AtomicBoolean(false)
    private val scheduleLock = Any()
    private var hasLaunchedOnce = false
    private var inForeground = false
    private var delayJob: Job? = null
    private var runJob: Job? = null
    private var lastCheckElapsedMillis: Long = -minimumCheckGapMs

    fun start() {
        if (!started.compareAndSet(false, true)) return
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                onForegroundEntered()
            }

            override fun onStop(owner: LifecycleOwner) {
                onBackgroundEntered()
            }
        })
    }

    internal fun onForegroundEntered() {
        val delayMs = synchronized(scheduleLock) {
            inForeground = true
            if (!hasLaunchedOnce) {
                hasLaunchedOnce = true
                launchDelayMs
            } else {
                resumeDelayMs
            }
        }
        scheduleDelay(delayMs)
    }

    internal fun onBackgroundEntered() {
        val cancelledDelay = synchronized(scheduleLock) {
            inForeground = false
            delayJob.also { delayJob = null }
        }
        // Only cancel pending wait; an already-started runJob finishes its snapshot + state update safely.
        cancelledDelay?.cancel()
    }

    private fun scheduleDelay(delayMs: Long) {
        val oldDelay = synchronized(scheduleLock) {
            val prev = delayJob
            delayJob = appScope.launch {
                if (delayMs > 0L) delay(delayMs)
                val shouldLaunch = synchronized(scheduleLock) {
                    if (!inForeground || runJob?.isActive == true) {
                        false
                    } else {
                        val nowElapsed = elapsedRealtimeMs()
                        if (nowElapsed - lastCheckElapsedMillis < minimumCheckGapMs) {
                            false
                        } else {
                            lastCheckElapsedMillis = nowElapsed
                            true
                        }
                    }
                }
                if (!shouldLaunch) return@launch
                launchRun()
            }
            prev
        }
        oldDelay?.cancel()
    }

    private fun launchRun() {
        synchronized(scheduleLock) {
            if (runJob?.isActive == true) return
            val job = appScope.launch {
                when (val result = service.runIfDue()) {
                    is LocalSnapshotRunResult.Created -> {
                        if (stateStore.state.value.snapshotConfig.announceResult) {
                            eventBus.tryEmit(
                                AppEvent.BackupNotice(
                                    message = context.getString(
                                        R.string.backup_snapshot_auto_created,
                                        result.entry.bytes.fileSizeToString(),
                                    ),
                                    isError = false,
                                )
                            )
                        }
                    }
                    is LocalSnapshotRunResult.Failed -> {
                        // 连续失败链只在第一次弹出错误提示，备份页长期展示失败原因，避免每次切回前台反复打扰
                        if (stateStore.state.value.snapshotRunState.failureStreak == 1) {
                            eventBus.tryEmit(
                                AppEvent.BackupNotice(
                                    message = context.getString(
                                        R.string.backup_snapshot_auto_failed,
                                        result.message,
                                    ),
                                    isError = true,
                                )
                            )
                        }
                    }
                    is LocalSnapshotRunResult.Skipped -> Unit
                }
            }
            runJob = job
            job.invokeOnCompletion {
                synchronized(scheduleLock) {
                    if (runJob === job) runJob = null
                }
            }
        }
    }

    private companion object {
        const val LAUNCH_DELAY_MS = 8_000L
        const val RESUME_DELAY_MS = 3_000L
        const val MINIMUM_CHECK_GAP_MS = 60_000L
    }
}

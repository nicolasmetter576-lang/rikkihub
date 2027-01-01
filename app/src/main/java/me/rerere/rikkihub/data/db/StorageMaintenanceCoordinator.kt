package me.rerere.rikkihub.data.db

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import com.petterp.floatingx.core.FloatingX
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import io.requery.android.database.sqlite.SQLiteDatabase
import io.requery.android.database.sqlite.SQLiteDatabaseConfiguration
import me.rerere.rikkihub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkihub.data.db.dao.OperationReceiptDAO
import me.rerere.rikkihub.data.db.dao.UsageRecordDAO
import me.rerere.rikkihub.data.distill.DistillChunkCodec
import me.rerere.rikkihub.data.management.common.sha256Hex
import me.rerere.rikkihub.data.management.persistence.FileBackedManagementStore
import me.rerere.rikkihub.data.management.proposal.ProposalStatus
import me.rerere.rikkihub.data.management.recovery.ManagementRetentionPolicy
import me.rerere.rikkihub.data.management.runtime.ManagementRuntime
import me.rerere.rikkihub.data.sync.BackupDeviceStateStore
import me.rerere.rikkihub.data.sync.BackupManager
import me.rerere.rikkihub.data.sync.LocalSnapshotService
import me.rerere.rikkihub.data.sync.SnapshotChangeFingerprint
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.ui.floating.assistive.ASSISTIVE_OVERLAY_TAG
import me.rerere.rikkihub.ui.floating.assistive.AssistiveBallWindowController
import org.koin.core.Koin
import java.io.File

private const val TAG = "StorageMaintenance"

internal interface DataVersionObserver : AutoCloseable {
    fun readDataVersion(): Long?
}

/**
 * 数据库与管理目录后台低优维护协调器：
 * 1. [runPostRecoveryPruners]：在 `ManagementRuntime.ensureStarted()` 恢复对账完成后，统一保护未决提案并裁剪过期账本/快照；
 * 2. [runPassiveWalCheckpoint]：常态切后台时执行非阻塞 `PRAGMA wal_checkpoint(PASSIVE)` + `PRAGMA optimize`；
 * 3. [runTruncateWalCheckpointIfEligible]：WAL 超阈值且无生成/备份/悬浮球面板交互时，执行 `PRAGMA wal_checkpoint(TRUNCATE)` 并联动刷新未变快照锚点。
 */
object StorageMaintenanceCoordinator {
    internal const val DAY_MILLIS = 86_400_000L
    internal const val RECEIPT_RETENTION_MILLIS = 30L * DAY_MILLIS
    internal const val QUOTA_SNAPSHOT_RETENTION_MILLIS = 90L * DAY_MILLIS
    internal const val STYLE_UPDATE_RECEIPT_PRUNE_BATCH_SIZE = 32
    internal const val MAIN_WAL_TRUNCATE_THRESHOLD_BYTES = 8L * 1024 * 1024

    private val checkpointMutex = Mutex()
    private val prunerMutex = Mutex()

    /**
     * Opens a dedicated, write-free physical read-only SQLite connection so SQLite's `PRAGMA data_version`
     * contract reliably detects any commit made by Room's connection pool or another connection across TRUNCATE.
     */
    internal var openDataVersionObserver: (File) -> DataVersionObserver? = { dbFile ->
        if (!dbFile.isFile) {
            null
        } else {
            runCatching {
                val config = SQLiteDatabaseConfiguration(dbFile.absolutePath, SQLiteDatabase.OPEN_READONLY)
                val readOnlyDb = SQLiteDatabase.openDatabase(config, null, null)
                object : DataVersionObserver {
                    override fun readDataVersion(): Long? = runCatching {
                        readOnlyDb.query("PRAGMA data_version").use { cursor ->
                            if (cursor.moveToFirst() && cursor.columnCount >= 1) cursor.getLong(0) else null
                        }
                    }.getOrNull()

                    override fun close() {
                        runCatching { readOnlyDb.close() }
                    }
                }
            }.getOrNull()
        }
    }

    private val ACTIVE_PROPOSAL_STATUSES = setOf(
        ProposalStatus.PENDING_APPROVAL,
        ProposalStatus.APPROVED,
        ProposalStatus.APPLYING,
        ProposalStatus.NEEDS_RECOVERY,
    )

    suspend fun runPostRecoveryPruners(
        koin: Koin,
        nowMillis: Long = System.currentTimeMillis(),
    ) = withContext(Dispatchers.IO) {
        prunerMutex.withLock {
            val managementRuntime = koin.getOrNull<ManagementRuntime>()
            val managementStore = if (managementRuntime != null) {
                val ready = try {
                    managementRuntime.ensureStarted()
                    true
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Throwable) {
                    Log.w(TAG, "Skipping management-bound pruners because recovery did not complete", e)
                    false
                }
                if (ready) managementRuntime.store else null
            } else {
                koin.getOrNull<FileBackedManagementStore>()
            }

            if (managementRuntime == null || managementStore != null) {
                val protectedIds = managementStore?.let { collectProtectedProposalIds(it) }.orEmpty()
                val appDatabase = koin.getOrNull<AppDatabase>()
                val receiptDao = koin.getOrNull<OperationReceiptDAO>() ?: appDatabase?.operationReceiptDao()

                if (receiptDao != null) {
                    runIsolated("OperationReceiptDAO.pruneFinishedBefore") {
                        receiptDao.pruneFinishedBefore(
                            olderThan = nowMillis - RECEIPT_RETENTION_MILLIS,
                            protectedProposalIds = protectedIds,
                        )
                    }
                }

                if (managementStore != null) {
                    runIsolated("ManagementAuditLog.pruneBefore") {
                        managementStore.pruneBefore(
                            cutoffMillis = nowMillis - ManagementRetentionPolicy.AUDIT_DAYS * DAY_MILLIS,
                            protectedProposalIds = protectedIds,
                        )
                    }
                    runIsolated("FileBackedManagementStore.pruneExpiredRecyclePayloads") {
                        managementStore.pruneExpiredRecyclePayloads(
                            nowMillis = nowMillis,
                            protectedProposalIds = protectedIds,
                        )
                    }
                }
            }

            val appDatabase = koin.getOrNull<AppDatabase>()
            val usageDao = koin.getOrNull<UsageRecordDAO>() ?: appDatabase?.usageRecordDao()
            if (usageDao != null) {
                runIsolated("UsageRecordDAO.pruneSnapshotsBefore") {
                    usageDao.pruneSnapshotsBefore(nowMillis - QUOTA_SNAPSHOT_RETENTION_MILLIS)
                }
            }

            if (appDatabase != null) {
                val backupManager = koin.getOrNull<BackupManager>()
                if (backupManager?.isBusy != true && backupManager?.hasPendingRestore() != true) {
                    runIsolated("DistillDao.pruneExpiredStyleUpdateReceipts") {
                        pruneExpiredStyleUpdateReceipts(
                            database = appDatabase,
                            cutoff = nowMillis - RECEIPT_RETENTION_MILLIS,
                            shouldAbort = {
                                backupManager?.isBusy == true ||
                                    backupManager?.hasPendingRestore() == true
                            },
                        )
                    }
                }
            }
        }
    }

    internal suspend fun pruneExpiredStyleUpdateReceipts(
        database: AppDatabase,
        cutoff: Long,
        batchSize: Int = STYLE_UPDATE_RECEIPT_PRUNE_BATCH_SIZE,
        shouldAbort: () -> Boolean = { false },
    ): Int {
        if (batchSize <= 0) return 0
        val dao = database.distillDao()
        var totalCleared = 0
        while (!shouldAbort()) {
            currentCoroutineContext().ensureActive()
            val (clearedInBatch, hasMore) = database.withTransaction {
                val batch = dao.listPrunableStyleUpdateOperations(cutoff = cutoff, limit = batchSize)
                if (batch.isEmpty()) return@withTransaction 0 to false
                val blobsToGc = LinkedHashSet<String>()
                var cleared = 0
                for (op in batch) {
                    if (op.payloadBlobId.isBlank()) continue
                    if (dao.clearOperationPayloadBlob(op.operationId, op.payloadBlobId) > 0) {
                        blobsToGc.add(op.payloadBlobId)
                        cleared++
                    }
                }
                for (blobId in blobsToGc) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, blobId)
                }
                cleared to (batch.size == batchSize)
            }
            totalCleared += clearedInBatch
            if (!hasMore || clearedInBatch == 0) break
            yield()
        }
        return totalCleared
    }

    suspend fun runPassiveWalCheckpoint(koin: Koin) = withContext(Dispatchers.IO) {
        if (koin.getOrNull<BackupManager>()?.isBusy == true) return@withContext
        if (!checkpointMutex.tryLock()) return@withContext
        try {
            if (koin.getOrNull<BackupManager>()?.isBusy == true) return@withContext
            val appDatabase = koin.getOrNull<AppDatabase>()
            if (appDatabase != null && appDatabase.isOpen) {
                runIsolated("AppDatabase passive checkpoint & optimize") {
                    val db = appDatabase.openHelper.writableDatabase
                    db.query("PRAGMA wal_checkpoint(PASSIVE)").use { it.moveToFirst() }
                    db.query("PRAGMA optimize").use { it.moveToFirst() }
                }
            }
        } finally {
            checkpointMutex.unlock()
        }
    }

    suspend fun runTruncateWalCheckpointIfEligible(
        context: Context,
        koin: Koin,
    ) = withContext(Dispatchers.IO) {
        if (!isIdleForTruncateCheckpoint(koin)) return@withContext

        val mainDbFile = context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME)
        val mainWalFile = File(mainDbFile.path + "-wal")
        val mainEligible = mainWalFile.isFile && mainWalFile.length() >= MAIN_WAL_TRUNCATE_THRESHOLD_BYTES

        if (!mainEligible) return@withContext
        if (!checkpointMutex.tryLock()) return@withContext
        try {
            if (!isIdleForTruncateCheckpoint(koin)) return@withContext

            if (mainWalFile.length() >= MAIN_WAL_TRUNCATE_THRESHOLD_BYTES) {
                val appDatabase = koin.getOrNull<AppDatabase>()
                if (appDatabase != null) {
                    runIsolated("AppDatabase truncate checkpoint") {
                        val snapshotService = koin.getOrNull<LocalSnapshotService>()
                        val stateStore = koin.getOrNull<BackupDeviceStateStore>()
                        val expectedLastFp = stateStore?.state?.value?.snapshotRunState?.lastFingerprint
                        val observer = if (expectedLastFp != null && snapshotService != null) {
                            openDataVersionObserver(mainDbFile)
                        } else {
                            null
                        }
                        try {
                            val preDataVersion = observer?.readDataVersion()
                            val preMatched = expectedLastFp != null &&
                                snapshotService != null &&
                                preDataVersion != null &&
                                snapshotService.readLiveFingerprint()
                                    .matches(SnapshotChangeFingerprint.decode(expectedLastFp))

                            var busy = -1
                            var logFrames = -1
                            var checkpointed = -1
                            appDatabase.openHelper.writableDatabase
                                .query("PRAGMA wal_checkpoint(TRUNCATE)")
                                .use { cursor ->
                                    if (cursor.moveToFirst() && cursor.columnCount >= 3) {
                                        busy = cursor.getInt(0)
                                        logFrames = cursor.getInt(1)
                                        checkpointed = cursor.getInt(2)
                                    }
                                }

                            if (preMatched &&
                                busy == 0 &&
                                logFrames == 0 &&
                                checkpointed == 0
                            ) {
                                checkNotNull(snapshotService).reanchorUnchangedFingerprint(
                                    expectedLastFingerprint = expectedLastFp,
                                    verifyUnchangedAfterRead = {
                                        val postDataVersion = checkNotNull(observer).readDataVersion()
                                        postDataVersion != null && postDataVersion == preDataVersion
                                    },
                                )
                            }
                        } finally {
                            observer?.close()
                        }
                    }
                }
            }
        } finally {
            checkpointMutex.unlock()
        }
    }

    internal suspend fun collectProtectedProposalIds(store: FileBackedManagementStore): Set<String> {
        return buildSet {
            for (proposal in store.listAll()) {
                if (proposal.status in ACTIVE_PROPOSAL_STATUSES) {
                    add(proposal.proposalId)
                }
            }
            for (fence in store.allFences()) {
                add(fence.proposalId)
            }
            for (record in store.pending()) {
                val prefix = record.operationId.substringBefore('/')
                if (prefix.isNotBlank()) add(prefix)
                add(record.operationId)
                add("mgmt:${record.operationId}")
                add("settings-${sha256Hex(record.operationId)}")
            }
        }
    }

    private suspend fun isIdleForTruncateCheckpoint(koin: Koin): Boolean {
        if (koin.getOrNull<ChatService>()?.hasActiveGenerationOrCompression() == true) return false
        if (koin.getOrNull<BackupManager>()?.isBusy == true) return false
        if (koin.getOrNull<MemoryConsolidationScheduler>()?.isAnyRunning() == true) return false
        if (isAssistivePanelExpanded(koin)) return false
        return true
    }

    private suspend fun isAssistivePanelExpanded(koin: Koin): Boolean {
        val ball = koin.getOrNull<AssistiveBallWindowController>()
        if (ball?.isChatPanelOpen == true) return true
        return try {
            withContext(Dispatchers.Main.immediate) {
                FloatingX.controlOrNull(ASSISTIVE_OVERLAY_TAG)?.isShowing == true
            }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            runCatching { FloatingX.controlOrNull(ASSISTIVE_OVERLAY_TAG)?.isShowing == true }
                .getOrDefault(false)
        }
    }

    private inline fun runIsolated(label: String, block: () -> Unit) {
        try {
            block()
        } catch (c: CancellationException) {
            throw c
        } catch (e: Throwable) {
            Log.w(TAG, "$label failed", e)
        }
    }
}

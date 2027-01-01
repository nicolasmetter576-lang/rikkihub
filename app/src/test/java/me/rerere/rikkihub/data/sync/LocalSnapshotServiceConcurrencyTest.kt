package me.rerere.rikkihub.data.sync

import android.content.Context
import android.content.ContextWrapper
import android.database.Cursor
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.room.InvalidationTracker
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteQuery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.rikkihub.data.ai.MemoryConsolidationRun
import me.rerere.rikkihub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkihub.data.ai.MemoryConsolidationWorker
import me.rerere.rikkihub.data.ai.PendingMemoryConversation
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.SQLiteConfiguration
import me.rerere.rikkihub.data.db.StorageMaintenanceCoordinator
import me.rerere.rikkihub.data.db.dao.ConversationDAO
import me.rerere.rikkihub.data.db.dao.MessageNodeDAO
import me.rerere.rikkihub.data.db.dao.NoteDAO
import me.rerere.rikkihub.data.distill.DistillDao
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid

class LocalSnapshotServiceConcurrencyTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun intCursor(vararg row: Long): Cursor =
        Proxy.newProxyInstance(
            Cursor::class.java.classLoader,
            arrayOf(Cursor::class.java),
        ) { _, method, args ->
            when (method.name) {
                "moveToFirst" -> row.isNotEmpty()
                "moveToNext" -> false
                "getColumnCount" -> row.size
                "getInt" -> row[(args!![0] as Int)].toInt()
                "getLong" -> row[(args!![0] as Int)]
                "getString" -> row[(args!![0] as Int)].toString()
                "close" -> Unit
                else -> null
            }
        } as Cursor

    private class FakeSnapshotAppDatabase(
        private val onVacuumInto: (File) -> Unit = { dest -> dest.writeBytes(ByteArray(2048) { 7 }) },
        private val onQuery: (String) -> Cursor = { error("Unexpected query: $it") },
    ) : AppDatabase() {
        private val writableDb: SupportSQLiteDatabase = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, args ->
            when (method.name) {
                "execSQL" -> {
                    val sql = args?.getOrNull(0) as? String ?: ""
                    val bindArgs = args?.getOrNull(1) as? Array<*>
                    if (sql.startsWith("VACUUM main INTO") && bindArgs != null && bindArgs.isNotEmpty()) {
                        onVacuumInto(File(bindArgs[0].toString()))
                    }
                    Unit
                }
                "query" -> {
                    val sql = when (val first = args?.getOrNull(0)) {
                        is String -> first
                        is SupportSQLiteQuery -> first.sql
                        else -> first.toString()
                    }
                    onQuery(sql)
                }
                "isOpen" -> true
                else -> null
            }
        } as SupportSQLiteDatabase

        override val openHelper: SupportSQLiteOpenHelper = Proxy.newProxyInstance(
            SupportSQLiteOpenHelper::class.java.classLoader,
            arrayOf(SupportSQLiteOpenHelper::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getWritableDatabase", "getReadableDatabase" -> writableDb
                else -> null
            }
        } as SupportSQLiteOpenHelper

        private val txExec = java.util.concurrent.Executor { it.run() }
        private var txDepth = 0
        override val transactionExecutor: java.util.concurrent.Executor get() = txExec
        @Suppress("OVERRIDE_DEPRECATION")
        override fun beginTransaction() { txDepth++ }
        @Suppress("OVERRIDE_DEPRECATION")
        override fun setTransactionSuccessful() = Unit
        @Suppress("OVERRIDE_DEPRECATION")
        override fun endTransaction() { txDepth = (txDepth - 1).coerceAtLeast(0) }
        override fun inTransaction(): Boolean = txDepth > 0

        override fun clearAllTables() = Unit
        override fun close() = Unit
        override fun createInvalidationTracker(): InvalidationTracker =
            InvalidationTracker(this, emptyMap(), emptyMap(), "conversationentity")

        override fun conversationDao(): ConversationDAO =
            Proxy.newProxyInstance(ConversationDAO::class.java.classLoader, arrayOf(ConversationDAO::class.java)) { _, m, _ ->
                if (m.name == "countAll") 3 else null
            } as ConversationDAO

        override fun messageNodeDao(): MessageNodeDAO =
            Proxy.newProxyInstance(MessageNodeDAO::class.java.classLoader, arrayOf(MessageNodeDAO::class.java)) { _, m, _ ->
                if (m.name == "countAll") 12 else null
            } as MessageNodeDAO

        override fun noteDao(): NoteDAO =
            Proxy.newProxyInstance(NoteDAO::class.java.classLoader, arrayOf(NoteDAO::class.java)) { _, m, _ ->
                if (m.name == "countAll") 1 else null
            } as NoteDAO

        override fun distillDao(): DistillDao =
            Proxy.newProxyInstance(DistillDao::class.java.classLoader, arrayOf(DistillDao::class.java)) { _, m, _ ->
                when (m.name) {
                    "countActiveStyles", "countUserTemplates" -> 0
                    "hasLiveData" -> false
                    "allReferencedCoverIds" -> emptyList<String>()
                    "pendingPublications", "sessionsToFreeze", "listAllJobPreviews" -> emptyList<Nothing>()
                    else -> error("Unexpected DistillDao.${m.name}")
                }
            } as DistillDao

        override fun memoryDao() = error("unused")
        override fun memoryConsolidationDao() = error("unused")
        override fun genMediaDao() = error("unused")
        override fun managedFileDao() = error("unused")
        override fun favoriteDao() = error("unused")
        override fun workspaceDao() = error("unused")
        override fun workspaceDeviceMountDao() = error("unused")
        override fun workspaceRemoteConfigDao(): me.rerere.rikkihub.data.db.dao.WorkspaceRemoteConfigDAO = error("unused")
        override fun workspaceSandboxConfigDao(): me.rerere.rikkihub.data.db.dao.WorkspaceSandboxConfigDAO = error("unused")
        override fun subagentPresetLibraryDao() = error("unused")
        override fun folderDao() = error("unused")
        override fun operationReceiptDao() = error("unused")
        override fun attachmentRetentionDao() = error("unused")
        override fun translationHistoryDao() = error("unused")
        override fun mediaCreationDao() = error("unused")
        override fun characterDao() = error("unused")
        override fun usageRecordDao() = error("unused")
        override fun lanSyncDao() = error("unused")
        override fun boardDao() = error("unused")
        override fun codexDialogDao(): me.rerere.rikkihub.data.codex.CodexDialogDao = error("unused")
        override fun boardStewardDao() = error("unused")
        override fun workDao() = error("unused")
    }

    private data class Env(
        val context: Context,
        val dbFile: File,
        val walFile: File,
        val settingsFile: File,
        val stateStore: BackupDeviceStateStore,
        val snapshotStore: LocalSnapshotStore,
        val service: LocalSnapshotService,
    )

    private fun createEnv(database: AppDatabase): Env {
        val root = temp.newFolder("snap-env-${System.nanoTime()}")
        val filesDir = File(root, "files").apply { mkdirs() }
        val cacheDir = File(root, "cache").apply { mkdirs() }
        val noBackupDir = File(root, "no_backup").apply { mkdirs() }
        val dbDir = File(root, "databases").apply { mkdirs() }

        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesDir
            override fun getCacheDir(): File = cacheDir
            override fun getNoBackupFilesDir(): File = noBackupDir
            override fun getDatabasePath(name: String): File = File(dbDir, name)
        }
        val settingsFile = context.preferencesDataStoreFile("settings").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(256) { 1 })
        }
        val dbFile = context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME).apply {
            writeBytes(ByteArray(4096) { 2 })
        }
        val walFile = File(dbFile.path + "-wal").apply {
            writeBytes(ByteArray(9 * 1024 * 1024) { 3 })
        }

        val ds = PreferenceDataStoreFactory.create(scope = scope) { File(root, "dummy.preferences_pb") }
        val settingsStore = SettingsStore.forTesting(ds, MutationRuntime(File(root, "mut"), File(root, "marker")), scope)
        val stateStore = BackupDeviceStateStore(BackupDeviceStateStore.stateDir(context))
        val snapshotStore = LocalSnapshotStore(LocalSnapshotStore.directory(context))
        val backupManager = BackupManager(context, database, settingsStore, JsonInstant) {
            FakeSnapshotAppDatabase(onQuery = { sql ->
                when {
                    sql.startsWith("SELECT id, cli_session") -> intCursor()
                    sql.startsWith("SELECT id, style_id") && sql.contains("FROM distill_work") -> intCursor()
                    sql.startsWith("SELECT 1 FROM sqlite_master") && sql.contains("workspace_sandbox_configs") -> intCursor()
                    sql == "PRAGMA wal_checkpoint(TRUNCATE)" -> intCursor(0)
                    else -> error("Unexpected staged query: $sql")
                }
            })
        }
        val service = LocalSnapshotService(context, backupManager, snapshotStore, stateStore)
        return Env(context, dbFile, walFile, settingsFile, stateStore, snapshotStore, service)
    }

    @Test
    fun `补-9 cancelling runIfDue after publish must still update stateStore to prevent duplicate snapshots`(): Unit = runBlocking {
        withTimeout(10_000L) {
            val vacuumDone = CompletableDeferred<Unit>()
            val db = FakeSnapshotAppDatabase(
                onVacuumInto = { dest ->
                    dest.writeBytes(ByteArray(2048) { 9 })
                    vacuumDone.complete(Unit)
                },
            )
            val env = createEnv(db)
            val dayMs = 86_400_000L
            val t0 = 200L * dayMs
            // Seed 120 older snapshots so store.prune() after store.publish() takes enough time to hit cancellation reliably.
            val snapshotDir = LocalSnapshotStore.directory(env.context).apply { mkdirs() }
            for (i in 1..120) {
                val stamp = t0 - (i + 3).toLong() * dayMs
                val seedZip = temp.newFile("old-$i.zip").apply { writeBytes(ByteArray(64) { 1 }) }
                env.snapshotStore.publish(
                    preparedZip = seedZip,
                    createdAtMillis = stamp,
                    origin = LocalSnapshotOrigin.AUTOMATIC,
                    pinned = false,
                    conversationCount = 1,
                    messageNodeCount = 1,
                    appVersionName = "2.70.0",
                    appVersionCode = 278,
                    databaseSchemaVersion = 50,
                )
            }
            val expectedZipName = LocalSnapshotStore.fileNameFor(t0)
            env.stateStore.update {
                it.copy(
                    snapshotRunState = LocalSnapshotRunState(
                        firstObservedAtMillis = t0 - 150 * dayMs,
                        lastSuccessAtMillis = t0 - 2 * dayMs,
                        lastFingerprint = "old:1:1:1:1:1",
                    )
                )
            }

            val snapshotJob = launch(Dispatchers.Default) {
                env.service.runIfDue(nowMillis = t0)
            }
            // Wait for createSnapshotArchive() to finish VACUUM, then cancel as soon as store.publish() materializes the new zip.
            val watcher = launch(Dispatchers.IO) {
                vacuumDone.await()
                val publishedFile = File(snapshotDir, expectedZipName)
                while (!publishedFile.isFile && snapshotJob.isActive) {
                    Thread.yield()
                }
                snapshotJob.cancel(CancellationException("app moved to background right after publish"))
            }
            snapshotJob.join()
            watcher.join()

            val published = env.snapshotStore.findById(expectedZipName)
            assertTrue("Expected snapshot $expectedZipName to be published on disk", published != null)

            val updatedState = env.stateStore.state.value.snapshotRunState
            assertEquals(
                "Snapshot was published on disk while lastSuccessAtMillis stayed stale",
                t0,
                updatedState.lastSuccessAtMillis,
            )
            assertEquals(
                "Snapshot was published on disk while lastFingerprint stayed stale",
                env.service.readLiveFingerprint().encode(),
                updatedState.lastFingerprint,
            )
        }
    }

    @Test
    fun `补-16 setPinned delete and pruneNow must serialize with LocalSnapshotService mutex`(): Unit = runBlocking {
        withTimeout(10_000L) {
            val enteredTake = CompletableDeferred<Unit>()
            val releaseTake = java.util.concurrent.CountDownLatch(1)
            val db = FakeSnapshotAppDatabase(
                onVacuumInto = { dest ->
                    dest.writeBytes(ByteArray(2048) { 5 })
                    enteredTake.complete(Unit)
                    releaseTake.await(5, java.util.concurrent.TimeUnit.SECONDS)
                },
            )
            val env = createEnv(db)
            // Seed one existing snapshot on disk.
            val seedZip = temp.newFile("seed.zip").apply { writeBytes(ByteArray(512) { 4 }) }
            val existing = env.snapshotStore.publish(
                preparedZip = seedZip,
                createdAtMillis = 1_000_000L,
                origin = LocalSnapshotOrigin.MANUAL,
                pinned = false,
                conversationCount = 1,
                messageNodeCount = 1,
                appVersionName = "2.70.0",
                appVersionCode = 278,
                databaseSchemaVersion = 50,
            )

            val takeJob = launch(Dispatchers.Default) {
                env.service.take(origin = LocalSnapshotOrigin.MANUAL, prune = false, nowMillis = 2_000_000L)
            }
            enteredTake.await()

            val pinDone = CompletableDeferred<Unit>()
            val pinJob = launch(Dispatchers.Default) {
                env.service.setPinned(existing.id, true)
                pinDone.complete(Unit)
            }
            val pruneDone = CompletableDeferred<Unit>()
            val pruneJob = launch(Dispatchers.Default) {
                env.service.pruneNow(nowMillis = 2_000_000L)
                pruneDone.complete(Unit)
            }
            val deleteDone = CompletableDeferred<Unit>()
            val deleteJob = launch(Dispatchers.Default) {
                env.service.delete(existing.id)
                deleteDone.complete(Unit)
            }

            try {
                delay(150L)
                assertFalse("setPinned bypassed LocalSnapshotService.mutex while take() was active", pinDone.isCompleted)
                assertFalse("pruneNow bypassed LocalSnapshotService.mutex while take() was active", pruneDone.isCompleted)
                assertFalse("delete bypassed LocalSnapshotService.mutex while take() was active", deleteDone.isCompleted)
            } finally {
                releaseTake.countDown()
                takeJob.join()
                pinJob.join()
                pruneJob.join()
                deleteJob.join()
            }
            assertTrue(env.snapshotStore.findById(existing.id) == null)
        }
    }

    @Test
    fun `补-9 LocalSnapshotScheduler onBackgroundEntered cancels pending delay but lets active run finish`(): Unit = runBlocking {
        withTimeout(10_000L) {
            val enteredVacuum = CompletableDeferred<Unit>()
            val releaseVacuum = java.util.concurrent.CountDownLatch(1)
            val db = FakeSnapshotAppDatabase(
                onVacuumInto = { dest ->
                    dest.writeBytes(ByteArray(2048) { 9 })
                    enteredVacuum.complete(Unit)
                    releaseVacuum.await(5, java.util.concurrent.TimeUnit.SECONDS)
                },
            )
            val env = createEnv(db)
            val dayMs = 86_400_000L
            val now = System.currentTimeMillis()
            env.stateStore.update {
                it.copy(
                    snapshotRunState = LocalSnapshotRunState(
                        firstObservedAtMillis = now - 10 * dayMs,
                        lastSuccessAtMillis = now - 2 * dayMs,
                        lastFingerprint = "old:1:1:1:1:1",
                    )
                )
            }
            val scheduler = LocalSnapshotScheduler(
                appScope = scope,
                service = env.service,
                stateStore = env.stateStore,
                eventBus = me.rerere.rikkihub.data.event.AppEventBus(),
                context = env.context,
                launchDelayMs = 20L,
                resumeDelayMs = 20L,
                minimumCheckGapMs = 60_000L,
                elapsedRealtimeMs = { 100_000L },
            )
            try {
                scheduler.onForegroundEntered()
                enteredVacuum.await()
                // Moving to background once runIfDue() is already running must NOT cancel the snapshot run.
                scheduler.onBackgroundEntered()
            } finally {
                releaseVacuum.countDown()
            }
            // Wait for runJob to finish publishing and updating stateStore.
            var waited = 0
            while (env.stateStore.state.value.snapshotRunState.lastFingerprint == "old:1:1:1:1:1" && waited < 40) {
                delay(50L)
                waited++
            }
            assertEquals(1, env.snapshotStore.list().size)
            assertEquals(
                env.service.readLiveFingerprint().encode(),
                env.stateStore.state.value.snapshotRunState.lastFingerprint,
            )
        }
    }

    @Test
    fun `3B-5 reanchorUnchangedFingerprint must refuse reanchoring when WAL is non-empty`() = runBlocking {
        val env = createEnv(FakeSnapshotAppDatabase())
        val initialFp = env.service.readLiveFingerprint().encode()
        env.stateStore.update {
            it.copy(
                snapshotRunState = LocalSnapshotRunState(
                    firstObservedAtMillis = 1_000L,
                    lastSuccessAtMillis = 2_000L,
                    lastFingerprint = initialFp,
                )
            )
        }

        // Simulate concurrent write right after TRUNCATE: WAL now has 4096 bytes of new frames!
        env.dbFile.writeBytes(ByteArray(8192) { 6 })
        env.walFile.writeBytes(ByteArray(4096) { 8 })

        val anchored = env.service.reanchorUnchangedFingerprint(initialFp)
        assertFalse("Must not reanchor fingerprint when WAL already has new bytes", anchored)
        assertEquals(initialFp, env.stateStore.state.value.snapshotRunState.lastFingerprint)
    }

    @Test
    fun `3B-5 StorageMaintenanceCoordinator must not reanchor when data_version changes during TRUNCATE or memory consolidation runs`(): Unit = runBlocking {
        withTimeout(10_000L) {
            val dataVersion = AtomicLong(10L)
            val truncateCalls = AtomicInteger(0)
            lateinit var envRef: Env

            val db = FakeSnapshotAppDatabase(
                onQuery = { sql ->
                    when {
                        sql.contains("wal_checkpoint(TRUNCATE)", ignoreCase = true) -> {
                            truncateCalls.incrementAndGet()
                            // Simulate concurrent DB write during TRUNCATE: observer's data_version increments.
                            dataVersion.incrementAndGet()
                            envRef.dbFile.writeBytes(ByteArray(8192) { 5 })
                            envRef.walFile.writeBytes(ByteArray(0))
                            intCursor(0L, 0L, 0L)
                        }
                        else -> intCursor(0L)
                    }
                },
            )
            envRef = createEnv(db)
            val initialFp = envRef.service.readLiveFingerprint().encode()
            envRef.stateStore.update {
                it.copy(
                    snapshotRunState = LocalSnapshotRunState(
                        firstObservedAtMillis = 1_000L,
                        lastSuccessAtMillis = 2_000L,
                        lastFingerprint = initialFp,
                    )
                )
            }

            val savedObserverFactory = StorageMaintenanceCoordinator.openDataVersionObserver
            StorageMaintenanceCoordinator.openDataVersionObserver = {
                object : me.rerere.rikkihub.data.db.DataVersionObserver {
                    override fun readDataVersion(): Long = dataVersion.get()
                    override fun close() = Unit
                }
            }
            val koinApp = koinApplication {
                modules(
                    module {
                        single<AppDatabase> { db }
                        single { envRef.service }
                        single { envRef.stateStore }
                    }
                )
            }
            try {
                // Subcase A: data_version changes during TRUNCATE -> TRUNCATE runs, but reanchor is refused.
                StorageMaintenanceCoordinator.runTruncateWalCheckpointIfEligible(envRef.context, koinApp.koin)
                assertEquals("TRUNCATE should still execute to reclaim WAL space", 1, truncateCalls.get())
                assertEquals(
                    "Must not reanchor lastFingerprint when PRAGMA data_version changed during TRUNCATE",
                    initialFp,
                    envRef.stateStore.state.value.snapshotRunState.lastFingerprint,
                )

                // Subcase B: when data_version is stable and WAL becomes 0, reanchor succeeds.
                envRef.walFile.writeBytes(ByteArray(9 * 1024 * 1024) { 3 })
                val stableFp = envRef.service.readLiveFingerprint().encode()
                envRef.stateStore.update {
                    it.copy(snapshotRunState = it.snapshotRunState.copy(lastFingerprint = stableFp))
                }
                val stableDb = FakeSnapshotAppDatabase(
                    onQuery = { sql ->
                        if (sql.contains("wal_checkpoint(TRUNCATE)", ignoreCase = true)) {
                            envRef.dbFile.writeBytes(ByteArray(12288) { 6 })
                            envRef.walFile.writeBytes(ByteArray(0))
                            intCursor(0L, 0L, 0L)
                        } else intCursor(0L)
                    },
                )
                val stableKoin = koinApplication {
                    modules(
                        module {
                            single<AppDatabase> { stableDb }
                            single { envRef.service }
                            single { envRef.stateStore }
                        }
                    )
                }
                try {
                    StorageMaintenanceCoordinator.runTruncateWalCheckpointIfEligible(envRef.context, stableKoin.koin)
                    assertEquals(
                        "Clean TRUNCATE with unchanged data_version and empty WAL must reanchor",
                        envRef.service.readLiveFingerprint().encode(),
                        envRef.stateStore.state.value.snapshotRunState.lastFingerprint,
                    )
                } finally {
                    stableKoin.close()
                }

                // Subcase C: when MemoryConsolidationScheduler is running, truncate checkpoint must be skipped.
                val runningGate = CompletableDeferred<Unit>()
                val enteredConsolidate = CompletableDeferred<Unit>()
                val memScheduler = MemoryConsolidationScheduler(
                    scope = scope,
                    worker = object : MemoryConsolidationWorker {
                        override suspend fun pendingOf(conversation: Conversation): PendingMemoryConversation? = null
                        override suspend fun memoryIdsWithUpdates(): List<String> = emptyList()
                        override suspend fun findPending(memoryId: String): List<PendingMemoryConversation> = emptyList()
                        override suspend fun markConsolidated(conversation: Conversation) = Unit
                        override suspend fun consolidate(
                            memoryId: String,
                            conversationIds: Set<Uuid>,
                            fullReview: Boolean,
                        ): MemoryConsolidationRun? {
                            enteredConsolidate.complete(Unit)
                            runningGate.await()
                            return null
                        }
                    },
                )
                memScheduler.organize("mem-1")
                enteredConsolidate.await()

                envRef.walFile.writeBytes(ByteArray(9 * 1024 * 1024) { 3 })
                val beforeCalls = truncateCalls.get()
                val koinApp2 = koinApplication {
                    modules(
                        module {
                            single<AppDatabase> { db }
                            single { envRef.service }
                            single { envRef.stateStore }
                            single { memScheduler }
                        }
                    )
                }
                try {
                    StorageMaintenanceCoordinator.runTruncateWalCheckpointIfEligible(envRef.context, koinApp2.koin)
                    assertEquals(
                        "Must skip TRUNCATE checkpoint while MemoryConsolidationScheduler is running",
                        beforeCalls,
                        truncateCalls.get(),
                    )
                } finally {
                    runningGate.complete(Unit)
                    memScheduler.cancel("mem-1")
                    koinApp2.close()
                }
            } finally {
                StorageMaintenanceCoordinator.openDataVersionObserver = savedObserverFactory
                koinApp.close()
            }
        }
    }
}

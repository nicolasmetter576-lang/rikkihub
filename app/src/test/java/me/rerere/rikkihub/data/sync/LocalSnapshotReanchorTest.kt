package me.rerere.rikkihub.data.sync

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.room.InvalidationTracker
import androidx.sqlite.db.SupportSQLiteOpenHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.SQLiteConfiguration
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LocalSnapshotReanchorTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `BackupDeviceStateStore update skips disk write when state is unchanged`() = runBlocking {
        val stateDir = temp.newFolder("backup-state")
        val stateStore = BackupDeviceStateStore(stateDir)
        stateStore.update {
            it.copy(snapshotRunState = it.snapshotRunState.copy(lastSkipReason = LocalSnapshotSkipReason.UNCHANGED))
        }
        val stateFile = File(stateDir, BackupDeviceStateStore.STATE_FILE_NAME)
        assertTrue(stateFile.isFile)
        val pinnedMtime = stateFile.lastModified() - 60_000L
        assertTrue(stateFile.setLastModified(pinnedMtime))
        val expectedMtime = stateFile.lastModified()

        // Updating to an identical state (e.g., repeated UNCHANGED skip) performs zero disk writes.
        val result = stateStore.update {
            it.copy(snapshotRunState = it.snapshotRunState.copy(lastSkipReason = LocalSnapshotSkipReason.UNCHANGED))
        }
        assertEquals(LocalSnapshotSkipReason.UNCHANGED, result.snapshotRunState.lastSkipReason)
        assertEquals(expectedMtime, stateFile.lastModified())
    }

    @Test
    fun `reanchorUnchangedFingerprint preserves UNCHANGED skip across idle WAL truncate checkpoint`() = runBlocking {
        val root = temp.newFolder("snapshot-reanchor")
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
            writeBytes(ByteArray(8 * 1024 * 1024) { 3 })
        }

        val ds = PreferenceDataStoreFactory.create(scope = scope) { File(root, "dummy.preferences_pb") }
        val settingsStore = SettingsStore.forTesting(ds, MutationRuntime(File(root, "mut"), File(root, "marker")), scope)
        val stateStore = BackupDeviceStateStore(BackupDeviceStateStore.stateDir(context))
        val snapshotStore = LocalSnapshotStore(LocalSnapshotStore.directory(context))
        val backupManager = BackupManager(context, UnusedDatabase(), settingsStore, JsonInstant)
        val service = LocalSnapshotService(context, backupManager, snapshotStore, stateStore)

        val dayMs = 86_400_000L
        val t0 = 100L * dayMs
        val initialFp = SnapshotChangeFingerprint.read(dbFile, settingsFile).encode()
        stateStore.update {
            it.copy(
                snapshotRunState = LocalSnapshotRunState(
                    firstObservedAtMillis = t0 - 10 * dayMs,
                    lastSuccessAtMillis = t0 - 2 * dayMs,
                    lastFingerprint = initialFp,
                )
            )
        }

        // Simulate idle PRAGMA wal_checkpoint(TRUNCATE): WAL folds into main DB and truncates to 0 bytes, settings untouched.
        dbFile.writeBytes(ByteArray(12 * 4096) { 4 })
        walFile.writeBytes(ByteArray(0))
        assertTrue(service.reanchorUnchangedFingerprint(initialFp))

        // Next due snapshot check still hits UNCHANGED instead of taking a redundant backup.
        val skipResult = service.runIfDue(nowMillis = t0)
        assertEquals(LocalSnapshotRunResult.Skipped(LocalSnapshotSkipReason.UNCHANGED), skipResult)

        // If settings.preferences_pb changed concurrently before reanchoring, reanchor refuses to mask the change.
        val anchoredFp = stateStore.state.value.snapshotRunState.lastFingerprint!!
        settingsFile.writeBytes(ByteArray(512) { 7 })
        assertFalse(service.reanchorUnchangedFingerprint(anchoredFp))
    }

    private class UnusedDatabase : AppDatabase() {
        override fun clearAllTables() = Unit
        override fun createInvalidationTracker(): InvalidationTracker =
            InvalidationTracker(this, emptyMap(), emptyMap(), "conversationentity")
        override val openHelper: SupportSQLiteOpenHelper get() = error("unused")
        override fun conversationDao() = error("unused")
        override fun memoryDao() = error("unused")
        override fun memoryConsolidationDao() = error("unused")
        override fun genMediaDao() = error("unused")
        override fun messageNodeDao() = error("unused")
        override fun managedFileDao() = error("unused")
        override fun noteDao() = error("unused")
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
        override fun distillDao() = error("unused")
    }
}

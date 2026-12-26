package me.rerere.rikkihub.data.sync

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.data.board.WorkStatus
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.AppDatabaseFactory
import me.rerere.rikkihub.data.db.entity.NoteEntity
import me.rerere.rikkihub.data.distill.DistillCreateStyleRequest
import me.rerere.rikkihub.data.distill.DistillMaterialService
import me.rerere.rikkihub.data.distill.DistillMaterialStore
import me.rerere.rikkihub.data.distill.DistillRepository
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class BackupManagerTest {
    private lateinit var directory: File
    private lateinit var context: Context
    private lateinit var liveDatabase: AppDatabase
    private lateinit var manager: BackupManager

    @Before fun setUp() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        directory = Files.createTempDirectory(app.cacheDir.toPath(), "backup-manager-test-").toFile()
        context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(directory, "files").apply { mkdirs() }
            override fun getCacheDir() = File(directory, "cache").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(directory, "no-backup").apply { mkdirs() }
            override fun getDatabasePath(name: String): File = if (File(name).isAbsolute) File(name)
                else File(directory, "databases/$name").also { it.parentFile!!.mkdirs() }
        }
        liveDatabase = AppDatabaseFactory.create(context)
        liveDatabase.openHelper.writableDatabase.execSQL("CREATE TABLE backup_probe (text TEXT)")
        liveDatabase.openHelper.writableDatabase.execSQL("INSERT INTO backup_probe VALUES ('live')")
        manager = BackupManager(context, liveDatabase, GlobalContext.get().get<SettingsStore>(), JsonInstant)
    }

    @After fun tearDown() {
        liveDatabase.close()
        directory.deleteRecursively()
    }

    @Test fun oldArchiveIgnoresShmAndLeavesLiveDatabaseUntouchedUntilStartup() = runBlocking {
        val source = File(directory, "source")
        val archive = File(directory, "legacy.zip")
        withRoom(source) { room ->
            val db = room.openHelper.writableDatabase
            db.execSQL("CREATE TABLE backup_probe (text TEXT)")
            DatabaseBackup.checkpoint(db)
            db.query("PRAGMA wal_autocheckpoint=0").use { assertTrue(it.moveToFirst()) }
            db.execSQL("INSERT INTO backup_probe VALUES ('archived')")
            ZipOutputStream(archive.outputStream()).use { zip ->
                addFile(zip, DatabaseBackup.ARCHIVE_DATABASE, source)
                addFile(zip, DatabaseBackup.WAL, File(source.path + "-wal"))
                zip.putNextEntry(ZipEntry(DatabaseBackup.SHM))
                zip.write("deliberately invalid SHM".toByteArray())
                zip.closeEntry()
            }
        }
        manager.stageRestore(archive, includeDatabase = true, includeFiles = false)
        assertEquals("live", probe(liveDatabase))
        val staged = File(context.noBackupFilesDir, "backup-restore/pending/payload/database/rikka_hub")
        assertTrue(staged.isFile)
        assertFalse(File(staged.path + "-wal").exists())
        assertFalse(File(staged.path + "-shm").exists())
        liveDatabase.close()
        BackupManager.applyPendingRestore(context, JsonInstant)
        liveDatabase = AppDatabaseFactory.create(context)
        assertEquals("archived", probe(liveDatabase))
        ZipFile(archive).use { assertTrue(it.getEntry(DatabaseBackup.SHM) != null) }
    }

    @Test fun newArchiveContainsStandaloneDatabaseAndNoWalOrShm() = runBlocking {
        val archive = manager.createBackup(includeDatabase = true, includeFiles = false)
        ZipFile(archive).use { zip ->
            assertTrue(zip.getEntry("settings.json") != null)
            assertTrue(zip.getEntry(DatabaseBackup.ARCHIVE_DATABASE) != null)
            assertEquals(null, zip.getEntry(DatabaseBackup.WAL))
            assertEquals(null, zip.getEntry(DatabaseBackup.SHM))
        }
        manager.stageRestore(archive, includeDatabase = true, includeFiles = false)
        assertEquals("live", probe(liveDatabase))
    }

    @Test fun usageAndQuotaLedgerSurviveTheActualBackupRestoreLifecycle() = runBlocking {
        val dao = liveDatabase.usageRecordDao()
        dao.insert(me.rerere.rikkihub.data.db.entity.UsageRecordEntity(
            createdAt = 200, startedAt = 100, usageComplete = true, source = "SUBAGENT",
            accountKey = "codex:offline", promptTokens = 100, completionTokens = 20,
            cachedTokens = 40, totalTokens = 0))
        dao.insertSnapshot(me.rerere.rikkihub.data.db.entity.QuotaSnapshotEntity(
            createdAt = 201, accountKey = "codex:offline", window = "primary", remaining = .8, resetAt = 999))
        val archive = manager.createBackup(includeDatabase = true, includeFiles = false)
        liveDatabase.openHelper.writableDatabase.execSQL("DELETE FROM usage_record")
        liveDatabase.openHelper.writableDatabase.execSQL("DELETE FROM quota_snapshot")
        manager.stageRestore(archive, includeDatabase = true, includeFiles = false)
        assertTrue(dao.getGroupedUsage("%Y-%m", 0).isEmpty())
        liveDatabase.close()
        BackupManager.applyPendingRestore(context, JsonInstant)
        liveDatabase = AppDatabaseFactory.create(context)
        val restored = liveDatabase.usageRecordDao()
        val usage = restored.getGroupedUsage("%Y-%m", 0).single()
        assertEquals(100L, usage.promptTokens)
        assertEquals(0L, usage.totalTokens)
        assertEquals(0L, usage.incompleteRequests)
        assertEquals(.8, restored.getLatestSnapshot("codex:offline", "primary")!!.remaining, 0.0)
    }

    @Test fun notesAloneCountAsLiveDataAndSurviveSnapshotRestore() = runBlocking {
        assertFalse(manager.hasLiveData())
        val note = NoteEntity("only-note", "# Draft", pinned = true, createdAt = 10, updatedAt = 20)
        liveDatabase.noteDao().insert(note)
        assertTrue(manager.hasLiveData())

        val snapshot = manager.createSnapshotArchive()
        assertEquals(0, snapshot.conversationCount)
        assertEquals(0, snapshot.messageNodeCount)
        assertEquals(1, snapshot.noteCount)
        ZipFile(snapshot.file).use { zip ->
            val manifest = zip.getInputStream(zip.getEntry(BackupManifest.ENTRY_NAME)).bufferedReader().use {
                JsonInstant.decodeFromString<BackupManifest>(it.readText())
            }
            assertEquals(1, manifest.stats.noteCount)
            assertEquals(AppDatabase.VERSION, manifest.databaseSchemaVersion)
        }

        liveDatabase.noteDao().deleteById(note.id)
        assertFalse(manager.hasLiveData())
        manager.stageRestore(snapshot.file, includeDatabase = true, includeFiles = false)
        liveDatabase.close()
        assertTrue(BackupManager.applyPendingRestore(context, JsonInstant))
        liveDatabase = AppDatabaseFactory.create(context)
        assertEquals(note, liveDatabase.noteDao().getById(note.id))
    }

    @Test fun documentOnlySnapshotRestoresAllVersionsAndFreezesQueuedWork() = runBlocking {
        val ledger = WorkLedger(liveDatabase)
        assertFalse(manager.hasLiveData())
        val original = ledger.save("a", "稿件", "首行🌙" + "段落".repeat(60000) + "终")
        val edit = ledger.save("a", "二稿", "version 2", previousId = original.id)
        assertTrue(manager.hasLiveData())
        val queued = ledger.enqueue(WorkLedger.Spec("a", "anchor", "main", "continue"), "enqueue")
        val snapshot = manager.createSnapshotArchive()
        ledger.forgetConversation("a", deleteVersions = true)
        assertFalse(manager.hasLiveData())
        manager.stageRestore(snapshot.file, includeDatabase = true, includeFiles = false)
        liveDatabase.close()
        assertTrue(BackupManager.applyPendingRestore(context, JsonInstant))
        liveDatabase = AppDatabaseFactory.create(context)
        val restored = WorkLedger(liveDatabase)
        assertEquals(listOf(edit.id, original.id), restored.versions().map { it.id })
        assertEquals("首行🌙" + "段落".repeat(60000) + "终", restored.text(original.id))
        assertEquals("version 2", restored.text(edit.id))
        assertEquals(WorkStatus.INTERRUPTED, restored.get(queued.id)!!.status)
        assertEquals(null, restored.claim(queued.id))
    }

    @Test fun corruptedPublishedWorkIsRejectedBeforeSwitchingDatabases() = runBlocking {
        val ledger = WorkLedger(liveDatabase)
        val version = ledger.save("a", "doc", "original")
        val copy = File(directory, "bad-content")
        DatabaseBackup.createSnapshot(liveDatabase.openHelper.writableDatabase, copy)
        withRoom(copy) {
            val db = it.openHelper.writableDatabase
            db.execSQL("UPDATE work_block SET body = ? WHERE sha256 = ?", arrayOf("modified".toByteArray(), version.sha256))
            DatabaseBackup.checkpoint(db)
        }
        val archive = File(directory, "bad-content.zip")
        ZipOutputStream(archive.outputStream()).use { addFile(it, DatabaseBackup.ARCHIVE_DATABASE, copy) }
        assertTrue(runCatching { manager.stageRestore(archive, includeDatabase = true, includeFiles = false) }.isFailure)
        assertFalse(manager.hasPendingRestore())
        assertEquals("original", ledger.text(version.id))
    }

    @Test fun identicalContentWithOneInvalidManifestFailsRestoreValidation() = runBlocking {
        val ledger = WorkLedger(liveDatabase)
        ledger.save("chat", "first", "same")
        val second = ledger.save("chat", "second", "same")
        val copy = File(directory, "bad-manifest")
        DatabaseBackup.createSnapshot(liveDatabase.openHelper.writableDatabase, copy)
        withRoom(copy) {
            val db = it.openHelper.writableDatabase
            db.execSQL("UPDATE work_version SET bytes = bytes + 1 WHERE id = ?", arrayOf(second.id))
            DatabaseBackup.checkpoint(db)
        }
        val archive = File(directory, "bad-manifest.zip")
        ZipOutputStream(archive.outputStream()).use { addFile(it, DatabaseBackup.ARCHIVE_DATABASE, copy) }
        assertTrue(runCatching { manager.stageRestore(archive, includeDatabase = true, includeFiles = false) }.isFailure)
        assertFalse(manager.hasPendingRestore())
        assertEquals("same", ledger.text(second.id))
    }

    @Test fun unsupportedSchemaIsRejectedBeforePublishing() = runBlocking {
        val future = File(directory, "future")
        withRoom(future) {
            it.openHelper.writableDatabase.version = 9999
        }
        val archive = File(directory, "future.zip")
        ZipOutputStream(archive.outputStream()).use { addFile(it, DatabaseBackup.ARCHIVE_DATABASE, future) }
        var failed = false
        try {
            manager.stageRestore(archive, includeDatabase = true, includeFiles = false)
        } catch (_: Exception) {
            failed = true
        }
        assertTrue(failed)
        assertFalse(File(context.noBackupFilesDir, "backup-restore/pending").exists())
        assertEquals("live", probe(liveDatabase))
    }

    @Test fun importedBookReturnsWithAttachmentsAndIsReportedMissingWithoutThem() = runBlocking {
        val style = DistillRepository(liveDatabase).createStyle(DistillCreateStyleRequest(name = "长街"))
        val text = "第一章 雨夜\n檐下滴水。\n第二章 归途\n灯笼灭了。"
        val book = books(liveDatabase).import(style.id, Uuid.random().toString(), "长街.txt", text.byteInputStream())!!
        val folder = File(context.filesDir, FileFolders.DISTILL_MATERIALS)
        File(folder, "${Uuid.random()}.text").writeText("unreferenced")

        for (includeFiles in listOf(true, false)) {
            val archive = manager.createBackup(includeDatabase = true, includeFiles = includeFiles)
            ZipFile(archive).use { zip ->
                val packed = zip.entries().asSequence().count { it.name.startsWith("${FileFolders.DISTILL_MATERIALS}/") }
                assertEquals(if (includeFiles) 2 else 0, packed)
            }
            manager.stageRestore(archive, includeDatabase = true, includeFiles = includeFiles)
            liveDatabase.close()
            assertTrue(folder.deleteRecursively())
            assertTrue(BackupManager.applyPendingRestore(context, JsonInstant))
            liveDatabase = AppDatabaseFactory.create(context)
            manager = BackupManager(context, liveDatabase, GlobalContext.get().get<SettingsStore>(), JsonInstant)
            val restored = books(liveDatabase).list(style.id).single()
            assertEquals(book.sections, restored.sections)
            assertEquals(includeFiles, restored.textAvailable)
            assertEquals(if (includeFiles) text else null, books(liveDatabase).readText(book.id, 0, book.charLength))
        }
    }

    private fun books(database: AppDatabase) =
        DistillMaterialService(database, DistillMaterialStore(context), File(directory, "imports"))

    private fun probe(database: AppDatabase): String = database.openHelper.readableDatabase
        .query("SELECT text FROM backup_probe").use { check(it.moveToFirst()); it.getString(0) }

    private fun addFile(zip: ZipOutputStream, name: String, file: File) {
        zip.putNextEntry(ZipEntry(name))
        file.inputStream().use { it.copyTo(zip) }
        zip.closeEntry()
    }

    private fun <T> withRoom(file: File, block: (AppDatabase) -> T): T {
        val room = AppDatabaseFactory.create(context, file.path)
        return try {
            block(room)
        } finally {
            room.close()
        }
    }
}

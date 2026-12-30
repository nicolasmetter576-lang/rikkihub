package me.rerere.rikkihub.data.sync

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkihub.data.codex.CodexDialog
import me.rerere.rikkihub.data.codex.CodexImagePolicy
import me.rerere.rikkihub.data.codex.CodexTurn
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import androidx.room.InvalidationTracker
import androidx.sqlite.db.SupportSQLiteOpenHelper
import java.io.File
import java.io.FileOutputStream
import java.util.Random
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class BackupManagerTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `shouldStoreUncompressed classifies pre-compressed media vs compressible text and db`() {
        listOf(
            "upload/photo.jpg", "upload/photo.JPEG", "upload/a.png", "upload/a.webp", "upload/a.gif",
            "upload/a.heic", "upload/a.avif", "media_creation/s/r/clip.MP4", "media_creation/s/r/clip.webm",
            "media_creation/s/r/clip.mov", "upload/voice.mp3", "upload/voice.m4a", "upload/voice.opus",
            "characters/c/card.charx", "library/archive.zip", "fonts/ui.woff2",
        ).forEach { name ->
            assertTrue("$name should use STORED", BackupManager.shouldStoreUncompressed(name))
        }

        listOf(
            "rikka_hub.db", "settings.json", "backup-manifest.json",
            "skills/demo/SKILL.md", "fonts/serif.ttf", "library/notes.txt", "upload/no_ext",
        ).forEach { name ->
            assertFalse("$name should use DEFLATED", BackupManager.shouldStoreUncompressed(name))
        }
    }

    @Test
    fun `addArchiveFile writes valid STORED entries including zero-byte media and DEFLATED text`() {
        val zipFile = temp.newFile("mixed.zip")
        val jpgPayload = ByteArray(150_000).also { Random(42).nextBytes(it) }
        val jpgFile = temp.newFile("sample.jpg").apply { writeBytes(jpgPayload) }
        val emptyWebp = temp.newFile("empty.webp").apply { writeBytes(ByteArray(0)) }
        val jsonText = """{"hello":"world"}""".repeat(200).toByteArray()
        val jsonFile = temp.newFile("settings.json").apply { writeBytes(jsonText) }

        ZipOutputStream(FileOutputStream(zipFile)).use { zip ->
            val buffer = ByteArray(64 * 1024)
            BackupManager.addArchiveFile(zip, jpgFile, "upload/sample.jpg", buffer)
            BackupManager.addArchiveFile(zip, emptyWebp, "upload/empty.webp", buffer)
            BackupManager.addArchiveFile(zip, jsonFile, "settings.json", buffer)
        }

        ZipFile(zipFile).use { zip ->
            val storedEntry = zip.getEntry("upload/sample.jpg")
            assertNotNull(storedEntry)
            assertEquals(ZipEntry.STORED, storedEntry.method)
            assertEquals(jpgPayload.size.toLong(), storedEntry.size)
            assertEquals(jpgPayload.size.toLong(), storedEntry.compressedSize)
            assertArrayEquals(jpgPayload, zip.getInputStream(storedEntry).readBytes())

            val emptyEntry = zip.getEntry("upload/empty.webp")
            assertNotNull(emptyEntry)
            assertEquals(ZipEntry.STORED, emptyEntry.method)
            assertEquals(0L, emptyEntry.size)
            assertArrayEquals(ByteArray(0), zip.getInputStream(emptyEntry).readBytes())

            val deflatedEntry = zip.getEntry("settings.json")
            assertNotNull(deflatedEntry)
            assertEquals(ZipEntry.DEFLATED, deflatedEntry.method)
            assertTrue(deflatedEntry.compressedSize < deflatedEntry.size)
            assertArrayEquals(jsonText, zip.getInputStream(deflatedEntry).readBytes())
        }
    }

    @Test
    fun `createBackup and stageRestore round-trip mixed STORED media and DEFLATED files cleanly`() = runBlocking {
        val root = temp.newFolder("backup-env")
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

        val dataStore = PreferenceDataStoreFactory.create(scope = scope) {
            File(root, "settings.preferences_pb")
        }
        val settingsStore = SettingsStore.forTesting(
            dataStore,
            MutationRuntime(File(root, "mutation"), File(root, "restore.marker")),
            scope,
        )
        settingsStore.update { it.copy(init = false) }

        val jpgBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4)
        val mp4Bytes = ByteArray(96 * 1024) { (it % 251).toByte() }
        val mdBytes = "# Skill Doc\n".repeat(120).toByteArray()

        File(filesDir, "upload").mkdirs()
        File(filesDir, "upload/pic.jpg").writeBytes(jpgBytes)
        File(filesDir, "media_creation/s1/r1").mkdirs()
        File(filesDir, "media_creation/s1/r1/out.mp4").writeBytes(mp4Bytes)
        File(filesDir, "media_creation/s1/r1/incomplete.mp4.part").writeBytes(byteArrayOf(9, 9))
        File(filesDir, "skills/demo").mkdirs()
        File(filesDir, "skills/demo/SKILL.md").writeBytes(mdBytes)

        val dummyDb = UnusedAppDatabase()
        val manager = BackupManager(context, dummyDb, settingsStore, JsonInstant)

        val archive = manager.createBackup(includeDatabase = false, includeFiles = true)
        ZipFile(archive).use { zip ->
            assertEquals(ZipEntry.STORED, zip.getEntry("upload/pic.jpg").method)
            assertEquals(ZipEntry.STORED, zip.getEntry("media_creation/s1/r1/out.mp4").method)
            assertEquals(ZipEntry.DEFLATED, zip.getEntry("skills/demo/SKILL.md").method)
            assertEquals(ZipEntry.DEFLATED, zip.getEntry("settings.json").method)
            assertNull(zip.getEntry("media_creation/s1/r1/incomplete.mp4.part"))
        }

        // Wipe live files and verify stageRestore + applyPendingRestore restores exact bytes
        filesDir.deleteRecursively()
        filesDir.mkdirs()
        manager.stageRestore(archive, includeDatabase = false, includeFiles = true)
        var restoredSettings: Settings? = null
        val applied = PendingRestore(
            root = File(noBackupDir, "backup-restore"),
            databaseFile = context.getDatabasePath("rikka_hub"),
            filesDir = filesDir,
        ).apply { rawJson ->
            restoredSettings = JsonInstant.decodeFromString<Settings>(rawJson)
        }
        assertTrue(applied)
        assertNotNull(restoredSettings)
        assertArrayEquals(jpgBytes, File(filesDir, "upload/pic.jpg").readBytes())
        assertArrayEquals(mp4Bytes, File(filesDir, "media_creation/s1/r1/out.mp4").readBytes())
        assertArrayEquals(mdBytes, File(filesDir, "skills/demo/SKILL.md").readBytes())
    }

    @Test
    fun `1A-11 applyPendingRestore with database clears workspace remote secrets`() = runBlocking {
        val root = temp.newFolder("backup-remote-secret-env")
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

        // Pre-existing noBackup secrets from the current device installation
        val activationFile = File(noBackupDir, "workspace_device_mount_activations.enc").apply { writeText("old-act") }
        val remoteSecretsDir = File(noBackupDir, "workspace_remote_secrets").apply { mkdirs() }
        val remoteSecretFile = File(remoteSecretsDir, "ws-1.enc").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }

        // Stage a pending database-only restore (no settings.json so DataStore is untouched)
        val pendingDb = File(noBackupDir, "backup-restore/pending/payload/database/rikka_hub").apply {
            parentFile!!.mkdirs()
            writeBytes("restored-db".toByteArray())
        }
        assertTrue(pendingDb.isFile)

        val applied = BackupManager.applyPendingRestore(context, JsonInstant) { check(it.readText() == "restored-db") }
        assertTrue(applied)
        assertFalse("Device mount activation should be cleared", activationFile.exists())
        assertFalse("Remote SSH secret must be cleared on database restore", remoteSecretFile.exists())
        assertFalse("Remote SSH secrets dir must be cleared on database restore", remoteSecretsDir.exists())
    }

    @Test
    fun `1A-11 PendingRestore rollback restores stashed workspace remote secrets`() = runBlocking {
        val root = temp.newFolder("backup-remote-secret-rollback")
        val filesDir = File(root, "files").apply { mkdirs() }
        val noBackupDir = File(root, "no_backup").apply { mkdirs() }
        val dbDir = File(root, "databases").apply { mkdirs() }
        val dbFile = File(dbDir, "rikka_hub").apply { writeBytes("original-db".toByteArray()) }

        val remoteSecretsDir = File(noBackupDir, "workspace_remote_secrets").apply { mkdirs() }
        val remoteSecretFile = File(remoteSecretsDir, "ws-1.enc").apply { writeBytes(byteArrayOf(7, 8, 9)) }

        val pendingRoot = File(noBackupDir, "backup-restore")
        File(pendingRoot, "pending/payload/database/rikka_hub").apply {
            parentFile!!.mkdirs()
            writeBytes("new-db".toByteArray())
        }
        File(pendingRoot, "pending/settings.json").writeText("{}")

        val restore = PendingRestore(
            root = pendingRoot,
            databaseFile = dbFile,
            filesDir = filesDir,
            clearDirectoriesOnDatabaseRestore = listOf(remoteSecretsDir),
        )
        try {
            restore.apply { throw IllegalStateException("simulated settings failure") }
            org.junit.Assert.fail("Expected RestoreFailedException")
        } catch (_: RestoreFailedException) {
            // expected
        }
        assertArrayEquals("original-db".toByteArray(), dbFile.readBytes())
        assertTrue("Rollback must restore stashed remote SSH secret", remoteSecretFile.isFile)
        assertArrayEquals(byteArrayOf(7, 8, 9), remoteSecretFile.readBytes())
    }

    @Test
    fun `codex dialog restore cleanup preserves imageGeneration and strips transient turn and trial fields`() {
        val original = CodexDialog(
            account = "acc-key",
            fast = setOf("model-1"),
            search = "native",
            turn = CodexTurn(
                id = "run-1",
                key = "acc-key",
                model = "gpt-6-lite",
                pinned = true,
                fast = true,
                contextLength = 32000,
                paused = true,
                awaitingApproval = true,
                modelUuid = "model-1",
                search = "native",
                imageGeneration = CodexImagePolicy.PREFER,
                approvedImageTrial = "acc-key/model-1/image_generation_plan",
            ),
            conflict = "trial",
            normalOnce = true,
            trial = "acc-key/model-1/image_generation_plan",
            approvedTrial = "acc-key/model-1/audio",
            imageGeneration = mapOf("model-1" to true, "model-2" to false),
            approvedImageTrial = "acc-key/model-1/image_generation_plan",
        )

        assertTrue(BackupManager.CODEX_DIALOG_CLEANUP_SQL.contains("json_remove"))
        for (key in listOf("turn", "conflict", "normalOnce", "trial", "approvedTrial", "approvedImageTrial")) {
            assertTrue("Cleanup SQL must strip $key", BackupManager.CODEX_DIALOG_CLEANUP_SQL.contains("'$.$key'"))
        }
        assertFalse(BackupManager.CODEX_DIALOG_CLEANUP_SQL.contains("imageGeneration"))

        val encoded = Json.parseToJsonElement(Json.encodeToString(original)).jsonObject
        val cleaned = JsonObject(encoded - BackupManager.CODEX_DIALOG_TRANSIENT_KEYS.toSet())
        val restored = Json { ignoreUnknownKeys = true }.decodeFromString<CodexDialog>(cleaned.toString())

        assertEquals(original.inherited(), restored)
        assertEquals(mapOf("model-1" to true, "model-2" to false), restored.imageGeneration)
        assertNull(restored.turn)
        assertNull(restored.conflict)
        assertFalse(restored.normalOnce)
        assertNull(restored.trial)
        assertNull(restored.approvedTrial)
        assertNull(restored.approvedImageTrial)
    }

    private class UnusedAppDatabase : AppDatabase() {
        override fun clearAllTables() = Unit
        override fun createInvalidationTracker(): InvalidationTracker =
            InvalidationTracker(this, emptyMap(), emptyMap(), "conversationentity")
        override val openHelper: SupportSQLiteOpenHelper get() = error("unused when includeDatabase=false")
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

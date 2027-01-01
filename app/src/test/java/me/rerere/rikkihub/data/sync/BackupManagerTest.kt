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
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import me.rerere.rikkihub.data.distill.DistillDao
import me.rerere.rikkihub.data.distill.DistillJobEntity
import me.rerere.rikkihub.data.distill.DistillJobPreviewEntity
import me.rerere.rikkihub.data.distill.DistillJobStatus
import java.io.File
import java.io.FileOutputStream
import java.lang.reflect.Proxy
import java.util.Random
import java.util.concurrent.Executor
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

    @Test
    fun `freezeDistillJobs atomically hands off matching previews cleans orphans preserves confirmed output and is idempotent`() = runBlocking {
        val jobs = linkedMapOf(
            // 1. Active RUNNING job with matching preview -> handoff + freeze + GC old preview column
            "job-active" to DistillJobEntity(
                id = "job-active",
                styleId = "s1",
                operationId = "op-1",
                attempt = 2,
                seq = 5L,
                processToken = "tok-1",
                restoreGeneration = "gen-1",
                status = DistillJobStatus.RUNNING.name,
                streamingPreviewBlobId = "old-preview-1",
                usageJson = """{"promptTokens":10}""",
                createdAt = 100L,
                updatedAt = 200L,
            ),
            // 2. Active RUNNING job whose preview explicitly cleared text ("") -> clears old column + GCs old blob
            "job-reset-empty" to DistillJobEntity(
                id = "job-reset-empty",
                styleId = "s1",
                operationId = "op-2",
                attempt = 1,
                seq = 3L,
                processToken = "tok-2",
                restoreGeneration = "gen-1",
                status = DistillJobStatus.RUNNING.name,
                streamingPreviewBlobId = "old-preview-2",
                usageJson = """{"promptTokens":20}""",
                createdAt = 100L,
                updatedAt = 200L,
            ),
            // 3. NEEDS_VERIFICATION without output_blob_id & matching identity -> handoff preview
            "job-needs-verify-no-output" to DistillJobEntity(
                id = "job-needs-verify-no-output",
                styleId = "s1",
                operationId = "op-3",
                attempt = 1,
                seq = 8L,
                processToken = "tok-3",
                restoreGeneration = "gen-1",
                status = DistillJobStatus.NEEDS_VERIFICATION.name,
                streamingPreviewBlobId = "old-preview-3",
                outputBlobId = null,
                usageJson = "{}",
                createdAt = 100L,
                updatedAt = 200L,
            ),
            // 4. NEEDS_VERIFICATION with existing output_blob_id -> orphan preview deleted, output untouched
            "job-needs-verify-has-output" to DistillJobEntity(
                id = "job-needs-verify-has-output",
                styleId = "s1",
                operationId = "op-4",
                attempt = 1,
                seq = 8L,
                processToken = "tok-4",
                restoreGeneration = "gen-1",
                status = DistillJobStatus.NEEDS_VERIFICATION.name,
                outputBlobId = "confirmed-out-4",
                outputConfirmed = true,
                usageJson = """{"promptTokens":40}""",
                createdAt = 100L,
                updatedAt = 200L,
            ),
            // 5. COMPLETED terminal job -> orphan preview deleted & GC'd, confirmed output untouched
            "job-completed" to DistillJobEntity(
                id = "job-completed",
                styleId = "s1",
                operationId = "op-5",
                attempt = 1,
                seq = 10L,
                processToken = "",
                restoreGeneration = "gen-1",
                status = DistillJobStatus.COMPLETED.name,
                outputBlobId = "confirmed-out-5",
                outputConfirmed = true,
                usageJson = """{"promptTokens":50}""",
                createdAt = 100L,
                updatedAt = 200L,
            ),
            // 6. Active job with mismatched attempt in preview -> orphan preview deleted & GC'd, old preview kept
            "job-mismatched" to DistillJobEntity(
                id = "job-mismatched",
                styleId = "s1",
                operationId = "op-6",
                attempt = 3,
                seq = 4L,
                processToken = "tok-6",
                restoreGeneration = "gen-1",
                status = DistillJobStatus.RUNNING.name,
                streamingPreviewBlobId = "keep-preview-6",
                usageJson = """{"promptTokens":60}""",
                createdAt = 100L,
                updatedAt = 200L,
            ),
        )
        val previews = linkedMapOf(
            "job-active" to DistillJobPreviewEntity(
                jobId = "job-active",
                attempt = 2,
                restoreGeneration = "gen-1",
                processToken = "tok-1",
                seq = 12L,
                previewBlobId = "new-preview-1",
                usageJson = """{"promptTokens":10,"completionTokens":99}""",
                updatedAt = 500L,
            ),
            "job-reset-empty" to DistillJobPreviewEntity(
                jobId = "job-reset-empty",
                attempt = 1,
                restoreGeneration = "gen-1",
                processToken = "tok-2",
                seq = 4L,
                previewBlobId = "",
                usageJson = "{}",
                updatedAt = 500L,
            ),
            "job-needs-verify-no-output" to DistillJobPreviewEntity(
                jobId = "job-needs-verify-no-output",
                attempt = 1,
                restoreGeneration = "gen-1",
                processToken = "tok-3",
                seq = 11L,
                previewBlobId = "new-preview-3",
                usageJson = """{"completionTokens":33}""",
                updatedAt = 550L,
            ),
            "job-needs-verify-has-output" to DistillJobPreviewEntity(
                jobId = "job-needs-verify-has-output",
                attempt = 1,
                restoreGeneration = "gen-1",
                processToken = "tok-4",
                seq = 9L,
                previewBlobId = "orphan-preview-4",
                usageJson = """{"completionTokens":44}""",
                updatedAt = 550L,
            ),
            "job-completed" to DistillJobPreviewEntity(
                jobId = "job-completed",
                attempt = 1,
                restoreGeneration = "gen-1",
                processToken = "",
                seq = 11L,
                previewBlobId = "orphan-preview-5",
                usageJson = """{"completionTokens":55}""",
                updatedAt = 550L,
            ),
            "job-mismatched" to DistillJobPreviewEntity(
                jobId = "job-mismatched",
                attempt = 2, // stale attempt
                restoreGeneration = "gen-1",
                processToken = "tok-6",
                seq = 99L,
                previewBlobId = "orphan-preview-6",
                usageJson = """{"completionTokens":66}""",
                updatedAt = 550L,
            ),
        )
        val deletedBlobs = mutableListOf<String>()
        var txDepth = 0
        var txStarts = 0
        val observedInTxDuringFreezeSql = mutableListOf<Boolean>()

        val distillDao = Proxy.newProxyInstance(
            DistillDao::class.java.classLoader,
            arrayOf(DistillDao::class.java),
        ) { _, method, args ->
            when (method.name) {
                "listAllJobPreviews" -> {
                    assertTrue("listAllJobPreviews must execute inside transaction", txDepth > 0)
                    previews.values.toList()
                }
                "getJob" -> jobs[args!![0] as String]
                "updateJob" -> {
                    assertTrue("updateJob must execute inside transaction", txDepth > 0)
                    val updated = args!![0] as DistillJobEntity
                    jobs[updated.id] = updated
                    1
                }
                "deleteJobPreview" -> {
                    assertTrue("deleteJobPreview must execute inside transaction", txDepth > 0)
                    if (previews.remove(args!![0] as String) != null) 1 else 0
                }
                "isBlobReferenced" -> {
                    val blobId = args!![0] as String
                    jobs.values.any {
                        it.streamingPreviewBlobId == blobId || it.outputBlobId == blobId
                    } || previews.values.any { it.previewBlobId == blobId }
                }
                "deleteBlob" -> {
                    deletedBlobs.add(args!![0] as String)
                    Unit
                }
                "sessionsToFreeze" -> emptyList<Any>()
                else -> error("Unexpected DistillDao.${method.name}")
            }
        } as DistillDao

        val sqliteDb = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, args ->
            when (method.name) {
                "execSQL" -> {
                    observedInTxDuringFreezeSql.add(txDepth > 0)
                    val sql = args!![0] as String
                    val bindArgs = if (args.size > 1 && args[1] is Array<*>) args[1] as Array<*> else emptyArray<Any?>()
                    when {
                        sql.contains("UPDATE distill_job") && sql.contains("SET status = 'NEEDS_VERIFICATION'") -> {
                            val now = bindArgs[0] as Long
                            val active = setOf("QUEUED", "RUNNING", "PAUSING", "STOPPING")
                            for ((id, job) in jobs.entries.toList()) {
                                if (job.status in active) {
                                    jobs[id] = job.copy(
                                        status = "NEEDS_VERIFICATION",
                                        processToken = "",
                                        pauseRequested = false,
                                        stopRequested = false,
                                        outputConfirmed = false,
                                        seq = job.seq + 1L,
                                        updatedAt = now,
                                    )
                                }
                            }
                        }
                        sql == "UPDATE distill_job SET process_token = '' WHERE process_token <> ''" -> {
                            for ((id, job) in jobs.entries.toList()) {
                                if (job.processToken.isNotEmpty()) jobs[id] = job.copy(processToken = "")
                            }
                        }
                    }
                    Unit
                }
                "query" -> Proxy.newProxyInstance(
                    android.database.Cursor::class.java.classLoader,
                    arrayOf(android.database.Cursor::class.java),
                ) { _, cMethod, _ ->
                    when (cMethod.name) {
                        "moveToNext", "moveToFirst" -> false
                        "close" -> Unit
                        else -> null
                    }
                }
                else -> null
            }
        } as SupportSQLiteDatabase

        val helper = object : SupportSQLiteOpenHelper {
            override val databaseName: String = "freeze-test"
            override fun setWriteAheadLoggingEnabled(enabled: Boolean) = Unit
            override val writableDatabase: SupportSQLiteDatabase = sqliteDb
            override val readableDatabase: SupportSQLiteDatabase = sqliteDb
            override fun close() = Unit
        }
        val room = object : UnusedAppDatabase() {
            private val exec = Executor { it.run() }
            override val transactionExecutor: Executor get() = exec
            @Suppress("OVERRIDE_DEPRECATION")
            override fun beginTransaction() {
                if (txDepth == 0) txStarts++
                txDepth++
            }
            @Suppress("OVERRIDE_DEPRECATION")
            override fun setTransactionSuccessful() = Unit
            @Suppress("OVERRIDE_DEPRECATION")
            override fun endTransaction() { txDepth-- }
            override fun inTransaction(): Boolean = txDepth > 0
            override val openHelper: SupportSQLiteOpenHelper get() = helper
            override fun distillDao(): DistillDao = distillDao
        }

        BackupManager.freezeDistillJobs(room)

        // All preview handoffs and freeze statements ran atomically in a single transaction
        assertEquals(1, txStarts)
        assertEquals(5, observedInTxDuringFreezeSql.size)
        assertTrue(observedInTxDuringFreezeSql.all { it })
        assertTrue("All distill_job_preview rows must be drained during freeze", previews.isEmpty())

        // 1. Active matching job handed off preview + usage + max(seq) then +1 by freeze SQL
        val activeJob = jobs.getValue("job-active")
        assertEquals("NEEDS_VERIFICATION", activeJob.status)
        assertEquals("", activeJob.processToken)
        assertEquals("new-preview-1", activeJob.streamingPreviewBlobId)
        assertEquals("""{"promptTokens":10,"completionTokens":99}""", activeJob.usageJson)
        assertEquals(13L, activeJob.seq)

        // 2. Empty preview cleared old column and preserved non-empty prior usage
        val resetJob = jobs.getValue("job-reset-empty")
        assertEquals("NEEDS_VERIFICATION", resetJob.status)
        assertNull(resetJob.streamingPreviewBlobId)
        assertEquals("""{"promptTokens":20}""", resetJob.usageJson)
        assertEquals(5L, resetJob.seq)

        // 3. NEEDS_VERIFICATION without output handed off preview and cleared processToken
        val nvNoOut = jobs.getValue("job-needs-verify-no-output")
        assertEquals("new-preview-3", nvNoOut.streamingPreviewBlobId)
        assertEquals("""{"completionTokens":33}""", nvNoOut.usageJson)
        assertEquals(11L, nvNoOut.seq)
        assertEquals("", nvNoOut.processToken)

        // 4 & 5. Confirmed outputs untouched
        val nvHasOut = jobs.getValue("job-needs-verify-has-output")
        assertEquals("confirmed-out-4", nvHasOut.outputBlobId)
        assertTrue(nvHasOut.outputConfirmed)
        assertNull(nvHasOut.streamingPreviewBlobId)

        val completed = jobs.getValue("job-completed")
        assertEquals("confirmed-out-5", completed.outputBlobId)
        assertTrue(completed.outputConfirmed)
        assertEquals(10L, completed.seq)

        // 6. Mismatched attempt preview ignored & GC'd; existing preview column kept
        val mismatched = jobs.getValue("job-mismatched")
        assertEquals("NEEDS_VERIFICATION", mismatched.status)
        assertEquals("keep-preview-6", mismatched.streamingPreviewBlobId)
        assertEquals(5L, mismatched.seq)

        // Obsolete old columns + orphan preview blobs all GC'd; handed-off blobs and confirmed outputs preserved
        assertEquals(
            setOf("old-preview-1", "old-preview-2", "old-preview-3", "orphan-preview-4", "orphan-preview-5", "orphan-preview-6"),
            deletedBlobs.toSet(),
        )

        // Repeated freeze is 100% idempotent (no seq drift, no extra GC, confirmed outputs untouched)
        val snapshotAfterFirstFreeze = jobs.toMap()
        deletedBlobs.clear()
        BackupManager.freezeDistillJobs(room)
        assertEquals(snapshotAfterFirstFreeze, jobs)
        assertTrue(deletedBlobs.isEmpty())
    }

    private open class UnusedAppDatabase : AppDatabase() {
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
        override fun distillDao(): DistillDao = error("unused")
    }
}

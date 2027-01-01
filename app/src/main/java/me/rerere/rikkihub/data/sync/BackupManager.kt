package me.rerere.rikkihub.data.sync

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.encodeToStream
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkihub.BuildConfig
import me.rerere.rikkihub.data.cli.AgyPendingTurn
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.board.WorkArchive
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.ai.provider.AIAvatar
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.datastore.cliModelIdentity
import me.rerere.rikkihub.data.datastore.collectDedicatedAvatarPaths
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.creator.storage.removeLegacyCreatorData
import me.rerere.rikkihub.data.datastore.withAssistantDefaults
import me.rerere.rikkihub.data.datastore.migration.SettingsJsonMigrator
import me.rerere.rikkihub.data.datastore.migration.TAVERN_CONVERSATION_ASSISTANTS_SQL
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.AppDatabaseFactory
import me.rerere.rikkihub.data.db.SQLiteConfiguration
import me.rerere.rikkihub.data.distill.DistillOperationEntity
import me.rerere.rikkihub.data.distill.DistillOperationStatus
import me.rerere.rikkihub.data.distill.DistillRepository
import me.rerere.rikkihub.data.distill.DistillSessionService
import me.rerere.rikkihub.data.distill.distillPublicationMutex
import me.rerere.rikkihub.data.distill.distillStorageRestoreGeneration
import me.rerere.rikkihub.data.model.detachDistillLinks
import me.rerere.rikkihub.data.distill.DistillBatchStatus
import me.rerere.rikkihub.data.distill.DistillChunkCodec
import me.rerere.rikkihub.data.distill.DistillCoverFiles
import me.rerere.rikkihub.data.distill.DistillCoverPin
import me.rerere.rikkihub.data.distill.DistillCoverStore
import me.rerere.rikkihub.data.distill.DistillDao
import me.rerere.rikkihub.data.distill.DistillErrorCodes
import me.rerere.rikkihub.data.distill.DistillFurnaceService
import me.rerere.rikkihub.data.distill.DistillMaterialFiles
import me.rerere.rikkihub.data.distill.DistillMaterialPageStatus
import me.rerere.rikkihub.data.distill.DistillMaterialStore
import me.rerere.rikkihub.data.distill.DistillRefineCheckpoint
import me.rerere.rikkihub.data.distill.DistillRefineStatus
import me.rerere.rikkihub.data.distill.DistillSelectionBatchStatus
import me.rerere.rikkihub.data.distill.DistillSelectionCheckpoint
import me.rerere.rikkihub.data.distill.DistillSelectionErrorCodes
import me.rerere.rikkihub.data.distill.DistillSelectionPhase
import me.rerere.rikkihub.data.distill.DistillSelectionStatus
import me.rerere.rikkihub.data.distill.DistillSelectionUnconfirmedKind
import me.rerere.rikkihub.data.distill.DistillSelectionUnconfirmedStep
import me.rerere.rikkihub.data.distill.DistillWorkEntity
import me.rerere.rikkihub.data.distill.DistillWorkKind
import me.rerere.rikkihub.data.distill.allReferencedMaterialFiles
import me.rerere.rikkihub.data.distill.inspectSelectionDownstreamReceiptsInTx
import me.rerere.rikkihub.data.files.AIAvatarFiles
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.files.MediaCreationFiles
import me.rerere.rikkihub.data.files.ReadingFiles
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.vault.WorkVault
import me.rerere.rikkihub.data.vault.backupVault
import me.rerere.rikkihub.data.vault.prepareVaultRestore
import me.rerere.rikkihub.data.vault.readVaultPart
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.ContextPolicy
import me.rerere.rikkihub.ui.theme.fromStorage
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.utils.encodeBuffered
import org.koin.core.context.GlobalContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.uuid.Uuid

private const val DISTILL_BACKUP_PAIR = "distill_backup_pair"

data class PreparedSnapshotArchive(
    val file: File,
    val conversationCount: Int,
    val messageNodeCount: Int,
    val databaseBytes: Long,
    val appVersionName: String,
    val appVersionCode: Int,
    val databaseSchemaVersion: Int,
    val noteCount: Int = 0,
    val distillStyleCount: Int = 0,
    val distillTemplateCount: Int = 0,
)

data class CreatedBackup(
    val file: File,
    val missingAvatarFiles: List<String> = emptyList(),
)

/** Shared archive format and restore lifecycle for local, WebDAV and S3 backups. */
class BackupManager(
    private val context: Context,
    private val database: AppDatabase,
    private val settingsStore: SettingsStore,
    private val json: Json,
    private val distillCovers: DistillCoverStore = DistillCoverStore(context),
    private val distillMaterials: DistillMaterialStore = DistillMaterialStore(context),
    private val openStagedDatabase: (File) -> AppDatabase = { file ->
        AppDatabaseFactory.create(context, file.absolutePath, initFts = false)
    },
) {
    private val restoreMutex = Mutex()
    private val activeOperations = AtomicInteger(0)

    val isBusy: Boolean get() = activeOperations.get() > 0

    suspend fun hasLiveData(): Boolean = withContext(Dispatchers.IO) {
        database.conversationDao().countAll() > 0 || database.messageNodeDao().countAll() > 0 ||
            database.noteDao().countAll() > 0 || database.workDao().hasDocuments() ||
            database.distillDao().hasLiveData()
    }

    fun hasPendingRestore(): Boolean = pendingRestore(context).hasPending()

    suspend fun createBackup(
        includeDatabase: Boolean,
        includeFiles: Boolean,
        encryptPassword: String? = null,
    ): File = createBackupWithReport(
        includeDatabase = includeDatabase,
        includeFiles = includeFiles,
        encryptPassword = encryptPassword,
    ).file

    suspend fun createBackupWithReport(
        includeDatabase: Boolean,
        includeFiles: Boolean,
        encryptPassword: String? = null,
    ): CreatedBackup = withContext(Dispatchers.IO) {
        activeOperations.incrementAndGet()
        try {
            val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
            val tempDir = backupTempDir(context)
            val archive = File.createTempFile("backup_${timestamp}_", ".zip", tempDir)
            val staging = Files.createTempDirectory(tempDir.toPath(), "backup-").toFile()
            var finishedArchive: File? = null
            try {
                val stats = writeArchiveContents(
                    archive = archive,
                    staging = staging,
                    includeDatabase = includeDatabase,
                    includeFiles = includeFiles,
                )
                val outFile = if (!encryptPassword.isNullOrEmpty()) {
                    val encrypted = File.createTempFile(
                        "backup_${timestamp}_",
                        ".${BackupEncryption.EXTENSION}",
                        tempDir,
                    )
                    try {
                        BackupEncryption.encryptFile(archive, encrypted, encryptPassword)
                        finishedArchive = encrypted
                        encrypted
                    } finally {
                        archive.delete()
                        if (finishedArchive == null) encrypted.delete()
                    }
                } else {
                    finishedArchive = archive
                    archive
                }
                CreatedBackup(
                    file = outFile,
                    missingAvatarFiles = stats.missingAvatarFiles,
                )
            } catch (e: Throwable) {
                archive.delete()
                finishedArchive?.delete()
                throw e
            } finally {
                staging.deleteRecursively()
            }
        } finally {
            activeOperations.decrementAndGet()
        }
    }

    suspend fun createSnapshotArchive(): PreparedSnapshotArchive = withContext(Dispatchers.IO) {
        activeOperations.incrementAndGet()
        try {
            val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
            val tempDir = backupTempDir(context)
            val archive = File.createTempFile("snapshot_${timestamp}_", ".zip", tempDir)
            val staging = Files.createTempDirectory(tempDir.toPath(), "snapshot-").toFile()
            try {
                val stats = writeArchiveContents(
                    archive = archive,
                    staging = staging,
                    includeDatabase = true,
                    includeFiles = false,
                )
                PreparedSnapshotArchive(
                    file = archive,
                    conversationCount = stats.conversationCount,
                    messageNodeCount = stats.messageNodeCount,
                    noteCount = stats.noteCount,
                    databaseBytes = stats.databaseBytes,
                    appVersionName = BuildConfig.VERSION_NAME,
                    appVersionCode = BuildConfig.VERSION_CODE.toIntOrNull() ?: 0,
                    databaseSchemaVersion = AppDatabase.VERSION,
                    distillStyleCount = stats.distillStyleCount,
                    distillTemplateCount = stats.distillTemplateCount,
                )
            } catch (e: Throwable) {
                archive.delete()
                throw e
            } finally {
                staging.deleteRecursively()
            }
        } finally {
            activeOperations.decrementAndGet()
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private suspend fun writeArchiveContents(
        archive: File,
        staging: File,
        includeDatabase: Boolean,
        includeFiles: Boolean,
    ): BackupManifestStats {
        lateinit var settings: Settings
        var conversationCount = 0
        var messageNodeCount = 0
        var noteCount = 0
        var distillStyleCount = 0
        var distillTemplateCount = 0
        var databaseBytes = 0L
        var attachmentFileCount = 0
        var distillCoverPin: DistillCoverPin? = null
        var materialNames = emptySet<String>()
        var materialPin: AutoCloseable? = null
        val referencedAvatars = linkedSetOf<String>()
        val backupLeaseOwner = "backup:${Uuid.random()}"
        val filesManagerForLease = GlobalContext.getOrNull()?.getOrNull<FilesManager>()

        try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(archive), IO_BUFFER_BYTES)).use { zip ->
                val buffer by lazy(LazyThreadSafetyMode.NONE) { ByteArray(IO_BUFFER_BYTES) }
                fun writeSettings(): String {
                    val digest = java.security.MessageDigest.getInstance("SHA-256")
                    zip.putNextEntry(ZipEntry("settings.json"))
                    json.encodeToStream(Settings.serializer(), settings, java.security.DigestOutputStream(zip, digest))
                    zip.closeEntry()
                    return digest.digest().toHexString()
                }

                if (includeDatabase) {
                    val snapshot = File(staging, SQLiteConfiguration.DATABASE_NAME)
                    try {
                        val captureSnapshot: suspend () -> Unit = {
                            var canPair = false
                            distillPublicationMutex.withLock {
                                if (database.distillDao().pendingPublications(null).isNotEmpty()) {
                                    runCatching {
                                        DistillRepository(
                                            database = database,
                                            restoreGeneration = { distillStorageRestoreGeneration(context) },
                                            settingsStore = settingsStore,
                                        ).reconcilePublicationsUnderLock()
                                    }.onFailure {
                                        if (it is CancellationException) throw it
                                    }
                                }
                                // Never block backup or pre-restore snapshot on an unreconciled PENDING row;
                                // if reconciliation could not clear it, downgrade this backup copy to unpaired.
                                canPair = database.distillDao().pendingPublications(null).isEmpty()
                                settings = settingsStore.settingsSnapshot().portableCliSettings()
                                DatabaseBackup.createSnapshot(database.openHelper.writableDatabase, snapshot)
                            }
                            val settingsDigest = writeSettings()
                            val copy = openStagedDatabase(snapshot)
                            try {
                                if (canPair && settings.assistants.any { a -> a.distillEntrySources.values.any { it.followFinalized } }) {
                                    val now = System.currentTimeMillis()
                                    copy.distillDao().upsertOperation(
                                        DistillOperationEntity(
                                            operationId = DISTILL_BACKUP_PAIR, domain = DISTILL_BACKUP_PAIR,
                                            targetId = Uuid.random().toString(), fingerprint = settingsDigest,
                                            status = DistillOperationStatus.APPLIED.name, createdAt = now, updatedAt = now,
                                        )
                                    )
                                }
                                freezeDistillJobs(copy)
                                detachAgySessions(copy, json, source = database)
                                conversationCount = copy.conversationDao().countAll()
                                messageNodeCount = copy.messageNodeDao().countAll()
                                noteCount = copy.noteDao().countAll()
                                distillStyleCount = copy.distillDao().countActiveStyles()
                                distillTemplateCount = copy.distillDao().countUserTemplates()
                                if (includeFiles) {
                                    distillCoverPin = distillCovers.pinForBackup(
                                        copy.distillDao().allReferencedCoverIds().toSet()
                                    )
                                    materialNames = copy.distillDao().allReferencedMaterialFiles()
                                    materialPin = distillMaterials.pinForBackup(materialNames)
                                    referencedAvatars += collectStagedDbAvatarPaths(copy)
                                }
                                DatabaseBackup.checkpoint(copy.openHelper.writableDatabase)
                            } finally {
                                copy.close()
                            }
                            DatabaseBackup.removeSidecars(snapshot)
                        }
                        if (includeFiles) {
                            distillCovers.withBackupSnapshotBarrier { distillMaterials.exclusive(captureSnapshot) }
                        } else {
                            captureSnapshot()
                        }
                        databaseBytes = snapshot.length()
                        addArchiveFile(zip, snapshot, DatabaseBackup.ARCHIVE_DATABASE, buffer)
                    } finally {
                        snapshot.delete()
                    }
                } else {
                    settings = settingsStore.settingsSnapshot().portableCliSettings()
                    writeSettings()
                }
                if (!includeDatabase && includeFiles) {
                    if (hasDistillCoversOnDisk()) {
                        distillCovers.withBackupSnapshotBarrier {
                            distillCoverPin = distillCovers.pinForBackup(
                                database.distillDao().allReferencedCoverIds().toSet()
                            )
                        }
                    }
                    if (distillMaterials.directory().isDirectory) {
                        distillMaterials.exclusive {
                            materialNames = database.distillDao().allReferencedMaterialFiles()
                            materialPin = distillMaterials.pinForBackup(materialNames)
                        }
                    }
                }

                if (includeDatabase) {
                    val cards = File(context.filesDir, FileFolders.CHARACTERS)
                    for (directory in cards.listFiles().orEmpty()) {
                        for (source in directory.listFiles().orEmpty()) {
                            val path = "${FileFolders.CHARACTERS}/${directory.name}/${source.name}"
                            if (!source.isFile || !isCharacterBookSource(path)) continue
                            currentCoroutineContext().ensureActive()
                            PendingRestore.resolveInside(context.filesDir, path)
                            addArchiveFile(zip, source, path, buffer)
                        }
                    }
                }
                val missingAvatarFiles = mutableListOf<String>()
                if (includeFiles) {
                    referencedAvatars += settings.collectDedicatedAvatarPaths()
                    if (referencedAvatars.isNotEmpty()) {
                        filesManagerForLease?.attachmentLeases?.withLeaseLock {
                            referencedAvatars.forEach { rel ->
                                filesManagerForLease.attachmentLeases.renew(rel, owner = backupLeaseOwner)
                            }
                        }
                    }
                    val archivedAvatars = mutableSetOf<String>()
                    attachmentFileCount += backupVault(context.filesDir, zip)
                    for (folder in ATTACHMENT_FOLDERS) {
                        if (folder == WorkVault.DIRECTORY) continue
                        val directory = when (folder) {
                            FileFolders.DISTILL_COVERS -> distillCovers.directory()
                            FileFolders.DISTILL_MATERIALS -> distillMaterials.directory()
                            else -> File(context.filesDir, folder)
                        }
                        val files = when (folder) {
                            "work-projects" -> sequenceOf(File(directory, "state.json"))
                            FileFolders.READING_BACKGROUNDS -> ReadingFiles.references(settings).asSequence()
                                .mapNotNull { ReadingFiles.asset(context, it) }
                                .filter(ReadingFiles::matches)
                            FileFolders.DISTILL_COVERS -> distillCoverPin?.coverIds.orEmpty().asSequence()
                                .mapNotNull { distillCovers.resolveCoverFile(it) }
                            FileFolders.DISTILL_MATERIALS -> materialNames.asSequence()
                                .mapNotNull { distillMaterials.resolve(it) }
                            in NESTED_ATTACHMENT_FOLDERS -> directory.walkTopDown().asSequence()
                            else -> directory.listFiles().orEmpty().asSequence()
                        }
                        for (file in files.filter { it.isFile }) {
                            currentCoroutineContext().ensureActive()
                            // 还在下载的媒体结果不完整，下完会改名
                            if (folder == FileFolders.MEDIA_CREATION &&
                                file.name.endsWith(MediaCreationFiles.PARTIAL_SUFFIX)
                            ) continue
                            if (folder == FileFolders.UPLOAD && AIAvatar.isDedicatedAvatarPrefix(file.name)) {
                                val avatarRelPath = "${FileFolders.UPLOAD}/${file.name}"
                                if (avatarRelPath !in referencedAvatars) continue
                                PendingRestore.resolveInside(directory, file.name)
                                addArchiveFile(zip, file, avatarRelPath, buffer)
                                archivedAvatars += avatarRelPath
                                attachmentFileCount++
                                continue
                            }
                            val relative = if (folder in NESTED_ATTACHMENT_FOLDERS) {
                                file.relativeTo(directory).invariantSeparatorsPath
                            } else file.name
                            if (folder == FileFolders.CHARACTERS && isCharacterBookSource("$folder/$relative")) continue
                            PendingRestore.resolveInside(directory, relative)
                            addArchiveFile(zip, file, "$folder/$relative", buffer)
                            attachmentFileCount++
                        }
                    }
                    val missing = (referencedAvatars - archivedAvatars).sorted()
                    if (missing.isNotEmpty()) {
                        missingAvatarFiles += missing
                        android.util.Log.w("BackupManager", "Backup missing ${missing.size} referenced avatar file(s): $missing")
                    }
                }

                val stats = BackupManifestStats(
                    conversationCount = conversationCount,
                    messageNodeCount = messageNodeCount,
                    noteCount = noteCount,
                    attachmentFileCount = attachmentFileCount,
                    databaseBytes = databaseBytes,
                    distillStyleCount = distillStyleCount,
                    distillTemplateCount = distillTemplateCount,
                    missingAvatarFiles = missingAvatarFiles,
                )
                val manifest = BackupManifest(
                    createdAtUtc = Instant.now().toString(),
                    appVersionName = BuildConfig.VERSION_NAME,
                    appVersionCode = BuildConfig.VERSION_CODE.toIntOrNull() ?: 0,
                    databaseSchemaVersion = AppDatabase.VERSION,
                    includes = BackupManifestIncludes(
                        settings = true,
                        database = includeDatabase,
                        files = includeFiles,
                    ),
                    stats = stats,
                )
                zip.putNextEntry(ZipEntry(BackupManifest.ENTRY_NAME))
                json.encodeToStream(BackupManifest.serializer(), manifest, zip)
                zip.closeEntry()
                return stats
            }
        } finally {
            filesManagerForLease?.attachmentLeases?.releaseExcept(backupLeaseOwner, emptySet())
            distillCoverPin?.close()
            materialPin?.close()
        }
    }

    private fun collectStagedDbAvatarPaths(stagedDb: AppDatabase): Set<String> = buildSet {
        val sqlDb = stagedDb.openHelper.readableDatabase
        val now = System.currentTimeMillis()
        val likeDirect = "%${AIAvatar.UPLOAD_PATH_PREFIX}%"
        val likeEscaped = "%upload\\/${AIAvatar.FILE_PREFIX}%"
        val pageSize = 32
        val chunkChars = 262_144
        val chunkOverlap = 128

        fun extractFromText(raw: String) {
            val extracted = mutableSetOf<String>()
            me.rerere.rikkihub.data.repository.extractReferencedUploadPathsInto(raw, emptyMap(), extracted)
            extracted.filterTo(this) { AIAvatar.isValidImagePath(it) }
        }

        fun scanOversizedRowByChunks(afterRowId: Long): Long? {
            var nextRowId: Long? = null
            var totalLen = 0L
            sqlDb.query(
                "SELECT rowid, length(messages) FROM message_node WHERE rowid > ? AND (messages LIKE ? OR messages LIKE ?) ORDER BY rowid ASC LIMIT 1",
                arrayOf(afterRowId.toString(), likeDirect, likeEscaped),
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    nextRowId = cursor.getLong(0)
                    totalLen = cursor.getLong(1)
                }
            }
            val targetRowId = nextRowId ?: return null
            var pos = 1L // SQLite substr is 1-indexed
            while (pos <= totalLen) {
                sqlDb.query(
                    "SELECT substr(messages, ?, ?) FROM message_node WHERE rowid = ?",
                    arrayOf(pos.toString(), chunkChars.toString(), targetRowId.toString()),
                ).use { cursor ->
                    if (cursor.moveToFirst()) {
                        cursor.getString(0)?.let(::extractFromText)
                    }
                }
                if (pos + chunkChars > totalLen) break
                pos += (chunkChars - chunkOverlap)
            }
            return targetRowId
        }

        var scanFailed = false
        try {
            var afterRowId = 0L
            while (true) {
                val batch: List<Pair<Long, String>>? = try {
                    sqlDb.query(
                        "SELECT rowid, messages FROM message_node WHERE rowid > ? AND (messages LIKE ? OR messages LIKE ?) ORDER BY rowid ASC LIMIT ?",
                        arrayOf(afterRowId.toString(), likeDirect, likeEscaped, pageSize.toString()),
                    ).use { cursor ->
                        buildList {
                            while (cursor.moveToNext()) {
                                add(cursor.getLong(0) to (cursor.getString(1) ?: ""))
                            }
                        }
                    }
                } catch (_: android.database.sqlite.SQLiteBlobTooBigException) {
                    null
                }

                if (batch != null) {
                    for ((rowId, raw) in batch) {
                        extractFromText(raw)
                        afterRowId = rowId
                    }
                    if (batch.size < pageSize) break
                } else {
                    var exhausted = false
                    repeat(pageSize) {
                        val single: Pair<Long, String>? = try {
                            sqlDb.query(
                                "SELECT rowid, messages FROM message_node WHERE rowid > ? AND (messages LIKE ? OR messages LIKE ?) ORDER BY rowid ASC LIMIT 1",
                                arrayOf(afterRowId.toString(), likeDirect, likeEscaped),
                            ).use { cursor ->
                                if (cursor.moveToFirst()) cursor.getLong(0) to (cursor.getString(1) ?: "") else null
                            }
                        } catch (_: android.database.sqlite.SQLiteBlobTooBigException) {
                            val chunkedRowId = scanOversizedRowByChunks(afterRowId)
                            if (chunkedRowId == null) {
                                exhausted = true
                            } else {
                                afterRowId = chunkedRowId
                            }
                            return@repeat
                        }
                        if (single == null) {
                            exhausted = true
                            return@repeat
                        }
                        extractFromText(single.second)
                        afterRowId = single.first
                    }
                    if (exhausted) break
                }
            }
        } catch (e: Exception) {
            scanFailed = true
            android.util.Log.e("BackupManager", "Failed scanning staged message_node avatars; falling back conservatively", e)
        }

        try {
            sqlDb.query(
                "SELECT relative_path FROM attachment_retention WHERE relative_path LIKE ? AND expires_at > ?",
                arrayOf("${AIAvatar.UPLOAD_PATH_PREFIX}%", now.toString()),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val rel = cursor.getString(0) ?: continue
                    if (AIAvatar.isValidImagePath(rel)) add(rel)
                }
            }
        } catch (e: Exception) {
            scanFailed = true
            android.util.Log.e("BackupManager", "Failed scanning staged attachment_retention avatars; falling back conservatively", e)
        }

        if (scanFailed) {
            // 扫描异常时保守兜底：纳入盘上合法专用头像，绝不静默漏打在用历史快照。
            File(context.filesDir, FileFolders.UPLOAD).listFiles().orEmpty()
                .filter { it.isFile && AIAvatar.isValidFileName(it.name) }
                .forEach { add("${FileFolders.UPLOAD}/${it.name}") }
        }
    }

    private fun hasDistillCoversOnDisk(): Boolean {
        val dir = distillCovers.directory()
        return dir.isDirectory && dir.listFiles().orEmpty().any {
            it.isFile && DistillCoverFiles.isValidCoverId(it.name)
        }
    }

    suspend fun stageRestore(
        archive: File,
        includeDatabase: Boolean,
        includeFiles: Boolean,
        metadata: RestoreMetadata? = null,
    ) = withContext(Dispatchers.IO) {
        activeOperations.incrementAndGet()
        try {
            restoreMutex.withLock {
                val restore = pendingRestore(context)
                val staging = restore.createStagingDirectory()
                try {
                    val payload = File(staging, "payload")
                    val stagedDatabase = File(payload, "database/${SQLiteConfiguration.DATABASE_NAME}")
                    val stagedWal = File(stagedDatabase.path + "-wal")
                    // fsync is reserved for the files the pending installer replays verbatim:
                    // the database, its WAL and settings.json. Attachment payloads are staged
                    // copies only; fsyncing hundreds of them would make restore needlessly slow.
                    val durableTargets = mutableSetOf(stagedDatabase, stagedWal)
                    val settingsFile = File(staging, "settings.json")
                    val seen = mutableSetOf<String>()
                    val readingImages = mutableListOf<File>()
                    var restoredEntries = 0
                    var skippedAvatarCount = 0
                    ZipFile(archive).use { zip ->
                        for (entry in zip.entries()) {
                            currentCoroutineContext().ensureActive()
                            if (entry.isDirectory) continue
                            val target = when (entry.name) {
                                "settings.json" -> settingsFile
                                DatabaseBackup.ARCHIVE_DATABASE -> if (includeDatabase) stagedDatabase else null
                                DatabaseBackup.WAL -> if (includeDatabase) stagedWal else null
                                DatabaseBackup.SHM -> null // Rebuilt by SQLite; never restore shared-memory state.
                                else -> {
                                    val include = if (isCharacterBookSource(entry.name)) includeDatabase else includeFiles && isAttachment(entry.name)
                                    if (include) PendingRestore.resolveInside(File(payload, "files"), entry.name) else null
                                }
                            } ?: continue
                            require(seen.add(entry.name)) { "Duplicate backup entry: ${entry.name}" }
                            check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs()) {
                                "Cannot create backup staging directory"
                            }
                            val isDedicatedAvatar = entry.name.startsWith("${FileFolders.UPLOAD}/${AIAvatar.FILE_PREFIX}")
                            if (isDedicatedAvatar) {
                                val fileName = entry.name.removePrefix("${FileFolders.UPLOAD}/")
                                if (!AIAvatar.isValidFileName(fileName)) {
                                    skippedAvatarCount++
                                    android.util.Log.w("BackupManager", "Skipping invalid dedicated avatar name in backup: ${entry.name}")
                                    continue
                                }
                                val ok = runCatching {
                                    zip.getInputStream(entry).use { input ->
                                        FileOutputStream(target).use { output ->
                                            AIAvatarFiles.copyBounded(input, output, AIAvatarFiles.MAX_STORED_PNG_BYTES)
                                        }
                                    }
                                    AIAvatarFiles.verifyRestoredPng(target)
                                }.getOrDefault(false)
                                if (!ok) {
                                    skippedAvatarCount++
                                    runCatching { target.delete() }
                                    android.util.Log.w("BackupManager", "Skipping corrupt avatar image in backup: ${entry.name}")
                                    continue
                                }
                                // 仅恢复文件不恢复数据库时，若本机已存在同名但内容不同的在用头像，禁止静默覆盖。
                                if (!includeDatabase) {
                                    val existing = File(context.filesDir, entry.name)
                                    if (existing.isFile) {
                                        val same = runCatching {
                                            AIAvatarFiles.sha256Hex(existing) == AIAvatarFiles.sha256Hex(target)
                                        }.getOrDefault(false)
                                        if (!same) {
                                            skippedAvatarCount++
                                            runCatching { target.delete() }
                                            android.util.Log.w(
                                                "BackupManager",
                                                "Skipping conflicting avatar on files-only restore to keep local file: ${entry.name}",
                                            )
                                            continue
                                        }
                                    }
                                }
                                restoredEntries++
                                continue
                            }
                            zip.getInputStream(entry).use { input ->
                                FileOutputStream(target).use { output ->
                                    if (entry.name.startsWith("${WorkVault.DIRECTORY}/")) {
                                        output.write(input.readVaultPart(entry.size, entry.name.endsWith("/state.json")))
                                    } else if (entry.name.startsWith("${FileFolders.READING_BACKGROUNDS}/")) {
                                        ReadingFiles.copyBounded(input, output, ReadingFiles.MAX_ASSET_BYTES)
                                        readingImages.add(target)
                                    } else {
                                        input.copyTo(output)
                                    }
                                    if (target in durableTargets || target == settingsFile) {
                                        output.fd.sync()
                                    }
                                }
                            }
                            restoredEntries++
                        }
                    }
                    prepareVaultRestore(File(payload, "files"))
                    require(restoredEntries > 0) { "No selected data found in the backup" }
                    require(!stagedWal.exists() || stagedDatabase.exists()) { "Backup WAL has no matching database" }
                    // 旧备份的助手没有酒馆模式开关：和角色聊过、写过作者注释的会话所属的助手要开（见 SettingsJsonMigrator V7）
                    var tavernAssistantIds = emptySet<String>()
                    var pairedSettingsDigest: String? = null
                    if (stagedDatabase.exists()) {
                        DatabaseBackup.normalize(context, stagedDatabase)
                        // Reject unsupported schemas before publishing; run supported old migrations on the copy.
                        val room = openStagedDatabase(stagedDatabase)
                        try {
                            pairedSettingsDigest = room.distillDao().getOperation(DISTILL_BACKUP_PAIR)?.fingerprint
                            room.distillDao().deleteOperation(DISTILL_BACKUP_PAIR)
                            prepareRestoredDatabase(room, json)
                            tavernAssistantIds = runCatching {
                                room.openHelper.readableDatabase.query(TAVERN_CONVERSATION_ASSISTANTS_SQL).use { cursor ->
                                    buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
                                }
                            }.getOrDefault(emptySet())
                        } finally {
                            room.close()
                        }
                        DatabaseBackup.removeSidecars(stagedDatabase)
                        // The checkpoint above rewrote the file after the extraction-time fsync.
                        RandomAccessFile(stagedDatabase, "rw").use { it.fd.sync() }
                    }

                    require(readingImages.isEmpty() || settingsFile.exists()) { "Missing background settings" }
                    if (settingsFile.exists()) {
                        val rawBytes = settingsFile.readBytes()
                        val original = rawBytes.toString(Charsets.UTF_8)
                        val paired = pairedSettingsDigest != null &&
                            java.security.MessageDigest.getInstance("SHA-256").digest(rawBytes).toHexString() == pairedSettingsDigest
                        val migrated = SettingsJsonMigrator.migrate(original, tavernAssistantIds)
                        val raw = json.decodeFromString<Settings>(migrated)
                        val restored = if (paired) raw else raw.copy(
                            assistants = raw.assistants.map { it.detachDistillLinks(all = true) }
                        )
                        val settings = restored.copy(appearance = restored.appearance.fromStorage())
                            .withAssistantDefaults().portableCliSettings()
                        require(!settings.init) { "Backup contains uninitialized settings" }
                        val referenced = ReadingFiles.references(settings)
                        readingImages.forEach { file ->
                            currentCoroutineContext().ensureActive()
                            require(file.name in referenced) { "Unexpected reading background" }
                            ReadingFiles.verifyRestore(file)
                        }
                        // Persist the migrated value once, including generated IDs, for restart/retry consistency.
                        PendingRestore.writeDurably(settingsFile, json.encodeToString(settings))
                    }
                    val effectiveMetadata = when {
                        metadata != null -> metadata.copy(skippedAvatarCount = metadata.skippedAvatarCount + skippedAvatarCount)
                        skippedAvatarCount > 0 -> RestoreMetadata(
                            source = RestoreSource.LOCAL,
                            sourceDisplayName = archive.name,
                            skippedAvatarCount = skippedAvatarCount,
                        )
                        else -> null
                    }
                    if (effectiveMetadata != null) {
                        PendingRestore.writeDurably(
                            File(staging, PendingRestore.RESTORE_META_FILE_NAME),
                            BackupDeviceStateStore.stateJson.encodeToString(effectiveMetadata),
                        )
                    }
                    currentCoroutineContext().ensureActive()
                    restore.publish(staging)
                } finally {
                    staging.deleteRecursively()
                }
            }
        } finally {
            activeOperations.decrementAndGet()
        }
    }

    private fun isAttachment(name: String): Boolean {
        val folder = name.substringBefore('/')
        if (folder !in ATTACHMENT_FOLDERS || '/' !in name) return false
        val relative = name.substringAfter('/')
        if (folder == WorkVault.DIRECTORY) require(relative == "state.json" || Regex("chunks/[a-f0-9]{64}").matches(relative))
        if (folder == "work-projects") require(relative == "state.json")
        if (folder == FileFolders.READING_BACKGROUNDS) {
            require(ReadingFiles.assetName.matches(relative)) { "Invalid reading background name" }
        }
        if (folder == FileFolders.DISTILL_COVERS) {
            require(DistillCoverFiles.isValidCoverId(relative)) { "Invalid distill cover name" }
        }
        if (folder == FileFolders.DISTILL_MATERIALS) {
            require(DistillMaterialFiles.isValidName(relative)) { "Invalid distill material name" }
        }
        require(relative.isNotBlank()) { "Invalid backup attachment: $name" }
        require(folder in NESTED_ATTACHMENT_FOLDERS || '/' !in relative) { "Invalid backup attachment: $name" }
        return true
    }

    companion object {
        internal val CODEX_DIALOG_TRANSIENT_KEYS = listOf(
            "turn",
            "conflict",
            "normalOnce",
            "trial",
            "approvedTrial",
            "approvedImageTrial",
        )

        internal val CODEX_DIALOG_CLEANUP_SQL =
            "UPDATE codex_dialog SET data = json_remove(data, ${CODEX_DIALOG_TRANSIENT_KEYS.joinToString(", ") { "'$.$it'" }}) WHERE json_valid(data)"

        private suspend fun prepareRestoredDatabase(room: AppDatabase, json: Json) {
            val db = room.openHelper.writableDatabase
            db.removeLegacyCreatorData()
            for (table in listOf("reply_tail", "reply_choice", "reply_tail_node", "reply_context_part")) {
                db.query("PRAGMA foreign_key_check($table)").use { check(!it.moveToFirst()) { "Orphaned reply data" } }
            }
            db.query("PRAGMA foreign_key_check(distill_session_step)").use {
                check(!it.moveToFirst()) { "Orphaned distill session steps" }
            }
            db.query("PRAGMA foreign_key_check(distill_job_preview)").use {
                check(!it.moveToFirst()) { "Orphaned distill job preview" }
            }
            WorkArchive(room).verifyContents()
            detachAgySessions(room, json)
            WorkLedger(room).freezeOnStart()
            freezeDistillJobs(room)
            DatabaseBackup.checkpoint(db)
        }

        private val ACTIVE_DISTILL_JOB_STATUSES = setOf("QUEUED", "RUNNING", "PAUSING", "STOPPING")
        private val ACTIVE_REFINE_WORK_STATUSES = setOf("QUEUED", "RUNNING", "PAUSING", "STOPPING")
        private val ACTIVE_SELECTION_WORK_STATUSES = setOf("running", "pausing", "stopping", "handing_off")
        private val ACTIVE_GENERIC_WORK_STATUSES = setOf("queued", "running", "pausing", "stopping", "handing_off")

        internal suspend fun freezeDistillJobs(room: AppDatabase) {
            val db = room.openHelper.writableDatabase
            val dao = room.distillDao()
            val now = System.currentTimeMillis()
            room.withTransaction {
                val previews = dao.listAllJobPreviews()
                if (previews.isNotEmpty()) {
                    val blobsToGc = LinkedHashSet<String>()
                    for (preview in previews) {
                        val job = dao.getJob(preview.jobId)
                        val identityMatches = job != null &&
                            job.attempt == preview.attempt &&
                            job.restoreGeneration == preview.restoreGeneration &&
                            job.processToken == preview.processToken
                        val acceptsPreview = job != null && (
                            job.status in ACTIVE_DISTILL_JOB_STATUSES ||
                                (job.status == "NEEDS_VERIFICATION" && job.outputBlobId.isNullOrBlank())
                            )
                        if (identityMatches && acceptsPreview) {
                            val targetJob = checkNotNull(job)
                            val nextPreviewBlobId = preview.previewBlobId.ifBlank { null }
                            val nextSeq = maxOf(targetJob.seq, preview.seq)
                            val nextUsageJson = if (
                                preview.seq >= targetJob.seq &&
                                preview.usageJson.isNotBlank() &&
                                (preview.usageJson != "{}" || targetJob.usageJson.isBlank() || targetJob.usageJson == "{}")
                            ) {
                                preview.usageJson
                            } else {
                                targetJob.usageJson
                            }
                            val nextUpdatedAt = maxOf(targetJob.updatedAt, preview.updatedAt)
                            val oldPreviewBlobId = targetJob.streamingPreviewBlobId
                            dao.updateJob(
                                targetJob.copy(
                                    streamingPreviewBlobId = nextPreviewBlobId,
                                    usageJson = nextUsageJson,
                                    seq = nextSeq,
                                    updatedAt = nextUpdatedAt,
                                ),
                            )
                            dao.deleteJobPreview(preview.jobId)
                            if (!oldPreviewBlobId.isNullOrBlank() && oldPreviewBlobId != nextPreviewBlobId) {
                                blobsToGc.add(oldPreviewBlobId)
                            }
                        } else {
                            // Terminal or identity-mismatched orphan preview row: remove and GC unreferenced blob
                            // without ever overwriting a user-confirmed output_blob_id.
                            dao.deleteJobPreview(preview.jobId)
                            if (preview.previewBlobId.isNotBlank()) {
                                blobsToGc.add(preview.previewBlobId)
                            }
                        }
                    }
                    for (blobId in blobsToGc) {
                        DistillChunkCodec.deleteBlobIfUnreferenced(dao, blobId)
                    }
                }
                db.execSQL(
                    """UPDATE distill_job
                       SET status = 'NEEDS_VERIFICATION',
                           process_token = '',
                           pause_requested = 0,
                           stop_requested = 0,
                           output_confirmed = 0,
                           seq = seq + 1,
                           updated_at = ?
                       WHERE status IN ('QUEUED', 'RUNNING', 'PAUSING', 'STOPPING')""",
                    arrayOf(now),
                )
                db.execSQL("UPDATE distill_job SET process_token = '' WHERE process_token <> ''")
                db.execSQL(
                    """UPDATE distill_batch
                       SET status = 'UNCONFIRMED',
                           error_code = COALESCE(NULLIF(error_code, ''), ?),
                           updated_at = ?
                       WHERE status = 'RUNNING'""",
                    arrayOf<Any>(DistillErrorCodes.PROCESS_INTERRUPTED, now),
                )
                db.execSQL(
                    """UPDATE distill_material_page
                       SET status = ?,
                           updated_at = ?
                       WHERE lower(status) = ?""",
                    arrayOf<Any>(DistillMaterialPageStatus.PENDING, now, DistillMaterialPageStatus.RECOGNIZING),
                )
                db.execSQL(
                    """UPDATE distill_operation
                       SET status = 'CONFLICT',
                           updated_at = ?
                       WHERE domain = 'distill_publish' AND status = 'PENDING'""",
                    arrayOf(now),
                )
            }
            freezeDistillWorks(room, db, dao, now)
            val sessions = dao.sessionsToFreeze()
            if (sessions.isNotEmpty()) {
                room.withTransaction { DistillSessionService.freezeInTx(dao, now, sessions) }
            }
        }

        private suspend fun freezeDistillWorks(
            room: AppDatabase,
            db: androidx.sqlite.db.SupportSQLiteDatabase,
            dao: DistillDao,
            now: Long,
        ) {
            val works = db.query(
                """SELECT id, style_id, kind, status, seq, payload_blob_id, updated_at,
                          process_token, restore_generation, referenced_files_json
                   FROM distill_work""",
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        add(
                            DistillWorkEntity(
                                id = cursor.getString(0),
                                styleId = cursor.getString(1),
                                kind = cursor.getString(2),
                                status = cursor.getString(3),
                                seq = cursor.getLong(4),
                                payloadBlobId = cursor.getString(5),
                                updatedAt = cursor.getLong(6),
                                processToken = cursor.getString(7),
                                restoreGeneration = cursor.getString(8),
                                referencedFilesJson = cursor.getString(9),
                            ),
                        )
                    }
                }
            }
            if (works.isEmpty()) return

            val trialKinds = setOf("trial", "trial_adjust", "trial_questions")
            if (works.any { it.kind in trialKinds && it.status == "running" }) {
                room.withTransaction {
                    me.rerere.rikkihub.data.distill.DistillTrialService.freezeInterrupted(room)
                }
            }
            for (row in works) {
                if (row.kind in trialKinds) continue
                currentCoroutineContext().ensureActive()
                room.withTransaction {
                    when (row.kind) {
                        DistillWorkKind.REFINE -> freezeRefineWorkInTx(dao, row, now)
                        DistillWorkKind.SELECTION -> freezeSelectionWorkInTx(dao, row, now)
                        DistillWorkKind.FURNACE -> DistillFurnaceService.freezeInTx(dao, row, now)
                        else -> freezeGenericWorkInTx(dao, row, now)
                    }
                }
            }
        }

        private suspend fun freezeRefineWorkInTx(
            dao: DistillDao,
            row: DistillWorkEntity,
            now: Long,
        ) {
            val rawPayload = DistillChunkCodec.readBlob(dao, row.payloadBlobId)
            val cp = rawPayload.takeIf { it.isNotBlank() }?.let {
                runCatching { JsonInstant.decodeFromString<DistillRefineCheckpoint>(it) }.getOrNull()
            }
            val rowActive = row.status.uppercase(Locale.ROOT) in ACTIVE_REFINE_WORK_STATUSES
            if (cp == null) {
                if (rowActive) {
                    dao.upsertWork(
                        row.copy(
                            status = DistillRefineStatus.NEEDS_VERIFICATION.name,
                            seq = row.seq + 1L,
                            updatedAt = now,
                            processToken = "",
                        ),
                    )
                } else if (row.processToken.isNotEmpty()) {
                    dao.upsertWork(row.copy(processToken = ""))
                }
                return
            }

            val hasRunningBatch = cp.batches.any { it.status == DistillBatchStatus.RUNNING }
            if (rowActive || cp.status.isActive || hasRunningBatch) {
                val nextBatches = cp.batches.map { batch ->
                    if (batch.status == DistillBatchStatus.RUNNING) {
                        batch.copy(
                            status = DistillBatchStatus.UNCONFIRMED,
                            errorCode = batch.errorCode?.takeIf { it.isNotBlank() } ?: DistillErrorCodes.PROCESS_INTERRUPTED,
                        )
                    } else {
                        batch
                    }
                }
                val hadUnconfirmed = nextBatches.any { it.status == DistillBatchStatus.UNCONFIRMED }
                val nextStatus = DistillRefineStatus.NEEDS_VERIFICATION
                val nextError = when {
                    hadUnconfirmed -> DistillErrorCodes.BATCH_UNCONFIRMED
                    !cp.errorCode.isNullOrBlank() -> cp.errorCode
                    else -> DistillErrorCodes.PROCESS_INTERRUPTED
                }
                val nextCp = cp.copy(
                    status = nextStatus,
                    pauseRequested = false,
                    stopRequested = false,
                    processToken = "",
                    batches = nextBatches,
                    errorCode = nextError,
                    updatedAt = now,
                )
                val encoded = encodeWorkPayload(DistillRefineCheckpoint.serializer(), nextCp, rawPayload)
                val newBlobId = DistillChunkCodec.writeBlob(dao, encoded)
                dao.upsertWork(
                    row.copy(
                        status = nextStatus.name,
                        seq = row.seq + 1L,
                        payloadBlobId = newBlobId,
                        updatedAt = now,
                        processToken = "",
                    ),
                )
                if (row.payloadBlobId != newBlobId) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, row.payloadBlobId)
                }
            } else {
                val clearPayloadToken = cp.processToken.isNotEmpty()
                if (row.processToken.isEmpty() && !clearPayloadToken && row.status == cp.status.name) return
                var blobId = row.payloadBlobId
                if (clearPayloadToken) {
                    val encoded = encodeWorkPayload(
                        DistillRefineCheckpoint.serializer(),
                        cp.copy(processToken = ""),
                        rawPayload,
                    )
                    blobId = DistillChunkCodec.writeBlob(dao, encoded)
                }
                dao.upsertWork(
                    row.copy(
                        status = cp.status.name,
                        payloadBlobId = blobId,
                        processToken = "",
                    ),
                )
                if (blobId != row.payloadBlobId) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, row.payloadBlobId)
                }
            }
        }

        private suspend fun freezeSelectionWorkInTx(
            dao: DistillDao,
            row: DistillWorkEntity,
            now: Long,
        ) {
            val rawPayload = DistillChunkCodec.readBlob(dao, row.payloadBlobId)
            val cp = rawPayload.takeIf { it.isNotBlank() }?.let {
                runCatching { JsonInstant.decodeFromString<DistillSelectionCheckpoint>(it) }.getOrNull()
            }
            val rowStatusLower = row.status.lowercase(Locale.ROOT)
            val rowActive = rowStatusLower in ACTIVE_SELECTION_WORK_STATUSES
            if (cp == null) {
                if (rowActive) {
                    val fallbackStatus = if (rowStatusLower == "handing_off") {
                        DistillSelectionStatus.READY
                    } else {
                        DistillSelectionStatus.NEEDS_VERIFICATION
                    }
                    dao.upsertWork(
                        row.copy(
                            status = fallbackStatus.name.lowercase(Locale.ROOT),
                            seq = row.seq + 1L,
                            updatedAt = now,
                            processToken = "",
                        ),
                    )
                } else if (row.processToken.isNotEmpty() || row.status != rowStatusLower) {
                    dao.upsertWork(row.copy(status = rowStatusLower, processToken = ""))
                }
                return
            }

            val runningSearch = cp.searchBatches.firstOrNull {
                it.status == DistillSelectionBatchStatus.RUNNING ||
                    it.clarifyStatus == DistillSelectionBatchStatus.RUNNING
            }
            val runningTurn = cp.distillTurns.firstOrNull { it.status == DistillSelectionBatchStatus.RUNNING }

            // HANDING_OFF happens after AI selection already finished and froze ranges.
            // Never disguise it as a lost AI model receipt: verify actual downstream receipts
            // (single & separate, non-soft-deleted styles, matching restoreGeneration) and
            // settle to HANDED_OFF or READY for manual takeover without auto-resending.
            if (cp.status == DistillSelectionStatus.HANDING_OFF && runningSearch == null && runningTurn == null) {
                val expectedGen = row.restoreGeneration.takeIf { it == cp.restoreGeneration }
                val receipts = if (expectedGen != null && cp.downstreamOperationId.isNotBlank()) {
                    inspectSelectionDownstreamReceiptsInTx(dao, cp, expectedGen)
                } else {
                    null
                }
                val nextStatus = if (receipts?.allHandedOff == true) {
                    DistillSelectionStatus.HANDED_OFF
                } else {
                    DistillSelectionStatus.READY
                }
                val nextItems = receipts?.items.orEmpty()
                val nextError = when {
                    nextStatus == DistillSelectionStatus.HANDED_OFF -> null
                    receipts?.hasGenerationMismatch == true -> DistillErrorCodes.RESTORE_GENERATION_CHANGED
                    nextItems.any { it.errorCode != null } -> DistillSelectionErrorCodes.HANDOFF_FAILED
                    else -> null
                }
                val nextCp = cp.copy(
                    status = nextStatus,
                    phase = DistillSelectionPhase.DONE,
                    pauseRequested = false,
                    stopRequested = false,
                    processToken = "",
                    unconfirmedStep = null,
                    downstreamJobs = nextItems,
                    errorCode = nextError,
                    errorHttpStatus = null,
                    canRetryNonStream = false,
                    updatedAt = now,
                )
                val encoded = encodeWorkPayload(DistillSelectionCheckpoint.serializer(), nextCp, rawPayload)
                val newBlobId = DistillChunkCodec.writeBlob(dao, encoded)
                dao.upsertWork(
                    row.copy(
                        status = nextStatus.name.lowercase(Locale.ROOT),
                        seq = row.seq + 1L,
                        payloadBlobId = newBlobId,
                        updatedAt = now,
                        processToken = "",
                    ),
                )
                if (row.payloadBlobId != newBlobId) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, row.payloadBlobId)
                }
                return
            }

            if (cp.status.isActive || runningSearch != null || runningTurn != null) {
                val nextSearchBatches = cp.searchBatches.map { batch ->
                    if (batch.status == DistillSelectionBatchStatus.RUNNING ||
                        batch.clarifyStatus == DistillSelectionBatchStatus.RUNNING
                    ) {
                        val isClarify = batch.mainSearchDone
                        batch.copy(
                            status = DistillSelectionBatchStatus.UNCONFIRMED,
                            clarifyStatus = if (isClarify) DistillSelectionBatchStatus.UNCONFIRMED else batch.clarifyStatus,
                            errorCode = batch.errorCode?.takeIf { it.isNotBlank() } ?: DistillErrorCodes.PROCESS_INTERRUPTED,
                        )
                    } else {
                        batch
                    }
                }
                val nextDistillTurns = cp.distillTurns.map { turn ->
                    if (turn.status == DistillSelectionBatchStatus.RUNNING) {
                        turn.copy(
                            status = DistillSelectionBatchStatus.UNCONFIRMED,
                            errorCode = turn.errorCode?.takeIf { it.isNotBlank() } ?: DistillErrorCodes.PROCESS_INTERRUPTED,
                        )
                    } else {
                        turn
                    }
                }
                val nextUnconfirmedStep = cp.unconfirmedStep ?: when {
                    runningSearch != null -> {
                        val sourceTitle = cp.sources.firstOrNull { it.materialId == runningSearch.materialId }?.title
                        DistillSelectionUnconfirmedStep(
                            kind = if (runningSearch.mainSearchDone) {
                                DistillSelectionUnconfirmedKind.SEARCH_CLARIFY
                            } else {
                                DistillSelectionUnconfirmedKind.SEARCH_BATCH
                            },
                            stepId = runningSearch.id,
                            materialId = runningSearch.materialId,
                            materialTitle = sourceTitle,
                            blockId = runningSearch.blockId,
                            label = runningSearch.query.ifBlank { sourceTitle.orEmpty() },
                            errorCode = DistillErrorCodes.PROCESS_INTERRUPTED,
                        )
                    }
                    runningTurn != null -> DistillSelectionUnconfirmedStep(
                        kind = DistillSelectionUnconfirmedKind.DISTILL_TURN,
                        stepId = "turn-${runningTurn.turnIndex}",
                        label = "第 ${runningTurn.turnIndex} 轮取阅",
                        errorCode = DistillErrorCodes.PROCESS_INTERRUPTED,
                    )
                    else -> null
                }
                val nextStatus = DistillSelectionStatus.NEEDS_VERIFICATION
                val nextError = when {
                    nextUnconfirmedStep != null -> DistillSelectionErrorCodes.UNCONFIRMED_STEP_PENDING
                    !cp.errorCode.isNullOrBlank() -> cp.errorCode
                    else -> DistillErrorCodes.PROCESS_INTERRUPTED
                }
                val nextCp = cp.copy(
                    status = nextStatus,
                    pauseRequested = false,
                    stopRequested = false,
                    processToken = "",
                    searchBatches = nextSearchBatches,
                    distillTurns = nextDistillTurns,
                    unconfirmedStep = nextUnconfirmedStep,
                    errorCode = nextError,
                    updatedAt = now,
                )
                val encoded = encodeWorkPayload(DistillSelectionCheckpoint.serializer(), nextCp, rawPayload)
                val newBlobId = DistillChunkCodec.writeBlob(dao, encoded)
                dao.upsertWork(
                    row.copy(
                        status = nextStatus.name.lowercase(Locale.ROOT),
                        seq = row.seq + 1L,
                        payloadBlobId = newBlobId,
                        updatedAt = now,
                        processToken = "",
                    ),
                )
                if (row.payloadBlobId != newBlobId) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, row.payloadBlobId)
                }
            } else {
                val alignedRowStatus = cp.status.name.lowercase(Locale.ROOT)
                val clearPayloadToken = cp.processToken.isNotEmpty()
                if (row.processToken.isEmpty() && !clearPayloadToken && row.status == alignedRowStatus) return
                var blobId = row.payloadBlobId
                if (clearPayloadToken) {
                    val encoded = encodeWorkPayload(
                        DistillSelectionCheckpoint.serializer(),
                        cp.copy(processToken = ""),
                        rawPayload,
                    )
                    blobId = DistillChunkCodec.writeBlob(dao, encoded)
                }
                dao.upsertWork(
                    row.copy(
                        status = alignedRowStatus,
                        payloadBlobId = blobId,
                        processToken = "",
                    ),
                )
                if (blobId != row.payloadBlobId) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, row.payloadBlobId)
                }
            }
        }

        private suspend fun freezeGenericWorkInTx(
            dao: DistillDao,
            row: DistillWorkEntity,
            now: Long,
        ) {
            if (row.status.lowercase(Locale.ROOT) in ACTIVE_GENERIC_WORK_STATUSES) {
                val frozenStatus = if (isUppercaseStatus(row.status)) "NEEDS_VERIFICATION" else "needs_verification"
                dao.upsertWork(
                    row.copy(
                        status = frozenStatus,
                        seq = row.seq + 1L,
                        updatedAt = now,
                        processToken = "",
                    ),
                )
            } else if (row.processToken.isNotEmpty()) {
                dao.upsertWork(row.copy(processToken = ""))
            }
        }

        private fun isUppercaseStatus(raw: String): Boolean =
            raw.isNotEmpty() && raw == raw.uppercase(Locale.ROOT) && raw != raw.lowercase(Locale.ROOT)

        private fun <T> encodeWorkPayload(
            serializer: KSerializer<T>,
            value: T,
            originalRaw: String,
        ): String {
            val extensions = runCatching {
                val descriptor = serializer.descriptor
                JsonInstant.parseToJsonElement(originalRaw).jsonObject.filterKeys {
                    descriptor.getElementIndex(it) < 0
                }
            }.getOrDefault(emptyMap())
            return if (extensions.isEmpty()) {
                JsonInstant.encodeBuffered(serializer, value)
            } else {
                JsonObject(extensions + JsonInstant.encodeToJsonElement(serializer, value).jsonObject).toString()
            }
        }

        private data class SavedChat(
            val id: String,
            val inlineSession: String?,
            val hasHistory: Boolean,
            val forkPhase: String?,
            val hasRelatedTools: Boolean,
            val generation: Long,
            val assistantId: String,
            val replyEpoch: Long,
        )

        @OptIn(ExperimentalSerializationApi::class)
        private suspend fun detachAgySessions(
            room: AppDatabase,
            json: Json,
            source: AppDatabase? = null,
        ) {
            val db = room.openHelper.writableDatabase
            db.execSQL(
                """DELETE FROM operation_receipts WHERE domain IN
                   ('WORKSPACE_BINDING','WORKSPACE_SELECTION','BACKGROUND_SHELL','REPLY','AGY')
                   OR operation_id LIKE 'agy:%' OR operation_id LIKE 'agy-restore:%'"""
            )
            db.execSQL("DELETE FROM reply_turn")
            db.execSQL("UPDATE reply_tail SET local_source_key = NULL WHERE local_source_key IS NOT NULL")
            db.execSQL("UPDATE board_steward SET cli_session = '' WHERE cli_session <> ''")
            // Keep the request and its materials for explicit retry, without a valid automatic destination.
            db.execSQL(
                """UPDATE board_steward_inbox SET target = CASE WHEN target IS NULL THEN '{}'
                   WHEN json_valid(target) THEN json_remove(target, '$.path') ELSE target END"""
            )
            db.execSQL(
                """UPDATE work_attempt SET session_id = NULL, connection_id = NULL
                   WHERE session_id IS NOT NULL OR connection_id IS NOT NULL"""
            )
            db.execSQL(CODEX_DIALOG_CLEANUP_SQL)
            // Imported input may be recovered as a draft. It cannot dispatch under the destination's grants.
            db.execSQL(
                """UPDATE operation_receipts SET phase = 'UNCONFIRMED', after_token = ''
                   WHERE domain = 'CHAT_SEND' AND phase IN ('WRITING', 'UNCONFIRMED')"""
            )
            db.execSQL("DELETE FROM chat_send_input WHERE parts = ''")
            db.execSQL(
                """UPDATE chat_send_input SET target = json_patch(target,
                    '{"workspace":null,"historyChoice":null,"replyEpoch":null,"forkStamp":null,"cliChoiceHash":null,
                      "destination":"","needsReview":true,"holdReason":"IMPORTED"}')
                    WHERE json_valid(target)"""
            )
            db.execSQL(
                "UPDATE operation_receipts SET phase = 'HELD', after_token = '' WHERE domain = 'CHAT_SEND' AND phase != 'UNCONFIRMED' " +
                    "AND operation_id IN (SELECT operation_id FROM chat_send_input)"
            )
            db.execSQL(
                "DELETE FROM operation_receipts WHERE domain = 'CHAT_SEND' AND phase != 'UNCONFIRMED' " +
                    "AND operation_id NOT IN (SELECT operation_id FROM chat_send_input)"
            )
            // Keep large legacy drafts out of CursorWindow and close each page before updating its rows.
            var lastId: String? = null
            while (true) {
                val after = if (lastId == null) "" else "WHERE c.id > ?"
                val page = db.query(
                    """SELECT id, cli_session, has_history, fork_phase, has_related_tools, generation, assistant_id, reply_epoch FROM (
                        SELECT c.id, CASE WHEN length(CAST(c.cli_session AS BLOB)) <= $INLINE_CLI_BYTES
                            THEN c.cli_session END AS cli_session,
                            c.generation, c.assistant_id, c.reply_epoch,
                            EXISTS (SELECT 1 FROM reply_tail t WHERE t.conversation_id = c.id) OR
                            EXISTS (SELECT 1 FROM operation_receipts d WHERE d.domain = 'MESSAGE_DELETE_REFERENCES'
                                AND d.object_key = 'conversation:' || c.id) OR
                            EXISTS (SELECT 1 FROM message_node n WHERE n.conversation_id = c.id AND
                                (instr(n.messages, '"tool"') > 0 OR instr(n.messages, '"tool_result"') > 0)) AS has_history,
                            (SELECT phase FROM operation_receipts r WHERE r.domain = 'CHAT_FORK'
                                AND r.object_key = 'conversation:' || c.id LIMIT 1) AS fork_phase,
                            EXISTS (SELECT 1 FROM board_steward_message b WHERE b.conversation_id = c.id AND
                                (instr(b.message, '"tool"') > 0 OR instr(b.message, '"tool_result"') > 0)) OR
                            EXISTS (SELECT 1 FROM chat_send_input q WHERE q.conversation_id = c.id AND
                                (instr(q.parts, '"tool"') > 0 OR instr(q.parts, '"tool_result"') > 0)) AS has_related_tools
                        FROM conversationentity c $after ORDER BY c.id LIMIT 32
                    ) ORDER BY id""",
                    listOfNotNull(lastId).toTypedArray(),
                ).use { cursor ->
                    buildList {
                        while (cursor.moveToNext()) {
                            val inlineSession = if (cursor.isNull(1)) null else cursor.getString(1)
                            add(SavedChat(
                                cursor.getString(0), inlineSession, cursor.getInt(2) != 0, cursor.getString(3), cursor.getInt(4) != 0,
                                cursor.getLong(5), cursor.getString(6), cursor.getLong(7),
                            ))
                        }
                    }
                }
                if (page.isEmpty()) break
                lastId = page.last().id
                for (saved in page) {
                    val (id, inlineSession, hasHistory, forkPhase, hasRelatedTools) = saved
                    currentCoroutineContext().ensureActive()
                    if (inlineSession == "" && !hasHistory && forkPhase == null && !hasRelatedTools) continue
                    val raw = inlineSession ?: db.compileStatement(
                        "SELECT cli_session FROM conversationentity WHERE id = ?"
                    ).use { read ->
                        read.bindString(1, id)
                        checkNotNull(read.simpleQueryForString())
                    }
                    val session = if (raw.isEmpty()) null else runCatching {
                        json.decodeFromString<ConversationCliSession>(raw)
                    }.getOrNull()?.takeIf { it.agentId == CliAgent.AGY }
                    // The live chat may have switched paths or been replaced since VACUUM INTO.
                    val chatId = Uuid.parseOrNull(id)
                    val journal = if (source != null && chatId != null && (hasHistory || forkPhase != null)) {
                        ContextJournal.replyPolicyState(chatId).takeIf { (policy, cleared) ->
                            val needed = forkPhase != null || policy != ContextPolicy() || cleared.isNotEmpty()
                            needed && source.operationReceiptDao().matchesSendPath(
                                id, saved.generation, saved.assistantId, saved.replyEpoch,
                            )
                        }
                    } else null
                    val restricted = forkPhase != null && forkPhase != "FORK_GONE" &&
                        (forkPhase !in setOf("FORK_READY", "FORK_PREFIX") || journal?.first != ContextPolicy())
                    val assistant = if (journal != null) Uuid.parseOrNull(saved.assistantId) else null
                    val update = if (hasHistory && journal != null && chatId != null && assistant != null) {
                        ReplyPolicyUpdate(
                            Conversation(chatId, assistant, messageNodes = emptyList(), cliSession = session),
                            journal.first, journal.second,
                        )
                    } else null
                    val rerolls = session?.pendingTurns().orEmpty().mapNotNull { encoded ->
                        val turn = runCatching { JsonInstant.decodeFromString<AgyPendingTurn>(encoded) }.getOrNull()
                        turn?.rerolled?.let { turn.question to it }
                    }.groupBy({ it.first }, { it.second })
                    room.withTransaction {
                        if (hasHistory || rerolls.isNotEmpty()) room.detachImportedHistory(id, rerolls, update)
                        if (hasRelatedTools) room.detachRelatedTools(id)
                        if (session != null) {
                            val detached = session.detachedForImport().let {
                                if (restricted) it.copy(agyBindingStatus = "UNKNOWN", agyFirstNode = null) else it
                            }
                            if (session != detached) {
                                // A cleared local field can be omitted by @EncodeDefault(NEVER).
                                val descriptor = ConversationCliSession.serializer().descriptor
                                val extensions = json.parseToJsonElement(raw).jsonObject.filterKeys {
                                    descriptor.getElementIndex(it) < 0
                                }
                                val updated = JsonObject(extensions + json.encodeToJsonElement(detached).jsonObject)
                                db.execSQL("UPDATE conversationentity SET cli_session = ? WHERE id = ?", arrayOf(updated.toString(), id))
                            }
                        }
                        if (restricted) {
                            db.execSQL(
                                """UPDATE operation_receipts SET operation_id = ?, phase = 'FORK_DETACHED',
                                   before_token = '', after_token = '', error_code = ''
                                   WHERE domain = 'CHAT_FORK' AND object_key = ?""",
                                arrayOf("fork-import:$id", "conversation:$id"),
                            )
                        }
                    }
                }
            }
            db.execSQL("DELETE FROM operation_receipts WHERE domain IN ('MESSAGE_DELETE', 'MESSAGE_DELETE_REFERENCES')")
            db.execSQL(
                """DELETE FROM operation_receipts WHERE domain = 'CHAT_FORK' AND
                   (phase <> 'FORK_DETACHED' OR NOT EXISTS (
                       SELECT 1 FROM conversationentity WHERE id = substr(operation_receipts.object_key, length('conversation:') + 1)
                   ))"""
            )
            sanitizeWorkspaceSandboxConfigs(db, validateUrls = source == null)
            // Do not ship retired grants or private pointers from SQLite's freed pages.
            if (source != null) db.execSQL("VACUUM")
        }

        private fun sanitizeWorkspaceSandboxConfigs(
            db: androidx.sqlite.db.SupportSQLiteDatabase,
            validateUrls: Boolean,
        ) {
            val tableExists = db.query(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'workspace_sandbox_configs' LIMIT 1",
            ).use { it.moveToFirst() }
            if (!tableExists) return
            db.execSQL(
                """UPDATE workspace_sandbox_configs
                   SET sandbox_id = NULL, applied_domain = NULL, secret_ref = NULL
                   WHERE sandbox_id IS NOT NULL OR applied_domain IS NOT NULL OR secret_ref IS NOT NULL""",
            )
            if (validateUrls) {
                db.query("SELECT workspace_id, service, api_url FROM workspace_sandbox_configs").use { cursor ->
                    while (cursor.moveToNext()) {
                        val service = cursor.getString(1)?.trim().orEmpty()
                        val apiUrl = cursor.getString(2)?.trim().orEmpty()
                        if (apiUrl.isEmpty() && service.equals("custom", ignoreCase = true)) continue
                        // Fail closed on embedded userinfo, invalid scheme, query, or fragment in restored backups.
                        me.rerere.workspace.sandbox.parseSandboxApiUrl(apiUrl)
                    }
                }
            }
        }

        private const val INLINE_CLI_BYTES = 64 * 1024
        private const val TEMP_DIR_NAME = "backup-tmp"
        private const val IO_BUFFER_BYTES = 64 * 1024

        private val STORED_EXTENSIONS = setOf(
            "jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "avif",
            "mp4", "mkv", "webm", "mov",
            "mp3", "m4a", "aac", "ogg", "opus", "flac",
            "zip", "charx", "gz", "zst", "woff2",
        )

        private val ATTACHMENT_FOLDERS = listOf(
            FileFolders.UPLOAD, FileFolders.SKILLS, FileFolders.FONTS, FileFolders.MEDIA_CREATION,
            FileFolders.CHARACTERS, FileFolders.LIBRARY, FileFolders.BOARDS, FileFolders.COMPANION_MATERIALS,
            FileFolders.READING_BACKGROUNDS, FileFolders.DISTILL_COVERS, FileFolders.DISTILL_MATERIALS, WorkVault.DIRECTORY, "work-projects",
        )

        /** 连同子目录一起备份；其余目录只有顶层文件。 */
        private val NESTED_ATTACHMENT_FOLDERS =
            setOf(FileFolders.SKILLS, FileFolders.MEDIA_CREATION, FileFolders.CHARACTERS, FileFolders.LIBRARY, FileFolders.BOARDS, FileFolders.COMPANION_MATERIALS, WorkVault.DIRECTORY)

        internal fun shouldStoreUncompressed(entryName: String): Boolean {
            val ext = entryName.substringAfterLast('.', missingDelimiterValue = "").lowercase(Locale.ROOT)
            return ext in STORED_EXTENSIONS
        }

        internal fun addArchiveFile(
            zip: ZipOutputStream,
            file: File,
            name: String,
            buffer: ByteArray,
        ) {
            if (shouldStoreUncompressed(name)) {
                val crc = CRC32()
                var size = 0L
                file.inputStream().use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read > 0) {
                            crc.update(buffer, 0, read)
                            size += read
                        }
                    }
                }
                val entry = ZipEntry(name).apply {
                    method = ZipEntry.STORED
                    this.size = size
                    compressedSize = size
                    this.crc = crc.value
                }
                zip.putNextEntry(entry)
                var written = 0L
                file.inputStream().use { input ->
                    while (written < size) {
                        val toRead = minOf(buffer.size.toLong(), size - written).toInt()
                        val read = input.read(buffer, 0, toRead)
                        check(read > 0) { "Concurrent truncation while archiving $name" }
                        zip.write(buffer, 0, read)
                        written += read
                    }
                }
                zip.closeEntry()
            } else {
                zip.putNextEntry(ZipEntry(name))
                file.inputStream().use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read > 0) zip.write(buffer, 0, read)
                    }
                }
                zip.closeEntry()
            }
        }

        internal fun isManagedAttachmentPath(name: String): Boolean {
            val folder = name.substringBefore('/')
            if (folder !in ATTACHMENT_FOLDERS || '/' !in name) return false
            val relative = name.substringAfter('/')
            if (folder == FileFolders.READING_BACKGROUNDS) return ReadingFiles.assetName.matches(relative)
            if (folder == FileFolders.DISTILL_COVERS) return DistillCoverFiles.isValidCoverId(relative)
            if (folder == FileFolders.DISTILL_MATERIALS) return DistillMaterialFiles.isValidName(relative)
            if (relative.isBlank() || relative.startsWith('/') || '\\' in relative) return false
            if (relative.split('/').any { it == ".." || it == "." || it.isBlank() }) return false
            return folder in NESTED_ATTACHMENT_FOLDERS || '/' !in relative
        }

        fun backupTempDir(context: Context): File =
            File(context.cacheDir, TEMP_DIR_NAME).apply { mkdirs() }

        fun cleanupTempDir(context: Context) {
            File(context.cacheDir, TEMP_DIR_NAME).deleteRecursively()
        }

        private fun pendingRestore(context: Context, installReplyScope: () -> Unit = {}) = PendingRestore(
            root = File(context.noBackupFilesDir, "backup-restore"),
            databaseFile = context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME),
            filesDir = context.filesDir,
            receiptFile = BackupDeviceStateStore.receiptFile(context),
            beforeDatabaseInstall = {
                // Restoring on the same installation must not reuse noBackup activations
                // that happen to have the same mount IDs as the restored database.
                val activationFile = File(context.noBackupFilesDir, "workspace_device_mount_activations.enc")
                check(!activationFile.exists() || activationFile.delete()) {
                    "Cannot invalidate device directory activations before database restore"
                }
                installReplyScope()
            },
            clearDirectoriesOnDatabaseRestore = listOf(
                ContextJournal.replyRestoreDirectory(context),
                File(context.noBackupFilesDir, "configuration-results"),
                File(context.noBackupFilesDir, "chat-drafts"),
                File(context.noBackupFilesDir, me.rerere.rikkihub.data.repository.DraftHandoffStore.DIRECTORY),
                File(context.noBackupFilesDir, "agy-tool-results"),
                File(context.noBackupFilesDir, "agy-revisions"),
                File(context.noBackupFilesDir, me.rerere.rikkihub.data.workspace.WorkspaceRemoteSecretStore.SECRETS_DIR_NAME),
                File(context.noBackupFilesDir, me.rerere.rikkihub.data.workspace.WorkspaceSandboxSecretStore.SECRETS_DIR_NAME),
                File(context.noBackupFilesDir, me.rerere.rikkihub.service.BackgroundShellLogStore.DIR_NAME),
                File(context.noBackupFilesDir, me.rerere.rikkihub.ui.pages.translator.TranslatorDraftStore.DIR_NAME),
            ),
        )

        /** Must finish before Koin, Room, SettingsStore or any background consumers are initialized. */
        suspend fun applyPendingRestore(
            context: Context,
            json: Json,
            prepareDatabase: (suspend (File) -> Unit)? = null,
        ): Boolean = withContext(Dispatchers.IO) {
            GlobalContext.getOrNull()?.getOrNull<ConversationRepository>()?.clearBaselines()
            var restoredDatabase = false
            var installReplyScope: () -> Unit = {}
            val prepare: suspend (File) -> Unit = prepareDatabase ?: { file ->
                DatabaseBackup.normalize(context, file)
                val room = AppDatabaseFactory.create(context, file.absolutePath, initFts = false)
                try {
                    prepareRestoredDatabase(room, json)
                    val chats = room.openHelper.readableDatabase.query(
                        "SELECT DISTINCT conversation_id FROM reply_tail"
                    ).use { rows -> buildSet { while (rows.moveToNext()) add(rows.getString(0)) } }
                    if (chats.isNotEmpty()) installReplyScope = ContextJournal.prepareReplyRestore(context, chats)
                } finally {
                    room.close()
                }
                DatabaseBackup.removeSidecars(file)
                RandomAccessFile(file, "rw").use { it.fd.sync() }
            }
            pendingRestore(context) { installReplyScope() }.apply(
                prepareDatabase = { file ->
                    prepare(file)
                    restoredDatabase = true
                },
                onDatabaseOnlyRestore = {
                    SettingsStore.detachDistillLinksAfterDatabaseRestore(context)
                },
            ) { settingsJson ->
                SettingsStore.restoreBeforeInitialization(
                    context,
                    json.decodeFromString<Settings>(SettingsJsonMigrator.migrate(settingsJson)).portableCliSettings(),
                    restoredDatabase = restoredDatabase,
                )
            }.also { restored ->
                if (restored) me.rerere.rikkihub.data.freehand.FreehandTranscriptStore.clear(context.noBackupFilesDir)
            }
        }
    }
}

internal fun ConversationCliSession.detachedForImport(): ConversationCliSession =
    if (agentId == CliAgent.AGY) detachedForWorkspaceChange().copy(permissionModeExplicit = false) else this

internal fun ConversationCliSession.detachedForWorkspaceChange(): ConversationCliSession {
    // The first settings reconciliation after restore must not widen an imported history boundary.
    val boundary = when (agyBindingStatus) {
        "NOT_INCLUDED", "PARTIAL", "UNKNOWN", "NEEDS_CHOICE" -> agyBindingStatus
        "WAITING_SOURCE" -> "NEEDS_CHOICE"
        else -> null
    }
    // A lost receipt is not evidence that a saved-only message can be sent again.
    val omitted = buildSet {
        addAll(agyOmitted)
        for (encoded in pendingTurns()) {
            val turn = runCatching { JsonInstant.decodeFromString<AgyPendingTurn>(encoded) }.getOrNull() ?: continue
            turn.awaiting.mapTo(this) { it.toString() }
        }
    }
    return reset().copy(
        agyBindingStatus = boundary,
        agyFirstNode = agyFirstNode.takeIf { boundary != null },
        agyQuestionByAnswer = agyQuestionByAnswer,
        agyCarried = agyCarried,
        agyCarriedByQuestion = agyCarriedByQuestion,
        agyPartlyCarried = agyPartlyCarried,
        agyOmitted = omitted,
    )
}

internal fun Settings.portableCliSettings(): Settings = copy(
    builtInCliEnvOverrides = builtInCliEnvOverrides.map { agent ->
        if (agent.id != CliAgent.AGY) agent else agent.copy(envVars = agent.envVars.filterNot { it.name == "GEMINI_API_KEY" })
    },
    providers = providers.map { provider ->
        if (provider !is ProviderSetting.AntigravityCli) provider else ProviderSetting.AntigravityCli(
            name = provider.name,
            enabled = provider.enabled,
            models = provider.models.map { it.cliModelIdentity(keepCapabilities = false) },
            needsBinding = provider.models.isNotEmpty() || provider.hostId != null || provider.needsBinding,
            avatar = provider.avatar,
        )
    },
)

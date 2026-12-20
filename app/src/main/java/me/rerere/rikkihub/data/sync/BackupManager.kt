package me.rerere.rikkihub.data.sync

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToStream
import me.rerere.rikkihub.BuildConfig
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeRunLogStore
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.db.entity.decodeStoredMessages
import me.rerere.rikkihub.data.db.entity.encodeStoredMessages
import me.rerere.rikkihub.data.board.WorkArchive
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.datastore.cliModelIdentity
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.creator.storage.removeLegacyCreatorData
import me.rerere.rikkihub.data.datastore.withAssistantDefaults
import me.rerere.rikkihub.data.datastore.migration.SettingsJsonMigrator
import me.rerere.rikkihub.data.datastore.migration.TAVERN_CONVERSATION_ASSISTANTS_SQL
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.AppDatabaseFactory
import me.rerere.rikkihub.data.db.SQLiteConfiguration
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.files.MediaCreationFiles
import me.rerere.rikkihub.data.files.ReadingFiles
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.vault.WorkVault
import me.rerere.rikkihub.data.vault.backupVault
import me.rerere.rikkihub.data.vault.prepareVaultRestore
import me.rerere.rikkihub.data.vault.readVaultPart
import me.rerere.rikkihub.ui.theme.fromStorage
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

data class PreparedSnapshotArchive(
    val file: File,
    val conversationCount: Int,
    val messageNodeCount: Int,
    val databaseBytes: Long,
    val appVersionName: String,
    val appVersionCode: Int,
    val databaseSchemaVersion: Int,
    val noteCount: Int = 0,
)

/** Shared archive format and restore lifecycle for local, WebDAV and S3 backups. */
class BackupManager(
    private val context: Context,
    private val database: AppDatabase,
    private val settingsStore: SettingsStore,
    private val json: Json,
    private val openStagedDatabase: (File) -> AppDatabase = { file ->
        AppDatabaseFactory.create(context, file.absolutePath, initFts = false)
    },
) {
    private val restoreMutex = Mutex()
    private val activeOperations = AtomicInteger(0)

    val isBusy: Boolean get() = activeOperations.get() > 0

    suspend fun hasLiveData(): Boolean = withContext(Dispatchers.IO) {
        database.conversationDao().countAll() > 0 || database.messageNodeDao().countAll() > 0 ||
            database.noteDao().countAll() > 0 || database.workDao().hasDocuments()
    }

    fun hasPendingRestore(): Boolean = pendingRestore(context).hasPending()

    suspend fun createBackup(
        includeDatabase: Boolean,
        includeFiles: Boolean,
        encryptPassword: String? = null,
    ): File = withContext(Dispatchers.IO) {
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
                if (!encryptPassword.isNullOrEmpty()) {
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
        val settings = settingsStore.settingsFlowRaw.first().portableCliSettings()
        var conversationCount = 0
        var messageNodeCount = 0
        var noteCount = 0
        var databaseBytes = 0L
        var attachmentFileCount = 0

        ZipOutputStream(BufferedOutputStream(FileOutputStream(archive), IO_BUFFER_BYTES)).use { zip ->
            val buffer by lazy(LazyThreadSafetyMode.NONE) { ByteArray(IO_BUFFER_BYTES) }
            zip.putNextEntry(ZipEntry("settings.json"))
            json.encodeToStream(Settings.serializer(), settings, zip)
            zip.closeEntry()

            if (includeDatabase) {
                val snapshot = File(staging, SQLiteConfiguration.DATABASE_NAME)
                try {
                    DatabaseBackup.createSnapshot(database.openHelper.writableDatabase, snapshot)
                    val copy = openStagedDatabase(snapshot)
                    try {
                        detachAgySessions(copy, json)
                        DatabaseBackup.checkpoint(copy.openHelper.writableDatabase)
                    } finally {
                        copy.close()
                    }
                    DatabaseBackup.removeSidecars(snapshot)
                    databaseBytes = snapshot.length()
                    conversationCount = database.conversationDao().countAll()
                    messageNodeCount = database.messageNodeDao().countAll()
                    noteCount = database.noteDao().countAll()
                    addArchiveFile(zip, snapshot, DatabaseBackup.ARCHIVE_DATABASE, buffer)
                } finally {
                    snapshot.delete()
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
            if (includeFiles) {
                attachmentFileCount += backupVault(context.filesDir, zip)
                for (folder in ATTACHMENT_FOLDERS) {
                    if (folder == WorkVault.DIRECTORY) continue
                    val directory = File(context.filesDir, folder)
                    val files = when (folder) {
                        "work-projects" -> sequenceOf(File(directory, "state.json"))
                        FileFolders.READING_BACKGROUNDS -> ReadingFiles.references(settings).asSequence()
                            .mapNotNull { ReadingFiles.asset(context, it) }
                            .filter(ReadingFiles::matches)
                        in NESTED_ATTACHMENT_FOLDERS -> directory.walkTopDown().asSequence()
                        else -> directory.listFiles().orEmpty().asSequence()
                    }
                    for (file in files.filter { it.isFile }) {
                        currentCoroutineContext().ensureActive()
                        // 还在下载的媒体结果不完整，下完会改名
                        if (folder == FileFolders.MEDIA_CREATION &&
                            file.name.endsWith(MediaCreationFiles.PARTIAL_SUFFIX)
                        ) continue
                        val relative = if (folder in NESTED_ATTACHMENT_FOLDERS) {
                            file.relativeTo(directory).invariantSeparatorsPath
                        } else file.name
                        if (folder == FileFolders.CHARACTERS && isCharacterBookSource("$folder/$relative")) continue
                        PendingRestore.resolveInside(directory, relative)
                        addArchiveFile(zip, file, "$folder/$relative", buffer)
                        attachmentFileCount++
                    }
                }
            }

            val stats = BackupManifestStats(
                conversationCount = conversationCount,
                messageNodeCount = messageNodeCount,
                noteCount = noteCount,
                attachmentFileCount = attachmentFileCount,
                databaseBytes = databaseBytes,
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
                    if (stagedDatabase.exists()) {
                        DatabaseBackup.normalize(context, stagedDatabase)
                        // Reject unsupported schemas before publishing; run supported old migrations on the copy.
                        val room = openStagedDatabase(stagedDatabase)
                        try {
                            room.openHelper.writableDatabase.removeLegacyCreatorData()
                            WorkArchive(room).verifyContents()
                            WorkLedger(room).freezeOnStart()
                            // PendingRestore rotates the local binding generation even for SNAPSHOT and UNDO.
                            // No live ACP grant or session number can survive that change of owner.
                            val db = room.openHelper.writableDatabase
                            detachAgySessions(room, json)
                            DatabaseBackup.checkpoint(db)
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
                        val migrated = SettingsJsonMigrator.migrate(settingsFile.readText(), tavernAssistantIds)
                        val restored = json.decodeFromString<Settings>(migrated)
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
                    if (metadata != null) {
                        PendingRestore.writeDurably(
                            File(staging, PendingRestore.RESTORE_META_FILE_NAME),
                            BackupDeviceStateStore.stateJson.encodeToString(metadata),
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
        require(relative.isNotBlank()) { "Invalid backup attachment: $name" }
        require(folder in NESTED_ATTACHMENT_FOLDERS || '/' !in relative) { "Invalid backup attachment: $name" }
        return true
    }

    companion object {
        private suspend fun detachAgySessions(room: AppDatabase, json: Json) {
            val db = room.openHelper.writableDatabase
            db.execSQL("DELETE FROM operation_receipts WHERE operation_id LIKE 'agy:%' OR operation_id LIKE 'agy-restore:%'")
            val sessions = db.query("SELECT id, cli_session FROM conversationentity WHERE cli_session <> ''").use { cursor ->
                buildMap {
                    while (cursor.moveToNext()) {
                        val session = runCatching {
                            json.decodeFromString<ConversationCliSession>(cursor.getString(1))
                        }.getOrNull()
                        if (session?.agentId == CliAgent.AGY) put(cursor.getString(0), session.reset().copy(agyQuestionByAnswer = session.agyQuestionByAnswer))
                    }
                }
            }
            for ((id, session) in sessions) {
                db.execSQL("UPDATE conversationentity SET cli_session = ? WHERE id = ?",
                    arrayOf(json.encodeToString(session), id))
                if (!session.isFreehandAgy) continue
                val nodes = room.messageNodeDao()
                for (node in nodes.findNodesContaining(id, "acp_run_command")) {
                    val messages = decodeStoredMessages(node.messages)
                    val detached = messages.map(AcpParts::detachFreehandCommands)
                    if (detached == messages) continue
                    val encoded = encodeStoredMessages(detached, CodemodeRunLogStore.MAX_NODE_UTF8_BYTES)
                    db.execSQL("UPDATE message_node SET messages = ? WHERE id = ?", arrayOf(encoded, node.id))
                }
            }
        }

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
            FileFolders.READING_BACKGROUNDS, WorkVault.DIRECTORY, "work-projects",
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
            if (relative.isBlank() || relative.startsWith('/') || '\\' in relative) return false
            if (relative.split('/').any { it == ".." || it == "." || it.isBlank() }) return false
            return folder in NESTED_ATTACHMENT_FOLDERS || '/' !in relative
        }

        fun backupTempDir(context: Context): File =
            File(context.cacheDir, TEMP_DIR_NAME).apply { mkdirs() }

        fun cleanupTempDir(context: Context) {
            File(context.cacheDir, TEMP_DIR_NAME).deleteRecursively()
        }

        private fun pendingRestore(context: Context) = PendingRestore(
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
            },
            clearDirectoriesOnDatabaseRestore = listOf(
                File(context.noBackupFilesDir, "configuration-results"),
                File(context.noBackupFilesDir, "chat-drafts"),
                File(context.noBackupFilesDir, me.rerere.rikkihub.data.workspace.WorkspaceRemoteSecretStore.SECRETS_DIR_NAME),
            ),
        )

        /** Must finish before Koin, Room, SettingsStore or any background consumers are initialized. */
        suspend fun applyPendingRestore(
            context: Context,
            json: Json,
            prepareDatabase: suspend (File) -> Unit = { file ->
                DatabaseBackup.normalize(context, file)
                val room = AppDatabaseFactory.create(context, file.absolutePath, initFts = false)
                try {
                    val db = room.openHelper.writableDatabase
                    db.removeLegacyCreatorData()
                    WorkArchive(room).verifyContents()
                    WorkLedger(room).freezeOnStart()
                    detachAgySessions(room, json)
                    DatabaseBackup.checkpoint(db)
                } finally {
                    room.close()
                }
                DatabaseBackup.removeSidecars(file)
                RandomAccessFile(file, "rw").use { it.fd.sync() }
            },
        ): Boolean = withContext(Dispatchers.IO) {
            GlobalContext.getOrNull()?.getOrNull<ConversationRepository>()?.clearBaselines()
            pendingRestore(context).apply(prepareDatabase) { settingsJson ->
                SettingsStore.restoreBeforeInitialization(
                    context,
                    json.decodeFromString<Settings>(SettingsJsonMigrator.migrate(settingsJson)).portableCliSettings(),
                )
            }.also { restored ->
                if (restored) me.rerere.rikkihub.data.freehand.FreehandTranscriptStore.clear(context.noBackupFilesDir)
            }
        }
    }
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
        )
    },
)

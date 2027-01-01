package me.rerere.rikkihub.data.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.AIAvatar
import me.rerere.rikkihub.data.files.AIAvatarFiles
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.files.ReadingFiles
import me.rerere.workspace.WorkspaceSafeDelete
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal fun restoreGeneration(noBackupFilesDir: File): String {
    val file = File(noBackupFilesDir, "backup-restore/generation")
    return if (!file.exists()) "" else UUID.fromString(file.readText().trim()).toString()
}

/**
 * Staged restores live outside cache and are installed before any database/settings consumers start.
 * The journal and atomic moves allow an interrupted installation to resume on the next launch.
 */
internal class PendingRestore(
    private val root: File,
    private val databaseFile: File,
    private val filesDir: File,
    private val receiptFile: File? = null,
    /** Same-volume directories stashed before DB install, discarded on commit, restored on rollback. */
    private val clearDirectoriesOnDatabaseRestore: List<File> = emptyList(),
    /** Idempotent fail-closed hook, before any restored DB can become live (also on retry). */
    private val beforeDatabaseInstall: () -> Unit = {},
) {
    private val pending get() = File(root, "pending")
    private val databasePath = "database/${databaseFile.name}"
    private val sidecars = listOf("-wal", "-shm", "-journal").map { databasePath + it }

    fun hasPending(): Boolean = pending.isDirectory

    fun createStagingDirectory(): File = synchronized(stagingLock) {
        check(!pending.exists()) { "A backup restore is already pending. Restart the app first." }
        check(root.isDirectory || root.mkdirs()) { "Cannot create backup staging directory" }
        val dir = Files.createTempDirectory(root.toPath(), "preparing-").toFile()
        thisProcessStagingDirs.add(dir.absolutePath)
        dir
    }

    fun publish(staging: File) = synchronized(stagingLock) {
        check(!pending.exists()) { "A backup restore is already pending. Restart the app first." }
        move(staging, pending)
    }

    suspend fun apply(
        prepareDatabase: suspend (File) -> Unit = {},
        onDatabaseOnlyRestore: suspend () -> Unit = {},
        restoreSettings: suspend (String) -> Unit,
    ): Boolean {
        // Completed restores must never be replayed, even if cleanup was interrupted.
        root.listFiles()?.filter {
            it.name.startsWith("completed-") || it.name.startsWith("preparing-")
        }?.forEach { WorkspaceSafeDelete.deleteTreeNoFollow(it) }
        if (!pending.isDirectory) return false

        val metadata = readMetadata()
        val journal = File(pending, "journal.json")
        val entries = if (journal.exists()) {
            // An existing journal may describe an interrupted installation.
            val recorded = try {
                Json.decodeFromString<List<RestoreEntry>>(journal.readText())
            } catch (e: Exception) {
                // The journal is unreadable, so the interrupted install cannot be resumed.
                // Move any stashed originals back over the live files, then quarantine the
                // pending directory instead of aborting every future launch.
                restoreOriginalsBestEffort()
                move(pending, File(root, "failed-${UUID.randomUUID()}"))
                writeReceiptQuietly(
                    outcome = RestoreOutcome.ROLLED_BACK,
                    metadata = metadata,
                    restoredSettings = false,
                    restoredDatabase = false,
                    restoredFilesCount = 0,
                    errorMessage = e.message,
                )
                throw RestoreFailedException(e)
            }
            resumeEntries(recorded)
        } else {
            try {
                buildEntries().also { writeDurably(journal, Json.encodeToString(it)) }
            } catch (e: Exception) {
                // No live files have been changed yet, so this restore can be safely rejected.
                move(pending, File(root, "failed-${UUID.randomUUID()}"))
                writeReceiptQuietly(
                    outcome = RestoreOutcome.ROLLED_BACK,
                    metadata = metadata,
                    restoredSettings = false,
                    restoredDatabase = false,
                    restoredFilesCount = 0,
                    errorMessage = e.message,
                )
                throw RestoreFailedException(e)
            }
        }
        val settings = File(pending, "settings.json")
        val hasSettings = settings.isFile
        val databaseEntry = entries.firstOrNull { it.install && it.path == databasePath }
        val restoredDatabase = databaseEntry != null
        val restoredFilesCount = entries.count {
            it.install && it.path.startsWith("files/") && !isCharacterBookSource(it.path.removePrefix("files/"))
        }

        var installSkippedAvatars = 0
        try {
            // File replacement invalidates pinned sources even on rollback. A settings-only restore
            // rotates assistant bindings in SettingsStore without breaking unrelated file links.
            if (restoredDatabase || restoredFilesCount > 0) {
                writeDurably(File(root, "generation"), UUID.randomUUID().toString())
            }
            if (databaseEntry != null) {
                // Older installations can leave a staged DB or a journal after moving it into place.
                val staged = File(pending, "payload/${databaseEntry.path}")
                val installed = !staged.isFile
                if (installed && databaseEntry.hadOriginal) {
                    check(File(pending, "originals/${databaseEntry.path}").isFile) { "Staged backup database is missing" }
                }
                prepareDatabase(if (installed) databaseFile else staged)
                stashClearedDirectories()
                beforeDatabaseInstall()
            }
            entries.forEach { entry ->
                val target = targetFile(entry.path)
                val original = File(pending, "originals/${entry.path}")
                val source = File(pending, "payload/${entry.path}")
                if (entry.install && entry.path.startsWith("files/${FileFolders.READING_BACKGROUNDS}/")) {
                    require(ReadingFiles.matches(if (source.exists()) source else target)) { "Invalid reading background" }
                }
                if (entry.install && entry.path.startsWith("files/${FileFolders.UPLOAD}/${AIAvatar.FILE_PREFIX}")) {
                    val candidate = if (source.exists()) source else target
                    if (!AIAvatarFiles.verifyRestoredPngStructure(candidate)) {
                        installSkippedAvatars++
                        runCatching { if (source.exists()) source.delete() }
                        android.util.Log.w("PendingRestore", "Skipping invalid avatar during install: ${entry.path}")
                        return@forEach
                    }
                }
                if (entry.install && !source.exists()) {
                    // A previous process already moved this source into place.
                    check(target.isFile) { "Interrupted restore is missing ${entry.path}" }
                } else {
                    if (entry.hadOriginal && !original.exists()) move(target, original)
                    if (entry.install) move(source, target)
                }
            }
            if (hasSettings) {
                restoreSettings(settings.readText())
            } else if (restoredDatabase) {
                onDatabaseOnlyRestore()
            }
        } catch (e: Exception) {
            try {
                rollback(entries)
            } catch (rollbackError: Exception) {
                e.addSuppressed(rollbackError)
                // Do not start the app with a partially restored database. Keep the journal for retry.
                throw e
            }
            move(pending, File(root, "failed-${UUID.randomUUID()}"))
            writeReceiptQuietly(
                outcome = RestoreOutcome.ROLLED_BACK,
                metadata = metadata,
                restoredSettings = false,
                restoredDatabase = false,
                restoredFilesCount = 0,
                errorMessage = e.message,
            )
            throw RestoreFailedException(e)
        }

        // Commit by removing the pending name atomically before any live connection can be opened.
        // If this move fails, startup aborts and the next launch retries the same installation.
        val completed = File(root, "completed-${UUID.randomUUID()}")
        move(pending, completed)
        writeReceiptQuietly(
            outcome = RestoreOutcome.COMMITTED,
            metadata = metadata,
            restoredSettings = hasSettings,
            restoredDatabase = restoredDatabase,
            restoredFilesCount = (restoredFilesCount - installSkippedAvatars).coerceAtLeast(0),
            errorMessage = null,
            skippedAvatarCount = (metadata?.skippedAvatarCount ?: 0) + installSkippedAvatars,
        )
        WorkspaceSafeDelete.deleteTreeNoFollow(completed)
        return true
    }

    private fun readMetadata(): RestoreMetadata? {
        val file = File(pending, RESTORE_META_FILE_NAME)
        if (!file.isFile) return null
        return runCatching {
            BackupDeviceStateStore.stateJson.decodeFromString<RestoreMetadata>(file.readText())
        }.getOrNull()
    }

    private fun writeReceiptQuietly(
        outcome: RestoreOutcome,
        metadata: RestoreMetadata?,
        restoredSettings: Boolean,
        restoredDatabase: Boolean,
        restoredFilesCount: Int,
        errorMessage: String?,
        skippedAvatarCount: Int = 0,
    ) {
        val target = receiptFile ?: return
        runCatching {
            target.parentFile?.let { parent ->
                check(parent.isDirectory || parent.mkdirs()) { "Cannot create receipt directory" }
            }
            val receipt = RestoreReceipt(
                outcome = outcome,
                timestampMillis = System.currentTimeMillis(),
                source = metadata?.source ?: RestoreSource.LOCAL,
                sourceDisplayName = metadata?.sourceDisplayName.orEmpty(),
                restoredSettings = restoredSettings,
                restoredDatabase = restoredDatabase,
                restoredFilesCount = restoredFilesCount,
                preRestoreSnapshotId = metadata?.preRestoreSnapshotId,
                errorMessage = errorMessage,
                acknowledged = false,
                skippedAvatarCount = skippedAvatarCount,
            )
            writeDurably(target, BackupDeviceStateStore.stateJson.encodeToString(receipt))
        }
    }

    private fun resumeEntries(recorded: List<RestoreEntry>): List<RestoreEntry> {
        val duplicates = recorded.filter { it.install && it.path in sidecars }
        if (duplicates.isEmpty()) return recorded

        // An interrupted legacy rollback could have returned the original WAL next to the
        // incoming DB, then moved both into payload. Separate them before opening either DB.
        val database = recorded.single { it.install && it.path == databasePath }
        val staged = File(pending, "payload/$databasePath")
        val saved = File(pending, "originals/$databasePath")
        val moves = duplicates.mapNotNull { entry ->
            val original = File(pending, "originals/${entry.path}")
            val prior = recorded.single { !it.install && it.path == entry.path }
            check(prior.hadOriginal == entry.hadOriginal) { "Inconsistent restore journal for ${entry.path}" }
            if (!entry.hadOriginal || original.isFile) return@mapNotNull null
            check(database.hadOriginal && listOf(databaseFile, staged, saved).count { it.isFile } == 2) {
                "Cannot identify the original and incoming databases"
            }
            val live = targetFile(entry.path)
            val incoming = File(pending, "payload/${entry.path}")
            val source = when {
                !saved.exists() && live.isFile -> return@mapNotNull null
                saved.isFile && live.isFile && !incoming.exists() -> live
                staged.isFile && !live.exists() && incoming.isFile -> incoming
                else -> error("Cannot identify original database sidecar ${entry.path}")
            }
            source to original
        }
        // Keep the journal and every copy on ambiguity. Retrying an interrupted move is safe.
        moves.forEach { (source, original) -> move(source, original) }
        return recorded.filterNot { it.install && it.path in sidecars }
    }

    private fun buildEntries(): List<RestoreEntry> {
        val payload = File(pending, "payload")
        // prepareDatabase consumes the staged WAL. Only the resulting standalone database is installed.
        val paths = payload.walkTopDown().filter { it.isFile }.map {
            it.relativeTo(payload).invariantSeparatorsPath
        }.filterNot { it in sidecars }.toList().sorted()
        val entries = paths.map { path ->
            RestoreEntry(path, install = true, hadOriginal = targetFile(path).exists())
        }.toMutableList()
        if (databasePath in paths) {
            for (path in sidecars) {
                entries.add(0, RestoreEntry(path, install = false, hadOriginal = targetFile(path).exists()))
            }
        }
        return entries
    }

    private fun stashClearedDirectories() {
        for (dir in clearDirectoriesOnDatabaseRestore) {
            val stashed = File(pending, "stashed-dirs/${dir.name}")
            if (dir.exists()) {
                if (stashed.exists()) {
                    // Interrupted retry left an earlier stash; remove the re-created live dir so the stash stays authoritative.
                    check(WorkspaceSafeDelete.deleteTreeNoFollow(dir)) { "Cannot clear ${dir.name} before database restore" }
                } else {
                    move(dir, stashed)
                }
            }
        }
    }

    private fun restoreStashedDirectories(bestEffort: Boolean = false) {
        for (dir in clearDirectoriesOnDatabaseRestore) {
            val stashed = File(pending, "stashed-dirs/${dir.name}")
            if (!stashed.exists()) continue
            if (bestEffort) {
                runCatching {
                    WorkspaceSafeDelete.deleteTreeNoFollow(dir)
                    move(stashed, dir)
                }
            } else {
                check(WorkspaceSafeDelete.deleteTreeNoFollow(dir)) { "Cannot restore ${dir.name} during rollback" }
                move(stashed, dir)
            }
        }
    }

    private fun rollback(entries: List<RestoreEntry>) {
        entries.asReversed().forEach { entry ->
            val target = targetFile(entry.path)
            val original = File(pending, "originals/${entry.path}")
            val source = File(pending, "payload/${entry.path}")
            if (entry.install && !source.exists() && target.exists() && (!entry.hadOriginal || original.exists())) {
                move(target, source)
                if (target == databaseFile) {
                    for (path in sidecars) {
                        val sidecar = targetFile(path)
                        if (sidecar.exists()) move(sidecar, File(pending, "payload/$path"))
                    }
                }
            }
            if (original.exists()) move(original, target)
        }
        restoreStashedDirectories(bestEffort = false)
    }

    /**
     * Used when the journal itself is unreadable: the originals directory mirrors the
     * target layout, so every stashed original can be put back without the journal.
     */
    private fun restoreOriginalsBestEffort() {
        val originals = File(pending, "originals")
        originals.walkTopDown().filter { it.isFile }.forEach { original ->
            runCatching {
                move(original, targetFile(original.relativeTo(originals).invariantSeparatorsPath))
            }
        }
        restoreStashedDirectories(bestEffort = true)
    }

    private fun targetFile(path: String): File {
        return when {
            path.startsWith("database/") -> {
                val name = path.removePrefix("database/")
                require(path == databasePath || path in sidecars) {
                    "Invalid restore database path"
                }
                File(databaseFile.parentFile, name)
            }
            path.startsWith("files/") -> {
                val relative = path.removePrefix("files/")
                if (relative.startsWith("${FileFolders.READING_BACKGROUNDS}/")) {
                    require(BackupManager.isManagedAttachmentPath(relative)) { "Invalid reading background path" }
                }
                if (relative.startsWith("${FileFolders.DISTILL_COVERS}/")) {
                    require(BackupManager.isManagedAttachmentPath(relative)) { "Invalid distill cover path" }
                }
                if (relative.startsWith("${FileFolders.DISTILL_MATERIALS}/")) {
                    require(BackupManager.isManagedAttachmentPath(relative)) { "Invalid distill material path" }
                }
                resolveInside(filesDir, relative)
            }
            else -> error("Invalid restore path: $path")
        }
    }

    @Serializable
    private data class RestoreEntry(val path: String, val install: Boolean, val hadOriginal: Boolean)

    internal enum class PendingProbeResult {
        ROOT_ABSENT,
        PENDING_ABSENT,
        PRESENT,
        UNCERTAIN_OR_INVALID,
    }

    companion object {
        const val RESTORE_META_FILE_NAME = "restore_meta.json"
        private const val RESTORE_ROOT_NAME = "backup-restore"
        private val stagingLock = Any()
        private val thisProcessStagingDirs = ConcurrentHashMap.newKeySet<String>()

        /**
         * Constant-time O(1) NOFOLLOW probe for `noBackupFilesDir/backup-restore/pending`.
         * Never checks `journal.json` alone because `publish` atomically moves the whole directory.
         */
        fun probePending(noBackupFilesDir: File): PendingProbeResult {
            val root = File(noBackupFilesDir, RESTORE_ROOT_NAME)
            try {
                val rootAttrs = Files.readAttributes(
                    root.toPath(),
                    BasicFileAttributes::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                )
                if (rootAttrs.isSymbolicLink || !rootAttrs.isDirectory) {
                    return PendingProbeResult.UNCERTAIN_OR_INVALID
                }
            } catch (_: NoSuchFileException) {
                return PendingProbeResult.ROOT_ABSENT
            } catch (_: Throwable) {
                return PendingProbeResult.UNCERTAIN_OR_INVALID
            }
            val pending = File(root, "pending")
            return try {
                val pendingAttrs = Files.readAttributes(
                    pending.toPath(),
                    BasicFileAttributes::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                )
                if (pendingAttrs.isDirectory && !pendingAttrs.isSymbolicLink) {
                    PendingProbeResult.PRESENT
                } else {
                    PendingProbeResult.UNCERTAIN_OR_INVALID
                }
            } catch (_: NoSuchFileException) {
                PendingProbeResult.PENDING_ABSENT
            } catch (_: Throwable) {
                PendingProbeResult.UNCERTAIN_OR_INVALID
            }
        }

        /**
         * Cleans leftover `completed-*` and pre-startup `preparing-*` directories on the fast path
         * without touching any staging directory created in this process or racing an active backup/restore.
         */
        fun cleanupStaleDirectories(
            noBackupFilesDir: File,
            createdBeforeMillis: Long,
            canDelete: () -> Boolean,
        ) {
            if (!canDelete()) return
            val root = File(noBackupFilesDir, RESTORE_ROOT_NAME)
            val candidates = synchronized(stagingLock) {
                if (!canDelete()) return
                val rootAttrs = runCatching {
                    Files.readAttributes(root.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                }.getOrNull() ?: return
                if (rootAttrs.isSymbolicLink || !rootAttrs.isDirectory) return
                root.listFiles().orEmpty().filter { entry ->
                    val name = entry.name
                    if (!name.startsWith("completed-") && !name.startsWith("preparing-")) return@filter false
                    if (entry.absolutePath in thisProcessStagingDirs) return@filter false
                    if (name.startsWith("preparing-")) {
                        val mtime = runCatching {
                            Files.readAttributes(
                                entry.toPath(),
                                BasicFileAttributes::class.java,
                                LinkOption.NOFOLLOW_LINKS,
                            ).lastModifiedTime().toMillis()
                        }.getOrNull() ?: return@filter false
                        mtime <= createdBeforeMillis
                    } else {
                        true
                    }
                }
            }
            for (entry in candidates) {
                val allowed = synchronized(stagingLock) {
                    canDelete() && entry.absolutePath !in thisProcessStagingDirs
                }
                if (!allowed) return
                WorkspaceSafeDelete.deleteTreeNoFollow(entry)
            }
        }

        fun resolveInside(root: File, relativePath: String): File {
            require(relativePath.isNotBlank() && !relativePath.startsWith('/') &&
                '\\' !in relativePath && relativePath.split('/').none { it == ".." || it == "." }) {
                "Invalid backup file path: $relativePath"
            }
            val target = File(root, relativePath).canonicalFile
            require(target.path.startsWith(root.canonicalPath + File.separator)) {
                "Backup file is outside its target directory"
            }
            return target
        }

        fun writeDurably(file: File, text: String) {
            val temporary = File(file.parentFile, file.name + ".tmp")
            FileOutputStream(temporary).use { output ->
                output.write(text.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            move(temporary, file)
        }

        private fun move(source: File, target: File) {
            val parent = requireNotNull(target.parentFile)
            check(parent.isDirectory || parent.mkdirs()) { "Cannot create restore directory" }
            Files.move(source.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        }
    }
}

/** Only thrown when original files are intact and the failed import has been isolated. */
internal class RestoreFailedException(cause: Exception) : Exception("Backup restore failed; original files restored", cause)

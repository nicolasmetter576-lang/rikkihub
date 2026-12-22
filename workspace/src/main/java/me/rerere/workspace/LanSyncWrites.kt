package me.rerere.workspace

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.lansync.FolderIo
import me.rerere.lansync.WriteRefusedException
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * The [FolderIo] LAN sync writes a workspace's FILES directory through: under the storage-root lock every other
 * workspace write takes, reporting each change to [WorkspaceChanges] like any other writer. A final-draft lock refusing
 * a write becomes [WriteRefusedException], so the local file wins and the remote content becomes a conflict copy.
 *
 * With [versionsDir] (workspaces without version history), the content a sync overwrite or delete replaces is
 * first copied there as `<path>~<yyyyMMdd-HHmmss><ext>`, like Syncthing's simple versioning.
 */
fun lanSyncFolderIo(
    filesDir: File,
    tempDir: File,
    versionsDir: File?,
    canApplyNow: (String) -> Boolean,
    nowMillis: () -> Long = System::currentTimeMillis,
): FolderIo {
    fun file(rel: String) = File(filesDir, rel)
    fun keep(rel: String) {
        val source = file(rel)
        if (versionsDir == null || !Files.isRegularFile(source.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        val target = File(versionsDir, LanSyncVersions.versionName(rel, nowMillis()))
        target.parentFile?.mkdirs()
        Files.copy(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
    }
    fun refusable(rel: String, block: () -> Unit) {
        try {
            block()
        } catch (e: WorkspaceLockedException) {
            throw WriteRefusedException(rel, e.message ?: "locked")
        }
    }
    return FolderIo(
        root = filesDir,
        tempDir = tempDir,
        locked = { block -> WorkspaceFileMutations.withLock(filesDir, block) },
        observe = { change ->
            when (change) {
                is FolderIo.Change.Replacing -> refusable(change.rel) {
                    WorkspaceChanges.notify(WorkspaceChange.Overwrite(file(change.rel)) { change.content.readBytes() })
                    keep(change.rel)
                }
                is FolderIo.Change.Deleting -> refusable(change.rel) {
                    WorkspaceChanges.notify(WorkspaceChange.Delete(file(change.rel)))
                    keep(change.rel)
                }
                is FolderIo.Change.Moving -> refusable(change.from) {
                    WorkspaceChanges.notify(WorkspaceChange.Moving(file(change.from), file(change.to)))
                }
                is FolderIo.Change.Replaced -> file(change.rel).let { f ->
                    WorkspaceChanges.notifyDone(WorkspaceChange.Written(f) { f.readBytes() })
                }
                is FolderIo.Change.Created -> file(change.rel).let { f ->
                    WorkspaceChanges.notifyDone(WorkspaceChange.Created(f) { f.readBytes() })
                }
                is FolderIo.Change.Moved -> WorkspaceChanges.notifyDone(WorkspaceChange.Moved(file(change.from), file(change.to)))
            }
        },
        canApplyNow = canApplyNow,
    )
}

/** The `sync-versions/` copies [lanSyncFolderIo] keeps: listing, restoring, and dropping old ones. */
object LanSyncVersions {
    /** One kept copy: [path] is the workspace file it was, [savedAt] when sync replaced it. */
    data class Version(val path: String, val savedAt: Long, val size: Long, val name: String)

    @Serializable
    enum class Action {
        @SerialName("keep") KEEP,
        @SerialName("replace") REPLACE,
        @SerialName("restore") RESTORE,
    }

    @Serializable
    data class Resolution(val backupName: String?, val revision: String)

    private val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault())
    private val versioned = Regex("""^(.*)~(\d{8}-\d{6})(\.[^./]*)?$""", RegexOption.DOT_MATCHES_ALL)
    private val manual = Regex("""~([0-9]+)-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}""")
    private val conflict = Regex("""\.sync-conflict-\d{8}-\d{6}-[A-Z2-7]{7}""")
    private val File.manualDir get() = File(parentFile, "$name-manual")

    fun conflictOriginal(path: String): String? {
        val leaf = path.substringAfterLast('/')
        val match = conflict.find(leaf) ?: return null
        return path.dropLast(leaf.length) + leaf.removeRange(match.range)
    }

    internal fun versionName(rel: String, atMillis: Long): String {
        val slash = rel.lastIndexOf('/')
        val base = rel.substring(slash + 1)
        val dot = base.lastIndexOf('.').takeIf { it > 0 } ?: base.length
        return rel.substring(0, slash + 1) + base.substring(0, dot) + "~" + stamp.format(Instant.ofEpochMilli(atMillis)) + base.substring(dot)
    }

    private fun syncVersion(name: String, size: Long): Version? {
        val (stem, at, ext) = versioned.matchEntire(name)?.destructured ?: return null
        val savedAt = runCatching { java.time.LocalDateTime.parse(at, stamp).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() }
            .getOrNull() ?: return null
        return Version(stem + ext, savedAt, size, name)
    }

    private fun syncVersions(root: File): Sequence<Version> {
        if (!Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) return emptySequence()
        return root.walkTopDown().onEnter { !Files.isSymbolicLink(it.toPath()) }
            .filter { Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
            .mapNotNull { syncVersion(it.relativeTo(root).invariantSeparatorsPath, it.length()) }
    }

    private fun manualEntries(root: File): Sequence<File> {
        if (!Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) return emptySequence()
        return root.listFiles().orEmpty().asSequence()
    }

    private fun manualTime(name: String) = manual.matchEntire(name)?.groupValues?.get(1)?.toLongOrNull()

    // A manual id names a directory containing exactly one file, at its original relative path.
    private fun manualVersion(dir: File, savedAt: Long): Pair<Version, File>? {
        var file = dir
        while (Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            file = file.listFiles()?.singleOrNull() ?: return null
        }
        if (file == dir || !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        return Version(file.relativeTo(dir).invariantSeparatorsPath, savedAt, file.length(), dir.name) to file
    }

    /** Newest first. */
    fun list(versionsDir: File): List<Version> {
        val saved = manualEntries(versionsDir.manualDir).mapNotNull { dir ->
            val at = manualTime(dir.name) ?: return@mapNotNull null
            manualVersion(dir, at)?.first
        }
        return (syncVersions(versionsDir) + saved).sortedByDescending { it.savedAt }.toList()
    }

    private fun fileIn(root: File, rel: String): File {
        var file = root
        require(!Files.isSymbolicLink(root.toPath()))
        for (segment in rel.split('/')) {
            require(segment.isNotEmpty() && segment != "." && segment != ".." && '\u0000' !in segment)
            file = File(file, segment)
            require(!Files.isSymbolicLink(file.toPath()))
        }
        return file
    }

    private fun findVersion(versionsDir: File, name: String): Pair<Version, File>? {
        manualTime(name)?.let { return manualVersion(fileIn(versionsDir.manualDir, name), it) }
        val source = fileIn(versionsDir, name)
        val version = requireNotNull(syncVersion(name, source.length())) { "Invalid version name" }
        return if (Files.isRegularFile(source.toPath(), LinkOption.NOFOLLOW_LINKS)) version to source else null
    }

    fun open(filesDir: File, versionsDir: File, name: String): Pair<Version, FileInputStream> =
        WorkspaceFileMutations.withLock(filesDir) {
            val (version, source) = findVersion(versionsDir, name)
                ?: throw WorkspaceFileOperationException(WorkspaceFileOperationException.FILE_NOT_FOUND, "Version not found")
            version to source.inputStream()
        }

    private fun revision(file: File): String? {
        if (Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) throw WorkspaceFileRevisionConflictException()
        return RootfsInstaller.sha256File(file)
    }

    // Publish the whole directory at once, outside the tree that mirrors sync paths.
    private fun backup(versionsDir: File, rel: String, file: File, hash: String): String {
        val name = "~${System.currentTimeMillis()}-${UUID.randomUUID()}"
        val root = versionsDir.manualDir
        val target = fileIn(root, name)
        if (!Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(root.toPath())
        val tmp = Files.createDirectory(root.toPath().resolve("$WORKSPACE_TEMP_FILE_PREFIX$name"))
        try {
            var parent = tmp
            for (segment in rel.split('/').dropLast(1)) parent = Files.createDirectory(parent.resolve(segment))
            val copy = parent.resolve(file.name)
            Files.copy(file.toPath(), copy, StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS)
            if (revision(copy.toFile()) != hash) throw WorkspaceFileRevisionConflictException()
            Files.move(tmp, target.toPath())
            return name
        } finally {
            WorkspaceSafeDelete.deleteTreeNoFollow(tmp.toFile())
        }
    }

    fun restore(filesDir: File, versionsDir: File, name: String) {
        resolve(filesDir, versionsDir, Action.RESTORE, name)
    }

    fun resolve(
        filesDir: File,
        versionsDir: File,
        action: Action,
        name: String,
        expectedRevision: String? = null,
        sourceRevision: String? = null,
    ): Resolution = WorkspaceFileMutations.withLock(filesDir) {
        if (expectedRevision != null && expectedRevision != "missing") validateWorkspaceRevision(expectedRevision)
        sourceRevision?.let(::validateWorkspaceRevision)
        val (rel, source) = when (action) {
            Action.KEEP, Action.REPLACE ->
                requireNotNull(conflictOriginal(name)) { "Invalid conflict name" } to fileIn(filesDir, name)
            Action.RESTORE -> {
                val (version, file) = findVersion(versionsDir, name) ?: throw WorkspaceFileRevisionConflictException()
                version.path to file
            }
        }
        val target = fileIn(filesDir, rel)
        val before = revision(target)
        if (expectedRevision != null && expectedRevision != (before ?: "missing")) throw WorkspaceFileRevisionConflictException()
        val incoming = revision(source) ?: throw WorkspaceFileRevisionConflictException()
        if (sourceRevision != null && sourceRevision != incoming) throw WorkspaceFileRevisionConflictException()

        if (action == Action.KEEP) {
            if (before == null) throw WorkspaceFileRevisionConflictException()
            val saved = backup(versionsDir, name, source, incoming)
            WorkspaceChanges.notify(WorkspaceChange.Delete(source))
            if (revision(target) != before || revision(source) != incoming) throw WorkspaceFileRevisionConflictException()
            Files.delete(source.toPath())
            return@withLock Resolution(saved, before)
        }

        val saved = before?.let { backup(versionsDir, rel, target, it) }
        fun install(file: File) {
            if (revision(source) != incoming || revision(target) != before) throw WorkspaceFileRevisionConflictException()
            if (before == null) {
                Files.move(file.toPath(), target.toPath())
            } else {
                Files.move(file.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            }
        }
        if (action == Action.REPLACE) {
            WorkspaceChanges.notify(WorkspaceChange.Moving(source, target))
            if (before != null) WorkspaceChanges.notify(WorkspaceChange.Delete(target))
            install(source)
            WorkspaceChanges.notifyDone(WorkspaceChange.Moved(source, target))
        } else {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, workspaceTempFileName())
            try {
                Files.copy(source.toPath(), tmp.toPath(), StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS)
                if (revision(tmp) != incoming) throw WorkspaceFileRevisionConflictException()
                if (before != null) {
                    WorkspaceChanges.notify(WorkspaceChange.Overwrite(target, previousSha256 = before, contentSha256 = incoming) { tmp.readBytes() })
                }
                install(tmp)
                WorkspaceChanges.notifyDone(
                    if (before != null) WorkspaceChange.Written(target, incoming) { target.readBytes() }
                    else WorkspaceChange.Created(target) { target.readBytes() },
                )
            } finally {
                Files.deleteIfExists(tmp.toPath())
            }
        }
        Resolution(saved, incoming)
    }

    /** Drops copies older than [maxAgeMillis] (14 days) and the directories that leaves empty. */
    fun prune(versionsDir: File, nowMillis: Long, maxAgeMillis: Long = 14L * 24 * 60 * 60 * 1000) {
        for (dir in manualEntries(versionsDir.manualDir)) {
            val at = manualTime(dir.name.removePrefix(WORKSPACE_TEMP_FILE_PREFIX)) ?: continue
            if (nowMillis - at > maxAgeMillis && Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                WorkspaceSafeDelete.deleteTreeNoFollow(dir)
            }
        }
        for (version in syncVersions(versionsDir)) {
            if (nowMillis - version.savedAt > maxAgeMillis) Files.deleteIfExists(fileIn(versionsDir, version.name).toPath())
        }
        if (!Files.isDirectory(versionsDir.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        versionsDir.walkBottomUp().onEnter { !Files.isSymbolicLink(it.toPath()) }
            .filter { it != versionsDir && Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) && it.list()?.isEmpty() == true }
            .forEach { Files.deleteIfExists(it.toPath()) }
    }
}

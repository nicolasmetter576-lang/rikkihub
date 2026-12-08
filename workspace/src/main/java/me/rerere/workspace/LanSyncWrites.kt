package me.rerere.workspace

import me.rerere.lansync.FolderIo
import me.rerere.lansync.WriteRefusedException
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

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

    private val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault())
    private val versioned = Regex("""^(.*)~(\d{8}-\d{6})(\.[^./]*)?$""")

    internal fun versionName(rel: String, atMillis: Long): String {
        val slash = rel.lastIndexOf('/')
        val base = rel.substring(slash + 1)
        val dot = base.lastIndexOf('.').takeIf { it > 0 } ?: base.length
        return rel.substring(0, slash + 1) + base.substring(0, dot) + "~" + stamp.format(Instant.ofEpochMilli(atMillis)) + base.substring(dot)
    }

    /** Newest first. */
    fun list(versionsDir: File): List<Version> {
        if (!versionsDir.isDirectory) return emptyList()
        return versionsDir.walkTopDown().filter { it.isFile }.mapNotNull { file ->
            val name = file.relativeTo(versionsDir).invariantSeparatorsPath
            val match = versioned.matchEntire(name) ?: return@mapNotNull null
            val (stem, at, ext) = match.destructured
            val savedAt = runCatching { java.time.LocalDateTime.parse(at, stamp).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() }
                .getOrNull() ?: return@mapNotNull null
            Version(stem + ext, savedAt, file.length(), name)
        }.sortedByDescending { it.savedAt }.toList()
    }

    /**
     * Puts version [name] back at its path (a new file there, or replacing what is there), reporting the write like
     * any other; the kept copy stays. A final-draft lock refusing it throws [WorkspaceLockedException].
     */
    fun restore(filesDir: File, versionsDir: File, name: String) {
        val source = File(versionsDir, name).canonicalFile
        require(source.toPath().startsWith(versionsDir.canonicalFile.toPath()) && source.isFile) { "No such version: $name" }
        val match = versioned.matchEntire(name) ?: throw IllegalArgumentException("No such version: $name")
        val rel = match.groupValues[1] + match.groupValues[3]
        val target = File(filesDir, rel)
        require(target.canonicalFile.toPath().startsWith(filesDir.canonicalFile.toPath())) { "Invalid path: $rel" }
        WorkspaceFileMutations.withLock(filesDir) {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, ".rikkihub-tmp-${System.nanoTime()}")
            try {
                Files.copy(source.toPath(), tmp.toPath(), StandardCopyOption.COPY_ATTRIBUTES)
                val existed = target.exists()
                if (existed) WorkspaceChanges.notify(WorkspaceChange.Overwrite(target) { source.readBytes() })
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                WorkspaceChanges.notifyDone(
                    if (existed) WorkspaceChange.Written(target) { target.readBytes() } else WorkspaceChange.Created(target) { target.readBytes() },
                )
            } finally {
                Files.deleteIfExists(tmp.toPath())
            }
        }
    }

    /** Drops copies older than [maxAgeMillis] (14 days) and the directories that leaves empty. */
    fun prune(versionsDir: File, nowMillis: Long, maxAgeMillis: Long = 14L * 24 * 60 * 60 * 1000) {
        if (!versionsDir.isDirectory) return
        for (version in list(versionsDir)) {
            if (nowMillis - version.savedAt > maxAgeMillis) Files.deleteIfExists(File(versionsDir, version.name).toPath())
        }
        versionsDir.walkBottomUp().filter { it != versionsDir && it.isDirectory && it.list()?.isEmpty() == true }
            .forEach { Files.deleteIfExists(it.toPath()) }
    }
}

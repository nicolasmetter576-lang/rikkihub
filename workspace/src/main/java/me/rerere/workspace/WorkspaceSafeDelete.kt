package me.rerere.workspace

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * Symlink-safe filesystem utilities for rootfs/staging/trash/temp trees.
 * Never follows symbolic links when deleting or cloning rootfs directories, preventing guest
 * absolute symlinks (e.g. `/bin/sh -> /bin/busybox` or host-pointing links) from escaping.
 */
object WorkspaceSafeDelete {

    /** Deletes [target] recursively without following symbolic links; returns true if absent afterwards. */
    fun deleteTreeNoFollow(target: File): Boolean {
        val absTarget = target.absoluteFile.normalize()
        val rootPath = absTarget.toPath()
        if (!Files.exists(rootPath, LinkOption.NOFOLLOW_LINKS)) return true
        val parentFile = absTarget.parentFile ?: return false
        val nameSeg = try {
            RawSegment.fromUtf8(absTarget.name)
        } catch (_: IllegalArgumentException) {
            return false
        }
        val canonicalParent = runCatching { parentFile.canonicalFile }.getOrNull() ?: return false
        return runCatching {
            val ops = selectRootfsFsOps()
            ops.openRootDir(canonicalParent).use { parentHandle ->
                val ok = deleteEntryNoFollow(ops, parentHandle, nameSeg)
                ok && ops.statAtNoFollow(parentHandle, nameSeg) == null
            }
        }.getOrDefault(false)
    }

    /** Deletes every child inside [dir] without following symlinks, keeping [dir] itself intact. */
    fun cleanDirectoryContentsNoFollow(dir: File): Boolean {
        val dirPath = dir.toPath()
        if (Files.isSymbolicLink(dirPath) || !Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS)) return true
        val canonicalDir = runCatching { dir.canonicalFile }.getOrNull() ?: return false
        return runCatching {
            val ops = selectRootfsFsOps()
            ops.openRootDir(canonicalDir).use { dirHandle ->
                var ok = true
                ops.openDirCursor(dirHandle).use { cursor ->
                    while (true) {
                        val batch = cursor.nextBatch(128)
                        if (batch.isEmpty()) break
                        for (child in batch) {
                            if (!runCatching { deleteEntryNoFollow(ops, dirHandle, child) }.getOrDefault(false)) {
                                ok = false
                            }
                        }
                    }
                }
                ok
            }
        }.getOrDefault(false)
    }

    /**
     * Plain symlink-safe tree copy (used e.g. by conversation undo with `skipRelativePrefixes = emptySet()`).
     * Shared Linux rootfs cloning uses [WorkspaceManager.cloneSharedRootfs] instead.
     *
     * Preserves original signature, target merging, transient [NoSuchFileException] tolerance,
     * thread-interruption checks, and progress callbacks without loading JNI or writing clone journals.
     */
    fun copyTreeNoFollow(
        source: File,
        target: File,
        skipRelativePrefixes: Set<String> = DEFAULT_CLONE_EXCLUDES,
        onEntry: ((Int) -> Unit)? = null,
    ) {
        val srcRoot = source.toPath()
        val dstRoot = target.toPath()
        require(Files.isDirectory(srcRoot, LinkOption.NOFOLLOW_LINKS)) {
            "Clone source is not a directory: ${source.name}"
        }
        Files.createDirectories(dstRoot)
        var copied = 0

        fun isExcluded(rel: String): Boolean {
            if (rel.isEmpty()) return false
            return skipRelativePrefixes.any { prefix ->
                rel == prefix || rel.startsWith("$prefix/")
            }
        }

        fun copyDirRecursive(srcDir: Path, dstDir: Path, relPrefix: String) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Rootfs clone cancelled")
            val srcFile = srcDir.toFile()
            val origRead = srcFile.canRead()
            val origExec = srcFile.canExecute()
            val widened = !origRead || !origExec
            if (widened) {
                if (!origRead) srcFile.setReadable(true, true)
                if (!origExec) srcFile.setExecutable(true, true)
            }
            try {
                Files.createDirectories(dstDir)
                dstDir.toFile().setWritable(true, true)
                val children = try {
                    Files.newDirectoryStream(srcDir).use { it.toList() }
                } catch (_: NoSuchFileException) {
                    return
                }
                for (child in children) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException("Rootfs clone cancelled")
                    val name = child.fileName?.toString() ?: continue
                    val childRel = if (relPrefix.isEmpty()) name else "$relPrefix/$name"
                    if (isExcluded(childRel)) continue
                    val attrs = try {
                        Files.readAttributes(child, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    } catch (_: NoSuchFileException) {
                        continue
                    }
                    val dstChild = dstDir.resolve(name)
                    when {
                        attrs.isSymbolicLink -> {
                            try {
                                val linkTarget = Files.readSymbolicLink(child)
                                Files.deleteIfExists(dstChild)
                                Files.createSymbolicLink(dstChild, linkTarget)
                            } catch (_: NoSuchFileException) {
                                continue
                            }
                        }
                        attrs.isDirectory -> {
                            copyDirRecursive(child, dstChild, childRel)
                        }
                        attrs.isRegularFile -> {
                            try {
                                val childFile = child.toFile()
                                val wasReadable = childFile.canRead()
                                if (!wasReadable) childFile.setReadable(true, true)
                                try {
                                    Files.copy(child, dstChild, StandardCopyOption.REPLACE_EXISTING, LinkOption.NOFOLLOW_LINKS)
                                    val dstFile = dstChild.toFile()
                                    dstFile.setReadable(wasReadable, false)
                                    dstFile.setWritable(childFile.canWrite(), true)
                                    dstFile.setExecutable(childFile.canExecute(), false)
                                } finally {
                                    if (!wasReadable) childFile.setReadable(false, false)
                                }
                            } catch (_: NoSuchFileException) {
                                continue
                            }
                        }
                        else -> {
                            // Skip FIFOs, sockets, device nodes, and other special files.
                        }
                    }
                    copied++
                    if (onEntry != null && copied % 200 == 0) onEntry(copied)
                }
            } finally {
                if (widened) {
                    srcFile.setReadable(origRead, false)
                    srcFile.setExecutable(origExec, false)
                }
                if (Files.isDirectory(dstDir, LinkOption.NOFOLLOW_LINKS)) {
                    copyBasicPermissions(srcFile, dstDir.toFile())
                }
            }
        }

        copyDirRecursive(srcRoot, dstRoot, "")

        // Recreate excluded rootfs mountpoint dirs only when those prefixes were explicitly excluded,
        // without creating or modifying directories in plain copies (e.g. skipRelativePrefixes = emptySet()).
        ROOTFS_TEMP_RELATIVE_PATHS.forEach { rel ->
            if (rel in skipRelativePrefixes) {
                resolveVerifiedRootfsTempDir(target, rel, createIfMissing = true)?.let(::applyTempDirStickyMode)
            }
        }
        if ("root" in skipRelativePrefixes || skipRelativePrefixes.any { it.startsWith("root/") }) {
            val rootDir = File(target, "root")
            if (!Files.isSymbolicLink(rootDir.toPath())) {
                rootDir.mkdirs()
            }
        }
    }

    /** Recursively computes total byte size of regular files in [dir] without following symlinks. */
    fun directorySizeBytesNoFollow(dir: File): Long {
        val rootPath = dir.toPath()
        if (!Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS)) return 0L
        var total = 0L
        runCatching {
            Files.walkFileTree(
                rootPath,
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isRegularFile) total += attrs.size()
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                        FileVisitResult.CONTINUE
                },
            )
        }
        return total
    }

    private fun copyBasicPermissions(src: File, dst: File) {
        dst.setReadable(src.canRead(), false)
        dst.setWritable(src.canWrite(), true)
        dst.setExecutable(src.canExecute(), false)
    }

    val DEFAULT_CLONE_EXCLUDES: Set<String> = setOf(
        "tmp",
        "var/tmp",
        "var/cache/apt/archives",
        "var/lib/apt/lists",
        "root/.cache",
        "root/.npm/_cacache",
    )
}

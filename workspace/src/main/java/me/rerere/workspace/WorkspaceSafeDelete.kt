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
        val rootPath = target.toPath()
        if (!Files.exists(rootPath, LinkOption.NOFOLLOW_LINKS)) return true
        if (Files.isSymbolicLink(rootPath) || !Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS)) {
            return runCatching { Files.deleteIfExists(rootPath) }.getOrDefault(false)
        }
        var allDeleted = true
        runCatching {
            Files.walkFileTree(
                rootPath,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        val f = dir.toFile()
                        if (!f.canWrite()) f.setWritable(true, true)
                        if (!f.canRead()) f.setReadable(true, true)
                        if (!f.canExecute()) f.setExecutable(true, true)
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (!runCatching { Files.deleteIfExists(file) }.getOrDefault(false)) {
                            allDeleted = false
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                        if (exc !is NoSuchFileException) {
                            runCatching { Files.deleteIfExists(file) }.onFailure { allDeleted = false }
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                        if (!runCatching { Files.deleteIfExists(dir) }.getOrDefault(false)) {
                            allDeleted = false
                        }
                        return FileVisitResult.CONTINUE
                    }
                },
            )
        }.onFailure { allDeleted = false }
        return allDeleted && !Files.exists(rootPath, LinkOption.NOFOLLOW_LINKS)
    }

    /** Deletes every child inside [dir] without following symlinks, keeping [dir] itself intact. */
    fun cleanDirectoryContentsNoFollow(dir: File): Boolean {
        val dirPath = dir.toPath()
        if (!Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS)) return true
        var ok = true
        runCatching {
            Files.newDirectoryStream(dirPath).use { stream ->
                for (child in stream) {
                    if (!deleteTreeNoFollow(child.toFile())) ok = false
                }
            }
        }.onFailure { ok = false }
        return ok
    }

    /**
     * Clones a rootfs tree from [source] to [target] without following symlinks:
     * - Preserves symlinks verbatim (`readSymbolicLink` + `createSymbolicLink`);
     * - Preserves basic rwx permission bits on files and directories;
     * - Skips [skipRelativePrefixes] (e.g. `tmp`, `var/tmp`, package caches) and special files (FIFO/Socket);
     * - Checks thread interruption for prompt cancellation.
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
        val widenedSourceDirs = HashMap<Path, Pair<Boolean, Boolean>>()
        Files.walkFileTree(
            srcRoot,
            object : SimpleFileVisitor<Path>() {
                private fun relKey(path: Path): String =
                    srcRoot.relativize(path).toString().replace(File.separatorChar, '/')

                private fun isExcluded(rel: String): Boolean {
                    if (rel.isEmpty()) return false
                    return skipRelativePrefixes.any { prefix ->
                        rel == prefix || rel.startsWith("$prefix/")
                    }
                }

                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException("Rootfs clone cancelled")
                    val rel = relKey(dir)
                    if (isExcluded(rel)) return FileVisitResult.SKIP_SUBTREE
                    val srcFile = dir.toFile()
                    val origRead = srcFile.canRead()
                    val origExec = srcFile.canExecute()
                    if (!origRead || !origExec) {
                        widenedSourceDirs[dir] = origRead to origExec
                        if (!origRead) srcFile.setReadable(true, true)
                        if (!origExec) srcFile.setExecutable(true, true)
                    }
                    val dstDir = if (rel.isEmpty()) dstRoot else dstRoot.resolve(rel)
                    Files.createDirectories(dstDir)
                    // Keep destination directory writable until postVisitDirectory so children inside 0555 dirs can be created.
                    dstDir.toFile().setWritable(true, true)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException("Rootfs clone cancelled")
                    val rel = relKey(file)
                    if (isExcluded(rel)) return FileVisitResult.CONTINUE
                    val dst = dstRoot.resolve(rel)
                    dst.parent?.let {
                        Files.createDirectories(it)
                        it.toFile().setWritable(true, true)
                    }
                    try {
                        when {
                            attrs.isSymbolicLink -> {
                                val linkTarget = Files.readSymbolicLink(file)
                                Files.deleteIfExists(dst)
                                Files.createSymbolicLink(dst, linkTarget)
                            }
                            attrs.isRegularFile -> {
                                val srcFile = file.toFile()
                                val wasReadable = srcFile.canRead()
                                if (!wasReadable) srcFile.setReadable(true, true)
                                try {
                                    Files.copy(file, dst, StandardCopyOption.REPLACE_EXISTING, LinkOption.NOFOLLOW_LINKS)
                                    val dstFile = dst.toFile()
                                    dstFile.setReadable(wasReadable, false)
                                    dstFile.setWritable(srcFile.canWrite(), true)
                                    dstFile.setExecutable(srcFile.canExecute(), false)
                                } finally {
                                    if (!wasReadable) srcFile.setReadable(false, false)
                                }
                            }
                            else -> {
                                // Skip FIFOs, sockets, device nodes, and other special files.
                            }
                        }
                        copied++
                        if (onEntry != null && copied % 200 == 0) onEntry(copied)
                    } catch (_: NoSuchFileException) {
                        // Tolerate transient vanishing files.
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    val rel = relKey(dir)
                    val dstDir = if (rel.isEmpty()) dstRoot else dstRoot.resolve(rel)
                    val restored = widenedSourceDirs.remove(dir)
                    val srcFile = dir.toFile()
                    if (restored != null) {
                        srcFile.setReadable(restored.first, false)
                        srcFile.setExecutable(restored.second, false)
                    }
                    if (!isExcluded(rel) && Files.isDirectory(dstDir, LinkOption.NOFOLLOW_LINKS)) {
                        copyBasicPermissions(srcFile, dstDir.toFile())
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    if (exc is NoSuchFileException) return FileVisitResult.CONTINUE
                    throw exc
                }
            },
        )
        // Recreate standard empty mountpoint dirs in cloned rootfs so PRoot binds always succeed.
        listOf("tmp", "var/tmp", "root").forEach { rel ->
            val dir = File(target, rel).apply { mkdirs() }
            if (rel != "root") {
                dir.setReadable(true, false)
                dir.setWritable(true, false)
                dir.setExecutable(true, false)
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

package me.rerere.lansync

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.text.Normalizer
import java.util.concurrent.TimeUnit

/**
 * `.stignore` rules as Syncthing 2.1.7 `lib/ignore` reads them: globs (`*`, `**`, `?`, `[...]`), `!` to un-ignore,
 * `(?i)` to fold case, `(?d)` (accepted), a leading `/` to anchor at the root, `//` comments and `#include`. Each line
 * `x` also matches `x/**`, an unanchored one also `**/x`; the first matching line decides.
 */
class Ignores(lines: List<String>) {
    private class Rule(val regex: Regex, val ignore: Boolean, val foldCase: Boolean)

    private val rules: List<Rule> = lines.flatMap(::parse)

    /** With an un-ignore rule, an ignored directory may still hold included items, so it has to be walked. */
    val canSkipIgnoredDirs: Boolean = rules.none { !it.ignore }

    fun isIgnored(path: String): Boolean {
        val lower by lazy { path.lowercase() }
        for (rule in rules) {
            if (rule.regex.matches(if (rule.foldCase) lower else path)) return rule.ignore
        }
        return false
    }

    private fun parse(raw: String): List<Rule> {
        var line = raw.trim()
        if (line.isEmpty() || line.startsWith("//") || line.startsWith("#include ")) return emptyList()
        var ignore = true
        var foldCase = false
        var seen = 0
        while (true) {
            line = when {
                line.startsWith("!") && seen and 1 == 0 -> { seen = seen or 1; ignore = !ignore; line.substring(1) }
                line.startsWith("(?i)") && seen and 2 == 0 -> { seen = seen or 2; foldCase = true; line.substring(4) }
                line.startsWith("(?d)") && seen and 4 == 0 -> { seen = seen or 4; line.substring(4) }
                else -> break
            }
        }
        if (line.isEmpty()) return emptyList()
        line = Normalizer.normalize(line, Normalizer.Form.NFC)
        if (foldCase) line = line.lowercase()
        val expanded = when {
            line.endsWith("/**") -> listOf(line)
            line.endsWith("/") -> listOf("$line**")
            else -> listOf(line, "$line/**")
        }
        return expanded.flatMap { pattern ->
            when {
                pattern.startsWith("/") -> listOf(pattern.substring(1))
                pattern.startsWith("**/") -> listOf(pattern, pattern.substring(3)).filter { it.isNotEmpty() }
                else -> listOf(pattern, "**/$pattern")
            }
        }.map { Rule(globToRegex(it), ignore, foldCase) }
    }

    companion object {
        val NONE = Ignores(emptyList())

        /**
         * Reads `<root>/.stignore`, expanding `#include` lines in place (relative to the including file). No
         * `.stignore` means no rules; an include that can't be read is an error, so weaker rules never take effect.
         */
        fun load(root: File): Ignores {
            val top = File(root, ".stignore")
            return if (top.isFile) Ignores(read(root, top, HashSet())) else NONE
        }

        private fun read(root: File, file: File, seen: MutableSet<String>): List<String> {
            val canonical = file.canonicalPath
            if (!canonical.startsWith(root.canonicalPath + File.separator)) throw IOException("ignore include outside the folder: $file")
            if (!file.isFile) throw IOException("ignore include not found: $file")
            if (!seen.add(canonical)) return emptyList()
            return file.readLines().flatMap { line ->
                val trimmed = line.trim()
                if (trimmed.startsWith("#include ")) {
                    read(root, File(file.parentFile, trimmed.removePrefix("#include ").trim()), seen)
                } else {
                    listOf(line)
                }
            }
        }

        private fun globToRegex(glob: String): Regex {
            val out = StringBuilder()
            var i = 0
            while (i < glob.length) {
                val c = glob[i]
                when {
                    c == '*' && glob.startsWith("**", i) -> { out.append(".*"); i++ }
                    c == '*' -> out.append("[^/]*")
                    c == '?' -> out.append("[^/]")
                    c == '[' -> {
                        val end = glob.indexOf(']', i + 2)
                        if (end < 0) out.append("\\[") else {
                            val body = glob.substring(i + 1, end)
                            out.append('[').append(if (body.startsWith("!")) "^" + body.substring(1) else body).append(']')
                            i = end
                        }
                    }
                    c == '\\' && i + 1 < glob.length -> { out.append(Regex.escape(glob[i + 1].toString())); i++ }
                    else -> out.append(Regex.escape(c.toString()))
                }
                i++
            }
            return Regex(out.toString())
        }
    }
}

class FolderUnavailableException(message: String) : IOException(message)

/**
 * Walks a folder and records what changed in its [FolderIndex], following Syncthing's scanner (`lib/scanner`,
 * `lib/model/folder.go`): changed files get new blocks and a bumped version, confirmed-missing ones a deletion,
 * newly ignored ones an ignored record (peers keep their copy). Symlinks and special files are not published.
 *
 * A scan that can't see the folder publishes nothing, and nothing below an unreadable directory is ever taken for
 * deleted.
 */
class Scanner(
    private val root: File,
    private val myShort: Long,
    private val receiveOnly: Boolean,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    /** Scans the folder, or only [paths] and what is below them; returns the records it stored. */
    fun scan(index: FolderIndex, ignores: Ignores, paths: Collection<String>? = null): List<FileInfo> {
        val rootPath = root.toPath()
        if (!Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS)) throw FolderUnavailableException("$root is not a directory")
        val changed = ArrayList<FileInfo>()
        val seen = HashSet<String>()
        val unreadable = HashSet<String>()
        val now = nowMillis()
        val starts = paths?.mapNotNullTo(LinkedHashSet()) { it.trim('/').ifEmpty { null } } ?: setOf("")
        val hasher = lazy(LazyThreadSafetyMode.NONE) { BlockHasher() }

        for (start in starts) {
            val startPath = if (start.isEmpty()) rootPath else rootPath.resolve(start)
            if (!Files.exists(startPath, LinkOption.NOFOLLOW_LINKS)) continue
            // A start below a symlink, or an ignored or reserved directory, is out of bounds as a whole; what we had
            // there is settled below like anything else the walk didn't produce.
            if (start.isNotEmpty() && (presence(rootPath, start) != Presence.PRESENT || reserved(start) ||
                    (ignores.canSkipIgnoredDirs && start.split('/').dropLast(1).runningReduce { a, b -> "$a/$b" }.any(ignores::isIgnored)))
            ) continue
            Files.walkFileTree(startPath, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val rel = relative(dir)
                    if (rel.isEmpty()) return FileVisitResult.CONTINUE
                    if (reserved(rel)) return FileVisitResult.SKIP_SUBTREE
                    if (ignores.isIgnored(rel)) {
                        return if (ignores.canSkipIgnoredDirs) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE
                    }
                    seen += rel
                    val current = index.local(rel)
                    val disk = DiskStamp(true, 0, attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS))
                    if (current == null || current.flags and CONFLICT_FLAGS != 0 || current.file.deleted || !current.file.isDirectory) {
                        changed += index.putLocal(directory(rel, disk, current), receiveOnlyFlag(), disk).wire
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val rel = relative(file)
                    if (reserved(rel) || ignores.isIgnored(rel)) return FileVisitResult.CONTINUE
                    if (!attrs.isRegularFile) return FileVisitResult.CONTINUE
                    seen += rel
                    scanFile(index, rel, file, attrs, now, hasher)?.let { changed += it.wire }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    unreadable += relative(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) unreadable += relative(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        }

        if (starts.isNotEmpty()) {
            val scope = PathScope(starts)
            val skipped = PathScope(unreadable)
            index.localRecords().filter {
                val name = it.file.name
                !it.file.deleted && it.flags and LocalFlags.UNSUPPORTED == 0 &&
                    name !in seen && name in scope && name !in skipped
            }.sortedByDescending { it.file.name.count { c -> c == '/' } }
                .forEach { gone -> vanished(index, ignores, gone, now)?.let { changed += it.wire } }
        }

        if (receiveOnly) reconcileReceiveOnly(index)?.let(changed::addAll)
        return changed
    }

    private class PathScope(private val roots: Set<String>) {
        private val minLength = roots.minOfOrNull { it.length } ?: Int.MAX_VALUE
        private val prefix = roots.singleOrNull()?.let { "$it/" }

        operator fun contains(name: String): Boolean {
            if (name.length < minLength) return false
            if (minLength == 0 || name in roots) return true
            if (prefix != null) return name.startsWith(prefix)
            var slash = name.lastIndexOf('/')
            while (slash >= minLength) {
                if (name.substring(0, slash) in roots) return true
                slash = name.lastIndexOf('/', slash - 1)
            }
            return false
        }
    }

    /**
     * A record whose item the walk didn't produce, in the order of `folder.go` `scanSubdirsDeletedAndIgnored`:
     * newly ignored first (peers keep their copy), then deleted only when its absence is confirmed. An item that is
     * there but couldn't be scanned, or can't be told apart from an access error, keeps its record.
     */
    private fun vanished(index: FolderIndex, ignores: Ignores, gone: FolderIndex.Local, now: Long): FolderIndex.Local? {
        val name = gone.file.name
        val ignoredNow = ignores.isIgnored(name) || reserved(name)
        val wasIgnored = gone.flags and LocalFlags.IGNORED != 0
        if (ignoredNow) {
            // Like `SetIgnored`: same version, no content.
            return if (wasIgnored) null else index.putLocal(stripped(gone.file), LocalFlags.IGNORED, gone.disk)
        }
        val path = root.toPath().resolve(name)
        when (presence(root.toPath(), name)) {
            Presence.UNKNOWN -> return null
            Presence.PRESENT -> {
                if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return null
                // Now a symlink or special file: like `SetUnsupported`, peers keep their copy.
                return index.putLocal(stripped(gone.file), LocalFlags.UNSUPPORTED, gone.disk)
            }
            Presence.ABSENT -> {
                val version = if (gone.flags and CONFLICT_FLAGS != 0) {
                    // We never had the cluster's version of it: a deletion that can't win against anyone.
                    Vector(emptyList())
                } else {
                    gone.file.version.update(myShort, now / 1000)
                }
                return index.putLocal(
                    gone.file.copy(
                        deleted = true, blocks = emptyList(), blocksHash = EMPTY, previousBlocksHash = EMPTY, size = 0,
                        modifiedS = now / 1000, modifiedNs = 0, modifiedBy = myShort, version = version,
                    ),
                    receiveOnlyFlag(), null,
                )
            }
        }
    }

    /** A receive-only change put back to what the cluster has is no longer a change (`folder.go`). */
    private fun reconcileReceiveOnly(index: FolderIndex): List<FileInfo>? = index.localRecords()
        .filter { it.flags and LocalFlags.RECEIVE_ONLY != 0 }
        .mapNotNull { mine ->
            val global = index.global(mine.file.name)?.takeIf { it.device != null && !it.file.invalid }?.file ?: return@mapNotNull null
            val same = mine.file.deleted == global.deleted && mine.file.type == global.type &&
                (mine.file.deleted || mine.file.isDirectory || mine.file.blocksEqual(global))
            if (same) index.putLocal(global, 0, mine.disk).wire else null
        }
        .ifEmpty { null }

    private fun relative(path: Path): String = root.toPath().relativize(path).joinToString("/")

    private fun receiveOnlyFlag() = if (receiveOnly) LocalFlags.RECEIVE_ONLY else 0

    /** The version a new record of ours gets: bumped, and without the others' counters if we never had their copy. */
    private fun nextVersion(current: FolderIndex.Local?): Vector {
        val bumped = (current?.file?.version ?: Vector(emptyList())).update(myShort, nowMillis() / 1000)
        return if (current != null && current.flags and CONFLICT_FLAGS != 0) bumped.dropOthers(myShort) else bumped
    }

    private fun directory(rel: String, disk: DiskStamp, current: FolderIndex.Local?) = FileInfo(
        name = rel, type = FileInfoType.DIRECTORY, size = 0, permissions = 0b111_101_101,
        modifiedS = Math.floorDiv(disk.mtimeNanos, NANOS), modifiedNs = Math.floorMod(disk.mtimeNanos, NANOS).toInt(),
        modifiedBy = myShort, deleted = false, invalid = false, noPermissions = true,
        version = nextVersion(current),
        sequence = 0, blockSize = 0, blocks = emptyList(), symlinkTarget = EMPTY, blocksHash = EMPTY,
        previousBlocksHash = EMPTY, platform = current?.file?.platform ?: EMPTY,
    )

    /** Stores and returns a new record for [rel], or null when it hasn't changed. */
    private fun scanFile(
        index: FolderIndex,
        rel: String,
        path: Path,
        attrs: BasicFileAttributes,
        now: Long,
        hasher: Lazy<BlockHasher>,
    ): FolderIndex.Local? {
        val current = index.local(rel)
        val before = DiskStamp(false, attrs.size(), attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS))
        // A receive-only change is compared like any other copy of ours (`IgnoreFlags` in walk.go).
        val live = current?.takeIf { !it.file.deleted && it.flags and CONFLICT_FLAGS == 0 && it.file.type == FileInfoType.FILE }
        val ambiguous = current != null && current.flags and LocalFlags.AMBIGUOUS != 0
        if (live != null && live.disk == before && !ambiguous) return null

        var blockSize = BlockSizes.forFile(before.size)
        if (live != null && live.file.blockSize > 0) {
            val old = live.file.blockSize
            if ((blockSize > old && blockSize / old <= 2) || (old > blockSize && old / blockSize <= 2)) blockSize = old
        }
        val blocks = try {
            hasher.value.hash(path.toFile(), blockSize)
        } catch (_: IOException) {
            return null
        }
        val after = runCatching {
            val a = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            DiskStamp(false, a.size(), a.lastModifiedTime().to(TimeUnit.NANOSECONDS))
        }.getOrNull()
        if (after != before) {
            // Changed while we read it: try again next scan.
            if (current != null) index.updateLocalState(rel, current.flags or LocalFlags.AMBIGUOUS, current.disk)
            return null
        }
        // Written within the window a coarse clock can't tell apart: look again next scan, whatever the stamp says.
        val flags = receiveOnlyFlag() or if (now - before.mtimeNanos / 1_000_000 < RACY_WINDOW_MS) LocalFlags.AMBIGUOUS else 0
        val modifiedS = Math.floorDiv(before.mtimeNanos, NANOS)
        val modifiedNs = Math.floorMod(before.mtimeNanos, NANOS).toInt()

        if (live != null && live.file.modifiedS == modifiedS && live.file.modifiedNs == modifiedNs &&
            live.file.size == before.size && sameHashes(live.file.blocks, blocks)
        ) {
            // Nothing a peer would see changed (an ambiguous stamp turned out fine, or our own write).
            index.updateLocalState(rel, flags or (live.flags and LocalFlags.RECEIVE_ONLY), before)
            return null
        }
        val file = FileInfo(
            name = rel, type = FileInfoType.FILE, size = before.size, permissions = 0b110_100_100,
            modifiedS = modifiedS, modifiedNs = modifiedNs, modifiedBy = myShort,
            deleted = false, invalid = false, noPermissions = true,
            version = nextVersion(current),
            sequence = 0, blockSize = blockSize, blocks = blocks, symlinkTarget = EMPTY,
            blocksHash = blocksHash(blocks), previousBlocksHash = live?.file?.blocksHash ?: EMPTY,
            platform = current?.file?.platform ?: EMPTY,
        )
        return index.putLocal(file, flags, before)
    }

    private class BlockHasher {
        private val buffer = ByteArray(64 shl 10)
        private val digest = MessageDigest.getInstance("SHA-256")

        fun hash(file: File, blockSize: Int): List<BlockInfo> = file.inputStream().use { input ->
            // A previous file may have failed partway through a block.
            digest.reset()
            val blocks = ArrayList<BlockInfo>()
            var offset = 0L
            while (true) {
                var n = 0
                while (n < blockSize) {
                    val read = input.read(buffer, 0, minOf(buffer.size, blockSize - n))
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                    n += read
                }
                if (n == 0) break
                blocks += BlockInfo(offset, n, digest.digest())
                offset += n
                if (n < blockSize) break
            }
            // An empty file has one empty block, as in Syncthing's scanner; a file without blocks is a protocol error.
            blocks.ifEmpty { listOf(BlockInfo(0, 0, digest.digest())) }
        }
    }

    companion object {
        private val INTERNAL = setOf(".stfolder", ".stignore", ".stversions")
        /** Local reasons we never had the cluster's copy (`ShouldConflict`). */
        private const val CONFLICT_FLAGS = LocalFlags.IGNORED or LocalFlags.UNSUPPORTED
        private const val RACY_WINDOW_MS = 2_000L
        private const val NANOS = 1_000_000_000L
        private val EMPTY = ByteArray(0)

        /** Names neither side may sync: Syncthing's internal files and what is inside them, and anyone's temp files. */
        fun reserved(rel: String): Boolean {
            val base = rel.substringAfterLast('/')
            return rel.split('/').any { it in INTERNAL } || base.startsWith(".syncthing.") || base.startsWith("~syncthing~") ||
                base.startsWith(".rikkihub-tmp-") || base.startsWith(".l2s.") ||
                Normalizer.normalize(rel, Normalizer.Form.NFC) != rel
        }

        private fun stripped(file: FileInfo) = file.copy(blocks = emptyList(), blocksHash = EMPTY, size = 0)

        fun sameHashes(a: List<BlockInfo>, b: List<BlockInfo>) =
            a.size == b.size && a.indices.all { a[it].hash.contentEquals(b[it].hash) }

        fun hashBlocks(file: File, blockSize: Int): List<BlockInfo> = BlockHasher().hash(file, blockSize)

        /** SHA-256 over all block hashes in order (`BlocksHash` in `lib/protocol/bep_fileinfo.go`). */
        fun blocksHash(blocks: List<BlockInfo>): ByteArray =
            MessageDigest.getInstance("SHA-256").apply { blocks.forEach { update(it.hash) } }.digest()
    }
}

/** Block sizes, `BlockSize` in `lib/protocol/bep_fileinfo.go`: 128 KiB doubling to 16 MiB, aiming under 2000 blocks. */
object BlockSizes {
    const val MIN = 128 shl 10
    const val MAX = 16 shl 20

    fun forFile(size: Long): Int {
        var blockSize = MIN
        while (blockSize < MAX && size >= 2000L * blockSize) blockSize *= 2
        return blockSize
    }
}

internal enum class Presence { PRESENT, ABSENT, UNKNOWN }

/**
 * Whether [rel] exists below [root] without following links: `osutil.IsDeleted`. Absent when it or a parent is
 * missing, or a parent is a symlink or not a directory; unknown on any other error (permissions, I/O).
 */
internal fun presence(root: Path, rel: String): Presence {
    var current = root
    val parts = rel.split('/')
    for ((i, part) in parts.withIndex()) {
        current = current.resolve(part)
        val attrs = try {
            Files.readAttributes(current, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: java.nio.file.NoSuchFileException) {
            return Presence.ABSENT
        } catch (_: IOException) {
            return Presence.UNKNOWN
        }
        if (i < parts.lastIndex && !attrs.isDirectory) return Presence.ABSENT
    }
    return Presence.PRESENT
}

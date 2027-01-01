package me.rerere.lansync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/** The item is no longer what we last saw: scan it again before deciding anything. */
class LocalChangedException(val rel: String) : IOException("$rel changed on disk")

/** The app won't let sync change this item now (it is locked for writing). */
class WriteRefusedException(val rel: String, reason: String) : IOException(reason)

/**
 * Every change sync makes to a folder's files. Each operation runs inside [locked] and first checks that the folder
 * root is there, that no parent of the item is a symlink or a file, and that the item still looks like `expect` (what
 * we last saw; null for absent), else it throws [LocalChangedException]. It reports what it does to [observe] — the
 * same before/after steps as `WorkspaceChange`, so the app can keep version history. An exception from a before-step
 * ([Change.Replacing], [Change.Deleting], [Change.Moving]) cancels the operation; the app throws
 * [WriteRefusedException] there for a locked file. After-steps run once the disk has changed and can't fail it.
 *
 * [tempDir] must be on the same filesystem as [root] so finished downloads can be renamed into place.
 */
class FolderIo(
    val root: File,
    val tempDir: File,
    private val locked: (() -> Unit) -> Unit = { it() },
    private val observe: (Change) -> Unit = {},
    /** False while the app is using the item (an open editor, an agent turn): try again later. */
    val canApplyNow: (rel: String) -> Boolean = { true },
) {
    sealed interface Change {
        /** Existing file [rel] is about to be replaced by the contents of [content]. */
        class Replacing(val rel: String, val content: File) : Change
        class Replaced(val rel: String) : Change
        class Created(val rel: String) : Change
        /** [rel] (a file, or an empty directory) is about to be removed; the observer may move it away itself. */
        class Deleting(val rel: String) : Change
        class Moving(val from: String, val to: String) : Change
        class Moved(val from: String, val to: String) : Change
    }

    /** The disk state after an operation, and the conflict copy it made, if any. */
    data class Applied(val stamp: DiskStamp?, val conflictCopy: String?)

    /** A check of the existing item's contents, for a stamp too coarse to trust. */
    fun interface Verify {
        fun matches(path: Path): Boolean
    }

    fun newTemp(): File {
        tempDir.mkdirs()
        return File(tempDir, ".rikkihub-tmp-${UUID.randomUUID()}.part")
    }

    fun stamp(rel: String): DiskStamp? {
        val attrs = try {
            Files.readAttributes(path(rel), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: IOException) {
            return null
        }
        return when {
            attrs.isDirectory -> DiskStamp(true, 0, attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS))
            attrs.isRegularFile -> DiskStamp(false, attrs.size(), attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS))
            else -> OTHER
        }
    }

    /** Only checks that [rel] still looks like [expect]: for a record that changes without touching the disk. */
    fun confirm(rel: String, expect: DiskStamp?): DiskStamp? = guarded {
        check(rel, expect, null)
        stamp(rel)
    }

    /**
     * Puts the finished download [tmp] at [rel]. A file there goes to the first free name [conflictCopy] gives
     * (attempt 0, 1, ...) when it is given; an empty directory there is removed.
     */
    fun install(rel: String, tmp: File, mtimeNanos: Long, expect: DiskStamp?, conflictCopy: ((Int) -> String)?, verify: Verify? = null): Applied =
        guarded {
            check(rel, expect, verify)
            val target = path(rel)
            var copy: String? = null
            var replacing = false
            if (expect != null) {
                when {
                    expect.isDirectory -> remove(rel)
                    conflictCopy != null -> copy = moveAside(rel, conflictCopy)
                    else -> {
                        observe(Change.Replacing(rel, tmp))
                        replacing = true
                    }
                }
            }
            try {
                createParents(rel)
                Files.setLastModifiedTime(tmp.toPath(), FileTime.from(mtimeNanos, TimeUnit.NANOSECONDS))
                Files.move(tmp.toPath(), target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: IOException) {
                // Don't leave the name empty: put the local copy back where it was.
                if (copy != null) {
                    after(Change.Moving(copy, rel))
                    runCatching { Files.move(path(copy), target, StandardCopyOption.ATOMIC_MOVE) }
                        .onSuccess { after(Change.Moved(copy, rel)) }
                }
                throw e
            }
            after(if (replacing) Change.Replaced(rel) else Change.Created(rel))
            Applied(stamp(rel), copy)
        }

    /** Only the modification time changes, so there is nothing to report. */
    fun setMtime(rel: String, mtimeNanos: Long, expect: DiskStamp, verify: Verify? = null): Applied = guarded {
        check(rel, expect, verify)
        Files.setLastModifiedTime(path(rel), FileTime.from(mtimeNanos, TimeUnit.NANOSECONDS))
        Applied(stamp(rel), null)
    }

    /** Creates directory [rel] and any missing parents; a file in the way goes to a [conflictCopy] name or is removed. */
    fun mkdir(rel: String, expect: DiskStamp?, conflictCopy: ((Int) -> String)?, verify: Verify? = null): Applied = guarded {
        check(rel, expect, verify)
        var copy: String? = null
        if (expect != null && !expect.isDirectory) {
            if (conflictCopy != null) copy = moveAside(rel, conflictCopy) else remove(rel)
        }
        createParents(rel)
        Files.createDirectories(path(rel))
        Applied(stamp(rel), copy)
    }

    /** Removes [rel] (a directory only when empty), or moves a file to a [conflictCopy] name instead. */
    fun delete(rel: String, expect: DiskStamp, conflictCopy: ((Int) -> String)?, verify: Verify? = null): Applied = guarded {
        check(rel, expect, verify)
        val copy = if (!expect.isDirectory && conflictCopy != null) moveAside(rel, conflictCopy) else null
        if (copy == null) remove(rel)
        Applied(null, copy)
    }

    private fun remove(rel: String) {
        observe(Change.Deleting(rel))
        // The observer may already have moved it into version history.
        Files.deleteIfExists(path(rel))
    }

    /** Moves [rel] to the first name [names] gives that is free; never replaces anything. */
    private fun moveAside(rel: String, names: (Int) -> String): String {
        val to = (0 until MAX_CONFLICT_ATTEMPTS).asSequence().map(names)
            .firstOrNull { !Files.exists(path(it), LinkOption.NOFOLLOW_LINKS) }
            ?: throw IOException("no free conflict name for $rel")
        observe(Change.Moving(rel, to))
        Files.move(path(rel), path(to), StandardCopyOption.ATOMIC_MOVE)
        after(Change.Moved(rel, to))
        return to
    }

    /** Missing parents are created one by one below the verified root, never through a link. */
    private fun createParents(rel: String) {
        var current = root.toPath()
        for (part in rel.split('/').dropLast(1)) {
            current = current.resolve(part)
            if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(current)
        }
    }

    private fun after(change: Change) {
        runCatching { observe(change) }
    }

    private fun path(rel: String) = File(root, rel).toPath()

    private fun check(rel: String, expect: DiskStamp?, verify: Verify?) {
        if (!Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) throw FolderUnavailableException("$root is not a directory")
        var parent = root.toPath()
        for (part in rel.split('/').dropLast(1)) {
            parent = parent.resolve(part)
            if (Files.exists(parent, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
                throw LocalChangedException(rel)
            }
        }
        val actual = stamp(rel)
        val same = when {
            expect == null || actual == null -> expect == actual
            expect.isDirectory || actual.isDirectory -> expect.isDirectory && actual.isDirectory
            else -> actual != OTHER && actual == expect
        }
        if (!same || (verify != null && actual != null && !verify.matches(path(rel)))) throw LocalChangedException(rel)
    }

    private fun <T> guarded(block: () -> T): T {
        var result: Result<T>? = null
        locked { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    private companion object {
        /** A symlink or special file: never equal to anything we expect. */
        val OTHER = DiskStamp(false, -1, -1)
        const val MAX_CONFLICT_ATTEMPTS = 100
    }
}

/**
 * Brings a folder up to its global versions, following Syncthing 2.1.7 `lib/model/folder_sendrecv.go` (and
 * `folder_sendonly.go` for send-only folders): directories first, shallow to deep, then files, then deletions,
 * directories deepest first. Conflicts are decided by [FileInfo.inConflictWith]; the local copy is kept as
 * `<name>.sync-conflict-<time>-<incoming author><ext>`.
 *
 * [mutex] guards [index]; it is held while reading state and while applying a change (disk and index together), not
 * while blocks are fetched. Every change is decided again under it: if the name's global version, our record, the
 * folder's [running] state or the app's permission changed meanwhile, the item waits for the next round.
 */
internal class ByteArrayKey(val bytes: ByteArray) {
    private val hash: Int = bytes.contentHashCode()
    override fun equals(other: Any?): Boolean = other is ByteArrayKey && bytes.contentEquals(other.bytes)
    override fun hashCode(): Int = hash
}

class Puller internal constructor(
    private val index: FolderIndex,
    private val mutex: Mutex,
    private val io: FolderIo,
    private val myShort: Long,
    private val type: FolderType,
    /** Fetches one block from a peer; null when it can't (not connected, error response). */
    private val request: suspend (device: DeviceId, file: FileInfo, block: BlockInfo, blockNo: Int) -> ByteArray?,
    /** False once the folder is paused or replaced: stop changing anything. */
    private val running: () -> Boolean = { true },
    private val nowMillis: () -> Long = System::currentTimeMillis,
    /** Blocks of our files by hash, so a renamed or copied file is assembled locally (Syncthing's copier). */
    private val localBlocks: LocalBlockCache,
) {
    constructor(
        index: FolderIndex,
        mutex: Mutex,
        io: FolderIo,
        myShort: Long,
        type: FolderType,
        request: suspend (device: DeviceId, file: FileInfo, block: BlockInfo, blockNo: Int) -> ByteArray?,
        running: () -> Boolean = { true },
        nowMillis: () -> Long = System::currentTimeMillis,
    ) : this(index, mutex, io, myShort, type, request, running, nowMillis, LocalBlockCache())

    /** Incrementally maintained hash -> (file, block) cache reused across consecutive pull rounds. */
    internal class LocalBlockCache {
        private val blocks = HashMap<ByteArrayKey, Pair<String, BlockInfo>>()
        private var syncedSequence: Long = -1L

        /** Updates the cache from local records newer than the last synced sequence; caller must hold [mutex]. */
        fun sync(index: FolderIndex) {
            val currentSeq = index.sequence
            if (syncedSequence == currentSeq) return
            val full = syncedSequence < 0L || currentSeq < syncedSequence
            if (full) blocks.clear()
            for (record in index.localRecords()) {
                if (!full && record.file.sequence <= syncedSequence) continue
                indexRecord(record, replaceExisting = !full)
            }
            syncedSequence = currentSeq
        }

        fun indexRecord(record: FolderIndex.Local, replaceExisting: Boolean = true) {
            if (record.file.deleted || record.flags and CONFLICT_FLAGS != 0 ||
                record.file.type != FileInfoType.FILE || record.disk == null
            ) return
            for (block in record.file.blocks) {
                val key = ByteArrayKey(block.hash)
                if (replaceExisting) {
                    blocks[key] = record.file.name to block
                } else {
                    blocks.putIfAbsent(key, record.file.name to block)
                }
            }
        }

        operator fun get(hash: ByteArray): Pair<String, BlockInfo>? = blocks[ByteArrayKey(hash)]

        val size: Int get() = blocks.size
    }

    class Result(
        /** New records of ours, as they go on the wire. */
        val changed: List<FileInfo>,
        /** Names whose disk state didn't match what we knew: scan them, then pull again. */
        val rescan: Set<String>,
        val failed: Map<String, String>,
        /** Names the app is using right now. */
        val deferred: Set<String>,
        /** Conflict copies we made: new local files to scan. */
        val created: Set<String>,
        /** Something changed while we worked on it: another round may get further. */
        val retry: Boolean,
    )

    private val changed = ArrayList<FileInfo>()
    private val rescan = LinkedHashSet<String>()
    private val failed = LinkedHashMap<String, String>()
    private val deferred = LinkedHashSet<String>()
    private val created = LinkedHashSet<String>()
    private var retry = false

    suspend fun pull(ignores: Ignores): Result {
        val needed = mutex.withLock {
            localBlocks.sync(index)
            index.neededFiles()
        }
        for (global in needed.sortedWith(ORDER)) {
            if (!running()) break
            try {
                pullOne(global, ignores)
            } catch (e: CancellationException) {
                throw e
            } catch (e: LocalChangedException) {
                rescan += e.rel
            } catch (e: IOException) {
                failed[global.name] = e.message ?: e.javaClass.simpleName
            }
        }
        return Result(changed.toList(), rescan.toSet(), failed.toMap(), deferred.toSet(), created.toSet(), retry)
    }

    private suspend fun pullOne(global: FileInfo, ignores: Ignores) {
        val name = global.name
        val local = mutex.withLock { index.local(name) }
        when {
            // Like `SetIgnored`: we don't have it and won't; peers see an invalid record and keep their copy.
            Scanner.reserved(name) || ignores.isIgnored(name) -> decide(global, local) { record(stripped(global), LocalFlags.IGNORED, local?.disk) }
            type == FolderType.SEND_ONLY -> decide(global, local) { sendOnly(global, local) }
            !supported(global) -> decide(global, local) { record(stripped(global), LocalFlags.UNSUPPORTED, local?.disk) }
            !io.canApplyNow(name) -> deferred += name
            global.type == FileInfoType.FILE && !global.deleted && !shortcut(global, local) -> {
                val tmp = download(global)
                try {
                    decide(global, local, checkApp = true) { apply(global, local, tmp) }
                } finally {
                    tmp.delete()
                }
            }
            else -> decide(global, local, checkApp = true) { apply(global, local, null) }
        }
    }

    /** Runs [block] under the mutex if nothing it was decided on has changed; otherwise leaves the item for later. */
    private suspend fun decide(global: FileInfo, local: FolderIndex.Local?, checkApp: Boolean = false, block: () -> Unit) {
        mutex.withLock {
            val name = global.name
            val current = index.global(name)?.file
            if (index.local(name)?.file?.sequence != local?.file?.sequence || current == null ||
                current.version.compare(global.version) != Vector.Ordering.EQUAL || !index.needs(name)
            ) {
                retry = true
                return
            }
            if (!running() || (checkApp && !io.canApplyNow(name))) {
                deferred += name
                return
            }
            block()
        }
    }

    /** Applies [global] to disk and index; [tmp] holds its contents when it is a file that had to be fetched. */
    private fun apply(global: FileInfo, local: FolderIndex.Local?, tmp: File?) {
        val name = global.name
        val expect = expectOf(local)
        val metadataOnly = global.type == FileInfoType.FILE && !global.deleted && tmp == null
        val conflictCopy = if (!metadataOnly && expect != null && !expect.isDirectory && local != null &&
            global.inConflictWith(local.file) && !isConflict(name)
        ) { attempt: Int -> conflictName(name, global.modifiedBy, nowMillis() + attempt * 1000L) } else null
        // A stamp seen while the file could still be changing proves nothing: compare the contents too.
        val verify = local?.takeIf { it.flags and LocalFlags.AMBIGUOUS != 0 && !it.file.deleted && it.file.type == FileInfoType.FILE }
            ?.let { mine -> FolderIo.Verify { path -> Scanner.sameHashes(Scanner.hashBlocks(path.toFile(), mine.file.blockSize), mine.file.blocks) } }
        try {
            val applied = when {
                global.deleted -> if (expect != null) io.delete(name, expect, conflictCopy, verify) else FolderIo.Applied(io.confirm(name, null), null)
                global.isDirectory -> if (expect?.isDirectory == true) FolderIo.Applied(io.confirm(name, expect), null) else io.mkdir(name, expect, conflictCopy, verify)
                metadataOnly -> io.setMtime(name, mtimeOf(global), expect!!, verify)
                else -> io.install(name, tmp!!, mtimeOf(global), expect, conflictCopy, verify)
            }
            record(global, flagsFor(applied.stamp), if (global.deleted) null else applied.stamp)
            applied.conflictCopy?.let(created::add)
        } catch (_: WriteRefusedException) {
            refused(global, local, tmp)
        }
    }

    /**
     * Locked for writing: the local copy wins. Fetched contents are kept beside it as a conflict copy;
     * our version then dominates both, so peers take the local copy.
     */
    private fun refused(global: FileInfo, local: FolderIndex.Local?, tmp: File?) {
        if (local == null || local.file.deleted) {
            failed[global.name] = "refused"
            return
        }
        if (tmp != null) {
            val copy = (0 until 100).asSequence().map { conflictName(global.name, global.modifiedBy, nowMillis() + it * 1000L) }
                .firstOrNull { presence(io.root.toPath(), it) == Presence.ABSENT } ?: throw IOException("no free conflict name for ${global.name}")
            io.install(copy, tmp, mtimeOf(global), null, null)
            created += copy
        }
        val resolved = local.file.copy(version = local.file.version.merge(global.version).update(myShort, nowMillis() / 1000), modifiedBy = myShort)
        val stored = index.putLocal(resolved, local.flags, local.disk)
        changed += stored.wire
        localBlocks.indexRecord(stored, replaceExisting = true)
    }

    /** Same blocks as our copy: only the record (and modification time) has to change. */
    private fun shortcut(global: FileInfo, local: FolderIndex.Local?) =
        local != null && !local.file.deleted && local.file.type == FileInfoType.FILE && local.disk?.isDirectory == false &&
            local.flags and CONFLICT_FLAGS == 0 && local.file.blocksEqual(global)

    /** Send-only: never write; take over a peer's record only when it describes what we have (`folder_sendonly.go`). */
    private fun sendOnly(global: FileInfo, local: FolderIndex.Local?) {
        if (local == null) {
            if (global.invalid || global.deleted) record(global, 0, null)
            return
        }
        val a = local.file
        val equivalent = !local.isInvalid && a.type == global.type && a.deleted == global.deleted &&
            (a.deleted || a.isDirectory ||
                (a.size == global.size && a.blocksEqual(global) && abs(mtimeOf(a) - mtimeOf(global)) <= MOD_TIME_WINDOW_NANOS))
        if (equivalent) record(global, local.flags and LocalFlags.AMBIGUOUS, local.disk)
    }

    private fun record(file: FileInfo, flags: Int, disk: DiskStamp?) {
        val stored = index.putLocal(file, flags, disk)
        changed += stored.wire
        localBlocks.indexRecord(stored, replaceExisting = true)
    }

    /** A file we just wrote with a recent modification time is as ambiguous as one we scanned. */
    private fun flagsFor(stamp: DiskStamp?): Int =
        if (stamp != null && !stamp.isDirectory && nowMillis() - stamp.mtimeNanos / 1_000_000 < RACY_WINDOW_MS) LocalFlags.AMBIGUOUS else 0

    private suspend fun download(global: FileInfo): File {
        val blocks = global.blocks
        val offsets = LongArray(blocks.size)
        var totalSize = 0L
        for (i in blocks.indices) {
            offsets[i] = totalSize
            totalSize += blocks[i].size
        }
        if (totalSize != global.size) {
            throw IOException("${global.name}: blocks add up to $totalSize, not ${global.size}")
        }
        val tmp = io.newTemp()
        try {
            val holders = mutex.withLock { index.holders(global) }
            val permits = (MAX_IN_FLIGHT_BYTES / maxOf(global.blockSize, BlockSizes.MIN)).coerceIn(1, 16)
            val workerCount = minOf(permits, blocks.size)
            val nextBlock = AtomicInteger(0)
            RandomAccessFile(tmp, "rw").use { out ->
                out.setLength(global.size)
                val writing = Mutex()
                if (workerCount > 0) {
                    coroutineScope {
                        repeat(workerCount) {
                            launch(Dispatchers.IO) {
                                while (true) {
                                    val i = nextBlock.getAndIncrement()
                                    if (i >= blocks.size) break
                                    val block = blocks[i]
                                    val data = if (block.size == 0) {
                                        ByteArray(0)
                                    } else {
                                        localBlocks[block.hash]?.let { (name, localBlock) -> readLocal(name, localBlock) }
                                            ?: fetch(holders, global, block, i)
                                    }
                                    writing.withLock {
                                        out.seek(offsets[i])
                                        out.write(data)
                                    }
                                }
                            }
                        }
                    }
                }
                out.fd.sync()
            }
            return tmp
        } catch (e: Throwable) {
            tmp.delete()
            throw e
        }
    }

    private fun readLocal(name: String, block: BlockInfo): ByteArray? {
        if (presence(io.root.toPath(), name) != Presence.PRESENT) return null
        return runCatching {
            RandomAccessFile(File(io.root, name), "r").use { input ->
                ByteArray(block.size).also {
                    input.seek(block.offset)
                    input.readFully(it)
                }
            }
        }.getOrNull()?.takeIf { valid(it, block) }
    }

    private suspend fun fetch(holders: List<DeviceId>, global: FileInfo, block: BlockInfo, blockNo: Int): ByteArray {
        for (k in holders.indices) {
            val device = holders[(blockNo + k) % holders.size]
            val data = request(device, global, block, blockNo) ?: continue
            if (valid(data, block)) return data
        }
        throw IOException("${global.name}: no peer could send block $blockNo")
    }

    private fun valid(data: ByteArray, block: BlockInfo) =
        data.size == block.size && sha256.get()!!.apply { reset() }.digest(data).contentEquals(block.hash)

    private fun expectOf(local: FolderIndex.Local?): DiskStamp? = local?.takeIf { !it.file.deleted }?.disk

    /** Items we can hold on Android: no symlinks, every name segment within the 255-byte filesystem limit. */
    private fun supported(file: FileInfo) =
        (file.type == FileInfoType.FILE || file.type == FileInfoType.DIRECTORY) && file.name.split('/').all { it.toByteArray().size <= 255 }

    private fun stripped(file: FileInfo) = file.copy(blocks = emptyList(), blocksHash = ByteArray(0), size = 0)

    companion object {
        private const val MAX_IN_FLIGHT_BYTES = 32 shl 20
        private const val MOD_TIME_WINDOW_NANOS = 2_000_000_000L
        private const val RACY_WINDOW_MS = 2_000L
        private const val CONFLICT_FLAGS = LocalFlags.IGNORED or LocalFlags.UNSUPPORTED
        private val HEX_DIGITS = "0123456789abcdef".toCharArray()
        private val sha256 = object : ThreadLocal<MessageDigest>() {
            override fun initialValue(): MessageDigest = MessageDigest.getInstance("SHA-256")
        }

        private val ORDER = compareBy<FileInfo>(
            {
                when {
                    !it.deleted && it.isDirectory -> 0
                    !it.deleted -> 1
                    !it.isDirectory -> 2
                    else -> 3
                }
            },
            { if (it.deleted && it.isDirectory) -it.name.count { c -> c == '/' } else it.name.count { c -> c == '/' } },
            { it.name },
        )

        fun mtimeOf(file: FileInfo): Long = file.modifiedS * 1_000_000_000L + file.modifiedNs

        fun isConflict(name: String) = name.substringAfterLast('/').contains(".sync-conflict-")

        /** `<name>.sync-conflict-<local time>-<author><ext>`, as `conflictName` in `folder_sendrecv.go`. */
        fun conflictName(name: String, modifiedBy: Long, nowMillis: Long): String {
            val base = name.substringAfterLast('/')
            val ext = base.lastIndexOf('.').let { if (it >= 0) base.substring(it) else "" }
            val time = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date(nowMillis))
            return name.dropLast(ext.length) + ".sync-conflict-" + time + "-" + DeviceId.shortString(modifiedBy) + ext
        }

        internal fun ByteArray.toHex(): String {
            val out = CharArray(size * 2)
            for (i in indices) {
                val b = this[i].toInt() and 0xFF
                out[i * 2] = HEX_DIGITS[b ushr 4]
                out[i * 2 + 1] = HEX_DIGITS[b and 0x0F]
            }
            return String(out)
        }
    }
}

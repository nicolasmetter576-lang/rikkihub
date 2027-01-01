package me.rerere.lansync

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.random.Random

/** What an item looked like on disk when we last saw or wrote it; the reference for change detection and CAS. */
data class DiskStamp(val isDirectory: Boolean, val size: Long, val mtimeNanos: Long)

/** Local-only reasons a record of ours is not a valid copy (`FlagLocal*` in `lib/protocol/bep_fileinfo.go`). */
object LocalFlags {
    /** Changed here in a receive-only folder: sent invalid and with an empty version. */
    const val RECEIVE_ONLY = 1
    const val IGNORED = 2
    /** A symlink, an unusable name or another item we can't hold. */
    const val UNSUPPORTED = 4
    /** Seen while it might still be changing: hash it again next scan, whatever its stamp says. */
    const val AMBIGUOUS = 8
    const val INVALID = RECEIVE_ONLY or IGNORED or UNSUPPORTED
}

/**
 * What we know about one folder: our records and every peer's, with the index-ID and sequence bookkeeping for delta
 * index exchange, and each name's global version.
 *
 * Global version and need follow Syncthing 2.1.7 `internal/db/sqlite/folderdb_update.go` (`recalcGlobalForFile`,
 * `fileRow.Compare`). Not thread-safe: the engine owns one per folder and uses it from one coroutine at a time.
 *
 * Everything lives in one file, `index.bin`, replaced atomically, so rows and the sequences that advertise them are
 * always from the same generation.
 */
class FolderIndex private constructor(private val file: File, private val folderId: String) {
    class Local(val file: FileInfo, val flags: Int, val disk: DiskStamp?) {
        val isInvalid get() = flags and LocalFlags.INVALID != 0

        /** As it takes part in global-version selection here: our real vector, invalid if any reason says so. */
        val effective: FileInfo get() = if (isInvalid && !file.invalid) file.copy(invalid = true) else file

        /** As peers get it (`prepareFileInfoForIndex`): a receive-only change never becomes globally best. */
        val wire: FileInfo
            get() = when {
                flags and LocalFlags.RECEIVE_ONLY != 0 -> file.copy(invalid = true, version = Vector(emptyList()))
                isInvalid -> file.copy(invalid = true)
                else -> file
            }
    }

    class Peer(var indexId: Long, var maxSequence: Long, val files: HashMap<String, FileInfo> = HashMap())

    /** One record of a name. [device] is null for ours. */
    class Candidate(val device: DeviceId?, val file: FileInfo)

    var indexId: Long = newIndexId()
        private set
    var sequence: Long = 0
        private set
    /** Our highest sequence in `index.bin`: only rows up to here may be advertised. */
    @Volatile
    var savedSequence: Long = 0
        private set
    private val local = HashMap<String, Local>()
    private val peers = HashMap<DeviceId, Peer>()

    fun local(name: String): Local? = local[name]

    fun localRecords(): Collection<Local> = local.values

    /** Our records above sequence [after], as they go on the wire, in sequence order. */
    fun localSince(after: Long): List<FileInfo> =
        local.values.filter { it.file.sequence > after }.sortedBy { it.file.sequence }.map { it.wire }

    /** Stores a new version of ours under the next sequence number. */
    fun putLocal(file: FileInfo, flags: Int = 0, disk: DiskStamp?): Local {
        val stored = Local(file.copy(sequence = ++sequence), flags, disk)
        local[file.name] = stored
        return stored
    }

    /** Changes only local bookkeeping (flags, disk stamp): nothing peers see, so no new sequence. */
    fun updateLocalState(name: String, flags: Int, disk: DiskStamp?) {
        val current = local[name] ?: return
        local[name] = Local(current.file, flags, disk)
    }

    fun peer(device: DeviceId): Peer? = peers[device]

    fun peerDevices(): Set<DeviceId> = peers.keys.toSet()

    /** Forgets everything from [device] and remembers its new index ID. */
    fun resetPeer(device: DeviceId, newIndexId: Long) {
        peers[device] = Peer(newIndexId, 0)
    }

    fun forgetPeer(device: DeviceId) {
        peers.remove(device)
    }

    /** A full Index replaces what we had from the peer, keeping its index ID. */
    fun clearPeerFiles(device: DeviceId) {
        val peer = peers.getOrPut(device) { Peer(0, 0) }
        peer.files.clear()
        peer.maxSequence = 0
    }

    fun mergePeer(device: DeviceId, files: List<FileInfo>) {
        val peer = peers.getOrPut(device) { Peer(0, 0) }
        for (f in files) {
            peer.files[f.name] = f
            if (f.sequence > peer.maxSequence) peer.maxSequence = f.sequence
        }
    }

    fun names(): Set<String> = buildSet {
        addAll(local.keys)
        peers.values.forEach { addAll(it.files.keys) }
    }

    /** All records of [name], best first. */
    fun candidates(name: String): List<Candidate> = buildList {
        local[name]?.let { add(Candidate(null, it.effective)) }
        peers.forEach { (device, peer) -> peer.files[name]?.let { add(Candidate(device, it)) } }
    }.sortedWith(::compare)

    /** The global version: the best record that isn't invalid, or the best one if all are. */
    fun global(name: String): Candidate? {
        var bestValid: Candidate? = null
        var bestInvalid: Candidate? = null
        fun consider(candidate: Candidate) {
            if (!candidate.file.invalid) {
                if (bestValid == null || compare(candidate, bestValid!!) < 0) bestValid = candidate
            } else if (bestValid == null) {
                if (bestInvalid == null || compare(candidate, bestInvalid!!) < 0) bestInvalid = candidate
            }
        }
        local[name]?.let { consider(Candidate(null, it.effective)) }
        peers.forEach { (device, peer) -> peer.files[name]?.let { consider(Candidate(device, it)) } }
        return bestValid ?: bestInvalid
    }

    /** Returns the global [FileInfo] for [name] when we lack it and could fetch it, or null otherwise. */
    fun neededGlobal(name: String): FileInfo? {
        val localEffective = local[name]?.effective
        var bestValid: Candidate? = null
        if (localEffective != null && !localEffective.invalid) {
            bestValid = Candidate(null, localEffective)
        }
        peers.forEach { (device, peer) ->
            val file = peer.files[name] ?: return@forEach
            if (!file.invalid) {
                val candidate = Candidate(device, file)
                if (bestValid == null || compare(candidate, bestValid!!) < 0) bestValid = candidate
            }
        }
        val global = bestValid ?: return null
        if (global.device == null) return null
        if (localEffective == null) return if (global.file.deleted) null else global.file
        val ordering = localEffective.version.compare(global.file.version)
        if (ordering == Vector.Ordering.EQUAL || ordering == Vector.Ordering.GREATER) return null
        return global.file
    }

    /** Whether we lack the global version of [name] and could get it: `hasLocal` in `recalcGlobalForFile`. */
    fun needs(name: String): Boolean = neededGlobal(name) != null

    /** Global [FileInfo] entries that we currently lack and could fetch from peers. */
    fun neededFiles(): List<FileInfo> {
        if (peers.isEmpty()) return emptyList()
        val out = ArrayList<FileInfo>()
        if (peers.size == 1) {
            for (name in peers.values.first().files.keys) {
                neededGlobal(name)?.let(out::add)
            }
        } else {
            val seen = HashSet<String>()
            for (peer in peers.values) {
                for (name in peer.files.keys) {
                    if (seen.add(name)) neededGlobal(name)?.let(out::add)
                }
            }
        }
        return out
    }

    /** True when at least one file is currently needed from peers; stops at the first match. */
    fun hasNeeded(): Boolean {
        if (peers.isEmpty()) return false
        if (peers.size == 1) {
            for (name in peers.values.first().files.keys) {
                if (neededGlobal(name) != null) return true
            }
            return false
        }
        val seen = HashSet<String>()
        for (peer in peers.values) {
            for (name in peer.files.keys) {
                if (seen.add(name) && neededGlobal(name) != null) return true
            }
        }
        return false
    }

    fun needed(): List<String> = neededFiles().map { it.name }

    /** Peers holding exactly [global]'s version of its name: where its blocks can be requested. */
    fun holders(global: FileInfo): List<DeviceId> = peers.mapNotNull { (device, peer) ->
        device.takeIf { peer.files[global.name]?.let { !it.invalid && it.version.compare(global.version) == Vector.Ordering.EQUAL } == true }
    }

    internal class Snapshot(val bytes: ByteArray, val sequence: Long)

    /** Serializes the current index state into memory; caller must hold the folder mutex. */
    internal fun snapshot(): Snapshot {
        val bytes = ProtoWriter().apply {
            long(1, indexId)
            long(2, sequence)
            local.values.sortedBy { it.file.sequence }.forEach { record ->
                message(3) {
                    raw(1, Bep.encodeFileInfo(record.file))
                    int(2, record.flags)
                    record.disk?.let { disk ->
                        bool(3, true)
                        bool(4, disk.isDirectory)
                        long(5, disk.size)
                        long(6, disk.mtimeNanos)
                    }
                }
            }
            peers.forEach { (device, peer) ->
                message(4) {
                    bytes(1, device.bytes)
                    long(2, peer.indexId)
                    long(3, peer.maxSequence)
                    peer.files.values.forEach { raw(4, Bep.encodeFileInfo(it)) }
                }
            }
        }.toByteArray()
        return Snapshot(bytes, sequence)
    }

    /** Atomically persists [snapshot] to `index.bin`; safe outside the folder mutex when serialized per index. */
    internal fun writeSnapshot(snapshot: Snapshot) {
        file.parentFile.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(snapshot.bytes)
            out.fd.sync()
        }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        savedSequence = maxOf(savedSequence, snapshot.sequence)
    }

    fun save() {
        writeSnapshot(snapshot())
    }

    private fun load() {
        val r = ProtoReader(file.readBytes())
        while (true) when (r.next()) {
            ProtoReader.END -> break
            1 -> indexId = r.long()
            2 -> sequence = r.long()
            3 -> {
                val m = r.message()
                var info: FileInfo? = null
                var flags = 0
                var hasDisk = false
                var isDirectory = false
                var size = 0L
                var mtime = 0L
                while (true) when (m.next()) {
                    ProtoReader.END -> break
                    1 -> info = Bep.decodeFileInfo(m.bytes())
                    2 -> flags = m.int()
                    3 -> hasDisk = m.bool()
                    4 -> isDirectory = m.bool()
                    5 -> size = m.long()
                    6 -> mtime = m.long()
                    else -> m.skip()
                }
                val stored = info ?: throw BepProtocolException("local record without a file")
                local[stored.name] = Local(stored, flags, if (hasDisk) DiskStamp(isDirectory, size, mtime) else null)
            }
            4 -> {
                val m = r.message()
                var device: DeviceId? = null
                val peer = Peer(0, 0)
                while (true) when (m.next()) {
                    ProtoReader.END -> break
                    1 -> device = DeviceId.fromBytes(m.bytes())
                    2 -> peer.indexId = m.long()
                    3 -> peer.maxSequence = m.long()
                    4 -> Bep.decodeFileInfo(m.bytes()).let { peer.files[it.name] = it }
                    else -> m.skip()
                }
                peers[device ?: throw BepProtocolException("peer record without a device")] = peer
            }
            else -> r.skip()
        }
        if (indexId == 0L) throw BepProtocolException("index without an index ID")
        sequence = maxOf(sequence, local.values.maxOfOrNull { it.file.sequence } ?: 0)
        savedSequence = sequence
    }

    companion object {
        /**
         * Loads `index.bin` from [dir], or starts fresh with a new index ID when there is none or it can't be read.
         * Starting fresh costs a rescan and full exchange; history that only the index held (old tombstones and
         * vectors) is gone, and peers' surviving copies come back.
         */
        fun open(dir: File, folderId: String): FolderIndex {
            val index = FolderIndex(File(dir, "index.bin"), folderId)
            if (index.file.exists()) {
                runCatching { index.load() }.onFailure {
                    index.local.clear()
                    index.peers.clear()
                    index.sequence = 0
                    index.savedSequence = 0
                    index.indexId = newIndexId()
                }
            }
            return index
        }

        private fun newIndexId(): Long {
            var id: Long
            do id = Random.nextLong() while (id == 0L)
            return id
        }

        /** Negative when [a] ranks before [b]: `fileRow.Compare`. */
        fun compare(a: Candidate, b: Candidate): Int {
            val ordering = a.file.version.compare(b.file.version)
            return when (ordering) {
                Vector.Ordering.EQUAL -> when {
                    a.file.invalid != b.file.invalid -> if (a.file.invalid) 1 else -1
                    // Lower device index first; we are always the lowest, order among peers is irrelevant.
                    a.device == null && b.device != null -> -1
                    b.device == null && a.device != null -> 1
                    else -> 0
                }
                Vector.Ordering.GREATER -> -1
                Vector.Ordering.LESSER -> 1
                Vector.Ordering.CONCURRENT_GREATER, Vector.Ordering.CONCURRENT_LESSER -> when {
                    a.file.invalid != b.file.invalid -> if (a.file.invalid) 1 else -1
                    else -> {
                        val newer = compareValuesBy(a.file, b.file, { it.modifiedS }, { it.modifiedNs })
                        when {
                            newer != 0 -> -newer
                            ordering == Vector.Ordering.CONCURRENT_GREATER -> -1
                            else -> 1
                        }
                    }
                }
            }
        }
    }
}

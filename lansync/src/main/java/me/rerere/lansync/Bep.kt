package me.rerere.lansync

/**
 * Block Exchange Protocol v1 messages, as Syncthing 2.1.7 defines them in `proto/bep/bep.proto`.
 *
 * Encrypted folders are not supported: `FileInfo.encrypted` is dropped, and `Device.encryption_password_token` is
 * kept only so that a share using it can be recognised and refused. `FileInfo.platform` (ownership, xattrs) is kept
 * as opaque bytes and passed on unchanged, so a desktop's attributes survive a round trip through us.
 */
sealed interface BepMessage

class BepProtocolException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class Hello(
    val deviceName: String,
    val clientName: String,
    val clientVersion: String,
    val numConnections: Int,
    /** Unix time in nanoseconds. Syncthing builds the connection ID from both sides' values. */
    val timestamp: Long,
)

data class ClusterConfig(val folders: List<Folder>, val secondary: Boolean = false) : BepMessage

data class Folder(
    val id: String,
    val label: String,
    val type: FolderType,
    val stopReason: FolderStopReason,
    val devices: List<Device>,
)

data class Device(
    val id: DeviceId,
    val name: String,
    val addresses: List<String>,
    val compression: Compression,
    val certName: String,
    val maxSequence: Long,
    val introducer: Boolean,
    /** uint64 on the wire. */
    val indexId: Long,
    val skipIntroductionRemovals: Boolean,
    val encryptionPasswordToken: ByteArray = ByteArray(0),
)

enum class Compression { METADATA, NEVER, ALWAYS }

enum class FolderType { SEND_RECEIVE, SEND_ONLY, RECEIVE_ONLY, RECEIVE_ENCRYPTED }

enum class FolderStopReason { RUNNING, PAUSED }

data class Index(val folder: String, val files: List<FileInfo>, val lastSequence: Long) : BepMessage

data class IndexUpdate(
    val folder: String,
    val files: List<FileInfo>,
    val lastSequence: Long,
    val prevSequence: Long,
) : BepMessage

data class FileInfo(
    val name: String,
    val type: FileInfoType,
    val size: Long,
    val permissions: Int,
    val modifiedS: Long,
    val modifiedNs: Int,
    /** The [DeviceId.shortId] of the device that made this version; uint64 on the wire. */
    val modifiedBy: Long,
    val deleted: Boolean,
    val invalid: Boolean,
    val noPermissions: Boolean,
    val version: Vector,
    val sequence: Long,
    val blockSize: Int,
    val blocks: List<BlockInfo>,
    val symlinkTarget: ByteArray,
    val blocksHash: ByteArray,
    val previousBlocksHash: ByteArray,
    /** The `PlatformData` message, undecoded. */
    val platform: ByteArray = ByteArray(0),
) {
    val isDirectory get() = type == FileInfoType.DIRECTORY

    /** Whether replacing [previous] with this is a conflict: `InConflictWith` in `lib/protocol/bep_fileinfo.go`. */
    fun inConflictWith(previous: FileInfo): Boolean {
        val order = version.compare(previous.version)
        if (order == Vector.Ordering.GREATER || order == Vector.Ordering.EQUAL) return false
        if (previousBlocksHash.isEmpty() || blocksHash.isEmpty()) return true
        // Based on the contents we have: not really a conflict.
        return !previousBlocksHash.contentEquals(previous.blocksHash)
    }

    /** Same contents: `BlocksEqual`, by blocks hash when both have one, else block by block. */
    fun blocksEqual(other: FileInfo): Boolean {
        if (blocksHash.isNotEmpty() && other.blocksHash.isNotEmpty() && blocksHash.contentEquals(other.blocksHash)) return true
        return blocks.size == other.blocks.size && blocks.indices.all { blocks[it].hash.contentEquals(other.blocks[it].hash) }
    }
}

/** Wire values 2 and 3 are deprecated symlink kinds, kept so that ordinals stay equal to wire values. */
enum class FileInfoType { FILE, DIRECTORY, SYMLINK_FILE, SYMLINK_DIRECTORY, SYMLINK }

data class BlockInfo(val offset: Long, val size: Int, val hash: ByteArray)

/**
 * A version vector, as `lib/protocol/vector.go`: counters sorted by ID, compared as **unsigned** 64-bit numbers.
 */
data class Vector(val counters: List<Counter>) {
    enum class Ordering { EQUAL, GREATER, LESSER, CONCURRENT_LESSER, CONCURRENT_GREATER }

    /**
     * Our own change: our counter becomes `max(old + 1, now)` in Unix seconds, so that counters stay meaningful
     * across index resets, as Syncthing 2 does.
     */
    fun update(id: Long, nowSeconds: Long = System.currentTimeMillis() / 1000): Vector {
        val i = counters.indexOfFirst { it.id == id }
        if (i >= 0) {
            val bumped = counters[i].value + 1
            val updated = Counter(id, if (java.lang.Long.compareUnsigned(bumped, nowSeconds) > 0) bumped else nowSeconds)
            return Vector(counters.toMutableList().also { it[i] = updated })
        }
        val at = counters.indexOfFirst { java.lang.Long.compareUnsigned(it.id, id) > 0 }.let { if (it < 0) counters.size else it }
        return Vector(counters.toMutableList().also { it.add(at, Counter(id, maxOf(1, nowSeconds))) })
    }

    /** Only our own counter: a record made without regard to the others' versions (`DropOthers`). */
    fun dropOthers(id: Long): Vector = Vector(counters.filter { it.id == id })

    /** The per-ID maximum of both. */
    fun merge(other: Vector): Vector {
        val values = sortedMapOf<Long, Long>(java.lang.Long::compareUnsigned)
        for (c in counters + other.counters) {
            val current = values[c.id]
            if (current == null || java.lang.Long.compareUnsigned(c.value, current) > 0) values[c.id] = c.value
        }
        return Vector(values.map { (id, value) -> Counter(id, value) })
    }

    fun counter(id: Long): Long = counters.firstOrNull { it.id == id }?.value ?: 0

    fun compare(other: Vector): Ordering {
        val ids = (counters.map { it.id } + other.counters.map { it.id }).toSortedSet(java.lang.Long::compareUnsigned)
        var result = Ordering.EQUAL
        for (id in ids) {
            val order = java.lang.Long.compareUnsigned(counter(id), other.counter(id))
            if (order > 0) {
                if (result == Ordering.LESSER) return Ordering.CONCURRENT_LESSER
                result = Ordering.GREATER
            } else if (order < 0) {
                if (result == Ordering.GREATER) return Ordering.CONCURRENT_GREATER
                result = Ordering.LESSER
            }
        }
        return result
    }
}

/** Both fields are uint64 on the wire. */
data class Counter(val id: Long, val value: Long)

data class Request(
    val id: Int,
    val folder: String,
    val name: String,
    val offset: Long,
    val size: Int,
    val hash: ByteArray,
    val fromTemporary: Boolean,
    val blockNo: Int,
) : BepMessage

data class Response(val id: Int, val data: ByteArray, val code: ErrorCode) : BepMessage

enum class ErrorCode { NO_ERROR, GENERIC, NO_SUCH_FILE, INVALID_FILE }

data class DownloadProgress(val folder: String, val updates: List<FileDownloadProgressUpdate>) : BepMessage

data class FileDownloadProgressUpdate(
    val updateType: FileDownloadProgressUpdateType,
    val name: String,
    val version: Vector,
    val blockIndexes: List<Int>,
    val blockSize: Int,
)

enum class FileDownloadProgressUpdateType { APPEND, FORGET }

data object Ping : BepMessage

data class Close(val reason: String) : BepMessage

/** Encoding and decoding of BEP message bodies; framing lives in [BepConnection]. */
internal object Bep {
    /** `MessageType` values. */
    fun typeOf(message: BepMessage): Int = when (message) {
        is ClusterConfig -> 0
        is Index -> 1
        is IndexUpdate -> 2
        is Request -> 3
        is Response -> 4
        is DownloadProgress -> 5
        Ping -> 6
        is Close -> 7
    }

    fun encode(message: BepMessage): ByteArray = ProtoWriter().apply {
        when (message) {
            is ClusterConfig -> {
                message.folders.forEach { message(1) { folder(it) } }
                bool(2, message.secondary)
            }
            is Index -> {
                string(1, message.folder)
                message.files.forEach { message(2) { fileInfo(it) } }
                long(3, message.lastSequence)
            }
            is IndexUpdate -> {
                string(1, message.folder)
                message.files.forEach { message(2) { fileInfo(it) } }
                long(3, message.lastSequence)
                long(4, message.prevSequence)
            }
            is Request -> {
                int(1, message.id)
                string(2, message.folder)
                string(3, message.name)
                long(4, message.offset)
                int(5, message.size)
                bytes(6, message.hash)
                bool(7, message.fromTemporary)
                int(9, message.blockNo)
            }
            is Response -> {
                int(1, message.id)
                bytes(2, message.data)
                int(3, message.code.ordinal)
            }
            is DownloadProgress -> {
                string(1, message.folder)
                message.updates.forEach { update ->
                    message(2) {
                        int(1, update.updateType.ordinal)
                        string(2, update.name)
                        message(3) { vector(update.version) }
                        packedInts(4, update.blockIndexes)
                        int(5, update.blockSize)
                    }
                }
            }
            Ping -> Unit
            is Close -> string(1, message.reason)
        }
    }.toByteArray()

    /** Returns null for a message type this version doesn't know; Syncthing skips those too. */
    fun decode(type: Int, body: ByteArray): BepMessage? {
        val r = ProtoReader(body)
        return when (type) {
            0 -> r.clusterConfig()
            1 -> r.index()
            2 -> r.indexUpdate()
            3 -> r.request()
            4 -> r.response()
            5 -> r.downloadProgress()
            6 -> Ping.also { r.skipAll() }
            7 -> r.close()
            else -> null
        }
    }

    fun encodeHello(hello: Hello): ByteArray = ProtoWriter().apply {
        string(1, hello.deviceName)
        string(2, hello.clientName)
        string(3, hello.clientVersion)
        int(4, hello.numConnections)
        long(5, hello.timestamp)
    }.toByteArray()

    fun decodeHello(body: ByteArray): Hello {
        val r = ProtoReader(body)
        var deviceName = ""
        var clientName = ""
        var clientVersion = ""
        var numConnections = 0
        var timestamp = 0L
        while (true) when (r.next()) {
            ProtoReader.END -> return Hello(deviceName, clientName, clientVersion, numConnections, timestamp)
            1 -> deviceName = r.string()
            2 -> clientName = r.string()
            3 -> clientVersion = r.string()
            4 -> numConnections = r.int()
            5 -> timestamp = r.long()
            else -> r.skip()
        }
    }

    fun encodeFileInfo(file: FileInfo): ByteArray = ProtoWriter().apply { fileInfo(file) }.toByteArray()

    fun decodeFileInfo(bytes: ByteArray): FileInfo = ProtoReader(bytes).fileInfo()

    /** `Header`: the message type and whether the body is LZ4 compressed. */
    fun encodeHeader(type: Int, lz4: Boolean): ByteArray = ProtoWriter().apply {
        int(1, type)
        bool(2, lz4)
    }.toByteArray()

    fun decodeHeader(bytes: ByteArray): Pair<Int, Int> {
        val r = ProtoReader(bytes)
        var type = 0
        var compression = 0
        while (true) when (r.next()) {
            ProtoReader.END -> return type to compression
            1 -> type = r.int()
            2 -> compression = r.int()
            else -> r.skip()
        }
    }

    private fun ProtoWriter.folder(folder: Folder) {
        string(1, folder.id)
        string(2, folder.label)
        int(3, folder.type.ordinal)
        int(7, folder.stopReason.ordinal)
        folder.devices.forEach { device ->
            message(16) {
                bytes(1, device.id.bytes)
                string(2, device.name)
                strings(3, device.addresses)
                int(4, device.compression.ordinal)
                string(5, device.certName)
                long(6, device.maxSequence)
                bool(7, device.introducer)
                long(8, device.indexId)
                bool(9, device.skipIntroductionRemovals)
                bytes(10, device.encryptionPasswordToken)
            }
        }
    }

    private fun ProtoWriter.fileInfo(file: FileInfo) {
        string(1, file.name)
        int(2, file.type.ordinal)
        long(3, file.size)
        int(4, file.permissions)
        long(5, file.modifiedS)
        bool(6, file.deleted)
        bool(7, file.invalid)
        bool(8, file.noPermissions)
        message(9) { vector(file.version) }
        long(10, file.sequence)
        int(11, file.modifiedNs)
        long(12, file.modifiedBy)
        int(13, file.blockSize)
        raw(14, file.platform)
        file.blocks.forEach { block ->
            message(16) {
                long(1, block.offset)
                int(2, block.size)
                bytes(3, block.hash)
            }
        }
        bytes(17, file.symlinkTarget)
        bytes(18, file.blocksHash)
        bytes(20, file.previousBlocksHash)
    }

    private fun ProtoWriter.vector(vector: Vector) {
        vector.counters.forEach { counter ->
            message(1) {
                long(1, counter.id)
                long(2, counter.value)
            }
        }
    }

    private fun ProtoReader.clusterConfig(): ClusterConfig {
        val folders = ArrayList<Folder>()
        var secondary = false
        while (true) when (next()) {
            ProtoReader.END -> return ClusterConfig(folders, secondary)
            1 -> folders += message().folder()
            2 -> secondary = bool()
            else -> skip()
        }
    }

    private fun ProtoReader.folder(): Folder {
        var id = ""
        var label = ""
        var type = FolderType.SEND_RECEIVE
        var stopReason = FolderStopReason.RUNNING
        val devices = ArrayList<Device>()
        while (true) when (next()) {
            ProtoReader.END -> return Folder(id, label, type, stopReason, devices)
            1 -> id = string()
            2 -> label = string()
            3 -> type = enumValue(int())
            7 -> stopReason = enumValue(int())
            16 -> devices += message().device()
            else -> skip()
        }
    }

    private fun ProtoReader.device(): Device {
        var id: DeviceId? = null
        var name = ""
        val addresses = ArrayList<String>()
        var compression = Compression.METADATA
        var certName = ""
        var maxSequence = 0L
        var introducer = false
        var indexId = 0L
        var skipIntroductionRemovals = false
        var token = EMPTY
        while (true) when (next()) {
            ProtoReader.END -> return Device(
                id ?: throw BepProtocolException("device without an ID"),
                name, addresses, compression, certName, maxSequence, introducer, indexId, skipIntroductionRemovals, token,
            )
            1 -> id = bytes().let {
                if (it.size != 32) throw BepProtocolException("device ID of ${it.size} bytes")
                DeviceId.fromBytes(it)
            }
            2 -> name = string()
            3 -> addresses += string()
            4 -> compression = enumValue(int())
            5 -> certName = string()
            6 -> maxSequence = long()
            7 -> introducer = bool()
            8 -> indexId = long()
            9 -> skipIntroductionRemovals = bool()
            10 -> token = bytes()
            else -> skip()
        }
    }

    private fun ProtoReader.index(): Index {
        var folder = ""
        val files = ArrayList<FileInfo>()
        var lastSequence = 0L
        while (true) when (next()) {
            ProtoReader.END -> return Index(folder, files, lastSequence)
            1 -> folder = string()
            2 -> files += message().fileInfo()
            3 -> lastSequence = long()
            else -> skip()
        }
    }

    private fun ProtoReader.indexUpdate(): IndexUpdate {
        var folder = ""
        val files = ArrayList<FileInfo>()
        var lastSequence = 0L
        var prevSequence = 0L
        while (true) when (next()) {
            ProtoReader.END -> return IndexUpdate(folder, files, lastSequence, prevSequence)
            1 -> folder = string()
            2 -> files += message().fileInfo()
            3 -> lastSequence = long()
            4 -> prevSequence = long()
            else -> skip()
        }
    }

    private fun ProtoReader.fileInfo(): FileInfo {
        var name = ""
        var type = FileInfoType.FILE
        var size = 0L
        var permissions = 0
        var modifiedS = 0L
        var modifiedNs = 0
        var modifiedBy = 0L
        var deleted = false
        var invalid = false
        var noPermissions = false
        var version = Vector(emptyList())
        var sequence = 0L
        var blockSize = 0
        val blocks = ArrayList<BlockInfo>()
        var symlinkTarget = EMPTY
        var blocksHash = EMPTY
        var previousBlocksHash = EMPTY
        var platform = EMPTY
        while (true) when (next()) {
            ProtoReader.END -> return FileInfo(
                name, type, size, permissions, modifiedS, modifiedNs, modifiedBy, deleted, invalid, noPermissions,
                version, sequence, blockSize, blocks, symlinkTarget, blocksHash, previousBlocksHash, platform,
            )
            1 -> name = string()
            2 -> type = enumValue(int())
            3 -> size = long()
            4 -> permissions = int()
            5 -> modifiedS = long()
            6 -> deleted = bool()
            7 -> invalid = bool()
            8 -> noPermissions = bool()
            9 -> version = message().vector()
            10 -> sequence = long()
            11 -> modifiedNs = int()
            12 -> modifiedBy = long()
            13 -> blockSize = int()
            14 -> platform = bytes()
            16 -> blocks += message().blockInfo()
            17 -> symlinkTarget = bytes()
            18 -> blocksHash = bytes()
            20 -> previousBlocksHash = bytes()
            else -> skip()
        }
    }

    private fun ProtoReader.blockInfo(): BlockInfo {
        var offset = 0L
        var size = 0
        var hash = EMPTY
        while (true) when (next()) {
            ProtoReader.END -> return BlockInfo(offset, size, hash)
            1 -> offset = long()
            2 -> size = int()
            3 -> hash = bytes()
            else -> skip()
        }
    }

    private fun ProtoReader.vector(): Vector {
        val counters = ArrayList<Counter>()
        while (true) when (next()) {
            ProtoReader.END -> return Vector(counters)
            1 -> counters += message().counter()
            else -> skip()
        }
    }

    private fun ProtoReader.counter(): Counter {
        var id = 0L
        var value = 0L
        while (true) when (next()) {
            ProtoReader.END -> return Counter(id, value)
            1 -> id = long()
            2 -> value = long()
            else -> skip()
        }
    }

    private fun ProtoReader.request(): Request {
        var id = 0
        var folder = ""
        var name = ""
        var offset = 0L
        var size = 0
        var hash = EMPTY
        var fromTemporary = false
        var blockNo = 0
        while (true) when (next()) {
            ProtoReader.END -> return Request(id, folder, name, offset, size, hash, fromTemporary, blockNo)
            1 -> id = int()
            2 -> folder = string()
            3 -> name = string()
            4 -> offset = long()
            5 -> size = int()
            6 -> hash = bytes()
            7 -> fromTemporary = bool()
            9 -> blockNo = int()
            else -> skip()
        }
    }

    private fun ProtoReader.response(): Response {
        var id = 0
        var data = EMPTY
        var code = ErrorCode.NO_ERROR
        while (true) when (next()) {
            ProtoReader.END -> return Response(id, data, code)
            1 -> id = int()
            2 -> data = bytes()
            3 -> code = enumValue(int())
            else -> skip()
        }
    }

    private fun ProtoReader.downloadProgress(): DownloadProgress {
        var folder = ""
        val updates = ArrayList<FileDownloadProgressUpdate>()
        while (true) when (next()) {
            ProtoReader.END -> return DownloadProgress(folder, updates)
            1 -> folder = string()
            2 -> updates += message().downloadProgressUpdate()
            else -> skip()
        }
    }

    private fun ProtoReader.downloadProgressUpdate(): FileDownloadProgressUpdate {
        var updateType = FileDownloadProgressUpdateType.APPEND
        var name = ""
        var version = Vector(emptyList())
        val blockIndexes = ArrayList<Int>()
        var blockSize = 0
        while (true) when (next()) {
            ProtoReader.END -> return FileDownloadProgressUpdate(updateType, name, version, blockIndexes, blockSize)
            1 -> updateType = enumValue(int())
            2 -> name = string()
            3 -> version = message().vector()
            4 -> blockIndexes += ints()
            5 -> blockSize = int()
            else -> skip()
        }
    }

    private fun ProtoReader.close(): Close {
        var reason = ""
        while (true) when (next()) {
            ProtoReader.END -> return Close(reason)
            1 -> reason = string()
            else -> skip()
        }
    }

    private fun ProtoReader.skipAll() {
        while (next() != ProtoReader.END) skip()
    }

    private inline fun <reified E : Enum<E>> enumValue(wire: Int): E =
        enumValues<E>().getOrNull(wire) ?: throw BepProtocolException("unknown ${E::class.simpleName} value $wire")

    private val EMPTY = ByteArray(0)
}

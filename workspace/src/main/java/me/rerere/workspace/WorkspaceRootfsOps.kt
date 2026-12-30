package me.rerere.workspace

import android.os.Build
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.AccessDeniedException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.DirectoryStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemLoopException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.EnumSet
import java.util.concurrent.atomic.AtomicBoolean

internal object PosixErrno {
    const val EPERM = 1
    const val ENOENT = 2
    const val EIO = 5
    const val EBADF = 9
    const val EACCES = 13
    const val EEXIST = 17
    const val ENOTDIR = 20
    const val EISDIR = 21
    const val EINVAL = 22
    const val ENOSPC = 28
    const val EROFS = 30
    const val ENOTEMPTY = 39
    const val ELOOP = 40
    const val EOPNOTSUPP = 95
}

internal object PosixMode {
    const val S_IFMT = 0xF000
    const val S_IFDIR = 0x4000
    const val S_IFREG = 0x8000
    const val S_IFLNK = 0xA000

    const val ALL_PERMS = 0xFFF // 07777
    const val OWNER_R = 0x100 // 0400
    const val OWNER_RX = 0x140 // 0500
    const val OWNER_RW = 0x180 // 0600
    const val OWNER_RWX = 0x1C0 // 0700
    const val MODE_0644 = 0x1A4 // 0644
    const val MODE_0755 = 0x1ED // 0755
    const val MODE_0777 = 0x1FF // 0777
    const val MODE_1777 = 0x3FF // 01777
    const val S_ISGID = 0x400 // 02000
}

data class NodeIdentity(
    val dev: Long,
    val ino: Long,
)

internal data class PosixNodeStat(
    val dev: Long,
    val ino: Long,
    val rawMode: Int,
    val uid: Long,
    val gid: Long,
    val size: Long,
) {
    val mode: Int get() = rawMode and PosixMode.ALL_PERMS
    val fileType: Int get() = rawMode and PosixMode.S_IFMT
    val isDir: Boolean get() = fileType == PosixMode.S_IFDIR
    val isRegularFile: Boolean get() = fileType == PosixMode.S_IFREG
    val isSymlink: Boolean get() = fileType == PosixMode.S_IFLNK
    val identity: NodeIdentity get() = NodeIdentity(dev, ino)
}

internal data class ProcessCredentials(
    val euid: Long,
    val egid: Long,
    val supplementaryGroups: Set<Long>,
) {
    fun ownsGroup(gid: Long): Boolean = gid == egid || gid in supplementaryGroups
}

internal class RawSegment(val bytes: ByteArray) {
    init {
        require(bytes.isNotEmpty()) { "Segment name must not be empty" }
        require(bytes.none { it == 0.toByte() || it == '/'.code.toByte() }) {
            "Segment name must be a single path segment without NUL or slash"
        }
        val asText = bytes.decodeToString()
        require(asText != "." && asText != "..") { "Segment name must not be '.' or '..'" }
    }

    fun utf8Display(): String = bytes.decodeToString()

    fun matchesAscii(expected: String): Boolean {
        if (bytes.size != expected.length) return false
        for (i in expected.indices) {
            if (bytes[i] != expected[i].code.toByte()) return false
        }
        return true
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is RawSegment && bytes.contentEquals(other.bytes))

    override fun hashCode(): Int = bytes.contentHashCode()

    override fun toString(): String = utf8Display()

    companion object {
        fun fromUtf8(name: String): RawSegment = RawSegment(name.toByteArray(Charsets.UTF_8))
    }
}

internal class PosixIoException(
    val op: String,
    val errno: Int,
    val relativePath: String? = null,
    message: String = buildMessage(op, errno, relativePath),
    cause: Throwable? = null,
) : IOException(message, cause) {
    companion object {
        private fun buildMessage(op: String, errno: Int, relativePath: String?): String {
            val target = relativePath?.takeIf { it.isNotEmpty() }?.let { " ($it)" }.orEmpty()
            return "$op failed$target: errno=$errno"
        }
    }
}

internal interface RootfsDirHandle : AutoCloseable

internal interface RootfsNodeHandle : AutoCloseable

internal interface RootfsDirCursor : AutoCloseable {
    fun nextBatch(maxEntries: Int): List<RawSegment>
}

internal interface RootfsFsOps {
    fun credentials(): ProcessCredentials
    fun openRootDir(canonicalDir: File): RootfsDirHandle
    fun openPathNoFollow(parent: RootfsDirHandle, name: RawSegment): RootfsNodeHandle
    fun openDirNoFollow(parent: RootfsDirHandle, name: RawSegment): RootfsDirHandle
    fun openFileReadNoFollow(parent: RootfsDirHandle, name: RawSegment): RootfsNodeHandle
    fun createFileExclusive(parent: RootfsDirHandle, name: RawSegment): RootfsNodeHandle
    fun mkdirAt(parent: RootfsDirHandle, name: RawSegment, mode: Int)
    fun unlinkAt(parent: RootfsDirHandle, name: RawSegment, removeDir: Boolean)
    fun renameAt(oldParent: RootfsDirHandle, oldName: RawSegment, newParent: RootfsDirHandle, newName: RawSegment)
    fun readLinkAt(parent: RootfsDirHandle, name: RawSegment): ByteArray
    fun symlinkAt(targetBytes: ByteArray, parent: RootfsDirHandle, linkName: RawSegment)
    fun statNode(handle: RootfsNodeHandle): PosixNodeStat
    fun statDir(handle: RootfsDirHandle): PosixNodeStat
    fun statAtNoFollow(parent: RootfsDirHandle, name: RawSegment): PosixNodeStat?
    fun fchmod(handle: RootfsNodeHandle, mode: Int)
    fun fchmodDir(handle: RootfsDirHandle, mode: Int)
    fun chmodPinnedNode(handle: RootfsNodeHandle, mode: Int)
    fun fsync(handle: RootfsNodeHandle)
    fun fsyncDir(handle: RootfsDirHandle)
    fun read(handle: RootfsNodeHandle, buf: ByteArray, offset: Int, len: Int): Int
    fun write(handle: RootfsNodeHandle, buf: ByteArray, offset: Int, len: Int): Int
    fun openDirCursor(dir: RootfsDirHandle): RootfsDirCursor
}

internal fun isJvmHostEnvironment(fingerprint: String? = Build.FINGERPRINT): Boolean =
    fingerprint == null || fingerprint.equals("robolectric", ignoreCase = true)

internal fun selectRootfsFsOps(): RootfsFsOps =
    if (isJvmHostEnvironment()) JvmNioRootfsOps else AndroidNativeRootfsOps

internal object WorkspaceRootfsJni {
    init {
        System.loadLibrary("workspace_pty")
    }

    @JvmStatic external fun openRootDir(pathBytes: ByteArray): Int
    @JvmStatic external fun openPathNoFollow(dirFd: Int, nameBytes: ByteArray): Int
    @JvmStatic external fun openDirNoFollow(dirFd: Int, nameBytes: ByteArray): Int
    @JvmStatic external fun openFileReadNoFollow(dirFd: Int, nameBytes: ByteArray): Int
    @JvmStatic external fun createFileExclusive(dirFd: Int, nameBytes: ByteArray): Int
    @JvmStatic external fun mkdirAt(dirFd: Int, nameBytes: ByteArray, mode: Int): Int
    @JvmStatic external fun unlinkAt(dirFd: Int, nameBytes: ByteArray, removeDir: Boolean): Int
    @JvmStatic external fun renameAt(oldDirFd: Int, oldNameBytes: ByteArray, newDirFd: Int, newNameBytes: ByteArray): Int
    @JvmStatic external fun readLinkAt(dirFd: Int, nameBytes: ByteArray, outErrno: IntArray): ByteArray?
    @JvmStatic external fun symlinkAt(targetBytes: ByteArray, dirFd: Int, linkNameBytes: ByteArray): Int
    @JvmStatic external fun statFd(fd: Int, outStat: LongArray): Int
    @JvmStatic external fun statAtNoFollow(dirFd: Int, nameBytes: ByteArray, outStat: LongArray): Int
    @JvmStatic external fun fchmodFd(fd: Int, mode: Int): Int
    @JvmStatic external fun chmodProcSelfFd(fd: Int, mode: Int): Int
    @JvmStatic external fun fsyncFd(fd: Int): Int
    @JvmStatic external fun readFd(fd: Int, buf: ByteArray, offset: Int, len: Int): Int
    @JvmStatic external fun writeFd(fd: Int, buf: ByteArray, offset: Int, len: Int): Int
    @JvmStatic external fun closeFd(fd: Int): Int
    @JvmStatic external fun getUidAndGroups(): LongArray?
    @JvmStatic external fun openDirStream(dirFd: Int, outErrno: IntArray): Long
    @JvmStatic external fun readDirBatch(dirPtr: Long, maxEntries: Int, outErrno: IntArray): Array<ByteArray>?
    @JvmStatic external fun closeDirStream(dirPtr: Long): Int
}

private object AndroidNativeRootfsOps : RootfsFsOps {

    private class NativeFdHandle(rawFd: Int) : RootfsDirHandle, RootfsNodeHandle {
        private val pfd: ParcelFileDescriptor = try {
            ParcelFileDescriptor.adoptFd(rawFd)
        } catch (t: Throwable) {
            runCatching { WorkspaceRootfsJni.closeFd(rawFd) }
            throw t
        }
        private val closed = AtomicBoolean(false)

        fun borrowFd(): Int {
            check(!closed.get()) { "File descriptor handle is already closed" }
            return pfd.fd
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                pfd.close()
            }
        }
    }

    private class NativeDirCursor(private val ptr: Long) : RootfsDirCursor {
        private val closed = AtomicBoolean(false)

        override fun nextBatch(maxEntries: Int): List<RawSegment> {
            check(!closed.get()) { "Directory stream is already closed" }
            val err = IntArray(1)
            val batch = WorkspaceRootfsJni.readDirBatch(ptr, maxEntries, err)
                ?: throw PosixIoException("readdir", err[0].takeIf { it > 0 } ?: PosixErrno.EIO)
            if (batch.isEmpty()) return emptyList()
            val out = ArrayList<RawSegment>(batch.size)
            for (raw in batch) {
                out.add(RawSegment(raw))
            }
            return out
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                WorkspaceRootfsJni.closeDirStream(ptr)
            }
        }
    }

    private fun asNative(handle: RootfsDirHandle): NativeFdHandle = handle as NativeFdHandle
    private fun asNative(handle: RootfsNodeHandle): NativeFdHandle = handle as NativeFdHandle

    private fun adoptOrThrow(rawFd: Int, op: String, rel: String? = null): NativeFdHandle {
        if (rawFd < 0) throw PosixIoException(op, -rawFd, rel)
        return NativeFdHandle(rawFd)
    }

    private fun checkRc(rc: Int, op: String, rel: String? = null) {
        if (rc < 0) throw PosixIoException(op, -rc, rel)
    }

    private fun toStat(arr: LongArray): PosixNodeStat = PosixNodeStat(
        dev = arr[0],
        ino = arr[1],
        rawMode = arr[2].toInt(),
        uid = arr[3],
        gid = arr[4],
        size = arr[5],
    )

    override fun credentials(): ProcessCredentials {
        val raw = WorkspaceRootfsJni.getUidAndGroups()
            ?: throw PosixIoException("getUidAndGroups", PosixErrno.EIO)
        if (raw.size < 2) throw PosixIoException("getUidAndGroups", PosixErrno.EINVAL)
        val groups = HashSet<Long>((raw.size - 2).coerceAtLeast(0))
        for (i in 2 until raw.size) groups.add(raw[i])
        return ProcessCredentials(euid = raw[0], egid = raw[1], supplementaryGroups = groups)
    }

    override fun openRootDir(canonicalDir: File): RootfsDirHandle {
        val bytes = canonicalDir.path.toByteArray(Charsets.UTF_8)
        return adoptOrThrow(WorkspaceRootfsJni.openRootDir(bytes), "openRootDir")
    }

    override fun openPathNoFollow(parent: RootfsDirHandle, name: RawSegment): RootfsNodeHandle =
        adoptOrThrow(
            WorkspaceRootfsJni.openPathNoFollow(asNative(parent).borrowFd(), name.bytes),
            "openPathNoFollow",
            name.utf8Display(),
        )

    override fun openDirNoFollow(parent: RootfsDirHandle, name: RawSegment): RootfsDirHandle =
        adoptOrThrow(
            WorkspaceRootfsJni.openDirNoFollow(asNative(parent).borrowFd(), name.bytes),
            "openDirNoFollow",
            name.utf8Display(),
        )

    override fun openFileReadNoFollow(parent: RootfsDirHandle, name: RawSegment): RootfsNodeHandle =
        adoptOrThrow(
            WorkspaceRootfsJni.openFileReadNoFollow(asNative(parent).borrowFd(), name.bytes),
            "openFileReadNoFollow",
            name.utf8Display(),
        )

    override fun createFileExclusive(parent: RootfsDirHandle, name: RawSegment): RootfsNodeHandle =
        adoptOrThrow(
            WorkspaceRootfsJni.createFileExclusive(asNative(parent).borrowFd(), name.bytes),
            "createFileExclusive",
            name.utf8Display(),
        )

    override fun mkdirAt(parent: RootfsDirHandle, name: RawSegment, mode: Int) {
        checkRc(
            WorkspaceRootfsJni.mkdirAt(asNative(parent).borrowFd(), name.bytes, mode and PosixMode.ALL_PERMS),
            "mkdirAt",
            name.utf8Display(),
        )
    }

    override fun unlinkAt(parent: RootfsDirHandle, name: RawSegment, removeDir: Boolean) {
        checkRc(
            WorkspaceRootfsJni.unlinkAt(asNative(parent).borrowFd(), name.bytes, removeDir),
            if (removeDir) "rmdirAt" else "unlinkAt",
            name.utf8Display(),
        )
    }

    override fun renameAt(
        oldParent: RootfsDirHandle,
        oldName: RawSegment,
        newParent: RootfsDirHandle,
        newName: RawSegment,
    ) {
        checkRc(
            WorkspaceRootfsJni.renameAt(
                asNative(oldParent).borrowFd(),
                oldName.bytes,
                asNative(newParent).borrowFd(),
                newName.bytes,
            ),
            "renameAt",
            newName.utf8Display(),
        )
    }

    override fun readLinkAt(parent: RootfsDirHandle, name: RawSegment): ByteArray {
        val err = IntArray(1)
        return WorkspaceRootfsJni.readLinkAt(asNative(parent).borrowFd(), name.bytes, err)
            ?: throw PosixIoException("readLinkAt", err[0].takeIf { it > 0 } ?: PosixErrno.EIO, name.utf8Display())
    }

    override fun symlinkAt(targetBytes: ByteArray, parent: RootfsDirHandle, linkName: RawSegment) {
        checkRc(
            WorkspaceRootfsJni.symlinkAt(targetBytes, asNative(parent).borrowFd(), linkName.bytes),
            "symlinkAt",
            linkName.utf8Display(),
        )
    }

    override fun statNode(handle: RootfsNodeHandle): PosixNodeStat {
        val out = LongArray(6)
        checkRc(WorkspaceRootfsJni.statFd(asNative(handle).borrowFd(), out), "statFd")
        return toStat(out)
    }

    override fun statDir(handle: RootfsDirHandle): PosixNodeStat {
        val out = LongArray(6)
        checkRc(WorkspaceRootfsJni.statFd(asNative(handle).borrowFd(), out), "statDir")
        return toStat(out)
    }

    override fun statAtNoFollow(parent: RootfsDirHandle, name: RawSegment): PosixNodeStat? {
        val out = LongArray(6)
        val rc = WorkspaceRootfsJni.statAtNoFollow(asNative(parent).borrowFd(), name.bytes, out)
        if (rc == -PosixErrno.ENOENT) return null
        checkRc(rc, "statAtNoFollow", name.utf8Display())
        return toStat(out)
    }

    override fun fchmod(handle: RootfsNodeHandle, mode: Int) {
        checkRc(WorkspaceRootfsJni.fchmodFd(asNative(handle).borrowFd(), mode and PosixMode.ALL_PERMS), "fchmod")
    }

    override fun fchmodDir(handle: RootfsDirHandle, mode: Int) {
        checkRc(WorkspaceRootfsJni.fchmodFd(asNative(handle).borrowFd(), mode and PosixMode.ALL_PERMS), "fchmodDir")
    }

    override fun chmodPinnedNode(handle: RootfsNodeHandle, mode: Int) {
        checkRc(
            WorkspaceRootfsJni.chmodProcSelfFd(asNative(handle).borrowFd(), mode and PosixMode.ALL_PERMS),
            "chmodProcSelfFd",
        )
    }

    override fun fsync(handle: RootfsNodeHandle) {
        checkRc(WorkspaceRootfsJni.fsyncFd(asNative(handle).borrowFd()), "fsync")
    }

    override fun fsyncDir(handle: RootfsDirHandle) {
        checkRc(WorkspaceRootfsJni.fsyncFd(asNative(handle).borrowFd()), "fsyncDir")
    }

    override fun read(handle: RootfsNodeHandle, buf: ByteArray, offset: Int, len: Int): Int {
        val n = WorkspaceRootfsJni.readFd(asNative(handle).borrowFd(), buf, offset, len)
        if (n < 0) throw PosixIoException("read", -n)
        return n
    }

    override fun write(handle: RootfsNodeHandle, buf: ByteArray, offset: Int, len: Int): Int {
        val n = WorkspaceRootfsJni.writeFd(asNative(handle).borrowFd(), buf, offset, len)
        if (n < 0) throw PosixIoException("write", -n)
        return n
    }

    override fun openDirCursor(dir: RootfsDirHandle): RootfsDirCursor {
        val err = IntArray(1)
        val ptr = WorkspaceRootfsJni.openDirStream(asNative(dir).borrowFd(), err)
        if (ptr == 0L) {
            throw PosixIoException("openDirStream", err[0].takeIf { it > 0 } ?: PosixErrno.EIO)
        }
        return try {
            NativeDirCursor(ptr)
        } catch (t: Throwable) {
            runCatching { WorkspaceRootfsJni.closeDirStream(ptr) }
            throw t
        }
    }
}

private object JvmNioRootfsOps : RootfsFsOps {
    private val chmodLock = Any()

    private class JvmDirHandle(
        val path: Path,
        val identity: NodeIdentity,
        val secureStream: SecureDirectoryStream<Path>?,
        private val rawStream: DirectoryStream<Path>,
    ) : RootfsDirHandle {
        private val closed = AtomicBoolean(false)
        override fun close() {
            if (closed.compareAndSet(false, true)) {
                rawStream.close()
            }
        }
    }

    private class JvmNodeHandle(
        val path: Path,
        val identity: NodeIdentity,
        val isSymlink: Boolean,
        val channel: SeekableByteChannel?,
    ) : RootfsNodeHandle {
        private val closed = AtomicBoolean(false)
        override fun close() {
            if (closed.compareAndSet(false, true)) {
                channel?.close()
            }
        }
    }

    private class JvmDirCursor(
        private val stream: DirectoryStream<Path>,
    ) : RootfsDirCursor {
        private val iterator = stream.iterator()
        private val closed = AtomicBoolean(false)

        override fun nextBatch(maxEntries: Int): List<RawSegment> {
            check(!closed.get()) { "Directory stream is already closed" }
            val result = ArrayList<RawSegment>(maxEntries.coerceAtMost(256))
            try {
                while (result.size < maxEntries && iterator.hasNext()) {
                    val name = iterator.next().fileName?.toString() ?: continue
                    if (name == "." || name == "..") continue
                    result.add(RawSegment.fromUtf8(name))
                }
            } catch (e: IOException) {
                throw mapNioError("readdir", e)
            } catch (e: java.nio.file.DirectoryIteratorException) {
                throw mapNioError("readdir", e.cause ?: e)
            }
            return result
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                stream.close()
            }
        }
    }

    private fun asDir(handle: RootfsDirHandle): JvmDirHandle = handle as JvmDirHandle
    private fun asNode(handle: RootfsNodeHandle): JvmNodeHandle = handle as JvmNodeHandle

    private fun childPath(parent: JvmDirHandle, name: RawSegment): Path =
        parent.path.resolve(name.utf8Display())

    private fun lstatPath(path: Path): PosixNodeStat? {
        return try {
            val attrs = Files.readAttributes(path, "unix:mode,dev,ino,uid,gid,size", LinkOption.NOFOLLOW_LINKS)
            PosixNodeStat(
                dev = (attrs["dev"] as Number).toLong(),
                ino = (attrs["ino"] as Number).toLong(),
                rawMode = (attrs["mode"] as Number).toInt(),
                uid = (attrs["uid"] as Number).toLong(),
                gid = (attrs["gid"] as Number).toLong(),
                size = (attrs["size"] as Number).toLong(),
            )
        } catch (_: NoSuchFileException) {
            null
        } catch (e: IOException) {
            throw mapNioError("lstat", e)
        }
    }

    private fun mapNioError(op: String, e: Throwable, rel: String? = null): PosixIoException {
        if (e is PosixIoException) return e
        val errno = when (e) {
            is NoSuchFileException -> PosixErrno.ENOENT
            is AccessDeniedException -> PosixErrno.EACCES
            is FileAlreadyExistsException -> PosixErrno.EEXIST
            is DirectoryNotEmptyException -> PosixErrno.ENOTEMPTY
            is NotDirectoryException -> PosixErrno.ENOTDIR
            is FileSystemLoopException -> PosixErrno.ELOOP
            else -> {
                val msg = e.message.orEmpty()
                when {
                    msg.contains("No space left", ignoreCase = true) -> PosixErrno.ENOSPC
                    msg.contains("Not a directory", ignoreCase = true) -> PosixErrno.ENOTDIR
                    msg.contains("Is a directory", ignoreCase = true) -> PosixErrno.EISDIR
                    msg.contains("Directory not empty", ignoreCase = true) -> PosixErrno.ENOTEMPTY
                    msg.contains("Permission denied", ignoreCase = true) -> PosixErrno.EACCES
                    msg.contains("Operation not permitted", ignoreCase = true) -> PosixErrno.EPERM
                    else -> PosixErrno.EIO
                }
            }
        }
        return PosixIoException(op, errno, rel, cause = e)
    }

    override fun credentials(): ProcessCredentials {
        var euid = 0L
        var egid = 0L
        val groups = HashSet<Long>()
        val statusFile = File("/proc/self/status")
        if (statusFile.isFile) {
            for (line in statusFile.readLines()) {
                when {
                    line.startsWith("Uid:") -> {
                        val parts = line.removePrefix("Uid:").trim().split(Regex("\\s+"))
                        euid = parts.getOrNull(1)?.toLongOrNull() ?: parts.firstOrNull()?.toLongOrNull() ?: 0L
                    }
                    line.startsWith("Gid:") -> {
                        val parts = line.removePrefix("Gid:").trim().split(Regex("\\s+"))
                        egid = parts.getOrNull(1)?.toLongOrNull() ?: parts.firstOrNull()?.toLongOrNull() ?: 0L
                    }
                    line.startsWith("Groups:") -> {
                        line.removePrefix("Groups:").trim().split(Regex("\\s+"))
                            .mapNotNull { it.toLongOrNull() }
                            .forEach { groups.add(it) }
                    }
                }
            }
        }
        return ProcessCredentials(euid = euid, egid = egid, supplementaryGroups = groups)
    }

    override fun openRootDir(canonicalDir: File): RootfsDirHandle {
        val path = canonicalDir.toPath()
        val st = lstatPath(path) ?: throw PosixIoException("openRootDir", PosixErrno.ENOENT)
        if (st.isSymlink) throw PosixIoException("openRootDir", PosixErrno.ELOOP)
        if (!st.isDir) throw PosixIoException("openRootDir", PosixErrno.ENOTDIR)
        val stream = try {
            Files.newDirectoryStream(path)
        } catch (e: IOException) {
            throw mapNioError("openRootDir", e)
        }
        return JvmDirHandle(path, st.identity, stream as? SecureDirectoryStream<Path>, stream)
    }

    override fun openPathNoFollow(parent: RootfsDirHandle, name: RawSegment): RootfsNodeHandle {
        val path = childPath(asDir(parent), name)
        val st = lstatPath(path) ?: throw PosixIoException("openPathNoFollow", PosixErrno.ENOENT, name.utf8Display())
        return JvmNodeHandle(path, st.identity, st.isSymlink, channel = null)
    }

    override fun openDirNoFollow(parent: RootfsDirHandle, name: RawSegment): RootfsDirHandle {
        val dir = asDir(parent)
        val path = childPath(dir, name)
        val st = lstatPath(path) ?: throw PosixIoException("openDirNoFollow", PosixErrno.ENOENT, name.utf8Display())
        if (st.isSymlink) throw PosixIoException("openDirNoFollow", PosixErrno.ELOOP, name.utf8Display())
        if (!st.isDir) throw PosixIoException("openDirNoFollow", PosixErrno.ENOTDIR, name.utf8Display())
        val stream: DirectoryStream<Path> = try {
            dir.secureStream?.newDirectoryStream(path.fileName, LinkOption.NOFOLLOW_LINKS)
                ?: Files.newDirectoryStream(path)
        } catch (e: IOException) {
            throw mapNioError("openDirNoFollow", e, name.utf8Display())
        }
        return JvmDirHandle(path, st.identity, stream as? SecureDirectoryStream<Path>, stream)
    }

    override fun openFileReadNoFollow(parent: RootfsDirHandle, name: RawSegment): RootfsNodeHandle {
        val dir = asDir(parent)
        val path = childPath(dir, name)
        val st = lstatPath(path) ?: throw PosixIoException("openFileReadNoFollow", PosixErrno.ENOENT, name.utf8Display())
        if (st.isSymlink) throw PosixIoException("openFileReadNoFollow", PosixErrno.ELOOP, name.utf8Display())
        if (st.isDir) throw PosixIoException("openFileReadNoFollow", PosixErrno.EISDIR, name.utf8Display())
        if (!st.isRegularFile) {
            return JvmNodeHandle(path, st.identity, isSymlink = false, channel = null)
        }
        val channel = try {
            dir.secureStream?.newByteChannel(path.fileName, EnumSet.of(StandardOpenOption.READ))
                ?: Files.newByteChannel(path, EnumSet.of(StandardOpenOption.READ))
        } catch (e: IOException) {
            throw mapNioError("openFileReadNoFollow", e, name.utf8Display())
        }
        return JvmNodeHandle(path, st.identity, isSymlink = false, channel = channel)
    }

    override fun createFileExclusive(parent: RootfsDirHandle, name: RawSegment): RootfsNodeHandle {
        val dir = asDir(parent)
        val path = childPath(dir, name)
        val perms = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        val channel = try {
            dir.secureStream?.newByteChannel(
                path.fileName,
                EnumSet.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW),
                perms,
            ) ?: Files.newByteChannel(
                path,
                EnumSet.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW),
                perms,
            )
        } catch (e: IOException) {
            throw mapNioError("createFileExclusive", e, name.utf8Display())
        }
        val st = try {
            lstatPath(path) ?: throw PosixIoException("createFileExclusive", PosixErrno.ENOENT, name.utf8Display())
        } catch (t: Throwable) {
            runCatching { channel.close() }
            throw t
        }
        return JvmNodeHandle(path, st.identity, isSymlink = false, channel = channel)
    }

    override fun mkdirAt(parent: RootfsDirHandle, name: RawSegment, mode: Int) {
        val path = childPath(asDir(parent), name)
        try {
            Files.createDirectory(path)
            Files.setAttribute(path, "unix:mode", mode and PosixMode.ALL_PERMS)
        } catch (e: IOException) {
            throw mapNioError("mkdirAt", e, name.utf8Display())
        }
    }

    override fun unlinkAt(parent: RootfsDirHandle, name: RawSegment, removeDir: Boolean) {
        val dir = asDir(parent)
        val path = childPath(dir, name)
        try {
            val secure = dir.secureStream
            if (secure != null) {
                if (removeDir) secure.deleteDirectory(path.fileName) else secure.deleteFile(path.fileName)
            } else {
                val st = lstatPath(path) ?: throw PosixIoException("unlinkAt", PosixErrno.ENOENT, name.utf8Display())
                if (removeDir && !st.isDir) throw PosixIoException("rmdirAt", PosixErrno.ENOTDIR, name.utf8Display())
                if (!removeDir && st.isDir) throw PosixIoException("unlinkAt", PosixErrno.EISDIR, name.utf8Display())
                Files.delete(path)
            }
        } catch (e: IOException) {
            throw mapNioError(if (removeDir) "rmdirAt" else "unlinkAt", e, name.utf8Display())
        }
    }

    override fun renameAt(
        oldParent: RootfsDirHandle,
        oldName: RawSegment,
        newParent: RootfsDirHandle,
        newName: RawSegment,
    ) {
        val oldDir = asDir(oldParent)
        val newDir = asDir(newParent)
        val oldPath = childPath(oldDir, oldName)
        val newPath = childPath(newDir, newName)
        try {
            Files.move(oldPath, newPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: IOException) {
            throw mapNioError("renameAt", e, newName.utf8Display())
        }
    }

    override fun readLinkAt(parent: RootfsDirHandle, name: RawSegment): ByteArray {
        val path = childPath(asDir(parent), name)
        return try {
            Files.readSymbolicLink(path).toString().toByteArray(Charsets.UTF_8)
        } catch (e: IOException) {
            throw mapNioError("readLinkAt", e, name.utf8Display())
        }
    }

    override fun symlinkAt(targetBytes: ByteArray, parent: RootfsDirHandle, linkName: RawSegment) {
        val path = childPath(asDir(parent), linkName)
        try {
            Files.createSymbolicLink(path, File(targetBytes.decodeToString()).toPath())
        } catch (e: IOException) {
            throw mapNioError("symlinkAt", e, linkName.utf8Display())
        }
    }

    override fun statNode(handle: RootfsNodeHandle): PosixNodeStat {
        val node = asNode(handle)
        return lstatPath(node.path) ?: throw PosixIoException("statNode", PosixErrno.ENOENT)
    }

    override fun statDir(handle: RootfsDirHandle): PosixNodeStat {
        val dir = asDir(handle)
        return lstatPath(dir.path) ?: throw PosixIoException("statDir", PosixErrno.ENOENT)
    }

    override fun statAtNoFollow(parent: RootfsDirHandle, name: RawSegment): PosixNodeStat? =
        lstatPath(childPath(asDir(parent), name))

    private fun chmodVerifiedPath(path: Path, expectedIdentity: NodeIdentity, mode: Int, op: String) {
        synchronized(chmodLock) {
            val current = lstatPath(path) ?: throw PosixIoException(op, PosixErrno.ENOENT)
            if (current.isSymlink) throw PosixIoException(op, PosixErrno.ELOOP)
            if (current.identity != expectedIdentity) {
                throw PosixIoException(op, PosixErrno.ENOENT, message = "$op aborted: node identity changed")
            }
            try {
                Files.setAttribute(path, "unix:mode", mode and PosixMode.ALL_PERMS)
            } catch (e: IOException) {
                throw mapNioError(op, e)
            }
        }
    }

    override fun fchmod(handle: RootfsNodeHandle, mode: Int) {
        val node = asNode(handle)
        if (node.isSymlink) throw PosixIoException("fchmod", PosixErrno.ELOOP)
        chmodVerifiedPath(node.path, node.identity, mode, "fchmod")
    }

    override fun fchmodDir(handle: RootfsDirHandle, mode: Int) {
        val dir = asDir(handle)
        chmodVerifiedPath(dir.path, dir.identity, mode, "fchmodDir")
    }

    override fun chmodPinnedNode(handle: RootfsNodeHandle, mode: Int) {
        val node = asNode(handle)
        if (node.isSymlink) throw PosixIoException("chmodPinnedNode", PosixErrno.ELOOP)
        chmodVerifiedPath(node.path, node.identity, mode, "chmodPinnedNode")
    }

    override fun fsync(handle: RootfsNodeHandle) {
        val ch = asNode(handle).channel
        if (ch is java.nio.channels.FileChannel) {
            try {
                ch.force(true)
            } catch (e: IOException) {
                throw mapNioError("fsync", e)
            }
        }
    }

    override fun fsyncDir(handle: RootfsDirHandle) {
        // Best-effort directory sync on JVM test host.
        runCatching {
            java.nio.channels.FileChannel.open(asDir(handle).path, StandardOpenOption.READ).use { it.force(true) }
        }
    }

    override fun read(handle: RootfsNodeHandle, buf: ByteArray, offset: Int, len: Int): Int {
        val ch = asNode(handle).channel ?: throw PosixIoException("read", PosixErrno.EBADF)
        return try {
            val n = ch.read(ByteBuffer.wrap(buf, offset, len))
            if (n < 0) 0 else n
        } catch (e: IOException) {
            throw mapNioError("read", e)
        }
    }

    override fun write(handle: RootfsNodeHandle, buf: ByteArray, offset: Int, len: Int): Int {
        val ch = asNode(handle).channel ?: throw PosixIoException("write", PosixErrno.EBADF)
        return try {
            ch.write(ByteBuffer.wrap(buf, offset, len))
        } catch (e: IOException) {
            throw mapNioError("write", e)
        }
    }

    override fun openDirCursor(dir: RootfsDirHandle): RootfsDirCursor {
        val stream = try {
            Files.newDirectoryStream(asDir(dir).path)
        } catch (e: IOException) {
            throw mapNioError("openDirCursor", e)
        }
        return JvmDirCursor(stream)
    }
}

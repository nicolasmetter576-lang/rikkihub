package me.rerere.workspace

import android.os.ParcelFileDescriptor
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * A running local background shell command whose merged stdout/stderr is drained into a bounded,
 * owner-scoped log file on the host and exposed read-only inside PRoot at `/tmp/rikkihub/background/<taskId>.log`.
 *
 * All blocking methods must be called off the main thread.
 */
interface WorkspaceBackgroundCommand {
    val taskId: String

    /** Guest-visible path (`/tmp/rikkihub/background/<taskId>.log`). */
    val logPath: String

    /** Verified host log file inside the owner's dedicated background log directory. */
    val logFile: File

    /** Host-side process identity for persistence & cold-start orphan recovery; null if unavailable. */
    val processIdentity: ProotProcessIdentity?

    val isAlive: Boolean
    val exitCode: Int?

    /** True once output exceeded [maxLogBytes] (or hit a host disk write error) and further bytes were discarded. */
    val logTruncated: Boolean

    /** Number of output bytes discarded after hitting [maxLogBytes]. */
    val droppedBytes: Long

    val maxLogBytes: Long

    /** Blocks until the command exits (and final buffered output is flushed to [logFile]), returning its exit code. */
    fun waitFor(): Int

    /** Current byte size of the bounded log file on disk. */
    fun outputSize(): Long

    /** Symlink-safe raw read of up to [maxBytes] bytes starting at [offset]. */
    fun readOutput(offset: Long, maxBytes: Int): ByteArray

    /**
     * Incremental UTF-8-safe read advancing from [offset], bounded to at most [maxBytes] tail bytes.
     * Skips leading UTF-8 continuation bytes, reports [WorkspaceBackgroundLogChunk.skippedBytes],
     * holds back incomplete trailing UTF-8 bytes while running, and surfaces truncation metadata.
     */
    fun readOutputChunk(
        offset: Long,
        maxBytes: Int = WorkspaceBackgroundLog.DEFAULT_READ_MAX_BYTES,
    ): WorkspaceBackgroundLogChunk = WorkspaceBackgroundLog.readIncremental(
        ownerLogDir = logFile.parentFile ?: error("Log file has no owner directory"),
        taskId = taskId,
        offset = offset,
        maxBytes = maxBytes,
        isRunning = isAlive,
        knownTruncated = logTruncated,
        droppedBytes = droppedBytes,
        maxLogBytes = maxLogBytes,
    )

    /** Independent bounded tail read (does not advance any model cursor; suitable for panel previews). */
    fun readTailChunk(
        maxBytes: Int = WorkspaceBackgroundLog.DEFAULT_READ_MAX_BYTES,
    ): WorkspaceBackgroundLogChunk = WorkspaceBackgroundLog.readTail(
        ownerLogDir = logFile.parentFile ?: error("Log file has no owner directory"),
        taskId = taskId,
        maxBytes = maxBytes,
        isRunning = isAlive,
        knownTruncated = logTruncated,
        droppedBytes = droppedBytes,
        maxLogBytes = maxLogBytes,
    )

    /**
     * Waits up to [waitMillis] until new log bytes arrive past [afterOffset], truncation occurs,
     * or the command exits. Returns true if woke up by output/truncation/exit, false on timeout.
     * Interrupting the calling thread cancels only this wait and never terminates the command.
     */
    @Throws(InterruptedException::class)
    fun awaitOutputOrExit(afterOffset: Long, waitMillis: Long): Boolean

    /**
     * Graceful SIGTERM to guest tracees (for [graceMillis]), then forced SIGKILL to PRoot (relying on
     * `PTRACE_O_EXITKILL`) and `/proc` verification. Never fabricates success when exit is unconfirmed.
     */
    fun terminate(
        graceMillis: Long = DEFAULT_TERMINATE_GRACE_MS,
        forceKillWaitMillis: Long = DEFAULT_FORCE_KILL_WAIT_MS,
    ): WorkspaceBackgroundTerminationResult

    /** Convenience shutdown delegating to [terminate]. */
    fun kill() {
        terminate()
    }

    companion object {
        const val DEFAULT_TERMINATE_GRACE_MS = 3_000L
        const val DEFAULT_FORCE_KILL_WAIT_MS = 2_000L
    }
}

data class WorkspaceBackgroundTerminationResult(
    /** True only when both the supervisor reaped PRoot and `/proc/<prootPid>` is no longer our process. */
    val confirmed: Boolean,
    val exitCode: Int?,
    /** True when the process exited during the graceful SIGTERM window (or was already exited). */
    val graceful: Boolean,
    /** Non-null when [confirmed] is false and the PRoot PID could not be confirmed dead. */
    val stillAlivePid: Int? = null,
)

data class WorkspaceBackgroundLogChunk(
    val text: String,
    val nextOffset: Long,
    val skippedBytes: Long,
    val totalBytes: Long,
    val logTruncated: Boolean = false,
    val droppedBytes: Long = 0L,
    val maxLogBytes: Long = WorkspaceBackgroundLog.DEFAULT_MAX_LOG_BYTES,
) {
    val truncationNotice: String?
        get() = when {
            !logTruncated -> null
            droppedBytes > 0L ->
                "Background output exceeded the $maxLogBytes-byte log limit; $droppedBytes additional bytes were discarded."
            else ->
                "Background output reached the $maxLogBytes-byte log limit; further output was discarded."
        }
}

/**
 * Owner-scoped, symlink-safe, UTF-8-aligned log storage and incremental reader for background commands.
 * Safe to use both while a command is alive and on historical/recovered log files after restart.
 */
object WorkspaceBackgroundLog {
    const val DEFAULT_MAX_LOG_BYTES = 32L * 1024L * 1024L
    const val DEFAULT_READ_MAX_BYTES = 16 * 1024
    internal const val TRUNCATION_TRAILER_MIN_CAP = 256L
    internal const val TRUNCATION_TRAILER_TEXT =
        "\n[rikkihub] Output truncated: log size limit reached; further output discarded.\n"
    internal val TRUNCATION_TRAILER_BYTES: ByteArray = TRUNCATION_TRAILER_TEXT.toByteArray(StandardCharsets.UTF_8)

    private val TASK_ID_REGEX = Regex("[A-Za-z0-9._-]+")
    private const val MAX_TASK_ID_LENGTH = 128

    fun validateTaskId(taskId: String) {
        require(taskId.isNotEmpty() && taskId.length <= MAX_TASK_ID_LENGTH) {
            "Invalid background taskId length"
        }
        require(taskId != "." && taskId != ".." && taskId.matches(TASK_ID_REGEX)) {
            "Invalid background taskId: $taskId"
        }
    }

    fun guestLogPath(taskId: String): String {
        validateTaskId(taskId)
        return "${WorkspaceManager.BACKGROUND_LOG_GUEST_DIR}/$taskId.log"
    }

    fun taskIdFromLogFile(logFile: File): String {
        val name = logFile.name
        require(name.endsWith(".log") && name.length > 4) {
            "Background log file must be named <taskId>.log: $name"
        }
        return name.removeSuffix(".log").also(::validateTaskId)
    }

    /**
     * Verifies [ownerLogDir] is a non-symlink directory (creating it when [createIfMissing] is true)
     * and returns its canonical directory path.
     */
    fun resolveOwnerLogDir(ownerLogDir: File, createIfMissing: Boolean): File {
        val path = ownerLogDir.toPath()
        require(!Files.isSymbolicLink(path)) {
            "Background log directory must not be a symbolic link: ${ownerLogDir.name}"
        }
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            require(createIfMissing) { "Background log directory does not exist: ${ownerLogDir.name}" }
            ownerLogDir.mkdirs()
        }
        require(!Files.isSymbolicLink(path) && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            "Background log directory is not a regular directory: ${ownerLogDir.name}"
        }
        return ownerLogDir.canonicalFile
    }

    /** Returns the verified non-symlink log file path inside [ownerLogDir] for atomic creation. */
    fun resolveLogFileForCreation(ownerLogDir: File, taskId: String): File {
        validateTaskId(taskId)
        val canonicalDir = resolveOwnerLogDir(ownerLogDir, createIfMissing = true)
        val file = File(canonicalDir, "$taskId.log")
        require(file.parentFile == canonicalDir) { "Log file escapes owner directory" }
        val filePath = file.toPath()
        require(!Files.isSymbolicLink(filePath)) { "Refusing to create log over symbolic link" }
        require(!Files.exists(filePath, LinkOption.NOFOLLOW_LINKS)) {
            "Background log file already exists for taskId: $taskId"
        }
        return file
    }

    /** Atomically claims and opens a brand-new regular log file using `CREATE_NEW | WRITE | NOFOLLOW_LINKS`. */
    internal fun createExclusiveLogChannel(logFile: File): SeekableByteChannel {
        val parent = requireNotNull(logFile.parentFile) { "Log file has no parent directory" }
        val canonicalDir = resolveOwnerLogDir(parent, createIfMissing = true)
        val taskId = taskIdFromLogFile(logFile)
        val verified = File(canonicalDir, "$taskId.log")
        require(logFile.absoluteFile.normalize() == verified || logFile.canonicalFile == verified) {
            "Log file path must be canonical inside owner directory"
        }
        return Files.newByteChannel(
            verified.toPath(),
            setOf<OpenOption>(
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS,
            ),
        )
    }

    /** Symlink-safe byte size query for a single task log inside [ownerLogDir]. */
    fun fileSize(ownerLogDir: File, taskId: String): Long {
        val path = resolveExistingLogPathOrNull(ownerLogDir, taskId) ?: return 0L
        return try {
            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (attrs.isRegularFile) attrs.size() else 0L
        } catch (_: NoSuchFileException) {
            0L
        }
    }

    /** Symlink-safe raw byte read from [offset] up to [maxBytes]. */
    fun readRaw(ownerLogDir: File, taskId: String, offset: Long, maxBytes: Int): ByteArray {
        require(offset >= 0L) { "offset must be >= 0: $offset" }
        require(maxBytes >= 0) { "maxBytes must be >= 0: $maxBytes" }
        if (maxBytes == 0) return ByteArray(0)
        val path = resolveExistingLogPathOrNull(ownerLogDir, taskId) ?: return ByteArray(0)
        return openReadChannelNoFollow(path).use { channel ->
            val size = channel.size()
            if (offset >= size) return ByteArray(0)
            val toRead = minOf(size - offset, maxBytes.toLong()).toInt()
            readExact(channel, offset, toRead)
        }
    }

    /**
     * Reads incrementally from [offset] (clamped to the last [maxBytes] bytes if behind),
     * skipping leading UTF-8 continuation bytes and holding back incomplete trailing UTF-8 sequences
     * while [isRunning] is true.
     */
    fun readIncremental(
        ownerLogDir: File,
        taskId: String,
        offset: Long,
        maxBytes: Int = DEFAULT_READ_MAX_BYTES,
        isRunning: Boolean = false,
        knownTruncated: Boolean = false,
        droppedBytes: Long = 0L,
        maxLogBytes: Long = DEFAULT_MAX_LOG_BYTES,
    ): WorkspaceBackgroundLogChunk {
        require(offset >= 0L) { "offset must be >= 0: $offset" }
        require(maxBytes > 0) { "maxBytes must be > 0: $maxBytes" }
        val path = resolveExistingLogPathOrNull(ownerLogDir, taskId) ?: return WorkspaceBackgroundLogChunk(
            text = "",
            nextOffset = offset,
            skippedBytes = 0L,
            totalBytes = 0L,
            logTruncated = knownTruncated,
            droppedBytes = droppedBytes,
            maxLogBytes = maxLogBytes,
        )
        return openReadChannelNoFollow(path).use { channel ->
            val totalSize = channel.size()
            val clampedOffset = offset.coerceAtMost(totalSize)
            val available = totalSize - clampedOffset
            if (available <= 0L) {
                val truncatedOnDisk = knownTruncated || hasTruncationTrailer(channel, totalSize)
                return WorkspaceBackgroundLogChunk(
                    text = "",
                    nextOffset = clampedOffset,
                    skippedBytes = 0L,
                    totalBytes = totalSize,
                    logTruncated = truncatedOnDisk,
                    droppedBytes = droppedBytes,
                    maxLogBytes = maxLogBytes,
                )
            }
            val windowStart = if (available > maxBytes.toLong()) totalSize - maxBytes.toLong() else clampedOffset
            val rawSkipped = windowStart - clampedOffset
            val rawBytes = readExact(channel, windowStart, (totalSize - windowStart).toInt())
            val truncatedOnDisk = knownTruncated || hasTruncationTrailer(channel, totalSize, windowStart, rawBytes)
            decodeAlignedChunk(
                bytes = rawBytes,
                windowStart = windowStart,
                rawSkipped = rawSkipped,
                totalSize = totalSize,
                isRunning = isRunning,
                logTruncated = truncatedOnDisk,
                droppedBytes = droppedBytes,
                maxLogBytes = maxLogBytes,
            )
        }
    }

    /** Independent bounded tail read (does not depend on or advance a model cursor). */
    fun readTail(
        ownerLogDir: File,
        taskId: String,
        maxBytes: Int = DEFAULT_READ_MAX_BYTES,
        isRunning: Boolean = false,
        knownTruncated: Boolean = false,
        droppedBytes: Long = 0L,
        maxLogBytes: Long = DEFAULT_MAX_LOG_BYTES,
    ): WorkspaceBackgroundLogChunk = readIncremental(
        ownerLogDir = ownerLogDir,
        taskId = taskId,
        offset = 0L,
        maxBytes = maxBytes,
        isRunning = isRunning,
        knownTruncated = knownTruncated,
        droppedBytes = droppedBytes,
        maxLogBytes = maxLogBytes,
    )

    internal fun decodeAlignedChunk(
        bytes: ByteArray,
        windowStart: Long,
        rawSkipped: Long,
        totalSize: Long,
        isRunning: Boolean,
        logTruncated: Boolean,
        droppedBytes: Long,
        maxLogBytes: Long,
    ): WorkspaceBackgroundLogChunk {
        if (bytes.isEmpty()) {
            return WorkspaceBackgroundLogChunk(
                text = "",
                nextOffset = windowStart,
                skippedBytes = rawSkipped,
                totalBytes = totalSize,
                logTruncated = logTruncated,
                droppedBytes = droppedBytes,
                maxLogBytes = maxLogBytes,
            )
        }

        // Skip at most 3 leading UTF-8 continuation bytes when starting mid-file.
        var startIdx = 0
        if (windowStart > 0L) {
            val maxLeadSkip = minOf(3, bytes.size)
            while (startIdx < maxLeadSkip && isUtf8ContinuationByte(bytes[startIdx])) {
                startIdx++
            }
        }

        val endIdx = if (isRunning) {
            bytes.size - trailingIncompleteUtf8Bytes(bytes, startIdx, bytes.size)
        } else {
            bytes.size
        }

        val safeEnd = endIdx.coerceAtLeast(startIdx)
        val text = if (safeEnd > startIdx) {
            String(bytes, startIdx, safeEnd - startIdx, StandardCharsets.UTF_8)
        } else {
            ""
        }
        return WorkspaceBackgroundLogChunk(
            text = text,
            nextOffset = windowStart + safeEnd.toLong(),
            skippedBytes = rawSkipped + startIdx.toLong(),
            totalBytes = totalSize,
            logTruncated = logTruncated,
            droppedBytes = droppedBytes,
            maxLogBytes = maxLogBytes,
        )
    }

    /**
     * Returns the number of trailing bytes (0..3) in `bytes[fromIndex until toIndex]` that form an
     * incomplete multi-byte UTF-8 sequence.
     */
    internal fun trailingIncompleteUtf8Bytes(bytes: ByteArray, fromIndex: Int, toIndex: Int): Int {
        val len = toIndex - fromIndex
        if (len <= 0) return 0
        var contCount = 0
        var idx = toIndex - 1
        while (idx >= fromIndex && contCount < 3 && isUtf8ContinuationByte(bytes[idx])) {
            contCount++
            idx--
        }
        if (idx < fromIndex) return 0
        val lead = bytes[idx].toInt() and 0xFF
        val expectedLength = when {
            (lead and 0x80) == 0x00 -> 1
            (lead and 0xE0) == 0xC0 -> 2
            (lead and 0xF0) == 0xE0 -> 3
            (lead and 0xF8) == 0xF0 -> 4
            else -> 1
        }
        val actualLength = contCount + 1
        return if (actualLength < expectedLength) actualLength else 0
    }

    private fun isUtf8ContinuationByte(byte: Byte): Boolean = (byte.toInt() and 0xC0) == 0x80

    private fun resolveExistingLogPathOrNull(ownerLogDir: File, taskId: String): Path? {
        validateTaskId(taskId)
        val dirPath = ownerLogDir.toPath()
        if (!Files.exists(dirPath, LinkOption.NOFOLLOW_LINKS)) return null
        val canonicalDir = resolveOwnerLogDir(ownerLogDir, createIfMissing = false)
        val file = File(canonicalDir, "$taskId.log")
        require(file.parentFile == canonicalDir) { "Log file escapes owner directory" }
        val filePath = file.toPath()
        if (!Files.exists(filePath, LinkOption.NOFOLLOW_LINKS)) return null
        require(!Files.isSymbolicLink(filePath)) { "Refusing to read symbolic link log file: $taskId" }
        val attrs = Files.readAttributes(filePath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        require(attrs.isRegularFile) { "Background log path is not a regular file: $taskId" }
        require(file.canonicalFile.parentFile == canonicalDir) { "Log file canonical path escapes owner directory" }
        return filePath
    }

    private fun openReadChannelNoFollow(path: Path): SeekableByteChannel {
        val channel = Files.newByteChannel(
            path,
            setOf<OpenOption>(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS),
        )
        val attrs = try {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (e: Throwable) {
            runCatching { channel.close() }
            throw e
        }
        if (!attrs.isRegularFile) {
            runCatching { channel.close() }
            throw IllegalArgumentException("Background log path is not a regular file")
        }
        return channel
    }

    private fun readExact(channel: SeekableByteChannel, offset: Long, count: Int): ByteArray {
        if (count <= 0) return ByteArray(0)
        channel.position(offset)
        val buffer = ByteBuffer.allocate(count)
        while (buffer.hasRemaining()) {
            val read = channel.read(buffer)
            if (read <= 0) break
        }
        val actual = buffer.position()
        return if (actual == count) buffer.array() else buffer.array().copyOf(actual)
    }

    private fun hasTruncationTrailer(
        channel: SeekableByteChannel,
        totalSize: Long,
        cachedStart: Long = -1L,
        cachedBytes: ByteArray? = null,
    ): Boolean {
        val trailer = TRUNCATION_TRAILER_BYTES
        if (totalSize < trailer.size.toLong()) return false
        val trailerStart = totalSize - trailer.size.toLong()
        if (cachedBytes != null && cachedStart >= 0L && trailerStart >= cachedStart) {
            val rel = (trailerStart - cachedStart).toInt()
            if (rel + trailer.size <= cachedBytes.size) {
                for (i in trailer.indices) {
                    if (cachedBytes[rel + i] != trailer[i]) return false
                }
                return true
            }
        }
        val tail = readExact(channel, trailerStart, trailer.size)
        return tail.contentEquals(trailer)
    }
}

internal object WorkspaceBackgroundJni {
    init {
        System.loadLibrary("workspace_pty")
    }

    /**
     * Spawns a native supervisor process that launches PRoot with stdin=/dev/null, merged stdout/stderr
     * pipe, and a process-owned O_CLOEXEC control pipe. On success returns 0 and fills [outResult]:
     * `[0]=supervisorPid, [1]=prootPid, [2]=controlWriteFd, [3]=outputReadFd`.
     * On error returns `-errno`.
     */
    @JvmStatic
    external fun createBackgroundSupervisor(
        cmd: String,
        cwd: String,
        args: Array<String>,
        envVars: Array<String>,
        outResult: IntArray,
    ): Int

    @JvmStatic
    external fun waitForSupervisor(pid: Int): Int
}

internal class ProotBackgroundCommand(
    override val taskId: String,
    override val logFile: File,
    override val logPath: String,
    private val supervisorPid: Int,
    private val prootPid: Int,
    private val controlPfd: ParcelFileDescriptor,
    private val outputPfd: ParcelFileDescriptor,
    private val logChannel: SeekableByteChannel,
    private val bindMountArg: String,
    override val maxLogBytes: Long = WorkspaceBackgroundLog.DEFAULT_MAX_LOG_BYTES,
) : WorkspaceBackgroundCommand {
    private val ownerLogDir: File = requireNotNull(logFile.parentFile) { "Log file has no owner directory" }
    private val outputMonitor = Object()
    private val exitLatch = CountDownLatch(1)
    private val controlClosed = AtomicBoolean(false)
    private val forceKillSent = AtomicBoolean(false)

    override val processIdentity: ProotProcessIdentity = ProotProcessInspector.captureIdentity(
        prootPid = prootPid,
        supervisorPid = supervisorPid,
        taskId = taskId,
        bindMountArg = bindMountArg,
    )

    @Volatile
    override var exitCode: Int? = null
        private set

    override val isAlive: Boolean
        get() = exitLatch.count > 0L

    @Volatile
    private var writtenBytes: Long = 0L

    @Volatile
    override var logTruncated: Boolean = false
        private set

    @Volatile
    override var droppedBytes: Long = 0L
        private set

    @Volatile
    private var outputDrainFinished: Boolean = false

    private val drainThread: Thread
    private val waiterThread: Thread

    init {
        require(maxLogBytes > 0L) { "maxLogBytes must be > 0: $maxLogBytes" }
        drainThread = thread(name = "bg-log-drain-$taskId", isDaemon = true) {
            drainOutputPipe()
        }
        waiterThread = thread(name = "bg-supervisor-wait-$taskId", isDaemon = true) {
            val code = WorkspaceBackgroundJni.waitForSupervisor(supervisorPid)
            closeControlPipeQuietly()
            // Wait briefly for buffered output already written before exit to flush to logFile.
            runCatching { drainThread.join(DRAIN_JOIN_AFTER_EXIT_MS) }
            synchronized(outputMonitor) {
                exitCode = code
                exitLatch.countDown()
                outputMonitor.notifyAll()
            }
        }
    }

    override fun waitFor(): Int {
        exitLatch.await()
        return exitCode ?: -1
    }

    override fun outputSize(): Long = WorkspaceBackgroundLog.fileSize(ownerLogDir, taskId)

    override fun readOutput(offset: Long, maxBytes: Int): ByteArray =
        WorkspaceBackgroundLog.readRaw(ownerLogDir, taskId, offset, maxBytes)

    override fun awaitOutputOrExit(afterOffset: Long, waitMillis: Long): Boolean {
        require(afterOffset >= 0L) { "afterOffset must be >= 0: $afterOffset" }
        val timeoutMs = waitMillis.coerceAtLeast(0L)
        synchronized(outputMonitor) {
            val truncatedAtEntry = logTruncated
            if (writtenBytes > afterOffset || exitLatch.count == 0L) return true
            if (timeoutMs == 0L) return false
            val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (true) {
                if (writtenBytes > afterOffset || exitLatch.count == 0L || (!truncatedAtEntry && logTruncated)) {
                    return true
                }
                val remainingNanos = deadlineNanos - System.nanoTime()
                if (remainingNanos <= 0L) return false
                val ms = remainingNanos / 1_000_000L
                val ns = (remainingNanos % 1_000_000L).toInt()
                outputMonitor.wait(ms, ns)
            }
        }
    }

    override fun terminate(
        graceMillis: Long,
        forceKillWaitMillis: Long,
    ): WorkspaceBackgroundTerminationResult {
        if (exitLatch.count == 0L) {
            return WorkspaceBackgroundTerminationResult(
                confirmed = true,
                exitCode = exitCode,
                graceful = !forceKillSent.get(),
                stillAlivePid = null,
            )
        }

        val effectiveGraceMs = graceMillis.coerceAtLeast(0L)
        if (effectiveGraceMs > 0L && prootPid > 0) {
            // Verify processIdentity before signalling tracees: waiterThread may have already reaped
            // supervisor and be inside drainThread.join, during which prootPid could be reused.
            when (ProotProcessInspector.verifyProcess(processIdentity)) {
                ProotIdentityMatch.MATCHED -> {
                    val tracees = ProotProcessInspector.findTracees(prootPid, processIdentity.uid)
                    val targets = tracees.nonDirectChildTracees.ifEmpty { tracees.allTracees }
                    targets.forEach { pid ->
                        ProotProcessInspector.defaultSignal(pid, ProotProcessInspector.SIGNAL_TERM)
                    }
                    if (exitLatch.await(effectiveGraceMs, TimeUnit.MILLISECONDS) && isProotConfirmedGone()) {
                        return WorkspaceBackgroundTerminationResult(
                            confirmed = true,
                            exitCode = exitCode,
                            graceful = !forceKillSent.get(),
                            stillAlivePid = null,
                        )
                    }
                }
                ProotIdentityMatch.NOT_RUNNING,
                ProotIdentityMatch.MISMATCH,
                -> {
                    // PRoot is already gone; wait for waiterThread to finish draining without signalling any reused PID.
                    val waitMs = maxOf(effectiveGraceMs, forceKillWaitMillis.coerceAtLeast(0L))
                    if (exitLatch.await(waitMs, TimeUnit.MILLISECONDS) && isProotConfirmedGone()) {
                        return WorkspaceBackgroundTerminationResult(
                            confirmed = true,
                            exitCode = exitCode,
                            graceful = !forceKillSent.get(),
                            stillAlivePid = null,
                        )
                    }
                }
                ProotIdentityMatch.UNVERIFIABLE -> {
                    // Cannot prove prootPid identity (e.g. exited before capture or /proc restricted):
                    // avoid blind tracee SIGTERM; wait briefly for natural exit before letting supervisor act.
                    if (exitLatch.await(minOf(effectiveGraceMs, DRAIN_JOIN_AFTER_EXIT_MS), TimeUnit.MILLISECONDS) &&
                        isProotConfirmedGone()
                    ) {
                        return WorkspaceBackgroundTerminationResult(
                            confirmed = true,
                            exitCode = exitCode,
                            graceful = !forceKillSent.get(),
                            stillAlivePid = null,
                        )
                    }
                }
            }
        }

        // Force kill via supervisor control pipe (zero PID-reuse risk because supervisor holds unreaped prootPid).
        forceKillSent.set(true)
        sendSupervisorForceKill()
        val effectiveForceWaitMs = forceKillWaitMillis.coerceAtLeast(0L)
        val firstWaitMs = minOf(SUPERVISOR_KILL_FAST_WAIT_MS, effectiveForceWaitMs)
        var exited = exitLatch.await(firstWaitMs, TimeUnit.MILLISECONDS)

        // Belt-and-suspenders: if supervisor did not finish promptly, verify identity before direct SIGKILL.
        if (!exited && ProotProcessInspector.verifyProcess(processIdentity) == ProotIdentityMatch.MATCHED) {
            ProotProcessInspector.defaultSignal(prootPid, ProotProcessInspector.SIGNAL_KILL)
            val remainingMs = (effectiveForceWaitMs - firstWaitMs).coerceAtLeast(0L)
            if (remainingMs > 0L) {
                exited = exitLatch.await(remainingMs, TimeUnit.MILLISECONDS)
            }
        }

        val confirmed = exited && isProotConfirmedGone()
        return WorkspaceBackgroundTerminationResult(
            confirmed = confirmed,
            exitCode = if (exited) exitCode else null,
            graceful = false,
            stillAlivePid = if (confirmed) null else prootPid,
        )
    }

    private fun isProotConfirmedGone(): Boolean = when (ProotProcessInspector.verifyProcess(processIdentity)) {
        ProotIdentityMatch.NOT_RUNNING,
        ProotIdentityMatch.MISMATCH,
        -> true
        ProotIdentityMatch.MATCHED -> false
        // If starttime was null (e.g. process exited before capture), rely on supervisor reap having completed.
        ProotIdentityMatch.UNVERIFIABLE -> exitLatch.count == 0L
    }

    private fun sendSupervisorForceKill() {
        if (!controlClosed.compareAndSet(false, true)) return
        runCatching {
            ParcelFileDescriptor.AutoCloseOutputStream(controlPfd).use { out ->
                out.write(SUPERVISOR_KILL_COMMAND)
                out.flush()
            }
        }.onFailure {
            runCatching { controlPfd.close() }
        }
    }

    private fun closeControlPipeQuietly() {
        if (!controlClosed.compareAndSet(false, true)) return
        runCatching { controlPfd.close() }
    }

    private fun drainOutputPipe() {
        val trailer = WorkspaceBackgroundLog.TRUNCATION_TRAILER_BYTES
        val appendTrailer = maxLogBytes >= WorkspaceBackgroundLog.TRUNCATION_TRAILER_MIN_CAP
        val contentCap = if (appendTrailer) maxLogBytes - trailer.size.toLong() else maxLogBytes
        var writeDisabled = false
        val buffer = ByteArray(DRAIN_BUFFER_SIZE)
        try {
            ParcelFileDescriptor.AutoCloseInputStream(outputPfd).use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue

                    var bytesAppended = 0L
                    var bytesDiscarded = 0L
                    var hitTruncation = false

                    if (!writeDisabled) {
                        val remaining = contentCap - writtenBytes
                        val rawWriteCount = minOf(read.toLong(), remaining).toInt().coerceAtLeast(0)
                        val overflow = read > rawWriteCount
                        // When truncating, avoid splitting a trailing multi-byte UTF-8 character before the trailer.
                        val safeWriteCount = if (overflow && rawWriteCount > 0) {
                            rawWriteCount - WorkspaceBackgroundLog.trailingIncompleteUtf8Bytes(buffer, 0, rawWriteCount)
                        } else {
                            rawWriteCount
                        }
                        try {
                            if (safeWriteCount > 0) {
                                writeFully(logChannel, buffer, 0, safeWriteCount)
                                bytesAppended += safeWriteCount.toLong()
                            }
                            if (overflow) {
                                writeDisabled = true
                                hitTruncation = true
                                bytesDiscarded = (read - safeWriteCount).toLong()
                                if (appendTrailer) {
                                    writeFully(logChannel, trailer, 0, trailer.size)
                                    bytesAppended += trailer.size.toLong()
                                }
                            }
                        } catch (_: IOException) {
                            // Disk full or write error: stop writing, mark truncated, keep draining pipe so guest won't hang.
                            writeDisabled = true
                            hitTruncation = true
                            bytesDiscarded = (read - bytesAppended.toInt()).coerceAtLeast(0).toLong()
                        }
                    } else {
                        bytesDiscarded = read.toLong()
                        hitTruncation = true
                    }

                    synchronized(outputMonitor) {
                        if (bytesAppended > 0L) {
                            writtenBytes += bytesAppended
                        }
                        if (bytesDiscarded > 0L) {
                            droppedBytes += bytesDiscarded
                        }
                        if (hitTruncation) {
                            logTruncated = true
                        }
                        outputMonitor.notifyAll()
                    }
                }
            }
        } catch (_: IOException) {
            // Pipe closed when PRoot exited or was killed.
        } finally {
            runCatching { logChannel.close() }
            synchronized(outputMonitor) {
                outputDrainFinished = true
                outputMonitor.notifyAll()
            }
        }
    }

    private fun writeFully(channel: SeekableByteChannel, bytes: ByteArray, offset: Int, length: Int) {
        val buf = ByteBuffer.wrap(bytes, offset, length)
        while (buf.hasRemaining()) {
            channel.write(buf)
        }
    }

    private companion object {
        const val DRAIN_BUFFER_SIZE = 8 * 1024
        const val DRAIN_JOIN_AFTER_EXIT_MS = 1_000L
        const val SUPERVISOR_KILL_FAST_WAIT_MS = 500L
        const val SUPERVISOR_KILL_COMMAND = 'K'.code
    }
}

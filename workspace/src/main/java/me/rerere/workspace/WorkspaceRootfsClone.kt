package me.rerere.workspace

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level
import java.util.logging.Logger

class RootfsCloneException(
    message: String,
    val relativePath: String? = null,
    val sourcePermissionsUnclean: Boolean = false,
    cause: Throwable? = null,
) : IOException(message, cause)

enum class PrivateLinuxConflictReason {
    NON_EMPTY_DIR,
    UNREADABLE_DIR,
    SYMLINK,
    NOT_DIRECTORY,
}

class OrphanIsolatedDirConflictException(
    message: String,
    val reason: PrivateLinuxConflictReason,
) : IllegalStateException(message)

sealed class PrivateLinuxProbeResult {
    data object Absent : PrivateLinuxProbeResult()
    data class EmptyDir(val identity: NodeIdentity, val mode: Int) : PrivateLinuxProbeResult()
    data class Conflict(
        val reason: PrivateLinuxConflictReason,
        val identity: NodeIdentity,
        val mode: Int,
        val sizeBytes: Long,
    ) : PrivateLinuxProbeResult()

    data class IoError(val message: String, val cause: Throwable? = null) : PrivateLinuxProbeResult()
}

data class ClonedStagingResult(
    val dir: File,
    val name: String,
    val identity: NodeIdentity,
)

data class ClonePermissionRecoveryReport(
    val hadPendingRecords: Boolean,
    val restoredCount: Int,
    val quarantineShared: Boolean,
    val diagnostics: List<String>,
)

@Serializable
internal data class ClonePermissionRecord(
    val version: Int = 1,
    val rootDev: Long,
    val rootIno: Long,
    val segmentsBase64: List<String>,
    val nodeDev: Long,
    val nodeIno: Long,
    val nodeType: String,
    val origMode: Int,
    val tempMode: Int,
    val ancestors: List<RestrictedAncestorHint> = emptyList(),
)

@Serializable
internal data class RestrictedAncestorHint(
    val depth: Int,
    val dev: Long,
    val ino: Long,
    val origMode: Int,
    val tempMode: Int,
)

internal object CloneJournalCodec {
    const val JOURNAL_DIR_NAME = ".clone-permissions"
    const val NODE_TYPE_DIR = "dir"
    const val NODE_TYPE_FILE = "file"

    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encodeSegment(segment: RawSegment): String =
        Base64.getEncoder().encodeToString(segment.bytes)

    fun decodeSegment(encoded: String): RawSegment =
        RawSegment(Base64.getDecoder().decode(encoded))

    fun randomHex(len: Int): String =
        UUID.randomUUID().toString().replace("-", "").take(len)
}

/**
 * Cold-start recovery for temporary source-permission widenings persisted by [RootfsCloneEngine]
 * under `filesDir/workspace_runtimes/.clone-permissions/`.
 *
 * Must run in Application.onCreate after backup restore and BEFORE Koin / any shared PRoot session.
 * Fast-paths via a single no-follow existence check without loading JNI or enumerating rootfs.
 */
object WorkspaceRootfsCloneRecovery {
    private val logger: Logger = Logger.getLogger("me.rerere.workspace.RootfsCloneRecovery")
    internal val activeCloneCount = AtomicInteger(0)

    @Volatile
    var lastStartupQuarantineShared: Boolean = false
        private set

    @Volatile
    var lastStartupDiagnostics: List<String> = emptyList()
        private set

    enum class ClonePermissionProbe {
        ABSENT,
        PRESENT,
        INVALID_OR_ERROR,
    }

    /**
     * Constant-time O(1) NOFOLLOW probe for `filesDir/workspace_runtimes/.clone-permissions`.
     * Allows Application.onCreate to fast-path with zero `runBlocking` when absent.
     */
    fun probePending(filesRoot: File): ClonePermissionProbe {
        if (activeCloneCount.get() > 0) return ClonePermissionProbe.ABSENT
        val runtimeBaseDir = File(filesRoot, "workspace_runtimes")
        try {
            val rtAttrs = Files.readAttributes(
                runtimeBaseDir.toPath(),
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
            if (rtAttrs.isSymbolicLink || !rtAttrs.isDirectory) {
                return ClonePermissionProbe.INVALID_OR_ERROR
            }
        } catch (_: NoSuchFileException) {
            return ClonePermissionProbe.ABSENT
        } catch (_: Throwable) {
            return ClonePermissionProbe.INVALID_OR_ERROR
        }
        val journalDir = File(runtimeBaseDir, CloneJournalCodec.JOURNAL_DIR_NAME)
        return try {
            val attrs = Files.readAttributes(
                journalDir.toPath(),
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
            if (attrs.isDirectory && !attrs.isSymbolicLink) {
                ClonePermissionProbe.PRESENT
            } else {
                ClonePermissionProbe.INVALID_OR_ERROR
            }
        } catch (_: NoSuchFileException) {
            ClonePermissionProbe.ABSENT
        } catch (_: Throwable) {
            ClonePermissionProbe.INVALID_OR_ERROR
        }
    }

    fun resetStartupDiagnosticsForFastPath() {
        lastStartupQuarantineShared = false
        lastStartupDiagnostics = emptyList()
    }

    fun markStartupRecoveryError(cause: Throwable) {
        val diag = "Startup clone permission recovery failed: ${cause.message ?: cause::class.java.simpleName}"
        logger.log(Level.WARNING, diag, cause)
        lastStartupQuarantineShared = true
        lastStartupDiagnostics = listOf(diag)
    }

    fun recoverIfNeeded(filesRoot: File): ClonePermissionRecoveryReport {
        if (activeCloneCount.get() > 0) {
            return ClonePermissionRecoveryReport(false, 0, false, emptyList())
        }
        when (probePending(filesRoot)) {
            ClonePermissionProbe.ABSENT -> {
                resetStartupDiagnosticsForFastPath()
                return ClonePermissionRecoveryReport(false, 0, false, emptyList())
            }
            ClonePermissionProbe.INVALID_OR_ERROR -> {
                val diag = "Clone permission journal path is invalid or unreadable; quarantining shared runtime"
                logger.warning(diag)
                lastStartupQuarantineShared = true
                lastStartupDiagnostics = listOf(diag)
                return ClonePermissionRecoveryReport(true, 0, true, listOf(diag))
            }
            ClonePermissionProbe.PRESENT -> Unit
        }
        val runtimeBaseDir = File(filesRoot, "workspace_runtimes")

        val diagnostics = ArrayList<String>()
        var restoredCount = 0
        var quarantineShared = false
        var hadRecords = false

        try {
            val ops = selectRootfsFsOps()
            val canonicalRtBase = runtimeBaseDir.canonicalFile
            val journalSeg = RawSegment.fromUtf8(CloneJournalCodec.JOURNAL_DIR_NAME)
            val sharedSeg = RawSegment.fromUtf8("shared")

            ops.openRootDir(canonicalRtBase).use { rtBaseHandle ->
                ops.openDirNoFollow(rtBaseHandle, journalSeg).use { journalHandle ->
                    val recordEntries = ArrayList<Pair<RawSegment, ClonePermissionRecord>>()
                    ops.openDirCursor(journalHandle).use { cursor ->
                        while (true) {
                            val batch = cursor.nextBatch(64)
                            if (batch.isEmpty()) break
                            for (seg in batch) {
                                val name = seg.utf8Display()
                                if (name.startsWith(".tmp.")) {
                                    runCatching { ops.unlinkAt(journalHandle, seg, removeDir = false) }
                                    continue
                                }
                                if (!name.endsWith(".json")) continue
                                hadRecords = true
                                val parsed = readRecordFile(ops, journalHandle, seg)
                                if (parsed == null) {
                                    diagnostics += "Corrupt clone permission record kept for diagnostics: $name"
                                } else {
                                    recordEntries += seg to parsed
                                }
                            }
                        }
                    }

                    if (recordEntries.isNotEmpty()) {
                        val sharedStat = ops.statAtNoFollow(rtBaseHandle, sharedSeg)
                        if (sharedStat == null || !sharedStat.isDir) {
                            diagnostics += "Shared runtime missing or replaced during startup permission recovery"
                        } else {
                            // Deepest paths first so children are restored before parent directories tighten.
                            val sorted = recordEntries.sortedByDescending { it.second.segmentsBase64.size }
                            val pendingByKey = HashMap<Triple<Int, Long, Long>, RestrictedAncestorHint>()
                            for ((_, rec) in sorted) {
                                val d = rec.segmentsBase64.size
                                pendingByKey[Triple(d, rec.nodeDev, rec.nodeIno)] = RestrictedAncestorHint(
                                    depth = d,
                                    dev = rec.nodeDev,
                                    ino = rec.nodeIno,
                                    origMode = rec.origMode,
                                    tempMode = rec.tempMode,
                                )
                                for (anc in rec.ancestors) {
                                    pendingByKey.putIfAbsent(Triple(anc.depth, anc.dev, anc.ino), anc)
                                }
                            }

                            val failedChildParentKeys = HashSet<Triple<Int, Long, Long>>()

                            for ((fileSeg, rec) in sorted) {
                                val depth = rec.segmentsBase64.size
                                val selfKey = Triple(depth, rec.nodeDev, rec.nodeIno)
                                if (selfKey in failedChildParentKeys) {
                                    // A descendant failed to restore; keep this parent record so next retry can traverse.
                                    diagnostics += "Retaining parent permission record while descendant remains unrestored (depth=$depth)"
                                    continue
                                }
                                val outcome = recoverSingleRecord(
                                    ops = ops,
                                    rtBaseHandle = rtBaseHandle,
                                    sharedSeg = sharedSeg,
                                    sharedStat = sharedStat,
                                    record = rec,
                                    pendingByKey = pendingByKey,
                                )
                                when (outcome) {
                                    is SingleRecoveryOutcome.Restored -> {
                                        runCatching {
                                            ops.unlinkAt(journalHandle, fileSeg, removeDir = false)
                                            ops.fsyncDir(journalHandle)
                                        }.onFailure {
                                            diagnostics += "Restored mode but failed to unlink journal record: ${it.message}"
                                        }
                                        restoredCount++
                                    }
                                    is SingleRecoveryOutcome.RestoreFailedNeedsRetry -> {
                                        quarantineShared = true
                                        diagnostics += outcome.reason
                                        // Keep any restricted ancestors needed to reach this node on next retry.
                                        for (anc in rec.ancestors) {
                                            failedChildParentKeys += Triple(anc.depth, anc.dev, anc.ino)
                                        }
                                    }
                                    is SingleRecoveryOutcome.SkippedDiagnostic -> {
                                        diagnostics += outcome.reason
                                    }
                                }
                            }
                        }
                    }
                }
                // Remove empty journal dir (ENOTEMPTY is ignored when records/diagnostics remain).
                runCatching { ops.unlinkAt(rtBaseHandle, journalSeg, removeDir = true) }
            }
        } catch (t: Throwable) {
            hadRecords = true
            quarantineShared = true
            val diag = "Startup clone permission recovery encountered error: ${t.message}"
            logger.log(Level.WARNING, diag, t)
            diagnostics += diag
        }

        if (diagnostics.isNotEmpty()) {
            logger.warning(
                "Startup clone permission recovery summary: restored=$restoredCount, quarantineShared=$quarantineShared, diagnostics=${diagnostics.joinToString("; ")}",
            )
        }
        lastStartupQuarantineShared = quarantineShared
        lastStartupDiagnostics = diagnostics
        return ClonePermissionRecoveryReport(
            hadPendingRecords = hadRecords,
            restoredCount = restoredCount,
            quarantineShared = quarantineShared,
            diagnostics = diagnostics,
        )
    }

    private sealed class SingleRecoveryOutcome {
        data object Restored : SingleRecoveryOutcome()
        data class RestoreFailedNeedsRetry(val reason: String) : SingleRecoveryOutcome()
        data class SkippedDiagnostic(val reason: String) : SingleRecoveryOutcome()
    }

    private fun readRecordFile(
        ops: RootfsFsOps,
        journalHandle: RootfsDirHandle,
        seg: RawSegment,
    ): ClonePermissionRecord? {
        return runCatching {
            val st = ops.statAtNoFollow(journalHandle, seg) ?: return null
            if (!st.isRegularFile || st.size <= 0L || st.size > 65536L) return null
            val bytes = ByteArray(st.size.toInt())
            var readTotal = 0
            ops.openFileReadNoFollow(journalHandle, seg).use { fh ->
                while (readTotal < bytes.size) {
                    val n = ops.read(fh, bytes, readTotal, bytes.size - readTotal)
                    if (n <= 0) break
                    readTotal += n
                }
            }
            val text = bytes.copyOf(readTotal).decodeToString()
            val rec = CloneJournalCodec.json.decodeFromString<ClonePermissionRecord>(text)
            if (rec.version != 1) return null
            if (rec.nodeType != CloneJournalCodec.NODE_TYPE_DIR && rec.nodeType != CloneJournalCodec.NODE_TYPE_FILE) {
                return null
            }
            if ((rec.origMode and PosixMode.ALL_PERMS.inv()) != 0 || (rec.tempMode and PosixMode.ALL_PERMS.inv()) != 0) {
                return null
            }
            rec
        }.getOrNull()
    }

    private fun recoverSingleRecord(
        ops: RootfsFsOps,
        rtBaseHandle: RootfsDirHandle,
        sharedSeg: RawSegment,
        sharedStat: PosixNodeStat,
        record: ClonePermissionRecord,
        pendingByKey: Map<Triple<Int, Long, Long>, RestrictedAncestorHint>,
    ): SingleRecoveryOutcome {
        if (sharedStat.dev != record.rootDev || sharedStat.ino != record.rootIno) {
            return SingleRecoveryOutcome.SkippedDiagnostic("Shared root identity changed; refusing chmod")
        }
        val segments = try {
            record.segmentsBase64.map(CloneJournalCodec::decodeSegment)
        } catch (_: Throwable) {
            return SingleRecoveryOutcome.SkippedDiagnostic("Corrupt segment encoding in permission record")
        }
        val relDisplay = if (segments.isEmpty()) "<root>" else segments.joinToString("/") { it.utf8Display() }

        // Root itself
        if (segments.isEmpty()) {
            return restoreNodeAt(ops, rtBaseHandle, sharedSeg, record, relDisplay)
        }

        // Traverse down to target parent, briefly widening only proven restricted ancestors if needed.
        val hintByDepth = HashMap<Int, RestrictedAncestorHint>()
        for (anc in record.ancestors) hintByDepth[anc.depth] = anc

        return traverseAndRestore(
            ops = ops,
            parentHandle = rtBaseHandle,
            nextSeg = sharedSeg,
            depth = 0,
            remainingSegments = segments,
            record = record,
            relDisplay = relDisplay,
            hintByDepth = hintByDepth,
            pendingByKey = pendingByKey,
        )
    }

    private fun traverseAndRestore(
        ops: RootfsFsOps,
        parentHandle: RootfsDirHandle,
        nextSeg: RawSegment,
        depth: Int,
        remainingSegments: List<RawSegment>,
        record: ClonePermissionRecord,
        relDisplay: String,
        hintByDepth: Map<Int, RestrictedAncestorHint>,
        pendingByKey: Map<Triple<Int, Long, Long>, RestrictedAncestorHint>,
    ): SingleRecoveryOutcome {
        val nextStat = ops.statAtNoFollow(parentHandle, nextSeg)
            ?: return SingleRecoveryOutcome.SkippedDiagnostic("Ancestor missing for $relDisplay")
        if (!nextStat.isDir) {
            return SingleRecoveryOutcome.SkippedDiagnostic("Ancestor replaced with non-directory for $relDisplay")
        }

        var tempWidenedOrigMode: Int? = null
        var tempWidenedTempMode: Int? = null
        var openedDir: RootfsDirHandle? = null
        try {
            openedDir = try {
                ops.openDirNoFollow(parentHandle, nextSeg)
            } catch (e: PosixIoException) {
                if (e.errno != PosixErrno.EACCES) {
                    return SingleRecoveryOutcome.SkippedDiagnostic("Cannot open ancestor for $relDisplay: errno=${e.errno}")
                }
                val proven = hintByDepth[depth]?.takeIf { it.dev == nextStat.dev && it.ino == nextStat.ino }
                    ?: pendingByKey[Triple(depth, nextStat.dev, nextStat.ino)]
                    ?: return SingleRecoveryOutcome.SkippedDiagnostic("Restricted ancestor not proven for $relDisplay")
                val orig = nextStat.mode
                val widenTo = orig or PosixMode.OWNER_RX
                ops.openPathNoFollow(parentHandle, nextSeg).use { pathHandle ->
                    val pinnedStat = ops.statNode(pathHandle)
                    if (!pinnedStat.isDir || pinnedStat.identity != nextStat.identity) {
                        return SingleRecoveryOutcome.SkippedDiagnostic("Ancestor changed before temporary traversal widen for $relDisplay")
                    }
                    if (orig != proven.origMode && orig != proven.tempMode) {
                        return SingleRecoveryOutcome.SkippedDiagnostic("Ancestor mode drifted unexpectedly for $relDisplay")
                    }
                    ops.chmodPinnedNode(pathHandle, widenTo)
                    try {
                        val dir = ops.openDirNoFollow(parentHandle, nextSeg)
                        val reopenedStat = ops.statDir(dir)
                        if (reopenedStat.identity != nextStat.identity) {
                            dir.close()
                            runCatching { ops.chmodPinnedNode(pathHandle, orig) }
                            return SingleRecoveryOutcome.SkippedDiagnostic("Ancestor identity mismatch after reopen for $relDisplay")
                        }
                        tempWidenedOrigMode = orig
                        tempWidenedTempMode = widenTo
                        dir
                    } catch (reopenErr: Throwable) {
                        runCatching { ops.chmodPinnedNode(pathHandle, orig) }
                        return SingleRecoveryOutcome.RestoreFailedNeedsRetry(
                            "Failed reopening proven ancestor for $relDisplay: ${reopenErr.message}",
                        )
                    }
                }
            }

            val dir = openedDir!!
            val verifiedStat = ops.statDir(dir)
            if (verifiedStat.identity != nextStat.identity) {
                return SingleRecoveryOutcome.SkippedDiagnostic("Ancestor identity changed for $relDisplay")
            }

            return if (remainingSegments.size == 1) {
                restoreNodeAt(ops, dir, remainingSegments[0], record, relDisplay)
            } else {
                traverseAndRestore(
                    ops = ops,
                    parentHandle = dir,
                    nextSeg = remainingSegments[0],
                    depth = depth + 1,
                    remainingSegments = remainingSegments.subList(1, remainingSegments.size),
                    record = record,
                    relDisplay = relDisplay,
                    hintByDepth = hintByDepth,
                    pendingByKey = pendingByKey,
                )
            }
        } finally {
            val dir = openedDir
            if (dir != null) {
                val orig = tempWidenedOrigMode
                val temp = tempWidenedTempMode
                if (orig != null && temp != null) {
                    runCatching {
                        val cur = ops.statDir(dir).mode
                        if (cur == temp) {
                            ops.fchmodDir(dir, orig)
                        }
                    }
                }
                runCatching { dir.close() }
            }
        }
    }

    private fun restoreNodeAt(
        ops: RootfsFsOps,
        parentHandle: RootfsDirHandle,
        name: RawSegment,
        record: ClonePermissionRecord,
        relDisplay: String,
    ): SingleRecoveryOutcome {
        return try {
            ops.openPathNoFollow(parentHandle, name).use { pathHandle ->
                val st = ops.statNode(pathHandle)
                if (st.dev != record.nodeDev || st.ino != record.nodeIno) {
                    return SingleRecoveryOutcome.SkippedDiagnostic("Node replaced ($relDisplay); refusing chmod")
                }
                if (st.isSymlink) {
                    return SingleRecoveryOutcome.SkippedDiagnostic("Node is symlink ($relDisplay); refusing chmod")
                }
                val expectedDir = record.nodeType == CloneJournalCodec.NODE_TYPE_DIR
                if ((expectedDir && !st.isDir) || (!expectedDir && !st.isRegularFile)) {
                    return SingleRecoveryOutcome.SkippedDiagnostic("Node type changed ($relDisplay); refusing chmod")
                }
                val currentMode = st.mode
                when (currentMode) {
                    record.origMode -> SingleRecoveryOutcome.Restored
                    record.tempMode -> {
                        try {
                            ops.chmodPinnedNode(pathHandle, record.origMode)
                            val readback = ops.statNode(pathHandle).mode
                            if (readback == record.origMode) {
                                SingleRecoveryOutcome.Restored
                            } else {
                                SingleRecoveryOutcome.RestoreFailedNeedsRetry(
                                    "Mode readback mismatch restoring $relDisplay (expected=${octal(record.origMode)}, actual=${octal(readback)})",
                                )
                            }
                        } catch (e: Throwable) {
                            SingleRecoveryOutcome.RestoreFailedNeedsRetry(
                                "Failed restoring source mode for $relDisplay: ${e.message}",
                            )
                        }
                    }
                    else -> SingleRecoveryOutcome.SkippedDiagnostic(
                        "Node mode is third value (${octal(currentMode)}) for $relDisplay; refusing overwrite",
                    )
                }
            }
        } catch (e: PosixIoException) {
            if (e.errno == PosixErrno.ENOENT) {
                SingleRecoveryOutcome.SkippedDiagnostic("Node vanished ($relDisplay); skipping")
            } else {
                SingleRecoveryOutcome.RestoreFailedNeedsRetry("Failed pinning $relDisplay: errno=${e.errno}")
            }
        }
    }

    private fun octal(mode: Int): String = "0" + (mode and PosixMode.ALL_PERMS).toString(8).padStart(4, '0')
}

/**
 * Single-pass DFS lossless rootfs clone engine (Section 2 of `设计-13共享克隆修复.md`).
 */
internal class RootfsCloneEngine(
    private val ops: RootfsFsOps,
) {
    private val logger: Logger = Logger.getLogger("me.rerere.workspace.RootfsCloneEngine")

    fun cloneIntoExclusiveStaging(
        runtimeBaseDir: File,
        sharedName: String,
        workspacesBaseDir: File,
        workspaceRootName: String,
        skipRelativePrefixes: Set<String>,
        checkCancelled: () -> Unit,
        onEntry: ((Int) -> Unit)?,
    ): ClonedStagingResult {
        WorkspaceRootfsCloneRecovery.activeCloneCount.incrementAndGet()
        try {
            checkCancelled()
            val creds = ops.credentials()
            val sharedSeg = RawSegment.fromUtf8(sharedName)
            val wsRootSeg = RawSegment.fromUtf8(workspaceRootName)
            val linuxSeg = RawSegment.fromUtf8("linux")
            val stagingName = "linux.staging.${CloneJournalCodec.randomHex(12)}"
            val stagingSeg = RawSegment.fromUtf8(stagingName)

            val canonicalRtBase = runtimeBaseDir.canonicalFile
            val canonicalWsBase = workspacesBaseDir.canonicalFile

            ops.openRootDir(canonicalRtBase).use { rtBaseHandle ->
                val sharedStat = ops.statAtNoFollow(rtBaseHandle, sharedSeg)
                    ?: throw RootfsCloneException("Shared rootfs directory does not exist")
                if (sharedStat.isSymlink || !sharedStat.isDir) {
                    throw RootfsCloneException("Shared rootfs path is not a real directory")
                }

                ops.openRootDir(canonicalWsBase).use { wsBaseHandle ->
                    val wsDirStat = ops.statAtNoFollow(wsBaseHandle, wsRootSeg)
                        ?: throw RootfsCloneException("Workspace directory no longer exists")
                    if (wsDirStat.isSymlink || !wsDirStat.isDir) {
                        throw RootfsCloneException("Workspace path is not a real directory")
                    }

                    ops.openDirNoFollow(wsBaseHandle, wsRootSeg).use { wsDirHandle ->
                        // Ensure target `linux` is not a symlink before doing any work.
                        val existingLinux = ops.statAtNoFollow(wsDirHandle, linuxSeg)
                        if (existingLinux != null && existingLinux.isSymlink) {
                            throw OrphanIsolatedDirConflictException(
                                "已有独立环境残留，已保留。请先备份，确认不再需要后再清理残留。",
                                PrivateLinuxConflictReason.SYMLINK,
                            )
                        }

                        checkCancelled()
                        // Exclusive staging creation: collision must never adopt or clean existing directory.
                        ops.mkdirAt(wsDirHandle, stagingSeg, PosixMode.OWNER_RWX)
                        val stagingHandle = ops.openDirNoFollow(wsDirHandle, stagingSeg)
                        val stagingIdentity = try {
                            val st = ops.statDir(stagingHandle)
                            if ((st.mode and PosixMode.OWNER_RWX) != PosixMode.OWNER_RWX) {
                                ops.fchmodDir(stagingHandle, PosixMode.OWNER_RWX)
                            }
                            st.identity
                        } catch (t: Throwable) {
                            runCatching { stagingHandle.close() }
                            throw t
                        }

                        val stagingDirFile = File(File(canonicalWsBase, workspaceRootName), stagingName)
                        val session = CloneSession(
                            ops = ops,
                            creds = creds,
                            rtBaseHandle = rtBaseHandle,
                            rootIdentity = sharedStat.identity,
                            skipRelativePrefixes = skipRelativePrefixes,
                            checkCancelled = checkCancelled,
                            onEntry = onEntry,
                        )

                        try {
                            stagingHandle.use { dstRootHandle ->
                                session.cloneRoot(
                                    rtBaseHandle = rtBaseHandle,
                                    sharedSeg = sharedSeg,
                                    sharedStat = sharedStat,
                                    dstRootHandle = dstRootHandle,
                                )
                            }
                        } catch (t: Throwable) {
                            // Ensure any created staging is cleaned up cleanly only by its recorded identity if caller doesn't get ClonedStagingResult.
                            runCatching {
                                deleteChildMatchingIdentity(ops, wsDirHandle, stagingSeg, stagingIdentity)
                            }
                            val unclean = session.sourceRestoreFailure != null ||
                                (t is RootfsCloneException && t.sourcePermissionsUnclean)
                            if (t is kotlinx.coroutines.CancellationException) {
                                if (unclean) {
                                    // Preserve cancellation while letting caller inspect unclean source state via dedicated exception?
                                    // No: Section 2.4 & 3.4: restore failure must be surfaced AND cancellation still cancels clone.
                                    // Wrap only if we need sourcePermissionsUnclean propagated: attach suppressed!
                                    session.sourceRestoreFailure?.let { t.addSuppressed(it) }
                                }
                                throw t
                            }
                            if (t is RootfsCloneException) {
                                if (unclean && !t.sourcePermissionsUnclean) {
                                    throw RootfsCloneException(
                                        message = "${t.message}; 源权限未完全恢复",
                                        relativePath = t.relativePath,
                                        sourcePermissionsUnclean = true,
                                        cause = t,
                                    ).also { wrapped ->
                                        session.sourceRestoreFailure?.let { if (it !== t) wrapped.addSuppressed(it) }
                                    }
                                }
                                throw t
                            }
                            throw RootfsCloneException(
                                message = if (unclean) "克隆失败且源权限未完全恢复: ${t.message}" else "克隆失败: ${t.message}",
                                sourcePermissionsUnclean = unclean,
                                cause = t,
                            ).also { wrapped ->
                                session.sourceRestoreFailure?.let { if (it !== t) wrapped.addSuppressed(it) }
                            }
                        }

                        return ClonedStagingResult(
                            dir = stagingDirFile,
                            name = stagingName,
                            identity = stagingIdentity,
                        )
                    }
                }
            }
        } finally {
            WorkspaceRootfsCloneRecovery.activeCloneCount.decrementAndGet()
        }
    }

    private class CloneSession(
        private val ops: RootfsFsOps,
        private val creds: ProcessCredentials,
        private val rtBaseHandle: RootfsDirHandle,
        private val rootIdentity: NodeIdentity,
        private val skipRelativePrefixes: Set<String>,
        private val checkCancelled: () -> Unit,
        private val onEntry: ((Int) -> Unit)?,
    ) {
        private val logger: Logger = Logger.getLogger("me.rerere.workspace.RootfsCloneEngine")
        private val journalSeg = RawSegment.fromUtf8(CloneJournalCodec.JOURNAL_DIR_NAME)
        private val completeMarkerSeg = RawSegment.fromUtf8(WorkspaceRuntimeTxn.COMPLETE_MARKER)
        private val copyBuf = ByteArray(65536)

        private var journalDirHandle: RootfsDirHandle? = null
        private var journalSeq = 0
        private val currentSegments = ArrayList<RawSegment>()
        private val widenedAncestors = ArrayList<RestrictedAncestorHint>()

        private var copiedCount = 0
        private var varSeenAsDir = false
        private var varIsSymlink = false
        private var rootExistsInDst = false

        var primaryFailure: Throwable? = null
        var sourceRestoreFailure: Throwable? = null

        private fun recordPrimary(t: Throwable) {
            if (primaryFailure == null) primaryFailure = t
            else if (primaryFailure !== t) primaryFailure!!.addSuppressed(t)
        }

        private fun recordRestoreFailure(t: Throwable) {
            if (sourceRestoreFailure == null) sourceRestoreFailure = t
            else if (sourceRestoreFailure !== t) sourceRestoreFailure!!.addSuppressed(t)
            recordPrimary(t)
        }

        private fun ensureJournalDir(): RootfsDirHandle {
            journalDirHandle?.let { return it }
            val existing = ops.statAtNoFollow(rtBaseHandle, journalSeg)
            if (existing == null) {
                ops.mkdirAt(rtBaseHandle, journalSeg, PosixMode.OWNER_RWX)
            } else if (!existing.isDir) {
                throw RootfsCloneException("Permission journal path is not a directory")
            }
            val handle = ops.openDirNoFollow(rtBaseHandle, journalSeg)
            val st = ops.statDir(handle)
            if ((st.mode and PosixMode.OWNER_RWX) != PosixMode.OWNER_RWX) {
                ops.fchmodDir(handle, PosixMode.OWNER_RWX)
            }
            journalDirHandle = handle
            return handle
        }

        private fun writeJournalRecord(
            nodeStat: PosixNodeStat,
            nodeType: String,
            origMode: Int,
            tempMode: Int,
        ): RawSegment {
            val jDir = ensureJournalDir()
            val depth = currentSegments.size
            val seq = ++journalSeq
            val record = ClonePermissionRecord(
                version = 1,
                rootDev = rootIdentity.dev,
                rootIno = rootIdentity.ino,
                segmentsBase64 = currentSegments.map(CloneJournalCodec::encodeSegment),
                nodeDev = nodeStat.dev,
                nodeIno = nodeStat.ino,
                nodeType = nodeType,
                origMode = origMode,
                tempMode = tempMode,
                ancestors = ArrayList(widenedAncestors),
            )
            val payload = CloneJournalCodec.json.encodeToString(record).toByteArray(Charsets.UTF_8)
            val tmpSeg = RawSegment.fromUtf8(".tmp.${CloneJournalCodec.randomHex(12)}")
            val finalSeg = RawSegment.fromUtf8("rec-$depth-$seq-${CloneJournalCodec.randomHex(8)}.json")
            try {
                ops.createFileExclusive(jDir, tmpSeg).use { fh ->
                    writeAll(fh, payload, checkCancel = false)
                    ops.fsync(fh)
                }
                ops.renameAt(jDir, tmpSeg, jDir, finalSeg)
                ops.fsyncDir(jDir)
                return finalSeg
            } catch (t: Throwable) {
                runCatching { ops.unlinkAt(jDir, tmpSeg, removeDir = false) }
                throw RootfsCloneException(
                    "无法落盘源权限恢复记录，已中止改权: ${t.message}",
                    relativePath = currentRelDisplay(),
                    cause = t,
                )
            }
        }

        private fun deleteJournalRecord(recordSeg: RawSegment) {
            val jDir = journalDirHandle ?: return
            ops.unlinkAt(jDir, recordSeg, removeDir = false)
            ops.fsyncDir(jDir)
        }

        private fun closeAndCleanupJournal() {
            val jDir = journalDirHandle
            journalDirHandle = null
            if (jDir != null) {
                runCatching { jDir.close() }
            }
            if (sourceRestoreFailure == null) {
                runCatching { ops.unlinkAt(rtBaseHandle, journalSeg, removeDir = true) }
            }
        }

        private fun currentRelDisplay(): String =
            if (currentSegments.isEmpty()) "<root>" else currentSegments.joinToString("/") { it.utf8Display() }

        private fun isExcluded(rel: String): Boolean {
            if (rel.isEmpty()) return false
            return skipRelativePrefixes.any { prefix ->
                rel == prefix || rel.startsWith("$prefix/")
            }
        }

        private fun ensureCanSafelyWiden(stat: PosixNodeStat, rel: String) {
            if (stat.uid != creds.euid) {
                throw RootfsCloneException(
                    "无法临时补权（非当前应用属主）: $rel",
                    relativePath = rel,
                )
            }
            if ((stat.mode and PosixMode.S_ISGID) != 0 && !creds.ownsGroup(stat.gid)) {
                throw RootfsCloneException(
                    "无法无损临时补权（带 SGID 位且非当前组，chmod 会永久清除 SGID）: $rel",
                    relativePath = rel,
                )
            }
        }

        fun cloneRoot(
            rtBaseHandle: RootfsDirHandle,
            sharedSeg: RawSegment,
            sharedStat: PosixNodeStat,
            dstRootHandle: RootfsDirHandle,
        ) {
            try {
                cloneDirectory(
                    srcParent = rtBaseHandle,
                    srcName = sharedSeg,
                    srcStat = sharedStat,
                    dstDir = dstRootHandle,
                    relPrefix = "",
                    depth = 0,
                )
            } finally {
                closeAndCleanupJournal()
            }

            primaryFailure?.let { throw it }
            checkCancelled()

            // All source permissions (including root) are now restored and verified!
            // Finalize recreated temp dirs, missing /root, exclusive COMPLETE_MARKER, and tighten dst root mode.
            if ("tmp" in skipRelativePrefixes) {
                ensureRecreatedStickyTempDir(dstRootHandle, RawSegment.fromUtf8("tmp"), "tmp")
            }
            if ("var/tmp" in skipRelativePrefixes && !varSeenAsDir && !varIsSymlink) {
                val varSeg = RawSegment.fromUtf8("var")
                val existingVar = ops.statAtNoFollow(dstRootHandle, varSeg)
                if (existingVar == null) {
                    ops.mkdirAt(dstRootHandle, varSeg, PosixMode.MODE_0755)
                    ops.openDirNoFollow(dstRootHandle, varSeg).use { varHandle ->
                        ensureRecreatedStickyTempDir(varHandle, RawSegment.fromUtf8("tmp"), "var/tmp")
                        applyExactDestModeDir(varHandle, PosixMode.MODE_0755, "var")
                    }
                } else if (existingVar.isDir) {
                    ops.openDirNoFollow(dstRootHandle, varSeg).use { varHandle ->
                        ensureRecreatedStickyTempDir(varHandle, RawSegment.fromUtf8("tmp"), "var/tmp")
                    }
                }
            }
            if (!rootExistsInDst) {
                val rootSeg = RawSegment.fromUtf8("root")
                if (ops.statAtNoFollow(dstRootHandle, rootSeg) == null) {
                    ops.mkdirAt(dstRootHandle, rootSeg, PosixMode.OWNER_RWX)
                    ops.openDirNoFollow(dstRootHandle, rootSeg).use { rootDirHandle ->
                        applyExactDestModeDir(rootDirHandle, PosixMode.OWNER_RWX, "root")
                    }
                }
            }

            checkCancelled()
            writeExclusiveCompleteMarker(dstRootHandle)
            applyExactDestModeDir(dstRootHandle, sharedStat.mode, "<root>")
        }

        private fun cloneDirectory(
            srcParent: RootfsDirHandle,
            srcName: RawSegment,
            srcStat: PosixNodeStat,
            dstDir: RootfsDirHandle,
            relPrefix: String,
            depth: Int,
        ) {
            checkCancelled()
            val relDisplay = relPrefix.ifEmpty { "<root>" }
            val origMode = srcStat.mode
            val needWiden = (origMode and PosixMode.OWNER_RX) != PosixMode.OWNER_RX
            val tempMode = origMode or PosixMode.OWNER_RX

            var journalRecordSeg: RawSegment? = null
            var widened = false
            var srcDirHandle: RootfsDirHandle? = null
            var addedAncestorHint = false

            try {
                srcDirHandle = if (!needWiden) {
                    val opened = try {
                        ops.openDirNoFollow(srcParent, srcName)
                    } catch (e: PosixIoException) {
                        if (e.errno == PosixErrno.EACCES && srcStat.uid == creds.euid) {
                            openWidenedDir(srcParent, srcName, srcStat, origMode, tempMode, relDisplay) { rec ->
                                journalRecordSeg = rec
                                widened = true
                            }
                        } else {
                            throw RootfsCloneException("无法打开目录 $relDisplay: errno=${e.errno}", relDisplay, cause = e)
                        }
                    }
                    val openedStat = ops.statDir(opened)
                    if (openedStat.identity != srcStat.identity || !openedStat.isDir) {
                        opened.close()
                        throw RootfsCloneException("目录身份在打开时变化: $relDisplay", relDisplay)
                    }
                    opened
                } else {
                    openWidenedDir(srcParent, srcName, srcStat, origMode, tempMode, relDisplay) { rec ->
                        journalRecordSeg = rec
                        widened = true
                    }
                }

                if (widened) {
                    widenedAncestors.add(
                        RestrictedAncestorHint(
                            depth = depth,
                            dev = srcStat.dev,
                            ino = srcStat.ino,
                            origMode = origMode,
                            tempMode = tempMode,
                        ),
                    )
                    addedAncestorHint = true
                }

                val dir = srcDirHandle!!
                ops.openDirCursor(dir).use { cursor ->
                    while (true) {
                        checkCancelled()
                        val batch = cursor.nextBatch(64)
                        if (batch.isEmpty()) break
                        for (childSeg in batch) {
                            checkCancelled()
                            val childNameUtf8 = childSeg.utf8Display()
                            val childRel = if (relPrefix.isEmpty()) childNameUtf8 else "$relPrefix/$childNameUtf8"
                            if (isExcluded(childRel)) continue

                            val childStat = ops.statAtNoFollow(dir, childSeg)
                                ?: throw RootfsCloneException("复制期间条目意外消失: $childRel", childRel)

                            // Root-level COMPLETE_MARKER handling: skip old regular file, reject non-regular types.
                            if (depth == 0 && childSeg == completeMarkerSeg) {
                                if (childStat.isRegularFile) {
                                    continue
                                } else {
                                    throw RootfsCloneException(
                                        "根层完成标记类型异常，拒绝继续: $childRel",
                                        childRel,
                                    )
                                }
                            }

                            when {
                                childStat.isSymlink -> {
                                    val linkTarget = ops.readLinkAt(dir, childSeg)
                                    ops.symlinkAt(linkTarget, dstDir, childSeg)
                                    if (depth == 0) {
                                        if (childSeg.matchesAscii("var")) varIsSymlink = true
                                        if (childSeg.matchesAscii("root")) rootExistsInDst = true
                                    }
                                }
                                childStat.isDir -> {
                                    ops.mkdirAt(dstDir, childSeg, PosixMode.OWNER_RWX)
                                    ops.openDirNoFollow(dstDir, childSeg).use { dstChildHandle ->
                                        val dstChildSt = ops.statDir(dstChildHandle)
                                        if ((dstChildSt.mode and PosixMode.OWNER_RWX) != PosixMode.OWNER_RWX) {
                                            ops.fchmodDir(dstChildHandle, PosixMode.OWNER_RWX)
                                        }
                                        currentSegments.add(childSeg)
                                        try {
                                            cloneDirectory(
                                                srcParent = dir,
                                                srcName = childSeg,
                                                srcStat = childStat,
                                                dstDir = dstChildHandle,
                                                relPrefix = childRel,
                                                depth = depth + 1,
                                            )
                                        } finally {
                                            currentSegments.removeAt(currentSegments.size - 1)
                                        }
                                        if (depth == 0 && childSeg.matchesAscii("var")) {
                                            varSeenAsDir = true
                                            if ("var/tmp" in skipRelativePrefixes) {
                                                ensureRecreatedStickyTempDir(
                                                    dstChildHandle,
                                                    RawSegment.fromUtf8("tmp"),
                                                    "var/tmp",
                                                )
                                            }
                                        }
                                        if (depth == 0 && childSeg.matchesAscii("root")) {
                                            rootExistsInDst = true
                                        }
                                        applyExactDestModeDir(dstChildHandle, childStat.mode, childRel)
                                    }
                                }
                                childStat.isRegularFile -> {
                                    currentSegments.add(childSeg)
                                    try {
                                        copyRegularFile(
                                            srcParent = dir,
                                            srcName = childSeg,
                                            srcStat = childStat,
                                            dstParent = dstDir,
                                            relDisplay = childRel,
                                        )
                                    } finally {
                                        currentSegments.removeAt(currentSegments.size - 1)
                                    }
                                }
                                else -> {
                                    // Skip FIFOs, sockets, and device nodes per existing clone contract.
                                }
                            }

                            copiedCount++
                            if (onEntry != null && copiedCount % 200 == 0) {
                                onEntry.invoke(copiedCount)
                                checkCancelled()
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                recordPrimary(t)
                throw t
            } finally {
                if (addedAncestorHint && widenedAncestors.isNotEmpty()) {
                    widenedAncestors.removeAt(widenedAncestors.size - 1)
                }
                val dir = srcDirHandle
                if (dir != null) {
                    try {
                        // Re-verify parent entry still points to our exact source inode (detect symlink swap!).
                        val parentCheck = runCatching { ops.statAtNoFollow(srcParent, srcName) }.getOrNull()
                        if (parentCheck == null || parentCheck.identity != srcStat.identity || !parentCheck.isDir) {
                            recordPrimary(
                                RootfsCloneException("源目录在退出核验时被替换或消失，已中止发布: $relDisplay", relDisplay),
                            )
                        }
                        if (widened) {
                            restoreDirModeAndUnlinkJournal(
                                dir = dir,
                                origMode = origMode,
                                tempMode = tempMode,
                                journalRecordSeg = journalRecordSeg,
                                relDisplay = relDisplay,
                            )
                        }
                    } finally {
                        runCatching { dir.close() }
                    }
                }
            }
        }

        private fun openWidenedDir(
            srcParent: RootfsDirHandle,
            srcName: RawSegment,
            srcStat: PosixNodeStat,
            origMode: Int,
            tempMode: Int,
            relDisplay: String,
            onWidened: (RawSegment) -> Unit,
        ): RootfsDirHandle {
            ensureCanSafelyWiden(srcStat, relDisplay)
            val pathHandle = ops.openPathNoFollow(srcParent, srcName)
            var recSeg: RawSegment? = null
            var chmodApplied = false
            try {
                val pinnedStat = ops.statNode(pathHandle)
                if (pinnedStat.identity != srcStat.identity || !pinnedStat.isDir) {
                    throw RootfsCloneException("目录身份在补权前变化: $relDisplay", relDisplay)
                }
                val writtenRec = writeJournalRecord(pinnedStat, CloneJournalCodec.NODE_TYPE_DIR, origMode, tempMode)
                recSeg = writtenRec
                ops.chmodPinnedNode(pathHandle, tempMode)
                chmodApplied = true
                val afterWiden = ops.statNode(pathHandle).mode
                if ((afterWiden and PosixMode.OWNER_RX) != PosixMode.OWNER_RX) {
                    throw RootfsCloneException("临时补权未生效: $relDisplay", relDisplay)
                }
                val dirHandle = ops.openDirNoFollow(srcParent, srcName)
                val dirStat = try {
                    ops.statDir(dirHandle)
                } catch (t: Throwable) {
                    runCatching { dirHandle.close() }
                    throw t
                }
                if (dirStat.identity != srcStat.identity || !dirStat.isDir) {
                    runCatching { dirHandle.close() }
                    throw RootfsCloneException("目录身份在重开后变化: $relDisplay", relDisplay)
                }
                onWidened(writtenRec)
                return dirHandle
            } catch (t: Throwable) {
                if (chmodApplied) {
                    restoreNodeHandleAndUnlinkJournal(pathHandle, origMode, tempMode, recSeg, relDisplay, isPathOnly = true)
                } else if (recSeg != null) {
                    runCatching { deleteJournalRecord(recSeg) }
                }
                throw t
            } finally {
                runCatching { pathHandle.close() }
            }
        }

        private fun copyRegularFile(
            srcParent: RootfsDirHandle,
            srcName: RawSegment,
            srcStat: PosixNodeStat,
            dstParent: RootfsDirHandle,
            relDisplay: String,
        ) {
            val origMode = srcStat.mode
            val needWiden = (origMode and PosixMode.OWNER_R) != PosixMode.OWNER_R
            val tempMode = origMode or PosixMode.OWNER_R

            var readHandle: RootfsNodeHandle? = null
            var recSeg: RawSegment? = null
            var widened = false
            try {
                readHandle = if (!needWiden) {
                    val opened = try {
                        ops.openFileReadNoFollow(srcParent, srcName)
                    } catch (e: PosixIoException) {
                        if (e.errno == PosixErrno.EACCES && srcStat.uid == creds.euid) {
                            openWidenedFile(srcParent, srcName, srcStat, origMode, tempMode, relDisplay) { rec ->
                                recSeg = rec
                                widened = true
                            }
                        } else {
                            throw RootfsCloneException("无法打开文件 $relDisplay: errno=${e.errno}", relDisplay, cause = e)
                        }
                    }
                    val openedStat = ops.statNode(opened)
                    if (openedStat.identity != srcStat.identity || !openedStat.isRegularFile) {
                        opened.close()
                        throw RootfsCloneException("文件身份或类型在打开时变化: $relDisplay", relDisplay)
                    }
                    opened
                } else {
                    openWidenedFile(srcParent, srcName, srcStat, origMode, tempMode, relDisplay) { rec ->
                        recSeg = rec
                        widened = true
                    }
                }

                // Immediately restore source file mode BEFORE streaming bytes!
                if (widened) {
                    val parentCheck = runCatching { ops.statAtNoFollow(srcParent, srcName) }.getOrNull()
                    val swapped = parentCheck == null || parentCheck.identity != srcStat.identity || !parentCheck.isRegularFile
                    restoreNodeHandleAndUnlinkJournal(readHandle!!, origMode, tempMode, recSeg, relDisplay)
                    widened = false
                    if (swapped) {
                        throw RootfsCloneException("源文件在复制前被替换或消失: $relDisplay", relDisplay)
                    }
                    sourceRestoreFailure?.let { throw it }
                }

                ops.createFileExclusive(dstParent, srcName).use { dstHandle ->
                    while (true) {
                        checkCancelled()
                        val n = ops.read(readHandle!!, copyBuf, 0, copyBuf.size)
                        if (n == 0) break
                        var off = 0
                        while (off < n) {
                            checkCancelled()
                            val written = ops.write(dstHandle, copyBuf, off, n - off)
                            if (written <= 0) {
                                throw RootfsCloneException("写入目标文件返回 0 字节: $relDisplay", relDisplay)
                            }
                            off += written
                        }
                    }
                    applyExactDestModeNode(dstHandle, origMode, relDisplay)
                }
            } finally {
                val fh = readHandle
                if (fh != null) {
                    if (widened) {
                        restoreNodeHandleAndUnlinkJournal(fh, origMode, tempMode, recSeg, relDisplay)
                    }
                    runCatching { fh.close() }
                }
            }
        }

        private fun openWidenedFile(
            srcParent: RootfsDirHandle,
            srcName: RawSegment,
            srcStat: PosixNodeStat,
            origMode: Int,
            tempMode: Int,
            relDisplay: String,
            onWidened: (RawSegment) -> Unit,
        ): RootfsNodeHandle {
            ensureCanSafelyWiden(srcStat, relDisplay)
            val pathHandle = ops.openPathNoFollow(srcParent, srcName)
            var recSeg: RawSegment? = null
            var chmodApplied = false
            try {
                val pinnedStat = ops.statNode(pathHandle)
                if (pinnedStat.identity != srcStat.identity || !pinnedStat.isRegularFile) {
                    throw RootfsCloneException("文件身份在补权前变化: $relDisplay", relDisplay)
                }
                val writtenRec = writeJournalRecord(pinnedStat, CloneJournalCodec.NODE_TYPE_FILE, origMode, tempMode)
                recSeg = writtenRec
                ops.chmodPinnedNode(pathHandle, tempMode)
                chmodApplied = true
                val afterWiden = ops.statNode(pathHandle).mode
                if ((afterWiden and PosixMode.OWNER_R) != PosixMode.OWNER_R) {
                    throw RootfsCloneException("文件临时补权未生效: $relDisplay", relDisplay)
                }
                val fileHandle = ops.openFileReadNoFollow(srcParent, srcName)
                val openedStat = try {
                    ops.statNode(fileHandle)
                } catch (t: Throwable) {
                    runCatching { fileHandle.close() }
                    throw t
                }
                if (openedStat.identity != srcStat.identity || !openedStat.isRegularFile) {
                    runCatching { fileHandle.close() }
                    throw RootfsCloneException("文件身份在重开后变化: $relDisplay", relDisplay)
                }
                onWidened(writtenRec)
                return fileHandle
            } catch (t: Throwable) {
                if (chmodApplied) {
                    restoreNodeHandleAndUnlinkJournal(pathHandle, origMode, tempMode, recSeg, relDisplay, isPathOnly = true)
                } else if (recSeg != null) {
                    runCatching { deleteJournalRecord(recSeg) }
                }
                throw t
            } finally {
                runCatching { pathHandle.close() }
            }
        }

        private fun restoreDirModeAndUnlinkJournal(
            dir: RootfsDirHandle,
            origMode: Int,
            tempMode: Int,
            journalRecordSeg: RawSegment?,
            relDisplay: String,
        ) {
            try {
                val curMode = ops.statDir(dir).mode
                when (curMode) {
                    origMode -> {
                        journalRecordSeg?.let { runCatching { deleteJournalRecord(it) } }
                    }
                    tempMode -> {
                        ops.fchmodDir(dir, origMode)
                        val readback = ops.statDir(dir).mode
                        if (readback == origMode) {
                            journalRecordSeg?.let { runCatching { deleteJournalRecord(it) } }
                        } else {
                            recordRestoreFailure(
                                RootfsCloneException(
                                    "源目录权限未恢复 ($relDisplay: 期望 ${octal(origMode)}, 实读 ${octal(readback)})",
                                    relativePath = relDisplay,
                                    sourcePermissionsUnclean = true,
                                ),
                            )
                        }
                    }
                    else -> {
                        recordRestoreFailure(
                            RootfsCloneException(
                                "源目录权限被外部修改为第三方值 ${octal(curMode)}，拒绝强盖 ($relDisplay)",
                                relativePath = relDisplay,
                                sourcePermissionsUnclean = true,
                            ),
                        )
                    }
                }
            } catch (t: Throwable) {
                recordRestoreFailure(
                    RootfsCloneException(
                        "源目录权限未恢复 ($relDisplay): ${t.message}",
                        relativePath = relDisplay,
                        sourcePermissionsUnclean = true,
                        cause = t,
                    ),
                )
            }
        }

        private fun restoreNodeHandleAndUnlinkJournal(
            handle: RootfsNodeHandle,
            origMode: Int,
            tempMode: Int,
            journalRecordSeg: RawSegment?,
            relDisplay: String,
            isPathOnly: Boolean = false,
        ) {
            try {
                val curMode = ops.statNode(handle).mode
                when (curMode) {
                    origMode -> {
                        journalRecordSeg?.let { runCatching { deleteJournalRecord(it) } }
                    }
                    tempMode -> {
                        if (isPathOnly) {
                            ops.chmodPinnedNode(handle, origMode)
                        } else {
                            try {
                                ops.fchmod(handle, origMode)
                            } catch (e: PosixIoException) {
                                if (e.errno == PosixErrno.EBADF || e.errno == PosixErrno.EINVAL) {
                                    ops.chmodPinnedNode(handle, origMode)
                                } else {
                                    throw e
                                }
                            }
                        }
                        val readback = ops.statNode(handle).mode
                        if (readback == origMode) {
                            journalRecordSeg?.let { runCatching { deleteJournalRecord(it) } }
                        } else {
                            recordRestoreFailure(
                                RootfsCloneException(
                                    "源节点权限未恢复 ($relDisplay: 期望 ${octal(origMode)}, 实读 ${octal(readback)})",
                                    relativePath = relDisplay,
                                    sourcePermissionsUnclean = true,
                                ),
                            )
                        }
                    }
                    else -> {
                        recordRestoreFailure(
                            RootfsCloneException(
                                "源节点权限被外部修改为第三方值 ${octal(curMode)}，拒绝强盖 ($relDisplay)",
                                relativePath = relDisplay,
                                sourcePermissionsUnclean = true,
                            ),
                        )
                    }
                }
            } catch (t: Throwable) {
                recordRestoreFailure(
                    RootfsCloneException(
                        "源节点权限未恢复 ($relDisplay): ${t.message}",
                        relativePath = relDisplay,
                        sourcePermissionsUnclean = true,
                        cause = t,
                    ),
                )
            }
        }

        private fun applyExactDestModeDir(handle: RootfsDirHandle, origMode: Int, relDisplay: String) {
            ops.fchmodDir(handle, origMode)
            val actualStat = ops.statDir(handle)
            verifyDestMode(origMode, actualStat, relDisplay)
        }

        private fun applyExactDestModeNode(handle: RootfsNodeHandle, origMode: Int, relDisplay: String) {
            ops.fchmod(handle, origMode)
            val actualStat = ops.statNode(handle)
            verifyDestMode(origMode, actualStat, relDisplay)
        }

        private fun verifyDestMode(origMode: Int, actualStat: PosixNodeStat, relDisplay: String) {
            val expected = origMode and PosixMode.ALL_PERMS
            val actual = actualStat.mode
            if (actual == expected) return
            // Only permitted discrepancy (Section 2.5): SGID requested, kernel cleared ONLY 02000 due to non-member group.
            val sgidRequested = (expected and PosixMode.S_ISGID) != 0
            val onlySgidCleared = actual == (expected and PosixMode.S_ISGID.inv())
            if (sgidRequested && onlySgidCleared && !creds.ownsGroup(actualStat.gid)) {
                logger.warning(
                    "Destination SGID bit cleared by kernel due to group membership for $relDisplay (${octal(expected)} -> ${octal(actual)})",
                )
                return
            }
            throw RootfsCloneException(
                "目标权限回读不一致 ($relDisplay: 期望 ${octal(expected)}, 实读 ${octal(actual)})",
                relativePath = relDisplay,
            )
        }

        private fun ensureRecreatedStickyTempDir(parent: RootfsDirHandle, name: RawSegment, relDisplay: String) {
            val existing = ops.statAtNoFollow(parent, name)
            if (existing == null) {
                ops.mkdirAt(parent, name, PosixMode.OWNER_RWX)
            } else if (!existing.isDir) {
                return
            }
            ops.openDirNoFollow(parent, name).use { tmpHandle ->
                try {
                    ops.fchmodDir(tmpHandle, PosixMode.MODE_1777)
                    val actual = ops.statDir(tmpHandle).mode
                    if (actual != PosixMode.MODE_1777) {
                        throw RootfsCloneException(
                            "临时目录粘滞位回读不一致 ($relDisplay: 实读 ${octal(actual)})",
                            relativePath = relDisplay,
                        )
                    }
                } catch (e: PosixIoException) {
                    if (e.errno == PosixErrno.EOPNOTSUPP || e.errno == PosixErrno.EINVAL || e.errno == PosixErrno.EPERM) {
                        logger.warning(
                            "Filesystem does not support sticky bit 01777 on $relDisplay (errno=${e.errno}); falling back to 0777",
                        )
                        ops.fchmodDir(tmpHandle, PosixMode.MODE_0777)
                        val fallback = ops.statDir(tmpHandle).mode
                        if (fallback != PosixMode.MODE_0777) {
                            throw RootfsCloneException(
                                "临时目录降级权限 0777 回读不一致 ($relDisplay: 实读 ${octal(fallback)})",
                                relativePath = relDisplay,
                            )
                        }
                    } else {
                        throw e
                    }
                }
            }
        }

        private fun writeExclusiveCompleteMarker(dstRootHandle: RootfsDirHandle) {
            val markerBytes = "ok\n".toByteArray(Charsets.UTF_8)
            ops.createFileExclusive(dstRootHandle, completeMarkerSeg).use { fh ->
                writeAll(fh, markerBytes, checkCancel = true)
                ops.fchmod(fh, PosixMode.MODE_0644)
                val st = ops.statNode(fh)
                if (!st.isRegularFile || st.size != markerBytes.size.toLong()) {
                    throw RootfsCloneException("完成标记校验失败", WorkspaceRuntimeTxn.COMPLETE_MARKER)
                }
            }
        }

        private fun writeAll(handle: RootfsNodeHandle, data: ByteArray, checkCancel: Boolean) {
            var off = 0
            while (off < data.size) {
                if (checkCancel) checkCancelled()
                val n = ops.write(handle, data, off, data.size - off)
                if (n <= 0) throw PosixIoException("write", PosixErrno.EIO)
                off += n
            }
        }

        private fun octal(mode: Int): String = "0" + (mode and PosixMode.ALL_PERMS).toString(8).padStart(4, '0')
    }
}

internal fun probePrivateLinuxDirNoModify(
    workspacesBaseDir: File,
    workspaceRootName: String,
): PrivateLinuxProbeResult {
    val ops = selectRootfsFsOps()
    val canonicalBase = runCatching { workspacesBaseDir.canonicalFile }.getOrElse {
        return PrivateLinuxProbeResult.IoError("无法解析工作区根目录: ${it.message}", it)
    }
    if (!Files.exists(canonicalBase.toPath(), LinkOption.NOFOLLOW_LINKS)) {
        return PrivateLinuxProbeResult.Absent
    }
    val wsRootSeg = try {
        RawSegment.fromUtf8(workspaceRootName)
    } catch (e: IllegalArgumentException) {
        return PrivateLinuxProbeResult.IoError("无效的工作区目录名: ${e.message}", e)
    }
    val linuxSeg = RawSegment.fromUtf8("linux")
    return try {
        ops.openRootDir(canonicalBase).use { wsBaseHandle ->
            val wsStat = ops.statAtNoFollow(wsBaseHandle, wsRootSeg)
                ?: return PrivateLinuxProbeResult.Absent
            if (!wsStat.isDir) {
                return PrivateLinuxProbeResult.IoError("工作区目录不是真实目录")
            }
            ops.openDirNoFollow(wsBaseHandle, wsRootSeg).use { wsHandle ->
                val linuxStat = ops.statAtNoFollow(wsHandle, linuxSeg)
                    ?: return PrivateLinuxProbeResult.Absent
                when {
                    linuxStat.isSymlink -> PrivateLinuxProbeResult.Conflict(
                        reason = PrivateLinuxConflictReason.SYMLINK,
                        identity = linuxStat.identity,
                        mode = linuxStat.mode,
                        sizeBytes = 0L,
                    )
                    !linuxStat.isDir -> PrivateLinuxProbeResult.Conflict(
                        reason = PrivateLinuxConflictReason.NOT_DIRECTORY,
                        identity = linuxStat.identity,
                        mode = linuxStat.mode,
                        sizeBytes = if (linuxStat.isRegularFile) linuxStat.size else 0L,
                    )
                    else -> {
                        val linuxHandle = try {
                            ops.openDirNoFollow(wsHandle, linuxSeg)
                        } catch (e: PosixIoException) {
                            if (e.errno == PosixErrno.EACCES || e.errno == PosixErrno.EPERM) {
                                return PrivateLinuxProbeResult.Conflict(
                                    reason = PrivateLinuxConflictReason.UNREADABLE_DIR,
                                    identity = linuxStat.identity,
                                    mode = linuxStat.mode,
                                    sizeBytes = 0L,
                                )
                            }
                            return PrivateLinuxProbeResult.IoError("探测独立环境目录失败: errno=${e.errno}", e)
                        }
                        linuxHandle.use { dir ->
                            val firstBatch = try {
                                ops.openDirCursor(dir).use { cursor -> cursor.nextBatch(1) }
                            } catch (e: PosixIoException) {
                                return PrivateLinuxProbeResult.IoError("读取独立环境目录失败: errno=${e.errno}", e)
                            }
                            if (firstBatch.isEmpty()) {
                                PrivateLinuxProbeResult.EmptyDir(
                                    identity = linuxStat.identity,
                                    mode = linuxStat.mode,
                                )
                            } else {
                                PrivateLinuxProbeResult.Conflict(
                                    reason = PrivateLinuxConflictReason.NON_EMPTY_DIR,
                                    identity = linuxStat.identity,
                                    mode = linuxStat.mode,
                                    sizeBytes = 0L,
                                )
                            }
                        }
                    }
                }
            }
        }
    } catch (t: Throwable) {
        PrivateLinuxProbeResult.IoError("探测独立环境目录失败: ${t.message}", t)
    }
}

internal fun deleteChildMatchingIdentity(
    ops: RootfsFsOps,
    parentHandle: RootfsDirHandle,
    name: RawSegment,
    expectedIdentity: NodeIdentity,
): Boolean {
    val st = ops.statAtNoFollow(parentHandle, name) ?: return true
    if (st.identity != expectedIdentity) return false
    return deleteEntryNoFollow(ops, parentHandle, name, st)
}

internal fun deleteEntryNoFollow(
    ops: RootfsFsOps,
    parentHandle: RootfsDirHandle,
    name: RawSegment,
    initialStat: PosixNodeStat? = null,
): Boolean {
    val st = initialStat ?: (ops.statAtNoFollow(parentHandle, name) ?: return true)
    if (!st.isDir) {
        return try {
            ops.unlinkAt(parentHandle, name, removeDir = false)
            true
        } catch (e: PosixIoException) {
            e.errno == PosixErrno.ENOENT
        }
    }
    // Fast path: empty directories (including 0000) can be removed directly without chmod!
    try {
        ops.unlinkAt(parentHandle, name, removeDir = true)
        return true
    } catch (e: PosixIoException) {
        if (e.errno == PosixErrno.ENOENT) return true
    }

    val origMode = st.mode
    val needWiden = (origMode and PosixMode.OWNER_RWX) != PosixMode.OWNER_RWX
    val tempMode = origMode or PosixMode.OWNER_RWX
    var widened = false
    var dirHandle: RootfsDirHandle? = null

    try {
        dirHandle = if (!needWiden) {
            try {
                ops.openDirNoFollow(parentHandle, name)
            } catch (e: PosixIoException) {
                if (e.errno == PosixErrno.ENOENT) return true
                if (e.errno == PosixErrno.EACCES) {
                    openDirForDeleteWidened(ops, parentHandle, name, st, tempMode)?.also { widened = true }
                        ?: return ops.statAtNoFollow(parentHandle, name) == null
                } else {
                    return false
                }
            }
        } else {
            openDirForDeleteWidened(ops, parentHandle, name, st, tempMode)?.also { widened = true }
                ?: return ops.statAtNoFollow(parentHandle, name) == null
        }

        val dir = dirHandle!!
        var allChildrenDeleted = true
        try {
            ops.openDirCursor(dir).use { cursor ->
                while (true) {
                    val batch = cursor.nextBatch(128)
                    if (batch.isEmpty()) break
                    for (child in batch) {
                        val deleted = runCatching { deleteEntryNoFollow(ops, dir, child) }.getOrDefault(false)
                        if (!deleted) allChildrenDeleted = false
                    }
                }
            }
        } catch (_: Throwable) {
            allChildrenDeleted = false
        }
        dir.close()
        dirHandle = null

        val removedSelf = try {
            ops.unlinkAt(parentHandle, name, removeDir = true)
            true
        } catch (e: PosixIoException) {
            e.errno == PosixErrno.ENOENT
        }

        if (!removedSelf && widened) {
            // Directory remains on disk: restore its original mode.
            runCatching {
                ops.openPathNoFollow(parentHandle, name).use { ph ->
                    val cur = ops.statNode(ph)
                    if (cur.identity == st.identity && cur.isDir && cur.mode == tempMode) {
                        ops.chmodPinnedNode(ph, origMode)
                    }
                }
            }
        }
        return allChildrenDeleted && removedSelf
    } catch (_: Throwable) {
        return ops.statAtNoFollow(parentHandle, name) == null
    } finally {
        val dir = dirHandle
        if (dir != null) {
            if (widened) {
                runCatching {
                    if (ops.statDir(dir).mode == tempMode) {
                        ops.fchmodDir(dir, origMode)
                    }
                }
            }
            runCatching { dir.close() }
        }
    }
}

private fun openDirForDeleteWidened(
    ops: RootfsFsOps,
    parentHandle: RootfsDirHandle,
    name: RawSegment,
    expectedStat: PosixNodeStat,
    tempMode: Int,
): RootfsDirHandle? {
    val pathHandle = try {
        ops.openPathNoFollow(parentHandle, name)
    } catch (e: PosixIoException) {
        if (e.errno == PosixErrno.ENOENT) return null
        throw e
    }
    var chmodApplied = false
    try {
        val pinned = ops.statNode(pathHandle)
        if (!pinned.isDir || pinned.identity != expectedStat.identity) return null
        ops.chmodPinnedNode(pathHandle, tempMode)
        chmodApplied = true
        val dir = ops.openDirNoFollow(parentHandle, name)
        val reopened = ops.statDir(dir)
        if (reopened.identity != expectedStat.identity) {
            runCatching { dir.close() }
            runCatching { ops.chmodPinnedNode(pathHandle, expectedStat.mode) }
            return null
        }
        return dir
    } catch (t: Throwable) {
        if (chmodApplied) {
            runCatching { ops.chmodPinnedNode(pathHandle, expectedStat.mode) }
        }
        throw t
    } finally {
        runCatching { pathHandle.close() }
    }
}

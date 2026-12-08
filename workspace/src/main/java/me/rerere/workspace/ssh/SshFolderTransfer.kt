package me.rerere.workspace.ssh

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.SftpATTRS
import com.jcraft.jsch.SftpException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.workspace.WorkspaceChange
import me.rerere.workspace.WorkspaceChanges
import me.rerere.workspace.WorkspaceFileMutations
import me.rerere.workspace.WorkspaceLockedException
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Why a PC entry was left out of a whole-folder transfer; such paths stay out of every later comparison. */
@Serializable
enum class FolderSkipReason { SYMLINK, SPECIAL_FILE, NAME_TOO_LONG, PERMISSION_DENIED }

/**
 * One path as both sides last agreed on it: the PC side by size + mtime, the phone side by size + mtime + content.
 * In a staging manifest [complete] is false until the file is downloaded.
 */
@Serializable
data class FolderBaselineEntry(
    val isDirectory: Boolean,
    val remoteSize: Long = 0,
    val remoteMtimeSec: Long = 0,
    val localSize: Long = 0,
    val localMtimeMs: Long = 0,
    val sha256: String? = null,
    val recordedAtMs: Long = 0,
    val complete: Boolean = true,
)

/** The state a PC folder and its phone copy were last in sync at (`convert-baseline.json`, and the download manifest). */
@Serializable
data class FolderBaseline(
    val endpointKey: String,
    val remotePath: String,
    val excludeNodeModules: Boolean = true,
    val entries: Map<String, FolderBaselineEntry> = emptyMap(),
    val skipped: Map<String, FolderSkipReason> = emptyMap(),
) {
    fun writeTo(file: File) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(json.encodeToString(this))
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun readOrNull(file: File): FolderBaseline? =
            if (file.isFile) runCatching { json.decodeFromString<FolderBaseline>(file.readText()) }.getOrNull() else null
    }
}

class FolderTransferException(
    val reason: Reason,
    message: String,
    cause: Throwable? = null,
    /** For [Reason.NO_SPACE]: bytes the transfer still needs on the phone. */
    val requiredBytes: Long = 0,
) : IllegalStateException(message, cause) {
    enum class Reason { REMOTE_ROOT_MISSING, CONNECTION_LOST, NO_SPACE }
}

data class FolderTransferProgress(
    val phase: Phase,
    val doneFiles: Int = 0,
    val totalFiles: Int = 0,
    val doneBytes: Long = 0,
    val totalBytes: Long = 0,
    val currentPath: String? = null,
) {
    enum class Phase { SCANNING, DOWNLOADING, CATCHING_UP, APPLYING }
}

data class FolderPreflight(
    val fileCount: Int,
    val totalBytes: Long,
    /** Bytes per top-level entry (a top-level file counts as its own entry). */
    val topLevelBytes: Map<String, Long>,
    val skipped: Map<String, FolderSkipReason>,
    /** `node_modules` folders found (their contents were not scanned). */
    val nodeModulesDirs: List<String>,
)

data class FolderDownloadReport(
    val baseline: FolderBaseline,
    /** Files that disappeared from the PC while the conversion ran. */
    val vanished: List<String>,
    /** Files still changing on the PC after the last catch-up round; the last downloaded version is kept. */
    val stillChanging: List<String>,
    /** Files that could not be downloaded at all, with the error. */
    val failed: Map<String, String>,
)

enum class PushbackMode { SYNC_ONLY, SYNC_AND_RECONNECT }

enum class PushbackAction {
    UPLOAD_NEW, UPLOAD_MODIFIED, CREATE_REMOTE_DIR,
    DELETE_REMOTE, DELETE_REMOTE_DIR,
    CONFLICT,
    PULL, DELETE_LOCAL, CREATE_LOCAL_DIR, DELETE_LOCAL_DIR,
}

/** One planned change; the sizes and times are what the plan saw, and execution refuses to act if they moved. */
data class PushbackItem(
    val path: String,
    val action: PushbackAction,
    val localSize: Long? = null,
    val localMtimeMs: Long? = null,
    val remoteSize: Long? = null,
    val remoteMtimeSec: Long? = null,
) {
    val id: String get() = "${action.name}:$path"
}

class PushbackPlan internal constructor(
    val mode: PushbackMode,
    val items: List<PushbackItem>,
    internal val base: FolderBaseline,
    /** Baseline changes that need no transfer (content already equal, or gone on both sides); `null` removes. */
    internal val settled: Map<String, FolderBaselineEntry?>,
) {
    val isEmpty: Boolean get() = items.isEmpty()
}

data class PushbackOutcome(
    val item: PushbackItem,
    val status: Status,
    /** Set for [Status.FAILED]: one of the `REASON_` codes, or the error message. */
    val reason: String? = null,
    /** Path of the conflict copy, for [Status.CONFLICT_COPY]. */
    val conflictCopy: String? = null,
) {
    enum class Status {
        DONE,
        /** Both sides had changed: the PC version stayed in place and the phone version became a conflict copy. */
        CONFLICT_COPY,
        /** The PC changed this path since the preview, so its version was kept (and pulled back when syncing only). */
        KEPT_REMOTE,
        /** The book's final-draft lock refused the phone-side change; neither side was touched. */
        LOCKED,
        FAILED,
        UNCHECKED,
    }

    companion object {
        const val REASON_LOCAL_CHANGED = "local_changed"
        const val REASON_REMOTE_CHANGED = "remote_changed"
    }
}

data class PushbackResult(
    val baseline: FolderBaseline,
    val outcomes: List<PushbackOutcome>,
) {
    val failedCount: Int get() = outcomes.count { it.status == PushbackOutcome.Status.FAILED || it.status == PushbackOutcome.Status.LOCKED }
    val uncheckedCount: Int get() = outcomes.count { it.status == PushbackOutcome.Status.UNCHECKED }

    /** Every planned change went through: the phone copy now matches the PC. */
    val fullySynced: Boolean get() = failedCount == 0 && uncheckedCount == 0
}

/**
 * Whole-folder transfers between a PC folder and a phone folder, over one-off SSH sessions (the workspace may already be
 * local): the resumable download behind "convert to local", and the three-way "sync back to PC".
 *
 * Every PC overwrite or delete is preceded by a fresh stat compared with what the plan saw (CAS); a mismatch turns the
 * item into a conflict copy or keeps the PC version, never into a blind overwrite. Phone-side writes go through
 * [WorkspaceChanges] under the FILES root lock, so book history keeps the old version and final-draft locks can refuse.
 */
class SshFolderTransfer(
    private val pool: SshConnectionPool,
    private val sshBackend: SshWorkspaceBackend,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxReconnects: Int = 3,
    private val reconnectDelayMs: Long = 2_000L,
) {
    private data class RemoteNode(val isDirectory: Boolean, val size: Long, val mtimeSec: Long)

    private data class RemoteTree(
        val nodes: Map<String, RemoteNode>,
        val skipped: Map<String, FolderSkipReason>,
        val nodeModulesDirs: List<String>,
    )

    private data class LocalNode(val isDirectory: Boolean, val size: Long, val mtimeMs: Long)

    // ---- convert to local ------------------------------------------------------------------------------------------

    fun preflight(target: SshTarget): FolderPreflight = withSftpRetry(target) { sftp, t ->
        val tree = scanRemote(sftp, t, excludeNodeModules = true)
        val files = tree.nodes.filterValues { !it.isDirectory }
        FolderPreflight(
            fileCount = files.size,
            totalBytes = files.values.sumOf { it.size },
            topLevelBytes = files.entries.groupBy({ it.key.substringBefore('/') }, { it.value.size })
                .mapValues { it.value.sum() },
            skipped = tree.skipped,
            nodeModulesDirs = tree.nodeModulesDirs,
        )
    }

    /**
     * Downloads the PC folder into [stagingFiles], then catches up with PC changes for up to [catchUpRounds] rounds.
     * Resumes from [manifestFile] when it belongs to the same endpoint, folder and `node_modules` choice; otherwise the
     * staging tree is cleared first. [freeBytes] is checked against the bytes still to download before the first round.
     */
    fun downloadToStaging(
        target: SshTarget,
        stagingFiles: File,
        manifestFile: File,
        tempDir: File,
        excludeNodeModules: Boolean,
        freeBytes: () -> Long,
        onProgress: (FolderTransferProgress) -> Unit = {},
        checkCancelled: () -> Unit = {},
        catchUpRounds: Int = 2,
    ): FolderDownloadReport {
        val endpointKey = sshEndpointKey(target.config)
        val remotePath = target.config.remotePath
        var manifest = FolderBaseline.readOrNull(manifestFile)?.takeIf {
            it.endpointKey == endpointKey && it.remotePath == remotePath && it.excludeNodeModules == excludeNodeModules
        } ?: run {
            stagingFiles.deleteRecursively()
            FolderBaseline(endpointKey, remotePath, excludeNodeModules)
        }
        stagingFiles.mkdirs()
        val vanished = LinkedHashSet<String>()
        val failed = LinkedHashMap<String, String>()
        // A rescan only sees listing-level skips; files refused on download stay skipped across rounds.
        val denied = manifest.skipped.filterValues { it == FolderSkipReason.PERMISSION_DENIED }.keys.toMutableSet()
        var stillChanging = emptyList<String>()
        var lastSave = clock()
        fun save(force: Boolean = false) {
            if (force || clock() - lastSave > 2_000L) {
                manifest.writeTo(manifestFile)
                lastSave = clock()
            }
        }

        try {
            withSftpRetry(target) { sftp, t ->
                for (round in 0..catchUpRounds + 1) {
                    checkCancelled()
                    onProgress(FolderTransferProgress(FolderTransferProgress.Phase.SCANNING))
                    val tree = scanRemote(sftp, t, excludeNodeModules)
                    val entries = LinkedHashMap(manifest.entries)

                    // Drop staged entries the PC no longer has (or whose type changed), deepest first.
                    for ((rel, entry) in entries.entries.sortedByDescending { it.key.length }) {
                        val node = tree.nodes[rel]
                        if (node == null || node.isDirectory != entry.isDirectory) {
                            File(stagingFiles, rel).let { if (it.isDirectory) it.deleteRecursively() else it.delete() }
                            entries.remove(rel)
                            if (node == null && !entry.isDirectory && entry.complete) vanished += rel
                        }
                    }
                    for ((rel, node) in tree.nodes.entries.filter { it.value.isDirectory }.sortedBy { it.key.length }) {
                        File(stagingFiles, rel).mkdirs()
                        entries[rel] = FolderBaselineEntry(isDirectory = true, recordedAtMs = clock())
                    }
                    val todo = tree.nodes.filter { (rel, node) ->
                        if (node.isDirectory || rel in denied) return@filter false
                        val entry = entries[rel]
                        entry == null || !entry.complete || entry.remoteSize != node.size ||
                            entry.remoteMtimeSec != node.mtimeSec || File(stagingFiles, rel).length() != node.size
                    }
                    manifest = manifest.copy(
                        entries = entries,
                        skipped = tree.skipped + denied.filter { tree.nodes[it]?.isDirectory == false }.associateWith { FolderSkipReason.PERMISSION_DENIED },
                    )
                    save(force = true)
                    if (todo.isEmpty()) {
                        stillChanging = emptyList()
                        break
                    }
                    if (round == catchUpRounds + 1) {
                        stillChanging = todo.keys.toList()
                        break
                    }
                    if (round == 0) {
                        val needed = todo.values.sumOf { it.size }
                        val required = needed + needed / 10 + SPACE_MARGIN_BYTES
                        if (freeBytes() < required) {
                            throw FolderTransferException(
                                FolderTransferException.Reason.NO_SPACE,
                                "Not enough free space on the phone",
                                requiredBytes = required,
                            )
                        }
                    }
                    val phase = if (round == 0) FolderTransferProgress.Phase.DOWNLOADING else FolderTransferProgress.Phase.CATCHING_UP
                    val totalBytes = todo.values.sumOf { it.size }
                    var doneFiles = 0
                    var doneBytes = 0L
                    for ((rel, node) in todo) {
                        checkCancelled()
                        onProgress(FolderTransferProgress(phase, doneFiles, todo.size, doneBytes, totalBytes, rel))
                        val sftpFile = sshBackend.sftpPath(t, rel)
                        try {
                            val (tmp, sha) = sshBackend.downloadRemoteToTempFile(sftp, sftpFile, node.size, tempDir, maxBytes = null)
                            val dest = File(stagingFiles, rel)
                            moveReplacing(tmp, dest)
                            dest.setLastModified(node.mtimeSec * 1000L)
                            manifest = manifest.copy(
                                entries = manifest.entries + (rel to FolderBaselineEntry(
                                    isDirectory = false,
                                    remoteSize = node.size,
                                    remoteMtimeSec = node.mtimeSec,
                                    localSize = dest.length(),
                                    localMtimeMs = dest.lastModified(),
                                    sha256 = sha,
                                    recordedAtMs = clock(),
                                )),
                            )
                            failed.remove(rel)
                        } catch (e: SftpException) {
                            if (!sftp.isConnected) throw e
                            when (e.id) {
                                ChannelSftp.SSH_FX_NO_SUCH_FILE -> {
                                    vanished += rel
                                    manifest = manifest.copy(entries = manifest.entries - rel)
                                }
                                ChannelSftp.SSH_FX_PERMISSION_DENIED -> {
                                    denied += rel
                                    manifest = manifest.copy(
                                        entries = manifest.entries - rel,
                                        skipped = manifest.skipped + (rel to FolderSkipReason.PERMISSION_DENIED),
                                    )
                                }
                                else -> failed[rel] = e.message ?: "SFTP error ${e.id}"
                            }
                        } catch (e: IOException) {
                            if (!sftp.isConnected) throw e
                            if (isNoSpace(e)) {
                                throw FolderTransferException(FolderTransferException.Reason.NO_SPACE, "No space left on the phone", e)
                            }
                            // Size moved under the download: the next round retries it.
                            failed[rel] = e.message ?: e.javaClass.simpleName
                        }
                        doneFiles++
                        doneBytes += node.size
                        save()
                    }
                }
            }
        } finally {
            save(force = true)
        }
        val baseline = manifest.copy(entries = manifest.entries.filterValues { it.complete })
        return FolderDownloadReport(
            baseline = baseline,
            vanished = vanished.filter { it !in baseline.entries }.toList(),
            stillChanging = stillChanging.filter { it in baseline.entries },
            failed = failed.filterKeys { it !in baseline.entries && it !in baseline.skipped },
        )
    }

    // ---- sync back to PC -------------------------------------------------------------------------------------------

    /** Whether the phone copy differs from [baseline] at all (phone side only; no connection needed). */
    fun hasLocalChanges(filesDir: File, baseline: FolderBaseline): Boolean {
        val excluded = exclusion(baseline.excludeNodeModules, baseline.skipped.keys)
        val local = scanLocal(filesDir, excluded)
        val baseEntries = baseline.entries.filterKeys { !excluded(it) }
        if (local.keys != baseEntries.keys) return true
        return local.any { (rel, node) ->
            val entry = baseEntries.getValue(rel)
            if (node.isDirectory || entry.isDirectory) return@any node.isDirectory != entry.isDirectory
            !localUnchanged(File(filesDir, rel), node, entry)
        }
    }

    /**
     * Compares the phone copy in [filesDir], the PC folder and [baseline] (ignored when it belongs to another endpoint
     * or folder: then nothing on the PC is deleted and every same-named PC file counts as a conflict).
     */
    fun planPushback(target: SshTarget, filesDir: File, baseline: FolderBaseline?, mode: PushbackMode, tempDir: File): PushbackPlan {
        val endpointKey = sshEndpointKey(target.config)
        val base = baseline?.takeIf { it.endpointKey == endpointKey && it.remotePath == target.config.remotePath }
            ?: FolderBaseline(endpointKey, target.config.remotePath, baseline?.excludeNodeModules ?: true)
        val syncOnly = mode == PushbackMode.SYNC_ONLY
        return withSftpRetry(target) { sftp, t ->
            val remote = scanRemote(sftp, t, base.excludeNodeModules)
            val excluded = exclusion(base.excludeNodeModules, base.skipped.keys + remote.skipped.keys)
            val local = scanLocal(filesDir, excluded)
            val baseEntries = base.entries.filterKeys { !excluded(it) }
            val items = ArrayList<PushbackItem>()
            val settled = LinkedHashMap<String, FolderBaselineEntry?>()

            val filePaths = sortedSetOf<String>().apply {
                baseEntries.forEach { (k, v) -> if (!v.isDirectory) add(k) }
                local.forEach { (k, v) -> if (!v.isDirectory) add(k) }
                remote.nodes.forEach { (k, v) -> if (!v.isDirectory) add(k) }
            }
            for (rel in filePaths) {
                val b = baseEntries[rel]?.takeIf { !it.isDirectory }
                val l = local[rel]?.takeIf { !it.isDirectory }
                val rAny = remote.nodes[rel]
                val r = rAny?.takeIf { !it.isDirectory }
                fun item(action: PushbackAction) = PushbackItem(rel, action, l?.size, l?.mtimeMs, r?.size, r?.mtimeSec)
                val localFile = File(filesDir, rel)
                var localSha: String? = null
                val localChanged = when {
                    l == null -> b != null
                    b == null -> true
                    localUnchanged(localFile, l, b) -> false
                    else -> {
                        val sha = sha256(localFile).also { localSha = it }
                        if (sha == b.sha256) {
                            settled[rel] = b.copy(localSize = l.size, localMtimeMs = l.mtimeMs, recordedAtMs = clock())
                            false
                        } else true
                    }
                }
                val remoteChanged = when {
                    r == null && b == null -> false
                    r == null || b == null -> true
                    else -> r.size != b.remoteSize || r.mtimeSec != b.remoteMtimeSec
                }
                when {
                    !localChanged -> when {
                        !remoteChanged -> Unit
                        r == null && l == null -> settled[rel] = null
                        !syncOnly -> Unit
                        r != null -> items += item(PushbackAction.PULL)
                        else -> items += item(PushbackAction.DELETE_LOCAL)
                    }
                    l == null -> when {
                        !remoteChanged -> items += item(PushbackAction.DELETE_REMOTE)
                        r == null -> settled[rel] = null
                        syncOnly -> items += item(PushbackAction.PULL)
                    }
                    rAny?.isDirectory == true -> items += item(PushbackAction.CONFLICT)
                    !remoteChanged || r == null ->
                        items += item(if (r == null) PushbackAction.UPLOAD_NEW else PushbackAction.UPLOAD_MODIFIED)
                    else -> {
                        val sha = localSha ?: sha256(localFile)
                        val (tmp, remoteSha) = sshBackend.downloadRemoteToTempFile(
                            sftp, sshBackend.sftpPath(t, rel), r.size, tempDir, maxBytes = null,
                        )
                        tmp.delete()
                        if (remoteSha == sha) {
                            settled[rel] = FolderBaselineEntry(
                                isDirectory = false, remoteSize = r.size, remoteMtimeSec = r.mtimeSec,
                                localSize = l.size, localMtimeMs = l.mtimeMs, sha256 = sha, recordedAtMs = clock(),
                            )
                        } else {
                            items += item(PushbackAction.CONFLICT)
                        }
                    }
                }
            }

            val dirPaths = sortedSetOf<String>().apply {
                baseEntries.forEach { (k, v) -> if (v.isDirectory) add(k) }
                local.forEach { (k, v) -> if (v.isDirectory) add(k) }
                remote.nodes.forEach { (k, v) -> if (v.isDirectory) add(k) }
            }
            val fileItemPaths = items.map { it.path }
            fun hasItemBelow(dir: String, actions: Set<PushbackAction>) =
                items.any { it.action in actions && it.path.startsWith("$dir/") }
            for (rel in dirPaths) {
                val bd = baseEntries[rel]?.isDirectory == true
                val ld = local[rel]?.isDirectory == true
                val rd = remote.nodes[rel]?.isDirectory == true
                val dirEntry = FolderBaselineEntry(isDirectory = true, recordedAtMs = clock())
                when {
                    ld && !bd && !rd -> if (!hasItemBelow(rel, UPLOADS)) items += PushbackItem(rel, PushbackAction.CREATE_REMOTE_DIR)
                    ld && !bd && rd -> settled[rel] = dirEntry
                    !ld && bd && rd -> items += PushbackItem(rel, PushbackAction.DELETE_REMOTE_DIR)
                    !ld && bd && !rd -> settled[rel] = null
                    !ld && !bd && rd -> if (syncOnly && rel !in fileItemPaths && local[rel] == null &&
                        !hasItemBelow(rel, setOf(PushbackAction.PULL))
                    ) items += PushbackItem(rel, PushbackAction.CREATE_LOCAL_DIR)
                    ld && bd && !rd -> if (syncOnly) items += PushbackItem(rel, PushbackAction.DELETE_LOCAL_DIR)
                }
            }
            PushbackPlan(mode, items.sortedWith(compareBy({ it.action.ordinal }, { it.path })), base, settled)
        }
    }

    /**
     * Carries out [plan] except the items whose [PushbackItem.id] is in [unchecked], and saves the resulting baseline to
     * [baselineFile] as it goes (also when cancelled or disconnected half way), so a retry only sees what is left.
     */
    fun executePushback(
        target: SshTarget,
        filesDir: File,
        tempDir: File,
        plan: PushbackPlan,
        unchecked: Set<String>,
        baselineFile: File,
        onProgress: (FolderTransferProgress) -> Unit = {},
        checkCancelled: () -> Unit = {},
    ): PushbackResult {
        val entries = LinkedHashMap(plan.base.entries)
        plan.settled.forEach { (rel, entry) -> if (entry == null) entries.remove(rel) else entries[rel] = entry }
        fun baseline() = plan.base.copy(entries = LinkedHashMap(entries))
        val outcomes = LinkedHashMap<String, PushbackOutcome>()
        plan.items.filter { it.id in unchecked }.forEach { outcomes[it.id] = PushbackOutcome(it, PushbackOutcome.Status.UNCHECKED) }
        val selected = plan.items.filter { it.id !in unchecked }.sortedWith(executionOrder)
        val totalBytes = selected.sumOf { maxOf(it.localSize ?: 0L, it.remoteSize ?: 0L) }
        var lastSave = clock()
        try {
            withSftpRetry(target) { sftp, t ->
                val run = PushbackRun(sftp, t, filesDir, tempDir, plan.mode, entries)
                val pending = selected.filter { it.id !in outcomes }
                var doneFiles = selected.size - pending.size
                var doneBytes = selected.filter { it.id in outcomes }.sumOf { maxOf(it.localSize ?: 0L, it.remoteSize ?: 0L) }
                for (item in pending) {
                    checkCancelled()
                    onProgress(
                        FolderTransferProgress(FolderTransferProgress.Phase.APPLYING, doneFiles, selected.size, doneBytes, totalBytes, item.path),
                    )
                    outcomes[item.id] = try {
                        run.execute(item)
                    } catch (e: WorkspaceLockedException) {
                        PushbackOutcome(item, PushbackOutcome.Status.LOCKED, e.message)
                    } catch (e: SftpException) {
                        if (!sftp.isConnected) throw e
                        PushbackOutcome(item, PushbackOutcome.Status.FAILED, e.message ?: "SFTP error ${e.id}")
                    } catch (e: IOException) {
                        if (!sftp.isConnected) throw e
                        PushbackOutcome(item, PushbackOutcome.Status.FAILED, e.message ?: e.javaClass.simpleName)
                    } catch (e: IllegalArgumentException) {
                        PushbackOutcome(item, PushbackOutcome.Status.FAILED, e.message)
                    }
                    doneFiles++
                    doneBytes += maxOf(item.localSize ?: 0L, item.remoteSize ?: 0L)
                    if (clock() - lastSave > 2_000L) {
                        baseline().writeTo(baselineFile)
                        lastSave = clock()
                    }
                }
            }
        } finally {
            baseline().writeTo(baselineFile)
        }
        return PushbackResult(baseline(), plan.items.map { outcomes.getValue(it.id) })
    }

    /** Executes single items against one SFTP channel, updating [entries] (the baseline) for every success. */
    private inner class PushbackRun(
        val sftp: ChannelSftp,
        val target: SshTarget,
        val filesDir: File,
        val tempDir: File,
        val mode: PushbackMode,
        val entries: MutableMap<String, FolderBaselineEntry>,
    ) {
        private val syncOnly = mode == PushbackMode.SYNC_ONLY

        fun execute(item: PushbackItem): PushbackOutcome = when (item.action) {
            PushbackAction.UPLOAD_NEW, PushbackAction.UPLOAD_MODIFIED -> upload(item)
            PushbackAction.CONFLICT -> {
                if (!localMatches(item)) failed(item, PushbackOutcome.REASON_LOCAL_CHANGED) else conflict(item)
            }
            PushbackAction.DELETE_REMOTE -> deleteRemote(item)
            PushbackAction.DELETE_REMOTE_DIR -> deleteRemoteDir(item)
            PushbackAction.CREATE_REMOTE_DIR -> {
                sshBackend.ensureDirs(sftp, remote(item.path))
                entries[item.path] = FolderBaselineEntry(isDirectory = true, recordedAtMs = clock())
                done(item)
            }
            PushbackAction.PULL -> pull(item)
            PushbackAction.DELETE_LOCAL -> deleteLocal(item)
            PushbackAction.CREATE_LOCAL_DIR -> {
                withFilesLock { ensureLocalDirs(item.path) }
                entries[item.path] = FolderBaselineEntry(isDirectory = true, recordedAtMs = clock())
                done(item)
            }
            PushbackAction.DELETE_LOCAL_DIR -> deleteLocalDir(item)
        }

        private fun upload(item: PushbackItem): PushbackOutcome {
            if (!localMatches(item)) return failed(item, PushbackOutcome.REASON_LOCAL_CHANGED)
            val current = sshBackend.lstatOrNull(sftp, remote(item.path))
            val expected = item.remoteSize != null
            val moved = when {
                current == null -> false
                !current.isReg -> true
                !expected -> true
                else -> current.size != item.remoteSize || attrsMtime(current) != item.remoteMtimeSec
            }
            // On a case-insensitive PC a new name can land on an existing one: that is a conflict too, never an overwrite.
            if (moved) return conflict(item)
            entries[item.path] = uploadFile(item.path, item.path, item.localSize)
            return done(item)
        }

        private fun conflict(item: PushbackItem): PushbackOutcome {
            val rel = item.path
            val localFile = File(filesDir, rel)
            val remoteAttrs = sshBackend.lstatOrNull(sftp, remote(rel))
            if (remoteAttrs == null) {
                entries[rel] = uploadFile(rel, rel, item.localSize)
                return done(item)
            }
            val download = if (remoteAttrs.isReg) {
                sshBackend.downloadRemoteToTempFile(sftp, remote(rel), remoteAttrs.size, tempDir, maxBytes = null)
            } else null
            try {
                if (download != null && download.second == sha256(localFile)) {
                    entries[rel] = FolderBaselineEntry(
                        isDirectory = false, remoteSize = remoteAttrs.size, remoteMtimeSec = attrsMtime(remoteAttrs),
                        localSize = localFile.length(), localMtimeMs = localFile.lastModified(), sha256 = download.second,
                        recordedAtMs = clock(),
                    )
                    return done(item)
                }
                val copyRel = freeConflictName(rel)
                withFilesLock {
                    val copyFile = File(filesDir, copyRel)
                    WorkspaceChanges.notify(WorkspaceChange.Moving(localFile, copyFile))
                    Files.move(localFile.toPath(), copyFile.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    WorkspaceChanges.notifyDone(WorkspaceChange.Moved(localFile, copyFile))
                    if (download != null) {
                        moveReplacing(download.first, localFile)
                        localFile.setLastModified(attrsMtime(remoteAttrs) * 1000L)
                        WorkspaceChanges.notifyDone(WorkspaceChange.Created(localFile) { localFile.readBytes() })
                    }
                }
                if (download != null) {
                    entries[rel] = FolderBaselineEntry(
                        isDirectory = false, remoteSize = remoteAttrs.size, remoteMtimeSec = attrsMtime(remoteAttrs),
                        localSize = localFile.length(), localMtimeMs = localFile.lastModified(), sha256 = download.second,
                        recordedAtMs = clock(),
                    )
                } else {
                    entries.remove(rel)
                }
                entries[copyRel] = uploadFile(copyRel, copyRel, expectedSize = null, mustBeNew = true)
                return PushbackOutcome(item, PushbackOutcome.Status.CONFLICT_COPY, conflictCopy = copyRel)
            } finally {
                download?.first?.delete()
            }
        }

        private fun deleteRemote(item: PushbackItem): PushbackOutcome {
            // A folder now at this path is the file-to-folder change the plan already split into delete + create.
            val localPath = File(filesDir, item.path).toPath()
            if (Files.exists(localPath, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(localPath, LinkOption.NOFOLLOW_LINKS)) {
                return failed(item, PushbackOutcome.REASON_LOCAL_CHANGED)
            }
            val current = sshBackend.lstatOrNull(sftp, remote(item.path))
            if (current == null) {
                entries.remove(item.path)
                return done(item)
            }
            if (!current.isReg || current.size != item.remoteSize || attrsMtime(current) != item.remoteMtimeSec) {
                if (syncOnly && current.isReg) placeLocal(item.path, current, expectLocalAbsent = true)
                else entries.remove(item.path)
                return PushbackOutcome(item, PushbackOutcome.Status.KEPT_REMOTE)
            }
            sftp.rm(SshRemotePaths.sftpLiteral(remote(item.path)))
            entries.remove(item.path)
            return done(item)
        }

        private fun deleteRemoteDir(item: PushbackItem): PushbackOutcome {
            val path = remote(item.path)
            val current = sshBackend.lstatOrNull(sftp, path)
            entries.remove(item.path)
            if (current == null) return done(item)
            if (!current.isDir || current.isLink) return PushbackOutcome(item, PushbackOutcome.Status.KEPT_REMOTE)
            val children = sshBackend.listRemoteRaw(sftp, path).filter { it.filename != "." && it.filename != ".." }
            if (children.isNotEmpty()) return PushbackOutcome(item, PushbackOutcome.Status.KEPT_REMOTE)
            sftp.rmdir(SshRemotePaths.sftpLiteral(path))
            return done(item)
        }

        private fun pull(item: PushbackItem): PushbackOutcome {
            val current = sshBackend.lstatOrNull(sftp, remote(item.path))
            if (current == null || !current.isReg || current.size != item.remoteSize || attrsMtime(current) != item.remoteMtimeSec) {
                return failed(item, PushbackOutcome.REASON_REMOTE_CHANGED)
            }
            if (!localMatches(item)) return failed(item, PushbackOutcome.REASON_LOCAL_CHANGED)
            placeLocal(item.path, current, expectLocalAbsent = item.localSize == null)
            return done(item)
        }

        private fun deleteLocal(item: PushbackItem): PushbackOutcome {
            if (!localMatches(item)) return failed(item, PushbackOutcome.REASON_LOCAL_CHANGED)
            if (sshBackend.lstatOrNull(sftp, remote(item.path)) != null) return failed(item, PushbackOutcome.REASON_REMOTE_CHANGED)
            withFilesLock {
                val file = File(filesDir, item.path)
                WorkspaceChanges.notify(WorkspaceChange.Delete(file))
                // The observer may already have moved the file into book history.
                if (file.exists() && !file.delete()) throw IOException("Cannot delete ${item.path}")
            }
            entries.remove(item.path)
            return done(item)
        }

        private fun deleteLocalDir(item: PushbackItem): PushbackOutcome {
            val dir = File(filesDir, item.path)
            entries.remove(item.path)
            if (!dir.exists()) return done(item)
            if (Files.isSymbolicLink(dir.toPath()) || !dir.isDirectory || dir.list()?.isNotEmpty() == true) {
                return done(item)
            }
            withFilesLock {
                WorkspaceChanges.notify(WorkspaceChange.Delete(dir))
                dir.delete()
            }
            return done(item)
        }

        /** Downloads the PC file at [rel] (as [attrs] describes it) over the phone copy, through the change observer. */
        private fun placeLocal(rel: String, attrs: SftpATTRS, expectLocalAbsent: Boolean) {
            val (tmp, sha) = sshBackend.downloadRemoteToTempFile(sftp, remote(rel), attrs.size, tempDir, maxBytes = null)
            try {
                val file = File(filesDir, rel)
                withFilesLock {
                    val exists = Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
                    if (exists && expectLocalAbsent) throw IOException(PushbackOutcome.REASON_LOCAL_CHANGED)
                    if (exists) {
                        require(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) { "Not a regular file: $rel" }
                        WorkspaceChanges.notify(WorkspaceChange.Overwrite(file, contentSha256 = sha) { tmp.readBytes() })
                    } else {
                        rel.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }?.let(::ensureLocalDirs)
                    }
                    moveReplacing(tmp, file)
                    file.setLastModified(attrsMtime(attrs) * 1000L)
                    if (exists) {
                        WorkspaceChanges.notifyDone(WorkspaceChange.Written(file, contentSha256 = sha) { file.readBytes() })
                    } else {
                        WorkspaceChanges.notifyDone(WorkspaceChange.Created(file) { file.readBytes() })
                    }
                }
                entries[rel] = FolderBaselineEntry(
                    isDirectory = false, remoteSize = attrs.size, remoteMtimeSec = attrsMtime(attrs),
                    localSize = file.length(), localMtimeMs = file.lastModified(), sha256 = sha, recordedAtMs = clock(),
                )
            } finally {
                tmp.delete()
            }
        }

        /** Uploads phone file [localRel] to PC path [remoteRel] via a sibling temp + rename, then copies its mtime. */
        private fun uploadFile(localRel: String, remoteRel: String, expectedSize: Long?, mustBeNew: Boolean = false): FolderBaselineEntry {
            val localFile = File(filesDir, localRel)
            val targetPath = remote(remoteRel)
            val parent = SshRemotePaths.parentRemotePath(targetPath) ?: "/"
            sshBackend.ensureDirs(sftp, parent)
            val staged = sshBackend.stageLocalFileUpload(sftp, parent, remoteRel, localFile, expectedSize = expectedSize)
            try {
                if (mustBeNew && sshBackend.lstatOrNull(sftp, targetPath) != null) {
                    throw IOException("PC path appeared during upload: $remoteRel")
                }
                sshBackend.replaceFromTemp(sftp, staged.tmpPath, targetPath)
            } catch (t: Throwable) {
                runCatching { sftp.rm(SshRemotePaths.sftpLiteral(staged.tmpPath)) }
                throw t
            }
            val mtimeSec = localFile.lastModified() / 1000L
            runCatching { sftp.setMtime(SshRemotePaths.sftpLiteral(targetPath), mtimeSec.toInt()) }
            val attrs = sshBackend.statOrNull(sftp, targetPath) ?: throw IOException("PC file missing after upload: $remoteRel")
            return FolderBaselineEntry(
                isDirectory = false, remoteSize = attrs.size, remoteMtimeSec = attrsMtime(attrs),
                localSize = localFile.length(), localMtimeMs = localFile.lastModified(), sha256 = staged.sha256,
                recordedAtMs = clock(),
            )
        }

        private fun freeConflictName(rel: String): String {
            repeat(MAX_CONFLICT_NAME_ATTEMPTS) { n ->
                val candidate = conflictName(rel, clock(), n)
                if (!File(filesDir, candidate).exists() && sshBackend.lstatOrNull(sftp, remote(candidate)) == null) return candidate
            }
            throw IOException("No free conflict name for $rel")
        }

        private fun localMatches(item: PushbackItem): Boolean {
            val path = File(filesDir, item.path).toPath()
            if (item.localSize == null) return !Files.exists(path, LinkOption.NOFOLLOW_LINKS)
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return false
            return Files.size(path) == item.localSize && Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis() == item.localMtimeMs
        }

        private fun ensureLocalDirs(relDir: String) {
            var current = filesDir.toPath()
            for (segment in relDir.split('/').filter { it.isNotEmpty() }) {
                current = current.resolve(segment)
                require(!Files.isSymbolicLink(current)) { "Refusing to traverse symbolic link: $relDir" }
                if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(current)
                else require(Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) { "Not a directory: $relDir" }
            }
        }

        private fun <T> withFilesLock(block: () -> T): T = WorkspaceFileMutations.withLock(filesDir, block)

        private fun remote(rel: String) = sshBackend.sftpPath(target, rel)

        private fun done(item: PushbackItem) = PushbackOutcome(item, PushbackOutcome.Status.DONE)

        private fun failed(item: PushbackItem, reason: String) = PushbackOutcome(item, PushbackOutcome.Status.FAILED, reason)
    }

    // ---- shared ----------------------------------------------------------------------------------------------------

    private fun <T> withSftpRetry(target: SshTarget, block: (ChannelSftp, SshTarget) -> T): T {
        var reconnects = 0
        while (true) {
            try {
                return pool.withDetachedSftp(target, block)
            } catch (e: SshOperationException) {
                if (!e.transportDisconnect) throw e
                if (reconnects++ >= maxReconnects) {
                    throw FolderTransferException(FolderTransferException.Reason.CONNECTION_LOST, e.message ?: "SSH connection lost", e)
                }
                Thread.sleep(reconnectDelayMs)
            }
        }
    }

    private fun scanRemote(sftp: ChannelSftp, target: SshTarget, excludeNodeModules: Boolean): RemoteTree {
        val base = sshBackend.sftpPath(target, "")
        val baseAttrs = sshBackend.statOrNull(sftp, base)
        if (baseAttrs == null || !baseAttrs.isDir) {
            throw FolderTransferException(
                FolderTransferException.Reason.REMOTE_ROOT_MISSING,
                "PC folder does not exist: ${target.config.remotePath}",
            )
        }
        val nodes = LinkedHashMap<String, RemoteNode>()
        val skipped = LinkedHashMap<String, FolderSkipReason>()
        val nodeModules = ArrayList<String>()
        fun walk(relDir: String, sftpDir: String) {
            val children = try {
                sshBackend.listRemoteRaw(sftp, sftpDir)
            } catch (e: SftpException) {
                if (relDir.isNotEmpty() && e.id == ChannelSftp.SSH_FX_PERMISSION_DENIED) {
                    nodes.remove(relDir)
                    skipped[relDir] = FolderSkipReason.PERMISSION_DENIED
                    return
                }
                throw e
            }
            for (child in children.sortedBy { it.filename }) {
                val name = child.filename
                if (name == "." || name == ".." || isTransferTemp(name)) continue
                val rel = if (relDir.isEmpty()) name else "$relDir/$name"
                val attrs = child.attrs
                when {
                    attrs.isLink -> skipped[rel] = FolderSkipReason.SYMLINK
                    name.toByteArray(Charsets.UTF_8).size > MAX_NAME_BYTES -> skipped[rel] = FolderSkipReason.NAME_TOO_LONG
                    attrs.isDir && excludeNodeModules && name == NODE_MODULES -> nodeModules += rel
                    attrs.isDir -> {
                        nodes[rel] = RemoteNode(true, 0, attrsMtime(attrs))
                        walk(rel, "${sftpDir.trimEnd('/')}/$name")
                    }
                    attrs.isReg -> nodes[rel] = RemoteNode(false, attrs.size, attrsMtime(attrs))
                    else -> skipped[rel] = FolderSkipReason.SPECIAL_FILE
                }
            }
        }
        walk("", base)
        return RemoteTree(nodes, skipped, nodeModules)
    }

    private fun scanLocal(filesDir: File, excluded: (String) -> Boolean): Map<String, LocalNode> {
        if (!filesDir.isDirectory) return emptyMap()
        val root = filesDir.toPath()
        val out = LinkedHashMap<String, LocalNode>()
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (dir == root) return FileVisitResult.CONTINUE
                val rel = root.relativize(dir).toString().replace(File.separatorChar, '/')
                if (excluded(rel)) return FileVisitResult.SKIP_SUBTREE
                out[rel] = LocalNode(true, 0, 0)
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (!attrs.isRegularFile) return FileVisitResult.CONTINUE
                val rel = root.relativize(file).toString().replace(File.separatorChar, '/')
                if (!excluded(rel)) out[rel] = LocalNode(false, attrs.size(), attrs.lastModifiedTime().toMillis())
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE
        })
        return out
    }

    /** Size and mtime equal what was recorded, and the record is not racy (a same-size edit in the same tick could hide). */
    private fun localUnchanged(file: File, node: LocalNode, entry: FolderBaselineEntry): Boolean {
        if (node.size != entry.localSize) return false
        if (node.mtimeMs == entry.localMtimeMs && entry.recordedAtMs - entry.localMtimeMs > RACY_WINDOW_MS) return true
        return sha256(file) == entry.sha256
    }

    private fun exclusion(excludeNodeModules: Boolean, skipped: Set<String>): (String) -> Boolean = { rel ->
        val segments = rel.split('/')
        segments.any { isTransferTemp(it) || (excludeNodeModules && it == NODE_MODULES) } ||
            skipped.any { rel == it || rel.startsWith("$it/") }
    }

    companion object {
        private const val NODE_MODULES = "node_modules"
        private const val MAX_NAME_BYTES = 255
        private const val RACY_WINDOW_MS = 2_500L
        private const val MAX_CONFLICT_NAME_ATTEMPTS = 20
        private const val SPACE_MARGIN_BYTES = 200L * 1024 * 1024
        private val UPLOADS = setOf(PushbackAction.UPLOAD_NEW, PushbackAction.UPLOAD_MODIFIED, PushbackAction.CONFLICT)
        private val CONFLICT_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)

        /** Conflicts first (they rename phone files out of the way), then deletes deepest first, creations, transfers. */
        private val executionOrder = compareBy<PushbackItem>(
            {
                when (it.action) {
                    PushbackAction.CONFLICT -> 0
                    PushbackAction.DELETE_REMOTE, PushbackAction.DELETE_LOCAL -> 1
                    PushbackAction.DELETE_REMOTE_DIR, PushbackAction.DELETE_LOCAL_DIR -> 2
                    PushbackAction.CREATE_REMOTE_DIR, PushbackAction.CREATE_LOCAL_DIR -> 3
                    PushbackAction.UPLOAD_NEW, PushbackAction.UPLOAD_MODIFIED, PushbackAction.PULL -> 4
                }
            },
            {
                when (it.action) {
                    PushbackAction.DELETE_REMOTE_DIR, PushbackAction.DELETE_LOCAL_DIR -> -it.path.count { c -> c == '/' }
                    else -> it.path.count { c -> c == '/' }
                }
            },
            { it.path },
        )

        /** Syncthing's naming: `name.sync-conflict-<UTC date>-<time>-rikkihub.ext` (a leading-dot name is all extension). */
        fun conflictName(rel: String, nowMs: Long, attempt: Int = 0): String {
            val dir = rel.substringBeforeLast('/', "")
            val name = rel.substringAfterLast('/')
            val dot = name.lastIndexOf('.')
            val stem = if (dot >= 0) name.substring(0, dot) else name
            val ext = if (dot >= 0) name.substring(dot) else ""
            val suffix = if (attempt == 0) "" else "-$attempt"
            val conflict = "$stem.sync-conflict-${CONFLICT_TIME.format(Instant.ofEpochMilli(nowMs))}-rikkihub$suffix$ext"
            return if (dir.isEmpty()) conflict else "$dir/$conflict"
        }

        private fun isTransferTemp(name: String) = name.startsWith(".l2s.") || name.startsWith(".rikkihub-tmp-")

        private fun attrsMtime(attrs: SftpATTRS): Long = attrs.mTime.toLong() and 0xffffffffL

        private fun isNoSpace(e: IOException): Boolean =
            generateSequence<Throwable>(e) { it.cause }.any { it.message?.contains("ENOSPC") == true || it.message?.contains("No space left") == true }

        private fun moveReplacing(tmp: File, dest: File) {
            dest.parentFile?.mkdirs()
            try {
                Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: IOException) {
                Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }

        private fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered(64 * 1024).use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
    }
}

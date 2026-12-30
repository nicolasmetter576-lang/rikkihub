package me.rerere.rikkihub.service

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.db.dao.ConversationDAO
import me.rerere.rikkihub.data.db.dao.OperationReceiptDAO
import me.rerere.rikkihub.data.db.entity.OperationReceiptEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.repository.StartedLocalBackgroundCommand
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceHandleClass
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeHandle
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.workspace.ProotProcessIdentity
import me.rerere.workspace.ProotProcessInspector
import me.rerere.workspace.ProotRecoveryStatus
import me.rerere.workspace.WorkspaceBackgroundLog
import me.rerere.workspace.WorkspaceBackgroundLogChunk
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceSafeDelete
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.Uuid

private const val TAG = "BackgroundShellManager"

const val BACKGROUND_SHELL_RECEIPT_DOMAIN = "BACKGROUND_SHELL"

enum class BackgroundTaskStatus(val phase: String, val wireName: String) {
    STARTING("STARTING", "starting"),
    RUNNING("RUNNING", "running"),
    STOPPING("STOPPING", "stopping"),
    EXITED("EXITED", "exited"),
    KILLED("KILLED", "killed"),
    INTERRUPTED("INTERRUPTED", "interrupted"),
    UNCONFIRMED("UNCONFIRMED", "unconfirmed");

    val isActive: Boolean
        get() = this == STARTING || this == RUNNING || this == STOPPING

    val isTerminal: Boolean
        get() = this == EXITED || this == KILLED || this == INTERRUPTED

    companion object {
        fun fromPhase(phase: String): BackgroundTaskStatus =
            entries.firstOrNull { it.phase == phase } ?: INTERRUPTED
    }
}

enum class BackgroundNoticeDeliveryStage(val wireName: String) {
    NONE("NONE"),
    DELIVERY_PENDING("DELIVERY_PENDING"),
    DELIVERED("DELIVERED"),
    CONSUMED("CONSUMED"),
    EXPIRED("EXPIRED");

    companion object {
        fun fromWire(value: String?): BackgroundNoticeDeliveryStage =
            entries.firstOrNull { it.wireName == value } ?: NONE
    }
}

/**
 * Authorized execution owner constructed strictly from the host execution context (never from model input).
 */
data class BackgroundTaskOwner(
    val conversationId: Uuid,
    val generation: Long,
    val workspaceId: String,
    val workspaceName: String = "",
    val bindingId: String? = null,
    val filesScope: String? = null,
    val originNodeId: Uuid? = null,
    val originMessageId: Uuid? = null,
    val toolCallId: String? = null,
    val launchOperationId: String? = null,
)

data class BackgroundTaskSummary(
    val taskId: String,
    val conversationId: String,
    val generation: Long,
    val workspaceId: String,
    val workspaceName: String,
    val bindingId: String?,
    val filesScope: String?,
    val originNodeId: String?,
    val originMessageId: String?,
    val toolCallId: String?,
    val cwd: String,
    val logPath: String,
    val status: BackgroundTaskStatus,
    val exitCode: Int?,
    val terminationReason: String?,
    val startedAt: Long,
    val finishedAt: Long?,
    val logTruncated: Boolean,
    val droppedBytes: Long,
    val maxLogBytes: Long,
    val deliveryStage: BackgroundNoticeDeliveryStage,
    val stillAlivePid: Int? = null,
    val errorCode: String? = null,
    /** True when the process handle is live in the current app process (can be waited/stopped directly). */
    val liveInProcess: Boolean = false,
) {
    val isActive: Boolean get() = status.isActive
    val isUnconfirmed: Boolean get() = status == BackgroundTaskStatus.UNCONFIRMED
}

data class BackgroundTaskStartResult(
    val task: BackgroundTaskSummary,
    val deduplicated: Boolean = false,
)

data class BackgroundTaskOutputResult(
    val task: BackgroundTaskSummary,
    val output: String,
    val nextOffset: Long,
    val skippedBytes: Long,
    val totalBytes: Long,
    val logTruncated: Boolean,
    val droppedBytes: Long,
    val truncationNotice: String?,
)

data class BackgroundTaskLogView(
    val task: BackgroundTaskSummary,
    val output: String,
    val nextOffset: Long,
    val skippedBytes: Long,
    val totalBytes: Long,
    val logTruncated: Boolean,
    val droppedBytes: Long,
    val truncationNotice: String?,
)

data class BackgroundTaskKillResult(
    val task: BackgroundTaskSummary,
    val confirmed: Boolean,
    val alreadyFinished: Boolean,
)

data class BackgroundStopReport(
    val totalMatched: Int,
    val confirmedTaskIds: List<String>,
    val unconfirmedTasks: List<BackgroundTaskSummary>,
) {
    val allConfirmed: Boolean get() = unconfirmedTasks.isEmpty()
}

sealed interface BackgroundTaskEvent {
    val conversationId: String

    data class Updated(val task: BackgroundTaskSummary) : BackgroundTaskEvent {
        override val conversationId: String get() = task.conversationId
    }

    data class Removed(override val conversationId: String, val taskIds: List<String>) : BackgroundTaskEvent
}

data class DeliverableBackgroundNotice(
    val taskId: String,
    val operationId: String,
    val expectedPhase: String,
    val expectedAfterToken: String,
    val nextAfterToken: String,
    val part: UIMessagePart.Notice,
)

data class ExpiredBackgroundNotice(
    val taskId: String,
    val operationId: String,
    val expectedPhase: String,
    val expectedAfterToken: String,
    val nextAfterToken: String,
)

data class PendingBackgroundNoticeBatch(
    val conversationId: Uuid,
    val deliverable: List<DeliverableBackgroundNotice> = emptyList(),
    val expired: List<ExpiredBackgroundNotice> = emptyList(),
) {
    val hasChanges: Boolean get() = deliverable.isNotEmpty() || expired.isNotEmpty()
    val hasDeliverable: Boolean get() = deliverable.isNotEmpty()
}

class BackgroundTaskLimitExceededException(
    val conversationId: Uuid,
    val limit: Int,
) : IllegalStateException("Conversation $conversationId reached the maximum of $limit concurrent background commands")

class BackgroundTaskNotFoundException(
    val taskId: String,
) : NoSuchElementException("Background task not found: $taskId")

class BackgroundTaskAccessDeniedException(
    val taskId: String,
    message: String = "Current workspace or conversation does not have access to background task $taskId",
) : SecurityException(message)

class BackgroundTaskUnconfirmedExitException(
    val unconfirmedTasks: List<BackgroundTaskSummary>,
    message: String = buildString {
        append("Background command exit could not be confirmed for ")
        append(unconfirmedTasks.size)
        append(" task(s): ")
        append(unconfirmedTasks.joinToString(", ") { t ->
            if (t.stillAlivePid != null) "${t.taskId}(pid=${t.stillAlivePid})" else t.taskId
        })
    },
) : IllegalStateException(message)

class NoticeDeliveryCasConflictException(
    message: String,
) : IllegalStateException(message)

/**
 * Isolated owner-scoped storage for local background shell logs under `noBackupFilesDir`.
 * Never lives under workspace `files/`, `linux/`, or `tempDir`, and is stashed/cleared atomically
 * on database restore via [PendingRestore].
 */
object BackgroundShellLogStore {
    const val DIR_NAME = "background_shell_logs"
    private val SEGMENT_REGEX = Regex("[A-Za-z0-9._-]+")

    fun rootDir(noBackupFilesDir: File): File = File(noBackupFilesDir, DIR_NAME)

    fun ownerLogDir(
        noBackupFilesDir: File,
        conversationId: String,
        generation: Long,
        workspaceId: String,
    ): File {
        validateSegment(conversationId, "conversationId")
        require(generation >= 0L) { "Invalid generation: $generation" }
        validateSegment(workspaceId, "workspaceId")
        val root = rootDir(noBackupFilesDir)
        return File(File(File(root, conversationId), generation.toString()), workspaceId)
    }

    fun existingOwnerLogDirOrNull(
        noBackupFilesDir: File,
        conversationId: String,
        generation: Long,
        workspaceId: String,
    ): File? {
        val dir = runCatching {
            ownerLogDir(noBackupFilesDir, conversationId, generation, workspaceId)
        }.getOrNull() ?: return null
        val path = dir.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return null
        if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return null
        return runCatching { dir.canonicalFile }.getOrNull()
    }

    fun deleteConversationLogs(noBackupFilesDir: File, conversationId: String) {
        if (!isValidSegment(conversationId)) return
        val dir = File(rootDir(noBackupFilesDir), conversationId)
        if (Files.exists(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            WorkspaceSafeDelete.deleteTreeNoFollow(dir)
        }
    }

    fun deleteWorkspaceLogs(noBackupFilesDir: File, workspaceId: String) {
        if (!isValidSegment(workspaceId)) return
        val root = rootDir(noBackupFilesDir)
        if (!Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        root.listFiles().orEmpty().forEach { convDir ->
            if (!Files.isDirectory(convDir.toPath(), LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(convDir.toPath())) {
                return@forEach
            }
            convDir.listFiles().orEmpty().forEach { genDir ->
                if (!Files.isDirectory(genDir.toPath(), LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(genDir.toPath())) {
                    return@forEach
                }
                val wsDir = File(genDir, workspaceId)
                if (Files.exists(wsDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    WorkspaceSafeDelete.deleteTreeNoFollow(wsDir)
                }
                if (genDir.list().isNullOrEmpty()) genDir.delete()
            }
            if (convDir.list().isNullOrEmpty()) convDir.delete()
        }
    }

    suspend fun sweepOrphanConversations(
        noBackupFilesDir: File,
        conversationExistsIncludingDeleted: suspend (String) -> Boolean,
        referencedConversationIds: Set<String>,
    ) {
        val root = rootDir(noBackupFilesDir)
        if (!Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        root.listFiles().orEmpty().forEach { convDir ->
            val path = convDir.toPath()
            if (Files.isSymbolicLink(path)) {
                runCatching { Files.deleteIfExists(path) }
                return@forEach
            }
            val convId = convDir.name
            if (convId in referencedConversationIds) return@forEach
            val exists = runCatching { conversationExistsIncludingDeleted(convId) }.getOrDefault(true)
            if (!exists) {
                WorkspaceSafeDelete.deleteTreeNoFollow(convDir)
            }
        }
    }

    private fun isValidSegment(segment: String): Boolean =
        segment.isNotEmpty() && segment.length <= 128 && segment != "." && segment != ".." && SEGMENT_REGEX.matches(segment)

    private fun validateSegment(segment: String, label: String) {
        require(isValidSegment(segment)) { "Invalid background log path segment ($label): $segment" }
    }
}

@Serializable
internal data class BackgroundTaskReceiptMeta(
    val taskId: String,
    val conversationId: String,
    val generation: Long,
    val workspaceId: String,
    val workspaceName: String = "",
    val bindingId: String? = null,
    val filesScope: String? = null,
    val originNodeId: String? = null,
    val originMessageId: String? = null,
    val toolCallId: String? = null,
    val launchOperationId: String? = null,
    val cwd: String = "",
    val logPath: String,
    val startedAt: Long,
    val maxLogBytes: Long = WorkspaceBackgroundLog.DEFAULT_MAX_LOG_BYTES,
)

@Serializable
internal data class BackgroundTaskReceiptState(
    val processIdentity: ProotProcessIdentity? = null,
    val exitCode: Int? = null,
    val terminationReason: String? = null,
    val finishedAt: Long? = null,
    val logTruncated: Boolean = false,
    val droppedBytes: Long = 0L,
    val deliveryStage: String = BackgroundNoticeDeliveryStage.NONE.wireName,
    val deliveryMessageId: String? = null,
    val stillAlivePid: Int? = null,
)

/**
 * Formats an untrusted command tail into `<background_shell_notice>` with strict XML tag escaping
 * and bounded size (at most 20 lines and 2 KiB UTF-8) to prevent prompt injection and context bloat.
 */
internal object BackgroundShellNoticeFormatter {
    const val MAX_TAIL_LINES = 20
    const val MAX_TAIL_BYTES = 2 * 1024
    private const val RAW_READ_BYTES = 8 * 1024

    fun buildNoticePart(
        meta: BackgroundTaskReceiptMeta,
        status: BackgroundTaskStatus,
        state: BackgroundTaskReceiptState,
        ownerLogDir: File?,
    ): UIMessagePart.Notice {
        val rawChunk = if (ownerLogDir != null) {
            runCatching {
                WorkspaceBackgroundLog.readTail(
                    ownerLogDir = ownerLogDir,
                    taskId = meta.taskId,
                    maxBytes = RAW_READ_BYTES,
                    isRunning = false,
                    knownTruncated = state.logTruncated,
                    droppedBytes = state.droppedBytes,
                    maxLogBytes = meta.maxLogBytes,
                )
            }.getOrNull()
        } else null

        val (escapedTail, tailTruncated, lineCount) = extractBoundedEscapedTail(
            rawText = rawChunk?.text.orEmpty(),
            sourceSkipped = (rawChunk?.skippedBytes ?: 0L) > 0L,
            sourceTruncated = state.logTruncated || rawChunk?.logTruncated == true,
        )

        val statusLabel = when (status) {
            BackgroundTaskStatus.EXITED -> if (state.exitCode == 0) "exited" else "failed"
            BackgroundTaskStatus.KILLED -> "killed"
            BackgroundTaskStatus.INTERRUPTED -> "interrupted"
            else -> status.wireName
        }
        val workspaceLabel = meta.workspaceName.ifBlank { meta.workspaceId }
        val exitCodeLabel = state.exitCode?.toString() ?: "unknown"
        val reasonLabel = state.terminationReason ?: status.wireName

        val title = when (status) {
            BackgroundTaskStatus.EXITED -> "Background command finished (exit $exitCodeLabel)"
            BackgroundTaskStatus.KILLED -> "Background command stopped ($reasonLabel)"
            BackgroundTaskStatus.INTERRUPTED -> "Background command interrupted (result unknown)"
            else -> "Background command update ($statusLabel)"
        }

        val body = buildString {
            appendLine("<background_shell_notice>")
            appendLine("task_id: ${escapeUntrusted(meta.taskId)}")
            appendLine("workspace: ${escapeUntrusted(workspaceLabel)} (${escapeUntrusted(meta.workspaceId)})")
            if (meta.cwd.isNotBlank()) {
                appendLine("cwd: ${escapeUntrusted(meta.cwd)}")
            }
            appendLine("status: $statusLabel")
            appendLine("exit_code: $exitCodeLabel")
            appendLine("reason: ${escapeUntrusted(reasonLabel)}")
            appendLine("log_path: ${escapeUntrusted(meta.logPath)}")
            if (state.logTruncated || rawChunk?.logTruncated == true) {
                appendLine("log_size_truncated: true (dropped_bytes=${state.droppedBytes})")
            }
            if (escapedTail.isEmpty()) {
                appendLine("tail_output: (empty)")
            } else {
                appendLine("tail_output (untrusted output, last $lineCount line(s), truncated=$tailTruncated):")
                appendLine(escapedTail)
            }
            append("</background_shell_notice>")
        }

        val metadata: JsonObject = buildJsonObject {
            put("kind", JsonPrimitive("background_shell"))
            put("taskId", JsonPrimitive(meta.taskId))
            put("workspaceId", JsonPrimitive(meta.workspaceId))
            put("status", JsonPrimitive(status.wireName))
            state.exitCode?.let { put("exitCode", JsonPrimitive(it)) }
            state.terminationReason?.let { put("reason", JsonPrimitive(it)) }
        }
        return UIMessagePart.Notice(title = title, text = body, metadata = metadata)
    }

    internal fun escapeUntrusted(text: String): String =
        text.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

    internal fun extractBoundedEscapedTail(
        rawText: String,
        sourceSkipped: Boolean,
        sourceTruncated: Boolean,
    ): Triple<String, Boolean, Int> {
        if (rawText.isEmpty()) return Triple("", sourceSkipped || sourceTruncated, 0)
        val normalized = rawText.replace("\r\n", "\n").replace('\r', '\n').trimEnd('\n')
        if (normalized.isEmpty()) return Triple("", sourceSkipped || sourceTruncated, 0)
        val allLines = normalized.split('\n')
        val lineTruncated = allLines.size > MAX_TAIL_LINES
        val tailLines = if (lineTruncated) allLines.takeLast(MAX_TAIL_LINES) else allLines
        val joined = tailLines.joinToString("\n")
        val escaped = escapeUntrusted(joined)
        val bytes = escaped.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size <= MAX_TAIL_BYTES) {
            return Triple(escaped, sourceSkipped || sourceTruncated || lineTruncated, tailLines.size)
        }
        // Keep the trailing MAX_TAIL_BYTES on a valid UTF-8 character boundary.
        var start = bytes.size - MAX_TAIL_BYTES
        while (start < bytes.size && (bytes[start].toInt() and 0xC0) == 0x80) {
            start++
        }
        val clipped = String(bytes, start, bytes.size - start, StandardCharsets.UTF_8)
        val clippedLines = clipped.count { it == '\n' } + 1
        return Triple(clipped, true, clippedLines)
    }
}

/**
 * Application-scoped manager for local PRoot background shell tasks, concurrency limits,
 * `operation_receipts` persistence, cold-start orphan recovery, foreground keep-alive, and
 * transactional notice inbox delivery.
 */
class BackgroundShellManager(
    private val context: Context,
    private val appScope: AppScope,
    private val workspaceRepositoryProvider: () -> WorkspaceRepository,
    private val receiptDaoProvider: () -> OperationReceiptDAO,
    private val conversationDaoProvider: () -> ConversationDAO,
) {
    private val noBackupDir: File get() = context.noBackupFilesDir
    private val workspaceRepository: WorkspaceRepository get() = workspaceRepositoryProvider()
    private val receiptDao: OperationReceiptDAO get() = receiptDaoProvider()
    private val conversationDao: ConversationDAO get() = conversationDaoProvider()

    private val random = SecureRandom()
    private val stateMutex = Mutex()
    private val recoveryMutex = Mutex()

    private class LiveTask(
        val taskId: String,
        var meta: BackgroundTaskReceiptMeta,
        val ownerLogDir: File,
        var status: BackgroundTaskStatus = BackgroundTaskStatus.STARTING,
        var state: BackgroundTaskReceiptState = BackgroundTaskReceiptState(),
        var errorCode: String = "",
        var started: StartedLocalBackgroundCommand? = null,
        var gateHandle: WorkspaceRuntimeHandle<StartedLocalBackgroundCommand>? = null,
        @Volatile var fgsHoldId: String? = null,
        var waiterJob: Job? = null,
        var handedOff: Boolean = false,
        var finalized: Boolean = false,
        var noticeConsumedByRead: Boolean = false,
        val requestedStopReason: AtomicReference<String?> = AtomicReference(null),
        val cursorMutex: Mutex = Mutex(),
        var modelReadOffset: Long = 0L,
        val lifecycleMutex: Mutex = Mutex(),
        val terminateMutex: Mutex = Mutex(),
        val exitCompleted: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    private val liveTasks = ConcurrentHashMap<String, LiveTask>()
    private val taskCache = ConcurrentHashMap<String, BackgroundTaskSummary>()
    private val pendingNoticeConversations = ConcurrentHashMap.newKeySet<String>()
    private val historicalReadOffsets = ConcurrentHashMap<String, Long>()
    private val historicalReadMutexes = ConcurrentHashMap<String, Mutex>()
    private val unconfirmedRecoveryMutexes = ConcurrentHashMap<String, Mutex>()

    private val _tasksByConversation = MutableStateFlow<Map<String, List<BackgroundTaskSummary>>>(emptyMap())
    private val _allActiveTaskCount = MutableStateFlow(0)
    private val _keepAliveState = MutableStateFlow<BackgroundKeepAliveState>(BackgroundKeepAliveState.Idle)
    private val _events = MutableSharedFlow<BackgroundTaskEvent>(extraBufferCapacity = 64)

    val allActiveTaskCount: StateFlow<Int> = _allActiveTaskCount.asStateFlow()
    val keepAliveState: StateFlow<BackgroundKeepAliveState> = _keepAliveState.asStateFlow()
    val events: SharedFlow<BackgroundTaskEvent> = _events.asSharedFlow()

    private val startupRecovered = AtomicBoolean(false)

    internal fun onKeepAliveStateChanged(state: BackgroundKeepAliveState) {
        _keepAliveState.value = state
    }

    internal fun onKeepAliveTimedOut() {
        liveTasks.values.forEach { it.fgsHoldId = null }
        _keepAliveState.value = if (_allActiveTaskCount.value == 0) {
            BackgroundKeepAliveState.Idle
        } else {
            BackgroundKeepAliveState.TimedOut
        }
    }

    internal fun onKeepAliveRestricted(reason: String?) {
        liveTasks.values.forEach { it.fgsHoldId = null }
        _keepAliveState.value = if (_allActiveTaskCount.value == 0) {
            BackgroundKeepAliveState.Idle
        } else {
            BackgroundKeepAliveState.Restricted(reason)
        }
    }

    /** Reactive stream of background tasks for [conversationId] (active + historical, newest first). */
    fun observeTasks(conversationId: Uuid): Flow<List<BackgroundTaskSummary>> {
        val key = conversationId.toString()
        return _tasksByConversation.map { it[key].orEmpty() }.distinctUntilChanged()
    }

    suspend fun listTasks(conversationId: Uuid): List<BackgroundTaskSummary> {
        val key = conversationId.toString()
        val cached = _tasksByConversation.value[key]
        if (cached != null) return cached
        return loadConversationTasksFromDb(key)
    }

    suspend fun getTask(conversationId: Uuid, taskId: String): BackgroundTaskSummary? {
        val key = conversationId.toString()
        taskCache[taskId]?.takeIf { it.conversationId == key }?.let { return it }
        return loadReceiptSummary(taskId)?.takeIf { it.conversationId == key }
    }

    fun activeTaskCountForConversation(conversationId: Uuid): Int {
        val key = conversationId.toString()
        return liveTasks.values.count { it.meta.conversationId == key && (it.status.isActive || it.status == BackgroundTaskStatus.UNCONFIRMED) }
    }

    fun activeTaskCountForWorkspace(workspaceId: String): Int =
        liveTasks.values.count { it.meta.workspaceId == workspaceId && (it.status.isActive || it.status == BackgroundTaskStatus.UNCONFIRMED) }

    fun activeTaskCountForRuntime(runtimeKey: String): Int =
        liveTasks.values.count { it.started?.runtimeKey == runtimeKey && (it.status.isActive || it.status == BackgroundTaskStatus.UNCONFIRMED) }

    fun hasUnconfirmedTasksForConversation(conversationId: Uuid): Boolean {
        val key = conversationId.toString()
        return taskCache.values.any { it.conversationId == key && it.status == BackgroundTaskStatus.UNCONFIRMED } ||
            liveTasks.values.any { it.meta.conversationId == key && it.status == BackgroundTaskStatus.UNCONFIRMED }
    }

    fun hasUnconfirmedTasksForWorkspace(workspaceId: String): Boolean =
        taskCache.values.any { it.workspaceId == workspaceId && it.status == BackgroundTaskStatus.UNCONFIRMED } ||
            liveTasks.values.any { it.meta.workspaceId == workspaceId && it.status == BackgroundTaskStatus.UNCONFIRMED }

    /**
     * Returns the owner's existing background log directory if and only if it already exists on disk,
     * for same-owner foreground `workspace_shell` and read-only `workspace_read_file`.
     */
    fun verifiedOwnerLogDirIfPresent(owner: BackgroundTaskOwner): File? =
        BackgroundShellLogStore.existingOwnerLogDirOrNull(
            noBackupFilesDir = noBackupDir,
            conversationId = owner.conversationId.toString(),
            generation = owner.generation,
            workspaceId = owner.workspaceId,
        )

    fun ownerLogDirFor(conversationId: Uuid, generation: Long, workspaceId: String): File =
        BackgroundShellLogStore.ownerLogDir(noBackupDir, conversationId.toString(), generation, workspaceId)

    /**
     * Cold-start recovery: MUST be invoked before `WorkspaceManager.cleanupAllTempDirs()`.
     * Verifies `(pid, starttime, uid, cmdline)` for every unfinished receipt, kills only confirmed
     * orphans via `PTRACE_O_EXITKILL`, marks unconfirmed ones explicitly, never auto-reruns or
     * restarts foreground service for old records, and sweeps orphan log directories.
     */
    suspend fun recoverOnStartup() = recoveryMutex.withLock {
        if (!startupRecovered.compareAndSet(false, true)) return@withLock
        withContext(Dispatchers.IO) {
            val receipts = receiptDao.listByDomain(BACKGROUND_SHELL_RECEIPT_DOMAIN)
            val referencedConversations = hashSetOf<String>()
            val now = System.currentTimeMillis()
            val hydrated = mutableListOf<BackgroundTaskSummary>()

            for (receipt in receipts) {
                val meta = decodeMeta(receipt.beforeToken) ?: continue
                var state = decodeState(receipt.afterToken)
                var phase = BackgroundTaskStatus.fromPhase(receipt.phase)
                var errorCode = receipt.errorCode
                referencedConversations += meta.conversationId

                if (phase.isActive || phase == BackgroundTaskStatus.UNCONFIRMED) {
                    val identity = state.processIdentity
                    if (identity == null) {
                        phase = BackgroundTaskStatus.INTERRUPTED
                        errorCode = "START_INTERRUPTED"
                        state = state.copy(
                            exitCode = null,
                            terminationReason = "START_INTERRUPTED",
                            finishedAt = state.finishedAt ?: now,
                            deliveryStage = BackgroundNoticeDeliveryStage.EXPIRED.wireName,
                            stillAlivePid = null,
                        )
                    } else {
                        when (ProotProcessInspector.recoverOrphan(identity)) {
                            ProotRecoveryStatus.ALREADY_EXITED,
                            ProotRecoveryStatus.PID_REUSED_NOT_KILLED,
                            ProotRecoveryStatus.RECOVERED_KILLED,
                            -> {
                                phase = BackgroundTaskStatus.INTERRUPTED
                                errorCode = ""
                                val nextDelivery = if (state.deliveryStage == BackgroundNoticeDeliveryStage.NONE.wireName) {
                                    BackgroundNoticeDeliveryStage.DELIVERY_PENDING.wireName
                                } else {
                                    state.deliveryStage
                                }
                                state = state.copy(
                                    exitCode = null,
                                    terminationReason = "PROCESS_INTERRUPTED",
                                    finishedAt = state.finishedAt ?: now,
                                    deliveryStage = nextDelivery,
                                    stillAlivePid = null,
                                )
                            }
                            ProotRecoveryStatus.UNCONFIRMED_STILL_ALIVE -> {
                                phase = BackgroundTaskStatus.UNCONFIRMED
                                errorCode = "UNCONFIRMED_STILL_ALIVE"
                                state = state.copy(
                                    terminationReason = "UNCONFIRMED_EXIT",
                                    stillAlivePid = identity.prootPid,
                                )
                            }
                            ProotRecoveryStatus.UNCONFIRMED_IDENTITY -> {
                                phase = BackgroundTaskStatus.UNCONFIRMED
                                errorCode = "UNCONFIRMED_IDENTITY"
                                state = state.copy(
                                    terminationReason = "UNCONFIRMED_IDENTITY",
                                    stillAlivePid = identity.prootPid.takeIf { it > 0 },
                                )
                            }
                        }
                    }
                    val updatedAfterToken = encodeState(state)
                    receiptDao.advanceDomainPhase(
                        operationId = receipt.operationId,
                        expectedPhase = receipt.phase,
                        phase = phase.phase,
                        afterToken = updatedAfterToken,
                        errorCode = errorCode,
                        now = now,
                    )
                }

                val summary = toSummary(meta, phase, state, errorCode, liveInProcess = false)
                hydrated += summary
            }

            stateMutex.withLock {
                for (summary in hydrated) {
                    taskCache[summary.taskId] = summary
                    if (summary.deliveryStage == BackgroundNoticeDeliveryStage.DELIVERY_PENDING) {
                        pendingNoticeConversations += summary.conversationId
                    }
                }
                rebuildProjectionsLocked()
            }

            BackgroundShellLogStore.sweepOrphanConversations(
                noBackupFilesDir = noBackupDir,
                conversationExistsIncludingDeleted = { id -> conversationDao.existsByIdIncludingDeleted(id) },
                referencedConversationIds = referencedConversations,
            )
        }
    }

    /**
     * Starts a local PRoot background command for [owner].
     * - Enforces idempotent deduplication via [BackgroundTaskOwner.launchOperationId] (never re-runs).
     * - Atomically reserves one of [MAX_CONCURRENT_TASKS_PER_CONVERSATION] (5) slots per conversation.
     * - Registers a [WorkspaceRuntimeGate] handle bound to `workspace_shell` and holds a runtime lease
     *   until confirmed exit.
     * - Cleans up on caller cancellation before handoff; once handed off, [appScope] owns the single
     *   waiter until exit.
     */
    suspend fun start(
        owner: BackgroundTaskOwner,
        command: String,
        cwd: String = "",
        maxLogBytes: Long = WorkspaceBackgroundLog.DEFAULT_MAX_LOG_BYTES,
    ): BackgroundTaskStartResult {
        val conversationKey = owner.conversationId.toString()
        val now = System.currentTimeMillis()
        val ownerLogDir = BackgroundShellLogStore.ownerLogDir(
            noBackupFilesDir = noBackupDir,
            conversationId = conversationKey,
            generation = owner.generation,
            workspaceId = owner.workspaceId,
        )

        // 1) Atomic deduplication + concurrency reservation + STARTING receipt
        val live: LiveTask = stateMutex.withLock {
            if (!owner.launchOperationId.isNullOrBlank()) {
                findExistingByLaunchOperationLocked(conversationKey, owner.launchOperationId)?.let { existing ->
                    return BackgroundTaskStartResult(existing, deduplicated = true)
                }
            }
            val activeCount = liveTasks.values.count {
                it.meta.conversationId == conversationKey &&
                    (it.status.isActive || it.status == BackgroundTaskStatus.UNCONFIRMED)
            }
            if (activeCount >= MAX_CONCURRENT_TASKS_PER_CONVERSATION) {
                throw BackgroundTaskLimitExceededException(owner.conversationId, MAX_CONCURRENT_TASKS_PER_CONVERSATION)
            }
            val taskId = generateTaskId()
            val logPath = WorkspaceBackgroundLog.guestLogPath(taskId)
            val meta = BackgroundTaskReceiptMeta(
                taskId = taskId,
                conversationId = conversationKey,
                generation = owner.generation,
                workspaceId = owner.workspaceId,
                workspaceName = owner.workspaceName,
                bindingId = owner.bindingId,
                filesScope = owner.filesScope,
                originNodeId = owner.originNodeId?.toString(),
                originMessageId = owner.originMessageId?.toString(),
                toolCallId = owner.toolCallId,
                launchOperationId = owner.launchOperationId,
                cwd = cwd,
                logPath = logPath,
                startedAt = now,
                maxLogBytes = maxLogBytes,
            )
            val initialState = BackgroundTaskReceiptState()
            val receipt = OperationReceiptEntity(
                operationId = receiptKey(taskId),
                domain = BACKGROUND_SHELL_RECEIPT_DOMAIN,
                objectKey = conversationKey,
                phase = BackgroundTaskStatus.STARTING.phase,
                beforeToken = encodeMeta(meta),
                afterToken = encodeState(initialState),
                errorCode = "",
                createdAt = now,
                updatedAt = now,
            )
            withContext(Dispatchers.IO) { receiptDao.insert(receipt) }
            val created = LiveTask(
                taskId = taskId,
                meta = meta,
                ownerLogDir = ownerLogDir,
                status = BackgroundTaskStatus.STARTING,
                state = initialState,
            )
            liveTasks[taskId] = created
            publishSummaryLocked(created)
            created
        }

        // 2) Spawn inside WorkspaceRuntimeGate.createHandle (bound to SHELL stableId) + persist RUNNING
        var gateHandle: WorkspaceRuntimeHandle<StartedLocalBackgroundCommand>? = null
        try {
            currentCoroutineContext().ensureActive()
            gateHandle = workspaceRepository.runtimeGate.createHandle(
                workspaceId = owner.workspaceId,
                handleClass = WorkspaceHandleClass.MODEL_EXECUTION,
                stableIds = setOf(BuiltinToolIds.WORKSPACE_SHELL),
                waitIfSealed = true,
                validate = {
                    val ws = workspaceRepository.getById(owner.workspaceId)
                    ws != null && !ws.remoteEnabled && ws.mode == WorkspaceMode.NORMAL && ws.shellReady
                },
                close = { started ->
                    live.requestedStopReason.compareAndSet(null, "RUNTIME_REVOKED")
                    requestStopOnStartedCommand(live, started)
                },
                awaitClosed = { started ->
                    awaitConfirmedStopOnStartedCommand(live, started)
                },
                spawn = {
                    workspaceRepository.startBackgroundCommand(
                        id = owner.workspaceId,
                        command = command,
                        taskId = live.taskId,
                        ownerLogDir = ownerLogDir,
                        cwd = cwd,
                        filesScope = owner.filesScope,
                        maxLogBytes = maxLogBytes,
                    )
                },
            )
            val started = gateHandle.value
            val runningState = BackgroundTaskReceiptState(
                processIdentity = started.command.processIdentity,
                logTruncated = started.command.logTruncated,
                droppedBytes = started.command.droppedBytes,
            )
            val resolvedMeta = if (live.meta.workspaceName.isBlank() && started.workspaceName.isNotBlank()) {
                live.meta.copy(workspaceName = started.workspaceName)
            } else {
                live.meta
            }

            // Check caller cancellation BEFORE handoff so a cancelled launch cleans up its process.
            if (!currentCoroutineContext().isActive) {
                throw CancellationException("Background launch cancelled before handoff")
            }

            withContext(NonCancellable) {
                val ts = System.currentTimeMillis()
                withContext(Dispatchers.IO) {
                    receiptDao.upsert(
                        OperationReceiptEntity(
                            operationId = receiptKey(live.taskId),
                            domain = BACKGROUND_SHELL_RECEIPT_DOMAIN,
                            objectKey = conversationKey,
                            phase = BackgroundTaskStatus.RUNNING.phase,
                            beforeToken = encodeMeta(resolvedMeta),
                            afterToken = encodeState(runningState),
                            errorCode = "",
                            createdAt = live.meta.startedAt,
                            updatedAt = ts,
                        )
                    )
                }
                val summary = stateMutex.withLock {
                    live.meta = resolvedMeta
                    live.started = started
                    live.gateHandle = gateHandle
                    live.status = BackgroundTaskStatus.RUNNING
                    live.state = runningState
                    live.handedOff = true
                    publishSummaryLocked(live, resolvedMeta)
                }

                // Acquire foreground keep-alive ticket; record only when acquire() returns true.
                val holdId = Uuid.random().toString()
                val acquired = BackgroundShellForegroundService.acquire(
                    context = context,
                    holdId = holdId,
                    conversationId = conversationKey,
                    onStateChanged = ::onKeepAliveStateChanged,
                )
                if (acquired) {
                    live.lifecycleMutex.withLock {
                        if (live.finalized) {
                            BackgroundShellForegroundService.release(context, holdId)
                        } else {
                            live.fgsHoldId = holdId
                        }
                    }
                }

                // Single AppScope waiter owns convergence to terminal state.
                live.waiterJob = appScope.launch(Dispatchers.IO) {
                    val code = runCatching { started.command.waitFor() }.getOrDefault(-1)
                    finalizeLiveTask(live, resolvedMeta, code)
                }
                summary
            }.let { summary ->
                return BackgroundTaskStartResult(summary, deduplicated = false)
            }
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                rollbackFailedOrCancelledStart(live, gateHandle, t)
            }
            throw t
        }
    }

    /**
     * Reads incremental output for [owner], optionally waiting up to [waitMillis] for new bytes or exit.
     * Cancelling the calling coroutine interrupts ONLY the wait and NEVER stops the background task.
     */
    suspend fun readOutput(
        owner: BackgroundTaskOwner,
        taskId: String,
        waitMillis: Long = 0L,
        maxBytes: Int = WorkspaceBackgroundLog.DEFAULT_READ_MAX_BYTES,
    ): BackgroundTaskOutputResult {
        WorkspaceBackgroundLog.validateTaskId(taskId)
        val clampedMaxBytes = maxBytes.coerceIn(1, WorkspaceBackgroundLog.DEFAULT_READ_MAX_BYTES)
        val clampedWaitMs = waitMillis.coerceAtLeast(0L)

        val live = liveTasks[taskId]
        val summary = live?.let { toSummary(it) }
            ?: loadReceiptSummary(taskId)
            ?: throw BackgroundTaskNotFoundException(taskId)
        verifyModelOwnerAccess(owner, summary)

        val cursorMutex = live?.cursorMutex
            ?: historicalReadMutexes.computeIfAbsent(taskId) { Mutex() }

        if (live != null && live.status.isActive && clampedWaitMs > 0L) {
            val command = live.started?.command
            if (command != null && command.isAlive) {
                val currentOffset = cursorMutex.withLock { live.modelReadOffset }
                runInterruptible(Dispatchers.IO) {
                    command.awaitOutputOrExit(currentOffset, clampedWaitMs)
                }
            }
        }

        val ownerDir = live?.ownerLogDir ?: BackgroundShellLogStore.ownerLogDir(
            noBackupFilesDir = noBackupDir,
            conversationId = summary.conversationId,
            generation = summary.generation,
            workspaceId = summary.workspaceId,
        )

        val (chunk, latestSummary) = cursorMutex.withLock {
            val currentLive = liveTasks[taskId]
            val currentOffset = currentLive?.modelReadOffset ?: (historicalReadOffsets[taskId] ?: 0L)
            val command = currentLive?.started?.command
            val chunkResult: WorkspaceBackgroundLogChunk = withContext(Dispatchers.IO) {
                if (command != null) {
                    command.readOutputChunk(currentOffset, clampedMaxBytes)
                } else {
                    val fresh = taskCache[taskId] ?: summary
                    WorkspaceBackgroundLog.readIncremental(
                        ownerLogDir = ownerDir,
                        taskId = taskId,
                        offset = currentOffset,
                        maxBytes = clampedMaxBytes,
                        isRunning = false,
                        knownTruncated = fresh.logTruncated,
                        droppedBytes = fresh.droppedBytes,
                        maxLogBytes = fresh.maxLogBytes,
                    )
                }
            }
            if (currentLive != null) {
                currentLive.modelReadOffset = chunkResult.nextOffset
            } else {
                historicalReadOffsets[taskId] = chunkResult.nextOffset
            }
            val latest = currentLive?.let { toSummary(it) } ?: taskCache[taskId] ?: summary
            if (latest.status.isTerminal && chunkResult.nextOffset >= chunkResult.totalBytes) {
                markNoticeConsumedAfterRead(taskId, currentLive)
            }
            chunkResult to (taskCache[taskId] ?: latest)
        }

        return BackgroundTaskOutputResult(
            task = latestSummary,
            output = chunk.text,
            nextOffset = chunk.nextOffset,
            skippedBytes = chunk.skippedBytes,
            totalBytes = chunk.totalBytes,
            logTruncated = chunk.logTruncated,
            droppedBytes = chunk.droppedBytes,
            truncationNotice = chunk.truncationNotice,
        )
    }

    /**
     * Independent bounded tail preview for Android task sheet / tool card; never advances the model cursor.
     */
    suspend fun readTailPreview(
        conversationId: Uuid,
        taskId: String,
        maxBytes: Int = WorkspaceBackgroundLog.DEFAULT_READ_MAX_BYTES,
    ): BackgroundTaskLogView {
        WorkspaceBackgroundLog.validateTaskId(taskId)
        val clampedMaxBytes = maxBytes.coerceIn(1, MAX_PANEL_LOG_CHUNK_BYTES)
        val (summary, live, ownerDir) = resolveConversationTaskForPanel(conversationId, taskId)
        val chunk = withContext(Dispatchers.IO) {
            val command = live?.started?.command
            if (command != null) {
                command.readTailChunk(clampedMaxBytes)
            } else {
                WorkspaceBackgroundLog.readTail(
                    ownerLogDir = ownerDir,
                    taskId = taskId,
                    maxBytes = clampedMaxBytes,
                    isRunning = false,
                    knownTruncated = summary.logTruncated,
                    droppedBytes = summary.droppedBytes,
                    maxLogBytes = summary.maxLogBytes,
                )
            }
        }
        return BackgroundTaskLogView(
            task = taskCache[taskId] ?: summary,
            output = chunk.text,
            nextOffset = chunk.nextOffset,
            skippedBytes = chunk.skippedBytes,
            totalBytes = chunk.totalBytes,
            logTruncated = chunk.logTruncated,
            droppedBytes = chunk.droppedBytes,
            truncationNotice = chunk.truncationNotice,
        )
    }

    /**
     * Independent incremental log read for Web/Panel polling (`GET /{taskId}/log?offset=...`).
     * Validates `offset >= 0`, bounds `maxBytes <= 32 KiB`, verifies conversation ownership, and
     * never advances the model cursor.
     */
    suspend fun readLogChunkForPanel(
        conversationId: Uuid,
        taskId: String,
        offset: Long,
        maxBytes: Int = MAX_PANEL_LOG_CHUNK_BYTES,
    ): BackgroundTaskLogView {
        WorkspaceBackgroundLog.validateTaskId(taskId)
        require(offset >= 0L) { "offset must be >= 0: $offset" }
        val clampedMaxBytes = maxBytes.coerceIn(1, MAX_PANEL_LOG_CHUNK_BYTES)
        val (summary, live, ownerDir) = resolveConversationTaskForPanel(conversationId, taskId)
        val chunk = withContext(Dispatchers.IO) {
            val command = live?.started?.command
            if (command != null) {
                command.readOutputChunk(offset, clampedMaxBytes)
            } else {
                WorkspaceBackgroundLog.readIncremental(
                    ownerLogDir = ownerDir,
                    taskId = taskId,
                    offset = offset,
                    maxBytes = clampedMaxBytes,
                    isRunning = false,
                    knownTruncated = summary.logTruncated,
                    droppedBytes = summary.droppedBytes,
                    maxLogBytes = summary.maxLogBytes,
                )
            }
        }
        return BackgroundTaskLogView(
            task = taskCache[taskId] ?: summary,
            output = chunk.text,
            nextOffset = chunk.nextOffset,
            skippedBytes = chunk.skippedBytes,
            totalBytes = chunk.totalBytes,
            logTruncated = chunk.logTruncated,
            droppedBytes = chunk.droppedBytes,
            truncationNotice = chunk.truncationNotice,
        )
    }

    /** Model tool `workspace_shell_kill`: verifies strict owner access and terminates with exit confirmation. */
    suspend fun kill(owner: BackgroundTaskOwner, taskId: String): BackgroundTaskKillResult {
        WorkspaceBackgroundLog.validateTaskId(taskId)
        val live = liveTasks[taskId]
        val summary = live?.let { toSummary(it) }
            ?: loadReceiptSummary(taskId)
            ?: throw BackgroundTaskNotFoundException(taskId)
        verifyModelOwnerAccess(owner, summary)
        return terminateTaskInternal(taskId, reason = REASON_MODEL_KILLED)
    }

    /** User panel / Web stop action: verifies conversation ownership and terminates with exit confirmation. */
    suspend fun stopByUser(conversationId: Uuid, taskId: String): BackgroundTaskKillResult {
        WorkspaceBackgroundLog.validateTaskId(taskId)
        val conversationKey = conversationId.toString()
        val live = liveTasks[taskId]
        val summary = live?.let { toSummary(it) }
            ?: loadReceiptSummary(taskId)
            ?: throw BackgroundTaskNotFoundException(taskId)
        if (summary.conversationId != conversationKey) {
            throw BackgroundTaskAccessDeniedException(taskId, "Task $taskId does not belong to conversation $conversationKey")
        }
        return terminateTaskInternal(taskId, reason = REASON_USER_STOPPED)
    }

    /**
     * Stops all active or unconfirmed background tasks belonging to [conversationId] and awaits
     * confirmed exit for every one. Never fabricates success: callers performing destructive actions
     * (soft delete) must check [BackgroundStopReport.allConfirmed] and block when false.
     */
    suspend fun stopAllForConversation(
        conversationId: Uuid,
        reason: String = REASON_CONVERSATION_DELETED,
    ): BackgroundStopReport {
        val key = conversationId.toString()
        val targetIds = collectNonTerminalTaskIds { it.conversationId == key }
        return stopTaskSet(targetIds, reason)
    }

    /**
     * Stops all active or unconfirmed background tasks belonging to [workspaceId] and awaits
     * confirmed exit for every one.
     */
    suspend fun stopAllForWorkspace(
        workspaceId: String,
        reason: String = REASON_WORKSPACE_DELETED,
    ): BackgroundStopReport {
        val targetIds = collectNonTerminalTaskIds { it.workspaceId == workspaceId }
        return stopTaskSet(targetIds, reason)
    }

    /**
     * Stops all active or unconfirmed tasks for [workspaceId] and throws
     * [BackgroundTaskUnconfirmedExitException] if any task cannot be confirmed exited.
     */
    suspend fun stopAllForWorkspaceOrThrow(
        workspaceId: String,
        reason: String = REASON_WORKSPACE_DELETED,
    ) {
        val report = stopAllForWorkspace(workspaceId, reason)
        if (!report.allConfirmed) {
            throw BackgroundTaskUnconfirmedExitException(report.unconfirmedTasks)
        }
    }

    /**
     * Stops all active or unconfirmed tasks for [conversationId] and throws
     * [BackgroundTaskUnconfirmedExitException] if any task cannot be confirmed exited.
     */
    suspend fun stopAllForConversationOrThrow(
        conversationId: Uuid,
        reason: String = REASON_CONVERSATION_DELETED,
    ) {
        val report = stopAllForConversation(conversationId, reason)
        if (!report.allConfirmed) {
            throw BackgroundTaskUnconfirmedExitException(report.unconfirmedTasks)
        }
    }

    /**
     * Permanently deletes `BACKGROUND_SHELL` receipts and `noBackupFilesDir` logs for a physically
     * purged conversation (never called on soft delete so undo preserves task history and logs).
     */
    suspend fun purgeConversationData(conversationId: String) {
        withContext(Dispatchers.IO) {
            receiptDao.deleteByDomainAndObject(BACKGROUND_SHELL_RECEIPT_DOMAIN, conversationId)
            BackgroundShellLogStore.deleteConversationLogs(noBackupDir, conversationId)
        }
        val removedIds = stateMutex.withLock {
            pendingNoticeConversations.remove(conversationId)
            val ids = taskCache.values.filter { it.conversationId == conversationId }.map { it.taskId }
            ids.forEach {
                taskCache.remove(it)
                historicalReadOffsets.remove(it)
                historicalReadMutexes.remove(it)
                unconfirmedRecoveryMutexes.remove(it)
            }
            rebuildProjectionsLocked()
            ids
        }
        if (removedIds.isNotEmpty()) {
            _events.tryEmit(BackgroundTaskEvent.Removed(conversationId, removedIds))
        }
    }

    /**
     * Permanently deletes `BACKGROUND_SHELL` receipts and `noBackupFilesDir` logs for a deleted workspace.
     */
    suspend fun purgeWorkspaceData(workspaceId: String) {
        val receiptsToDelete = withContext(Dispatchers.IO) {
            val all = receiptDao.listByDomain(BACKGROUND_SHELL_RECEIPT_DOMAIN)
            val matching = all.filter { decodeMeta(it.beforeToken)?.workspaceId == workspaceId }
            matching.map { it.operationId }.chunked(500).forEach { chunk ->
                receiptDao.deleteByIds(chunk)
            }
            BackgroundShellLogStore.deleteWorkspaceLogs(noBackupDir, workspaceId)
            matching
        }
        val removedByConversation = stateMutex.withLock {
            val affected = linkedMapOf<String, MutableList<String>>()
            for (receipt in receiptsToDelete) {
                val meta = decodeMeta(receipt.beforeToken) ?: continue
                taskCache.remove(meta.taskId)
                historicalReadOffsets.remove(meta.taskId)
                historicalReadMutexes.remove(meta.taskId)
                unconfirmedRecoveryMutexes.remove(meta.taskId)
                affected.getOrPut(meta.conversationId) { mutableListOf() }.add(meta.taskId)
            }
            // Also clear any cached entry belonging to this workspace
            taskCache.values.filter { it.workspaceId == workspaceId }.forEach { summary ->
                taskCache.remove(summary.taskId)
                affected.getOrPut(summary.conversationId) { mutableListOf() }.add(summary.taskId)
            }
            recomputePendingNoticeConversationsLocked()
            rebuildProjectionsLocked()
            affected
        }
        for ((convId, ids) in removedByConversation) {
            _events.tryEmit(BackgroundTaskEvent.Removed(convId, ids.distinct()))
        }
    }

    /**
     * Fast-path check + validation of pending `<background_shell_notice>` inbox entries for [conversation].
     * Never writes to the DB itself; caller commits the conversation message and invokes
     * [commitNoticeDeliveryInTransaction] inside the SAME Room transaction, then calls
     * [onNoticeDeliveryCommitted] after commit.
     */
    suspend fun preparePendingNoticesForDelivery(
        conversation: Conversation,
        allowedWorkspaceIds: Set<String>,
        currentFilesScope: String?,
    ): PendingBackgroundNoticeBatch {
        val convKey = conversation.id.toString()
        if (convKey !in pendingNoticeConversations) {
            return PendingBackgroundNoticeBatch(conversation.id)
        }
        val receipts = withContext(Dispatchers.IO) {
            receiptDao.listByDomainAndObject(BACKGROUND_SHELL_RECEIPT_DOMAIN, convKey)
        }
        val activeNodeIds = conversation.messageNodes.mapTo(hashSetOf()) { it.id.toString() }
        val deliverable = mutableListOf<DeliverableBackgroundNotice>()
        val expired = mutableListOf<ExpiredBackgroundNotice>()

        // Deliver oldest finished tasks first for chronological order.
        for (receipt in receipts.asReversed()) {
            val status = BackgroundTaskStatus.fromPhase(receipt.phase)
            if (!status.isTerminal) continue
            val state = decodeState(receipt.afterToken)
            if (state.deliveryStage != BackgroundNoticeDeliveryStage.DELIVERY_PENDING.wireName) continue
            val meta = decodeMeta(receipt.beforeToken) ?: continue

            val sameGeneration = meta.generation == conversation.generation
            val onCurrentBranch = meta.originNodeId == null || meta.originNodeId in activeNodeIds
            val workspacePermitted = meta.workspaceId in allowedWorkspaceIds
            val scopeCompatible = meta.filesScope == currentFilesScope

            if (!sameGeneration || !onCurrentBranch || !workspacePermitted || !scopeCompatible) {
                val nextState = state.copy(deliveryStage = BackgroundNoticeDeliveryStage.EXPIRED.wireName)
                expired += ExpiredBackgroundNotice(
                    taskId = meta.taskId,
                    operationId = receipt.operationId,
                    expectedPhase = receipt.phase,
                    expectedAfterToken = receipt.afterToken,
                    nextAfterToken = encodeState(nextState),
                )
                continue
            }

            val ownerDir = BackgroundShellLogStore.existingOwnerLogDirOrNull(
                noBackupFilesDir = noBackupDir,
                conversationId = meta.conversationId,
                generation = meta.generation,
                workspaceId = meta.workspaceId,
            )
            val part = BackgroundShellNoticeFormatter.buildNoticePart(meta, status, state, ownerDir)
            val nextState = state.copy(deliveryStage = BackgroundNoticeDeliveryStage.DELIVERED.wireName)
            deliverable += DeliverableBackgroundNotice(
                taskId = meta.taskId,
                operationId = receipt.operationId,
                expectedPhase = receipt.phase,
                expectedAfterToken = receipt.afterToken,
                nextAfterToken = encodeState(nextState),
                part = part,
            )
        }

        return PendingBackgroundNoticeBatch(
            conversationId = conversation.id,
            deliverable = deliverable,
            expired = expired,
        )
    }

    /**
     * Marks deliverable notices `DELIVERED` and stale notices `EXPIRED` via CAS inside the caller's
     * Room transaction (atomic with writing the conversation message node).
     *
     * Every deliverable notice MUST update exactly 1 row; otherwise throws
     * [NoticeDeliveryCasConflictException] so the enclosing Room transaction rolls back cleanly.
     * Returns the set of expired task IDs whose CAS matched (updated 1 row).
     */
    suspend fun commitNoticeDeliveryInTransaction(
        batch: PendingBackgroundNoticeBatch,
        deliveredMessageId: Uuid?,
    ): Set<String> {
        if (!batch.hasChanges) return emptySet()
        val now = System.currentTimeMillis()
        for (item in batch.deliverable) {
            val finalAfterToken = if (deliveredMessageId != null) {
                val decoded = decodeState(item.nextAfterToken)
                encodeState(decoded.copy(deliveryMessageId = deliveredMessageId.toString()))
            } else {
                item.nextAfterToken
            }
            val updated = receiptDao.updateAfterTokenCas(
                operationId = item.operationId,
                expectedPhase = item.expectedPhase,
                expectedAfterToken = item.expectedAfterToken,
                afterToken = finalAfterToken,
                now = now,
            )
            if (updated != 1) {
                throw NoticeDeliveryCasConflictException(
                    "Background notice delivery CAS conflict for task ${item.taskId} (updated=$updated)",
                )
            }
        }
        val appliedExpired = linkedSetOf<String>()
        for (item in batch.expired) {
            val updated = receiptDao.updateAfterTokenCas(
                operationId = item.operationId,
                expectedPhase = item.expectedPhase,
                expectedAfterToken = item.expectedAfterToken,
                afterToken = item.nextAfterToken,
                now = now,
            )
            if (updated == 1) {
                appliedExpired += item.taskId
            }
        }
        return appliedExpired
    }

    /**
     * Verifies from persisted receipts that every deliverable notice in [batch] has been committed
     * as `DELIVERED` pointing to [deliveredMessageId]. Used for post-write recovery when a post-commit
     * step (e.g. FTS indexing) fails after the Room transaction already committed.
     */
    suspend fun verifyDeliveredNoticesPersisted(
        batch: PendingBackgroundNoticeBatch,
        deliveredMessageId: Uuid,
    ): Boolean {
        if (batch.deliverable.isEmpty()) return true
        val expectedMsgId = deliveredMessageId.toString()
        return withContext(Dispatchers.IO) {
            batch.deliverable.all { item ->
                val receipt = receiptDao.get(item.operationId) ?: return@all false
                val state = decodeState(receipt.afterToken)
                state.deliveryStage == BackgroundNoticeDeliveryStage.DELIVERED.wireName &&
                    state.deliveryMessageId == expectedMsgId
            }
        }
    }

    /**
     * Verifies from persisted receipts that every deliverable notice in [batch] is still in its
     * exact pre-transaction `(expectedPhase, expectedAfterToken)` state. Only when both the
     * conversation row and all deliverable receipts are confirmed untouched may an optional notice
     * delivery be safely deferred as un-committed.
     */
    internal suspend fun noticesStillPending(
        batch: PendingBackgroundNoticeBatch,
    ): Boolean {
        if (batch.deliverable.isEmpty()) return true
        return withContext(Dispatchers.IO) {
            batch.deliverable.all { item ->
                val receipt = receiptDao.get(item.operationId) ?: return@all false
                receipt.phase == item.expectedPhase && receipt.afterToken == item.expectedAfterToken
            }
        }
    }

    /** Refreshes in-memory task projections after a Room transaction containing [commitNoticeDeliveryInTransaction] commits. */
    suspend fun onNoticeDeliveryCommitted(
        batch: PendingBackgroundNoticeBatch,
        appliedExpiredTaskIds: Set<String>? = null,
    ) {
        if (!batch.hasChanges) return
        val updatedSummaries = mutableListOf<BackgroundTaskSummary>()
        stateMutex.withLock {
            for (item in batch.deliverable) {
                taskCache[item.taskId]?.let { existing ->
                    val updated = existing.copy(deliveryStage = BackgroundNoticeDeliveryStage.DELIVERED)
                    taskCache[item.taskId] = updated
                    updatedSummaries += updated
                }
            }
            for (item in batch.expired) {
                if (appliedExpiredTaskIds != null && item.taskId !in appliedExpiredTaskIds) continue
                taskCache[item.taskId]?.let { existing ->
                    val updated = existing.copy(deliveryStage = BackgroundNoticeDeliveryStage.EXPIRED)
                    taskCache[item.taskId] = updated
                    updatedSummaries += updated
                }
            }
            recomputePendingNoticeConversationsLocked()
            rebuildProjectionsLocked()
        }
        updatedSummaries.forEach { _events.tryEmit(BackgroundTaskEvent.Updated(it)) }
    }

    /**
     * Rebuilds in-memory background task projections for [conversationId] from persisted Room receipts.
     * Used when in-memory projection update fails or after post-write commit verification.
     */
    suspend fun syncConversationProjectionsFromDb(conversationId: Uuid) {
        val convKey = conversationId.toString()
        val receipts = withContext(Dispatchers.IO) {
            receiptDao.listByDomainAndObject(BACKGROUND_SHELL_RECEIPT_DOMAIN, convKey)
        }
        val updatedSummaries = mutableListOf<BackgroundTaskSummary>()
        stateMutex.withLock {
            for (receipt in receipts) {
                val meta = decodeMeta(receipt.beforeToken) ?: continue
                val status = BackgroundTaskStatus.fromPhase(receipt.phase)
                val state = decodeState(receipt.afterToken)
                val summary = toSummary(
                    meta = meta,
                    status = status,
                    state = state,
                    errorCode = receipt.errorCode,
                    liveInProcess = liveTasks.containsKey(meta.taskId),
                )
                if (taskCache[meta.taskId] != summary) {
                    taskCache[meta.taskId] = summary
                    updatedSummaries += summary
                }
            }
            recomputePendingNoticeConversationsLocked()
            rebuildProjectionsLocked()
        }
        updatedSummaries.forEach { _events.tryEmit(BackgroundTaskEvent.Updated(it)) }
    }

    /** Marks only expired notices when no deliverable notices need a conversation message. */
    suspend fun expireStaleNotices(batch: PendingBackgroundNoticeBatch) {
        if (batch.expired.isEmpty()) return
        val onlyExpired = batch.copy(deliverable = emptyList())
        val appliedExpired = withContext(Dispatchers.IO) {
            commitNoticeDeliveryInTransaction(onlyExpired, deliveredMessageId = null)
        }
        onNoticeDeliveryCommitted(onlyExpired, appliedExpiredTaskIds = appliedExpired)
    }

    // ---------------------------------------------------------------- internals

    private suspend fun stopTaskSet(targetIds: List<String>, reason: String): BackgroundStopReport {
        if (targetIds.isEmpty()) {
            return BackgroundStopReport(0, emptyList(), emptyList())
        }
        val confirmed = mutableListOf<String>()
        val unconfirmed = mutableListOf<BackgroundTaskSummary>()
        for (taskId in targetIds) {
            val result = terminateTaskInternal(taskId, reason)
            if (result.confirmed) {
                confirmed += taskId
            } else {
                unconfirmed += result.task
            }
        }
        return BackgroundStopReport(
            totalMatched = targetIds.size,
            confirmedTaskIds = confirmed,
            unconfirmedTasks = unconfirmed,
        )
    }

    private suspend fun collectNonTerminalTaskIds(predicate: (BackgroundTaskSummary) -> Boolean): List<String> {
        val ids = linkedSetOf<String>()
        for (live in liveTasks.values) {
            val summary = toSummary(live)
            if (!summary.status.isTerminal && predicate(summary)) {
                ids += live.taskId
            }
        }
        for (cached in taskCache.values) {
            if (!cached.status.isTerminal && predicate(cached)) {
                ids += cached.taskId
            }
        }
        // Also double-check DB receipts in case startup recovery hasn't populated an UNCONFIRMED row yet.
        val openReceipts = withContext(Dispatchers.IO) {
            receiptDao.listByDomainAndPhases(
                BACKGROUND_SHELL_RECEIPT_DOMAIN,
                listOf(
                    BackgroundTaskStatus.STARTING.phase,
                    BackgroundTaskStatus.RUNNING.phase,
                    BackgroundTaskStatus.STOPPING.phase,
                    BackgroundTaskStatus.UNCONFIRMED.phase,
                ),
            )
        }
        for (receipt in openReceipts) {
            val meta = decodeMeta(receipt.beforeToken) ?: continue
            val state = decodeState(receipt.afterToken)
            val status = BackgroundTaskStatus.fromPhase(receipt.phase)
            val summary = toSummary(meta, status, state, receipt.errorCode, liveInProcess = liveTasks.containsKey(meta.taskId))
            if (!summary.status.isTerminal && predicate(summary)) {
                ids += meta.taskId
            }
        }
        return ids.toList()
    }

    private suspend fun terminateTaskInternal(taskId: String, reason: String): BackgroundTaskKillResult {
        val live = liveTasks[taskId]
        if (live != null) {
            return live.terminateMutex.withLock {
                if (live.finalized) {
                    val existing = taskCache[taskId] ?: toSummary(live)
                    return@withLock BackgroundTaskKillResult(existing, confirmed = true, alreadyFinished = true)
                }
                live.requestedStopReason.compareAndSet(null, reason)
                val started = live.started
                if (started == null) {
                    // Still in STARTING phase before spawn returned; wait briefly for rollback/handoff.
                    withTimeoutOrNull(2_000L) { live.exitCompleted.await() }
                    val current = taskCache[taskId] ?: toSummary(live)
                    return@withLock BackgroundTaskKillResult(
                        task = current,
                        confirmed = current.status.isTerminal,
                        alreadyFinished = false,
                    )
                }
                val now = System.currentTimeMillis()
                val stoppingSummary = stateMutex.withLock {
                    if (!live.finalized) {
                        live.status = BackgroundTaskStatus.STOPPING
                        live.state = live.state.copy(
                            logTruncated = started.command.logTruncated,
                            droppedBytes = started.command.droppedBytes,
                        )
                        publishSummaryLocked(live)
                    } else {
                        taskCache[taskId] ?: toSummary(live)
                    }
                }
                if (!live.finalized) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        receiptDao.advanceDomainPhase(
                            operationId = receiptKey(taskId),
                            expectedPhase = BackgroundTaskStatus.RUNNING.phase,
                            phase = BackgroundTaskStatus.STOPPING.phase,
                            afterToken = encodeState(live.state),
                            errorCode = "",
                            now = now,
                        )
                    }
                    _events.tryEmit(BackgroundTaskEvent.Updated(stoppingSummary))
                }

                val termResult = withContext(NonCancellable + Dispatchers.IO) {
                    started.command.terminate(
                        graceMillis = DEFAULT_GRACE_MILLIS,
                        forceKillWaitMillis = DEFAULT_FORCE_KILL_WAIT_MILLIS,
                    )
                }
                if (termResult.confirmed) {
                    withContext(NonCancellable) {
                        withTimeoutOrNull(1_500L) { live.exitCompleted.await() }
                        if (!live.finalized) {
                            finalizeLiveTask(live, live.meta, termResult.exitCode ?: -1)
                        }
                    }
                    val finalSummary = taskCache[taskId] ?: toSummary(live)
                    BackgroundTaskKillResult(finalSummary, confirmed = true, alreadyFinished = false)
                } else {
                    val unconfirmedSummary = withContext(NonCancellable) {
                        markLiveTaskUnconfirmed(live, termResult.stillAlivePid)
                    }
                    BackgroundTaskKillResult(unconfirmedSummary, confirmed = false, alreadyFinished = false)
                }
            }
        }

        // Not live in process: check persisted receipt (either already terminal, or cold-start UNCONFIRMED).
        val mutex = unconfirmedRecoveryMutexes.computeIfAbsent(taskId) { Mutex() }
        return mutex.withLock {
            val receipt = withContext(Dispatchers.IO) { receiptDao.get(receiptKey(taskId)) }
                ?: throw BackgroundTaskNotFoundException(taskId)
            val meta = decodeMeta(receipt.beforeToken) ?: throw BackgroundTaskNotFoundException(taskId)
            val state = decodeState(receipt.afterToken)
            val status = BackgroundTaskStatus.fromPhase(receipt.phase)
            if (status.isTerminal) {
                val summary = toSummary(meta, status, state, receipt.errorCode, liveInProcess = false)
                return@withLock BackgroundTaskKillResult(summary, confirmed = true, alreadyFinished = true)
            }
            // Retry orphan recovery for persisted UNCONFIRMED / stale receipt.
            val identity = state.processIdentity
            val now = System.currentTimeMillis()
            val recovery = if (identity != null) {
                withContext(NonCancellable + Dispatchers.IO) {
                    ProotProcessInspector.recoverOrphan(identity)
                }
            } else {
                ProotRecoveryStatus.ALREADY_EXITED
            }
            when (recovery) {
                ProotRecoveryStatus.ALREADY_EXITED,
                ProotRecoveryStatus.PID_REUSED_NOT_KILLED,
                ProotRecoveryStatus.RECOVERED_KILLED,
                -> {
                    val nextDelivery = if (reason == REASON_CONVERSATION_DELETED || reason == REASON_WORKSPACE_DELETED || reason == REASON_MODEL_KILLED) {
                        BackgroundNoticeDeliveryStage.EXPIRED.wireName
                    } else if (state.deliveryStage == BackgroundNoticeDeliveryStage.NONE.wireName) {
                        BackgroundNoticeDeliveryStage.DELIVERY_PENDING.wireName
                    } else {
                        state.deliveryStage
                    }
                    val nextState = state.copy(
                        exitCode = null,
                        terminationReason = "PROCESS_INTERRUPTED",
                        finishedAt = state.finishedAt ?: now,
                        deliveryStage = nextDelivery,
                        stillAlivePid = null,
                    )
                    withContext(NonCancellable + Dispatchers.IO) {
                        receiptDao.advanceDomainPhase(
                            operationId = receipt.operationId,
                            expectedPhase = receipt.phase,
                            phase = BackgroundTaskStatus.INTERRUPTED.phase,
                            afterToken = encodeState(nextState),
                            errorCode = "",
                            now = now,
                        )
                    }
                    val summary = toSummary(meta, BackgroundTaskStatus.INTERRUPTED, nextState, "", liveInProcess = false)
                    stateMutex.withLock {
                        taskCache[taskId] = summary
                        recomputePendingNoticeConversationsLocked()
                        rebuildProjectionsLocked()
                    }
                    _events.tryEmit(BackgroundTaskEvent.Updated(summary))
                    BackgroundTaskKillResult(summary, confirmed = true, alreadyFinished = false)
                }
                ProotRecoveryStatus.UNCONFIRMED_STILL_ALIVE,
                ProotRecoveryStatus.UNCONFIRMED_IDENTITY,
                -> {
                    val code = if (recovery == ProotRecoveryStatus.UNCONFIRMED_STILL_ALIVE) {
                        "UNCONFIRMED_STILL_ALIVE"
                    } else {
                        "UNCONFIRMED_IDENTITY"
                    }
                    val nextState = state.copy(
                        terminationReason = "UNCONFIRMED_EXIT",
                        stillAlivePid = identity?.prootPid?.takeIf { it > 0 },
                    )
                    withContext(NonCancellable + Dispatchers.IO) {
                        receiptDao.advanceDomainPhase(
                            operationId = receipt.operationId,
                            expectedPhase = receipt.phase,
                            phase = BackgroundTaskStatus.UNCONFIRMED.phase,
                            afterToken = encodeState(nextState),
                            errorCode = code,
                            now = now,
                        )
                    }
                    val summary = toSummary(meta, BackgroundTaskStatus.UNCONFIRMED, nextState, code, liveInProcess = false)
                    stateMutex.withLock {
                        taskCache[taskId] = summary
                        rebuildProjectionsLocked()
                    }
                    _events.tryEmit(BackgroundTaskEvent.Updated(summary))
                    BackgroundTaskKillResult(summary, confirmed = false, alreadyFinished = false)
                }
            }
        }
    }

    private suspend fun requestStopOnStartedCommand(
        live: LiveTask,
        started: StartedLocalBackgroundCommand,
    ) {
        if (live.finalized) return
        val now = System.currentTimeMillis()
        val stoppingSummary = stateMutex.withLock {
            if (!live.finalized && live.status == BackgroundTaskStatus.RUNNING) {
                live.status = BackgroundTaskStatus.STOPPING
                publishSummaryLocked(live)
            } else null
        }
        if (stoppingSummary != null) {
            withContext(NonCancellable + Dispatchers.IO) {
                receiptDao.advanceDomainPhase(
                    operationId = receiptKey(live.taskId),
                    expectedPhase = BackgroundTaskStatus.RUNNING.phase,
                    phase = BackgroundTaskStatus.STOPPING.phase,
                    afterToken = encodeState(live.state),
                    errorCode = "",
                    now = now,
                )
            }
            _events.tryEmit(BackgroundTaskEvent.Updated(stoppingSummary))
        }
        // Actual graceful->SIGKILL termination runs in awaitClosed (or via terminateMutex) so close+await share one confirmable result.
        if (!started.command.isAlive) return
    }

    private suspend fun awaitConfirmedStopOnStartedCommand(
        live: LiveTask,
        started: StartedLocalBackgroundCommand,
    ) {
        val result = live.terminateMutex.withLock {
            if (live.finalized) {
                return@withLock null
            }
            val term = withContext(NonCancellable + Dispatchers.IO) {
                started.command.terminate(
                    graceMillis = DEFAULT_GRACE_MILLIS,
                    forceKillWaitMillis = DEFAULT_FORCE_KILL_WAIT_MILLIS,
                )
            }
            if (term.confirmed) {
                withContext(NonCancellable) {
                    withTimeoutOrNull(1_500L) { live.exitCompleted.await() }
                    if (!live.finalized) {
                        finalizeLiveTask(live, live.meta, term.exitCode ?: -1)
                    }
                }
                null
            } else {
                withContext(NonCancellable) {
                    markLiveTaskUnconfirmed(live, term.stillAlivePid)
                }
            }
        }
        if (result != null) {
            throw BackgroundTaskUnconfirmedExitException(listOf(result))
        }
    }

    private suspend fun finalizeLiveTask(
        live: LiveTask,
        meta: BackgroundTaskReceiptMeta,
        exitCode: Int,
    ) {
        val publishedSummary: BackgroundTaskSummary? = live.lifecycleMutex.withLock {
            if (live.finalized) return
            live.finalized = true
            val stopReason = live.requestedStopReason.get()
            val finalStatus = if (stopReason != null) BackgroundTaskStatus.KILLED else BackgroundTaskStatus.EXITED
            val terminationReason = stopReason ?: REASON_EXITED
            val now = System.currentTimeMillis()
            val command = live.started?.command
            val deliveryStage = when {
                stopReason == REASON_MODEL_KILLED || live.noticeConsumedByRead ->
                    BackgroundNoticeDeliveryStage.CONSUMED
                stopReason == REASON_CONVERSATION_DELETED || stopReason == REASON_WORKSPACE_DELETED ->
                    BackgroundNoticeDeliveryStage.EXPIRED
                else ->
                    BackgroundNoticeDeliveryStage.DELIVERY_PENDING
            }
            val finalState = BackgroundTaskReceiptState(
                processIdentity = command?.processIdentity ?: live.state.processIdentity,
                exitCode = exitCode,
                terminationReason = terminationReason,
                finishedAt = now,
                logTruncated = command?.logTruncated ?: live.state.logTruncated,
                droppedBytes = command?.droppedBytes ?: live.state.droppedBytes,
                deliveryStage = deliveryStage.wireName,
                stillAlivePid = null,
            )

            // Release foreground service hold only if acquire() succeeded.
            live.fgsHoldId?.let { holdId ->
                live.fgsHoldId = null
                BackgroundShellForegroundService.release(context, holdId)
            }
            // Release runtime lease and unregister gate handle now that process exit is confirmed.
            runCatching { live.started?.runtimeLease?.close() }
            live.gateHandle?.let { handle ->
                runCatching { workspaceRepository.runtimeGate.unregisterHandle(handle.token) }
            }

            withContext(Dispatchers.IO) {
                receiptDao.upsert(
                    OperationReceiptEntity(
                        operationId = receiptKey(live.taskId),
                        domain = BACKGROUND_SHELL_RECEIPT_DOMAIN,
                        objectKey = meta.conversationId,
                        phase = finalStatus.phase,
                        beforeToken = encodeMeta(meta),
                        afterToken = encodeState(finalState),
                        errorCode = "",
                        createdAt = meta.startedAt,
                        updatedAt = now,
                    )
                )
            }

            val summary = stateMutex.withLock {
                live.status = finalStatus
                live.state = finalState
                live.errorCode = ""
                liveTasks.remove(live.taskId)
                historicalReadOffsets[live.taskId] = live.modelReadOffset
                val nextSummary = toSummary(meta, finalStatus, finalState, "", liveInProcess = false)
                taskCache[live.taskId] = nextSummary
                if (deliveryStage == BackgroundNoticeDeliveryStage.DELIVERY_PENDING) {
                    pendingNoticeConversations += meta.conversationId
                } else {
                    recomputePendingNoticeConversationsLocked()
                }
                rebuildProjectionsLocked()
                nextSummary
            }
            live.exitCompleted.complete(Unit)
            summary
        }
        publishedSummary?.let { _events.tryEmit(BackgroundTaskEvent.Updated(it)) }
    }

    private suspend fun markLiveTaskUnconfirmed(
        live: LiveTask,
        stillAlivePid: Int?,
    ): BackgroundTaskSummary {
        val now = System.currentTimeMillis()
        val nextState = live.state.copy(
            terminationReason = "UNCONFIRMED_EXIT",
            stillAlivePid = stillAlivePid ?: live.started?.command?.processIdentity?.prootPid,
            logTruncated = live.started?.command?.logTruncated ?: live.state.logTruncated,
            droppedBytes = live.started?.command?.droppedBytes ?: live.state.droppedBytes,
        )
        withContext(Dispatchers.IO) {
            receiptDao.upsert(
                OperationReceiptEntity(
                    operationId = receiptKey(live.taskId),
                    domain = BACKGROUND_SHELL_RECEIPT_DOMAIN,
                    objectKey = live.meta.conversationId,
                    phase = BackgroundTaskStatus.UNCONFIRMED.phase,
                    beforeToken = encodeMeta(live.meta),
                    afterToken = encodeState(nextState),
                    errorCode = "UNCONFIRMED_STILL_ALIVE",
                    createdAt = live.meta.startedAt,
                    updatedAt = now,
                )
            )
        }
        val summary = stateMutex.withLock {
            live.status = BackgroundTaskStatus.UNCONFIRMED
            live.state = nextState
            live.errorCode = "UNCONFIRMED_STILL_ALIVE"
            publishSummaryLocked(live)
        }
        _events.tryEmit(BackgroundTaskEvent.Updated(summary))
        return summary
    }

    private suspend fun rollbackFailedOrCancelledStart(
        live: LiveTask,
        gateHandle: WorkspaceRuntimeHandle<StartedLocalBackgroundCommand>?,
        failure: Throwable,
    ) {
        if (live.handedOff) return
        val started = gateHandle?.value
        val now = System.currentTimeMillis()
        if (started != null) {
            val term = withContext(Dispatchers.IO) {
                started.command.terminate(
                    graceMillis = 500L,
                    forceKillWaitMillis = DEFAULT_FORCE_KILL_WAIT_MILLIS,
                )
            }
            if (!term.confirmed) {
                live.started = started
                live.gateHandle = gateHandle
                markLiveTaskUnconfirmed(live, term.stillAlivePid)
                return
            }
            runCatching { started.runtimeLease?.close() }
            runCatching { workspaceRepository.runtimeGate.unregisterHandle(gateHandle.token) }
        }
        val reason = if (failure is CancellationException) "START_CANCELLED" else "START_FAILED"
        val errorCode = if (failure is CancellationException) "START_CANCELLED" else "START_FAILED"
        val finalStatus = if (failure is CancellationException) BackgroundTaskStatus.KILLED else BackgroundTaskStatus.INTERRUPTED
        val finalState = BackgroundTaskReceiptState(
            processIdentity = started?.command?.processIdentity,
            exitCode = null,
            terminationReason = reason,
            finishedAt = now,
            deliveryStage = BackgroundNoticeDeliveryStage.EXPIRED.wireName,
        )
        withContext(Dispatchers.IO) {
            receiptDao.upsert(
                OperationReceiptEntity(
                    operationId = receiptKey(live.taskId),
                    domain = BACKGROUND_SHELL_RECEIPT_DOMAIN,
                    objectKey = live.meta.conversationId,
                    phase = finalStatus.phase,
                    beforeToken = encodeMeta(live.meta),
                    afterToken = encodeState(finalState),
                    errorCode = errorCode,
                    createdAt = live.meta.startedAt,
                    updatedAt = now,
                )
            )
        }
        val summary = stateMutex.withLock {
            live.finalized = true
            live.status = finalStatus
            live.state = finalState
            live.errorCode = errorCode
            liveTasks.remove(live.taskId)
            val s = toSummary(live.meta, finalStatus, finalState, errorCode, liveInProcess = false)
            taskCache[live.taskId] = s
            rebuildProjectionsLocked()
            s
        }
        live.exitCompleted.complete(Unit)
        _events.tryEmit(BackgroundTaskEvent.Updated(summary))
    }

    private suspend fun markNoticeConsumedAfterRead(taskId: String, live: LiveTask?) {
        if (live != null) {
            live.noticeConsumedByRead = true
        }
        val receipt = withContext(Dispatchers.IO) { receiptDao.get(receiptKey(taskId)) } ?: return
        val status = BackgroundTaskStatus.fromPhase(receipt.phase)
        if (!status.isTerminal) return
        val state = decodeState(receipt.afterToken)
        if (state.deliveryStage != BackgroundNoticeDeliveryStage.DELIVERY_PENDING.wireName) return
        val nextState = state.copy(deliveryStage = BackgroundNoticeDeliveryStage.CONSUMED.wireName)
        val updatedRows = withContext(Dispatchers.IO) {
            receiptDao.updateAfterTokenCas(
                operationId = receipt.operationId,
                expectedPhase = receipt.phase,
                expectedAfterToken = receipt.afterToken,
                afterToken = encodeState(nextState),
                now = System.currentTimeMillis(),
            )
        }
        if (updatedRows > 0) {
            val summary = stateMutex.withLock {
                taskCache[taskId]?.let { existing ->
                    val updated = existing.copy(deliveryStage = BackgroundNoticeDeliveryStage.CONSUMED)
                    taskCache[taskId] = updated
                    recomputePendingNoticeConversationsLocked()
                    rebuildProjectionsLocked()
                    updated
                }
            }
            summary?.let { _events.tryEmit(BackgroundTaskEvent.Updated(it)) }
        }
    }

    private suspend fun resolveConversationTaskForPanel(
        conversationId: Uuid,
        taskId: String,
    ): Triple<BackgroundTaskSummary, LiveTask?, File> {
        val convKey = conversationId.toString()
        val live = liveTasks[taskId]
        val summary = live?.let { toSummary(it) }
            ?: loadReceiptSummary(taskId)
            ?: throw BackgroundTaskNotFoundException(taskId)
        if (summary.conversationId != convKey) {
            throw BackgroundTaskAccessDeniedException(taskId, "Task $taskId does not belong to conversation $convKey")
        }
        val ownerDir = live?.ownerLogDir ?: BackgroundShellLogStore.ownerLogDir(
            noBackupFilesDir = noBackupDir,
            conversationId = summary.conversationId,
            generation = summary.generation,
            workspaceId = summary.workspaceId,
        )
        return Triple(summary, live, ownerDir)
    }

    private fun verifyModelOwnerAccess(owner: BackgroundTaskOwner, summary: BackgroundTaskSummary) {
        if (summary.conversationId != owner.conversationId.toString()) {
            throw BackgroundTaskAccessDeniedException(summary.taskId, "Task belongs to another conversation")
        }
        if (summary.generation != owner.generation) {
            throw BackgroundTaskAccessDeniedException(summary.taskId, "Task belongs to an earlier conversation generation")
        }
        if (summary.workspaceId != owner.workspaceId) {
            throw BackgroundTaskAccessDeniedException(summary.taskId, "Task belongs to workspace ${summary.workspaceName.ifBlank { summary.workspaceId }}, not the requested workspace")
        }
        if (summary.filesScope != owner.filesScope) {
            throw BackgroundTaskAccessDeniedException(summary.taskId, "Task scope does not match the current workspace directory scope")
        }
    }

    private suspend fun findExistingByLaunchOperationLocked(
        conversationKey: String,
        launchOperationId: String,
    ): BackgroundTaskSummary? {
        liveTasks.values.firstOrNull {
            it.meta.conversationId == conversationKey && it.meta.launchOperationId == launchOperationId
        }?.let { return toSummary(it) }
        val receipts = withContext(Dispatchers.IO) {
            receiptDao.listByDomainAndObject(BACKGROUND_SHELL_RECEIPT_DOMAIN, conversationKey)
        }
        for (receipt in receipts) {
            val meta = decodeMeta(receipt.beforeToken) ?: continue
            if (meta.launchOperationId == launchOperationId) {
                val state = decodeState(receipt.afterToken)
                val status = BackgroundTaskStatus.fromPhase(receipt.phase)
                val summary = toSummary(meta, status, state, receipt.errorCode, liveInProcess = liveTasks.containsKey(meta.taskId))
                taskCache[meta.taskId] = summary
                rebuildProjectionsLocked()
                return summary
            }
        }
        return null
    }

    private suspend fun loadConversationTasksFromDb(conversationKey: String): List<BackgroundTaskSummary> {
        val receipts = withContext(Dispatchers.IO) {
            receiptDao.listByDomainAndObject(BACKGROUND_SHELL_RECEIPT_DOMAIN, conversationKey)
        }
        val loaded = receipts.mapNotNull { receipt ->
            val meta = decodeMeta(receipt.beforeToken) ?: return@mapNotNull null
            val state = decodeState(receipt.afterToken)
            val status = BackgroundTaskStatus.fromPhase(receipt.phase)
            toSummary(meta, status, state, receipt.errorCode, liveInProcess = liveTasks.containsKey(meta.taskId))
        }
        stateMutex.withLock {
            loaded.forEach { taskCache[it.taskId] = it }
            recomputePendingNoticeConversationsLocked()
            rebuildProjectionsLocked()
        }
        return _tasksByConversation.value[conversationKey].orEmpty()
    }

    private suspend fun loadReceiptSummary(taskId: String): BackgroundTaskSummary? {
        val receipt = withContext(Dispatchers.IO) { receiptDao.get(receiptKey(taskId)) } ?: return null
        val meta = decodeMeta(receipt.beforeToken) ?: return null
        val state = decodeState(receipt.afterToken)
        val status = BackgroundTaskStatus.fromPhase(receipt.phase)
        val summary = toSummary(meta, status, state, receipt.errorCode, liveInProcess = liveTasks.containsKey(taskId))
        stateMutex.withLock {
            taskCache[taskId] = summary
            if (summary.deliveryStage == BackgroundNoticeDeliveryStage.DELIVERY_PENDING) {
                pendingNoticeConversations += summary.conversationId
            }
            rebuildProjectionsLocked()
        }
        return summary
    }

    private fun publishSummaryLocked(
        live: LiveTask,
        metaOverride: BackgroundTaskReceiptMeta = live.meta,
    ): BackgroundTaskSummary {
        val summary = toSummary(
            meta = metaOverride,
            status = live.status,
            state = live.state,
            errorCode = live.errorCode,
            liveInProcess = !live.finalized,
        )
        taskCache[live.taskId] = summary
        rebuildProjectionsLocked()
        return summary
    }

    private fun toSummary(live: LiveTask): BackgroundTaskSummary = toSummary(
        meta = live.meta,
        status = live.status,
        state = live.state,
        errorCode = live.errorCode,
        liveInProcess = !live.finalized,
    )

    private fun toSummary(
        meta: BackgroundTaskReceiptMeta,
        status: BackgroundTaskStatus,
        state: BackgroundTaskReceiptState,
        errorCode: String,
        liveInProcess: Boolean,
    ): BackgroundTaskSummary = BackgroundTaskSummary(
        taskId = meta.taskId,
        conversationId = meta.conversationId,
        generation = meta.generation,
        workspaceId = meta.workspaceId,
        workspaceName = meta.workspaceName,
        bindingId = meta.bindingId,
        filesScope = meta.filesScope,
        originNodeId = meta.originNodeId,
        originMessageId = meta.originMessageId,
        toolCallId = meta.toolCallId,
        cwd = meta.cwd,
        logPath = meta.logPath,
        status = status,
        exitCode = state.exitCode,
        terminationReason = state.terminationReason,
        startedAt = meta.startedAt,
        finishedAt = state.finishedAt,
        logTruncated = state.logTruncated,
        droppedBytes = state.droppedBytes,
        maxLogBytes = meta.maxLogBytes,
        deliveryStage = BackgroundNoticeDeliveryStage.fromWire(state.deliveryStage),
        stillAlivePid = state.stillAlivePid,
        errorCode = errorCode.takeIf { it.isNotBlank() },
        liveInProcess = liveInProcess,
    )

    private fun recomputePendingNoticeConversationsLocked() {
        pendingNoticeConversations.clear()
        for (summary in taskCache.values) {
            if (summary.status.isTerminal && summary.deliveryStage == BackgroundNoticeDeliveryStage.DELIVERY_PENDING) {
                pendingNoticeConversations += summary.conversationId
            }
        }
    }

    private fun rebuildProjectionsLocked() {
        val grouped = taskCache.values
            .groupBy { it.conversationId }
            .mapValues { (_, items) -> items.sortedByDescending { it.startedAt } }
        _tasksByConversation.value = grouped
        val activeCount = liveTasks.values.count { it.status.isActive }
        _allActiveTaskCount.value = activeCount
        if (activeCount == 0 && _keepAliveState.value != BackgroundKeepAliveState.Idle) {
            _keepAliveState.value = BackgroundKeepAliveState.Idle
        }
    }

    private fun generateTaskId(): String {
        val bytes = ByteArray(12)
        random.nextBytes(bytes)
        return "bg-" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun encodeMeta(meta: BackgroundTaskReceiptMeta): String =
        JsonInstant.encodeToString(BackgroundTaskReceiptMeta.serializer(), meta)

    private fun decodeMeta(raw: String): BackgroundTaskReceiptMeta? =
        if (raw.isBlank()) null else runCatching {
            JsonInstant.decodeFromString(BackgroundTaskReceiptMeta.serializer(), raw)
        }.onFailure {
            Log.w(TAG, "Failed to decode background task receipt metadata", it)
        }.getOrNull()

    private fun encodeState(state: BackgroundTaskReceiptState): String =
        JsonInstant.encodeToString(BackgroundTaskReceiptState.serializer(), state)

    private fun decodeState(raw: String): BackgroundTaskReceiptState =
        if (raw.isBlank()) BackgroundTaskReceiptState() else runCatching {
            JsonInstant.decodeFromString(BackgroundTaskReceiptState.serializer(), raw)
        }.getOrDefault(BackgroundTaskReceiptState())

    companion object {
        const val MAX_CONCURRENT_TASKS_PER_CONVERSATION = 5
        const val MAX_PANEL_LOG_CHUNK_BYTES = 32 * 1024
        const val DEFAULT_GRACE_MILLIS = 3_000L
        const val DEFAULT_FORCE_KILL_WAIT_MILLIS = 2_000L

        const val REASON_EXITED = "EXITED"
        const val REASON_USER_STOPPED = "USER_STOPPED"
        const val REASON_MODEL_KILLED = "MODEL_KILLED"
        const val REASON_RUNTIME_REVOKED = "RUNTIME_REVOKED"
        const val REASON_CONVERSATION_DELETED = "CONVERSATION_DELETED"
        const val REASON_WORKSPACE_DELETED = "WORKSPACE_DELETED"

        fun receiptKey(taskId: String): String = "background_shell:$taskId"
    }
}

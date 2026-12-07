package me.rerere.rikkihub.data.ai.tools

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceGateCleanupException
import me.rerere.rikkihub.data.workspace.WorkspaceHandleClass
import me.rerere.rikkihub.data.workspace.WorkspaceHandleToken
import me.rerere.rikkihub.data.workspace.WorkspacePolicyCancellationException
import me.rerere.rikkihub.utils.activeDnsServers
import me.rerere.workspace.RootfsPatchOptions
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspacePendingCloses
import me.rerere.workspace.WorkspaceShellStatus
import java.io.File
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.math.roundToInt

internal const val PERSISTENT_BASH_TIMEOUT_MS = 300_000L
// 空闲会话回收的检查间隔
private const val REAPER_INTERVAL_MS = 30_000L
internal const val PERSISTENT_BASH_IDLE_TIMEOUT_MS = 10 * 60_000L
internal const val PERSISTENT_BASH_MAX_OUTPUT_CHARS = 16_000
internal const val PERSISTENT_BASH_READ_BUFFER_BYTES = 8_192
internal const val PERSISTENT_BASH_INIT_TIMEOUT_MS = 10_000L
// gate closer/publish 前对账用的进程退出等待上限：超时按失败上报 (quarantine), 不冒充已退出
private const val SESSION_CLOSE_AWAIT_MS = 5_000L
private const val TAG = "WorkspacePersistentBash"
// PTY EOF 后 waitFor 线程回填 exitCode 的宽限
private const val PTY_EXIT_GRACE_MS = 1_000L

private const val TRUNCATED_MESSAGE =
    "<response clipped><NOTE>To save on context only part of this file has been shown to you. You should retry this tool after you have searched inside the file with grep -n in order to find the line numbers of what you are looking for.</NOTE>"
private const val LOST_PREFIX_MESSAGE =
    "<response clipped><NOTE>The beginning of this command output was dropped by the terminal scrollback limit. The following text is the earliest retained output.</NOTE>\n"
private const val SHELL_RESET_MESSAGE =
    "The persistent bash shell was reset; the next bash call starts from the workspace with a fresh current directory and environment."

private val TRAILING_NEWLINE_REGEX = Regex("\\r?\\n$")
private val LEADING_NEWLINE_REGEX = Regex("^\\r?\\n")
private val EXIT_STATUS_REGEX = Regex("^(\\d+)\\r?\\n")

/**
 * 持久 bash 会话的所属者。协程上下文里带它时，`bash` 工具使用该所属者自己的 shell，
 * 不和同工作区的其他所属者共用 cwd/环境变量；不带时（普通对话）沿用每个工作区一个
 * 会话。并行的子代理各带自己的所属者，运行结束由派发方 [WorkspacePersistentBashSessionManager.closeOwner]。
 */
class PersistentBashOwner(val owner: String) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<PersistentBashOwner>
}

/**
 * 会话表键：普通对话就是 workspaceId（与旧行为一致），带所属者时追加所属者；
 * 限定工作目录时再追加范围，不同范围的会话绝不共用一个 shell。
 */
internal fun persistentBashSessionKey(workspaceId: String, owner: String?, filesScope: String? = null): String {
    val base = if (owner == null) workspaceId else "$workspaceId\u0000$owner"
    return if (filesScope == null) base else "$base\u0000scope=$filesScope"
}

internal data class PersistentBashCaptured(
    val text: String,
    val incomplete: Boolean,
    val exitCode: Int? = null,
)

internal data class PersistentBashMarkers(
    val start: String,
    val end: String,
)

internal fun persistentBashMarkers(nonce: String = UUID.randomUUID().toString()): PersistentBashMarkers =
    PersistentBashMarkers(
        start = "__DSH_PERSISTENT_BASH_START_${nonce}__",
        end = "__DSH_PERSISTENT_BASH_END_${nonce}:",
    )

internal fun quoteForPersistentBash(value: String): String {
    val escaped = value
        .replace("\\", "\\\\")
        .replace("'", "\\'")
        .replace("\r", "\\r")
        .replace("\n", "\\n")
    return "\$'$escaped'"
}

// eval 的参数前面加一个空格，以 '-' 开头的命令不会被当成 eval 的选项；不用 "eval --"：
// busybox ash（Alpine 的 /bin/sh）会把 "--" 当命令执行。$'…' 在 bash 和 ash 里都能用。
internal fun wrapPersistentBashCommand(command: String, marker: PersistentBashMarkers): String =
    "printf '%s\\n' ${quoteForPersistentBash(marker.start)}; " +
        "eval ${quoteForPersistentBash(" $command")}; " +
        "__dsh_persistent_bash_status=\$?; " +
        "printf '%s%s\\n' ${quoteForPersistentBash(marker.end)} \"\$__dsh_persistent_bash_status\""

internal fun maybeTruncatePersistentBash(content: String, maxOutputChars: Int, incomplete: Boolean = false): String {
    if (content.length <= maxOutputChars && !incomplete) return content
    return if (content.length <= maxOutputChars) {
        content + TRUNCATED_MESSAGE
    } else {
        var end = maxOutputChars.coerceAtLeast(0)
        if (end in 1 until content.length &&
            content[end - 1].isHighSurrogate() &&
            content[end].isLowSurrogate()
        ) {
            end--
        }
        content.substring(0, end) + TRUNCATED_MESSAGE
    }
}

internal fun trimTrailingNewline(text: String): String = text.replace(TRAILING_NEWLINE_REGEX, "")

internal fun commandOutputFromScrollback(text: String, marker: PersistentBashMarkers): PersistentBashCaptured? {
    // Scan from the last occurrence backward so an echoed command line containing literal marker.end
    // (followed by quote instead of digits+newline) is skipped cleanly.
    var searchFrom = text.length
    while (searchFrom >= 0) {
        val end = text.lastIndexOf(marker.end, searchFrom)
        if (end < 0) return null
        val afterEnd = text.substring(end + marker.end.length)
        val statusMatch = EXIT_STATUS_REGEX.find(afterEnd)
        if (statusMatch != null) {
            val startMarker = text.lastIndexOf(marker.start, end)
            val start = if (startMarker < 0) 0 else startMarker + marker.start.length
            val raw = text.substring(start, end).replace(LEADING_NEWLINE_REGEX, "")
            return PersistentBashCaptured(
                text = trimTrailingNewline(raw),
                incomplete = startMarker < 0,
                exitCode = statusMatch.groupValues[1].toInt(),
            )
        }
        searchFrom = end - 1
    }
    return null
}

internal fun hasCompletedEndMarker(text: CharSequence, endMarker: String): Boolean {
    var searchFrom = text.length
    while (searchFrom >= 0) {
        val end = text.lastIndexOf(endMarker, searchFrom)
        if (end < 0) return false
        val afterStart = end + endMarker.length
        var i = afterStart
        while (i < text.length && text[i] in '0'..'9') i++
        if (i > afterStart && i < text.length) {
            if (text[i] == '\n' || (text[i] == '\r' && i + 1 < text.length && text[i + 1] == '\n')) {
                return true
            }
        }
        searchFrom = end - 1
    }
    return false
}

internal fun partialOutputFromScrollback(
    text: String,
    marker: PersistentBashMarkers,
    fallback: String,
    fallbackTruncated: Boolean,
): PersistentBashCaptured {
    val startMarker = text.lastIndexOf(marker.start)
    if (startMarker >= 0) {
        val raw = text.substring(startMarker + marker.start.length).replace(LEADING_NEWLINE_REGEX, "")
        return PersistentBashCaptured(trimTrailingNewline(raw), incomplete = false)
    }
    val fallbackStart = fallback.lastIndexOf(marker.start)
    val afterStart = if (fallbackStart < 0) {
        fallback
    } else {
        fallback.substring(fallbackStart + marker.start.length).replace(LEADING_NEWLINE_REGEX, "")
    }
    val fallbackEnd = afterStart.lastIndexOf(marker.end)
    val raw = if (fallbackEnd < 0) afterStart else afterStart.substring(0, fallbackEnd)
    return PersistentBashCaptured(
        text = trimTrailingNewline(raw),
        incomplete = fallbackTruncated || fallbackStart < 0,
    )
}

internal fun renderPersistentBashCaptured(output: PersistentBashCaptured, maxOutputChars: Int): String {
    val rendered = maybeTruncatePersistentBash(output.text, maxOutputChars, output.incomplete)
    val withLostPrefix = if (output.incomplete && output.text.isNotEmpty()) {
        LOST_PREFIX_MESSAGE + rendered
    } else {
        rendered
    }
    val status = output.exitCode?.takeIf { it != 0 }?.let { "[exit code: $it]" }
    return appendStatusMarker(withLostPrefix, status)
}

internal fun renderPersistentBashShellExit(content: String, exitCode: Int?): String {
    val marker = if (exitCode != null) "[shell exited: code $exitCode]" else "[shell exited]"
    return appendStatusMarker(content, marker)
}

internal fun renderPersistentBashTimeout(
    partial: String,
    timeoutMs: Long,
): String = listOf(
    "Your command timed out after ${(timeoutMs / 1000.0).roundToInt()} seconds or experienced an OOM error. Below is partial output:",
    partial,
    SHELL_RESET_MESSAGE,
).joinToString("\n")

private fun appendStatusMarker(content: String, marker: String?): String {
    if (marker == null) return content
    return if (content.isEmpty()) marker else "$content\n$marker"
}

class WorkspacePersistentBashSessionManager(
    context: Context,
    private val workspaceRepository: WorkspaceRepository,
    private val workspaceManager: me.rerere.workspace.WorkspaceBackend,
) {
    private val appContext = context.applicationContext
    private val sessions = ConcurrentHashMap<String, LiveSession>()
    private val sessionMutexes = ConcurrentHashMap<String, Mutex>()
    private val lifecycleLocks = ConcurrentHashMap<String, Any>()
    private val lifecycleRevisions = ConcurrentHashMap<String, AtomicLong>()
    // 已请求 close、唯一 waiter 尚未证明退出的会话：closeWorkspaceAndAwait 的 join 对象来源
    private val pendingCloses = WorkspacePendingCloses<LiveSession>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val reaperLock = Any()
    private var reaperJob: Job? = null

    init {
        // closer 是 publish 对账路径：suspend 直到 PTY 真退出才返回；超时/失败抛出让
        // gate 把欠债记录挂 pendingCleanup + quarantine，绝不放行未完成收尾的新配置
        workspaceRepository.sessionInvalidation.register("model-bash", setOf(BuiltinToolIds.BASH)) { id, _ ->
            closeWorkspaceAndAwait(id)
        }
        // Model-only session manager: closing bash never closes App/Web user terminals.
        workspaceRepository.runtimeGate.addOnBeforeChangeListener { change ->
            if (change.affectedStableIds == null || BuiltinToolIds.BASH in change.affectedStableIds) {
                // Invalidate publication immediately, without blocking this pure callback on PTY IO.
                // Cancellation resets in-flight commands; the repository closer retires idle shells.
                synchronized(lifecycleLocks.getOrPut(change.workspaceId) { Any() }) {
                    lifecycleRevisions.getOrPut(change.workspaceId) { AtomicLong() }.incrementAndGet()
                }
            }
        }
    }

    private fun hasReaperWork(): Boolean = sessions.isNotEmpty() || !pendingCloses.isEmpty()

    private fun ensureReaperRunning() {
        synchronized(reaperLock) {
            if (reaperJob?.isActive != true && scope.isActive && hasReaperWork()) {
                startReaperLocked()
            }
        }
    }

    private fun startReaperLocked() {
        reaperJob = scope.launch { runReaperLoop() }
    }

    private suspend fun runReaperLoop() {
        val self = currentCoroutineContext()[Job]
        try {
            while (true) {
                delay(REAPER_INTERVAL_MS)
                try {
                    retireIdle(PERSISTENT_BASH_IDLE_TIMEOUT_MS)
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Throwable) {
                    Log.w(TAG, "Persistent bash reaper tick failed", e)
                }
                val stop = synchronized(reaperLock) {
                    if (!hasReaperWork()) {
                        if (reaperJob === self) reaperJob = null
                        true
                    } else false
                }
                if (stop) return
            }
        } finally {
            synchronized(reaperLock) {
                if (reaperJob === self) {
                    reaperJob = null
                    // Atomic successor handoff so newly registered sessions/pending closes never lose their reaper.
                    if (scope.isActive && hasReaperWork()) {
                        startReaperLocked()
                    }
                }
            }
        }
    }

    suspend fun retireIdle(minIdleMs: Long = PERSISTENT_BASH_IDLE_TIMEOUT_MS) {
        val now = monotonicMs()
        for ((key, candidate) in sessions.entries.toList()) {
            try {
                val deadOrIdle = candidate.isEof || candidate.pty.exitCode != null ||
                    (now - candidate.lastUsedAtMs >= minIdleMs)
                if (!deadOrIdle) continue
                val mutex = sessionMutexes[key] ?: continue
                if (!mutex.tryLock()) continue
                var removed: LiveSession? = null
                try {
                    val current = sessions[key]
                    if (current === candidate && (current.isEof || current.pty.exitCode != null ||
                            monotonicMs() - current.lastUsedAtMs >= minIdleMs)
                    ) {
                        synchronized(lifecycleLocks.getOrPut(current.workspaceId) { Any() }) {
                            if (sessions.remove(key, current)) {
                                pendingCloses.record(current)
                                removed = current
                            }
                        }
                    }
                } finally {
                    mutex.unlock()
                }
                if (removed != null) {
                    removed.close()
                    drainPendingClose(removed)
                    ensureReaperRunning()
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                Log.w(TAG, "Retiring idle bash session $key failed", e)
            }
        }
        // Retry draining any pending close whose PTY has exited or whose earlier drain attempt failed.
        for (pending in pendingCloses.pending()) {
            if (!pending.drainActive.get() && pending.pty.exitCode != null) {
                drainPendingClose(pending)
            }
        }
    }

    suspend fun execute(
        workspaceId: String,
        command: String,
        timeoutMs: Long = PERSISTENT_BASH_TIMEOUT_MS,
        maxOutputChars: Int = PERSISTENT_BASH_MAX_OUTPUT_CHARS,
        /** 会话所属者；null 时取协程上下文里的 [PersistentBashOwner]，都没有 = 工作区共用会话。 */
        owner: String? = null,
        /** 限定的工作目录；null = 整个工作区。 */
        filesScope: String? = null,
    ): String {
        require(command.isNotBlank()) { "command must be a non-empty string" }
        val workspace = workspaceRepository.getById(workspaceId)
            ?: error("Workspace not found: $workspaceId")
        require(workspace.remoteEnabled || workspace.shellStatus == WorkspaceShellStatus.READY.name) {
            "Rootfs is not installed"
        }
        require(workspaceManager.hasRootfs(workspace.root)) { "Rootfs is not installed" }

        // 按会话（工作区 + 所属者）串行, 不同会话之间互不阻塞
        val key = persistentBashSessionKey(
            workspaceId,
            owner ?: currentCoroutineContext()[PersistentBashOwner]?.owner,
            filesScope,
        )
        return sessionMutexes.getOrPut(key) { Mutex() }.withLock {
            if (workspace.remoteEnabled && !workspaceRepository.supportsPersistentPosixShell(workspaceId)) {
                sessions[key]?.let(::dropSession)
                return@withLock executeStatelessNonPosixRemote(
                    workspaceId = workspaceId,
                    command = command,
                    timeoutMs = timeoutMs,
                    maxOutputChars = maxOutputChars,
                    filesScope = filesScope,
                )
            }
            // 已死/被 gate 退役/封禁期不新鲜的 session 不复用，重建一条在新配置下登记的
            sessions[key]?.let { existing ->
                val stale = existing.isEof || existing.pty.exitCode != null ||
                    existing.gateToken?.let { !workspaceRepository.runtimeGate.isHandleFresh(it) } == true
                if (stale) dropSession(existing)
            }
            val session = sessions[key] ?: createSession(workspace, key, filesScope)
            runCommand(session, command, timeoutMs, maxOutputChars)
        }
    }

    private suspend fun executeStatelessNonPosixRemote(
        workspaceId: String,
        command: String,
        timeoutMs: Long,
        maxOutputChars: Int,
        filesScope: String?,
    ): String {
        val label = workspaceRepository.nonPosixRemoteShellLabel(workspaceId) ?: "non-POSIX remote shell"
        var lockReports: List<me.rerere.rikkihub.data.book.history.LockReport> = emptyList()
        val result = workspaceRepository.executeCommand(
            id = workspaceId,
            command = command,
            cwd = filesScope.orEmpty(),
            timeoutMillis = timeoutMs,
            filesScope = filesScope,
            onBookLocks = { reports -> lockReports = reports },
        )
        val combined = buildString {
            if (result.stdout.isNotEmpty()) append(result.stdout)
            if (result.stderr.isNotEmpty()) {
                if (isNotEmpty() && !endsWith('\n')) append('\n')
                append(result.stderr)
            }
        }
        val renderedBody = maybeTruncatePersistentBash(
            content = trimTrailingNewline(combined),
            maxOutputChars = maxOutputChars,
            incomplete = result.truncated,
        )
        val note = "[Note: Remote host uses $label (non-POSIX); ran as a stateless single command — cwd and environment reset each call.]"
        val lockNote = if (lockReports.isNotEmpty()) {
            val paths = lockReports.joinToString(", ") { it.path }
            "[Note: Locked book content in ($paths) was restored after this command.]"
        } else null
        if (result.timedOut) {
            val seconds = (timeoutMs / 1000.0).roundToInt().coerceAtLeast(1)
            val base = appendStatusMarker(renderedBody, "[Command timed out after ${seconds}s]")
            return listOfNotNull(base, lockNote, note).joinToString("\n")
        }
        val withStatus = result.exitCode.takeIf { it != 0 }?.let {
            appendStatusMarker(renderedBody, "[exit code: $it]")
        } ?: renderedBody
        return listOfNotNull(withStatus.takeIf { it.isNotEmpty() }, lockNote, note).joinToString("\n")
    }

    /**
     * 用户请求路径的同步 close（rootfs 重装/删除前的立即停会话）：把会话从活跃表移除并
     * 请求关闭，但 join 对象必须留在 [pendingCloses] —— 随后到来的
     * [closeWorkspaceAndAwait]（publish 对账）仍然等得到它的真实退出。
     */
    fun closeWorkspace(workspaceId: String) {
        val old = synchronized(lifecycleLocks.getOrPut(workspaceId) { Any() }) {
            lifecycleRevisions.getOrPut(workspaceId) { AtomicLong() }.incrementAndGet()
            removeWorkspaceSessionsLocked(workspaceId).onEach { pendingCloses.record(it) }
        }
        if (old.isNotEmpty()) ensureReaperRunning()
        old.forEach { session ->
            session.close()
            drainPendingClose(session)
        }
    }

    /**
     * 关闭一个所属者（如一次子代理运行）自己的 shell，并等它真正退出。只影响这一个会话：
     * 不 bump 工作区 revision，同工作区其他会话照常。没有该会话时什么也不做。
     */
    suspend fun closeOwner(workspaceId: String, owner: String, filesScope: String? = null) {
        val key = persistentBashSessionKey(workspaceId, owner, filesScope)
        val session = sessionMutexes.getOrPut(key) { Mutex() }.withLock {
            synchronized(lifecycleLocks.getOrPut(workspaceId) { Any() }) {
                sessions.remove(key)?.also { pendingCloses.record(it) }
            }
        }
        sessionMutexes.remove(key)
        if (session != null) {
            runCatching { retireSession(session) }
                .onFailure { error ->
                    Log.w(TAG, "close owner bash session failed for $workspaceId", error)
                    drainPendingClose(session)
                }
        }
    }

    /** 摘除某工作区的全部会话（任意所属者）；调用方持有该工作区的 lifecycleLock。 */
    private fun removeWorkspaceSessionsLocked(workspaceId: String): List<LiveSession> =
        sessions.entries.filter { it.value.workspaceId == workspaceId }
            .mapNotNull { (key, session) -> session.takeIf { sessions.remove(key, it) } }

    /**
     * 配置发布前的真实收尾（sessionInvalidation closer）：快照式摘除活跃会话 + 扫
     * [pendingCloses] 里还没证明退出的，逐个 close + 等待唯一 waiter 报退出。
     * 任何一个在 [SESSION_CLOSE_AWAIT_MS] 内没退 => 抛 [WorkspaceGateCleanupException]
     * （调用方在 publish 回调里 => 不写库 + 欠债记录 quarantine，新配置被禁止）。
     */
    suspend fun closeWorkspaceAndAwait(workspaceId: String) {
        val snapshot = synchronized(lifecycleLocks.getOrPut(workspaceId) { Any() }) {
            lifecycleRevisions.getOrPut(workspaceId) { AtomicLong() }.incrementAndGet()
            removeWorkspaceSessionsLocked(workspaceId).forEach { pendingCloses.record(it) }
            pendingCloses.pending().filter { it.workspaceId == workspaceId }
        }
        val failures = mutableListOf<Throwable>()
        for (session in snapshot) {
            runCatching { retireSession(session) }.onFailure { err ->
                if (err is CancellationException) throw err
                failures += err
                // Keep caller failure (quarantine), while scheduling idempotent background drain so pendingCloses + gate clear once PTY exits.
                drainPendingClose(session)
                ensureReaperRunning()
            }
        }
        if (failures.isNotEmpty()) {
            throw WorkspaceGateCleanupException(
                workspaceId = workspaceId,
                pendingHandles = snapshot.size,
                causes = failures,
            )
        }
    }

    /**
     * 单个会话的串行收尾：已登记的走 gate releaseHandle（cleanupMutex 保证 close 至多一次、
     * close 成功后重试只重跑 await）；未登记的兜底 close + awaitClosed。
     * 成功后把 record 出 pendingCloses（exit 已被证明）；失败留下次重试。
     */
    private suspend fun retireSession(session: LiveSession) {
        val token = session.gateToken
        if (token != null) {
            workspaceRepository.runtimeGate.releaseHandle(token)
        } else {
            session.close()
            if (!session.pty.awaitClosed(SESSION_CLOSE_AWAIT_MS)) {
                throw IllegalStateException(
                    "workspace bash session did not exit within ${SESSION_CLOSE_AWAIT_MS}ms"
                )
            }
        }
        pendingCloses.complete(session)
    }

    /** 同步 close 或超时失败后的幂等后台收尾：等待真退出后重走 gate releaseHandle（若已登记）再出 pendingCloses。 */
    private fun drainPendingClose(session: LiveSession) {
        if (!session.drainActive.compareAndSet(false, true)) return
        scope.launch {
            var completed = false
            try {
                try {
                    retireSession(session)
                    completed = true
                } catch (c: CancellationException) {
                    throw c
                } catch (error: Throwable) {
                    Log.w(TAG, "bash session retire failed for ${session.workspaceId}", error)
                    session.pty.awaitExit()
                    // Once the PTY exit is proven, retry retireSession so gate handle + pendingCloses stay consistent.
                    if (session.gateToken != null) {
                        retireSession(session)
                    } else {
                        pendingCloses.complete(session)
                    }
                    completed = true
                }
            } catch (c: CancellationException) {
                throw c
            } catch (error: Throwable) {
                Log.w(TAG, "bash session background drain failed for ${session.workspaceId}", error)
            } finally {
                if (!completed) {
                    session.drainActive.set(false)
                }
            }
        }
    }

    /** 从活跃表摘除 + 记录 pendingCloses + 请求关闭 + 后台 drain（不等待退出）。 */
    private fun dropSession(session: LiveSession) {
        var recorded = false
        synchronized(lifecycleLocks.getOrPut(session.workspaceId) { Any() }) {
            if (sessions.remove(session.key, session)) {
                pendingCloses.record(session)
                recorded = true
            }
        }
        if (recorded) ensureReaperRunning()
        session.close()
        drainPendingClose(session)
    }

    fun closeAll() {
        sessions.values.map { it.workspaceId }.distinct().forEach { closeWorkspace(it) }
    }

    private suspend fun createSession(workspace: WorkspaceEntity, key: String, filesScope: String?): LiveSession {
        val workspaceId = workspace.id
        val lifecycleLock = lifecycleLocks.getOrPut(workspaceId) { Any() }
        val revision = lifecycleRevisions.getOrPut(workspaceId) { AtomicLong() }.get()
        val toolEpoch = workspaceRepository.runtimeGate.currentToolEpoch(workspaceId, BuiltinToolIds.BASH)
        val viewEpoch = workspaceRepository.runtimeGate.currentViewEpoch(workspaceId)
        currentCoroutineContext().ensureActive()
        // The backend binds the exposed mounts and re-validates device directories
        // (a vanished source fails the shell start).
        // HANDLE_CREATION 准入 + spawn + 登记前 epoch/validate 复查全部由 gate.createHandle
        // 提供（MODEL_BASH + {bash}：bash 工具开关与结构变更都波及它，其他工具开关不动它）；
        // spawn 在封禁期被波及会收到 victim 取消，spawn 完到登记之间的窗口由 gate 兜底收尾。
        val handle = workspaceRepository.runtimeGate.createHandle(
            workspaceId = workspaceId,
            handleClass = WorkspaceHandleClass.MODEL_BASH,
            stableIds = setOf(BuiltinToolIds.BASH),
            expectedViewEpoch = viewEpoch,
            expectedToolEpochs = mapOf(BuiltinToolIds.BASH to toolEpoch),
            close = { s: LiveSession -> s.close() },
            awaitClosed = { s: LiveSession ->
                if (!s.pty.awaitClosed(SESSION_CLOSE_AWAIT_MS)) {
                    throw IllegalStateException(
                        "workspace bash session did not exit within ${SESSION_CLOSE_AWAIT_MS}ms"
                    )
                }
            },
            spawn = {
                val pty = workspaceRepository.openShell(workspaceId, me.rerere.workspace.WorkspaceShellRequest(
                    rows = 24,
                    columns = 80,
                    patchOptions = me.rerere.workspace.RootfsPatchOptionsSpec(nameservers = appContext.activeDnsServers()),
                    requireInitialCwd = workspace.remoteEnabled,
                    disableHistory = true,
                ), filesScope = filesScope)
                LiveSession(workspaceId = workspaceId, key = key, pty = pty)
            },
        )
        val session = handle.value.also { it.gateToken = handle.token }
        try {
            // Explicit readiness handshake instead of a blind 150ms sleep:
            // splitting the ready marker from '0' ensures echoed input never matches <readyMarker>0\n,
            // and using $'...' verifies POSIX/ash quoting works before publishing the session.
            val readyMarker = "__DSH_PERSISTENT_BASH_READY_${UUID.randomUUID()}:"
            val readyWaiter = session.beginCapture(readyMarker)
            val outcome = try {
                withTimeoutOrNull(PERSISTENT_BASH_INIT_TIMEOUT_MS) {
                    session.write("stty -echo 2>/dev/null || true; printf '%s%s\\n' \$'$readyMarker' '0'\n")
                    readyWaiter.await()
                }
            } finally {
                session.endCapture()
            }
            when (outcome) {
                is LiveSession.CaptureOutcome.Completed -> session.clearScrollback()
                is LiveSession.CaptureOutcome.Eof -> throw IllegalStateException(
                    "Persistent bash shell exited during initialization (check workspace directory or remote login shell)",
                )
                null -> throw IllegalStateException(
                    "Persistent bash shell initialization timed out after ${PERSISTENT_BASH_INIT_TIMEOUT_MS / 1000L}s",
                )
            }
            currentCoroutineContext().ensureActive()
            synchronized(lifecycleLock) {
                // 登记后仍可能被并发 publish 退役/封禁：isHandleFresh=false 时不能把
                // 一条已被 gate 判死的 session 发布进活跃表
                if (lifecycleRevisions.getValue(workspaceId).get() != revision ||
                    workspaceRepository.runtimeGate.currentToolEpoch(workspaceId, BuiltinToolIds.BASH) != toolEpoch ||
                    workspaceRepository.runtimeGate.currentViewEpoch(workspaceId) != viewEpoch ||
                    !workspaceRepository.runtimeGate.isHandleFresh(handle.token)
                ) throw WorkspacePolicyCancellationException(workspaceId)
                sessions[key] = session
            }
            ensureReaperRunning()
            return session
        } catch (error: Throwable) {
            // 孤儿收尾也要有界等待真退出（releaseHandle 内部串行门幂等），失败 suppressed
            withContext(NonCancellable) {
                runCatching { retireSession(session) }.onFailure { error.addSuppressed(it) }
            }
            throw error
        }
    }

    private suspend fun runCommand(
        session: LiveSession,
        command: String,
        timeoutMs: Long,
        maxOutputChars: Int,
    ): String {
        session.lastUsedAtMs = monotonicMs()
        val marker = persistentBashMarkers()
        val wrapped = wrapPersistentBashCommand(command, marker)
        session.clearScrollback()
        val waiter = session.beginCapture(marker.end, marker.start)
        try {
            session.write("$wrapped\n")
            val outcome = withTimeoutOrNull(timeoutMs) { waiter.await() }
            if (outcome is LiveSession.CaptureOutcome.Completed) {
                outcome.captured?.let { return renderPersistentBashCaptured(it, maxOutputChars) }
            }

            val snapshot = (outcome as? LiveSession.CaptureOutcome.Eof)?.snapshot ?: session.snapshot()
            commandOutputFromScrollback(snapshot.text, marker)?.let {
                return renderPersistentBashCaptured(it, maxOutputChars)
            }

            if (outcome is LiveSession.CaptureOutcome.Eof || session.isEof) {
                // PTY EOF 时 waitFor 线程可能还没回填 exitCode, 留一点宽限
                withTimeoutOrNull(PTY_EXIT_GRACE_MS) {
                    while (session.pty.exitCode == null) delay(25)
                }
                val partial = partialOutputFromScrollback(
                    text = snapshot.text,
                    marker = marker,
                    fallback = snapshot.text,
                    fallbackTruncated = snapshot.truncated,
                )
                val rendered = renderPersistentBashShellExit(
                    renderPersistentBashCaptured(partial, maxOutputChars),
                    session.pty.exitCode,
                )
                reset(session)
                return listOf(rendered, SHELL_RESET_MESSAGE).filter { it.isNotEmpty() }.joinToString("\n")
            }

            val partial = renderPersistentBashCaptured(
                partialOutputFromScrollback(
                    text = snapshot.text,
                    marker = marker,
                    fallback = snapshot.text,
                    fallbackTruncated = snapshot.truncated,
                ),
                maxOutputChars,
            )
            reset(session)
            return renderPersistentBashTimeout(partial, timeoutMs)
        } catch (cancelled: CancellationException) {
            // A cancelled command can have partial side effects; never reuse its shell.
            runCatching { reset(session) }.onFailure { cancelled.addSuppressed(it) }
            throw cancelled
        } finally {
            session.lastUsedAtMs = monotonicMs()
            session.endCapture()
        }
    }

    private fun reset(session: LiveSession) {
        dropSession(session)
    }

    private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L

    private class CaptureRequest(
        val endMarker: String,
        val startMarker: String?,
        val result: CompletableDeferred<LiveSession.CaptureOutcome>,
    )

    internal class LiveSession(
        val workspaceId: String,
        /** 会话表键（[persistentBashSessionKey]）：工作区 + 可选所属者。 */
        val key: String,
        val pty: me.rerere.workspace.WorkspacePty,
    ) {
        sealed interface CaptureOutcome {
            data class Completed(val captured: PersistentBashCaptured?) : CaptureOutcome
            data class Eof(val snapshot: Snapshot) : CaptureOutcome
        }
        /** gate 登记的 handle token：victim 清理/releaseHandle 共用这个身份，
         *  正常关闭路径统一走 releaseHandle（close+awaitClosed 串行门）。 */
        var gateToken: WorkspaceHandleToken? = null
        @Volatile var lastUsedAtMs: Long = System.nanoTime() / 1_000_000L
        internal val drainActive = AtomicBoolean(false)
        private val lock = Any()
        private val closed = AtomicBoolean(false)
        private val scrollback = StringBuilder()
        private var truncated: Boolean = false
        private var eof: Boolean = false
        private var pendingCapture: CaptureRequest? = null

        init {
            thread(name = "workspace-persistent-bash-$workspaceId", isDaemon = true) {
                val decoder = IncrementalUtf8Decoder()
                val buffer = ByteArray(PERSISTENT_BASH_READ_BUFFER_BYTES)
                try {
                    while (!closed.get()) {
                        val n = pty.read(buffer)
                        if (n < 0) break
                        if (n == 0) continue
                        val text = decoder.decode(buffer, n)
                        if (text.isEmpty()) continue
                        synchronized(lock) {
                            appendLocked(text)
                            checkPendingLocked()
                        }
                    }
                } finally {
                    val tail = decoder.finish()
                    synchronized(lock) {
                        if (tail.isNotEmpty()) appendLocked(tail)
                        eof = true
                        checkPendingLocked()
                    }
                }
            }
        }

        val isEof: Boolean
            get() = synchronized(lock) { eof }

        suspend fun write(text: String) {
            pty.write(text.toByteArray(Charsets.UTF_8))
        }

        fun clearScrollback() {
            synchronized(lock) {
                scrollback.setLength(0)
                truncated = false
            }
        }

        fun snapshot(): Snapshot = synchronized(lock) {
            Snapshot(text = scrollback.toString(), truncated = truncated)
        }

        /**
         * 注册一次性的 end-marker 等待: reader 线程在 scrollback 中检测到完整 `<endMarker><digits>\r?\n`
         * 或到达 EOF 时在同一把锁内拍定结果并 complete 返回的 deferred, 免疫回显与后续输出裁剪竞态。
         */
        fun beginCapture(endMarker: String, startMarker: String? = null): CompletableDeferred<CaptureOutcome> {
            val deferred = CompletableDeferred<CaptureOutcome>()
            synchronized(lock) {
                pendingCapture = CaptureRequest(endMarker, startMarker, deferred)
                checkPendingLocked()
            }
            return deferred
        }

        fun endCapture() {
            synchronized(lock) {
                pendingCapture = null
            }
        }

        private fun checkPendingLocked() {
            val request = pendingCapture ?: return
            if (hasCompletedEndMarker(scrollback, request.endMarker)) {
                val captured = request.startMarker?.let { start ->
                    commandOutputFromScrollback(scrollback.toString(), PersistentBashMarkers(start, request.endMarker))
                }
                pendingCapture = null
                request.result.complete(CaptureOutcome.Completed(captured))
            } else if (eof) {
                val snap = Snapshot(text = scrollback.toString(), truncated = truncated)
                pendingCapture = null
                request.result.complete(CaptureOutcome.Eof(snap))
            }
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            synchronized(lock) {
                eof = true
                pendingCapture?.let { req ->
                    pendingCapture = null
                    req.result.complete(CaptureOutcome.Eof(Snapshot(text = scrollback.toString(), truncated = truncated)))
                }
            }
            pty.close()
        }

        private fun appendLocked(chunk: String) {
            scrollback.append(chunk)
            val limit = PERSISTENT_BASH_MAX_OUTPUT_CHARS * 4
            if (scrollback.length > limit) {
                truncated = true
                var drop = scrollback.length - PERSISTENT_BASH_MAX_OUTPUT_CHARS * 2
                if (drop in 1 until scrollback.length &&
                    scrollback[drop - 1].isHighSurrogate() &&
                    scrollback[drop].isLowSurrogate()
                ) {
                    drop++
                }
                scrollback.delete(0, drop)
            }
        }

        data class Snapshot(
            val text: String,
            val truncated: Boolean,
        )
    }
}

/**
 * 增量 UTF-8 解码器：在输入缓冲中保留跨 chunk 的未完整多字节前缀，并在输出缓冲满时循环排空，
 * 避免 PTY 分片读入切分中文/emoji 或截断单次输出。
 */
internal class IncrementalUtf8Decoder(
    byteBufferCapacity: Int = PERSISTENT_BASH_READ_BUFFER_BYTES + 4,
    charBufferCapacity: Int = PERSISTENT_BASH_READ_BUFFER_BYTES,
) {
    private val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private val inBuf = ByteBuffer.allocate(byteBufferCapacity.coerceAtLeast(4))
    private val outBuf = CharBuffer.allocate(charBufferCapacity.coerceAtLeast(2))

    fun decode(bytes: ByteArray, length: Int = bytes.size): String {
        if (length <= 0) return ""
        var result: StringBuilder? = null
        var singleShot: String? = null
        var offset = 0
        while (offset < length) {
            val chunk = minOf(length - offset, inBuf.remaining())
            inBuf.put(bytes, offset, chunk)
            offset += chunk
            inBuf.flip()
            while (true) {
                outBuf.clear()
                val cr = decoder.decode(inBuf, outBuf, false)
                outBuf.flip()
                if (outBuf.hasRemaining()) {
                    if (result == null && singleShot == null && offset == length && !cr.isOverflow) {
                        singleShot = outBuf.toString()
                    } else {
                        val sb = result ?: StringBuilder().also {
                            singleShot?.let(it::append)
                            singleShot = null
                            result = it
                        }
                        sb.append(outBuf)
                    }
                }
                if (!cr.isOverflow) break
            }
            inBuf.compact()
        }
        return result?.toString() ?: singleShot.orEmpty()
    }

    fun finish(): String {
        val sb = StringBuilder()
        inBuf.flip()
        while (true) {
            outBuf.clear()
            val cr = decoder.decode(inBuf, outBuf, true)
            outBuf.flip()
            if (outBuf.hasRemaining()) sb.append(outBuf)
            if (!cr.isOverflow) break
        }
        while (true) {
            outBuf.clear()
            val cr = decoder.flush(outBuf)
            outBuf.flip()
            if (outBuf.hasRemaining()) sb.append(outBuf)
            if (!cr.isOverflow) break
        }
        inBuf.clear()
        decoder.reset()
        return sb.toString()
    }
}

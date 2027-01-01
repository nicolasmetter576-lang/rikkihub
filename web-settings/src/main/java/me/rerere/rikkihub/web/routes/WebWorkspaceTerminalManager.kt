package me.rerere.rikkihub.web.routes

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceGateCleanupException
import me.rerere.rikkihub.utils.activeDnsServers
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.NotFoundException
import me.rerere.rikkihub.web.TooManyRequestsException
import me.rerere.workspace.RootfsPatchOptionsSpec
import me.rerere.workspace.WorkspacePendingCloses
import me.rerere.workspace.WorkspacePty
import me.rerere.workspace.WorkspaceShellRequest
import me.rerere.workspace.WorkspaceShellStatus
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "WebWorkspaceTerminal"
private const val MAX_SESSIONS_PER_WORKSPACE = 4
private const val MAX_SESSIONS_TOTAL = 8
private const val ATTACH_TIMEOUT_MS = 60_000L
private const val REAPER_INTERVAL_MS = 30_000L
// publish 对账等待 PTY 真退出的上限：超时按失败上报 (quarantine), 不冒充已退出
private const val SESSION_CLOSE_AWAIT_MS = 5_000L

class WebWorkspaceTerminalManager(
    context: Context,
    private val workspaceRepository: WorkspaceRepository,
) {
    private val appContext = context.applicationContext
    private val sessions = ConcurrentHashMap<String, LiveSession>()
    // Single short-held lock protecting quotas, in-flight reservations, workspace/global revisions, and pendingClose handoffs.
    private val stateLock = Any()
    private val pendingReservations = LinkedHashMap<String, String>() // sessionId -> workspaceId
    private val lifecycleRevisions = HashMap<String, Long>()
    private var globalCloseGeneration: Long = 0L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    // 已请求 close、唯一 waiter 尚未证明退出的会话：suspend closer 的 join 对象来源，
    // 同步 close 从 sessions 移除后绝不能丢掉它们
    private val pendingCloses = WorkspacePendingCloses<LiveSession>()
    private val reaperLock = Any()
    private var reaperJob: Job? = null

    init {
        // publish 前对账的 suspend closer：真实 close + 等待退出；失败抛出 => publish
        // 不写库/欠债记录 quarantine
        workspaceRepository.sessionInvalidation.register("web-terminal") { id, _ ->
            closeWorkspaceAndAwait(id)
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
        reaperJob = scope.launch {
            val self = currentCoroutineContext().job
            try {
                while (true) {
                    delay(REAPER_INTERVAL_MS)
                    reapDeadSessions()
                    val shouldStop = synchronized(reaperLock) {
                        if (!hasReaperWork()) {
                            if (reaperJob === self) reaperJob = null
                            true
                        } else {
                            false
                        }
                    }
                    if (shouldStop) return@launch
                }
            } finally {
                synchronized(reaperLock) {
                    if (reaperJob === self) {
                        reaperJob = null
                        // Atomic successor handoff so work arriving right at exit never loses its reaper.
                        if (scope.isActive && hasReaperWork()) {
                            startReaperLocked()
                        }
                    }
                }
            }
        }
    }

    suspend fun createSession(workspaceId: String, cols: Int, rows: Int): LiveSession {
        val gateId = workspaceRepository.cliHostGateId(workspaceId)
        return workspaceRepository.runtimeGate.withOperation(
            workspaceId = gateId,
            kind = me.rerere.rikkihub.data.workspace.WorkspaceOperationKind.HANDLE_CREATION,
            handleClass = me.rerere.rikkihub.data.workspace.WorkspaceHandleClass.USER_TERMINAL,
            expectedViewEpoch = workspaceRepository.runtimeGate.currentViewEpoch(gateId),
        ) { createSessionInternal(workspaceId, gateId, cols, rows) }
    }

    private suspend fun createSessionInternal(workspaceId: String, gateId: String, cols: Int, rows: Int): LiveSession {
        val isStandaloneShared = workspaceId == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID
        if (!isStandaloneShared) {
            val workspace = workspaceRepository.getById(workspaceId)
                ?: throw NotFoundException("Workspace not found")
            if (workspace.isSandbox) {
                throw BadRequestException("Interactive terminal is not supported for cloud sandbox workspaces")
            }
            if (!workspace.remoteEnabled && workspace.shellStatus != WorkspaceShellStatus.READY.name) {
                throw BadRequestException("Workspace shell is not ready")
            }
        }
        val viewEpoch = workspaceRepository.runtimeGate.currentViewEpoch(gateId)
        if (workspaceRepository.runtimeGate.snapshot(gateId).let { it.sealed || it.closed }) {
            throw BadRequestException("Workspace configuration is changing or unavailable")
        }
        if (!workspaceRepository.rootfsReady(workspaceId)) {
            throw BadRequestException("Workspace rootfs is not installed")
        }

        val sessionId = UUID.randomUUID().toString()
        val clampedCols = cols.coerceIn(20, 300)
        val clampedRows = rows.coerceIn(8, 120)
        val revision: Long
        val closeGen: Long

        // Reserve quota under short stateLock, then release BEFORE slow local/SSH openShell I/O.
        synchronized(stateLock) {
            val pendingList = pendingCloses.pending()
            val totalCount = sessions.size + pendingReservations.size + pendingList.size
            val wsCount = sessions.values.count { it.workspaceId == workspaceId } +
                pendingReservations.values.count { it == workspaceId } +
                pendingList.count { it.workspaceId == workspaceId }
            if (totalCount >= MAX_SESSIONS_TOTAL || wsCount >= MAX_SESSIONS_PER_WORKSPACE) {
                throw TooManyRequestsException("Too many terminal sessions")
            }
            revision = lifecycleRevisions[workspaceId] ?: 0L
            closeGen = globalCloseGeneration
            pendingReservations[sessionId] = workspaceId
        }

        var createdPty: WorkspacePty? = null
        var published = false
        var orphanSession: LiveSession? = null
        try {
            val pty = workspaceRepository.openShell(
                workspaceId = workspaceId,
                request = WorkspaceShellRequest(
                    rows = clampedRows,
                    columns = clampedCols,
                    patchOptions = RootfsPatchOptionsSpec(nameservers = appContext.activeDnsServers()),
                ),
                onCreated = { createdPty = it },
            )
            currentCoroutineContext().ensureActive()
            val live = LiveSession(
                id = sessionId,
                workspaceId = workspaceId,
                createdAt = System.currentTimeMillis(),
                cols = clampedCols,
                rows = clampedRows,
                pty = pty,
            )
            synchronized(stateLock) {
                if (globalCloseGeneration != closeGen ||
                    (lifecycleRevisions[workspaceId] ?: 0L) != revision ||
                    workspaceRepository.runtimeGate.currentViewEpoch(gateId) != viewEpoch ||
                    workspaceRepository.runtimeGate.snapshot(gateId).let { it.sealed || it.closed }
                ) {
                    pendingReservations.remove(sessionId)
                    pendingCloses.record(live)
                    orphanSession = live
                    throw BadRequestException("Workspace terminal creation became stale")
                }
                sessions[sessionId] = live
                pendingReservations.remove(sessionId)
                published = true
            }
            // 60s 内没有 WS 接手就关掉, 避免僵尸 PTY 常驻
            live.attachTimeoutJob = scope.launch {
                delay(ATTACH_TIMEOUT_MS)
                if (!live.attached.get()) {
                    Log.w(TAG, "Terminal session $sessionId was never attached, closing")
                    close(sessionId)
                }
            }
            ensureReaperRunning()
            return live
        } catch (failure: Throwable) {
            if (!published) {
                val orphan = synchronized(stateLock) {
                    pendingReservations.remove(sessionId)
                    orphanSession ?: createdPty?.let { pty ->
                        LiveSession(
                            id = sessionId,
                            workspaceId = workspaceId,
                            createdAt = System.currentTimeMillis(),
                            cols = clampedCols,
                            rows = clampedRows,
                            pty = pty,
                        ).also { pendingCloses.record(it) }
                    }
                }
                if (orphan != null) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        orphan.attachTimeoutJob?.cancel()
                        runCatching { orphan.pty.close() }.onFailure { failure.addSuppressed(it) }
                        val exited = runCatching { orphan.pty.awaitClosed(SESSION_CLOSE_AWAIT_MS) }.getOrDefault(false)
                        if (exited) {
                            pendingCloses.complete(orphan)
                        } else {
                            failure.addSuppressed(
                                IllegalStateException("terminal session did not exit within ${SESSION_CLOSE_AWAIT_MS}ms")
                            )
                            drainPendingClose(orphan)
                            ensureReaperRunning()
                        }
                    }
                }
            }
            throw failure
        }
    }

    fun get(sessionId: String): LiveSession =
        sessions[sessionId] ?: throw NotFoundException("Terminal session not found")

    /** WS handler 接手会话时调用, 取消未接管的自动关闭 */
    fun markAttached(sessionId: String) {
        sessions[sessionId]?.let { session ->
            session.attached.set(true)
            session.attachTimeoutJob?.cancel()
        }
    }

    /**
     * 用户/WS 路径的同步 close：移除活跃表 + 请求关闭。join 对象记录到
     * [pendingCloses] 直到唯一 waiter 证明退出，晚到的 closeWorkspaceAndAwait
     * 仍能等到它。
     */
    fun close(sessionId: String) {
        val session = synchronized(stateLock) {
            sessions.remove(sessionId)?.also { pendingCloses.record(it) }
        } ?: return
        ensureReaperRunning()
        session.attachTimeoutJob?.cancel()
        scope.launch(Dispatchers.IO) {
            runCatching { session.pty.close() }
            drainPendingClose(session)
        }
    }

    private fun drainPendingClose(session: LiveSession) {
        if (!session.drainActive.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            var completed = false
            try {
                session.pty.awaitExit()
                pendingCloses.complete(session)
                completed = true
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                Log.w(TAG, "Waiting for terminal session ${session.id} exit failed", e)
            } finally {
                if (!completed) {
                    session.drainActive.set(false)
                }
            }
        }
    }

    /**
     * 配置发布前的真实收尾：快照式摘除该 workspace 的会话（含 pendingCloses 里
     * 已请求关闭但还没证明退出的），逐个 close + 等待唯一 waiter 报退出。
     * 任何一个超时未退 => 抛 WorkspaceGateCleanupException，publish 中止并 quarantine。
     */
    suspend fun closeWorkspace(workspaceId: String) = closeWorkspaceAndAwait(workspaceId)

    suspend fun closeWorkspaceAndAwait(workspaceId: String) {
        val stale = synchronized(stateLock) {
            lifecycleRevisions[workspaceId] = (lifecycleRevisions[workspaceId] ?: 0L) + 1L
            val active = sessions.values.filter { it.workspaceId == workspaceId }.mapNotNull { live ->
                sessions.remove(live.id, live).takeIf { it }?.let {
                    pendingCloses.record(live)
                    live
                }
            }
            (active + pendingCloses.pending().filter { it.workspaceId == workspaceId }).distinct()
        }
        val failures = mutableListOf<Throwable>()
        for (live in stale) {
            runCatching {
                live.attachTimeoutJob?.cancel()
                withContext(Dispatchers.IO) {
                    live.pty.close()
                }
                if (!live.pty.awaitClosed(SESSION_CLOSE_AWAIT_MS)) {
                    throw IllegalStateException(
                        "terminal session ${live.id} did not exit within ${SESSION_CLOSE_AWAIT_MS}ms"
                    )
                }
            }.onSuccess {
                pendingCloses.complete(live)
            }.onFailure { err ->
                if (err is CancellationException) throw err
                failures += err
                // Keep waiting in background so once the PTY actually exits, pendingCloses is drained cleanly.
                drainPendingClose(live)
                ensureReaperRunning()
            }
        }
        if (failures.isNotEmpty()) {
            throw WorkspaceGateCleanupException(
                workspaceId = workspaceId,
                pendingHandles = stale.size,
                causes = failures,
            )
        }
    }

    fun closeAll() {
        val snapshot = synchronized(stateLock) {
            globalCloseGeneration++
            val all = sessions.values.toList()
            sessions.clear()
            all.forEach { pendingCloses.record(it) }
            all
        }
        if (snapshot.isNotEmpty()) ensureReaperRunning()
        snapshot.forEach { session ->
            session.attachTimeoutJob?.cancel()
            scope.launch(Dispatchers.IO) {
                runCatching { session.pty.close() }
                drainPendingClose(session)
            }
        }
    }

    private fun reapDeadSessions() {
        for (session in sessions.values.toList()) {
            try {
                if (session.pty.exitCode != null) {
                    Log.d(TAG, "Reaping dead terminal session ${session.id}")
                    close(session.id)
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                Log.w(TAG, "Reaping dead terminal session ${session.id} failed", e)
            }
        }
        for (session in pendingCloses.pending()) {
            try {
                if (session.pty.exitCode != null) {
                    pendingCloses.complete(session)
                } else if (!session.drainActive.get()) {
                    drainPendingClose(session)
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                Log.w(TAG, "Sweeping pending terminal close ${session.id} failed", e)
            }
        }
    }

    // Regular class (identity equality/hashCode) so mutable fields never corrupt WorkspacePendingCloses LinkedHashSet.
    class LiveSession(
        val id: String,
        val workspaceId: String,
        val createdAt: Long,
        val cols: Int,
        val rows: Int,
        val pty: WorkspacePty,
        val attached: AtomicBoolean = AtomicBoolean(false),
        @Volatile var attachTimeoutJob: Job? = null,
    ) {
        internal val drainActive = AtomicBoolean(false)
    }
}

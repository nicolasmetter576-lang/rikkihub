package me.rerere.rikkihub.data.cli

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceHandleClass
import me.rerere.rikkihub.data.workspace.WorkspaceHandleToken
import me.rerere.rikkihub.data.workspace.WorkspaceOperationKind
import me.rerere.rikkihub.utils.activeDnsServers
import me.rerere.workspace.RootfsPatchOptionsSpec
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.WorkspaceSubprocess
import me.rerere.workspace.WorkspaceSubprocessRequest
import kotlin.uuid.Uuid

/** Everything needed to run (or reuse) the agent process of one conversation. */
data class CliLaunch(
    val conversationId: Uuid,
    val agent: CliAgent,
    val workspaceId: String,
    /** FILES directory the conversation is confined to; null = the whole workspace. */
    val filesScope: String?,
    /** Guest working directory. */
    val cwd: String,
    /** Assistant prompt for agents that take it as a file ([CliAgent.usesPromptFile]); its hash keys the process. */
    val promptFileText: String?,
    /** Canonical host profile directory bound at `/.rikkihub-agy` for non-RAW built-in `agy`; null otherwise. */
    val agyProfileMountSource: java.io.File? = null,
    /** Agent name passed to `agy acp --agent <name>`; null in RAW_AGY or non-agy agents. */
    val agyAgentName: String? = null,
    /** Whether to attach a process-scoped [AcpLocalBridge] (`/mcp` + `/hook`) to this process. */
    val useLocalBridge: Boolean = false,
    /** True when borrowing a shared container in isolated pure-chat mode (empty `/workspace`, skip `watchingBook`). */
    val usesSharedWorkspace: Boolean = false,
    /** Minimal exposed mount targets when [usesSharedWorkspace] is true (e.g. `/upload` for attachments). */
    val exposedTargetsOverride: Set<String> = emptySet(),
)

/** Another conversation's CLI is running a turn; only one agent process is kept (memory). */
class CliBusyException(val conversationId: Uuid) : IllegalStateException("Another CLI conversation is running")

/** The agent's executable is missing in the workspace (exit 127). */
class CliNotInstalledException(val agent: CliAgent, detail: String) :
    IllegalStateException("${agent.executable} is not installed in this workspace: $detail")

/** `curl` is missing inside the workspace rootfs, preventing `guard.sh` from calling the local guard bridge. */
class CliHookDependencyMissingException(
    val agent: CliAgent,
    val installCommand: String = CliAgent.INSTALL_CURL_COMMAND,
) : IllegalStateException("curl is not installed in this workspace; required for RikkiHub agy guard")

/** Direct PC (remote SSH) workspaces do not support local ACP/CLI sessions. */
class CliRemoteWorkspaceUnsupportedException(message: String) : IllegalStateException(message)

/** How the user answered a CLI permission card. */
sealed interface CliApprovalDecision {
    data class Approve(val always: Boolean = false) : CliApprovalDecision
    data class Deny(val reason: String = "") : CliApprovalDecision
}

/** The live agent process as the UI sees it. */
data class CliProcessState(
    val conversationId: Uuid,
    val agentId: String,
    val agent: AcpAgentInfo?,
    val runtime: StateFlow<AcpRuntimeInfo>,
    val busy: Boolean,
)

/**
 * Owns the workspace CLI agent processes: at most one at a time ([withAgent] reuses it for the
 * same conversation and settings, retires an idle one for another conversation, refuses while
 * another conversation's turn runs). Processes are gate handles of class
 * [WorkspaceHandleClass.CLI_SESSION]: structural workspace changes close them; tool toggles do not.
 * Idle processes go after [IDLE_TIMEOUT_MS] or when the system trims memory; the next turn
 * resumes the saved ACP session.
 */
class AcpSessionManager internal constructor(
    context: Context,
    private val workspaceRepository: WorkspaceRepository,
    /** Earlier-chat folders; each agent process gets its conversation's bound at [CliHistory.GUEST_DIR]. */
    val history: CliHistory,
    val profileStore: AgyProfileStore? = null,
    val guardConfigStore: AgyGuardConfigStore = AgyGuardConfigStore(),
    private val idleTimeoutMs: Long = IDLE_TIMEOUT_MS,
    private val backgroundIdleTimeoutMs: Long = BACKGROUND_IDLE_TIMEOUT_MS,
    private val nowMonoMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val checkCurlAvailable: suspend (workspaceId: String) -> Boolean = { wsId -> workspaceRepository.hasRootfsCurl(wsId) },
) {
    constructor(
        context: Context,
        workspaceRepository: WorkspaceRepository,
        history: CliHistory,
        profileStore: AgyProfileStore? = null,
        guardConfigStore: AgyGuardConfigStore = AgyGuardConfigStore(),
    ) : this(
        context = context,
        workspaceRepository = workspaceRepository,
        history = history,
        profileStore = profileStore,
        guardConfigStore = guardConfigStore,
        idleTimeoutMs = IDLE_TIMEOUT_MS,
        backgroundIdleTimeoutMs = BACKGROUND_IDLE_TIMEOUT_MS,
        nowMonoMs = { System.nanoTime() / 1_000_000L },
    )

    class Live internal constructor(
        val launch: CliLaunch,
        val session: AcpSession,
        internal val process: WorkspaceSubprocess,
        internal val promptFile: String?,
        val bridge: AcpLocalBridge? = null,
        initialMonoMs: Long = System.nanoTime() / 1_000_000L,
    ) {
        internal var token: WorkspaceHandleToken? = null
        @Volatile internal var busy = false
        private val worldInfoLock = Any()
        private var worldInfoSessionId: String? = null
        private val injectedWorldInfoHashes = LinkedHashMap<String, String>()

        /** Snapshot of non-constant WorldInfo hashes already injected during [acpSessionId]. */
        fun worldInfoInjectedSnapshot(acpSessionId: String): Map<String, String> = synchronized(worldInfoLock) {
            if (worldInfoSessionId != acpSessionId) emptyMap() else LinkedHashMap(injectedWorldInfoHashes)
        }

        /** Records newly injected non-constant WorldInfo hashes for [acpSessionId], clearing on session change. */
        fun recordInjectedWorldInfo(acpSessionId: String, newlyInjected: Map<String, String>) = synchronized(worldInfoLock) {
            if (worldInfoSessionId != acpSessionId) {
                worldInfoSessionId = acpSessionId
                injectedWorldInfoHashes.clear()
            }
            injectedWorldInfoHashes.putAll(newlyInjected)
        }
        @Volatile internal var lastUsedMonoMs = initialMonoMs
    }

    private class PendingStart(
        val launch: CliLaunch,
        @Volatile var cancelled: Boolean = false,
        @Volatile var startJob: Job? = null,
    ) {
        fun cancelStart() {
            cancelled = true
            startJob?.cancel(CancellationException("CLI session closed while starting"))
        }
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private val timerLock = Any()
    @Volatile
    private var live: Live? = null
    private var starting: PendingStart? = null
    private var retireJob: Job? = null
    private var retireGeneration: Long = 0L
    private var appInBackground: Boolean = false
    private val pendingApprovals = java.util.concurrent.ConcurrentHashMap<Pair<Uuid, String>, CompletableDeferred<CliApprovalDecision>>()

    private val _state = MutableStateFlow<CliProcessState?>(null)
    val state: StateFlow<CliProcessState?> = _state.asStateFlow()

    init {
        // No legacy session closer: structural changes reach the process as a gate victim (its handle),
        // and a closer taking [mutex] could wait on a start that waits on the same sealed gate.
        appContext.registerComponentCallbacks(object : ComponentCallbacks2 {
            override fun onTrimMemory(level: Int) {
                onSystemTrimMemory(level)
            }

            override fun onConfigurationChanged(newConfig: Configuration) = Unit

            @Deprecated("Deprecated in Java")
            override fun onLowMemory() {
                scope.launch { retireIdleImmediate() }
            }
        })
    }

    fun onAppBackgroundChanged(inBackground: Boolean) {
        synchronized(timerLock) {
            appInBackground = inBackground
            val existing = live
            if (existing == null || existing.busy) {
                cancelRetireLocked()
                return
            }
            if (inBackground) {
                scheduleRetireLocked(existing, backgroundIdleTimeoutMs, backgroundIdleTimeoutMs)
            } else {
                val elapsed = (nowMonoMs() - existing.lastUsedMonoMs).coerceAtLeast(0L)
                val remaining = (idleTimeoutMs - elapsed).coerceAtLeast(0L)
                scheduleRetireLocked(existing, remaining, idleTimeoutMs)
            }
        }
    }

    fun onSystemTrimMemory(level: Int) {
        @Suppress("DEPRECATION")
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> {
                scope.launch { retireIdleImmediate() }
            }
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> {
                synchronized(timerLock) {
                    // Ignore late UI_HIDDEN after returning to foreground; ProcessLifecycleOwner
                    // ON_START/ON_STOP is authoritative for foreground/background mode transitions.
                    if (!appInBackground) return
                    val existing = live
                    if (existing != null && !existing.busy && retireJob?.isActive != true) {
                        scheduleRetireLocked(existing, backgroundIdleTimeoutMs, backgroundIdleTimeoutMs)
                    }
                }
            }
        }
    }

    private fun cancelRetireLocked() {
        retireGeneration++
        retireJob?.cancel()
        retireJob = null
    }

    private fun scheduleRetireLocked(target: Live, delayMs: Long, minIdleMs: Long) {
        retireGeneration++
        val gen = retireGeneration
        retireJob?.cancel()
        retireJob = scope.launch {
            if (delayMs > 0L) delay(delayMs)
            retireIdleForGeneration(target, gen, minIdleMs)
        }
    }

    /**
     * Runs [block] with the conversation's agent process, started and initialized if needed,
     * inside a gate GENERATION operation so workspace changes wait for (or cancel) the turn.
     */
    suspend fun <T> withAgent(launch: CliLaunch, block: suspend (Live) -> T): T {
        val callerJob = currentCoroutineContext()[Job]
        var acquired: Live? = null
        try {
            var pending: PendingStart? = null
            var victimToRetire: Live? = null
            val reused = mutex.withLock {
                val existing = live
                if (existing != null && reusable(existing, launch)) {
                    existing.busy = true
                    acquired = existing
                    synchronized(timerLock) { cancelRetireLocked() }
                    publishStateLocked()
                    return@withLock existing
                }
                if (existing != null) {
                    if (existing.busy) {
                        throw CliBusyException(existing.launch.conversationId)
                    }
                    victimToRetire = detachLiveLocked(existing)
                }
                starting?.let { active ->
                    if (active.launch.conversationId != launch.conversationId) {
                        throw CliBusyException(active.launch.conversationId)
                    }
                    active.cancelStart()
                }
                pending = PendingStart(launch).also { starting = it }
                null
            }
            val current = reused ?: run {
                val activePending = pending!!
                val started = try {
                    if (victimToRetire != null) {
                        withContext(NonCancellable) { retireHandle(victimToRetire) }
                    }
                    currentCoroutineContext().ensureActive()
                    coroutineScope {
                        val job = async { start(launch) }
                        activePending.startJob = job
                        if (activePending.cancelled) {
                            job.cancel(CancellationException("CLI session closed while starting"))
                        }
                        job.await()
                    }
                } catch (error: Throwable) {
                    withContext(NonCancellable) {
                        mutex.withLock {
                            if (starting === activePending) starting = null
                        }
                    }
                    throw error
                }
                val registered = withContext(NonCancellable) {
                    val accepted = mutex.withLock {
                        if (starting === activePending) starting = null
                        if (activePending.cancelled || live != null || callerJob?.isActive == false) {
                            false
                        } else {
                            started.busy = true
                            live = started
                            acquired = started
                            synchronized(timerLock) { cancelRetireLocked() }
                            publishStateLocked()
                            true
                        }
                    }
                    if (!accepted) {
                        retireHandle(started)
                    }
                    accepted
                }
                if (!registered) {
                    currentCoroutineContext().ensureActive()
                    throw CancellationException("CLI session closed while starting")
                }
                started
            }
            currentCoroutineContext().ensureActive()
            return workspaceRepository.runtimeGate.withOperation(
                workspaceId = launch.workspaceId,
                kind = WorkspaceOperationKind.GENERATION,
                handleClass = WorkspaceHandleClass.CLI_SESSION,
            ) {
                if (launch.usesSharedWorkspace) {
                    block(current)
                } else {
                    workspaceRepository.watchingBook(launch.workspaceId) { block(current) }
                }
            }
        } finally {
            val finished = acquired
            if (finished != null) {
                withContext(NonCancellable) {
                    mutex.withLock {
                        // Update lastUsedMonoMs BEFORE clearing busy so concurrent retire checks never see stale idle time.
                        finished.lastUsedMonoMs = nowMonoMs()
                        finished.busy = false
                        publishStateLocked()
                        synchronized(timerLock) {
                            if (live === finished) {
                                val timeoutMs = if (appInBackground) backgroundIdleTimeoutMs else idleTimeoutMs
                                scheduleRetireLocked(finished, timeoutMs, timeoutMs)
                            }
                        }
                    }
                }
            }
        }
    }

    /** The conversation's agent session while its process is alive. */
    fun liveSession(conversationId: Uuid): AcpSession? =
        live?.takeIf { it.launch.conversationId == conversationId && !it.session.isClosed }?.session

    /** The conversation's process-scoped local bridge while its process is alive. */
    fun liveBridge(conversationId: Uuid): AcpLocalBridge? =
        live?.takeIf { it.launch.conversationId == conversationId && !it.session.isClosed }?.bridge

    /** Any live local bridge attached to [workspaceId] (for live container hook self-tests). */
    fun liveBridgeForWorkspace(workspaceId: String): Pair<Uuid, AcpLocalBridge>? =
        live?.takeIf { it.launch.workspaceId == workspaceId && !it.session.isClosed && it.bridge != null }
            ?.let { it.launch.conversationId to it.bridge!! }

    fun isRunning(conversationId: Uuid): Boolean = live?.let { it.launch.conversationId == conversationId && it.busy } == true

    /** Registers the wait for the user's answer to a permission card; see [tryDeliverPermissionDecision]. */
    fun awaitApproval(conversationId: Uuid, toolCallId: String): CompletableDeferred<CliApprovalDecision> =
        CompletableDeferred<CliApprovalDecision>().also { pendingApprovals[conversationId to toolCallId] = it }

    fun dropApproval(conversationId: Uuid, toolCallId: String) {
        pendingApprovals.remove(conversationId to toolCallId)
    }

    /** Wakes the turn waiting on this card. False = no turn is waiting (process gone, app restarted). */
    fun tryDeliverPermissionDecision(conversationId: Uuid, toolCallId: String, decision: CliApprovalDecision): Boolean =
        pendingApprovals.remove(conversationId to toolCallId)?.complete(decision) == true

    /** Closes the conversation's process (restart, CLI switched off, conversation deleted). */
    suspend fun closeConversation(conversationId: Uuid) {
        val victim = mutex.withLock {
            starting?.takeIf { it.launch.conversationId == conversationId }?.cancelStart()
            live?.takeIf { it.launch.conversationId == conversationId }?.let { detachLiveLocked(it) }
        }
        if (victim != null) {
            withContext(NonCancellable) { retireHandle(victim) }
        }
    }

    suspend fun closeWorkspace(workspaceId: String) {
        val victim = mutex.withLock {
            starting?.takeIf { it.launch.workspaceId == workspaceId }?.cancelStart()
            live?.takeIf { it.launch.workspaceId == workspaceId }?.let { detachLiveLocked(it) }
        }
        if (victim != null) {
            withContext(NonCancellable) { retireHandle(victim) }
        }
    }

    private fun reusable(existing: Live, launch: CliLaunch): Boolean {
        val token = existing.token
        return !existing.busy && existing.launch == launch && !existing.session.isClosed && existing.process.isAlive &&
            token != null && workspaceRepository.runtimeGate.isHandleFresh(token)
    }

    private fun detachLiveLocked(existing: Live): Live {
        if (live === existing) {
            live = null
            synchronized(timerLock) { cancelRetireLocked() }
            publishStateLocked()
        }
        return existing
    }

    private suspend fun retireIdleImmediate() {
        val victim = mutex.withLock {
            val existing = live ?: return@withLock null
            val hasPendingApproval = pendingApprovals.keys.any { it.first == existing.launch.conversationId }
            if (existing.busy || hasPendingApproval) return@withLock null
            detachLiveLocked(existing)
        }
        if (victim != null) {
            withContext(NonCancellable) { retireHandle(victim) }
        }
    }

    private suspend fun retireIdleForGeneration(target: Live, expectedGen: Long, minIdleMs: Long) {
        val victim = mutex.withLock {
            val existing = live ?: return@withLock null
            if (existing !== target) return@withLock null
            val stillCurrent = synchronized(timerLock) { retireGeneration == expectedGen }
            if (!stillCurrent) return@withLock null
            val hasPendingApproval = pendingApprovals.keys.any { it.first == existing.launch.conversationId }
            if (existing.busy || hasPendingApproval) return@withLock null
            if (nowMonoMs() - existing.lastUsedMonoMs < minIdleMs) return@withLock null
            detachLiveLocked(existing)
        }
        if (victim != null) {
            withContext(NonCancellable) { retireHandle(victim) }
        }
    }

    private suspend fun retireHandle(existing: Live) {
        withContext(NonCancellable) {
            val token = existing.token
            runCatching {
                if (token != null) {
                    workspaceRepository.runtimeGate.releaseHandle(token)
                } else {
                    existing.session.close()
                    existing.process.awaitClosed(CLOSE_AWAIT_MS)
                    withTimeoutOrNull(CLOSE_AWAIT_MS) { existing.session.awaitReaders() }
                }
            }.onFailure { Log.w(TAG, "closing CLI process failed", it) }
            runCatching { existing.bridge?.close() }
            if (existing.launch.agyProfileMountSource != null) {
                profileStore?.clearRuntimeEnv(existing.launch.conversationId)
            }
            deletePromptFileQuietly(existing.launch.workspaceId, existing.promptFile)
        }
    }

    private suspend fun deletePromptFileQuietly(workspaceId: String, promptFile: String?) {
        val path = promptFile ?: return
        runCatching {
            workspaceRepository.deleteFile(workspaceId, WorkspaceStorageArea.LINUX, path.removePrefix("/"), false)
        }
    }

    private fun remoteCliUnsupportedMessage(): String =
        runCatching { appContext.resources.getString(me.rerere.rikkihub.R.string.cli_error_remote_workspace) }
            .getOrElse { "CLI mode is not supported for direct PC (remote SSH) workspaces." }

    private suspend fun start(launch: CliLaunch): Live {
        if (workspaceRepository.getById(launch.workspaceId)?.remoteEnabled == true) {
            throw CliRemoteWorkspaceUnsupportedException(remoteCliUnsupportedMessage())
        }
        val agent = launch.agent
        val hasAgyProfile = launch.agyProfileMountSource != null && !launch.agyAgentName.isNullOrBlank()
        if (hasAgyProfile && !checkCurlAvailable(launch.workspaceId)) {
            throw CliHookDependencyMissingException(agent, CliAgent.INSTALL_CURL_COMMAND)
        }
        val env = agent.envVars.filter { CliAgent.isAllowedEnvName(it.name) }.associate { it.name to it.value }
        val handle = workspaceRepository.runtimeGate.createHandle(
            workspaceId = launch.workspaceId,
            handleClass = WorkspaceHandleClass.CLI_SESSION,
            close = { it: Live ->
                it.session.close()
                runCatching { it.bridge?.close() }
            },
            awaitClosed = { it: Live ->
                try {
                    check(it.process.awaitClosed(CLOSE_AWAIT_MS)) { "CLI process did not exit within ${CLOSE_AWAIT_MS}ms" }
                    withTimeoutOrNull(CLOSE_AWAIT_MS) { it.session.awaitReaders() }
                } finally {
                    runCatching { it.bridge?.close() }
                    if (it.launch.agyProfileMountSource != null) {
                        profileStore?.clearRuntimeEnv(it.launch.conversationId)
                    }
                    deletePromptFileQuietly(it.launch.workspaceId, it.promptFile)
                }
            },
            spawn = {
                if (workspaceRepository.getById(launch.workspaceId)?.remoteEnabled == true) {
                    throw CliRemoteWorkspaceUnsupportedException(remoteCliUnsupportedMessage())
                }
                val bridge = if (launch.useLocalBridge || hasAgyProfile) {
                    AcpLocalBridge().start()
                } else null
                var promptFile: String? = null
                try {
                    if (hasAgyProfile && bridge != null) {
                        profileStore?.writeRuntimeEnv(
                            conversationId = launch.conversationId,
                            hookUrl = bridge.hookEndpointUrl,
                            hookToken = bridge.hookToken,
                        )
                    }
                    promptFile = launch.promptFileText?.let { text ->
                        "/tmp/rikki-cli-prompt-${launch.conversationId}-${Uuid.random()}.md".also { path ->
                            workspaceRepository.writeRootfsText(launch.workspaceId, path, text, overwrite = true)
                        }
                    }
                    val baseArgs = agent.args.map { it.replace(CliAgent.PROMPT_FILE_PLACEHOLDER, promptFile.orEmpty()) }
                    val args = if (hasAgyProfile) {
                        baseArgs + listOf("--gemini-dir", AgyProfileStore.GUEST_DIR, "--agent", launch.agyAgentName!!)
                    } else {
                        baseArgs
                    }
                    val extraBinds = buildList {
                        add(
                            WorkspaceBindMount(
                                source = history.mountSource(launch.conversationId),
                                target = CliHistory.GUEST_DIR,
                                required = true,
                            ),
                        )
                        launch.agyProfileMountSource?.let { profileSrc ->
                            add(
                                WorkspaceBindMount(
                                    source = profileSrc,
                                    target = AgyProfileStore.GUEST_DIR,
                                    required = true,
                                ),
                            )
                        }
                    }
                    val process = workspaceRepository.openSubprocess(
                        launch.workspaceId,
                        WorkspaceSubprocessRequest(
                            command = listOf(agent.executable) + args,
                            cwd = launch.cwd,
                            env = env,
                            mounts = if (launch.usesSharedWorkspace) {
                                me.rerere.workspace.WorkspaceMountSelection(exposedTargets = launch.exposedTargetsOverride)
                            } else {
                                me.rerere.workspace.WorkspaceMountSelection()
                            },
                            patchOptions = RootfsPatchOptionsSpec(nameservers = appContext.activeDnsServers()),
                            extraBinds = extraBinds,
                            isolatedEmptyWorkspace = launch.usesSharedWorkspace,
                        ),
                        filesScope = if (launch.usesSharedWorkspace) null else launch.filesScope,
                    )
                    Live(
                        launch = launch,
                        session = AcpSession(process.stdout, process.stdin, process.stderr, scope, process::close),
                        process = process,
                        promptFile = promptFile,
                        bridge = bridge,
                        initialMonoMs = nowMonoMs(),
                    )
                } catch (t: Throwable) {
                    withContext(NonCancellable) {
                        runCatching { bridge?.close() }
                        if (hasAgyProfile) profileStore?.clearRuntimeEnv(launch.conversationId)
                        deletePromptFileQuietly(launch.workspaceId, promptFile)
                    }
                    throw t
                }
            },
        )
        val started = handle.value.also { it.token = handle.token }
        try {
            started.session.initialize()
            env.keys.firstNotNullOfOrNull { agent.apiKeyAuth[it] }
                ?.takeIf { method -> started.session.agent.authMethods.any { it.id == method } }
                ?.let { started.session.authenticate(it) }
            return started
        } catch (error: Throwable) {
            var exit: Int? = null
            var stderr = ""
            try {
                if (error !is CancellationException) {
                    exit = withContext(NonCancellable) {
                        runCatching {
                            started.process.awaitClosed(EXIT_PROBE_MS)
                            started.process.exitCode
                        }.getOrNull()
                    }
                    stderr = runCatching { started.session.stderrTail().trim().takeLast(400) }.getOrDefault("")
                }
            } finally {
                withContext(NonCancellable) { retireHandle(started) }
            }
            if (exit == 127) throw CliNotInstalledException(agent, stderr)
            if (error is AcpClosedException && stderr.isNotEmpty()) throw AcpClosedException("${error.message}: $stderr", error)
            throw error
        }
    }

    private fun publishStateLocked() {
        val current = live
        _state.value = current?.let {
            CliProcessState(
                conversationId = it.launch.conversationId,
                agentId = it.launch.agent.id,
                agent = runCatching { it.session.agent }.getOrNull(),
                runtime = it.session.runtime,
                busy = it.busy,
            )
        }
    }

    companion object {
        private const val TAG = "AcpSessionManager"
        const val IDLE_TIMEOUT_MS = 5 * 60_000L
        internal const val BACKGROUND_IDLE_TIMEOUT_MS = 60_000L
        private const val CLOSE_AWAIT_MS = 4_000L
        private const val EXIT_PROBE_MS = 1_500L
    }
}

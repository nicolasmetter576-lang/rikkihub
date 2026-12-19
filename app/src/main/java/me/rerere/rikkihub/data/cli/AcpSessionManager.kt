package me.rerere.rikkihub.data.cli

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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
    /** Whether to bind the conversation's folders (`CliHistory` at `/.antihistory`, `CliSkills` at `/.rkskills`); off for ephemeral catalog probes. */
    val mountConversationFolders: Boolean = true,
    /** Explicit isolated `/workspace` directory for ephemeral probes so shared pure-chat workspace is never touched. */
    val explicitWorkspaceDir: java.io.File? = null,
    /** Shell run in the guest before a managed `agy` starts (the board agent's agy process copies shared login/settings there); null = none. */
    val setupScript: String? = null,
    /** 同一挂载路径可被原地重写。进程只能复用签发时的代理内容和执行身份。 */
    val agyProfileHash: String? = null,
    /** A different audience or specialist catalogue must not inherit a previous process's MCP cache. */
    val collaborationIdentity: String? = null,
    val historyCheckpointId: Uuid? = null,
    val historyViewId: Uuid? = null,
    val freehandMountIsolation: Boolean = false,
    val agyRevisionLinux: java.io.File? = null,
    val agyRevisionSession: String? = null,
    val agyRevisionProof: String? = null,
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
    val catalogStore: CliCatalogStore? = null,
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
        catalogStore: CliCatalogStore? = null,
    ) : this(
        context = context,
        workspaceRepository = workspaceRepository,
        history = history,
        profileStore = profileStore,
        guardConfigStore = guardConfigStore,
        catalogStore = catalogStore,
        idleTimeoutMs = IDLE_TIMEOUT_MS,
        backgroundIdleTimeoutMs = BACKGROUND_IDLE_TIMEOUT_MS,
        nowMonoMs = { System.nanoTime() / 1_000_000L },
    )

    class Live internal constructor(
        val launch: CliLaunch,
        val session: AcpSession,
        internal val process: WorkspaceSubprocess,
        internal val promptFile: String?,
        internal val promptHostFile: java.io.File? = null,
        val bridge: AcpLocalBridge? = null,
        initialMonoMs: Long = System.nanoTime() / 1_000_000L,
        private val scope: CoroutineScope,
    ) {
        internal var profileMount = launch.agyProfileMountSource
        internal var revisionPrefix: AgyRevisionStore.Replay? = null
        internal var token: WorkspaceHandleToken? = null
        internal var catalogObserver: Job? = null
        private var runtimeMirror: Job? = null
        private val _runtime = MutableStateFlow(AcpRuntimeInfo())

        /** Runtime of the conversation's current session ([mainChannel]); empty before one is open. */
        val runtime: StateFlow<AcpRuntimeInfo> = _runtime.asStateFlow()

        /** The conversation's current session in this process. */
        @Volatile var mainChannel: AcpSession.Channel? = null
            private set

        @Synchronized fun useMainChannel(channel: AcpSession.Channel) {
            mainChannel = channel
            runtimeMirror?.cancel()
            runtimeMirror = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                channel.runtime.collect {
                    synchronized(this@Live) {
                        if (mainChannel === channel) _runtime.value = it
                    }
                }
            }
        }

        internal fun stopObservers() {
            catalogObserver?.cancel()
            catalogObserver = null
            runtimeMirror?.cancel()
            runtimeMirror = null
        }
        @Volatile internal var busy = false
        private val worldInfoLock = Any()
        private var worldInfoSessionId: String? = null
        private val injectedWorldInfoHashes = LinkedHashMap<String, String>()

        internal fun resetWorldInfo() = synchronized(worldInfoLock) {
            injectedWorldInfoHashes.clear()
            worldInfoSessionId = null
        }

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
    private val finishing = java.util.concurrent.ConcurrentHashMap<AcpSession, Live>()
    private var starting: PendingStart? = null
    private var retireJob: Job? = null
    private var retireGeneration: Long = 0L
    private var appInBackground: Boolean = false
    private val pendingApprovals = java.util.concurrent.ConcurrentHashMap<Triple<Uuid, Uuid, String>, CompletableDeferred<CliApprovalDecision>>()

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

    internal val background = MutableStateFlow(false)

    fun onAppBackgroundChanged(inBackground: Boolean) {
        background.value = inBackground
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
    suspend fun <T> withAgent(launch: CliLaunch, block: suspend (Live) -> T): T =
        withAgent(launch, null, block)

    internal suspend fun prepareFreehand(
        process: Live,
        channel: AcpSession.Channel,
        restored: Boolean,
        binding: String,
        current: suspend () -> Boolean,
    ): FreehandPrompt? {
        val bridge = checkNotNull(process.bridge)
        val id = channel.sessionId
        val launch = process.launch
        val store = checkNotNull(profileStore)
        val profile = checkNotNull(process.profileMount)
        val hash = checkNotNull(launch.agyProfileHash)
        // SessionStart may arrive either before session/new returns or during the first prompt.
        val earlyStart = bridge.guardStarted(id)
        suspend fun ready(): Boolean = withContext(Dispatchers.IO) {
            process.mainChannel === channel && channel.isOpen && process.process.isAlive &&
                process.token?.let { workspaceRepository.runtimeGate.isHandleFresh(it) } == true &&
                store.freehandHookCurrent(profile, bridge) &&
                (!restored || earlyStart || store.hasFreehandOrigin(launch.conversationId, id, binding, hash))
        }
        check(launch.freehandMountIsolation && launch.agent.id == CliAgent.AGY &&
            !launch.usesSharedWorkspace && ready()) { FREEHAND_CHECK_FAILED }
        return bridge.prepareFreehand(
            sessionId = id,
            restored = restored,
            current = { ready() && current() },
            persistOrigin = {
                withContext(Dispatchers.IO) {
                    store.rememberFreehandOrigin(launch.conversationId, id, binding, hash)
                }
            },
        ) { challenge ->
            // Run the installed forwarder with the same profile and Freehand mount policy, without user input.
            withTimeoutOrNull(12_000L) {
                withContext(Dispatchers.IO) {
                    val proc = workspaceRepository.openSubprocess(
                        launch.workspaceId,
                        WorkspaceSubprocessRequest(
                            command = listOf("/bin/sh", "${AgyProfileStore.GUEST_DIR}/config/hooks/guard.sh", "RikkiHubPreflight"),
                            cwd = launch.cwd,
                            extraBinds = listOf(WorkspaceBindMount(profile, AgyProfileStore.GUEST_DIR, required = true)),
                            freehandMountIsolation = true,
                        ),
                        filesScope = launch.filesScope,
                    )
                    try {
                        proc.stdin.use { it.write(challenge.toString().toByteArray()) }
                        proc.awaitExit() == 0 && proc.stdout.bufferedReader().use { it.readLine() } == """{"verified":true}"""
                    } finally {
                        proc.close()
                        withContext(NonCancellable) { proc.awaitClosed(CLOSE_AWAIT_MS) }
                    }
                }
            } == true
        }
    }

    /** An operation on a specific live history must never start a replacement process or switch sessions. */
    internal suspend fun <T> withCurrentChannel(
        conversationId: Uuid,
        sessionId: String,
        block: suspend (AcpSession.Channel) -> T,
    ): T {
        val current = live?.takeIf { it.launch.conversationId == conversationId }
        val channel = current?.mainChannel?.takeIf { it.sessionId == sessionId }
            ?: throw AcpClosedException("CLI session is no longer active")
        return withAgent(current.launch, channel) { process ->
            if (process.mainChannel !== channel || !channel.isOpen) throw AcpClosedException("CLI session closed")
            block(channel)
        }
    }

    private suspend fun <T> withAgent(
        launch: CliLaunch,
        requiredChannel: AcpSession.Channel?,
        block: suspend (Live) -> T,
    ): T {
        val callerJob = currentCoroutineContext()[Job]
        var acquired: Live? = null
        try {
            var pending: PendingStart? = null
            var victimToRetire: Live? = null
            val reused = mutex.withLock {
                val existing = live
                if (requiredChannel != null && (existing?.mainChannel !== requiredChannel || !requiredChannel.isOpen)) {
                    throw AcpClosedException("CLI session changed")
                }
                if (existing != null && reusable(existing, launch) && (requiredChannel != null || existing.mainChannel?.runningCommands != true)) {
                    existing.busy = true
                    acquired = existing
                    synchronized(timerLock) { cancelRetireLocked() }
                    publishStateLocked()
                    return@withLock existing
                }
                if (existing?.busy == true) throw CliBusyException(existing.launch.conversationId)
                if (requiredChannel != null) throw AcpClosedException("CLI session expired")
                if (existing != null) victimToRetire = detachOrFinishLocked(existing)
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
            val gateId = workspaceRepository.cliHostGateId(launch.workspaceId)
            return workspaceRepository.runtimeGate.withOperation(
                workspaceId = gateId,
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

    /**
     * Starts a separate process for [launch] that never becomes a conversation's live one (the board process). It is not
     * counted against the one-process limit; its owner runs work in it with [withSideOperation] and closes it with [retireSide].
     * Workspace changes close it as they close any CLI process.
     */
    suspend fun startSide(launch: CliLaunch): Live = start(launch)

    /** Runs [block] on [side] as a generation, so workspace changes wait for it (or cancel it) as they do for a chat turn. */
    suspend fun <T> withSideOperation(side: Live, block: suspend () -> T): T =
        workspaceRepository.runtimeGate.withOperation(
            workspaceId = workspaceRepository.cliHostGateId(side.launch.workspaceId),
            kind = WorkspaceOperationKind.GENERATION,
            handleClass = WorkspaceHandleClass.CLI_SESSION,
        ) { block() }

    suspend fun retireSide(side: Live) = retireHandle(side)

    /** Whether [side]'s agent is still running. */
    fun isSideAlive(side: Live): Boolean = !side.session.isClosed && side.process.isAlive

    /** Records an observed ACP runtime catalog snapshot immediately (e.g. right after `session/new` before applying user overrides). */
    suspend fun recordRuntimeCatalog(agentId: String, workspaceId: String, runtime: AcpRuntimeInfo) {
        catalogStore?.record(agentId, workspaceId, runtime)
    }

    /**
     * Lightweight, ephemeral catalog probe (`initialize` + `session/new` + bounded `closeSession`)
     * that discovers available models/modes/configOptions without sending a chat message, without
     * polluting `CliHistory` or shared pure-chat `/workspace`, and without publishing to [state].
     */
    suspend fun probeCatalog(workspaceId: String, agent: CliAgent): AcpRuntimeInfo {
        catalogStore?.ensureLoaded()
        val probeId = Uuid.random()
        val probeDir = java.io.File(appContext.cacheDir, "cli-probe-$probeId")
        val probeLaunch = CliLaunch(
            conversationId = probeId,
            agent = agent,
            workspaceId = workspaceId,
            filesScope = null,
            cwd = me.rerere.workspace.WorkspaceManager.ROOTFS_WORKSPACE_DIR,
            promptFileText = "".takeIf { agent.usesPromptFile },
            agyProfileMountSource = null,
            agyAgentName = null,
            useLocalBridge = false,
            usesSharedWorkspace = true,
            exposedTargetsOverride = emptySet(),
            mountConversationFolders = false,
            explicitWorkspaceDir = probeDir,
        )
        var victimToRetire: Live? = null
        var pending: PendingStart? = null
        val reusedRuntime: AcpRuntimeInfo? = mutex.withLock {
            val existing = live
            if (existing != null) {
                if (existing.busy) throw CliBusyException(existing.launch.conversationId)
                val freshToken = existing.token?.let { workspaceRepository.runtimeGate.isHandleFresh(it) } == true
                if (!existing.session.isClosed && existing.process.isAlive && freshToken) {
                    if (existing.launch.agent == agent && existing.launch.workspaceId == workspaceId &&
                        existing.runtime.value.hasCatalogChoices
                    ) return@withLock existing.runtime.value
                    if (existing.launch.agent.id == CliAgent.AGY && existing.mainChannel?.isOpen == true) {
                        // A catalogue lookup must not replace an idle conversation. Do not refresh the cache timestamp here.
                        val cached = catalogStore?.resolve(agent.id, workspaceId)
                            ?.takeIf { it.hostKey == workspaceId && it.hasChoices }
                            ?: throw CliBusyException(existing.launch.conversationId)
                        return AcpRuntimeInfo(
                            configOptions = cached.configOptions,
                            models = cached.models,
                            currentModelId = cached.defaultModelId,
                            modes = cached.modes,
                            currentModeId = cached.defaultModeId,
                        )
                    }
                }
            }
            starting?.let { active -> throw CliBusyException(active.launch.conversationId) }
            if (existing != null) {
                victimToRetire = detachOrFinishLocked(existing)
            }
            pending = PendingStart(probeLaunch).also { starting = it }
            null
        }
        if (reusedRuntime != null) {
            catalogStore?.record(agent.id, workspaceId, reusedRuntime)
            return reusedRuntime
        }
        val activePending = pending!!
        return try {
            coroutineScope {
                val job = async {
                    var started: Live? = null
                    try {
                        if (victimToRetire != null) {
                            withContext(NonCancellable) { retireHandle(victimToRetire) }
                        }
                        currentCoroutineContext().ensureActive()
                        withContext(Dispatchers.IO) { probeDir.mkdirs() }
                        val canonicalProbeLaunch = probeLaunch.copy(explicitWorkspaceDir = probeDir.canonicalFile)
                        val gateId = workspaceRepository.cliHostGateId(workspaceId)
                        val liveProbe = withTimeout(PROBE_TIMEOUT_MS) {
                            start(canonicalProbeLaunch)
                        }.also { started = it }
                        workspaceRepository.runtimeGate.withOperation(
                            workspaceId = gateId,
                            kind = WorkspaceOperationKind.GENERATION,
                            handleClass = WorkspaceHandleClass.CLI_SESSION,
                        ) {
                            val opened = withTimeout(PROBE_TIMEOUT_MS) {
                                liveProbe.session.open(
                                    savedSessionId = null,
                                    cwd = me.rerere.workspace.WorkspaceManager.ROOTFS_WORKSPACE_DIR,
                                    newSessionMeta = null,
                                )
                            }
                            val captured = opened.channel.runtime.value
                            withTimeoutOrNull(PROBE_CLOSE_SESSION_MS) {
                                opened.channel.close()
                            }
                            captured
                        }
                    } finally {
                        withContext(NonCancellable) {
                            started?.let { retireHandle(it) }
                            if (probeDir.exists()) {
                                runCatching {
                                    me.rerere.workspace.WorkspaceSafeDelete.deleteTreeNoFollow(probeDir)
                                }
                            }
                        }
                    }
                }
                activePending.startJob = job
                if (activePending.cancelled) {
                    job.cancel(CancellationException("CLI catalog probe cancelled"))
                }
                job.await()
            }.also { runtime ->
                catalogStore?.record(agent.id, workspaceId, runtime)
            }
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    if (starting === activePending) starting = null
                }
                if (probeDir.exists()) {
                    runCatching {
                        me.rerere.workspace.WorkspaceSafeDelete.deleteTreeNoFollow(probeDir)
                    }
                }
            }
        }
    }

    /** The conversation's agent process while it is alive. */
    fun liveSession(conversationId: Uuid): AcpSession? =
        live?.takeIf { it.launch.conversationId == conversationId && !it.session.isClosed }?.session

    /** The conversation's current agent session while its process is alive and one is open. */
    fun liveChannel(conversationId: Uuid): AcpSession.Channel? =
        live?.takeIf { it.launch.conversationId == conversationId && !it.session.isClosed }?.mainChannel

    /** The conversation's process-scoped local bridge while its process is alive. */
    fun liveBridge(conversationId: Uuid): AcpLocalBridge? =
        live?.takeIf { it.launch.conversationId == conversationId && !it.session.isClosed }?.bridge

    /** Any live local bridge attached to [workspaceId] (for live container hook self-tests). */
    fun liveBridgeForWorkspace(workspaceId: String): Pair<Uuid, AcpLocalBridge>? =
        live?.takeIf { it.launch.workspaceId == workspaceId && !it.session.isClosed && it.bridge != null }
            ?.let { it.launch.conversationId to it.bridge!! }

    data class LivePreviewSnapshot(
        val processAlive: Boolean,
        val processBusy: Boolean,
        val activeSessionId: String?,
        val workspaceId: String,
        val injectedWorldInfoHashes: Map<String, String>,
    )

    /** Non-blocking read-only snapshot of the conversation's live process without starting or locking it. */
    fun livePreviewSnapshot(conversationId: Uuid, acpSessionId: String?): LivePreviewSnapshot? {
        val current = live?.takeIf { it.launch.conversationId == conversationId && !it.session.isClosed } ?: return null
        val activeId = current.mainChannel?.sessionId
        val dedupSession = acpSessionId ?: activeId
        return LivePreviewSnapshot(
            processAlive = true,
            processBusy = current.busy,
            activeSessionId = activeId,
            workspaceId = current.launch.workspaceId,
            injectedWorldInfoHashes = if (dedupSession != null) current.worldInfoInjectedSnapshot(dedupSession) else emptyMap(),
        )
    }

    fun isRunning(conversationId: Uuid): Boolean = live?.let { it.launch.conversationId == conversationId && it.busy } == true

    /** Registers the wait for the user's answer to a permission card; see [tryDeliverPermissionDecision]. */
    fun awaitApproval(conversationId: Uuid, messageId: Uuid, toolCallId: String): CompletableDeferred<CliApprovalDecision>? {
        val key = Triple(conversationId, messageId, toolCallId)
        val waiter = CompletableDeferred<CliApprovalDecision>()
        if (pendingApprovals.putIfAbsent(key, waiter) != null) return null
        waiter.invokeOnCompletion { pendingApprovals.remove(key, waiter) }
        return waiter
    }

    /** Wakes the turn waiting on this card. False = no turn is waiting (process gone, app restarted). */
    fun tryDeliverPermissionDecision(conversationId: Uuid, messageId: Uuid, toolCallId: String, decision: CliApprovalDecision): Boolean =
        pendingApprovals[Triple(conversationId, messageId, toolCallId)]?.complete(decision) == true

    /** Closes the conversation's process (restart, CLI switched off, conversation deleted). */
    internal suspend fun retireForRevision(conversationId: Uuid, id: String) {
        val victim = mutex.withLock {
            check(starting?.launch?.conversationId != conversationId)
            live?.takeIf { it.launch.conversationId == conversationId }?.let {
                // A rejected revision load leaves an idle authenticated process with no main channel.
                check(!it.busy && (it.mainChannel?.sessionId ?: it.launch.agyRevisionSession) == id)
                if (it.mainChannel?.runningCommands == true) {
                    detachOrFinishLocked(it)
                    throw AgyRevisionSend.Reopen()
                }
                detachLiveLocked(it)
            }
        } ?: return
        withContext(NonCancellable) {
            retireHandle(victim)
            check(victim.process.awaitClosed(CLOSE_AWAIT_MS))
        }
    }

    suspend fun closeConversation(conversationId: Uuid) {
        finishing.values.filter { it.launch.conversationId == conversationId }.forEach {
            if (finishing.remove(it.session, it)) retireHandle(it)
        }
        val victim = mutex.withLock {
            starting?.takeIf { it.launch.conversationId == conversationId }?.cancelStart()
            live?.takeIf { it.launch.conversationId == conversationId }?.let { detachLiveLocked(it) }
        }
        if (victim != null) {
            withContext(NonCancellable) { retireHandle(victim) }
        }
    }

    suspend fun closeWorkspace(workspaceId: String) {
        finishing.values.filter { it.launch.workspaceId == workspaceId }.forEach {
            if (finishing.remove(it.session, it)) retireHandle(it)
        }
        var pendingJob: Job? = null
        val victim = mutex.withLock {
            starting?.takeIf { it.launch.workspaceId == workspaceId }?.let {
                it.cancelStart()
                pendingJob = it.startJob
            }
            live?.takeIf { it.launch.workspaceId == workspaceId }?.let { detachLiveLocked(it) }
        }
        withContext(NonCancellable) {
            runCatching { pendingJob?.join() }
            if (victim != null) retireHandle(victim)
        }
    }

    private fun reusable(existing: Live, launch: CliLaunch): Boolean {
        val token = existing.token
        return !existing.busy && existing.launch == launch && !existing.session.isClosed && existing.process.isAlive &&
            token != null && workspaceRepository.runtimeGate.isHandleFresh(token)
    }

    private fun detachOrFinishLocked(existing: Live): Live? {
        detachLiveLocked(existing)
        if (existing.mainChannel?.runningCommands != true || existing.session.isClosed) return existing
        finishing[existing.session] = existing
        existing.session.closed.invokeOnCompletion {
            scope.launch {
                if (finishing.remove(existing.session, existing)) retireHandle(existing)
            }
        }
        return null
    }

    internal fun mountedRevisions(id: Uuid): Set<String> =
        (listOfNotNull(live) + finishing.values).mapNotNullTo(mutableSetOf()) {
            it.launch.agyRevisionLinux?.parentFile?.name?.takeIf { _ -> it.launch.conversationId == id }
        }

    internal fun runningCommands(id: Uuid, sid: String? = null): Boolean =
        (listOfNotNull(live).asSequence() + finishing.values.asSequence()).any { process ->
            process.launch.conversationId == id && !process.session.isClosed && process.mainChannel?.let {
                it.runningCommands && (sid == null || it.sessionId == sid)
            } == true
        }

    internal suspend fun finishCommands(acp: AcpSession, channel: AcpSession.Channel) {
        val victim = mutex.withLock {
            channel.runningCommands = false
            finishing.remove(acp)
        }
        if (victim != null) retireHandle(victim)
    }

    private fun detachLiveLocked(existing: Live): Live {
        if (live === existing) {
            live = null
            synchronized(timerLock) { cancelRetireLocked() }
            publishStateLocked()
        }
        return existing
    }

    internal suspend fun retireIdleImmediate(expected: AcpSession? = null) {
        val victim = mutex.withLock {
            val existing = live ?: return@withLock null
            if (expected != null && existing.session !== expected) return@withLock null
            val hasPendingApproval = pendingApprovals.keys.any { it.first == existing.launch.conversationId }
            if (existing.busy || hasPendingApproval || existing.mainChannel?.runningCommands == true) return@withLock null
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
            if (existing.busy || hasPendingApproval || existing.mainChannel?.runningCommands == true) return@withLock null
            if (nowMonoMs() - existing.lastUsedMonoMs < minIdleMs) return@withLock null
            detachLiveLocked(existing)
        }
        if (victim != null) {
            withContext(NonCancellable) { retireHandle(victim) }
        }
    }

    private suspend fun retireHandle(existing: Live) {
        withContext(NonCancellable) {
            existing.stopObservers()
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
            if (token == null) existing.profileMount?.let { profileStore?.clearRuntimeEnv(it, existing.bridge) }
            deletePromptFileQuietly(existing.launch.workspaceId, existing.promptFile, existing.promptHostFile)
        }
    }

    private suspend fun deletePromptFileQuietly(
        workspaceId: String,
        promptFile: String?,
        promptHostFile: java.io.File? = null,
    ) {
        if (promptHostFile != null) {
            runCatching { java.nio.file.Files.deleteIfExists(promptHostFile.toPath()) }
            return
        }
        val path = promptFile ?: return
        runCatching {
            workspaceRepository.deleteRootfsFile(workspaceId, path)
        }
    }

    private fun remoteCliUnsupportedMessage(): String =
        runCatching { appContext.resources.getString(me.rerere.rikkihub.R.string.cli_error_remote_workspace) }
            .getOrElse { "CLI mode is not supported for direct PC (remote SSH) workspaces." }

    private suspend fun start(launch: CliLaunch): Live {
        val isStandaloneShared = launch.workspaceId == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID
        if (!isStandaloneShared && workspaceRepository.getById(launch.workspaceId)?.remoteEnabled == true) {
            throw CliRemoteWorkspaceUnsupportedException(remoteCliUnsupportedMessage())
        }
        val agent = launch.agent
        val hasAgyProfile = launch.agyProfileMountSource != null && !launch.agyAgentName.isNullOrBlank()
        if (launch.freehandMountIsolation) {
            check(hasAgyProfile && launch.useLocalBridge && !launch.usesSharedWorkspace && profileStore != null &&
                launch.exposedTargetsOverride.isEmpty() && !launch.mountConversationFolders
            ) { "Freehand 执行检查或挂载配置不完整。" }
        }
        val modelRequest = launch.agyAgentName == AntigravityCliRuntime.AGENT && launch.usesSharedWorkspace &&
            !launch.mountConversationFolders && launch.explicitWorkspaceDir != null
        // The model provider can still serve text with an empty native tool list and a fail-closed guard.
        if (hasAgyProfile && !modelRequest && !checkCurlAvailable(launch.workspaceId)) {
            throw CliHookDependencyMissingException(agent, CliAgent.INSTALL_CURL_COMMAND)
        }
        val env = agent.envVars.filter { CliAgent.isAllowedEnvName(it.name) }
            .filterNot { modelRequest && it.name == "GEMINI_API_KEY" && it.value.isBlank() }
            .associate { it.name to it.value }
        val gateId = workspaceRepository.cliHostGateId(launch.workspaceId)
        val handle = workspaceRepository.runtimeGate.createHandle(
            workspaceId = gateId,
            handleClass = WorkspaceHandleClass.CLI_SESSION,
            close = { it: Live ->
                it.stopObservers()
                it.session.close()
                runCatching { it.bridge?.close() }
            },
            awaitClosed = { it: Live ->
                try {
                    check(it.process.awaitClosed(CLOSE_AWAIT_MS)) { "CLI process did not exit within ${CLOSE_AWAIT_MS}ms" }
                    withTimeoutOrNull(CLOSE_AWAIT_MS) { it.session.awaitReaders() }
                } finally {
                    it.stopObservers()
                    runCatching { it.bridge?.close() }
                    it.profileMount?.let { dir -> profileStore?.clearRuntimeEnv(dir, it.bridge) }
                    it.launch.historyViewId?.let { view ->
                        runCatching { history.releaseView(it.launch.conversationId, view) }
                    }
                    deletePromptFileQuietly(it.launch.workspaceId, it.promptFile, it.promptHostFile)
                }
            },
            spawn = {
                if (!isStandaloneShared && workspaceRepository.getById(launch.workspaceId)?.remoteEnabled == true) {
                    throw CliRemoteWorkspaceUnsupportedException(remoteCliUnsupportedMessage())
                }
                val bridge = if (launch.useLocalBridge || hasAgyProfile) {
                    AcpLocalBridge().start()
                } else null
                var promptFile: String? = null
                var promptHostFile: java.io.File? = null
                var profileMount = launch.agyProfileMountSource
                try {
                    if (launch.freehandMountIsolation) {
                        profileMount = checkNotNull(profileStore).freehandMount(checkNotNull(profileMount), checkNotNull(launch.agyAgentName))
                    }
                    if (hasAgyProfile && bridge != null) {
                        profileStore?.writeRuntimeEnv(
                            profileDir = checkNotNull(profileMount),
                            hookUrl = bridge.hookEndpointUrl,
                            hookToken = bridge.hookToken,
                        )
                    }
                    promptFile = launch.promptFileText?.let { text ->
                        "/tmp/rikki-cli-prompt-${launch.conversationId}-${Uuid.random()}.md".also { path ->
                            workspaceRepository.writeRootfsText(launch.workspaceId, path, text, overwrite = true)
                            promptHostFile = runCatching {
                                workspaceRepository.resolveRootfsFile(launch.workspaceId, path)
                            }.getOrNull()
                        }
                    }
                    val baseArgs = agent.args.map { it.replace(CliAgent.PROMPT_FILE_PLACEHOLDER, promptFile.orEmpty()) }
                    val args = if (hasAgyProfile) {
                        baseArgs + listOf("--gemini-dir", AgyProfileStore.GUEST_DIR, "--agent", launch.agyAgentName!!)
                    } else {
                        baseArgs
                    }
                    val revision = launch.agyRevisionLinux
                    val revisionId = launch.agyRevisionSession
                    // Validate the sealed prefix before starting AGY. Once initialized its writer can
                    // create or rotate SQLite side files even before the first session/load.
                    val prefix = revision?.let {
                        check(agent.id == CliAgent.AGY)
                        try {
                            AgyRevisionStore(appContext.noBackupFilesDir).verified(
                                it, checkNotNull(revisionId), checkNotNull(launch.agyRevisionProof), prefix = true,
                            )
                        } catch (error: Exception) {
                            currentCoroutineContext().ensureActive()
                            throw AgyRevisionSend.Reopen(error)
                        }
                    }
                    val inbox = revision?.let { AgyRevisionStore.inbox(it, checkNotNull(revisionId)) }
                    val extraBinds = buildList {
                        if (revision != null) addAll(AgyRevisionStore.mounts(revision, checkNotNull(revisionId)))
                        if (launch.mountConversationFolders) {
                            add(
                                WorkspaceBindMount(
                                    source = history.mountSource(launch.conversationId, launch.historyCheckpointId, launch.historyViewId),
                                    target = CliHistory.GUEST_DIR,
                                    required = true,
                                ),
                            )
                            if (!hasAgyProfile) add(
                                WorkspaceBindMount(
                                    source = history.skillsMountSource(launch.conversationId),
                                    target = CliSkills.GUEST_DIR,
                                    required = true,
                                ),
                            )
                        }
                        profileMount?.let { profileSrc ->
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
                            command = buildLaunchCommand(agent.executable, args, hasAgyProfile, launch.setupScript),
                            cwd = launch.cwd,
                            env = env,
                            mounts = if (launch.usesSharedWorkspace || hasAgyProfile) {
                                me.rerere.workspace.WorkspaceMountSelection(exposedTargets = launch.exposedTargetsOverride)
                            } else {
                                me.rerere.workspace.WorkspaceMountSelection()
                            },
                            patchOptions = RootfsPatchOptionsSpec(nameservers = appContext.activeDnsServers()),
                            extraBinds = extraBinds,
                            isolatedEmptyWorkspace = launch.usesSharedWorkspace,
                            freehandMountIsolation = launch.freehandMountIsolation,
                            explicitWorkspaceDir = launch.explicitWorkspaceDir,
                            agyRevisionInbox = inbox,
                        ),
                        filesScope = if (launch.usesSharedWorkspace) null else launch.filesScope,
                    )
                    Live(
                        launch = launch,
                        session = AcpSession(process.stdout, process.stdin, process.stderr, scope, process::close),
                        process = process,
                        promptFile = promptFile,
                        promptHostFile = promptHostFile,
                        bridge = bridge,
                        initialMonoMs = nowMonoMs(),
                        scope = scope,
                    ).also {
                        it.revisionPrefix = prefix
                        it.profileMount = profileMount
                    }
                } catch (t: Throwable) {
                    withContext(NonCancellable) {
                        runCatching { bridge?.close() }
                        if (hasAgyProfile) profileMount?.let { profileStore?.clearRuntimeEnv(it, bridge) }
                        deletePromptFileQuietly(launch.workspaceId, promptFile, promptHostFile)
                    }
                    throw t
                }
            },
        )
        val started = handle.value.also { it.token = handle.token }
        try {
            started.session.initialize(
                advertiseCompaction = launch.agent.id == CliAgent.AGY,
                compactOverride = env[CliAgent.AGY_COMPACT_OVERRIDE],
            )
            env.keys.firstNotNullOfOrNull { agent.apiKeyAuth[it] }
                ?.takeIf { method -> started.session.agent.authMethods.any { it.id == method } }
                ?.let { started.session.authenticate(it) }
            if (catalogStore != null && launch.mountConversationFolders) {
                started.catalogObserver = scope.launch {
                    started.runtime
                        .map { Triple(it.configOptions, it.models, it.modes) }
                        .distinctUntilChanged()
                        .collect {
                            val current = started.runtime.value
                            if (current.hasCatalogChoices && (launch.agyRevisionSession == null || current.hasModelCatalog)) {
                                catalogStore.record(launch.agent.id, launch.workspaceId, current)
                            }
                        }
                }
            }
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
                runtime = it.runtime,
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
        internal const val PROBE_TIMEOUT_MS = 45_000L
        internal const val PROBE_CLOSE_SESSION_MS = 3_000L

        // Managed `agy` mounts `/.rikkihub-agy/antigravity-cli -> /root/.gemini/antigravity-cli`.
        // Ensure the target directory exists inside the mounted rootfs before `agy` calls Go's
        // `os.MkdirAll` on the symlink (which fails with `EEXIST` if the symlink is dangling).
        internal const val MANAGED_AGY_PREAMBLE =
            "cmd=\$1; shift; " +
                "command -v \"\$cmd\" >/dev/null 2>&1 || { printf '%s: command not found\\n' \"\$cmd\" >&2; exit 127; }; " +
                "(umask 077 && mkdir -p -- ${AgyProfileStore.CONTAINER_ANTIGRAVITY_CLI_DIR}) || exit \$?; " +
                "exec \"\$cmd\" \"\$@\""

        internal fun buildLaunchCommand(
            executable: String,
            args: List<String>,
            hasAgyProfile: Boolean,
            setupScript: String? = null,
        ): List<String> = if (hasAgyProfile) {
            val preamble = setupScript?.let { "{ $it\n} || exit \$?; $MANAGED_AGY_PREAMBLE" } ?: MANAGED_AGY_PREAMBLE
            listOf("/bin/sh", "-c", preamble, "sh", executable) + args
        } else {
            listOf(executable) + args
        }
    }
}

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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkihub.data.cli.ReopenResult.Step
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceHandleClass
import me.rerere.rikkihub.data.workspace.WorkspaceHandleToken
import me.rerere.rikkihub.data.workspace.WorkspaceOperationKind
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds
import me.rerere.rikkihub.service.WorkCoordinator
import me.rerere.rikkihub.utils.activeDnsServers
import me.rerere.workspace.RootfsPatchOptionsSpec
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.WorkspaceSafeDelete
import me.rerere.workspace.WorkspaceSubprocess
import me.rerere.workspace.WorkspaceSubprocessRequest
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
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
    /** True when borrowing a shared container in isolated pure-chat mode (empty `/workspace`). */
    val usesSharedWorkspace: Boolean = false,
    /** Minimal exposed mount targets when [usesSharedWorkspace] is true (e.g. `/upload` for attachments). */
    val exposedTargetsOverride: Set<String> = emptySet(),
    /** Whether to bind the conversation's folders (`CliHistory` at `/.antihistory`, `CliSkills` at `/.rkskills`); off for ephemeral catalog probes. */
    val mountConversationFolders: Boolean = true,
    /** Optional caller-owned isolated `/workspace`; otherwise a pure-chat process gets a private temporary directory. */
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

/** The requested channel is already in use or cannot be safely replaced. */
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
    data object Approve : CliApprovalDecision
    data class Deny(val reason: String = "", val byUser: Boolean = false) : CliApprovalDecision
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
 * Owns active conversations and retains one idle process for reuse. Structural workspace
 * changes close the matching [WorkspaceHandleClass.CLI_SESSION] handles.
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
        internal var emptyWorkspace: File? = null
        internal var revisionPrefix: AgyRevisionStore.Replay? = null
        @Volatile internal var verifiedRevisionChannel: AcpSession.Channel? = null
            private set
        internal var token: WorkspaceHandleToken? = null
        internal var catalogObserver: Job? = null
        internal var retireJob: Job? = null
        internal var retireGeneration = 0L
        internal var claimSession: ((String) -> Unit)? = null
        internal val writes = mutableSetOf<WorkspaceRuntimeGate.WriteLease>()
        private var runtimeMirror: Job? = null
        private val _runtime = MutableStateFlow(AcpRuntimeInfo())

        /** Runtime of the conversation's current session ([mainChannel]); empty before one is open. */
        val runtime: StateFlow<AcpRuntimeInfo> = _runtime.asStateFlow()

        /** The conversation's current session in this process. */
        @Volatile var mainChannel: AcpSession.Channel? = null
            private set

        internal fun agyMcpServers(): JsonArray {
            val endpoint = bridge ?: return JsonArray(emptyList())
            if (endpoint.exposedToolNames().isEmpty()) return JsonArray(emptyList())
            check(session.agent.mcpHttp) { "Antigravity 无法连接本轮工具，本轮未发送。" }
            return JsonArray(listOf(endpoint.toAcpMcpServerJson()))
        }

        internal fun requireAgyTarget(channel: AcpSession.Channel) {
            val endpoint = bridge?.takeIf { it.exposedToolNames().isNotEmpty() }
            if (!channel.isOpen || session.channel(channel.sessionId) !== channel) {
                throw AcpClosedException("Antigravity 原会话已关闭，本轮未发送。")
            }
            check(channel.cwd == launch.cwd && channel.mcpEndpoint == endpoint?.mcpEndpointUrl &&
                channel.mcpName == endpoint?.let { AcpLocalBridge.SERVER_NAME } &&
                (launch.agyRevisionSession == null || launch.agyRevisionSession == channel.sessionId)
            ) { "Antigravity 会话配置已变化，本轮未发送。" }
        }

        @Synchronized fun useMainChannel(channel: AcpSession.Channel) {
            if (launch.agyRevisionLinux != null) requireAgyTarget(channel)
            claimSession?.invoke(channel.sessionId)
            if (revisionPrefix != null) verifiedRevisionChannel = channel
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

    private data class Directory(val path: String, val key: Any?) {
        fun same(other: Directory) = path == other.path || key != null && key == other.key
    }

    private data class NativeSession(val directory: Directory?, val sid: String) {
        fun same(other: NativeSession): Boolean = sid == other.sid &&
            (directory == null || other.directory == null || directory.same(other.directory))
    }

    private class Turn(val chat: Uuid, val sessions: MutableSet<NativeSession>) :
        AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Turn>
        var admitted = false
        var cancelled = false
        var childPrefix: NativeSession? = null
        fun conflicts(other: Turn) = chat == other.chat || sessions.any { key -> other.sessions.any(key::same) }
    }

    private enum class Purpose { CHAT, CANDIDATE, PROBE }

    /** The reservation survives detachment until the gate actually observes process exit. */
    private class Connection(
        val launch: CliLaunch,
        val purpose: Purpose,
        val directory: Directory?,
        val revision: Directory?,
        val sharedProfile: Directory?,
        var turn: Turn?,
    ) {
        val chat = launch.conversationId
        val sessions = mutableSetOf<NativeSession>()
        var live: Live? = null
        var registered = false
        var finishing = false
        var retiring = false
        var failed = false
        var cancelled = false
        var startJob: Job? = null
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    // Start commit and explicit close are serialized. No operation waits for a process under either lock.
    private val mutex = Mutex()
    private val connections = linkedSetOf<Connection>()
    private val waitingConnections = linkedSetOf<Connection>()
    private val turns = linkedSetOf<Turn>()
    private val changes = MutableStateFlow(0L)
    private var limit = 1
    private var appInBackground = false
    private val pendingApprovals = ConcurrentHashMap<Triple<Uuid, Uuid, String>, CompletableDeferred<CliApprovalDecision>>()

    private val processes = MutableStateFlow<Map<Uuid, CliProcessState>>(emptyMap())
    private val _state = MutableStateFlow<CliProcessState?>(null)
    val state: StateFlow<CliProcessState?> = _state.asStateFlow()

    fun processFor(chat: Uuid): Flow<CliProcessState?> = processes.map { it[chat] }.distinctUntilChanged()
    fun processState(chat: Uuid): CliProcessState? = processes.value[chat]

    internal fun observeLimit(limits: Flow<Int>) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            limits.distinctUntilChanged().collect {
                synchronized(connections) { limit = it }
                changes.update { version -> version + 1 }
            }
        }
    }

    private fun currentLocked(chat: Uuid): Live? = connections.firstOrNull {
        it.chat == chat && it.purpose == Purpose.CHAT && it.registered && !it.finishing && !it.retiring
    }?.live

    private fun registered(live: Live) = synchronized(connections) {
        connections.any { it.live === live && it.registered && !it.finishing && !it.retiring }
    }

    private fun directory(file: File): Directory {
        val canonical = file.canonicalFile
        val key = try {
            Files.readAttributes(canonical.toPath(), BasicFileAttributes::class.java).fileKey()
        } catch (_: IOException) {
            null
        }
        return Directory(canonical.path, key)
    }

    private suspend fun storage(host: String?) = host?.let { workspaceRepository.localLinuxDir(it) }
        ?.let { withContext(Dispatchers.IO) { directory(AgyProfileStore.cliDataDir(it)) } }

    private suspend fun waitForChange(version: Long) {
        val slot = currentCoroutineContext()[WorkCoordinator.Slot]
        if (slot == null) changes.first { it != version }
        else slot.awaitDecision("connection") { changes.first { it != version } }
    }

    /** Retain the source and any adopted SID across both candidates, commit, and the business prompt. */
    internal suspend fun <T> withAgyTurn(
        conversationId: Uuid,
        cli: ConversationCliSession,
        block: suspend () -> T,
    ): T {
        val inherited = currentCoroutineContext()[Turn]
        if (inherited?.chat == conversationId) {
            synchronized(connections) {
                if (inherited !in turns || inherited.cancelled) throw CancellationException("CLI turn ended")
            }
            return block()
        }
        val turn = Turn(conversationId, mutableSetOf())
        cli.acpSessionId?.let { sid ->
            // The child already owns a private, sealed copy. Its pre-fork SID is the parent's text only.
            val source = if (cli.agyForkFromSid == sid && cli.agyRevision != null && cli.agyRevisionProof != null) {
                val copy = withContext(Dispatchers.IO) {
                    val linux = AgyRevisionStore(appContext.noBackupFilesDir).linux(conversationId, cli)
                    directory(AgyProfileStore.cliDataDir(linux))
                }
                NativeSession(copy, sid).also { turn.childPrefix = it }
            } else NativeSession(storage(cli.hostKey), sid)
            turn.sessions.add(source)
        }
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val version = changes.value
                var victim: Live? = null
                synchronized(connections) {
                    turns.add(turn)
                    if (turn.cancelled) throw CancellationException("CLI conversation closed")
                    if (turns.takeWhile { it !== turn }.none(turn::conflicts)) {
                        val conflict = connections.firstOrNull { entry ->
                            val sameChat = entry.chat == conversationId
                            val sameSession = turn.sessions.any { key -> entry.sessions.any(key::same) }
                            if (!sameChat && !sameSession) return@firstOrNull false
                            if (sameChat && entry.live?.mainChannel?.runningCommands == true && !entry.retiring) {
                                // The receipt may be waiting for this chat's Job. Queue before assigning that Job.
                                if (sameSession || turn.sessions.isEmpty()) throw CliBusyException(conversationId)
                                return@firstOrNull entry.live?.busy == true
                            }
                            !sameChat || entry.retiring || !entry.registered || entry.live?.busy == true
                        }
                        if (conflict == null) {
                            // A late command on an older selected version retains its own channel and mounts.
                            connections.firstOrNull { it.chat == conversationId && !it.finishing &&
                                it.live?.mainChannel?.runningCommands == true
                            }?.let {
                                it.finishing = true
                                publishStateLocked()
                            }
                            turn.admitted = true
                        } else {
                            check(!conflict.failed) { "Antigravity 上一进程尚未退出，本轮未发送。" }
                            victim = conflict.live?.takeIf { !conflict.retiring && idleLocked(it) }
                            victim?.let { detachLocked(it) }
                        }
                    }
                }
                if (turn.admitted) break
                val retire = victim
                if (retire != null) retireHandle(retire) else waitForChange(version)
            }
            return withContext(turn) { block() }
        } finally {
            val victim = synchronized(connections) {
                turns.remove(turn)
                connections.filter { it.turn === turn }.forEach { it.turn = null }
                currentLocked(conversationId)?.takeIf { idleLocked(it) }?.let { armTimerLocked(it) }
                excessIdleLocked()
            }
            changes.update { it + 1 }
            if (victim != null) retireHandle(victim)
        }
    }

    /** Called synchronously before a new channel becomes visible or a fork can be adopted. */
    internal fun claimAgySession(live: Live, sid: String) {
        synchronized(connections) {
            val connection = connections.firstOrNull { it.live === live && it.registered && !it.retiring }
                ?: throw AcpClosedException("Antigravity 连接已关闭。")
            val key = connection.turn?.childPrefix?.takeIf { it.sid == sid } ?: NativeSession(connection.directory, sid)
            if (connections.any { it !== connection && it.sessions.any(key::same) } ||
                turns.any { it !== connection.turn && it.admitted && it.sessions.any(key::same) }
            ) {
                connection.cancelled = true
                throw CliBusyException(connection.chat)
            }
            connection.sessions.add(key)
            connection.turn?.sessions?.add(key)
        }
    }

    internal fun trackNativeWrite(acp: AcpSession, lease: WorkspaceRuntimeGate.WriteLease) {
        synchronized(connections) {
            val live = connections.firstOrNull { it.live?.session === acp && it.registered && !it.retiring }?.live
            if (live != null && live.busy && !acp.isClosed) {
                live.writes.removeAll { it.isClosed }
                live.writes.add(lease)
                return
            }
        }
        lease.close()
        throw AcpClosedException("Antigravity 连接已关闭。")
    }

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
        synchronized(connections) {
            appInBackground = inBackground
            for (entry in connections) {
                val live = entry.live ?: continue
                if (entry.registered && !entry.retiring && idleLocked(live)) armTimerLocked(live)
            }
        }
    }

    fun onSystemTrimMemory(level: Int) {
        @Suppress("DEPRECATION")
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> scope.launch { retireIdleImmediate() }
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> synchronized(connections) {
                if (appInBackground) for (entry in connections) {
                    val live = entry.live ?: continue
                    if (entry.registered && !entry.retiring && idleLocked(live) && live.retireJob?.isActive != true) {
                        armTimerLocked(live)
                    }
                }
            }
        }
    }

    private fun cancelTimerLocked(live: Live) {
        live.retireGeneration++
        live.retireJob?.cancel()
        live.retireJob = null
    }

    private fun armTimerLocked(live: Live) {
        cancelTimerLocked(live)
        val generation = live.retireGeneration
        val timeout = if (appInBackground) backgroundIdleTimeoutMs else idleTimeoutMs
        val elapsed = if (appInBackground) 0L else (nowMonoMs() - live.lastUsedMonoMs).coerceAtLeast(0L)
        live.retireJob = scope.launch {
            delay((timeout - elapsed).coerceAtLeast(0L))
            val victim = synchronized(connections) {
                if (currentLocked(live.launch.conversationId) === live && generation == live.retireGeneration &&
                    idleLocked(live) && nowMonoMs() - live.lastUsedMonoMs >= timeout
                ) detachLocked(live) else null
            }
            if (victim != null) retireHandle(victim)
        }
    }

    suspend fun <T> withAgent(launch: CliLaunch, block: suspend (Live) -> T): T =
        withAgent(launch, null, Purpose.CHAT, block)

    /** The fork's new identity can still be in its WAL when the RPC returns. Close before adoption. */
    internal suspend fun <T> withAgyCandidate(launch: CliLaunch, block: suspend (Live) -> T): T {
        check(launch.agent.id == CliAgent.AGY && launch.agyRevisionLinux != null)
        return withAgent(launch, null, Purpose.CANDIDATE, block)
    }

    internal fun currentAgyChannel(live: Live, id: String, meta: JsonObject?): AcpSession.Channel? {
        val current = live.mainChannel?.takeIf { it.isOpen } ?: return null
        if (!registered(live) || !active(live) || current.sessionId != id ||
            current.systemAppend != meta?.obj("antigravity")?.obj("systemPrompt")?.str("append")
        ) throw AcpClosedException("Antigravity 会话配置已变化，本轮未发送。")
        live.requireAgyTarget(current)
        return current
    }

    internal suspend fun reopenAgy(live: Live, id: String, meta: JsonObject?): ReopenResult {
        val launch = live.launch
        check(launch.agent.id == CliAgent.AGY && launch.agyRevisionLinux == null)
        if (runningCommands(launch.conversationId, id)) {
            return ReopenResult.Unavailable(Step.BUSY, Step.NOT_ATTEMPTED, CliBusyException(launch.conversationId))
        }
        if (!registered(live) || !active(live)) throw AcpClosedException("Antigravity 连接已关闭。")
        suspend fun storage() = withContext(Dispatchers.IO) {
            try {
                workspaceRepository.localLinuxDir(launch.workspaceId)?.let { AgyProfileStore.sessionStorage(it, id) }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            }
        }
        claimAgySession(live, id)
        val before = storage()
        val result = try {
            live.session.reopenAgy(id, launch.cwd, live.agyMcpServers(), meta)
        } catch (cancel: CancellationException) {
            // The agent may still finish a cancelled load. A later turn must not inherit that session.
            withContext(NonCancellable) {
                retireHandle(live)
            }
            throw cancel
        }
        if (result is ReopenResult.Opened) {
            if (!registered(live) || !active(live)) {
                throw AcpClosedException("Antigravity 原会话已关闭，本轮未发送。")
            }
            live.requireAgyTarget(result.opened.channel)
            return result
        }
        if (result !is ReopenResult.Unavailable || live.session.channel(id) != null) return result
        val missing = result.resume in setOf(Step.MISSING, Step.UNREADABLE, Step.CORRUPT) &&
            result.load in setOf(Step.MISSING, Step.UNREADABLE, Step.CORRUPT, Step.EMPTY_REPLAY)
        // A load of an unknown id can leave a blank session open in this process. Never reuse it.
        val canVerify = missing && registered(live) && active(live)
        retireHandle(live)
        if (!canVerify || before == null || !live.process.awaitClosed(CLOSE_AWAIT_MS) ||
            before != storage() || runningCommands(launch.conversationId, id)
        ) return result
        val lost = withContext(Dispatchers.IO) {
            try {
                before.lost(id)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                false
            }
        }
        currentCoroutineContext().ensureActive()
        return result.copy(storageLost = lost && before == storage())
    }

    internal suspend fun prepareFreehand(
        process: Live,
        channel: AcpSession.Channel,
        restored: Boolean,
        binding: String,
        current: suspend () -> Boolean,
        previousProfileHash: String? = null,
        legacyProfileHashes: Collection<String> = emptyList(),
        adopted: ConversationCliSession? = null,
    ): FreehandPrompt? {
        val bridge = checkNotNull(process.bridge)
        val id = channel.sessionId
        val launch = process.launch
        val store = checkNotNull(profileStore)
        val profile = checkNotNull(process.profileMount)
        val hash = checkNotNull(launch.agyProfileHash)
        // SessionStart may arrive either before session/new returns or during the first prompt.
        val earlyStart = bridge.guardStarted(id)
        // A freshly adopted fork may not emit SessionStart on load. Its sealed local prefix only
        // admits the prompt; FreehandPrompt still requires this turn's PreInvocation to execute.
        val acceptedFork = adopted != null && adopted.isFreehandAgy &&
            adopted.agyRestoreStamp == null && adopted.agyForkFromSid == null &&
            adopted.acpSessionId == id && adopted.localBinding == binding && adopted.hostKey == launch.workspaceId &&
            adopted.agentProfileHash == hash && launch.agyRevisionSession == id && process.verifiedRevisionChannel === channel &&
            adopted.agyRevision != null && adopted.agyRevision == launch.agyRevisionLinux?.parentFile?.name &&
            launch.agyRevisionLinux?.parentFile?.parentFile?.name == launch.conversationId.toString() &&
            adopted.agyRevisionProof != null && adopted.agyRevisionProof == launch.agyRevisionProof
        suspend fun ready(): Boolean = withContext(Dispatchers.IO) {
            registered(process) && process.mainChannel === channel && channel.isOpen && process.process.isAlive &&
                process.token?.let { workspaceRepository.runtimeGate.isHandleFresh(it) } == true &&
                store.freehandHookCurrent(profile, bridge) &&
                (!restored || earlyStart || acceptedFork || store.hasOrMigrateFreehandOrigin(
                    launch.conversationId, id, binding, hash, previousProfileHash, legacyProfileHashes,
                ))
        }
        check(launch.freehandMountIsolation && launch.agent.id == CliAgent.AGY &&
            !launch.usesSharedWorkspace && ready()) { FREEHAND_CHECK_FAILED }
        return bridge.prepareFreehand(
            sessionId = id,
            restored = restored,
            needsOrigin = !restored || acceptedFork || earlyStart,
            current = { ready() && current() },
            persistOrigin = {
                withContext(Dispatchers.IO) {
                    if (!store.hasFreehandOrigin(launch.conversationId, id, binding, hash)) {
                        store.rememberFreehandOrigin(launch.conversationId, id, binding, hash)
                    }
                }
            },
        )
    }

    /** An operation on a specific live history must never start a replacement process or switch sessions. */
    internal suspend fun <T> withCurrentChannel(
        conversationId: Uuid,
        sessionId: String,
        block: suspend (AcpSession.Channel) -> T,
    ): T {
        val current = synchronized(connections) { currentLocked(conversationId) }
        val channel = current?.mainChannel?.takeIf { it.sessionId == sessionId }
            ?: throw AcpClosedException("CLI session is no longer active")
        return withAgent(current.launch, channel, Purpose.CHAT) { process ->
            if (process.mainChannel !== channel || !channel.isOpen) throw AcpClosedException("CLI session closed")
            block(channel)
        }
    }

    private suspend fun <T> withAgent(
        launch: CliLaunch,
        requiredChannel: AcpSession.Channel?,
        purpose: Purpose,
        block: suspend (Live) -> T,
    ): T {
        val chat = launch.conversationId
        val parent = currentCoroutineContext()[Turn]?.takeIf { it.chat == chat }
        val agy = launch.agent.id == CliAgent.AGY && purpose != Purpose.PROBE
        if (agy && parent == null && requiredChannel == null) {
            val cli = ConversationCliSession(
                agentId = launch.agent.id, hostKey = launch.workspaceId,
                acpSessionId = launch.agyRevisionSession ?: liveChannel(chat)?.sessionId,
            )
            return withAgyTurn(chat, cli) { withAgent(launch, null, purpose, block) }
        }
        val source = if (agy) storage(launch.workspaceId) else null
        val revision = launch.agyRevisionLinux?.let { withContext(Dispatchers.IO) { directory(it) } }
        val sharedProfile = launch.agyProfileMountSource?.takeUnless { launch.freehandMountIsolation }?.let { profile ->
            withContext(Dispatchers.IO) {
                val owned = launch.agyProfileHash != null && profile.name == "v-${launch.agyProfileHash}" &&
                    profile.parentFile?.canonicalFile == profileStore?.profileDir(chat.toString())?.canonicalFile
                if (owned) null else directory(profile)
            }
        }
        val request = Connection(launch, purpose, source, revision, sharedProfile, parent)
        if (agy) launch.agyRevisionSession?.let { sid ->
            request.sessions.add(parent?.childPrefix?.takeIf { it.sid == sid } ?: NativeSession(source, sid))
        }
        val entry = try {
            reserveConnection(request, requiredChannel)
        } finally {
            if (synchronized(connections) { waitingConnections.remove(request) }) changes.update { it + 1 }
        }
        try {
            val live = if (entry === request) startReserved(entry) else checkNotNull(entry.live)
            currentCoroutineContext().ensureActive()
            return workspaceRepository.runtimeGate.withOperation(
                workspaceId = workspaceRepository.cliHostGateId(launch.workspaceId),
                kind = WorkspaceOperationKind.GENERATION,
                handleClass = WorkspaceHandleClass.CLI_SESSION,
            ) {
                if (!registered(live) || !active(live)) throw AcpClosedException("CLI session closed")
                block(live)
            }
        } finally {
            withContext(NonCancellable) {
                val released = mutableListOf<WorkspaceRuntimeGate.WriteLease>()
                val victim = synchronized(connections) {
                    val live = entry.live
                    when {
                        live == null -> {
                            if (!entry.failed) connections.remove(entry)
                            null
                        }
                        entry !in connections -> {
                            // An explicit close can beat the turn's final write verification.
                            released.addAll(live.writes)
                            live.writes.clear()
                            null
                        }
                        else -> {
                            live.lastUsedMonoMs = nowMonoMs()
                            live.busy = false
                            live.writes.removeAll { it.isClosed }
                            when {
                                entry.retiring -> live.takeIf { purpose == Purpose.CANDIDATE }
                                !entry.registered || entry.cancelled || purpose != Purpose.CHAT || !active(live) ||
                                    live.writes.isNotEmpty() && live.mainChannel?.runningCommands != true -> detachLocked(live)
                                else -> {
                                    if (idleLocked(live)) armTimerLocked(live)
                                    publishStateLocked()
                                    excessIdleLocked()
                                }
                            }
                        }
                    }
                }
                released.forEach { it.close() }
                if (victim != null) retireHandle(victim)
                changes.update { it + 1 }
                if (purpose == Purpose.CANDIDATE) {
                    check(synchronized(connections) { entry !in connections }) {
                        "Antigravity 尚未保存新会话，本轮未发送。"
                    }
                }
            }
        }
    }

    private fun blockerLocked(request: Connection): Connection? = connections.firstOrNull { entry ->
        entry.chat == request.chat && !entry.finishing ||
            request.revision != null && entry.revision?.same(request.revision) == true ||
            request.sharedProfile != null && entry.sharedProfile?.same(request.sharedProfile) == true ||
            request.sessions.any { key -> entry.sessions.any(key::same) }
    }

    private suspend fun reserveConnection(request: Connection, required: AcpSession.Channel?): Connection {
        val chat = request.chat
        while (true) {
            currentCoroutineContext().ensureActive()
            val version = changes.value
            var victim: Live? = null
            val granted = mutex.withLock {
                synchronized(connections) {
                    if (request.cancelled || request.turn?.let { it.cancelled || it !in turns } == true) {
                        throw CancellationException("CLI session closed before startup")
                    }
                    val current = currentLocked(chat)
                    if (required != null && (current?.mainChannel !== required || !required.isOpen)) {
                        throw AcpClosedException("CLI session changed")
                    }
                    if (turns.any { it.admitted && it.chat == chat && it !== request.turn } ||
                        current?.busy == true || current?.mainChannel?.runningCommands == true
                    ) throw CliBusyException(chat)
                    if (request.purpose == Purpose.CHAT && current != null && reusable(current, request.launch)) {
                        val entry = connections.first { it.live === current }
                        entry.turn = request.turn
                        current.busy = true
                        cancelTimerLocked(current)
                        publishStateLocked()
                        return@synchronized entry
                    }
                    if (required != null) throw AcpClosedException("CLI session expired")
                    if (turns.any { owner ->
                            owner.admitted && owner !== request.turn &&
                                request.sessions.any { key -> owner.sessions.any(key::same) }
                        }
                    ) throw CliBusyException(chat)
                    waitingConnections.add(request)
                    val conflict = blockerLocked(request)
                    when {
                        conflict != null -> {
                            check(!conflict.failed) { "CLI 上一进程尚未退出，本轮未发送。" }
                            if (conflict.chat == chat && (conflict.finishing || conflict.live?.busy == true)) {
                                throw CliBusyException(chat)
                            }
                            val old = conflict.live
                            if (old != null && conflict.registered && !conflict.retiring &&
                                (conflict.chat == chat || idleLocked(old))
                            ) victim = detachLocked(old)
                        }
                        connections.size < limit + 1 -> {
                            val earlier = waitingConnections.takeWhile { it !== request }.any {
                                !it.cancelled && it.turn?.cancelled != true && blockerLocked(it) == null
                            }
                            if (!earlier) {
                                connections.add(request)
                                request.turn?.sessions?.addAll(request.sessions)
                                return@synchronized request
                            }
                        }
                        request.purpose == Purpose.PROBE -> throw CliBusyException(chat)
                        else -> {
                            val idle = connections.firstOrNull { it.registered && !it.retiring && it.live?.let(::idleLocked) == true }
                            victim = idle?.live?.let { detachLocked(it) }
                        }
                    }
                    null
                }
            }
            if (granted != null) return granted
            val retire = victim
            if (retire != null) retireHandle(retire) else waitForChange(version)
        }
    }

    private suspend fun startReserved(entry: Connection): Live = coroutineScope {
        val job = currentCoroutineContext().job
        synchronized(connections) {
            if (entry.cancelled || entry.turn?.cancelled == true) throw CancellationException("CLI session closed while starting")
            entry.startJob = job
        }
        try {
            val started = start(entry.launch, entry)
            mutex.withLock {
                synchronized(connections) {
                    job.ensureActive()
                    if (entry.cancelled || entry.turn?.cancelled == true || entry !in connections || entry.retiring || !active(started)) {
                        throw CancellationException("CLI session closed while starting")
                    }
                    entry.registered = true
                    started.busy = true
                    if (entry.launch.agent.id == CliAgent.AGY && entry.purpose != Purpose.PROBE) {
                        started.claimSession = { claimAgySession(started, it) }
                    }
                    publishStateLocked()
                }
            }
            started.session.closed.invokeOnCompletion {
                scope.launch {
                    val victim = synchronized(connections) {
                        if (entry in connections && !entry.retiring && !started.busy) detachLocked(started) else null
                    }
                    if (victim != null) retireHandle(victim)
                }
            }
            started
        } catch (failure: Throwable) {
            val orphan = synchronized(connections) { entry.live?.takeIf { !entry.retiring && entry in connections } }
            if (orphan != null) retireHandle(orphan)
            throw failure
        } finally {
            synchronized(connections) { entry.startJob = null }
        }
    }

    /** Board and provider processes have their own queues and lifecycle. */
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
        )
        val existing = synchronized(connections) {
            connections.firstOrNull { !it.retiring && (!it.registered || it.live?.busy == true) }
                ?.let { throw CliBusyException(it.chat) }
            connections.filter { it.purpose == Purpose.CHAT && it.registered && !it.finishing && !it.retiring }
                .mapNotNull { it.live }.filter(::active)
        }
        existing.firstOrNull {
            it.launch.agent == agent && it.launch.workspaceId == workspaceId && it.runtime.value.hasCatalogChoices
        }?.let { return it.runtime.value }
        existing.firstOrNull { it.launch.agent.id == CliAgent.AGY && it.mainChannel?.isOpen == true }?.let {
            // A cached catalogue from another observation is not a fresh receipt.
            val cached = catalogStore?.resolve(agent.id, workspaceId)
                ?.takeIf { item -> item.hostKey == workspaceId && item.hasChoices }
                ?: throw CliBusyException(it.launch.conversationId)
            return AcpRuntimeInfo(
                configOptions = cached.configOptions,
                models = cached.models,
                currentModelId = cached.defaultModelId,
                modes = cached.modes,
                currentModeId = cached.defaultModeId,
            )
        }
        val runtime = withTimeout(PROBE_TIMEOUT_MS) {
            withAgent(probeLaunch, null, Purpose.PROBE) { live ->
                val opened = live.session.open(savedSessionId = null, cwd = probeLaunch.cwd, newSessionMeta = null)
                val captured = opened.channel.runtime.value
                withTimeoutOrNull(PROBE_CLOSE_SESSION_MS) { opened.channel.close() }
                captured
            }
        }
        catalogStore?.record(agent.id, workspaceId, runtime)
        return runtime
    }

    private fun current(chat: Uuid): Live? = synchronized(connections) {
        currentLocked(chat)?.takeUnless { it.session.isClosed }
    }

    fun liveSession(conversationId: Uuid): AcpSession? = current(conversationId)?.session

    fun liveChannel(conversationId: Uuid): AcpSession.Channel? = current(conversationId)?.mainChannel

    fun liveBridge(conversationId: Uuid): AcpLocalBridge? = current(conversationId)?.bridge

    /** A workspace-only diagnostic cannot pick an arbitrary conversation's route. */
    fun liveBridgeForWorkspace(workspaceId: String): Pair<Uuid, AcpLocalBridge>? = synchronized(connections) {
        connections.filter {
            it.launch.workspaceId == workspaceId && it.purpose == Purpose.CHAT && it.registered && !it.finishing && !it.retiring
        }.mapNotNull { entry ->
            entry.live?.takeUnless { it.session.isClosed }?.bridge?.let { entry.chat to it }
        }.singleOrNull()
    }

    data class LivePreviewSnapshot(
        val processAlive: Boolean,
        val processBusy: Boolean,
        val activeSessionId: String?,
        val workspaceId: String,
        val injectedWorldInfoHashes: Map<String, String>,
        val agyProfileHash: String? = null,
        val systemAppend: String? = null,
    )

    /** Read-only snapshot without starting a process. */
    fun livePreviewSnapshot(conversationId: Uuid, acpSessionId: String?): LivePreviewSnapshot? {
        val current = current(conversationId) ?: return null
        val activeId = current.mainChannel?.sessionId
        val dedupSession = acpSessionId ?: activeId
        return LivePreviewSnapshot(
            processAlive = true,
            processBusy = current.busy,
            activeSessionId = activeId,
            workspaceId = current.launch.workspaceId,
            injectedWorldInfoHashes = if (dedupSession != null) current.worldInfoInjectedSnapshot(dedupSession) else emptyMap(),
            agyProfileHash = current.launch.agyProfileHash,
            systemAppend = current.mainChannel?.systemAppend,
        )
    }

    fun isRunning(conversationId: Uuid): Boolean = synchronized(connections) {
        connections.any { it.chat == conversationId && !it.retiring && (!it.registered || it.live?.busy == true) }
    }

    /** Registers the wait for the user's answer to a permission card; see [tryDeliverPermissionDecision]. */
    fun awaitApproval(conversationId: Uuid, messageId: Uuid, toolCallId: String): CompletableDeferred<CliApprovalDecision>? {
        val key = Triple(conversationId, messageId, toolCallId)
        val waiter = CompletableDeferred<CliApprovalDecision>()
        if (pendingApprovals.putIfAbsent(key, waiter) != null) return null
        val close = liveSession(conversationId)?.closed?.invokeOnCompletion { waiter.cancel() }
        waiter.invokeOnCompletion {
            close?.dispose()
            pendingApprovals.remove(key, waiter)
            changes.update { it + 1 }
        }
        return waiter
    }

    /** Wakes the turn waiting on this card. False = no turn is waiting (process gone, app restarted). */
    fun tryDeliverPermissionDecision(conversationId: Uuid, messageId: Uuid, toolCallId: String, decision: CliApprovalDecision): Boolean =
        pendingApprovals[Triple(conversationId, messageId, toolCallId)]?.complete(decision) == true

    internal suspend fun retireForRevision(conversationId: Uuid, id: String) {
        val owner = currentCoroutineContext()[Turn]
        val victim = mutex.withLock {
            synchronized(connections) {
                check(turns.none { it.admitted && it.chat == conversationId && it !== owner })
                check(connections.none { it.chat == conversationId && !it.registered })
                check(!runningCommands(conversationId, id)) { "Background commands are still running for $conversationId" }
                connections.firstOrNull { it.chat == conversationId && !it.finishing }?.live?.let {
                    // A rejected revision load can leave an authenticated process without a main channel.
                    check(!it.busy && ((it.mainChannel?.sessionId ?: it.launch.agyRevisionSession) == id ||
                        it.mainChannel == null && !it.process.isAlive))
                    detachLocked(it)
                }
            }
        } ?: return
        retireHandle(victim)
        check(synchronized(connections) { connections.none { it.live === victim } }) {
            "Antigravity 原会话尚未退出，本轮未发送。"
        }
    }

    suspend fun closeConversation(conversationId: Uuid) {
        val owner = currentCoroutineContext()[Turn]
        synchronized(connections) {
            turns.filter { it.chat == conversationId && it !== owner }.forEach { it.cancelled = true }
        }
        closeMatching { it.chat == conversationId }
    }

    internal suspend fun closeConversation(conversationId: Uuid, expected: AcpSession) =
        closeMatching { it.chat == conversationId && it.live?.session === expected }

    suspend fun closeWorkspace(workspaceId: String) = closeMatching { it.launch.workspaceId == workspaceId }

    private suspend fun closeMatching(matches: (Connection) -> Boolean) {
        val (jobs, victims) = mutex.withLock {
            synchronized(connections) {
                waitingConnections.filter(matches).forEach { it.cancelled = true }
                val closing = connections.filter(matches)
                closing.forEach { it.cancelled = true }
                closing.mapNotNull { it.startJob } to closing.mapNotNull { entry ->
                    entry.live?.takeIf { entry.registered }?.let { detachLocked(it) }
                }
            }
        }
        changes.update { it + 1 }
        withContext(NonCancellable) {
            jobs.forEach { it.cancel(CancellationException("CLI session closed while starting")) }
            victims.forEach { retireHandle(it) }
            jobs.forEach { it.join() }
        }
    }

    private fun active(process: Live): Boolean =
        !process.session.isClosed && process.process.isAlive &&
            process.token?.let { workspaceRepository.runtimeGate.isHandleFresh(it) } == true

    private fun reusable(existing: Live, launch: CliLaunch): Boolean =
        !existing.busy && existing.launch == launch && active(existing) &&
            (launch.agyRevisionLinux == null || existing.mainChannel?.isOpen == true)

    internal fun mountedRevisions(id: Uuid): Set<String> = synchronized(connections) {
        (connections.asSequence() + waitingConnections.asSequence()).mapNotNullTo(mutableSetOf()) { entry ->
            entry.launch.agyRevisionLinux?.parentFile?.name?.takeIf { entry.chat == id }
        }
    }

    internal fun runningCommands(id: Uuid, sid: String? = null): Boolean = synchronized(connections) {
        connections.any { entry ->
            entry.chat == id && entry.live?.mainChannel?.let {
                it.runningCommands && (sid == null || it.sessionId == sid)
            } == true
        }
    }

    internal suspend fun awaitCommands(chat: Uuid, sid: String?) {
        changes.first { !runningCommands(chat, sid) }
    }

    internal suspend fun finishCommands(acp: AcpSession, channel: AcpSession.Channel) {
        val released = mutableListOf<WorkspaceRuntimeGate.WriteLease>()
        val victim = synchronized(connections) {
            val entry = connections.firstOrNull { it.live?.session === acp && it.live?.mainChannel === channel }
                ?: return
            if (!channel.runningCommands || entry.retiring || acp.isClosed) return
            channel.runningCommands = false
            val live = checkNotNull(entry.live)
            live.writes.filterTo(released) { it.command }
            live.writes.removeAll { it.command }
            if (!live.busy) {
                live.lastUsedMonoMs = nowMonoMs()
                if (entry.finishing || live.writes.any { !it.isClosed }) {
                    detachLocked(live)
                } else {
                    if (idleLocked(live)) armTimerLocked(live)
                    excessIdleLocked()
                }
            } else null
        }
        released.forEach { it.close() }
        changes.update { it + 1 }
        if (victim != null) retireHandle(victim)
    }

    private fun idleLocked(live: Live, owner: Turn? = null): Boolean =
        !live.busy && live.mainChannel?.runningCommands != true &&
            pendingApprovals.keys.none { it.first == live.launch.conversationId } &&
            turns.none { it !== owner && it.admitted && it.chat == live.launch.conversationId }

    private fun excessIdleLocked(): Live? {
        val idle = connections.filter { it.registered && !it.retiring && it.purpose == Purpose.CHAT }
            .mapNotNull { it.live }.filter(::idleLocked)
        return if (idle.size > 1) detachLocked(idle.minBy { it.lastUsedMonoMs }) else null
    }

    private fun detachLocked(live: Live): Live {
        connections.firstOrNull { it.live === live }?.let {
            it.retiring = true
            cancelTimerLocked(live)
            publishStateLocked()
        }
        return live
    }

    internal suspend fun retireIdleImmediate(expected: AcpSession? = null) {
        val owner = if (expected == null) null else currentCoroutineContext()[Turn]
        val victims = synchronized(connections) {
            connections.filter { it.registered && !it.retiring }
                .mapNotNull { it.live }
                .filter { (expected == null || it.session === expected) && idleLocked(it, owner) }
                .map { detachLocked(it) }
        }
        victims.forEach { retireHandle(it) }
    }

    private suspend fun retireHandle(existing: Live) {
        withContext(NonCancellable) {
            synchronized(connections) { detachLocked(existing) }
            existing.stopObservers()
            val token = existing.token
            try {
                if (token != null) {
                    workspaceRepository.runtimeGate.releaseHandle(token)
                } else {
                    existing.session.close()
                    existing.bridge?.close()
                    awaitExit(existing)
                }
            } catch (error: Exception) {
                synchronized(connections) { connections.firstOrNull { it.live === existing }?.failed = true }
                changes.update { it + 1 }
                Log.w(TAG, "closing CLI process failed", error)
            }
        }
    }

    private suspend fun awaitExit(live: Live) {
        if (!live.process.awaitClosed(CLOSE_AWAIT_MS)) {
            val watch = synchronized(connections) {
                val entry = connections.firstOrNull { it.live === live }
                if (entry == null || entry.failed) false else {
                    entry.failed = true
                    true
                }
            }
            changes.update { it + 1 }
            if (watch) scope.launch {
                live.process.awaitExit()
                // Retry through the gate's per-handle cleanup lock. A late exit cannot clear a newer mount.
                if (synchronized(connections) { connections.any { it.live === live } }) retireHandle(live)
            }
            error("CLI process did not exit within ${CLOSE_AWAIT_MS}ms")
        }
        withTimeoutOrNull(CLOSE_AWAIT_MS) { live.session.awaitReaders() }
        live.stopObservers()
        releaseLaunchFiles(live.launch, live.bridge, live.profileMount, live.emptyWorkspace, live.promptFile, live.promptHostFile)
        val released = synchronized(connections) {
            connections.removeAll { it.live === live }
            cancelTimerLocked(live)
            publishStateLocked()
            if (live.busy) emptyList() else live.writes.toList().also { live.writes.clear() }
        }
        released.forEach { it.close() }
        changes.update { it + 1 }
    }

    private suspend fun releaseLaunchFiles(
        launch: CliLaunch,
        bridge: AcpLocalBridge?,
        profile: File?,
        emptyWorkspace: File?,
        promptFile: String?,
        promptHostFile: File?,
    ) = withContext(Dispatchers.IO) {
        runCatching { bridge?.releaseHookExchange() }
        if (profile != null) {
            // Versioned profiles use an exclusive runtime copy. Original caller-owned directories
            // still require the matching bridge token before removing anything.
            profileStore?.clearRuntimeEnv(profile, bridge.takeIf { profile == launch.agyProfileMountSource })
        }
        emptyWorkspace?.let { runCatching { WorkspaceSafeDelete.deleteTreeNoFollow(it) } }
        launch.historyViewId?.let { view -> runCatching { history.releaseView(launch.conversationId, view) } }
        runCatching {
            if (promptHostFile != null) Files.deleteIfExists(promptHostFile.toPath())
            else if (promptFile != null) workspaceRepository.deleteRootfsFile(launch.workspaceId, promptFile)
        }
        Unit
    }

    private fun remoteCliUnsupportedMessage(): String =
        runCatching { appContext.resources.getString(me.rerere.rikkihub.R.string.cli_error_remote_workspace) }
            .getOrElse { "CLI mode is not supported for direct PC (remote SSH) workspaces." }

    private fun freehandReadback(linux: File, profile: File): WorkspaceBindMount? {
        var target = linux.canonicalFile
        for (part in RESULTS_DIR.trimStart('/').split('/')) {
            target = target.resolve(part)
            if (!target.mkdir() && !Files.isDirectory(target.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        }
        if (target.list()?.isEmpty() != true) return null
        val source = profile.resolve("readback")
        if (!source.mkdir()) return null
        return WorkspaceBindMount(source, RESULTS_DIR, required = true)
    }

    private suspend fun start(launch: CliLaunch, entry: Connection? = null): Live {
        val isStandaloneShared = launch.workspaceId == WorkspaceRuntimeIds.SHARED_CLI_HOST_ID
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
        val env = agent.envVars.filter { CliAgent.isAllowedEnvName(it.name) }
            .filterNot { modelRequest && it.name == "GEMINI_API_KEY" && it.value.isBlank() }
            .associate { it.name to it.value }
        val gateId = workspaceRepository.cliHostGateId(launch.workspaceId)
        val handle = workspaceRepository.runtimeGate.createHandle(
            workspaceId = gateId,
            handleClass = WorkspaceHandleClass.CLI_SESSION,
            close = { it: Live ->
                synchronized(connections) { detachLocked(it) }
                it.stopObservers()
                it.session.close()
                runCatching { it.bridge?.close() }
            },
            awaitClosed = ::awaitExit,
            spawn = {
                val workspace = if (isStandaloneShared) null else workspaceRepository.getById(launch.workspaceId)
                if (workspace?.remoteEnabled == true) throw CliRemoteWorkspaceUnsupportedException(remoteCliUnsupportedMessage())
                val bridge = if (launch.useLocalBridge || hasAgyProfile) {
                    AcpLocalBridge().start()
                } else null
                var promptFile: String? = null
                var promptHostFile: java.io.File? = null
                var profileMount = launch.agyProfileMountSource
                var spawned: WorkspaceSubprocess? = null
                var emptyWorkspace: File? = null
                try {
                    if (launch.freehandMountIsolation) {
                        profileMount = checkNotNull(profileStore).freehandMount(checkNotNull(profileMount), checkNotNull(launch.agyAgentName))
                    } else if (hasAgyProfile && entry != null && entry.sharedProfile == null && profileStore != null) {
                        profileMount = profileStore.runtimeMount(checkNotNull(profileMount))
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
                        val privateWorkspace = launch.usesSharedWorkspace && launch.explicitWorkspaceDir == null
                        if (privateWorkspace || hasAgyProfile && launch.useLocalBridge) {
                            val runtime = workspace?.let(workspaceRepository::runtimeKeyOf) ?: WorkspaceRuntimeIds.RUNTIME_KEY_SHARED
                            // Creating nested guest bind points also writes the rootfs. Respect maintenance here.
                            workspaceRepository.runtimeCoordinator?.acquireLease(runtime).use {
                                if (privateWorkspace) {
                                    // The shared host otherwise clears the preceding chat's /workspace on startup.
                                    emptyWorkspace = Files.createTempDirectory(
                                        appContext.cacheDir.canonicalFile.toPath(), "cli-workspace-",
                                    ).toFile()
                                }
                                if (hasAgyProfile && launch.useLocalBridge && bridge != null) {
                                    val linux = workspaceRepository.localLinuxDir(launch.workspaceId)
                                    bridge.openHookExchange(appContext.noBackupFilesDir, linux)?.let { add(it) }
                                    if (launch.freehandMountIsolation && linux != null) {
                                        freehandReadback(linux, checkNotNull(profileMount))?.let { add(it) }
                                    }
                                }
                            }
                        }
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
                    currentCoroutineContext().ensureActive()
                    val request = WorkspaceSubprocessRequest(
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
                        explicitWorkspaceDir = launch.explicitWorkspaceDir ?: emptyWorkspace,
                        agyRevisionInbox = inbox,
                    )
                    // Do not lose a just-spawned process to prompt cancellation while crossing IO dispatchers.
                    val process = withContext(NonCancellable) {
                        workspaceRepository.openSubprocess(
                            launch.workspaceId, request, filesScope = if (launch.usesSharedWorkspace) null else launch.filesScope,
                        )
                    }
                    spawned = process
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
                        it.emptyWorkspace = emptyWorkspace
                        synchronized(connections) { entry?.live = it }
                    }
                } catch (t: Throwable) {
                    withContext(NonCancellable) {
                        runCatching { bridge?.close() }
                        val process = spawned
                        process?.close()
                        if (process == null || process.awaitClosed(CLOSE_AWAIT_MS)) {
                            releaseLaunchFiles(launch, bridge, profileMount, emptyWorkspace, promptFile, promptHostFile)
                        } else {
                            synchronized(connections) {
                                entry?.failed = true
                                entry?.retiring = true
                            }
                            scope.launch {
                                process.awaitExit()
                                releaseLaunchFiles(launch, bridge, profileMount, emptyWorkspace, promptFile, promptHostFile)
                                synchronized(connections) { if (entry != null) connections.remove(entry) }
                                changes.update { it + 1 }
                            }
                        }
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
                isBuiltInAgy = launch.agent.id == CliAgent.AGY,
            )
            env.keys.firstNotNullOfOrNull { agent.apiKeyAuth[it] }
                ?.takeIf { method -> started.session.agent.authMethods.any { it.id == method } }
                ?.let { started.session.authenticate(it) }
            if (catalogStore != null && launch.mountConversationFolders && entry?.purpose == Purpose.CHAT) {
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
        val next = buildMap {
            for (entry in connections) {
                if (entry.purpose != Purpose.CHAT || !entry.registered || entry.finishing || entry.retiring) continue
                val live = entry.live ?: continue
                put(entry.chat, CliProcessState(entry.chat, entry.launch.agent.id, live.session.agent, live.runtime, live.busy))
            }
        }
        processes.value = next
        _state.value = _state.value?.let { next[it.conversationId] } ?: next.values.firstOrNull()
    }

    companion object {
        private const val TAG = "AcpSessionManager"
        private const val RESULTS_DIR = "/run/rikkihub/results"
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

package me.rerere.rikkihub.data.board

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.service.WorkCoordinator
import me.rerere.rikkihub.data.freehand.FreehandBashExecutor
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.rikkihub.AppScope
import me.rerere.ai.ui.ModelSnapshot
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.cli.AcpOpenResult
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.AcpPermissionOutcome
import me.rerere.rikkihub.data.cli.AcpPermissionRequest
import me.rerere.rikkihub.data.cli.AcpPromptResult
import me.rerere.rikkihub.data.cli.AcpSession
import me.rerere.rikkihub.data.cli.AcpSessionManager
import me.rerere.rikkihub.data.cli.ActiveTurnContext
import me.rerere.rikkihub.data.cli.AgyGuardEvalContext
import me.rerere.rikkihub.data.cli.AgyGuardEvaluator
import me.rerere.rikkihub.data.cli.AgyProfileStore
import me.rerere.rikkihub.data.cli.AgyReconstruction
import me.rerere.rikkihub.data.cli.AgyTurnRecord
import me.rerere.rikkihub.data.cli.AgyPromptSource
import me.rerere.rikkihub.data.cli.BridgeTool
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliHistory
import me.rerere.rikkihub.data.cli.CliInput
import me.rerere.rikkihub.data.cli.CliLaunch
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.cli.arr
import me.rerere.rikkihub.data.cli.obj
import me.rerere.rikkihub.data.cli.str
import me.rerere.rikkihub.data.db.dao.BoardStewardDAO
import me.rerere.rikkihub.service.applyCliChoices
import me.rerere.rikkihub.service.ContextRun
import me.rerere.rikkihub.service.cliTextBlock
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceSafeDelete
import java.io.File
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.uuid.Uuid

/**
 * The board process: one `agy` process, apart from the chats' own, that runs every conversation's
 * `agy` steward and board worker sessions. It uses a neutral agent without MCP servers, so each session sees only the
 * bridge route it was opened with, and its own long-lived profile under `board-agy/profile`, with login and settings
 * copied from the chat's `agy` before each start. Compatible leases use independent ACP channels.
 */
class BoardAgyHost internal constructor(
    private val root: File,
    private val stewards: BoardStewardDAO,
    private val scope: CoroutineScope,
    private val protectedSessions: suspend () -> Set<String> = { emptySet() },
    private val scratch: File = root,
    private val start: suspend (Target, File) -> Process,
) {
    constructor(
        context: Context, manager: AcpSessionManager, stewards: BoardStewardDAO, appScope: AppScope,
        work: me.rerere.rikkihub.data.db.dao.WorkDAO,
    ) : this(
        root = File(context.filesDir, DIR),
        scratch = context.cacheDir,
        stewards = stewards,
        scope = appScope,
        protectedSessions = {
            work.active().flatMap { task -> work.attempts(task.id).mapNotNull { it.sessionId } }.toSet()
        },
        start = { target, profile -> ManagedProcess(manager, manager.startSide(target.launch(profile, File(context.filesDir, "$DIR/$WORKSPACE_DIR")))) },
    ) {
        context.applicationContext.registerComponentCallbacks(object : ComponentCallbacks2 {
            override fun onTrimMemory(level: Int) {
                @Suppress("DEPRECATION")
                if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
                    scope.launch { retireIfIdle() }
                }
            }

            override fun onConfigurationChanged(newConfig: Configuration) = Unit

            @Deprecated("Deprecated in Java")
            override fun onLowMemory() {
                scope.launch { retireIfIdle() }
            }
        })
    }

    /** Where the chat's `agy` runs: the board process starts on the same host with the same agent and model choices. */
    data class Target(
        val workspaceId: String,
        /** The host's runtime generation; a new one means a new rootfs, so the process starts again. */
        val generation: String?,
        val agent: CliAgent,
        val cli: ConversationCliSession,
        val localBinding: String? = null,
    ) {
        /** Identifies the host a saved session was opened on: a session is resumed only on the same one. */
        val hostKey: String get() = "$workspaceId#${generation.orEmpty()}"

        internal fun binding(owner: String, sessionId: String): String =
            CliPrompts.hash(JsonInstant.encodeToString(listOf(localBinding, hostKey, agent.id, owner, sessionId)))

        internal fun sameRuntime(other: Target) = hostKey == other.hostKey && localBinding == other.localBinding && agent == other.agent

        internal fun launch(profile: File, workspace: File) = CliLaunch(
            conversationId = PROCESS_ID,
            agent = agent,
            workspaceId = workspaceId,
            filesScope = null,
            cwd = WorkspaceManager.ROOTFS_WORKSPACE_DIR,
            promptFileText = null,
            agyProfileMountSource = profile,
            agyAgentName = AGENT_NAME,
            useLocalBridge = true,
            usesSharedWorkspace = true,
            exposedTargetsOverride = emptySet(),
            mountConversationFolders = false,
            explicitWorkspaceDir = workspace,
            setupScript = SETUP_SCRIPT,
        )
    }

    /** A running board process. */
    interface Process {
        val session: AcpSession
        val bridge: AcpLocalBridge
        val isAlive: Boolean

        /** Runs [block] as work on the host, so workspace changes wait for it or cancel it. */
        suspend fun <T> operation(block: suspend () -> T): T
        suspend fun close()
    }

    private class ManagedProcess(private val manager: AcpSessionManager, private val live: AcpSessionManager.Live) : Process {
        override val session get() = live.session
        override val bridge get() = checkNotNull(live.bridge)
        override val isAlive get() = manager.isSideAlive(live)
        override suspend fun <T> operation(block: suspend () -> T): T = manager.withSideOperation(live, block)
        override suspend fun close() = manager.retireSide(live)
    }

    /** What a steward keeps of its `agy` session between turns and processes (`board_steward.cli_session`). */
    @Serializable
    data class SavedSession(
        val acpSessionId: String,
        val promptHash: String,
        val serverName: String,
        val hostKey: String,
        val access: String? = null,
        val binding: String? = null,
        val lastPromptTokens: Long? = null,
        val lastPromptModel: String? = null,
        val lastProtection: String? = null,
    )

    internal class Running(val process: Process, val target: Target) {
        val stewards = java.util.concurrent.ConcurrentHashMap<String, Session>()
        var users = 0
        var drained = CompletableDeferred<Unit>()
        @Volatile var draining = false
    }

    private class Held(val host: BoardAgyHost, val lease: Lease) : AbstractCoroutineContextElement(Held) {
        suspend fun dropSteward(conversationId: String) = lease.dropSteward(conversationId)
        companion object Key : CoroutineContext.Key<Held>
    }

    private val leases = Mutex()
    private var running: Running? = null
    private var idle: Job? = null
    @Volatile private var background = false

    /** Only take the process lock to borrow or retire it. Never keep it over model IO. */
    suspend fun <T> lease(target: Target, block: suspend (Lease) -> T): T {
        currentCoroutineContext()[Held]?.takeIf { it.host === this }?.let {
            check(it.lease.target.sameRuntime(target)) { "协作运行环境已改变，请重新发起任务。" }
            return block(it.lease)
        }
        while (true) {
            var wait: CompletableDeferred<Unit>? = null
            val current = leases.withLock {
                val previous = running
                if (previous != null && previous.users > 0) {
                    if (previous.draining || !previous.process.isAlive || !previous.target.sameRuntime(target)) {
                        wait = previous.drained
                        null
                    } else previous.also { it.users++ }
                } else {
                    idle?.cancel()
                    ensure(target).also {
                        if (it.users++ == 0) it.drained = CompletableDeferred()
                    }
                }
            }
            if (current == null) {
                val drained = checkNotNull(wait)
                val work = currentCoroutineContext()[WorkRun]
                val slot = work?.slot ?: currentCoroutineContext()[WorkCoordinator.Slot]
                if (slot == null) drained.await() else slot.awaitDecision("connection") { drained.await() }
                work?.checkRequest()
                continue
            }
            try {
                val lease = Lease(current, target)
                return withContext(Held(this, lease)) { current.process.operation { block(lease) } }
            } finally {
                withContext(NonCancellable) {
                    leases.withLock {
                        if (--current.users == 0) {
                            if (current.draining) retire() else scheduleIdle()
                            current.drained.complete(Unit)
                        }
                    }
                }
            }
        }
    }

    /** One throwaway channel, with no history mounts and only the explicitly supplied bridge tools. */
    internal suspend fun isolatedTurn(
        target: Target,
        serverName: String,
        system: String,
        blocks: List<JsonObject>,
        tools: Map<String, BridgeTool>,
        limitError: String,
        optionsError: String,
        beforePrompt: (String) -> Unit = {},
        onPermission: () -> Unit = {},
        onUpdate: (JsonObject) -> Unit,
    ): Pair<AcpPromptResult, ModelSnapshot> {
        return lease(target) { lease ->
            val session = lease.open(null, serverName, system, tools) { emptyList() }
            try {
                check(applyCliChoices(session.channel, target.cli.reset()).isEmpty()) { optionsError }
                val runtime = session.channel.runtime.value
                val modelId = runtime.effectiveModelId ?: target.cli.modelId ?: target.agent.id
                beforePrompt(modelId)
                val result = session.prompt(blocks, directCommand = null, limitError = limitError, onPermission = onPermission, onUpdate = onUpdate)
                val finalRuntime = session.channel.runtime.value
                val finalId = finalRuntime.effectiveModelId ?: modelId
                result to ModelSnapshot(finalId, finalRuntime.currentModelName ?: finalRuntime.currentModeName ?: target.agent.name)
            } finally {
                withContext(NonCancellable) { withTimeoutOrNull(5_000L) { session.close() } }
            }
        }
    }

    /** Evicts and closes any kept steward channel for [conversationId] (e.g. after API turns, compression, or clear). */
    suspend fun dropSteward(conversationId: String) {
        val held = currentCoroutineContext()[Held]?.takeIf { it.host === this }
        if (held != null) {
            held.dropSteward(conversationId)
            return
        }
        leases.withLock {
            running?.stewards?.remove(conversationId)?.close()
        }
    }

    /** Foreground and background use the chats' idle times. */
    fun onAppBackgroundChanged(inBackground: Boolean) {
        background = inBackground
        scope.launch { leases.withLock { if (running?.users == 0) scheduleIdle() } }
    }

    private fun scheduleIdle() {
        idle?.cancel()
        if (running == null) return
        val wait = if (background) AcpSessionManager.BACKGROUND_IDLE_TIMEOUT_MS else AcpSessionManager.IDLE_TIMEOUT_MS
        idle = scope.launch {
            delay(wait)
            retireIfIdle()
        }
    }

    private suspend fun retireIfIdle() {
        if (!leases.tryLock()) return
        try {
            if (running?.users == 0) retire()
        } finally {
            leases.unlock()
        }
    }

    private suspend fun retire() {
        val current = running ?: return
        running = null
        withContext(NonCancellable) { runCatching { current.process.close() }.onFailure { Log.w(TAG, "closing the board process failed", it) } }
    }

    private suspend fun ensure(target: Target): Running {
        running?.takeIf { !it.draining && it.process.isAlive && it.target.sameRuntime(target) }
            ?.let { return it }
        retire()
        val profile = withContext(Dispatchers.IO) {
            prepare()
            val records = stewards.getStewards()
            val saved = records.mapNotNull { it.cliSession.takeIf(String::isNotBlank) }
            val referenced = saved.mapNotNull { decodeSaved(it)?.acpSessionId }
            // An undecodable record could be from a newer version and still own a live history.
            if (referenced.size == saved.size) {
                sweep(profileDir, referenced.toSet() + protectedSessions(), records.map { it.conversationId }.toSet())
            }
            profileDir.canonicalFile
        }
        val process = start(target, profile)
        // Hooks of a session that is not (yet) bound to a route are judged as refusing everything.
        process.bridge.updateTurnContext(ActiveTurnContext(guardContext = isolatedGuard(target, "", emptySet(), emptyList())))
        return Running(process, target).also { running = it }
    }

    private val profileDir get() = File(root, PROFILE_DIR)

    /** The board profile: the neutral agent, the guard hook, and its own agy data folder (never a link to the chat's). */
    private fun prepare() {
        // Left by the old one-shot board agent (one copied profile per conversation) and its predecessor.
        root.listFiles()?.filter { it.name != PROFILE_DIR && it.name != WORKSPACE_DIR }?.forEach { WorkspaceSafeDelete.deleteTreeNoFollow(it) }
        File(root.parentFile, "board-clones").takeIf { it.exists() }?.let { WorkspaceSafeDelete.deleteTreeNoFollow(it) }
        val dir = profileDir.apply { mkdirs() }
        File(dir, DATA_DIR).let { data ->
            if (java.nio.file.Files.isSymbolicLink(data.toPath())) java.nio.file.Files.delete(data.toPath())
            data.mkdirs()
        }
        File(dir, HISTORY_DIR).mkdirs()
        AgyProfileStore.writeConfig(
            dir = dir,
            agentFiles = mapOf("$AGENT_NAME.md" to AGENT_MARKDOWN),
            skillsJson = AgyProfileStore.renderExcludeJson(emptyList()),
            pluginsJson = AgyProfileStore.renderExcludeJson(emptyList()),
        )
    }

    /** Where a conversation's steward history is written for a new `agy` session to read. */
    fun historyFile(conversationId: String) = File(profileDir, "$HISTORY_DIR/$conversationId.md")

    /** One lease of the board process. */
    inner class Lease internal constructor(private val current: Running, val target: Target) {
        suspend fun keptSteward(conversationId: String, saved: SavedSession?): Session? {
            val kept = current.stewards[conversationId] ?: return null
            if (saved != null && kept.opened.sessionId == saved.acpSessionId &&
                kept.promptHash == saved.promptHash && kept.channel.isOpen
            ) return kept
            current.stewards.remove(conversationId)
            kept.close()
            return null
        }

        fun keepSteward(conversationId: String, session: Session) {
            current.stewards[conversationId] = session
        }

        suspend fun dropSteward(conversationId: String) {
            current.stewards.remove(conversationId)?.close()
        }

        /**
         * Opens a session with its own bridge route named [serverName] (unique in the process) serving [tools],
         * [system] appended to its system prompt. [saved] is resumed with the same prompt when it can be; otherwise a new
         * session is created. [readable] lists the paths its read tool may open.
         */
        suspend fun open(
            saved: String?,
            serverName: String,
            system: String,
            tools: Map<String, BridgeTool>,
            readable: (sessionId: String) -> List<String>,
        ): Session {
            val bridge = current.process.bridge
            val record = AgyTurnRecord(currentCoroutineContext()[ContextRun])
            val route = bridge.openRoute(serverName, ActiveTurnContext(
                tools, isolatedGuard(target, serverName, tools.keys, emptyList()), onMcpResponse = record.onMcpResponse,
                allowExecution = false,
            ))
            val meta = buildJsonObject { putJsonObject("antigravity") { putJsonObject("systemPrompt") { put("append", fullSystem(system, serverName, tools)) } } }
            val opened = try {
                val transport = current.process.session
                val host = current
                transport.onAbandonedChannel = { host.draining = true }
                transport.open(saved, WorkspaceManager.ROOTFS_WORKSPACE_DIR, meta, JsonArray(if (tools.isEmpty()) emptyList() else listOf(route.toAcpMcpServerJson())), reopenMeta = meta)
            } catch (t: Throwable) {
                route.close()
                throw t
            }
            val session = Session(opened.channel, opened.result, route, serverName, promptHash(system, serverName, tools),
                readable(opened.result.sessionId), target, File(profileDir, DATA_DIR), root, scratch)
            session.bind(tools)
            bridge.bindHooks(opened.result.sessionId, route)
            return session
        }
    }

    /** A session of the board process and its bridge route. */
    class Session internal constructor(
        val channel: AcpSession.Channel,
        val opened: AcpOpenResult,
        private val route: AcpLocalBridge.Route,
        val serverName: String,
        val promptHash: String,
        private val readable: List<String>,
        private val target: Target,
        private val dataDir: File,
        private val root: File,
        private val scratch: File,
    ) {
        private var firstPrompt = opened is AcpOpenResult.Created

        /** Serves [tools] from now on (a steward session gets each turn's tools). */
        fun bind(
            tools: Map<String, BridgeTool>,
            onPreToolUse: ((String, JsonObject) -> Unit)? = null,
            nativeCall: ((String, JsonObject) -> me.rerere.ai.core.ToolExecutionContext?)? = null,
        ) {
            route.context = ActiveTurnContext(
                tools, isolatedGuard(target, serverName, tools.keys, readable),
                onPreToolUse = onPreToolUse, nativeCall = nativeCall,
                allowExecution = false,
            )
        }

        internal suspend fun deliveryBlock(work: WorkRun, context: String? = null, history: String? = null): JsonObject =
            work.project(
                target.agent, checkNotNull(dataDir.parentFile), context = history,
                systemPrompt = channel.systemAppend.orEmpty(), requiredContext = context,
            )

        /** Sends [text] as one prompt; permission requests are answered by the session's guard rules, never by the user. */
        suspend fun prompt(text: String, limitError: String, onUpdate: (JsonObject) -> Unit): AcpPromptResult =
            prompt(listOf(cliTextBlock(text)), directCommand = null, limitError = limitError, onUpdate = onUpdate)

        internal suspend fun prompt(
            blocks: List<JsonObject>,
            directCommand: String?,
            limitError: String,
            onPermission: () -> Unit = {},
            onCancel: () -> Unit = {},
            onUpdate: (JsonObject) -> Unit,
        ): AcpPromptResult = try {
            val run = currentCoroutineContext()[ContextRun]?.takeIf { it.source == "agy" }
            val record = AgyTurnRecord(run)
            if (run != null) {
                run.add("prompt", "AGY · $AGENT_NAME", AGENT_MARKDOWN, "agent")
                channel.systemAppend?.let { run.add("prompt", "AGY · 会话系统提示与工具速查表", it, "systemPrompt.append") }
            }
            // An idle, kept route must not leave a SupervisorJob attached to the completed prompt.
            val work = currentCoroutineContext()[WorkRun]
            val wire = if (directCommand != null) blocks else CliInput.neutralizeAgyContext(blocks)
            route.context = route.context.copy(
                guardContext = route.context.guardContext?.copy(readablePaths = readable + work?.documentPaths.orEmpty()),
                owner = currentCoroutineContext()[Job],
                sessionId = { channel.sessionId },
                allowExecution = true,
                approvalCurrent = work?.let { it::approvalCurrent },
                onMcpResponse = record.onMcpResponse,
                recordContext = (run ?: kotlin.coroutines.EmptyCoroutineContext) +
                    (work ?: kotlin.coroutines.EmptyCoroutineContext) +
                    (currentCoroutineContext()[FreehandBashExecutor] ?: kotlin.coroutines.EmptyCoroutineContext),
            )
            record.withTranscript(dataDir, channel, profile = {
                AgyReconstruction.Profile(
                    agentBody = AGENT_MARKDOWN.substringAfter("\n---\n"),
                    builtinTools = listOf("read_file"),
                    toolNames = route.context.exposedTools.keys.toList(),
                    board = true,
                )
            }) {
                val source = AgyPromptSource(
                    root, dataDir, scratch, fresh = firstPrompt, cursor = null,
                    conversationId = run?.conversationId ?: work?.task?.conversationId?.let(Uuid::parseOrNull),
                )
                firstPrompt = false
                withContext(source) {
                    channel.prompt(wire, onUpdate, onCancel) {
                        onPermission()
                        answer(it)
                    }.let { route.turn.finish(it) }
                }
            }
        } finally {
            withContext(kotlinx.coroutines.NonCancellable) { route.endTurn() }
        }

        private fun answer(request: AcpPermissionRequest): AcpPermissionOutcome {
            val allow = request.options.firstOrNull { it.kind == "allow_once" } ?: request.options.firstOrNull { it.kind.startsWith("allow") }
            val reject = request.options.firstOrNull { it.kind == "reject_once" } ?: request.options.firstOrNull { it.kind.startsWith("reject") }
            val allowed = isOwnToolCall(request.toolCall) ||
                route.context.guardContext?.readablePaths.orEmpty().any { CliHistory.isReadInside(request.toolCall, it) }
            val option = if (allowed) allow else reject
            return option?.let { AcpPermissionOutcome.Selected(it.optionId) } ?: AcpPermissionOutcome.Cancelled
        }

        private fun isOwnToolCall(toolCall: JsonObject): Boolean {
            val input = toolCall["rawInput"] as? JsonObject ?: return false
            fun arg(vararg keys: String) = keys.firstNotNullOfOrNull { (input[it] as? JsonPrimitive)?.contentOrNull }?.trim()
            return arg("ServerName", "serverName", "server_name") == serverName &&
                arg("ToolName", "toolName", "tool_name") in route.context.exposedTools.keys
        }

        /** Stops serving the route (later calls get refused) and closes the session. */
        suspend fun close() {
            route.close()
            runCatching { channel.close() }
        }
    }

    companion object {
        private const val TAG = "BoardAgyHost"
        const val DIR = "board-agy"
        private const val PROFILE_DIR = "profile"
        private const val WORKSPACE_DIR = "ws"
        private const val DATA_DIR = "antigravity-cli"
        private const val HISTORY_DIR = "rkboard/history"
        const val AGENT_NAME = "rikkihub-board-host"

        /** The board process's launch id: it never becomes a conversation's live process. */
        private val PROCESS_ID = Uuid.parse("6b6f6172-642d-7072-6f63-657373000001")

        /** Where the board profile is mounted in the guest. */
        private const val GUEST_DIR = AgyProfileStore.GUEST_DIR

        private const val GUEST_HISTORY_DIR = "$GUEST_DIR/$HISTORY_DIR"

        fun historyGuestPath(conversationId: String) = "$GUEST_HISTORY_DIR/$conversationId.md"

        internal fun isHistoryRead(tool: UIMessagePart.Tool): Boolean {
            val acp = tool.metadata?.obj(AcpParts.META_KEY) ?: return false
            if (tool.toolName != "acp_read_file" && acp.str("kind") != "read") return false
            fun historyPath(path: String) = path.startsWith('/') &&
                File(path.trim().replace('\\', '/')).normalize().parent == GUEST_HISTORY_DIR
            val path = (tool.inputAsJson() as? JsonObject)?.let(AgyGuardEvaluator::argPath)
            return path?.let(::historyPath) == true ||
                acp.arr("locations").any { (it as? JsonObject)?.str("path")?.let(::historyPath) == true }
        }

        fun brainGuestPath(sessionId: String) = "$GUEST_DIR/$DATA_DIR/brain/$sessionId"

        private val AGENT_MARKDOWN = """
            ---
            name: $AGENT_NAME
            description: RikkiHub board process.
            mainAgent: true
            subagent: false
            model: inherit
            tools:
              - read_file
            mcpServers: []
            ---
            这是 RikkiHub 的后台协作进程，各会话的职责见附加提示词。
        """.trimIndent() + "\n"

        /**
         * Copies the chat's `agy` login and settings into the board profile's data folder before each start, and drops
         * what the chat no longer has (signed out, another account). Sessions, their files and logs stay. `rm` and `cp -a`
         * do not follow links.
         */
        private val SETUP_SCRIPT = """
            src='${AgyProfileStore.CONTAINER_ANTIGRAVITY_CLI_DIR}'; dst='$GUEST_DIR/$DATA_DIR'
            mkdir -p "${'$'}dst/conversations" "${'$'}dst/brain" "${'$'}dst/annotations" || exit 1
            for e in "${'$'}dst"/*; do case "${'$'}{e##*/}" in conversations|brain|annotations|log|crashes) ;; *) rm -rf "${'$'}e" ;; esac; done
            for e in "${'$'}src"/*; do [ -e "${'$'}e" ] || [ -L "${'$'}e" ] || continue; case "${'$'}{e##*/}" in conversations|brain|annotations|log|crashes) ;; *) cp -a "${'$'}e" "${'$'}dst/" ;; esac; done
        """.trimIndent()

        /** The guard of a board process session: no built-in tool but reading [readable], only its own MCP server. */
        private fun isolatedGuard(target: Target, serverName: String, tools: Set<String>, readable: List<String>) = AgyGuardEvalContext(
            workspaceId = target.workspaceId,
            hostFilesDir = null,
            cwd = WorkspaceManager.ROOTFS_WORKSPACE_DIR,
            usesSharedWorkspace = true,
            mcpServerName = serverName,
            allowedMcpToolNames = tools,
            readablePaths = readable,
        )

        private fun fullSystem(system: String, serverName: String, tools: Map<String, BridgeTool>): String {
            val cheatSheet = AcpLocalBridge.buildToolCheatSheet(tools, serverName, managed = true)
            return if (cheatSheet.isBlank()) system else "$system\n\n$cheatSheet"
        }

        /** Hash of what a session is opened with, as sent: the appended system prompt (with the tool sheet) and the tool definitions. */
        fun promptHash(system: String, serverName: String, tools: Map<String, BridgeTool>): String =
            AcpLocalBridge.catalogueHash(fullSystem(system, serverName, tools), tools)

        fun decodeSaved(json: String): SavedSession? =
            json.takeIf { it.isNotBlank() }?.let { runCatching { JsonInstant.decodeFromString(SavedSession.serializer(), it) }.getOrNull() }

        /**
         * Removes `agy` sessions no steward refers to (workers' and replaced stewards' sessions) and history files of
         * conversations without a steward. Only entries named like session ids are touched.
         */
        internal fun sweep(profile: File, referencedSessions: Set<String>, conversations: Set<String>) {
            listOf("conversations", "brain", "annotations").forEach { name ->
                File(profile, "$DATA_DIR/$name").listFiles()?.forEach { entry ->
                    val id = entry.name.substringBefore('.')
                    if (id !in referencedSessions && runCatching { Uuid.parse(id) }.isSuccess) WorkspaceSafeDelete.deleteTreeNoFollow(entry)
                }
            }
            File(profile, HISTORY_DIR).listFiles()?.forEach { file ->
                if (file.name.removeSuffix(".md") !in conversations) WorkspaceSafeDelete.deleteTreeNoFollow(file)
            }
        }
    }
}

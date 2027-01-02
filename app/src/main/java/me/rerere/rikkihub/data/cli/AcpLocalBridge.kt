package me.rerere.rikkihub.data.cli

import android.os.FileObserver
import android.system.Os
import android.system.OsConstants
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.readAvailable
import me.rerere.rikkihub.service.ToolOutputFile
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.data.board.WorkStage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolExecutionContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.mcp.MCP_FAILURE
import me.rerere.rikkihub.data.ai.mcp.MCP_STRUCTURE
import me.rerere.rikkihub.data.ai.mcp.McpManager
import me.rerere.rikkihub.data.ai.mcp.McpTool
import me.rerere.rikkihub.data.ai.mcp.mcpRecipient
import me.rerere.rikkihub.data.ai.tools.BuiltinToolCatalog
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.WorkspaceSafeDelete
import kotlinx.serialization.json.intOrNull
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.uuid.Uuid

/** One tool exposed through [AcpLocalBridge] `/mcp` under strict namespace isolation. */
sealed interface BridgeTool {
    val description: String?
    val inputSchema: InputSchema?
    val needsApproval: Boolean
    val execute: suspend (JsonObject) -> List<UIMessagePart>

    /** RikkiHub-native tool exposed exclusively under `rk__<rawName>`. */
    data class Native(
        val rawName: String,
        override val description: String?,
        override val inputSchema: InputSchema?,
        override val needsApproval: Boolean,
        override val execute: suspend (JsonObject) -> List<UIMessagePart>,
    ) : BridgeTool

    /** External user-configured MCP tool exposed exclusively under `ext__<server>__<tool>`. */
    data class ExternalMcp(
        val serverId: Uuid,
        val serverName: String,
        val tool: McpTool,
        override val needsApproval: Boolean = true,
        val authorization: String = "",
        val isCurrent: () -> Boolean = { true },
        val recipient: String = serverName,
        override val execute: suspend (JsonObject) -> List<UIMessagePart>,
    ) : BridgeTool {
        internal val owner get() = "$serverId/${tool.name}"
        override val description: String? get() = tool.description
        override val inputSchema: InputSchema? get() = tool.inputSchema
    }
}

/**
 * Immutable per-turn routing snapshot installed atomically into [AcpLocalBridge] before each turn
 * and cleared back to idle in `finally`.
 */
data class ActiveTurnContext(
    /** Exposed tool name -> authoritative registration (strictly partitioned `rk__*` vs `ext__*`). */
    val exposedTools: Map<String, BridgeTool> = emptyMap(),
    /** Guard evaluation context used by `POST /hook`. */
    val guardContext: AgyGuardEvalContext? = null,
    val messageId: String? = null,
    val owner: Job? = null,
    val onPreToolUse: ((String, JsonObject) -> Unit)? = null,
    val nativeCall: ((String, JsonObject) -> ToolExecutionContext?)? = null,
    val onMcpResponse: ((String, JsonObject, JsonObject) -> Unit)? = null,
    val sessionId: (() -> String?)? = guardContext?.currentAcpSessionIdProvider,
    val recordContext: CoroutineContext = EmptyCoroutineContext,
    val allowExecution: Boolean = true,
    val beforeCommand: (suspend (String, JsonObject) -> Boolean)? = null,
    val afterCommand: ((String, JsonObject) -> Unit)? = null,
    val afterNativeWrite: (suspend (JsonObject) -> Unit)? = null,
    val admitExternal: (suspend (String, String, JsonObject) -> Boolean)? = null,
    val approvalCurrent: (suspend () -> Boolean)? = null,
    val nativeNeedsApproval: ((String) -> Boolean)? = null,
    val onNativeTool: (suspend (AgyGuardEvalContext, JsonObject) -> Unit)? = null,
    val readbackHint: (suspend (Int) -> String?)? = null,
    val readableResult: (suspend (String) -> Boolean)? = null,
    val afterNativeTool: ((JsonObject) -> Unit)? = null,
    val settleNativeWrites: (suspend () -> Unit)? = null,
) {
    internal fun idle() = ActiveTurnContext(allowExecution = false, guardContext = guardContext?.let { guard ->
        // A Map.keys view would retain the tools, their callbacks and the turn's full history.
        guard.copy(turnKey = null, allowedMcpToolNames = guard.allowedMcpToolNames.toSet())
    })
}

/**
 * Process-scoped loopback HTTP bridge serving:
 * - `POST /mcp` (MCP JSON-RPC for RikkiHub native tools + external MCP servers) with the process's own turn context
 * - `POST /mcp/<route>` the same for one session of a process that runs several ([openRoute]), each with its own
 *   token, server name and turn context
 * - `POST /hook` (deterministic `PreToolUse` / `SessionStart` guard callback from `guard.sh`), judged with the guard
 *   context of the route bound to the payload's `conversationId` ([bindHooks]) or the active main session
 *
 * Security invariants:
 * - Binds strictly to `127.0.0.1` on an ephemeral OS-assigned port (`0`).
 * - Physical token separation: `mcpToken` lives ONLY in memory (passed to ACP via JSON-RPC headers, never written to disk);
 *   `hookToken` is written to `runtime.env` (0600) and is ONLY accepted on `/hook` (`401` on `/mcp`).
 * - Constant-time token comparison (`MessageDigest.isEqual`) and bounded request body limits (`/hook` 2 MiB, `/mcp` 4 MiB).
 */
class AcpLocalBridge(
    initialContext: ActiveTurnContext = ActiveTurnContext(),
) : Closeable {
    private val mcpToken: String = generateToken()
    private val mcpTokenBytes: ByteArray = mcpToken.toByteArray(Charsets.UTF_8)

    val hookToken: String = generateToken()
    private val hookTokenBytes: ByteArray = hookToken.toByteArray(Charsets.UTF_8)
    @Volatile private var providerChecked = false
    internal val providerVerified get() = providerChecked && boundPort > 0

    internal class NativeCall(
        val session: String,
        val name: String,
        val args: JsonObject,
        val step: JsonElement?,
        val requiresPermission: Boolean,
    ) {
        enum class State { RECEIVED, PUBLISHED, CLAIMED, PAUSED, APPROVED, FINISHED }
        var state = State.RECEIVED
        val fileReceipt = if (name == "write_file" || name == "edit_file") CompletableDeferred<Unit>() else null

        fun finish() {
            state = State.FINISHED
            fileReceipt?.complete(Unit)
        }
    }

    internal class LinkedCall(val name: String, val args: JsonObject) {
        var published = false
    }

    // Capture this before reading the request body. A slow POST must never pick up
    // another turn's tools, history or permissions after a session is reused.
    internal class Turn(val context: ActiveTurnContext) {
        val epoch = sequence.incrementAndGet()
        val job = SupervisorJob(context.owner)
        val scope = CoroutineScope(Dispatchers.IO + job)
        val calls = ConcurrentHashMap<JsonElement, Job>()
        @Volatile var intentions: AntigravityCliHandoff? = null
        @Volatile var prompt: FreehandPrompt? = null
        @Volatile var earlyStart: String? = null
        val handoff = AgyHandoff()
        val issued = ConcurrentHashMap<String, LinkedCall>()
        val claimed = ConcurrentHashMap.newKeySet<String>()
        val hookCallIds = ConcurrentHashMap.newKeySet<String>()
        val nativeCalls = ConcurrentHashMap<String, NativeCall>()
        val exchangeKey = generateToken()
        val requests = ConcurrentHashMap.newKeySet<String>()

        fun position(session: String?, invocation: String): String = CliPrompts.hash(buildJsonArray {
            add(JsonPrimitive(session))
            add(JsonPrimitive(context.messageId ?: "turn:$epoch"))
            add(JsonPrimitive(invocation))
        }.toString())

        suspend fun finish(result: AcpPromptResult): AcpPromptResult =
            handoff.finish(result, calls.isEmpty() && job.isActive)
    }

    internal class McpCall(
        val execution: ToolExecutionContext,
        val operationId: String,
        val handoff: AgyHandoff,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<McpCall>
    }

    @Volatile
    private var activeTurn = Turn(initialContext)
    private val activeContext get() = activeTurn.context
    internal suspend fun finishPrompt(result: AcpPromptResult): AcpPromptResult {
        val turn = activeTurn
        val expected = currentCoroutineContext()[FreehandPrompt]
        if (expected != null) check(turn.prompt === expected) { FREEHAND_CHECK_FAILED }
        val endOk = result.agyEnd == null || result.agyEnd.kind == AcpPromptResult.AgyEnd.Kind.COMPLETE
        if (result.stopReason == "end_turn" && endOk) {
            turn.prompt?.confirm(result.takeIf { turn.job.isActive && turn.calls.isEmpty() && turn.issued.isEmpty() })
        } else turn.prompt?.revoke()
        val finished = turn.finish(result)
        // A rejected permission can end the prompt directly, without another inference or Stop hook.
        if (finished.hasExplicitStopReason && finished.stopReason == "end_turn" && endOk &&
            !finished.parked && !finished.handoffUncertain && turn === activeTurn && turn.job.isActive &&
            turn.calls.isEmpty() && turn.issued.isEmpty() && turn.nativeCalls.values.any { call ->
                synchronized(call) { call.state == NativeCall.State.PAUSED }
            } && turn.context.recordContext[WorkRun]?.pauseAfterApproval() == true
        ) return finished.copy(parked = true)
        return finished
    }

    private val routes = java.util.concurrent.ConcurrentHashMap<String, Route>()
    private val hookRoutes = java.util.concurrent.ConcurrentHashMap<String, Route>()
    private val routedSessions = ConcurrentHashMap.newKeySet<String>()
    private val startedSessions = ConcurrentHashMap.newKeySet<String>()

    internal fun claimNative(request: AcpPermissionRequest, owner: Job): Boolean {
        val turn = activeTurn
        val context = turn.context
        if (owner !== context.owner || !owner.isActive || !turn.job.isActive || !context.allowExecution) return false
        val call = request.toolCall
        val name = call.str("name") ?: call.str("toolName")
        val raw = call.obj("rawInput")
        val args = call.obj("args")
        val pending = turn.nativeCalls[request.toolCallId]
        if (pending == null) {
            if (context.guardContext?.fileOnly != true) return name !in nativeEffects
            val issued = turn.issued[request.toolCallId] ?: return false
            if (name != "call_mcp_tool" || raw == null || raw != args ||
                raw.str("ServerName") != context.guardContext.mcpServerName || raw.str("ToolName") != issued.name
            ) return false
            val arguments = raw.obj("Arguments") ?: JsonObject(emptyMap())
            return synchronized(issued) {
                issued.published && (arguments.str(OPERATION) ?: request.toolCallId) == request.toolCallId &&
                    JsonObject(arguments - OPERATION) == issued.args
            }
        }
        return synchronized(pending) {
            if (pending.state != NativeCall.State.PUBLISHED || turn !== activeTurn ||
                context.sessionId?.invoke() != pending.session || name != pending.name ||
                (raw ?: args) != pending.args || args != null && args != pending.args ||
                call.str("toolCallId")?.let { it != request.toolCallId } == true ||
                context.guardContext?.fileOnly == true && (raw == null || args == null)
            ) return@synchronized false
            pending.state = NativeCall.State.CLAIMED
            true
        }
    }

    internal fun pauseNativeApproval(id: String, owner: Job) {
        val turn = activeTurn
        val call = turn.nativeCalls[id] ?: return
        synchronized(call) {
            if (turn === activeTurn && owner === turn.context.owner && call.session == turn.context.sessionId?.invoke() &&
                call.state == NativeCall.State.CLAIMED
            ) call.state = NativeCall.State.PAUSED
        }
    }

    internal fun approveNative(id: String, owner: Job, canVerifyWrite: Boolean): Boolean {
        val turn = activeTurn
        val pending = turn.nativeCalls[id] ?: return false
        return synchronized(pending) {
            if (pending.state != NativeCall.State.CLAIMED || !turn.job.isActive ||
                owner !== turn.context.owner || !owner.isActive || turn !== activeTurn ||
                pending.session != turn.context.sessionId?.invoke() ||
                turn.context.guardContext?.fileOnly == true && !canVerifyWrite
            ) return@synchronized false
            pending.state = NativeCall.State.APPROVED
            true
        }
    }

    /** A final ACP frame and PostToolUse can arrive in either order. Only one settles the approved write. */
    internal fun claimNativeFileCompletion(sessionId: String, update: JsonObject, owner: Job): Boolean {
        if (update.str("sessionUpdate") != "tool_call_update" || update.str("status") != "completed" ||
            "sessionId" in update && update.str("sessionId") != sessionId
        ) return false
        val id = update.str("toolCallId") ?: return false
        val turn = activeTurn
        val pending = turn.nativeCalls[id] ?: return false
        return synchronized(pending) {
            val context = turn.context
            if (turn !== activeTurn || owner !== context.owner || !context.allowExecution ||
                context.sessionId?.invoke() != sessionId || pending.session != sessionId ||
                pending.state != NativeCall.State.APPROVED || pending.name !in setOf("write_file", "edit_file") ||
                update.str("name") != pending.name || update.obj("rawInput") != pending.args || update.obj("args") != pending.args
            ) return@synchronized false
            pending.finish()
            turn.nativeCalls.remove(id, pending)
        }
    }

    internal fun guardStarted(sessionId: String): Boolean {
        val turn = activeTurn
        if (turn.context.sessionId?.invoke() != sessionId || turn.context.owner?.isActive != true) return false
        if (turn.earlyStart == sessionId) startedSessions.add(sessionId)
        return sessionId in startedSessions
    }

    internal suspend fun prepareFreehand(
        sessionId: String,
        restored: Boolean,
        current: suspend () -> Boolean,
        persistOrigin: suspend () -> Unit,
        needsOrigin: Boolean = !restored,
        probe: (suspend (JsonObject) -> Boolean)? = null,
    ): FreehandPrompt {
        val source = activeTurn
        val context = source.context
        val guard = checkNotNull(context.guardContext)
        val owner = checkNotNull(context.owner)
        check(guard.freehand && !context.allowExecution && source.job.isActive &&
            owner.isActive && context.sessionId?.invoke() == sessionId) { FREEHAND_CHECK_FAILED }
        val challenge = generateToken()
        val prompt = FreehandPrompt(sessionId, owner, checkNotNull(guard.turnKey), challenge, restored, current,
            persistOrigin, earlyStart = source.earlyStart == sessionId || sessionId in startedSessions,
            requireProbe = probe != null, needsOrigin = needsOrigin)
        source.prompt = prompt
        if (probe != null) {
            val ok = probe(buildJsonObject {
                put("hookEventName", "RikkiHubPreflight")
                put("conversationId", sessionId)
                put("nonce", challenge)
            })
            check(ok && prompt.probed()) { FREEHAND_CHECK_FAILED }
        }
        check(source === activeTurn && source.job.isActive && owner.isActive &&
            context.sessionId.invoke() == sessionId) { FREEHAND_CHECK_FAILED }
        return prompt
    }

    internal fun activateTurn(context: ActiveTurnContext, prompt: FreehandPrompt?) {
        if (prompt == null) return updateTurnContext(context)
        val previous = activeTurn
        val next = Turn(context)
        try {
            check(previous.prompt === prompt && previous.job.isActive && context.allowExecution &&
                context.owner === prompt.owner && context.guardContext?.turnKey == prompt.turnKey &&
                context.sessionId?.invoke() == prompt.sessionId) { FREEHAND_CHECK_FAILED }
            prompt.activate { activeTurn === next && next.job.isActive && context.sessionId.invoke() == prompt.sessionId }
            next.prompt = prompt
            activeTurn = next
            exchange?.bind(next)
        } catch (error: Throwable) {
            next.job.cancel()
            throw error
        }
        previous.job.cancel()
    }

    private class RevisedEndpoint(val sessionId: String) {
        val path = "revision-" + generateToken()
        val token = generateToken()
        val tokenBytes = token.toByteArray(Charsets.UTF_8)
        val listed = CompletableDeferred<JsonArray>()
    }

    @Volatile private var revisedEndpoint: RevisedEndpoint? = null

    /** Only a list returned on this opening's endpoint can validate the original session's tools. */
    internal suspend fun openRevisedMcp(
        session: AcpSession,
        id: String,
        cwd: String,
        meta: JsonObject?,
        expected: AgyRevisionStore.Replay,
        allowAdditional: Boolean = false,
    ): AcpOpened {
        val turn = activeTurn
        val tools = turn.context.exposedTools
        val guard = turn.context.guardContext
        fun ownsTurn() = turn === activeTurn && turn.job.isActive && turn.context.owner?.isActive == true &&
            turn.context.sessionId?.invoke() == id && !turn.context.allowExecution
        check(session.agent.mcpHttp &&
            (guard == null || guard.allowedMcpToolNames == tools.keys) &&
            tools.isNotEmpty() && ownsTurn() &&
            tools.values.all { it.current() } && session.channel(id) == null
        ) { "Antigravity 工具配置已变化，本轮未发送。" }
        val definitions = buildJsonArray { for ((name, tool) in tools) add(tool.definition(name)) }
        val endpoint = RevisedEndpoint(id)
        revisedEndpoint = endpoint
        try {
            val descriptor = mcpServerJson(SERVER_NAME, "$mcpEndpointUrl/${endpoint.path}", endpoint.token)
            return session.openRevised(id, cwd, JsonArray(listOf(descriptor)), meta, expected, allowAdditional) {
                val actual = withTimeoutOrNull(5_000L) { endpoint.listed.await() }
                check(actual == definitions && guard?.isProjectionCurrent?.invoke() != false &&
                    endpoint === revisedEndpoint && ownsTurn() &&
                    definitions == buildJsonArray {
                        for ((name, tool) in turn.context.exposedTools) if (tool.current()) add(tool.definition(name))
                    }
                ) { "Antigravity 未确认当前工具目录，本轮未发送。" }
            }
        } catch (error: Throwable) {
            if (endpoint === revisedEndpoint) revisedEndpoint = null
            throw error
        }
    }

    /** One session's own MCP endpoint and turn context in a process that runs several sessions. */
    inner class Route internal constructor(val serverName: String, context: ActiveTurnContext) {
        val id: String = generateToken().take(22)
        private val token: String = generateToken()
        internal val tokenBytes: ByteArray = token.toByteArray(Charsets.UTF_8)

        @Volatile
        internal var turn = Turn(context)
            private set
        var context: ActiveTurnContext
            get() = turn.context
            set(value) {
                val previous = turn
                turn = Turn(value)
                previous.job.cancel()
            }

        suspend fun endTurn() {
            val previous = turn
            context = previous.context.idle()
            withContext(NonCancellable) { previous.job.join() }
        }

        /** The ACP `mcpServers` entry for this session (carrying its memory-only token). */
        fun toAcpMcpServerJson(): JsonObject = mcpServerJson(serverName, "$mcpEndpointUrl/$id", token)

        /** Stops serving this route and its hooks; later calls with its token get 401. */
        fun close() {
            routes.remove(id, this)
            hookRoutes.values.removeIf { it === this }
            turn.job.cancel()
        }
    }

    fun openRoute(serverName: String, context: ActiveTurnContext = ActiveTurnContext()): Route =
        Route(serverName, context).also {
            routes[it.id] = it
            exchange?.bind(null)
        }

    /** Hooks of the agent session [acpSessionId] are judged with [route]'s guard context. */
    fun bindHooks(acpSessionId: String, route: Route) {
        routedSessions.add(acpSessionId)
        hookRoutes[acpSessionId] = route
    }

    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    @Volatile private var boundPort: Int = -1

    val port: Int
        get() = boundPort.also { check(it > 0) { "AcpLocalBridge is not started" } }

    val mcpEndpointUrl: String
        get() = "http://127.0.0.1:$port/mcp"

    val hookEndpointUrl: String
        get() = "http://127.0.0.1:$port/hook"

    fun updateTurnContext(context: ActiveTurnContext) {
        val previous = activeTurn
        previous.prompt?.revoke()
        activeTurn = Turn(context)
        exchange?.bind(activeTurn)
        previous.job.cancel()
    }

    /** Revoke tools and history together. The process can still receive guard hooks while idle. */
    fun clearActiveTurn() {
        updateTurnContext(activeContext.idle())
    }

    suspend fun clearActiveTurnAndJoin() {
        val previous = activeTurn
        clearActiveTurn()
        withContext(NonCancellable) {
            previous.job.join()
            if (previous.context.allowExecution) previous.context.settleNativeWrites?.invoke()
        }
    }

    /**
     * Authoritative approval check for `ChatService.askCliPermission`:
     * unknown or missing tools always fail closed (`true` = requires approval).
     */
    fun needsApproval(exposedName: String): Boolean =
        activeContext.exposedTools[exposedName]?.takeIf { it.current() }?.needsApproval ?: true

    fun exposedToolNames(): Set<String> = activeContext.exposedTools.keys

    /** Starts the loopback Ktor CIO server and resolves the bound ephemeral port. */
    suspend fun start(): AcpLocalBridge {
        if (server != null) return this
        val created = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            routing {
                post("/mcp") { handleMcpPost(call, mcpTokenBytes, SERVER_NAME, activeTurn) }
                post("/mcp/{route}") {
                    val path = call.parameters["route"]
                    val revision = revisedEndpoint?.takeIf { it.path == path }
                    val route = path?.let { routes[it] }
                    val turn = activeTurn
                    when {
                        revision != null && turn.context.sessionId?.invoke() == revision.sessionId ->
                            handleMcpPost(call, revision.tokenBytes, SERVER_NAME, turn, revision)
                        route != null -> handleMcpPost(call, route.tokenBytes, route.serverName, route.turn)
                        else -> call.respond(HttpStatusCode.Unauthorized)
                    }
                }
                post("/hook") { handleHookPost(call) }
            }
        }.start(wait = false)
        val resolvedPort = runCatching {
            created.engine.resolvedConnectors().firstOrNull()?.port
        }.getOrNull()
        if (resolvedPort == null || resolvedPort <= 0) {
            runCatching { created.stop(100, 500) }
            throw IllegalStateException("Failed to bind loopback port for AcpLocalBridge")
        }
        server = created
        boundPort = resolvedPort
        return this
    }

    /** Returns the ACP `mcpServers` JSON entry (carrying memory-only `mcpToken`). */
    fun toAcpMcpServerJson(): JsonObject = mcpServerJson(SERVER_NAME, mcpEndpointUrl, mcpToken)

    private fun mcpServerJson(name: String, url: String, token: String): JsonObject = buildJsonObject {
        put("type", "http")
        put("name", name)
        put("url", url)
        putJsonArray("headers") {
            add(
                buildJsonObject {
                    put("name", HttpHeaders.Authorization)
                    put("value", "Bearer $token")
                },
            )
        }
    }

    override fun close() {
        providerChecked = false
        exchange?.close()
        revisedEndpoint?.listed?.cancel()
        revisedEndpoint = null
        activeTurn.prompt?.revoke()
        activeTurn.job.cancel()
        routes.values.forEach { it.close() }
        val running = server ?: return
        server = null
        boundPort = -1
        runCatching { running.stop(100, 500) }
    }

    private class Arrival(val main: Turn, val file: Boolean = false) {
        val order = sequence.incrementAndGet()
        val receivedAt = System.nanoTime()
        var pending: NativeCall? = null
        var linked: LinkedCall? = null

        fun publish(send: () -> Unit) {
            val call = pending ?: linked ?: return send()
            synchronized(call) {
                send()
                pending?.state = NativeCall.State.PUBLISHED
                linked?.published = true
            }
        }
    }

    @Volatile private var exchange: HookExchange? = null

    internal fun openHookExchange(root: File, linux: File?): WorkspaceBindMount? {
        if (linux == null) return null
        var owner: File? = null
        try {
            var target = linux.canonicalFile
            for (part in AgyGuardEvaluator.HOOK_EXCHANGE.trimStart('/').split('/')) {
                target = File(target, part)
                if (!target.mkdir() && !Files.isDirectory(target.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
            }
            if (target.list()?.isEmpty() != true) return null
            val base = File(root.canonicalFile, "agy-hook")
            if (!base.mkdir() && !Files.isDirectory(base.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
            synchronized(cleanedRoots) {
                if (cleanedRoots.add(base)) {
                    base.listFiles()?.filter { it.name.startsWith("live-") }?.forEach(WorkspaceSafeDelete::deleteTreeNoFollow)
                }
            }
            val dir = Files.createTempDirectory(base.toPath(), "live-").toFile()
            owner = dir
            Os.chmod(dir.path, 0x1c0)
            val box = File(dir, "exchange")
            Os.mkdir(box.path, 0x1c0)
            val mount = WorkspaceBindMount(box, AgyGuardEvaluator.HOOK_EXCHANGE)
            exchange = HookExchange(box).also { it.start() }
            return mount
        } catch (_: Exception) {
            owner?.let(WorkspaceSafeDelete::deleteTreeNoFollow)
            return null
        }
    }

    /** Only the process owner can confirm that no guest still has a writer or an unread reply. */
    internal suspend fun releaseHookExchange() {
        val retiring = exchange ?: return
        retiring.close()
        withContext(NonCancellable + Dispatchers.IO) {
            retiring.job.join()
            WorkspaceSafeDelete.deleteTreeNoFollow(retiring.owner)
        }
        exchange = null
    }

    private inner class HookExchange(private val box: File) : Closeable {
        val owner = checkNotNull(box.parentFile)
        val job = SupervisorJob()
        private val scope = CoroutineScope(Dispatchers.IO + job)
        private val active = File(box, "active")
        private val identity = Os.lstat(box.path)
        @Volatile private var bound: Turn? = null

        private fun privateBox(): Boolean = try {
            val stat = Os.lstat(box.path)
            OsConstants.S_ISDIR(stat.st_mode) && stat.st_mode and 0x1ff == 0x1c0 &&
                stat.st_dev == identity.st_dev && stat.st_ino == identity.st_ino && box.canonicalFile == box
        } catch (_: Exception) {
            false
        }

        @Suppress("DEPRECATION")
        private val observer = object : FileObserver(box.path, MOVED_TO) {
            override fun onEvent(event: Int, path: String?) {
                if (path != null && event and MOVED_TO != 0) enqueue(path)
            }
        }

        fun start() {
            observer.startWatching()
            bind(activeTurn)
        }

        @Synchronized
        fun bind(next: Turn?) {
            bound = null
            if (!privateBox()) return
            active.delete()
            if (next == null || !job.isActive || next !== activeTurn || routes.isNotEmpty() ||
                next.context.owner?.isActive != true || next.context.guardContext?.fileOnly != true
            ) return
            try {
                val marker = Files.createTempFile(owner.toPath(), "turn-", "").toFile()
                try {
                    Os.chmod(marker.path, 0x180)
                    marker.writeText("${next.exchangeKey} $hookToken\n")
                    bound = next
                    Os.rename(marker.path, active.path)
                } finally {
                    marker.delete()
                }
                box.list()?.forEach(::enqueue)
            } catch (_: Exception) {
                bound = null
                active.delete()
            }
        }

        private fun enqueue(name: String) {
            if (!readyName.matches(name)) return
            val turn = bound ?: return
            val arrival = Arrival(turn, file = true)
            val id = name.removeSuffix(".ready")
            if (!turn.requests.add(id)) return
            scope.launch {
                try {
                    receive(id, arrival)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // No complete, authenticated receipt. The guest denies the tool on timeout.
                }
            }
        }

        private fun current(turn: Turn) = job.isActive && turn === bound && turn === activeTurn &&
            turn.job.isActive && turn.context.owner?.isActive == true && routes.isEmpty() && privateBox()

        private suspend fun receive(id: String, arrival: Arrival) {
            val turn = arrival.main
            if (!current(turn)) return
            // Claim into an unmounted sibling so the guest cannot swap the pathname after opening.
            val input = File(owner, "${turn.epoch}-$id.in")
            val output = File(owner, "${turn.epoch}-$id.out")
            val reply = File(box, "$id.reply")
            try {
                Os.rename(File(box, "$id.ready").path, input.path)
                val packet = readPacket(input) ?: return
                val line = packet.indexOf('\n'.code.toByte())
                if (line !in 1..256) return
                val header = packet.decodeToString(0, line, throwOnInvalidSequence = true).split(' ')
                if (header.size != 5 || header[0] != "v1" || header[1] != id || header[2] != turn.exchangeKey ||
                    !MessageDigest.isEqual(header[4].toByteArray(), hookTokenBytes)
                ) return
                val event = header[3]
                val budget = when (event) {
                    "PreToolUse", "PostToolUse" -> 6_000L
                    "SessionStart", "PreInvocation", "Stop" -> LIFECYCLE_BUDGET_MS
                    else -> return
                }
                fun remaining() = budget - (System.nanoTime() - arrival.receivedAt) / 1_000_000
                if (!current(turn) || remaining() <= 0) return
                val payload = if (packet.size - line - 1 <= MAX_HOOK_BODY_BYTES) runCatching {
                    Json.parseToJsonElement(packet.decodeToString(line + 1, throwOnInvalidSequence = true)) as? JsonObject
                }.getOrNull() else null
                val response = if (payload == null || payload.str("hookEventName") != event ||
                    payload.str("conversationId").isNullOrBlank() || payload.str("cwd") != turn.context.guardContext?.cwd ||
                    payload.str("rootConversationId")?.let { it != payload.str("conversationId") } == true
                ) {
                    if (event == "PreToolUse") denyHook("无法核对本机工具请求。") else JsonObject(emptyMap())
                } else turn.scope.async {
                    withTimeoutOrNull(remaining()) { decideHook(arrival, payload) }
                }.await() ?: return
                val body = response.toString().toByteArray()
                if (body.size > MAX_HOOK_BODY_BYTES) return
                output.outputStream().use {
                    it.write("v1 $id ${turn.exchangeKey} $event ${body.size}\n".toByteArray())
                    it.write(body)
                }
                currentCoroutineContext().ensureActive()
                synchronized(this) {
                    if (!current(turn) || remaining() <= 0) return
                    arrival.publish { Os.rename(output.path, reply.path) }
                }
            } finally {
                input.delete()
                output.delete()
            }
        }

        private fun readPacket(input: File): ByteArray? {
            val fd = Os.open(input.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or
                OsConstants.O_CLOEXEC or OsConstants.O_NONBLOCK, 0)
            try {
                val stat = Os.fstat(fd)
                if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1L ||
                    stat.st_size !in 1L..(MAX_HOOK_BODY_BYTES + 258L)
                ) return null
                val bytes = ByteArray(stat.st_size.toInt())
                var offset = 0
                while (offset < bytes.size) {
                    val count = Os.read(fd, bytes, offset, bytes.size - offset)
                    if (count <= 0) return null
                    offset += count
                }
                return bytes.takeIf { Os.fstat(fd).st_size == stat.st_size }
            } finally {
                Os.close(fd)
            }
        }

        override fun close() {
            job.cancel()
            bind(null)
            observer.stopWatching()
        }
    }

    private fun denyHook(reason: String) = buildJsonObject {
        put("decision", "deny")
        put("reason", reason)
    }

    private suspend fun handleHookPost(call: ApplicationCall) {
        val arrival = Arrival(activeTurn)
        if (!isAuthorized(call.request.headers[HttpHeaders.Authorization], hookTokenBytes)) {
            call.respond(HttpStatusCode.Unauthorized)
            return
        }
        val bodyText = readBoundedBody(call, MAX_HOOK_BODY_BYTES) ?: run {
            call.respond(HttpStatusCode.PayloadTooLarge)
            return
        }
        val payload = runCatching { Json.parseToJsonElement(bodyText) as? JsonObject }.getOrNull()
        if (payload == null) {
            call.respondJson(
                buildJsonObject {
                    put("decision", "deny")
                    put("reason", "RikkiHub 守卫收到无效 Hook JSON，已保守拦截。")
                },
            )
            return
        }
        val response = if (payload.str("hookEventName") == "PostToolUse" && arrival.main.context.owner != null) {
            arrival.main.scope.async { decideHook(arrival, payload) }.await()
        } else decideHook(arrival, payload)
        arrival.publish { }
        call.respondJson(response)
    }

    private suspend fun decideHook(arrival: Arrival, payload: JsonObject): JsonObject {
        val sessionId = payload.str("conversationId")
        val route = sessionId?.let { hookRoutes[it] }
        val source = route?.turn ?: arrival.main
        val context = source.context
        val ctx = context.guardContext
        val event = payload.str("hookEventName") ?: payload.str("hook_event_name").orEmpty()
        val bound = context.sessionId
        val empty = JsonObject(emptyMap())
        val terminate = buildJsonObject { put("terminationBehavior", "terminate") }
        fun matchesTurn() = source.epoch < arrival.order && source.job.isActive &&
            context.owner?.isActive != false && if (route == null) {
                source === activeTurn && (sessionId == null || sessionId !in routedSessions) &&
                    (bound == null || !sessionId.isNullOrBlank() && sessionId == bound())
            } else !arrival.file && source === route.turn && hookRoutes[sessionId] === route
        fun inactive() = when {
            event == "PreToolUse" -> denyHook("此调用不属于当前会话。")
            event == "PreInvocation" && ctx?.freehand == true -> terminate
            else -> empty
        }
        if (event == "RikkiHubProviderCheck" && !arrival.file && route == null) {
            providerChecked = true
            return buildJsonObject { put("verified", providerVerified) }
        }
        if (event == "RikkiHubPreflight") {
            val verified = !arrival.file && route == null && ctx?.freehand == true && !context.allowExecution &&
                matchesTurn() && source.prompt?.receiveProbe(sessionId, payload.str("nonce")) == true
            return buildJsonObject { put("verified", verified) }
        }
        if (ctx?.freehand == true && event == "SessionStart") {
            if (route == null && source === activeTurn && source.job.isActive && context.owner?.isActive == true &&
                !sessionId.isNullOrBlank() && bound?.invoke()?.let { it == sessionId } != false
            ) {
                // SessionStart can precede session/new. Only the returned SID can use it.
                if (!context.allowExecution) source.earlyStart = sessionId
                else source.prompt?.sessionStart(sessionId)
            }
            return empty
        }
        if (!matchesTurn() || !context.allowExecution && event != "SessionStart") return inactive()
        val work = context.recordContext[WorkRun]
        if (work?.receivingParts == true) {
            return if (event == "PreToolUse") denyHook("正在接收资料，请等待最后一段再操作。") else empty
        }
        val active = context.owner?.isActive == true
        val prompt = source.prompt
        if (event == "PreToolUse" || event == "PostToolUse") prompt?.noteToolActivity()
        if (ctx?.freehand == true && event == "PreInvocation" && prompt != null && !prompt.preInvocation(sessionId)) {
            return terminate
        }
        if (event == "PreToolUse" && prompt != null && !prompt.canExecute(sessionId)) {
            return denyHook("本轮执行检查尚未完成。")
        }
        val tool = payload.obj("toolCall") ?: payload.obj("tool_call")
        val native = tool?.str("name")
        val id = tool?.str("id")
        val input = tool?.obj("args") ?: payload.obj("toolInput") ?: payload.obj("tool_input")
        if (event == "PreToolUse" && work?.continuingText == true) return denyHook("自动续写期间仅可接续正文。")
        if (event == "PreToolUse" && work?.awaitingOriginal == true && native != "read_file") {
            return denyHook("请先完整读取本次转交的原文。")
        }
        source.intentions?.let { handoff ->
            return if (active && !arrival.file) handoff.hook(event, payload, arrival.order) else inactive()
        }
        if (event == "PreInvocation" || event == "PostToolUse" || event == "Stop") {
            if (active && event == "PostToolUse" && ctx != null && !id.isNullOrBlank()) {
                if (native in observedNative || id in source.nativeCalls.keys) {
                    val prior = source.nativeCalls[id] ?: return empty
                    synchronized(prior) {
                        if (prior.session != sessionId || prior.name != native || prior.args != input ||
                            prior.step != payload["stepIdx"] || prior.state != NativeCall.State.APPROVED &&
                            (prior.requiresPermission || prior.state != NativeCall.State.PUBLISHED)
                        ) return empty
                        prior.finish()
                    }
                    source.nativeCalls.remove(id, prior)
                    try {
                        if (native == "write_file" || native == "edit_file") context.afterNativeWrite?.invoke(payload)
                        if (ctx.freehand && native == "run_command") context.afterCommand?.invoke(id, payload)
                        work?.files?.nativeResult(ctx, payload)
                        work?.observeAgyRead(payload)
                        if (matchesTurn()) context.onNativeTool?.invoke(ctx, payload)
                    } finally {
                        context.afterNativeTool?.invoke(payload)
                        val ok = !payload["error"].isPresentAgyError() && (native != "run_command" || commandExited(payload))
                        work?.endNative(id, if (ok) WorkStage.PROCESSED else WorkStage.UNKNOWN)
                    }
                }
            }
            val invocation = (payload["invocationNum"] as? JsonPrimitive)?.intOrNull
            if (active && event == "PreInvocation" && invocation != null && invocation > 0 && matchesTurn()) {
                // The hook can overtake a completion on the separate ACP reader. Leave time to return a stop decision.
                val receipt = source.nativeCalls.values.firstNotNullOfOrNull { call ->
                    if (call.session != sessionId || call.fileReceipt == null) null else synchronized(call) {
                        call.fileReceipt.takeIf { call.state == NativeCall.State.APPROVED }
                    }
                }
                if (receipt != null) {
                    val remaining = LIFECYCLE_BUDGET_MS - (System.nanoTime() - arrival.receivedAt) / 1_000_000
                    withTimeoutOrNull(remaining / 2) { receipt.await() }
                    if (!matchesTurn()) return inactive()
                    if (!receipt.isCompleted) return terminate
                }
            }
            if (active && event == "PreInvocation" && invocation != 0 &&
                work?.pauseAtBoundary() == true && matchesTurn()
            ) source.handoff.waitCommitted()
            if (active && source.handoff.hook(event, payload, arrival.order, source.calls.isEmpty())) return terminate
            if (active && event == "PreInvocation" && invocation != null && invocation > 0 && matchesTurn() &&
                context.readbackHint != null && context.approvalCurrent?.invoke() != false
            ) {
                val hint = try {
                    context.readbackHint.invoke(invocation)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                if (!hint.isNullOrBlank() && matchesTurn() && context.approvalCurrent?.invoke() != false) {
                    return buildJsonObject {
                        putJsonArray("injectSteps") {
                            add(buildJsonObject { putJsonObject("systemMessage") { put("systemMessage", hint) } })
                        }
                    }
                }
            }
            return empty
        }
        if (arrival.file && event == "PreToolUse") {
            if (!active || ctx == null || !ctx.fileOnly || context.approvalCurrent == null ||
                id.isNullOrBlank() || input == null || payload.obj("toolCall")?.obj("args") != input ||
                native.isNullOrBlank() || (payload["stepIdx"] as? JsonPrimitive)?.intOrNull?.let { it >= 0 } != true
            ) return denyHook("无法核对此次工具调用。")
            if (native != "call_mcp_tool" && (native !in ctx.allowedBuiltinTools || native !in fileTools)) {
                return denyHook("当前环境无法核实此工具的执行许可。")
            }
            if (native in nativeEffects && (ctx.freehand || ctx.usesSharedWorkspace || ctx.hostFilesDir == null ||
                    context.afterNativeWrite == null || context.settleNativeWrites == null ||
                    AgyGuardEvaluator.argPath(input).isNullOrBlank())
            ) return denyHook("无法核对此次写入目标。")
        }
        val tools = context.exposedTools.filterValues { it.current() }
        val response = if (ctx == null) {
            buildJsonObject { if (event == "PreToolUse") put("decision", "allow") }
        } else withContext(Dispatchers.IO) {
            val allowed = ctx.allowedMcpToolNames - (context.exposedTools.keys - tools.keys)
            val result = when {
                input == null || event != "PreToolUse" -> null
                native == "read_file" -> AgyGuardEvaluator.argPath(input)?.takeIf { path ->
                    // Work documents share the prefix, but their exact grant belongs to this delivery.
                    path.startsWith("${AgyGuardEvaluator.AGY_PROFILE_GUEST_DIR}/result-") &&
                        (path !in ctx.readablePaths || path !in work?.documentPaths.orEmpty())
                }
                ctx.freehand && native == "run_command" -> AgyGuardEvaluator.resultPath(input)
                else -> null
            }
            if (result != null && (native == "read_file" && "read_file" !in ctx.allowedBuiltinTools ||
                    context.readableResult?.invoke(result) != true)
            ) return@withContext denyHook("命令输出副本已失效。")
            val paths = if (result != null) ctx.readablePaths + result else ctx.readablePaths
            AgyGuardEvaluator.evaluateCurrent(payload, ctx.copy(allowedMcpToolNames = allowed, readablePaths = paths),
                if (active) tools else emptyMap())
        }
        if (event != "PreToolUse" || response.str("decision") != "allow") return response
        if (!matchesTurn() || context.approvalCurrent?.invoke() == false) return inactive()
        if (active && ctx != null && !id.isNullOrBlank() && !source.hookCallIds.add(id)) {
            return denyHook("操作标识冲突。")
        }
        val forceApproval = native != null && context.nativeNeedsApproval?.invoke(native) == true && ctx?.freehand != true
        if (active && ctx != null && native in observedNative && bound != null) {
            if (id.isNullOrBlank() || input == null || native == null || sessionId.isNullOrBlank()) {
                return denyHook("本次操作缺少可核对的标识。")
            }
            source.nativeCalls[id] = NativeCall(sessionId, native, input, payload["stepIdx"],
                forceApproval || !ctx.freehand && native in nativeEffects)
        }
        val freehandCommand = ctx?.freehand == true && native == "run_command"
        fun refused(reason: String): JsonObject {
            if (freehandCommand && id != null) {
                context.afterCommand?.invoke(id, payload)
                context.afterNativeTool?.invoke(payload)
            }
            return denyHook(reason)
        }
        if (freehandCommand) {
            val authorize = context.beforeCommand
            val approved = active && !id.isNullOrBlank() && input != null &&
                authorize != null && source.scope.async {
                    withTimeoutOrNull(300_000L) { authorize(id, input) } == true
                }.await()
            if (!approved || !matchesTurn() || prompt?.canExecute(sessionId) == false) {
                return refused("未获得本次命令的有效授权或无法保存执行记录，命令未执行。")
            }
            val result = AgyGuardEvaluator.resultPath(input)
            if (result != null && context.readableResult?.invoke(result) != true) return refused("命令输出副本已失效。")
        }
        if (active && work != null && native != null && native in nativeEffects) {
            val recorded = !id.isNullOrBlank() && input != null &&
                work.beginNative(id, native, input, source.position(sessionId, id))
            if (!recorded) return refused("本次操作已失效或缺少可核对的标识。")
        }
        if (active && ctx != null && native in observedNative) context.onNativeTool?.invoke(ctx, payload)
        if (!matchesTurn() || context.approvalCurrent?.invoke() == false) {
            if (id != null && native in nativeEffects) work?.endNative(id, WorkStage.DISCARDED)
            return refused("本次操作已失效。")
        }
        if (active) source.handoff.hook(event, payload, arrival.order, false)
        if (!id.isNullOrBlank() && input != null) {
            context.onPreToolUse?.invoke(id, input)
            val name = input.str("ToolName") ?: input.str("toolName") ?: input.str("tool_name")
            val arguments = input.obj("Arguments") ?: input.obj("arguments") ?: JsonObject(emptyMap())
            val entry = tools[name]
            val linked = entry is BridgeTool.Native && entry.rawName in linkedOperations && work != null ||
                entry is BridgeTool.ExternalMcp && context.admitExternal != null || ctx?.fileOnly == true && entry != null
            val serverName = input.str("ServerName") ?: input.str("serverName") ?: input.str("server_name")
            if (active && linked && name != null && serverName == ctx?.mcpServerName) {
                val dispatch = LinkedCall(name, arguments)
                if (OPERATION in arguments || id in source.claimed || source.issued.putIfAbsent(id, dispatch) != null) {
                    return denyHook("操作标识冲突。")
                }
                arrival.linked = dispatch
                val stamped = JsonObject(arguments + (OPERATION to JsonPrimitive(id)))
                return JsonObject(response + ("overwrite" to buildJsonObject { put("Arguments", stamped) }))
            }
        }
        if (id != null && native in observedNative) arrival.pending = source.nativeCalls[id]
        return if (forceApproval) buildJsonObject { put("decision", "force_ask") } else response
    }

    private suspend fun handleMcpPost(
        call: ApplicationCall,
        tokenBytes: ByteArray,
        serverName: String,
        turn: Turn,
        revision: RevisedEndpoint? = null,
    ) {
        if (!isAuthorized(call.request.headers[HttpHeaders.Authorization], tokenBytes)) {
            call.respond(HttpStatusCode.Unauthorized)
            return
        }
        val bodyText = readBoundedBody(call, MAX_MCP_BODY_BYTES) ?: run {
            call.respond(HttpStatusCode.PayloadTooLarge)
            return
        }
        val request = runCatching { Json.parseToJsonElement(bodyText) as? JsonObject }.getOrNull()
        if (request == null) {
            call.respondJson(jsonRpcError(JsonNull, -32700, "Parse error"))
            return
        }

        val id = request["id"]
        val method = request.str("method")
        if (method == null) {
            call.respondJson(jsonRpcError(id ?: JsonNull, -32600, "Invalid Request"))
            return
        }

        if (method == "notifications/cancelled") {
            turn.intentions?.invalidate("MCP cancelled")
            request.obj("params")?.get("requestId")?.let { turn.calls[it]?.cancel() }
        }
        if (method.startsWith("notifications/") || id == null || id is JsonNull) {
            call.respond(HttpStatusCode.Accepted)
            return
        }

        val params = request.obj("params") ?: JsonObject(emptyMap())
        val responseId = id
        val handoff = turn.intentions
        if (method == "tools/call" && handoff != null) {
            if (!turn.job.isActive || !turn.context.allowExecution ||
                !handoff.receive(id, params, turn.context.sessionId?.invoke())
            ) {
                call.respondJson(toolError(id, "Tool handoff rejected"))
                return
            }
            try {
                call.respondJson(jsonRpcResult(id, buildJsonObject {
                    putJsonArray("content") {
                        add(buildJsonObject { put("type", "text"); put("text", "Request received. Await the application result.") })
                    }
                }))
            } catch (failure: Throwable) {
                handoff.invalidate("MCP response failed")
                throw failure
            } finally {
                handoff.acknowledged()
            }
            return
        }
        val response = when (method) {
            "initialize" -> handleInitialize(responseId, params, serverName)
            "tools/list" -> handleToolsList(responseId, turn.context)
            "tools/call" -> handleToolsCall(responseId, params, turn)
            else -> jsonRpcError(responseId, -32601, "Method not found: $method")
        }
        if (method == "tools/list" || method == "tools/call") {
            turn.context.onMcpResponse?.let { record -> runCatching { record(method, params, response) } }
        }
        call.respondJson(response)
        if (method == "tools/list" && revision != null && revision === revisedEndpoint && turn === activeTurn &&
            turn.job.isActive && !turn.context.allowExecution
        ) {
            (response.obj("result")?.get("tools") as? JsonArray)?.let { revision.listed.complete(it) }
        }
    }

    private fun handleInitialize(id: JsonElement, params: JsonObject, serverName: String): JsonObject {
        val protocolVersion = params.str("protocolVersion") ?: DEFAULT_MCP_PROTOCOL_VERSION
        return jsonRpcResult(
            id = id,
            result = buildJsonObject {
                put("protocolVersion", protocolVersion)
                putJsonObject("capabilities") {
                    putJsonObject("tools") {}
                }
                putJsonObject("serverInfo") {
                    put("name", serverName)
                    put("version", SERVER_VERSION)
                }
            },
        )
    }

    private fun handleToolsList(id: JsonElement, ctx: ActiveTurnContext): JsonObject {
        val snapshot = ctx.exposedTools
        val toolsArray = buildJsonArray {
            for ((exposedName, entry) in snapshot) {
                if (entry.current()) add(entry.definition(exposedName))
            }
        }
        return jsonRpcResult(
            id = id,
            result = buildJsonObject {
                put("tools", toolsArray)
            },
        )
    }

    private suspend fun handleToolsCall(id: JsonElement, params: JsonObject, turn: Turn): JsonObject {
        val ctx = turn.context
        if (!ctx.allowExecution) return toolError(id, "The session is not accepting tool calls.")
        if (ctx.recordContext[WorkRun]?.receivingParts == true) return toolError(id, "Wait for the final part of this delivery.")
        if (ctx.recordContext[WorkRun]?.awaitingOriginal == true) return toolError(id, "Read the forwarded document in full first.")
        if (ctx.recordContext[WorkRun]?.continuingText == true) return toolError(id, "Text continuation cannot call tools.")
        val requestedName = params.str("name") ?: return jsonRpcError(id, -32602, "Missing tool name")
        val target = ctx.exposedTools[requestedName]?.takeIf { it.current() }
            ?: return jsonRpcError(id, -32602, "Unknown or disabled tool: $requestedName")
        val metadata = params.obj("_meta")
        val session = ctx.sessionId
        val claimed = metadata?.str("antigravity.google/conversation_id")
        fun matchesSession() = session == null || !claimed.isNullOrBlank() && session() == claimed
        if (!matchesSession()) return toolError(id, "This tool does not belong to the active session.")
        turn.prompt?.noteToolActivity()
        val raw = params.obj("arguments") ?: JsonObject(emptyMap())
        val external = target is BridgeTool.ExternalMcp && ctx.admitExternal != null
        val linked = target is BridgeTool.Native && target.rawName in linkedOperations && ctx.recordContext[WorkRun] != null ||
            external || ctx.guardContext?.fileOnly == true
        val stamp = if (linked) raw.str(OPERATION) else null
        val args = if (stamp == null) raw else JsonObject(raw - OPERATION)
        if (linked) {
            val issued = stamp?.let { turn.issued[it] }
            if (stamp == null || issued == null || !synchronized(issued) { issued.published } ||
                issued.name != requestedName || issued.args != args ||
                !turn.issued.remove(stamp, issued) || !turn.claimed.add(stamp)
            ) return toolError(id, "The dispatch could not be matched to an authorized invocation.")
        }
        if ((external || ctx.guardContext?.fileOnly == true && target.needsApproval) &&
            ctx.admitExternal?.invoke(checkNotNull(stamp), requestedName, args) != true
        ) {
            return toolError(id, "This tool call was not approved for this target.")
        }
        if (!linked && target is BridgeTool.ExternalMcp && !turn.claimed.add("rpc:$id")) {
            return toolError(id, "This call was already received. Check its original result.")
        }
        suspend fun authorized(): Boolean = turn.job.isActive && matchesSession() && target.current() &&
            (ctx.guardContext == null || ctx.approvalCurrent?.invoke() != false) &&
            ctx.guardContext?.isProjectionCurrent?.invoke() != false &&
            (requestedName != "rk__tool_info" || ctx.exposedTools[args.str("name")]?.current() == true)
        val task = turn.scope.async(start = CoroutineStart.LAZY) {
            val execution = ctx.nativeCall?.invoke(requestedName, args) ?: ToolExecutionContext(
                toolCallId = (id as? JsonPrimitive)?.content ?: id.toString(),
                messageId = ctx.messageId,
                publishMetadataCallback = {},
            )
            val operation = stamp ?: "${execution.partIndex}:$id:${metadata?.str("progressToken").orEmpty()}"
            val call = McpCall(execution, "agy:${turn.position(claimed, operation)}", turn.handoff)
            withContext(ctx.recordContext + call) {
                check(authorized()) {
                    "The tool or its permissions changed."
                }
                val work = currentCoroutineContext()[WorkRun]
                if (work == null) target.execute(args)
                else work.operation("${work.task.attempt}:${call.operationId}", requestedName, args,
                    (target as? BridgeTool.Native)?.rawName) { target.execute(args) }
            }
        }
        if (turn.calls.putIfAbsent(id, task) != null) {
            task.cancel()
            return jsonRpcError(id, -32600, "Request id already in use")
        }
        val result = try {
            runCatching { task.await() }
        } finally {
            turn.calls.remove(id, task)
            withContext(NonCancellable) { task.cancelAndJoin() }
        }
        currentCoroutineContext().ensureActive()
        if (!authorized()) return toolError(id, "Authorization changed. Result withheld. Check saved changes.")
        val parts = result.getOrElse { failure ->
            if (failure is CancellationException) return toolError(id, "Task cancelled. Check saved changes before continuing.")
            return toolError(id, failure.message ?: failure.javaClass.simpleName)
        }
        return jsonRpcResult(
            id = id,
            result = buildJsonObject {
                putJsonArray("content") {
                    for (part in parts) {
                        add(part.toMcpContent())
                    }
                }
                parts.firstNotNullOfOrNull { it.metadata?.get(MCP_STRUCTURE) }?.let { put("structuredContent", it) }
                put("isError", parts.any {
                    it.metadata?.get(MCP_FAILURE) == JsonPrimitive(true) || it is UIMessagePart.Image && !it.inlineImage()
                })
            },
        )
    }

    private suspend fun readBoundedBody(call: ApplicationCall, maxBytes: Int): String? {
        val channel = call.receiveChannel()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (!channel.isClosedForRead) {
            val read = channel.readAvailable(buf, 0, buf.size)
            if (read <= 0) break
            total += read
            if (total > maxBytes) return null
            out.write(buf, 0, read)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun isAuthorized(authHeader: String?, expectedBytes: ByteArray): Boolean {
        if (authHeader == null || !authHeader.startsWith(BEARER_PREFIX)) return false
        val providedBytes = authHeader.substring(BEARER_PREFIX.length).toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(expectedBytes, providedBytes)
    }

    private suspend fun ApplicationCall.respondJson(payload: JsonObject) {
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        if (request.headers[HttpHeaders.Connection].equals("close", ignoreCase = true)) {
            response.headers.append(HttpHeaders.Connection, "close")
        }
        respondBytes(
            bytes = bytes,
            contentType = ContentType.Application.Json,
            status = HttpStatusCode.OK,
        )
    }

    companion object {
        internal const val WAIT_NAME = "rk__wait_for_task"
        private const val LIFECYCLE_BUDGET_MS = 2_000L
        private val sequence = java.util.concurrent.atomic.AtomicLong()
        private val readyName = Regex("""q\.[A-Za-z0-9]{12}\.ready""")
        private val cleanedRoots = mutableSetOf<File>()
        internal const val OPERATION = "_rk_op"
        private val nativeEffects = setOf("write_file", "edit_file", "run_command")
        private val observedNative = nativeEffects + setOf("read_file", "view_file")
        private val fileTools = setOf("write_file", "edit_file", "search_web", "ask_question", "update_steps")
        internal fun commandExited(payload: JsonObject): Boolean = ToolOutputFile.postExit(payload) != null

        private val linkedOperations = setOf(
            BuiltinToolIds.COMPANION_REQUEST, BuiltinToolIds.DISPATCH_SPECIALIST,
            BuiltinToolIds.INVOKE_SPECIALIST, BuiltinToolIds.BOARD_DISPATCH, BuiltinToolIds.COORDINATE,
        )

        private fun BridgeTool.current() = this !is BridgeTool.ExternalMcp || isCurrent()

        // A previously suffixed name can become the bare wire name after another service is removed.
        private fun BridgeTool.ExternalMcp.matchesFormerAlias(previous: String): Boolean {
            val suffix = "__${tool.name}"
            if (!previous.startsWith(EXTERNAL_PREFIX) || !previous.endsWith(suffix)) return false
            val service = previous.removeSuffix(suffix)
            val id = "_${serverId.toString().take(8)}"
            return service.endsWith(id) || service.substringBeforeLast('_').endsWith(id) &&
                service.substringAfterLast('_').toIntOrNull() != null
        }

        internal fun withManagedTools(tools: Map<String, BridgeTool>, disabled: Set<String>): Map<String, BridgeTool> {
            val enabled = tools.filter { (name, tool) ->
                name !in disabled && tool.current() && (tool !is BridgeTool.ExternalMcp ||
                    disabled.none { tool.matchesFormerAlias(it) })
            }
            if (enabled.isEmpty() || "rk__tool_info" in disabled || "rk__tool_info" in enabled) return enabled
            return enabled + ("rk__tool_info" to toolInfo(enabled))
        }

        private fun toolError(id: JsonElement, message: String) = jsonRpcResult(id, buildJsonObject {
            putJsonArray("content") {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", message)
                })
            }
            put("isError", true)
        })

        const val SERVER_NAME = "rikkihub-mcp"
        const val SERVER_VERSION = "2.0.0"
        const val NATIVE_PREFIX = "rk__"
        const val EXTERNAL_PREFIX = "ext__"
        internal const val MAX_HOOK_BODY_BYTES = 2 * 1024 * 1024
        internal const val MAX_MCP_BODY_BYTES = 4 * 1024 * 1024

        private const val DEFAULT_MCP_PROTOCOL_VERSION = "2025-03-26"
        private const val BEARER_PREFIX = "Bearer "
        private val NON_IDENTIFIER_REGEX = Regex("[^a-zA-Z0-9_-]")
        private val secureRandom = SecureRandom()

        /**
         * Builds the strictly partitioned exposed-tool map:
         * - Native RikkiHub tools -> `rk__<rawName>`
         * - External MCP server tools -> `ext__<sanitizedServer>__<toolName>` (never collides with `rk__*`)
         */
        fun buildExposedTools(
            nativeTools: List<BridgeTool.Native> = emptyList(),
            externalTools: List<BridgeTool.ExternalMcp> = emptyList(),
            reservedAliases: Map<String, String> = emptyMap(),
        ): Map<String, BridgeTool> {
            val usedNames = HashSet<String>()
            val result = LinkedHashMap<String, BridgeTool>()

            for (native in nativeTools) {
                val cleanName = native.rawName.replace(NON_IDENTIFIER_REGEX, "_").trim('_').ifEmpty { "tool" }
                var exposedName = "$NATIVE_PREFIX$cleanName"
                var suffix = 2
                while (exposedName in usedNames) {
                    exposedName = "$NATIVE_PREFIX${cleanName}_$suffix"
                    suffix++
                }
                usedNames += exposedName
                result[exposedName] = native
            }

            fun BridgeTool.ExternalMcp.serverKey() = serverName.replace(NON_IDENTIFIER_REGEX, "_").trim('_').ifEmpty { "server" }
            val live = externalTools.filter { it.tool.enable }
            val assigned = reservedAliases.entries.associate { (name, owner) -> owner to name }
            val primary = live.groupBy { it.serverKey() to it.tool.name }.mapValues { (_, entries) ->
                entries.minBy { it.serverId.toString() }
            }
            for (ext in live) {
                val sanitizedServer = ext.serverKey()
                val previous = assigned[ext.owner]
                if (previous != null && previous.startsWith(EXTERNAL_PREFIX) && usedNames.add(previous)) {
                    result[previous] = ext
                    continue
                }
                var exposedName = "$EXTERNAL_PREFIX${sanitizedServer}__${ext.tool.name}"
                if (primary[sanitizedServer to ext.tool.name] !== ext || exposedName in usedNames || exposedName in reservedAliases) {
                    val shortId = ext.serverId.toString().take(8)
                    exposedName = "$EXTERNAL_PREFIX${sanitizedServer}_${shortId}__${ext.tool.name}"
                    var suffix = 2
                    while (exposedName in usedNames || exposedName in reservedAliases) {
                        exposedName = "$EXTERNAL_PREFIX${sanitizedServer}_${shortId}_${suffix}__${ext.tool.name}"
                        suffix++
                    }
                }
                usedNames += exposedName
                result[exposedName] = ext
            }

            return result
        }

        /** Convenience helper collecting all enabled external MCP tools for [assistant]. */
        fun externalToolsForAssistant(
            mcpManager: McpManager,
            assistant: Assistant,
            settings: Settings,
        ): List<BridgeTool.ExternalMcp> = mcpManager.getLiveTools(assistant).map { policy ->
            val (serverId, serverName, tool) = policy
            BridgeTool.ExternalMcp(
                serverId = serverId,
                serverName = serverName,
                tool = tool,
                needsApproval = policy.needsApproval,
                authorization = policy.authorization,
                isCurrent = { mcpManager.findLiveToolPolicy(serverId, tool.name, assistant.id) == policy },
                recipient = settings.mcpRecipient(serverId, serverName),
                execute = { args -> mcpManager.callBridgedTool(assistant.id, policy, args) },
            )
        }

        /** Adapts RikkiHub native [Tool] instances into [BridgeTool.Native] registrations. */
        fun nativeToolsToBridge(tools: List<Tool>): List<BridgeTool.Native> = tools.map { tool ->
            val isMemoryWrite = tool.name in me.rerere.rikkihub.data.ai.tools.MemoryToolNames.WRITES
            BridgeTool.Native(
                rawName = tool.name,
                description = tool.description,
                inputSchema = tool.parameters(),
                needsApproval = tool.needsApproval(JsonObject(emptyMap())) || isMemoryWrite,
                execute = { args ->
                    tool.executeWithContext?.invoke(
                        args,
                        currentCoroutineContext()[McpCall]?.execution
                            ?: ToolExecutionContext(Uuid.random().toString()) {},
                    ) ?: tool.execute(args)
                },
            )
        }

        /** Each registration is bound to this turn's authorized transcript. */
        fun buildHistoryReadTool(entries: List<CliPrompts.TranscriptEntry>): BridgeTool.Native {
            val snapshot = Uuid.random().toString()
            return BridgeTool.Native(
                rawName = "history_read",
                description = "Read omitted earlier messages of this conversation by 1-based message number range.",
                inputSchema = InputSchema.Obj(
                    properties = buildJsonObject {
                        putJsonObject("fromIndex") {
                            put("type", "integer")
                            put("description", "1-based start message number (inclusive)")
                        }
                        putJsonObject("toIndex") {
                            put("type", "integer")
                            put("description", "1-based end message number (inclusive)")
                        }
                        putJsonObject("maxChars") {
                            put("type", "integer")
                            put("description", "Optional maximum characters to return (default 24000)")
                        }
                        putJsonObject("cursor") {
                            put("type", "string")
                            put("description", "Continue the same range using the cursor returned by the previous page.")
                        }
                    },
                    required = listOf("fromIndex", "toIndex"),
                ),
                needsApproval = false,
                execute = { args ->
                    val from = (args["fromIndex"] as? JsonPrimitive)?.intOrNull ?: 1
                    val to = (args["toIndex"] as? JsonPrimitive)?.intOrNull ?: entries.size
                    val maxChars = (args["maxChars"] as? JsonPrimitive)?.intOrNull ?: 24_000
                    val cursor = args["cursor"]?.let { (it as? JsonPrimitive)?.content.orEmpty() }
                    val text = CliHistory.readTranscriptRange(entries, from, to, maxChars, cursor, snapshot)
                    listOf(UIMessagePart.Text(text))
                },
            )
        }

        private val collaborationBriefs = mapOf(
            BuiltinToolIds.COMPANION_REQUEST to "Ask your assistant. sync waits for this reply. async (default) runs in background.",
            BuiltinToolIds.INVOKE_SPECIALIST to "Give agent a self-contained prompt. Include context only if accepted.",
            BuiltinToolIds.DISPATCH_SPECIALIST to "Give specialist a self-contained task. Include context only if accepted. Resume with resume_run_id.",
            BuiltinToolIds.PUBLISH_REPORT to "Report on the last reply. INFO confirms, SUGGESTION improves, CRITICAL requires serious evidence. Skip chat and reference material.",
        )

        internal fun BridgeTool.definition(name: String) = buildJsonObject {
            put("name", name)
            description?.let { put("description", it) }
            put("inputSchema", inputSchema.toMcpInputSchema())
        }

        // The CLI's generated definitions share a data root. Publish only this route's live schemas.
        private fun toolInfo(tools: Map<String, BridgeTool>): BridgeTool.Native {
            return BridgeTool.Native(
                rawName = "tool_info",
                description = "Get a listed tool's full description and parameters by exact name.",
                inputSchema = InputSchema.Obj(
                    properties = buildJsonObject { putJsonObject("name") { put("type", "string") } },
                    required = listOf("name"),
                ),
                needsApproval = false,
                execute = { args ->
                    val name = args.str("name") ?: error("Missing tool name")
                    val entry = tools[name]?.takeIf { it.current() } ?: error("Unknown or disabled tool")
                    listOf(UIMessagePart.Text(entry.definition(name).toString()))
                },
            )
        }

        internal fun catalogueHash(prompt: String, tools: Map<String, BridgeTool>): String = CliPrompts.hash(buildString {
            append(prompt)
            tools.entries.sortedBy { it.key }.forEach { (name, tool) ->
                appendLine(tool.definition(name))
                if (tool is BridgeTool.ExternalMcp) appendLine("${tool.serverId}:${tool.authorization}")
            }
        })

        private fun JsonObject.shortEnum() = (get("enum") as? JsonArray)?.takeIf { it.size in 1..8 }
            ?.toString()?.takeIf { it.length <= 96 }

        private fun BridgeTool.signature(name: String): String {
            val schema = inputSchema as? InputSchema.Obj ?: return "$name()"
            val required = schema.required.orEmpty().toSet()
            val params = schema.properties.entries.joinToString(", ") { (key, value) ->
                val spec = value as? JsonObject
                val type = spec?.str("type")
                val choices = spec?.shortEnum()
                val hint = choices ?: if (type == "array") spec.obj("items")?.str("type")?.let { "$it[]" } ?: type else type
                val field = if (key in required) key else "$key?"
                when {
                    hint.isNullOrBlank() -> field
                    else -> "$field: $hint"
                }
            }
            return "$name($params)"
        }

        private fun BridgeTool.managedDescription(): String {
            val text = description.orEmpty().trim()
            val first = text.lineSequence().first()
            val end = first.indexOfAny(listOf(". ", "。", "！", "？"))
            val brief = if (end >= 0) first.take(end + 1) else first
            if (this !is BridgeTool.Native || rawName !in collaborationBriefs) return brief
            val stock = BuiltinToolCatalog.require(rawName).defaultDescription
            val purpose = if (first == stock) collaborationBriefs.getValue(rawName) else brief
            if (rawName != BuiltinToolIds.INVOKE_SPECIALIST && rawName != BuiltinToolIds.DISPATCH_SPECIALIST) return purpose
            val field = if (rawName == BuiltinToolIds.INVOKE_SPECIALIST) "agent" else "specialist"
            val schema = (inputSchema as? InputSchema.Obj)?.properties?.get(field) as? JsonObject
            val keys = (schema?.get("enum") as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }?.toSet()
            val roles = text.lineSequence().drop(1).filter { line ->
                " — " in line && (keys == null || line.substringBefore(" — ") in keys)
            }.map { it.substringBefore(" Tools: ") }.toList()
            return (listOf(purpose) + roles).joinToString("\n")
        }

        internal fun discoveryHint(tool: String, args: JsonObject, server: String, tools: Map<String, BridgeTool>): String? {
            val lookup = if ("rk__tool_info" in tools) "可用 rk__tool_info 的 name 参数查询完整工具定义。" else ""
            val call = "直接使用 call_mcp_tool，ServerName 填 $server，ToolName 使用本轮目录中的名称。$lookup"
            if (tool == "list_resources" && args.str("ServerName") == server) {
                return "此服务只提供工具，没有资源列表。$call"
            }
            if (tool != "read_file") return null
            val path = args.str("Path") ?: return null
            if (server != SERVER_NAME && path.startsWith("/workspace/") && "rk__workspace_read_file" in tools) {
                return "后台内置读取无法访问工作区。工作区文件请用 call_mcp_tool，ServerName 填 $server，" +
                    "ToolName 填 rk__workspace_read_file，在 Arguments.path 传入完整路径。"
            }
            val directory = "${AgyProfileStore.GUEST_DIR}/antigravity-cli/mcp/$server/"
            if (path == "${directory}instructions.md") return "本轮工具说明已提供，无需读取目录或说明文件。$call"
            if (!path.startsWith(directory) || !path.endsWith(".json")) return null
            val name = path.removePrefix(directory).removeSuffix(".json")
            if ('/' in name || '\\' in name) return null
            val entry = tools[name]?.takeIf { it.current() } ?: return null
            val schema = entry.inputSchema.toMcpInputSchema().toString()
            val detail = if (schema.length <= 4096) schema else entry.signature(name).take(4096)
            return "已拦截文件读取。$call\n$name 的参数定义\n$detail"
        }

        fun buildToolCheatSheet(
            exposedTools: Map<String, BridgeTool>,
            serverName: String = SERVER_NAME,
            managed: Boolean = false,
        ): String {
            if (exposedTools.isEmpty()) return ""
            val sortedTools = exposedTools.entries.sortedBy { it.key }
            if (managed) return buildString {
                appendLine(serverName)
                for ((name, entry) in sortedTools) {
                    if (entry.current()) appendLine("$name ${entry.managedDescription()}".trimEnd())
                }
            }.trimEnd()
            return buildString {
                appendLine("## RikkiHub Bridged Tools (`$serverName`)")
                appendLine("Call `call_mcp_tool(ServerName=\"$serverName\", ToolName=\"<name>\", Arguments={...})` directly using the signatures below. A ? marks an optional argument.")
                appendLine("This server provides tools only. Skip resource discovery and file or shell lookups for tool schemas and instructions.")
                for ((name, entry) in sortedTools) {
                    val summary = if (entry is BridgeTool.Native && entry.rawName in collaborationBriefs) {
                        entry.description.orEmpty().trim()
                    } else {
                        entry.description?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()?.take(80).orEmpty()
                    }
                    append("- `")
                    append(entry.signature(name))
                    append("`")
                    if (summary.isNotEmpty()) {
                        append(": ")
                        append(summary)
                    }
                    appendLine()
                }
            }.trimEnd()
        }

        private fun generateToken(): String {
            val bytes = ByteArray(32)
            secureRandom.nextBytes(bytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        private fun jsonRpcResult(id: JsonElement, result: JsonObject): JsonObject = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", result)
        }

        private fun jsonRpcError(id: JsonElement, code: Int, message: String): JsonObject = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            putJsonObject("error") {
                put("code", code)
                put("message", message)
            }
        }

        private fun InputSchema?.toMcpInputSchema(): JsonObject = when (this) {
            is InputSchema.Obj -> buildJsonObject {
                put("type", "object")
                put("properties", properties)
                required?.takeIf { it.isNotEmpty() }?.let { req ->
                    putJsonArray("required") {
                        req.forEach { add(JsonPrimitive(it)) }
                    }
                }
            }

            null -> buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {}
            }
        }

        private fun UIMessagePart.mcpText(): String = when (this) {
            is UIMessagePart.Text -> text
            is UIMessagePart.Image -> "Image is unavailable to this session."
            is UIMessagePart.Document -> "[document: $fileName ($url)]"
            is UIMessagePart.Audio -> "[audio: $url]"
            is UIMessagePart.Video -> "[video: $url]"
            else -> toString()
        }

        private fun UIMessagePart.Image.inlineImage() = url.startsWith("data:image/") && ";base64," in url

        private fun UIMessagePart.toMcpContent(): JsonObject = buildJsonObject {
            if (this@toMcpContent is UIMessagePart.Image && inlineImage()) {
                put("type", "image")
                put("mimeType", url.substringAfter("data:").substringBefore(";base64,"))
                put("data", url.substringAfter(";base64,"))
            } else {
                put("type", "text")
                put("text", mcpText())
            }
        }
    }
}

/** One gate per prompt. Only a checked PreToolUse may issue a one-use ACP decision. */
internal class FreehandCommandGate(
    private val current: suspend () -> Boolean,
    private val authorize: suspend (String, JsonObject) -> Boolean,
    private val checkpoint: suspend (String, JsonObject) -> Boolean,
) {
    private val seen = ConcurrentHashMap.newKeySet<String>()
    private val decisions = ConcurrentHashMap<String, JsonObject>()

    suspend fun isCurrent(): Boolean = current()

    suspend fun beforeCommand(id: String, input: JsonObject): Boolean {
        if (id.isBlank() || !seen.add(id) || !current() || !authorize(id, input) || !current()) return false
        if (!checkpoint(id, input) || !current()) return false
        decisions[id] = input
        return true
    }

    suspend fun permission(request: AcpPermissionRequest): AcpPermissionOutcome {
        val input = decisions.remove(request.toolCallId) ?: return AcpPermissionOutcome.Cancelled
        val args = request.toolCall.obj("args")
        val actual = request.toolCall.obj("rawInput") ?: args
        if (request.toolCall.str("name")?.let { it != "run_command" } == true || actual != input ||
            args != null && args != input || !current()
        ) {
            return AcpPermissionOutcome.Cancelled
        }
        val once = request.options.firstOrNull { it.kind == "allow_once" } ?: return AcpPermissionOutcome.Cancelled
        return AcpPermissionOutcome.Selected(once.optionId)
    }

    fun finished(id: String) {
        decisions.remove(id)
    }
}

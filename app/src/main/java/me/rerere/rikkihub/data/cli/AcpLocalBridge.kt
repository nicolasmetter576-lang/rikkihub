package me.rerere.rikkihub.data.cli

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
import me.rerere.rikkihub.data.ai.tools.BuiltinToolCatalog
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.model.Assistant
import kotlinx.serialization.json.intOrNull
import java.io.ByteArrayOutputStream
import java.io.Closeable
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
        override val execute: suspend (JsonObject) -> List<UIMessagePart>,
    ) : BridgeTool {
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
        val issued = ConcurrentHashMap<String, Pair<String, JsonObject>>()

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
        if (result.stopReason == "end_turn") {
            turn.prompt?.confirm(result.takeIf { turn.job.isActive && turn.calls.isEmpty() && turn.issued.isEmpty() })
        } else turn.prompt?.revoke()
        return turn.finish(result)
    }

    private val routes = java.util.concurrent.ConcurrentHashMap<String, Route>()
    private val hookRoutes = java.util.concurrent.ConcurrentHashMap<String, Route>()
    private val startedSessions = ConcurrentHashMap.newKeySet<String>()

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
            requireProbe = probe != null)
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
        Route(serverName, context).also { routes[it.id] = it }

    /** Hooks of the agent session [acpSessionId] are judged with [route]'s guard context. */
    fun bindHooks(acpSessionId: String, route: Route) {
        hookRoutes[acpSessionId] = route
    }

    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private var boundPort: Int = -1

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
        previous.job.cancel()
    }

    /** Revoke tools and history together. The process can still receive guard hooks while idle. */
    fun clearActiveTurn() {
        updateTurnContext(activeContext.idle())
    }

    suspend fun clearActiveTurnAndJoin() {
        val previous = activeTurn
        clearActiveTurn()
        withContext(NonCancellable) { previous.job.join() }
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

    private suspend fun handleHookPost(call: ApplicationCall) {
        val arrival = sequence.incrementAndGet()
        val receivedBy = activeTurn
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
        val sessionId = payload.str("conversationId")
        val route = sessionId?.let { hookRoutes[it] }
        val source = route?.turn ?: receivedBy
        val ctx = source.context.guardContext
        val event = payload.str("hookEventName") ?: payload.str("hook_event_name") ?: ""
        val bound = source.context.sessionId
        fun matchesTurn() = source.epoch < arrival && source.job.isActive && if (route == null) {
            source === activeTurn && (bound == null || !sessionId.isNullOrBlank() && sessionId == bound())
        } else source === route.turn && hookRoutes[sessionId] === route
        if (event == "RikkiHubProviderCheck") {
            call.respondJson(buildJsonObject { put("verified", true) })
            return
        }
        if (event == "RikkiHubPreflight") {
            val verified = route == null && ctx?.freehand == true && !source.context.allowExecution &&
                matchesTurn() && source.prompt?.receiveProbe(sessionId, payload.str("nonce")) == true
            call.respondJson(buildJsonObject { put("verified", verified) })
            return
        }
        if (ctx?.freehand == true && event == "SessionStart") {
            if (route == null && source === activeTurn && source.job.isActive && source.context.owner?.isActive == true &&
                !sessionId.isNullOrBlank() && bound?.invoke()?.let { it == sessionId } != false
            ) {
                // Legacy AGY can emit this before session/new returns. Match it only after binding the channel.
                if (!source.context.allowExecution) source.earlyStart = sessionId
                else source.prompt?.sessionStart(sessionId)
            }
            call.respondJson(JsonObject(emptyMap()))
            return
        }
        val prompt = source.prompt
        if (event == "PreInvocation" || event == "PreToolUse" || event == "PostToolUse") prompt?.noteAction()
        if (event == "PreToolUse" || event == "PostToolUse") prompt?.noteToolActivity()
        if (ctx?.freehand == true && event == "PreInvocation" &&
            (!matchesTurn() || !source.context.allowExecution || prompt != null && !prompt.preInvocation(sessionId))
        ) {
            call.respondJson(buildJsonObject { put("terminationBehavior", "terminate") })
            return
        }
        if (event == "PreToolUse" && prompt != null && !prompt.canExecute(sessionId)) {
            call.respondJson(buildJsonObject { put("decision", "deny"); put("reason", "本轮执行检查尚未完成。") })
            return
        }
        if (!matchesTurn() || !source.context.allowExecution && event != "SessionStart") {
            call.respondJson(if (event == "PreToolUse") buildJsonObject {
                put("decision", "deny")
                put("reason", "此调用不属于当前会话。")
            } else JsonObject(emptyMap()))
            return
        }
        if (source.context.recordContext[WorkRun]?.receivingParts == true) {
            call.respondJson(if (event == "PreToolUse") buildJsonObject {
                put("decision", "deny")
                put("reason", "正在接收资料，请等待最后一段再操作。")
            } else JsonObject(emptyMap()))
            return
        }
        if (event == "PreToolUse" && source.context.recordContext[WorkRun]?.continuingText == true) {
            call.respondJson(buildJsonObject { put("decision", "deny"); put("reason", "自动续写期间仅可接续正文。") })
            return
        }
        if (event == "PreToolUse" && source.context.recordContext[WorkRun]?.awaitingOriginal == true &&
            payload.obj("toolCall")?.str("name") != "read_file"
        ) {
            call.respondJson(buildJsonObject { put("decision", "deny"); put("reason", "请先完整读取本次转交的原文。") })
            return
        }
        val active = source.context.owner?.isActive == true
        source.intentions?.let { handoff ->
            if (active) call.respondJson(handoff.hook(event, payload, arrival))
            else call.respondJson(buildJsonObject { put("decision", "deny") })
            return
        }
        if (event == "PreInvocation" || event == "PostToolUse" || event == "Stop") {
            if (active && event == "PostToolUse" && ctx != null) {
                val work = source.context.recordContext[WorkRun]
                work?.files?.nativeResult(ctx, payload)
                work?.observeAgyRead(payload)
                payload.obj("toolCall")?.str("id")?.let { id ->
                    if (ctx.freehand && payload.obj("toolCall")?.str("name") == "run_command") {
                        source.context.afterCommand?.invoke(id, payload)
                    }
                    val ok = payload.str("error") == ""
                    work?.endNative(id, if (ok) WorkStage.PROCESSED else WorkStage.UNKNOWN)
                }
            }
            if (active && event == "PreInvocation" && (payload["invocationNum"] as? JsonPrimitive)?.intOrNull != 0 &&
                source.context.recordContext[WorkRun]?.pauseAtBoundary() == true && matchesTurn()
            ) source.handoff.waitCommitted()
            val terminate = active && source.handoff.hook(event, payload, arrival, source.calls.isEmpty())
            call.respondJson(buildJsonObject {
                if (terminate) put("terminationBehavior", "terminate")
            })
            return
        }
        val tools = source.context.exposedTools.filterValues { it.current() }
        val response = if (ctx == null) {
            buildJsonObject { if (event == "PreToolUse") put("decision", "allow") }
        } else withContext(Dispatchers.IO) {
            val allowed = ctx.allowedMcpToolNames - (source.context.exposedTools.keys - tools.keys)
            AgyGuardEvaluator.evaluateCurrent(payload, ctx.copy(allowedMcpToolNames = allowed), if (active) tools else emptyMap())
        }
        if (event == "PreToolUse" && response.str("decision") == "allow") {
            if (!matchesTurn()) {
                call.respondJson(buildJsonObject { put("decision", "deny"); put("reason", "本轮已结束。") })
                return
            }
            val tool = payload.obj("toolCall") ?: payload.obj("tool_call")
            val id = tool?.str("id")
            val input = tool?.obj("args") ?: payload.obj("toolInput") ?: payload.obj("tool_input")
            val native = tool?.str("name")
            if (ctx?.freehand == true && native == "run_command") {
                val authorize = source.context.beforeCommand
                val approved = active && !id.isNullOrBlank() && input != null &&
                    authorize != null && source.scope.async {
                        withTimeoutOrNull(300_000L) { authorize(id, input) } == true
                    }.await()
                if (!approved || !matchesTurn() || prompt?.canExecute(sessionId) == false) {
                    call.respondJson(buildJsonObject {
                        put("decision", "deny")
                        put("reason", "未获得本次命令的有效授权或无法保存执行记录，命令未执行。")
                    })
                    return
                }
            }
            val work = source.context.recordContext[WorkRun]
            if (active && work != null && native != null && native in nativeEffects) {
                val recorded = !id.isNullOrBlank() && input != null &&
                    work.beginNative(id, native, input, source.position(sessionId, id))
                if (!recorded || !matchesTurn()) {
                    call.respondJson(buildJsonObject { put("decision", "deny"); put("reason", "本次操作已失效或缺少可核对的标识。") })
                    return
                }
            }
            if (active) source.handoff.hook(event, payload, arrival, false)
            if (!id.isNullOrBlank() && input != null) {
                source.context.onPreToolUse?.invoke(id, input)
                val name = input.str("ToolName")
                val arguments = input.obj("Arguments")
                val entry = tools[name] as? BridgeTool.Native
                if (active && source.context.recordContext[WorkRun] != null && arguments != null && name != null &&
                    entry?.rawName in linkedOperations && input.str("ServerName") == ctx?.mcpServerName
                ) {
                    if (OPERATION in arguments || source.issued.putIfAbsent(id, name to arguments) != null) {
                        call.respondJson(buildJsonObject { put("decision", "deny"); put("reason", "操作标识冲突。") })
                        return
                    }
                    val stamped = JsonObject(arguments + (OPERATION to JsonPrimitive(id)))
                    call.respondJson(JsonObject(response + ("overwrite" to buildJsonObject { put("Arguments", stamped) })))
                    return
                }
            }
        }
        call.respondJson(response)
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
        turn.prompt?.noteToolActivity()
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
        val raw = params.obj("arguments") ?: JsonObject(emptyMap())
        val linked = target is BridgeTool.Native && target.rawName in linkedOperations && ctx.recordContext[WorkRun] != null
        val stamp = if (linked) raw.str(OPERATION) else null
        val args = if (stamp == null) raw else JsonObject(raw - OPERATION)
        if (linked && (stamp == null || !turn.issued.remove(stamp, requestedName to args))) {
            return toolError(id, "The dispatch could not be matched to an authorized invocation.")
        }
        suspend fun authorized(): Boolean = turn.job.isActive && matchesSession() && target.current() &&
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
        private val sequence = java.util.concurrent.atomic.AtomicLong()
        private const val OPERATION = "_rk_op"
        private val nativeEffects = setOf("write_file", "edit_file", "run_command")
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
            val primary = live.groupBy { it.serverKey() to it.tool.name }.mapValues { (_, entries) ->
                entries.minBy { it.serverId.toString() }
            }
            for (ext in live) {
                val sanitizedServer = ext.serverKey()
                var exposedName = "$EXTERNAL_PREFIX${sanitizedServer}__${ext.tool.name}"
                if (primary[sanitizedServer to ext.tool.name] !== ext || exposedName in usedNames) {
                    val shortId = ext.serverId.toString().take(8)
                    exposedName = "$EXTERNAL_PREFIX${sanitizedServer}_${shortId}__${ext.tool.name}"
                    var suffix = 2
                    while (exposedName in usedNames) {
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
        ): List<BridgeTool.ExternalMcp> = mcpManager.getLiveTools(assistant).map { policy ->
            val (serverId, serverName, tool) = policy
            BridgeTool.ExternalMcp(
                serverId = serverId,
                serverName = serverName,
                tool = tool,
                needsApproval = policy.needsApproval,
                authorization = policy.authorization,
                isCurrent = { mcpManager.findLiveToolPolicy(serverId, tool.name, assistant.id) == policy },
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
        val actual = request.toolCall.obj("rawInput") ?: request.toolCall.obj("args")
        if (request.toolCall.str("name")?.let { it != "run_command" } == true || actual != input || !current()) {
            return AcpPermissionOutcome.Cancelled
        }
        val once = request.options.firstOrNull { it.kind == "allow_once" } ?: return AcpPermissionOutcome.Cancelled
        return AcpPermissionOutcome.Selected(once.optionId)
    }

    fun finished(id: String) {
        decisions.remove(id)
    }
}

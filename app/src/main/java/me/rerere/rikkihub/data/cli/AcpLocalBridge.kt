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
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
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
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.mcp.McpManager
import me.rerere.rikkihub.data.ai.mcp.McpTool
import me.rerere.rikkihub.data.book.history.BookHistory
import me.rerere.rikkihub.data.book.history.HistorySource
import me.rerere.rikkihub.data.model.Assistant
import kotlinx.serialization.json.intOrNull
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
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
    /** Explicit [HistorySource] restored inside Ktor CIO coroutines (Codemode Contract C). */
    val historySource: HistorySource? = null,
)

/**
 * Process-scoped loopback HTTP bridge serving both:
 * - `POST /mcp` (MCP JSON-RPC for RikkiHub native tools + external MCP servers)
 * - `POST /hook` (deterministic `PreToolUse` / `SessionStart` guard callback from `guard.sh`)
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

    @Volatile
    private var activeContext: ActiveTurnContext = initialContext

    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private var boundPort: Int = -1

    val port: Int
        get() = boundPort.also { check(it > 0) { "AcpLocalBridge is not started" } }

    val mcpEndpointUrl: String
        get() = "http://127.0.0.1:$port/mcp"

    val hookEndpointUrl: String
        get() = "http://127.0.0.1:$port/hook"

    fun updateTurnContext(context: ActiveTurnContext) {
        activeContext = context
    }

    /** Clears per-turn [HistorySource] and turn key after a turn ends, keeping guard rules intact. */
    fun clearActiveTurn() {
        val prev = activeContext
        activeContext = prev.copy(
            historySource = null,
            guardContext = prev.guardContext?.copy(turnKey = null),
        )
    }

    /**
     * Authoritative approval check for `ChatService.askCliPermission`:
     * unknown or missing tools always fail closed (`true` = requires approval).
     */
    fun needsApproval(exposedName: String): Boolean =
        activeContext.exposedTools[exposedName]?.needsApproval ?: true

    fun exposedToolNames(): Set<String> = activeContext.exposedTools.keys

    /** Starts the loopback Ktor CIO server and resolves the bound ephemeral port. */
    suspend fun start(): AcpLocalBridge {
        if (server != null) return this
        val created = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            routing {
                post("/mcp") { handleMcpPost(call) }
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
    fun toAcpMcpServerJson(): JsonObject = buildJsonObject {
        put("type", "http")
        put("name", SERVER_NAME)
        put("url", mcpEndpointUrl)
        putJsonArray("headers") {
            add(
                buildJsonObject {
                    put("name", HttpHeaders.Authorization)
                    put("value", "Bearer $mcpToken")
                },
            )
        }
    }

    override fun close() {
        val running = server ?: return
        server = null
        boundPort = -1
        runCatching { running.stop(100, 500) }
    }

    private suspend fun handleHookPost(call: ApplicationCall) {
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
        val ctx = activeContext.guardContext
        val response = if (ctx == null) {
            val eventName = payload.str("hookEventName") ?: payload.str("hook_event_name") ?: ""
            if (eventName == "SessionStart") {
                JsonObject(emptyMap())
            } else {
                buildJsonObject { put("decision", "allow") }
            }
        } else {
            withContext(Dispatchers.IO) {
                AgyGuardEvaluator.evaluate(payload, ctx)
            }
        }
        call.respondJson(response)
    }

    private suspend fun handleMcpPost(call: ApplicationCall) {
        if (!isAuthorized(call.request.headers[HttpHeaders.Authorization], mcpTokenBytes)) {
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

        if (method.startsWith("notifications/") || id == null || id is JsonNull) {
            call.respond(HttpStatusCode.Accepted)
            return
        }

        val params = request.obj("params") ?: JsonObject(emptyMap())
        val responseId = id
        val response = when (method) {
            "initialize" -> handleInitialize(responseId, params)
            "tools/list" -> handleToolsList(responseId)
            "tools/call" -> handleToolsCall(responseId, params)
            else -> jsonRpcError(responseId, -32601, "Method not found: $method")
        }
        call.respondJson(response)
    }

    private fun handleInitialize(id: JsonElement, params: JsonObject): JsonObject {
        val protocolVersion = params.str("protocolVersion") ?: DEFAULT_MCP_PROTOCOL_VERSION
        return jsonRpcResult(
            id = id,
            result = buildJsonObject {
                put("protocolVersion", protocolVersion)
                putJsonObject("capabilities") {
                    putJsonObject("tools") {}
                }
                putJsonObject("serverInfo") {
                    put("name", SERVER_NAME)
                    put("version", SERVER_VERSION)
                }
            },
        )
    }

    private fun handleToolsList(id: JsonElement): JsonObject {
        val snapshot = activeContext.exposedTools
        val toolsArray = buildJsonArray {
            for ((exposedName, entry) in snapshot) {
                add(
                    buildJsonObject {
                        put("name", exposedName)
                        entry.description?.let { put("description", it) }
                        put("inputSchema", entry.inputSchema.toMcpInputSchema())
                    },
                )
            }
        }
        return jsonRpcResult(
            id = id,
            result = buildJsonObject {
                put("tools", toolsArray)
            },
        )
    }

    private suspend fun handleToolsCall(id: JsonElement, params: JsonObject): JsonObject {
        val ctx = activeContext
        val requestedName = params.str("name")
        val target = requestedName?.let { ctx.exposedTools[it] }
            ?: return jsonRpcError(id, -32602, "Unknown or disabled tool: $requestedName")

        val args = params.obj("arguments") ?: JsonObject(emptyMap())
        val parts = try {
            val source = ctx.historySource
            if (source != null) {
                withContext(BookHistory.sourceElement(source)) {
                    target.execute(args)
                }
            } else {
                target.execute(args)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return jsonRpcResult(
                id = id,
                result = buildJsonObject {
                    putJsonArray("content") {
                        add(
                            buildJsonObject {
                                put("type", "text")
                                put("text", e.message ?: e.javaClass.simpleName)
                            },
                        )
                    }
                    put("isError", true)
                },
            )
        }

        return jsonRpcResult(
            id = id,
            result = buildJsonObject {
                putJsonArray("content") {
                    for (part in parts) {
                        add(part.toMcpContent())
                    }
                }
                put("isError", false)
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
        respondText(
            text = payload.toString(),
            contentType = ContentType.Application.Json,
            status = HttpStatusCode.OK,
        )
    }

    companion object {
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

            for (ext in externalTools) {
                if (!ext.tool.enable) continue
                val sanitizedServer = ext.serverName
                    .replace(NON_IDENTIFIER_REGEX, "_")
                    .trim('_')
                    .ifEmpty { "server" }
                var exposedName = "$EXTERNAL_PREFIX${sanitizedServer}__${ext.tool.name}"
                if (exposedName in usedNames) {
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
        ): List<BridgeTool.ExternalMcp> = mcpManager.getAllAvailableTools(assistant).map { (serverId, serverName, tool) ->
            BridgeTool.ExternalMcp(
                serverId = serverId,
                serverName = serverName,
                tool = tool,
                needsApproval = tool.needsApproval,
                execute = { args -> mcpManager.callTool(serverId, tool.name, args) },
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
                execute = { args -> tool.execute(args) },
            )
        }

        /** Read-only `rk__history_read` tool mounted ONLY when Track 2 inline history truncated middle messages. */
        fun buildHistoryReadTool(entries: List<CliPrompts.TranscriptEntry>): BridgeTool.Native = BridgeTool.Native(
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
                },
                required = listOf("fromIndex", "toIndex"),
            ),
            needsApproval = false,
            execute = { args ->
                val from = (args["fromIndex"] as? JsonPrimitive)?.intOrNull ?: 1
                val to = (args["toIndex"] as? JsonPrimitive)?.intOrNull ?: entries.size
                val maxChars = (args["maxChars"] as? JsonPrimitive)?.intOrNull ?: 24_000
                listOf(UIMessagePart.Text(CliHistory.readTranscriptRange(entries, from, to, maxChars)))
            },
        )

        /**
         * Builds a compact one-line-per-tool cheat-sheet so custom `--agent` sessions (where `agy` loads
         * `rikkihub-mcp` lazily via `call_mcp_tool`) can invoke bridged tools in one step without reading schemas.
         */
        fun buildToolCheatSheet(exposedTools: Map<String, BridgeTool>): String {
            if (exposedTools.isEmpty()) return ""
            return buildString {
                appendLine("## RikkiHub Bridged Tools (`$SERVER_NAME`)")
                appendLine("Invoke these tools via `call_mcp_tool(ServerName=\"$SERVER_NAME\", ToolName=\"<name>\", Arguments={...})`:")
                for ((name, entry) in exposedTools) {
                    val schema = entry.inputSchema as? InputSchema.Obj
                    val required = schema?.required.orEmpty().toSet()
                    val params = schema?.properties?.keys?.joinToString(", ") { k ->
                        if (k in required) k else "$k?"
                    }.orEmpty()
                    val summary = entry.description
                        ?.lineSequence()
                        ?.firstOrNull { it.isNotBlank() }
                        ?.trim()
                        ?.take(80)
                        .orEmpty()
                    append("- `")
                    append(name)
                    append("(")
                    append(params)
                    append(")`")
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

        private fun UIMessagePart.toMcpContent(): JsonObject = buildJsonObject {
            put("type", "text")
            put(
                "text",
                when (this@toMcpContent) {
                    is UIMessagePart.Text -> text
                    is UIMessagePart.Image -> "[image: $url]"
                    is UIMessagePart.Document -> "[document: $fileName ($url)]"
                    is UIMessagePart.Audio -> "[audio: $url]"
                    is UIMessagePart.Video -> "[video: $url]"
                    else -> toString()
                },
            )
        }
    }
}

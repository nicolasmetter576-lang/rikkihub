package me.rerere.rikkihub.data.cli

import me.rerere.rikkihub.data.ai.TextContinuation
import me.rerere.rikkihub.service.WorkRun
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.TokenUsage
import me.rerere.rikkihub.service.ContextRun
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** What the agent declared in `initialize`. */
data class AcpAgentInfo(
    val name: String,
    val version: String,
    val loadSession: Boolean,
    val resume: Boolean,
    val close: Boolean,
    val imagePrompts: Boolean,
    val authMethods: List<AcpChoice>,
    /** agy's `_meta.antigravity.systemPrompt.append` extension. */
    val agySystemPromptAppend: Boolean,
    val mcpHttp: Boolean = false,
    val embeddedContext: Boolean = false,
    internal val compactOverride: String? = null,
    val audioPrompts: Boolean = false,
    val isBuiltInAgy: Boolean = agySystemPromptAppend || name.contains("Antigravity", ignoreCase = true),
    val explicitLoadSession: Boolean? = null,
    val explicitResume: Boolean? = null,
) {
    val canLoadSession: Boolean
        get() = loadSession || (isBuiltInAgy && explicitLoadSession != false)

    internal fun compactThreshold(window: Long? = null): Int? {
        val setting = compactOverride ?: return null
        // Earlier agy releases accept the variable in the terminal but ignore it in ACP.
        val parts = version.substringBefore('-').split('.').map { it.toIntOrNull() ?: return null }
        if (parts.size != 3) return null
        val (major, minor, patch) = parts
        if (major < 1 || major == 1 && (minor < 5 || minor == 5 && patch < 32)) return null
        val capacity = window?.takeIf { it in 1..Int.MAX_VALUE }?.toInt() ?: 1_048_576
        val tokens = CliAgent.parseAgyCompactThreshold(setting, capacity) ?: return null
        // On the 1M window, agy reserves 65,536 tokens for generation even at a 100% override.
        return if (capacity == 1_048_576) tokens.coerceAtMost(capacity - 65_536) else tokens
    }
}

@Serializable
data class AcpChoice(val id: String, val name: String, val description: String? = null)

/** An ACP `select` session config option (model, thinking level, mode, …). */
@Serializable
data class AcpConfigOption(
    val id: String,
    val name: String,
    val category: String?,
    val currentValue: String,
    val options: List<AcpChoice>,
)

data class AcpCommand(val name: String, val description: String, val inputHint: String? = null)

/**
 * Session state the agent reports outside the transcript. [configOptions] is the standard ACP
 * surface; [models]/[modes] are the older one, used only when an agent offers no config options.
 */
data class AcpRuntimeInfo(
    val configOptions: List<AcpConfigOption> = emptyList(),
    val models: List<AcpChoice> = emptyList(),
    val currentModelId: String? = null,
    val modes: List<AcpChoice> = emptyList(),
    val currentModeId: String? = null,
    val commands: List<AcpCommand> = emptyList(),
    val usedTokens: Long? = null,
    val contextTokens: Long? = null,
    val title: String? = null,
    val commandsReady: Boolean = commands.isNotEmpty(),
) {
    val hasCatalogChoices: Boolean
        get() = configOptions.isNotEmpty() || models.isNotEmpty() || modes.isNotEmpty()

    internal val hasModelCatalog: Boolean
        get() = models.isNotEmpty() || configOptions.any {
            (it.id == "model" || it.category == "model") && (it.currentValue.isNotBlank() || it.options.isNotEmpty())
        }

    val effectiveModelId: String?
        get() = configOptions.firstOrNull { it.category == "model" }?.currentValue?.takeIf { it.isNotBlank() }
            ?: currentModelId

    internal fun matchesModel(id: String): Boolean {
        val family = configOptions.firstOrNull { it.category == "model" }?.currentValue ?: return currentModelId == id
        val level = configOptions.firstOrNull { it.category == "thought_level" }?.currentValue
        // AGY also advertises explicit variants in its legacy models list.
        return id == family || level != null && models.any { it.id == id && it.id == "$family-$level" }
    }

    val currentModelName: String? get() = currentName("model", models, currentModelId)
    val currentModeName: String? get() = currentName("mode", modes, currentModeId)

    private fun currentName(category: String, choices: List<AcpChoice>, currentId: String?): String? =
        configOptions.firstOrNull { it.category == category }
            ?.let { option -> option.options.firstOrNull { it.id == option.currentValue }?.name }
            ?: choices.firstOrNull { it.id == currentId }?.name
}

data class AcpPermissionOption(val optionId: String, val name: String, val kind: String)

data class AcpPermissionRequest(
    val toolCallId: String,
    val toolCall: JsonObject,
    val options: List<AcpPermissionOption>,
)

sealed interface AcpPermissionOutcome {
    data class Selected(val optionId: String) : AcpPermissionOutcome
    data object Cancelled : AcpPermissionOutcome
}

sealed interface AcpOpenResult {
    val sessionId: String

    data class Resumed(override val sessionId: String) : AcpOpenResult

    /** A new session; [previousLost] = a saved session id could not be resumed or loaded. */
    data class Created(override val sessionId: String, val previousLost: Boolean) : AcpOpenResult
}

data class AcpPromptResult(
    val stopReason: String,
    val usage: JsonObject?,
    val hasExplicitStopReason: Boolean = true,
    val parked: Boolean = false,
    val handoffUncertain: Boolean = false,
) {
    /** The turn's token counts as the agent reported them; null when it reported none. */
    fun tokenUsage(): TokenUsage? = usage?.let { usage ->
        fun count(key: String) = (usage[key] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
        TokenUsage(
            promptTokens = count("inputTokens"),
            completionTokens = count("outputTokens"),
            cachedTokens = count("cachedReadTokens"),
            totalTokens = count("totalTokens"),
        )
    }
}

/** A session [AcpSession.open] opened or reopened, and how. */
data class AcpOpened(val channel: AcpSession.Channel, val result: AcpOpenResult)

/**
 * One ACP agent process: handshake and the sessions opened in it ([open]), each a [Channel] with
 * its own prompt turns, updates, permission requests and settings. Updates and permission requests
 * are routed by their `sessionId`; ones for sessions without a channel are dropped (answered
 * `cancelled`). [closeProcess] tells the process to go away (stdin EOF, then signals).
 */
class AcpSession(
    stdout: InputStream,
    stdin: OutputStream,
    stderr: InputStream,
    private val scope: CoroutineScope,
    private val closeProcess: () -> Unit,
) {
    private class Turn(
        val onUpdate: (JsonObject) -> Unit,
        val onPermission: suspend (AcpPermissionRequest) -> AcpPermissionOutcome,
        val record: ContextRun?,
        val providerUsage: ((JsonObject) -> Unit)?,
    ) {
        val scope = CoroutineScope(SupervisorJob())
        @Volatile var internalError = false
        private var sawErrorLine = false
        private var sawOtherLine = false
        private var lineBuf = ""

        fun resetMessageSegment() {
            sawErrorLine = false
            sawOtherLine = false
            lineBuf = ""
            internalError = false
        }

        fun observeMessage(text: String) {
            if (text.isEmpty()) return
            lineBuf += text
            var nl = lineBuf.indexOf('\n')
            while (nl >= 0) {
                val line = lineBuf.substring(0, nl)
                lineBuf = lineBuf.substring(nl + 1)
                if (line.isNotBlank()) {
                    if (line.hasAgyExecutorError()) sawErrorLine = true else sawOtherLine = true
                }
                nl = lineBuf.indexOf('\n')
            }
            val tail = lineBuf
            if (tail.isNotBlank()) {
                when {
                    tail.hasAgyExecutorError() -> internalError = !sawOtherLine
                    tail.endingAgyErrorPrefix().isNotEmpty() -> internalError = sawErrorLine && !sawOtherLine
                    else -> {
                        sawOtherLine = true
                        internalError = false
                    }
                }
            } else {
                internalError = sawErrorLine && !sawOtherLine
            }
        }
    }

    private val client = AcpClient(
        input = stdout,
        output = stdin,
        stderr = stderr,
        scope = scope,
        onRequest = ::onRequest,
        onNotification = ::onNotification,
    )

    private val channels = ConcurrentHashMap<String, Channel>()

    private val connectionId = kotlin.uuid.Uuid.random().toString()
    lateinit var agent: AcpAgentInfo
        private set

    val closed get() = client.closed
    val isClosed: Boolean get() = client.isClosed

    fun stderrTail(): String = client.stderrTail()

    /** The open session [id], if it has a channel. */
    fun channel(id: String): Channel? = channels[id]?.takeUnless { it.verifyingRevision }

    suspend fun initialize(
        advertiseCompaction: Boolean = false,
        compactOverride: String? = null,
        isBuiltInAgy: Boolean = false,
    ): AcpAgentInfo {
        client.start()
        val result = client.request("initialize", buildJsonObject {
            put("protocolVersion", 1)
            putJsonObject("clientCapabilities") {
                if (advertiseCompaction) putJsonObject("session") { putJsonObject("compaction") {} }
            }
        }) as JsonObject
        val capabilities = result.obj("agentCapabilities")
        val sessionCapabilities = capabilities?.obj("sessionCapabilities") ?: capabilities?.obj("session_capabilities")
        val agySystemPromptAppend = capabilities?.obj("_meta")?.obj("antigravity")?.obj("systemPrompt")
            ?.get("append") == JsonPrimitive(true)
        val rawName = result.obj("agentInfo")?.str("name").orEmpty()
        val resolvedBuiltInAgy = isBuiltInAgy || agySystemPromptAppend || rawName.contains("Antigravity", ignoreCase = true)
        val explicitLoad = (capabilities?.get("loadSession") ?: capabilities?.get("load_session") ?: sessionCapabilities?.get("load"))
            ?.let { it as? JsonPrimitive }?.contentOrNull?.toBooleanStrictOrNull()
        val hasLoadCap = explicitLoad ?: (sessionCapabilities?.containsKey("load") == true)
        val explicitResume = (sessionCapabilities?.get("resume") as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()
        val hasResumeCap = explicitResume ?: (sessionCapabilities?.containsKey("resume") == true)
        val explicitMcpHttp = ((capabilities?.obj("mcpCapabilities") ?: capabilities?.obj("mcp_capabilities"))?.get("http") as? JsonPrimitive)
            ?.contentOrNull?.toBooleanStrictOrNull()
        agent = AcpAgentInfo(
            name = rawName,
            version = result.obj("agentInfo")?.str("version").orEmpty(),
            loadSession = hasLoadCap,
            resume = hasResumeCap,
            close = sessionCapabilities?.containsKey("close") == true,
            embeddedContext = capabilities?.obj("promptCapabilities")?.get("embeddedContext") == JsonPrimitive(true),
            audioPrompts = capabilities?.obj("promptCapabilities")?.get("audio") == JsonPrimitive(true),
            imagePrompts = capabilities?.obj("promptCapabilities")?.get("image") == JsonPrimitive(true),
            authMethods = result.arr("authMethods").mapNotNull { method ->
                val obj = method as? JsonObject ?: return@mapNotNull null
                AcpChoice(obj.str("id") ?: return@mapNotNull null, obj.str("name").orEmpty(), obj.str("description"))
            },
            agySystemPromptAppend = agySystemPromptAppend,
            compactOverride = compactOverride?.takeIf { advertiseCompaction && CliAgent.parseAgyCompactThreshold(it) != null },
            // Built-in agy supports HTTP mcpServers even when initialize omits mcpCapabilities.http or systemPrompt.append.
            mcpHttp = explicitMcpHttp ?: resolvedBuiltInAgy,
            isBuiltInAgy = resolvedBuiltInAgy,
            explicitLoadSession = explicitLoad,
            explicitResume = explicitResume,
        )
        return agent
    }

    suspend fun authenticate(methodId: String) {
        client.request("authenticate", buildJsonObject { put("methodId", methodId) })
    }

    /**
     * Opens a session. A saved id is resumed when the agent supports it (no replay; an unknown id is
     * an error). Otherwise it is loaded, ignoring the replayed history, and a replay without any user
     * message counts as lost: agy "loads" unknown ids as empty sessions. A lost or missing id becomes
     * a new session carrying [newSessionMeta]. [reopenMeta] is sent with resume/load: agy keeps the
     * appended system prompt of a resumed session only when it is sent again. Auth errors propagate.
     */
    suspend fun open(
        savedSessionId: String?,
        cwd: String,
        newSessionMeta: JsonObject?,
        mcpServers: JsonArray = JsonArray(emptyList()),
        reopenMeta: JsonObject? = null,
    ): AcpOpened {
        if (savedSessionId != null) {
            tryReopen(savedSessionId, cwd, mcpServers, reopenMeta)?.let { return it }
        }
        // Register on the reader before the next frame: the command list can immediately follow the response.
        val registration = Any()
        var created: Channel? = null
        var aborted = false
        try {
            requestWithMetaFallback(
                method = "session/new",
                meta = newSessionMeta,
                buildParams = { includeMeta ->
                    buildJsonObject {
                        put("cwd", cwd)
                        put("mcpServers", mcpServers)
                        if (includeMeta && newSessionMeta != null) put("_meta", newSessionMeta)
                    }
                },
            ) { value ->
                val result = value as? JsonObject
                val id = result?.str("sessionId")?.takeIf { it.isNotBlank() }
                    ?: throw AcpException(AcpException.INTERNAL_ERROR, "session/new returned no sessionId")
                val channel = Channel(id, newSessionMeta, cwd, mcpServers)
                channel.applySessionState(result)
                synchronized(registration) {
                    if (!aborted) {
                        if (channels.putIfAbsent(id, channel) != null) {
                            throw AcpException(AcpException.INTERNAL_ERROR, "session/new returned an active sessionId")
                        }
                        created = channel
                    }
                }
            }
            val channel = checkNotNull(created)
            return AcpOpened(channel, AcpOpenResult.Created(channel.sessionId, previousLost = savedSessionId != null))
        } catch (error: Throwable) {
            synchronized(registration) {
                aborted = true
                created?.let { channels.remove(it.sessionId, it) }
            }
            throw error
        }
    }

    /** Fork an existing native session into a distinct session ID preserving its full prefix. */
    internal suspend fun fork(
        sourceSessionId: String,
        cwd: String,
        mcpServers: JsonArray = JsonArray(emptyList()),
        meta: JsonObject? = null,
    ): AcpOpened {
        check(sourceSessionId.isNotBlank())
        val registration = Any()
        var forked: Channel? = null
        var aborted = false
        try {
            requestWithMetaFallback(
                method = "session/fork",
                meta = meta,
                buildParams = { includeMeta ->
                    buildJsonObject {
                        put("sessionId", sourceSessionId)
                        put("cwd", cwd)
                        put("mcpServers", mcpServers)
                        if (includeMeta && meta != null) put("_meta", meta)
                    }
                },
            ) { value ->
                val result = value as? JsonObject
                val id = result?.str("sessionId")?.takeIf { it.isNotBlank() && it != sourceSessionId }
                    ?: throw AcpException(AcpException.INTERNAL_ERROR, "session/fork returned no new sessionId")
                val channel = Channel(id, meta, cwd, mcpServers, reopened = true)
                channel.applySessionState(result)
                synchronized(registration) {
                    if (!aborted) {
                        if (channels.putIfAbsent(id, channel) != null) {
                            throw AcpException(AcpException.INTERNAL_ERROR, "session/fork returned an active sessionId")
                        }
                        forked = channel
                    }
                }
            }
            val channel = checkNotNull(forked)
            return AcpOpened(channel, AcpOpenResult.Resumed(channel.sessionId))
        } catch (error: Throwable) {
            synchronized(registration) {
                aborted = true
                forked?.let { channels.remove(it.sessionId, it) }
            }
            throw error
        }
    }

    /** A revised history must be replayed by its original channel before a new prompt can be written. */
    suspend fun openRevised(
        id: String,
        cwd: String,
        mcpServers: JsonArray,
        meta: JsonObject?,
        expected: List<Pair<Boolean, String>>?,
        allowAdditional: Boolean = false,
    ): AcpOpened = openRevised(
        id, cwd, mcpServers, meta,
        AgyRevisionStore.Replay.plain(checkNotNull(expected) { "原会话缺少已核验的历史，本轮未发送。" }),
        allowAdditional,
    )

    internal suspend fun openRevised(
        id: String,
        cwd: String,
        mcpServers: JsonArray,
        meta: JsonObject?,
        expected: AgyRevisionStore.Replay,
        allowAdditional: Boolean = false,
        verifyCatalog: suspend () -> Unit = {},
    ): AcpOpened {
        check(id.isNotBlank() && agent.canLoadSession) {
            "此版本的 Antigravity 无法核实修改后的历史。"
        }
        var replay = RevisedReplay(expected, allowAdditional)
        val channel = Channel(id, meta, cwd, mcpServers, reopened = true)
        channel.verifyingRevision = true
        channel.receiveReplay = { replay.observe(it) }
        check(channels.putIfAbsent(id, channel) == null) { "原会话仍在使用，请等待当前操作完成。" }
        try {
            requestWithMetaFallback(
                method = "session/load",
                meta = meta,
                onRetryWithoutMeta = {
                    replay = RevisedReplay(expected, allowAdditional)
                    channel.receiveReplay = { replay.observe(it) }
                },
                buildParams = { includeMeta ->
                    buildJsonObject {
                        put("sessionId", id)
                        put("cwd", cwd)
                        put("mcpServers", mcpServers)
                        if (includeMeta && meta != null) put("_meta", meta)
                    }
                },
            ) { result ->
                // Runs on the ordered reader. Later live updates cannot complete a short replay.
                channel.receiveReplay = null
                check(result is JsonObject && result.str("sessionId") == id && replay.matches()) {
                    "Antigravity 返回的历史与当前选择不一致，本轮未发送。"
                }
                channel.restoreState(result)
            }
            verifyCatalog()
            currentCoroutineContext().ensureActive()
            channel.verifyingRevision = false
            check(channel.isOpen) { "原会话已关闭，本轮未发送。" }
            return AcpOpened(channel, AcpOpenResult.Resumed(id))
        } catch (error: Throwable) {
            if (channels.remove(id, channel) && channel.receiveReplay == null) {
                withContext(NonCancellable) { releaseSession(id) }
            }
            throw error
        } finally {
            channel.receiveReplay = null
        }
    }

    private class RevisedReplay(history: AgyRevisionStore.Replay, allowAdditional: Boolean) {
        private val diagnostics = history.diagnosticIds
        private val continuation = history.mediaContinuation.takeIf { allowAdditional }
        private val expected = if (continuation == null) history.text else history.text + continuation
        private val requireUser = allowAdditional && continuation == null
        private var index = 0
        private var offset = 0
        private var messageId: String? = null
        private var appendedUser = false
        private var invalid = allowAdditional && history.hasAdditionalUser == false

        // Session loading never grants execution. Historical cards, plans and thoughts have no
        // one-to-one relationship with user-visible chunks across versions.
        fun observe(update: JsonObject) {
            if (invalid || appendedUser) return
            val assistant = when (update.str("sessionUpdate")) {
                "user_message_chunk" -> false
                "agent_message_chunk" -> true
                else -> return
            }
            val partId = update.str("messageId")
            if (assistant && partId != null && partId in diagnostics) return
            val content = update.obj("content")
            val text = content?.str("text")
            if (requireUser && index == expected.size) {
                // A second assistant chunk could extend the last sealed answer.
                appendedUser = !assistant && when (content?.str("type")) {
                    "text" -> text?.hasVisibleAgyText() == true
                    "image", "audio" -> !content.str("data").isNullOrBlank()
                    "resource" -> !content.obj("resource")?.str("uri").isNullOrBlank()
                    "resource_link" -> !content.str("uri").isNullOrBlank()
                    else -> false
                }
                invalid = assistant && content?.str("type") == "text" && !text.isNullOrEmpty()
                return
            }
            if (content?.str("type") != "text" || text == "") return
            val entry = expected.getOrNull(index)
            if (text == null || entry == null || entry.first != assistant ||
                offset > 0 && messageId != partId || !entry.second.startsWith(text, offset)
            ) {
                invalid = true
                return
            }
            messageId = partId
            offset += text.length
            if (offset == entry.second.length) {
                index++
                offset = 0
                messageId = null
            }
        }

        fun matches(): Boolean = !invalid && index == expected.size && offset == 0 && (!requireUser || appendedUser)
    }

    private suspend fun requestWithMetaFallback(
        method: String,
        meta: JsonObject?,
        onRetryWithoutMeta: () -> Unit = {},
        buildParams: (Boolean) -> JsonObject,
        onResult: (JsonElement) -> Unit,
    ) {
        try {
            client.request(method, buildParams(true), beforeResume = onResult)
        } catch (error: AcpException) {
            if (agent.isBuiltInAgy && meta != null && !agent.agySystemPromptAppend &&
                classifyAcpError(error) == AcpErrorKind.PROTOCOL_REJECTED &&
                error.code == AcpException.INVALID_PARAMS
            ) {
                onRetryWithoutMeta()
                client.request(method, buildParams(false), beforeResume = onResult)
            } else {
                throw error
            }
        }
    }

    internal suspend fun tryReopen(
        id: String,
        cwd: String,
        mcpServers: JsonArray,
        meta: JsonObject?,
    ): AcpOpened? {
        fun buildParams(includeMeta: Boolean) = buildJsonObject {
            put("sessionId", id)
            put("cwd", cwd)
            put("mcpServers", mcpServers)
            if (includeMeta && meta != null) put("_meta", meta)
        }
        val canTryResume = agent.resume || (agent.isBuiltInAgy && !agent.loadSession && agent.explicitResume != false)
        val canTryLoad = agent.canLoadSession
        if (!canTryResume && !canTryLoad) return null
        // Registered before the request so updates sent while reopening (a load's replay) reach it.
        val channel = Channel(id, meta, cwd, mcpServers, reopened = true)
        val restored = AcpOpened(channel, AcpOpenResult.Resumed(id))
        if (channels.putIfAbsent(id, channel) != null) {
            throw AcpException(AcpException.INTERNAL_ERROR, "session already open")
        }
        var resumeFailedAsMissingOrUnsupported = false
        try {
            if (canTryResume) {
                try {
                    requestWithMetaFallback("session/resume", meta, buildParams = ::buildParams) {
                        channel.restoreState(it as? JsonObject)
                    }
                    return restored
                } catch (error: AcpException) {
                    val kind = classifyAcpError(error)
                    if (kind == AcpErrorKind.AUTH_REQUIRED || !agent.isBuiltInAgy || !canTryLoad) throw error
                    if (error.code == AcpException.METHOD_NOT_FOUND || kind == AcpErrorKind.SESSION_NOT_FOUND) {
                        resumeFailedAsMissingOrUnsupported = true
                    }
                    // Antigravity can reject resume while the native session is still loadable.
                }
            }
            if (!canTryLoad) {
                channels.remove(id, channel)
                return null
            }
            channel.replayHadHistory = false
            requestWithMetaFallback(
                method = "session/load",
                meta = meta,
                onRetryWithoutMeta = { channel.replayHadHistory = false },
                buildParams = ::buildParams,
            ) { channel.restoreState(it as? JsonObject) }
            if (!channel.replayHadHistory) {
                channels.remove(id, channel)
                return null
            }
            return restored
        } catch (error: Throwable) {
            channels.remove(id, channel)
            if (error !is AcpException) throw error
            val kind = classifyAcpError(error)
            if (kind == AcpErrorKind.AUTH_REQUIRED) throw error
            if (!agent.isBuiltInAgy) return null
            if (kind == AcpErrorKind.SESSION_NOT_FOUND) return null
            if (error.code == AcpException.METHOD_NOT_FOUND && (resumeFailedAsMissingOrUnsupported || !canTryResume)) return null
            throw error
        }
    }

    /**
     * Stops listening to session [id] if it has a channel and, best effort, tells the agent it may
     * drop it (prompt changed, conversation reset); also for ids opened by an earlier process.
     */
    suspend fun closeSession(id: String) {
        channels.remove(id)?.cancelTurn()
        releaseSession(id)
    }

    private suspend fun releaseSession(id: String) {
        if (agent.close) withTimeoutOrNull(CANCEL_WAIT_MS) {
            runCatching { client.request("session/close", buildJsonObject { put("sessionId", id) }) }
        }
    }

    fun close() {
        channels.values.forEach { it.cancelTurn() }
        closeProcess()
    }

    /** True once the agent's stdout and stderr have both ended (after [close] or a crash). */
    suspend fun awaitReaders() = client.awaitReaders()

    private suspend fun onRequest(method: String, params: JsonObject): JsonElement {
        if (method != "session/request_permission") {
            throw AcpException(AcpException.METHOD_NOT_FOUND, "Method not supported: $method")
        }
        val request = AcpPermissionRequest(
            toolCallId = params.obj("toolCall")?.str("toolCallId").orEmpty(),
            toolCall = params.obj("toolCall") ?: JsonObject(emptyMap()),
            options = params.arr("options").mapNotNull { option ->
                val obj = option as? JsonObject ?: return@mapNotNull null
                AcpPermissionOption(obj.str("optionId") ?: return@mapNotNull null, obj.str("name").orEmpty(), obj.str("kind").orEmpty())
            },
        )
        val outcome = params.str("sessionId")?.let { channels[it] }?.askPermission(request) ?: AcpPermissionOutcome.Cancelled
        return buildJsonObject {
            putJsonObject("outcome") {
                when (outcome) {
                    is AcpPermissionOutcome.Selected -> {
                        put("outcome", "selected")
                        put("optionId", outcome.optionId)
                    }
                    AcpPermissionOutcome.Cancelled -> put("outcome", "cancelled")
                }
            }
        }
    }

    private fun onNotification(method: String, params: JsonObject) {
        if (method != "session/update") return
        val channel = params.str("sessionId")?.let { channels[it] } ?: return
        channel.onUpdate(params.obj("update") ?: return)
    }

    /** One session of this process. */
    inner class Channel internal constructor(
        val sessionId: String,
        meta: JsonObject? = null,
        internal val cwd: String = "",
        mcpServers: JsonArray = JsonArray(emptyList()),
        internal val reopened: Boolean = false,
    ) {
        internal val mcpName = (mcpServers.singleOrNull() as? JsonObject)?.str("name")
        internal var recordedProfile: AgyReconstruction.Profile? = null
        internal val systemAppend = meta?.obj("antigravity")?.obj("systemPrompt")?.str("append")
        @Volatile internal var lastPromptUsed: Long? = null
            private set
        @Volatile private var turn: Turn? = null
        internal val commandChannel = kotlin.uuid.Uuid.random().toString()
        @Volatile internal var runningCommands = false
        @Volatile internal var onBackgroundUpdate: ((JsonObject) -> Unit)? = null
        @Volatile internal var replayHadHistory = false
        @Volatile internal var verifyingRevision = false
        @Volatile internal var receiveReplay: ((JsonObject) -> Unit)? = null
        @Volatile internal var compacted = false
            private set
        @Volatile private var configEpoch = 0L

        internal fun restoreState(result: JsonObject?) {
            val returned = result?.str("sessionId")
            check(returned == null || returned == sessionId) { "Restored a different ACP session" }
            applySessionState(result)
        }

        private val _runtime = MutableStateFlow(AcpRuntimeInfo())
        val runtime: StateFlow<AcpRuntimeInfo> = _runtime.asStateFlow()
        private val openedAt = TimeSource.Monotonic.markNow()

        /** Only command routing waits, sharing a single deadline with startup and model selection. */
        suspend fun awaitCommands(): AcpRuntimeInfo {
            val current = runtime.value
            if (current.commandsReady || !isOpen) return current
            return withTimeoutOrNull(300.milliseconds - openedAt.elapsedNow()) {
                runtime.first { it.commandsReady }
            } ?: runtime.value
        }

        val agent: AcpAgentInfo get() = this@AcpSession.agent

        /** False once [close]d or given up after a cancel the agent did not answer. */
        val isOpen: Boolean get() = !verifyingRevision && channels[sessionId] === this && !isClosed

        /**
         * One prompt turn. Updates of this session go to [onUpdate] (the user-message echo is dropped)
         * until the turn ends; permission requests go to [onPermission]. Cancelling the caller answers
         * open permission requests with `cancelled`, sends `session/cancel` and waits up to
         * [CANCEL_WAIT_MS] for the agent to end the turn. If it does not, this channel is given up
         * (later updates of the session are dropped), and the process is closed unless another
         * session of it is in a turn.
         */
        suspend fun prompt(
            blocks: List<JsonObject>,
            onUpdate: (JsonObject) -> Unit,
            onCancel: () -> Unit = {},
            onCancelSettled: (String?) -> Unit = {},
            onPermission: suspend (AcpPermissionRequest) -> AcpPermissionOutcome,
        ): AcpPromptResult {
            val work = currentCoroutineContext()[WorkRun]
            if (work != null && work.deliveryParts.isNotEmpty() &&
                blocks.any { it.obj("resource")?.str("uri") == work.resourceUri }
            ) {
                work.receivingParts = true
                try {
                    for (part in work.deliveryParts) {
                        val result = promptTurn(listOf(part), {}, onCancel, onCancelSettled = onCancelSettled) { AcpPermissionOutcome.Cancelled }
                        check(result.hasExplicitStopReason && result.stopReason == "end_turn") {
                            "资料尚未全部送达，原稿已保留。"
                        }
                        currentCoroutineContext()[FreehandPrompt]?.nextPart(sessionId)
                        currentCoroutineContext()[AgyRevisionSend]?.nextDeliveryPart(sessionId)
                    }
                } finally {
                    work.receivingParts = false
                }
            }
            if (work == null || !work.config.autoContinue || !agent.embeddedContext) {
                return promptTurn(blocks, onUpdate, onCancel, onCancelSettled = onCancelSettled, onPermission = onPermission)
            }

            val draft = StringBuilder()
            val unsafe = AtomicBoolean()
            fun collect(update: JsonObject, target: StringBuilder) {
                when (update.str("sessionUpdate")) {
                    "agent_message_chunk" -> {
                        val block = update.obj("content")
                        val text = block?.str("text")
                        if (block?.str("type") == "text" && text != null) target.append(text) else unsafe.set(true)
                    }
                    "agent_thought_chunk" -> Unit
                    else -> unsafe.set(true)
                }
            }
            var last = promptTurn(blocks, { update ->
                collect(update, draft)
                onUpdate(update)
            }, onCancel, onCancelSettled = onCancelSettled) {
                unsafe.set(true)
                onPermission(it)
            }
            var total = last.usage
            val record = currentCoroutineContext()[ContextRun]
            while (last.hasExplicitStopReason && last.stopReason == "max_tokens" && !unsafe.get() && !work.waiting) {
                val original = draft.toString()
                val boundary = TextContinuation.forAgy(
                    original, last.stopReason, last.tokenUsage(), null, runtime.value.contextTokens, lastPromptUsed,
                ) ?: break
                currentCoroutineContext().ensureActive()
                if (!work.mayContinueText()) break
                work.checkpoint(original)
                val material = buildJsonObject {
                    put("source", "RikkiHub")
                    put("type", "continue_truncated_text")
                    put("task", work.task.id)
                    put("instruction", boundary.instruction)
                    put("anchor", boundary.anchor)
                }
                val resource = buildJsonObject {
                    put("type", "resource")
                    putJsonObject("resource") {
                        put("uri", "rikkihub://work/${work.task.id}/continuation")
                        put("mimeType", "application/json")
                        put("text", material.toString())
                    }
                }
                val candidate = StringBuilder()
                val next = try {
                    work.continuingText = true
                    currentCoroutineContext()[AgyRevisionSend]?.continueText(sessionId, boundary.anchor)
                    currentCoroutineContext()[FreehandPrompt]?.nextPart(sessionId)
                    promptTurn(listOf(resource), { collect(it, candidate) }, onCancel) {
                        unsafe.set(true)
                        AcpPermissionOutcome.Cancelled
                    }
                } catch (failure: Throwable) {
                    if (candidate.isNotBlank()) withContext(NonCancellable) { work.keepContinuation(candidate.toString()) }
                    throw failure
                } finally {
                    work.continuingText = work.resumedText != null
                }
                total = next.usage?.let { extra ->
                    val previous = total
                    JsonObject(extra + buildJsonObject {
                        for (key in listOf("inputTokens", "outputTokens", "cachedReadTokens", "totalTokens")) {
                            val increment = extra.long(key) ?: continue
                            put(key, (previous?.long(key) ?: 0L) + increment)
                        }
                    })
                } ?: total
                if (next.stopReason == "cancelled") {
                    if (candidate.isNotBlank()) work.keepContinuation(candidate.toString())
                    return next.copy(usage = total)
                }
                val suffix = if (unsafe.get() || !next.hasExplicitStopReason) null
                    else boundary.continuedText(candidate.toString(), next.stopReason)
                if (suffix == null) {
                    if (candidate.isNotBlank()) work.keepContinuation(candidate.toString())
                    record?.add("status", "续写衔接待核实", "保留原稿，未合并本次输出。", "continuation", failed = true)
                    break
                }
                currentCoroutineContext().ensureActive()
                draft.append(suffix)
                onUpdate(buildJsonObject {
                    put("sessionUpdate", "agent_message_chunk")
                    putJsonObject("content") { put("type", "text"); put("text", suffix) }
                })
                last = next
            }
            return last.copy(usage = total)
        }

        internal suspend fun providerPrompt(
            blocks: List<JsonObject>,
            onUpdate: (JsonObject) -> Unit,
            onUsage: (JsonObject) -> Unit,
            onPermission: suspend (AcpPermissionRequest) -> AcpPermissionOutcome,
        ) = promptTurn(blocks, onUpdate, {}, onUsage, onPermission = onPermission)

        private suspend fun promptTurn(
            blocks: List<JsonObject>,
            onUpdate: (JsonObject) -> Unit,
            onCancel: () -> Unit,
            providerUsage: ((JsonObject) -> Unit)? = null,
            onCancelSettled: (String?) -> Unit = {},
            onPermission: suspend (AcpPermissionRequest) -> AcpPermissionOutcome,
        ): AcpPromptResult {
            check(isOpen) { "ACP session $sessionId is not open" }
            check(turn == null) { "A prompt is already active on this channel" }
            check(agent.embeddedContext || blocks.none { it.str("type") == "resource" }) {
                "当前 CLI 未声明支持嵌入资料。成果已保留。"
            }
            val record = currentCoroutineContext()[ContextRun]?.takeIf { providerUsage == null && (it.source == "agy" || it.source == "cli") }
            val current = Turn(onUpdate, onPermission, record?.takeIf { it.source == "agy" }, providerUsage)
            lastPromptUsed = null
            compacted = false
            turn = current
            try {
                val params = buildJsonObject {
                    put("sessionId", sessionId)
                    put("prompt", JsonArray(blocks))
                }
                record?.add("acp", "交给 CLI 的原文", params.toString(), "session/prompt")
                // Once the write starts, retain its response even if cancellation races the IO dispatcher.
                currentCoroutineContext().ensureActive()
                val work = currentCoroutineContext()[WorkRun]?.takeIf { providerUsage == null }
                val delivering = work != null && blocks.any { it.obj("resource")?.str("uri") == work.resourceUri }
                if (work != null) {
                    check(work.ledger.bind(work.task, sessionId, connectionId))
                }
                val response = withContext(NonCancellable) {
                    client.call("session/prompt", params, beforeOutput = if (delivering) {
                        { checkNotNull(work).beforeSend() }
                    } else null) { value ->
                        if (providerUsage != null) (value as? JsonObject)?.obj("usage")?.let(providerUsage)
                    }
                }
                try {
                    val result = response.await() as? JsonObject
                    val reason = result?.str("stopReason")
                    if (reason == "cancelled") {
                        onCancel()
                        onCancelSettled("cancelled")
                    }
                    record?.add("status", "CLI 回合结果", buildJsonObject {
                        reason?.let { put("stopReason", it) }
                        result?.obj("usage")?.let { put("usage", it) }
                    }.toString(), "session/prompt")
                    val prompt = AcpPromptResult(reason ?: "end_turn", result?.obj("usage"), hasExplicitStopReason = reason != null)
                    if (delivering && work?.deliveryParts?.isNotEmpty() == true) {
                        check(!current.internalError) { "本段资料未确认送达，原稿已保留。" }
                    }
                    if (delivering && reason == "end_turn" && !current.internalError) work?.acknowledgeAgy(prompt)
                    work?.usage(prompt.tokenUsage()?.totalTokens)
                    return prompt
                } catch (cancel: CancellationException) {
                    withContext(NonCancellable) {
                        onCancel()
                        current.scope.cancel()
                        runCatching { client.notify("session/cancel", buildJsonObject { put("sessionId", sessionId) }) }
                        val ended = withTimeoutOrNull(CANCEL_WAIT_MS) {
                            runCatching { response.await() as? JsonObject }.getOrNull()
                        }
                        val cancelStopReason = ended?.str("stopReason")
                        onCancelSettled(cancelStopReason)
                        if (cancelStopReason !in setOf("cancelled", "end_turn")) work?.cancellationUnconfirmed = true
                        if (ended == null) {
                            channels.remove(sessionId, this@Channel)
                            if (channels.values.none { it.turn != null }) closeProcess()
                        }
                    }
                    throw cancel
                }
            } finally {
                current.scope.cancel()
                if (turn === current) turn = null
            }
        }

        @Volatile internal var modelUnconfirmed = false
            private set

        // A session load can return just the modes after a catalog fetch failure. Wait for an
        // ordered update first. An empty acknowledgement must never stand in for the selected model.
        internal suspend fun confirmSelectedModel(target: String, legacy: Boolean): Boolean {
            check(isOpen && turn == null)
            if (!modelUnconfirmed) {
                if (withTimeoutOrNull(1_000L) { runtime.first { it.hasModelCatalog } } != null) return false
                if (runtime.value.hasModelCatalog) return false
            }
            currentCoroutineContext().ensureActive()
            check(isOpen && turn == null)
            // A failed or cancelled setter may still produce a late notification. A future manual
            // retry must receive its own confirmation before that notification can be trusted.
            modelUnconfirmed = true
            var emptyAckEpoch: Long? = null
            val method = if (legacy) "session/set_model" else "session/set_config_option"
            client.request(method, buildJsonObject {
                put("sessionId", sessionId)
                if (legacy) put("modelId", target) else {
                    put("configId", "model")
                    put("value", target)
                }
            }) { result ->
                val state = result as? JsonObject
                restoreState(state)
                if (state?.get("configOptions") !is JsonArray &&
                    !(legacy && state?.obj("models")?.str("currentModelId") == target)
                ) emptyAckEpoch = configEpoch
            }
            fun confirmed(info: AcpRuntimeInfo): Boolean = configEpoch != emptyAckEpoch && if (legacy) {
                info.hasModelCatalog && info.matchesModel(target)
            } else info.configOptions.any { it.id == "model" && it.currentValue == target }
            check(withTimeoutOrNull(3_000L) { runtime.first(::confirmed) } != null &&
                isOpen && turn == null && confirmed(runtime.value))
            modelUnconfirmed = false
            return true
        }

        suspend fun setConfigOption(configId: String, value: String) {
            val previous = configEpoch
            client.request("session/set_config_option", buildJsonObject {
                put("sessionId", sessionId)
                put("configId", configId)
                put("value", value)
            }) { result ->
                ((result as? JsonObject)?.get("configOptions") as? JsonArray)?.let(::updateOptions)
            }
            if (agent.isBuiltInAgy) {
                if (previous == configEpoch) withTimeoutOrNull(150L) {
                    runtime.first { configEpoch != previous }
                }
                if (previous != configEpoch) {
                    check(runtime.value.configOptions.any {
                        it.id == configId && it.currentValue == value
                    }) { "ACP option not confirmed: $configId" }
                } else {
                    _runtime.update { info ->
                        info.copy(configOptions = info.configOptions.map { if (it.id == configId) it.copy(currentValue = value) else it })
                    }
                }
            } else if (previous == configEpoch) {
                _runtime.update { info ->
                    info.copy(configOptions = info.configOptions.map { if (it.id == configId) it.copy(currentValue = value) else it })
                }
            }
        }

        private fun updateOptions(options: JsonArray) {
            val values = parseConfigOptions(options)
            configEpoch++
            _runtime.update { it.copy(configOptions = values) }
        }

        suspend fun setModel(modelId: String) {
            val previous = configEpoch
            client.request("session/set_model", buildJsonObject {
                put("sessionId", sessionId)
                put("modelId", modelId)
            })
            if (agent.isBuiltInAgy && runtime.value.configOptions.any { it.category == "model" }) {
                if (previous == configEpoch) withTimeoutOrNull(150L) {
                    runtime.first { configEpoch != previous && it.matchesModel(modelId) }
                }
                if (previous != configEpoch) {
                    check(runtime.value.matchesModel(modelId)) { "ACP model change not confirmed" }
                }
            }
            _runtime.update { it.copy(currentModelId = modelId) }
        }

        suspend fun setMode(modeId: String) {
            client.request("session/set_mode", buildJsonObject {
                put("sessionId", sessionId)
                put("modeId", modeId)
            })
            _runtime.update { it.copy(currentModeId = modeId) }
        }

        /** Stops listening to this session and, best effort, tells the agent it may drop it. */
        suspend fun close() = closeSession(sessionId)

        internal fun cancelTurn() {
            turn?.scope?.cancel()
            _runtime.update { it.copy(commands = emptyList(), commandsReady = false) }
        }

        internal suspend fun askPermission(request: AcpPermissionRequest): AcpPermissionOutcome {
            val current = turn ?: return AcpPermissionOutcome.Cancelled
            return try {
                current.scope.async { current.onPermission(request) }.await()
                    .takeIf { turn === current && isOpen } ?: AcpPermissionOutcome.Cancelled
            } catch (_: CancellationException) {
                AcpPermissionOutcome.Cancelled
            }
        }

        internal fun onUpdate(update: JsonObject) {
            receiveReplay?.invoke(update)
            val kind = update.str("sessionUpdate") ?: return
            if (turn == null && kind in setOf("tool_call_update", "task_notification", "task_update")) {
                onBackgroundUpdate?.invoke(update)
                return
            }
            turn?.record?.let { record ->
                when (kind) {
                    "tool_call", "tool_call_update" -> record.add("tool", "CLI 工具事件", JsonObject(update - "_meta").toString(), kind)
                    "compaction_update" -> record.add("status", "CLI 压缩进度", JsonObject(update - "_meta").toString(), kind)
                    "usage_update" -> {
                        val info = runtime.value
                        val model = info.configOptions.firstOrNull { it.category == "model" }?.currentValue ?: info.currentModelId
                        val window = update.long("size")
                        record.usage(update.long("used"), window, model, agent.compactThreshold(window))
                        record.add("status", "CLI 上下文用量", JsonObject(update - "_meta").toString(), kind)
                    }
                    else -> Unit
                }
            }
            when (kind) {
                "available_commands_update" -> {
                    val entries = update["availableCommands"] as? JsonArray ?: return
                    val commands = entries.mapNotNull { entry ->
                        val obj = entry as? JsonObject ?: return
                        val name = obj.str("name")?.removePrefix("/") ?: return
                        if (name.isEmpty() || name.startsWith('/') || name.any { it.isWhitespace() || it.isISOControl() }) {
                            return@mapNotNull null
                        }
                        AcpCommand(name, obj.str("description").orEmpty(), obj.obj("input")?.str("hint"))
                    }.distinctBy { it.name }
                    if (entries.isNotEmpty() && commands.isEmpty()) return
                    _runtime.update { it.copy(commands = commands, commandsReady = true) }
                }
                "current_mode_update" -> _runtime.update { it.copy(currentModeId = update.str("currentModeId")) }
                "config_option_update" -> (update["configOptions"] as? JsonArray)?.let(::updateOptions)
                "compaction_update" -> {
                    if (turn != null && update.str("status") == "completed") compacted = true
                    turn?.onUpdate?.invoke(update)
                }
                "usage_update" -> {
                    turn?.providerUsage?.invoke(update.obj("usage") ?: update)
                    val used = update.long("used")
                    if (turn != null && used != null && used > 0) lastPromptUsed = used
                    _runtime.update { it.copy(usedTokens = lastPromptUsed, contextTokens = update.long("size")) }
                }
                "session_info_update" -> update.str("title")?.let { title -> _runtime.update { it.copy(title = title) } }
                "user_message_chunk" -> if (turn == null) replayHadHistory = true
                else -> {
                    if (kind == "agent_message_chunk" && turn == null) replayHadHistory = true
                    turn?.let { current ->
                        if (kind == "tool_call" || kind == "tool_call_update") current.resetMessageSegment()
                        if (kind == "agent_message_chunk") update.obj("content")?.str("text")?.let(current::observeMessage)
                        current.onUpdate(update)
                    }
                }
            }
        }

        internal fun applySessionState(result: JsonObject?) {
            result ?: return
            _runtime.update { info ->
                val models = result.obj("models")
                val modes = result.obj("modes")
                info.copy(
                    configOptions = (result["configOptions"] as? JsonArray)?.let(::parseConfigOptions) ?: info.configOptions,
                    models = models?.arr("availableModels")?.mapNotNull { model ->
                        val obj = model as? JsonObject ?: return@mapNotNull null
                        AcpChoice(obj.str("modelId") ?: return@mapNotNull null, obj.str("name").orEmpty(), obj.str("description"))
                    } ?: info.models,
                    currentModelId = models?.str("currentModelId") ?: info.currentModelId,
                    modes = modes?.arr("availableModes")?.mapNotNull { mode ->
                        val obj = mode as? JsonObject ?: return@mapNotNull null
                        AcpChoice(obj.str("id") ?: return@mapNotNull null, obj.str("name").orEmpty(), obj.str("description"))
                    } ?: info.modes,
                    currentModeId = modes?.str("currentModeId") ?: info.currentModeId,
                )
            }
        }
    }

    companion object {
        const val CANCEL_WAIT_MS = 5_000L

        private fun parseConfigOptions(options: JsonArray): List<AcpConfigOption> = options.mapNotNull { option ->
            val obj = option as? JsonObject ?: return@mapNotNull null
            if (obj.str("type") != "select") return@mapNotNull null
            AcpConfigOption(
                id = obj.str("id") ?: return@mapNotNull null,
                name = obj.str("name").orEmpty(),
                category = obj.str("category"),
                currentValue = obj.str("currentValue").orEmpty(),
                // Grouped options ({group, options: [...]}) are flattened.
                options = obj.arr("options").flatMap { entry ->
                    val item = entry as? JsonObject ?: return@flatMap emptyList()
                    if (item.containsKey("group")) item.arr("options").mapNotNull { it as? JsonObject } else listOf(item)
                }.mapNotNull { item ->
                    AcpChoice(item.str("value") ?: return@mapNotNull null, item.str("name").orEmpty(), item.str("description"))
                },
            )
        }
    }
}

internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
internal fun JsonObject.arr(key: String): List<JsonElement> = (this[key] as? JsonArray).orEmpty()
private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull

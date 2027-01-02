package me.rerere.rikkihub.data.cli

import me.rerere.rikkihub.data.ai.TextContinuation
import me.rerere.rikkihub.service.WorkRun
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.data.cli.ReopenResult.Step
import me.rerere.rikkihub.service.ContextRun
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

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
    internal val canResumeSession: Boolean
        get() = resume || (isBuiltInAgy && !loadSession && explicitResume != false)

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

internal enum class AcpChoiceFailure { UNCONFIRMED, REJECTED, UNSUPPORTED, LEVEL_UNAVAILABLE, CHANGED }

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
    internal val adjustedThoughtLevel: Pair<String, String>? = null,
) {
    val hasCatalogChoices: Boolean
        get() = configOptions.isNotEmpty() || models.isNotEmpty() || modes.isNotEmpty()

    internal val hasModelCatalog: Boolean
        get() = models.isNotEmpty() || configOptions.any {
            (it.id == "model" || it.category == "model") && (it.currentValue.isNotBlank() || it.options.isNotEmpty())
        }

    internal fun option(key: String): AcpConfigOption? =
        configOptions.firstOrNull { it.id == key || it.category == key }

    val effectiveModelId: String?
        get() = option("model")?.currentValue?.takeIf { it.isNotBlank() } ?: currentModelId

    internal fun matchesModel(id: String): Boolean {
        val family = option("model")?.currentValue?.takeIf { it.isNotBlank() }
            ?: return currentModelId == id
        if (id == family) return true
        val level = option("thought_level")?.currentValue?.takeIf { it.isNotBlank() } ?: return false
        // The active full ID can be absent from availableModels. A family alone never confirms a variant.
        return id == "$family-$level" && (currentModelId == id ||
            (currentModelId == null || currentModelId == family) && models.any { it.id == id })
    }

    internal fun variantFamily(id: String): String? {
        val family = option("model") ?: return null
        val level = option("thought_level") ?: return null
        if (id != currentModelId && models.none { it.id == id } ||
            family.currentValue == id || family.options.any { it.id == id }
        ) return null
        // Only a unique combination of reported IDs can replace a saved variant on an explicit level change.
        val levels = level.options.map { it.id } + level.currentValue
        return (family.options.map { it.id } + family.currentValue).distinct().singleOrNull { model ->
            model.isNotBlank() && levels.any { it.isNotBlank() && id == "$model-$it" }
        }
    }

    val currentModelName: String? get() = currentName("model", models, currentModelId)
    val currentModeName: String? get() = currentName("mode", modes, currentModeId)

    private fun currentName(category: String, choices: List<AcpChoice>, currentId: String?): String? =
        configOptions.firstOrNull { it.category == category || it.id == category }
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

internal fun AcpPermissionOutcome.response() = buildJsonObject {
    putJsonObject("outcome") {
        when (val decision = this@response) {
            is AcpPermissionOutcome.Selected -> {
                put("outcome", "selected")
                put("optionId", decision.optionId)
            }
            AcpPermissionOutcome.Cancelled -> put("outcome", "cancelled")
        }
    }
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
    val cliInput: List<UIMessage.CliInput> = emptyList(),
    val cliNotices: List<UIMessage.CliNotice> = emptyList(),
    val agyEnd: AgyEnd? = null,
) {
    data class AgyEnd(val kind: Kind, val verifiedQuote: Boolean = false) {
        enum class Kind {
            COMPLETE, MAX_TOKENS, OUTPUT_LIMIT, CONTENT_FILTER,
            INPUT_BUDGET, STEP_LIMIT, INTERNAL_ERROR, INCOMPLETE, CANCELLED,
        }
    }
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

internal sealed interface ReopenResult {
    enum class Step {
        NOT_ATTEMPTED, UNSUPPORTED, OPENED, MISSING, UNREADABLE, CORRUPT, EMPTY_REPLAY,
        BUSY, AUTH_REQUIRED, CONNECTION, REJECTED, MISMATCH, FAILED,
    }

    val resume: Step
    val load: Step

    data class Opened(
        val opened: AcpOpened,
        override val resume: Step,
        override val load: Step,
    ) : ReopenResult

    data class Unavailable(
        override val resume: Step,
        override val load: Step,
        val cause: Throwable,
        val storageLost: Boolean = false,
    ) : ReopenResult
}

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
        val source: AgyPromptSource?,
        val input: AgyPromptInput?,
        val sessionId: String,
        val providerRequest: String?,
        val owner: Job?,
        val requireEvidence: Boolean = false,
        val delivering: Boolean = false,
        val tailOverride: (() -> AgyTail?)? = null,
    ) {
        val job = SupervisorJob()
        val scope = CoroutineScope(job)
        @Volatile var writing = false
        @Volatile var ended = false
        val receiving get() = writing && !ended
        val active get() = receiving && owner?.isActive != false && scope.isActive
        val permissions = mutableSetOf<String>()
        val tools = mutableSetOf<String>()
        val compactions = ConcurrentHashMap<String, String>()
        var toolFinished = false
        @Volatile var scan: AgyGenerationEvidence.Scan? = null
        @Volatile var inspection: Deferred<Unit>? = null
        @Volatile var hasOutput = false
        @Volatile var finalProof: AgyProof = AgyProof()
        @Volatile private var proofFromSource = false

        private val textLock = Any()
        private var head = AgyTextHead()
        private var lastMessageId: String? = null
        private var prevEmittedText = false
        private var segmentEmittedText = false
        private var separatorLeft = 0
        private val stripped = StringBuilder()
        private var segmentVisible = false
        private var pendingVisible = false
        private var trailingHighSurrogate = '\u0000'
        private var lastCommittedTail: AgyTail = AgyTail(null)
        private var lastCommittedHasVisible = false

        fun authorizedScan(): AgyGenerationEvidence.Scan? {
            if (source != null && !source.isAuthorizedFor(sessionId, providerRequest)) {
                scan = null
                if (proofFromSource) {
                    finalProof = AgyProof()
                    proofFromSource = false
                }
                return null
            }
            return scan
        }

        fun observeBoundary() {
            if (source == null || input == null || inspection?.isCompleted == false) return
            inspection = scope.async(Dispatchers.IO) {
                inspect(requireEvidence || delivering || input.parts.any { it.kind == "work" })
            }
        }

        private fun isCompatibleProofScan(
            early: AgyGenerationEvidence.Scan?,
            late: AgyGenerationEvidence.Scan,
        ): Boolean {
            if (early == null) return true
            if (early.execution != late.execution || early.input != late.input) return false
            val first = early.answer
            val last = late.answer
            if (first != null && last == null) return false
            return first == null || first.step == last!!.step
        }

        suspend fun inspect(required: Boolean, finalRead: Boolean = false) {
            if (source == null || input == null) return
            if (!source.isAuthorizedFor(sessionId, providerRequest)) {
                scan = null
                finalProof = AgyProof()
                proofFromSource = false
                return
            }
            val early = scan
            val late = source.observe(
                input.text, requireEvidence = required, sessionId = sessionId,
                providerRequest = providerRequest, media = input.media, finalRead = finalRead,
            )
            if (!source.isAuthorizedFor(sessionId, providerRequest)) {
                scan = null
                finalProof = AgyProof()
                proofFromSource = false
                return
            }
            scan = AgyGenerationEvidence.merge(early, late)
            if (!finalRead) return
            finalProof = if (late != null && isCompatibleProofScan(early, late)) {
                val currentTail = effectiveTail()
                val modelHash = late.answer?.answerHash?.takeIf {
                    late.finalModelStep != null && currentTail.matches(it)
                }
                val terminal = late.terminalCause?.takeIf {
                    currentTail.candidate != null || !hasEffectiveSegmentVisible
                }
                AgyProof(modelHash = modelHash, terminal = terminal)
            } else {
                AgyProof()
            }
            proofFromSource = true
        }

        private fun currentSegmentTailLocked(): AgyTail =
            if (head.state == AgyTextHead.State.CANDIDATE && head.pending.isNotEmpty()) {
                AgyTail(head.pending.toString(), stripped.toString())
            } else {
                AgyTail(candidate = null)
            }

        private fun currentSegmentHasVisibleLocked(): Boolean =
            segmentVisible || (head.state != AgyTextHead.State.CANDIDATE && pendingVisible)

        private fun effectiveSegmentHasVisibleLocked(): Boolean =
            currentSegmentHasVisibleLocked() ||
                (head.pending.isEmpty() && currentSegmentTailLocked().candidate == null && lastCommittedTail.candidate == null && lastCommittedHasVisible)

        fun tail(): AgyTail = synchronized(textLock) {
            val current = currentSegmentTailLocked()
            if (current.candidate != null) return current
            if (currentSegmentHasVisibleLocked()) return AgyTail(candidate = null)
            lastCommittedTail
        }

        fun effectiveTail(): AgyTail = tailOverride?.invoke() ?: tail()

        val hasSegmentVisible: Boolean
            get() = synchronized(textLock) {
                currentSegmentHasVisibleLocked()
            }

        val hasEffectiveSegmentVisible: Boolean
            get() = synchronized(textLock) { effectiveSegmentHasVisibleLocked() }

        val hasAnyOutput: Boolean
            get() = hasOutput || hasSegmentVisible || synchronized(textLock) { lastCommittedHasVisible }

        val internalError: Boolean
            get() = effectiveTail().candidate != null

        private fun observeVisibleLocked(text: String) {
            if (pendingVisible || text.isEmpty()) return
            var start = 0
            if (trailingHighSurrogate != '\u0000') {
                val lead = trailingHighSurrogate
                trailingHighSurrogate = '\u0000'
                if (Character.isLowSurrogate(text[0])) {
                    if (Character.toCodePoint(lead, text[0]).isVisibleAgyCodePoint()) {
                        pendingVisible = true
                        return
                    }
                    start = 1
                }
            }
            if (start < text.length) {
                if (text.hasVisibleAgyText(start)) {
                    pendingVisible = true
                    return
                }
                val last = text[text.lastIndex]
                if (Character.isHighSurrogate(last)) {
                    trailingHighSurrogate = last
                }
            }
        }

        private fun stripRetrySeparatorLocked(raw: String): String {
            if (separatorLeft <= 0 || raw.isEmpty()) return raw
            var index = 0
            while (index < raw.length && separatorLeft > 0 && raw[index] == '\n') {
                index++
                separatorLeft--
            }
            if (index > 0) stripped.append(raw, 0, index)
            if (index < raw.length) separatorLeft = 0
            return if (index == 0) raw else raw.substring(index)
        }

        private fun finishSegmentLocked() {
            val currentTail = currentSegmentTailLocked()
            if (head.state != AgyTextHead.State.CANDIDATE && pendingVisible) {
                segmentEmittedText = true
                segmentVisible = true
                hasOutput = true
            }
            if (currentTail.candidate != null) {
                lastCommittedTail = currentTail
                lastCommittedHasVisible = false
            } else if (segmentVisible) {
                lastCommittedTail = AgyTail(null)
                lastCommittedHasVisible = true
            }
            head.pending.clear()
            stripped.clear()
            pendingVisible = false
            trailingHighSurrogate = '\u0000'
        }

        private fun startSegmentLocked(messageId: String?, retry: Boolean) {
            head = AgyTextHead()
            lastMessageId = messageId
            segmentEmittedText = false
            separatorLeft = if (retry) 2 else 0
            stripped.clear()
            segmentVisible = false
            pendingVisible = false
            trailingHighSurrogate = '\u0000'
        }

        private fun switchMessageIdLocked(messageId: String?) {
            val id = messageId?.takeIf { it.isNotEmpty() } ?: return
            val currentId = lastMessageId
            if (currentId == null) {
                lastMessageId = id
            } else if (id != currentId) {
                finishSegmentLocked()
                prevEmittedText = prevEmittedText || segmentEmittedText
                startSegmentLocked(messageId = id, retry = prevEmittedText)
            }
        }

        fun resetMessageSegment() = synchronized(textLock) {
            prevEmittedText = false
            lastCommittedTail = AgyTail(null)
            lastCommittedHasVisible = false
            startSegmentLocked(messageId = null, retry = false)
        }

        fun observeThought(messageId: String?) = synchronized(textLock) {
            switchMessageIdLocked(messageId)
        }

        fun observeMessage(text: String, messageId: String? = null) = synchronized(textLock) {
            switchMessageIdLocked(messageId)
            val payload = stripRetrySeparatorLocked(text)
            if (payload.isEmpty()) return
            if (segmentEmittedText) {
                if (!segmentVisible) {
                    observeVisibleLocked(payload)
                    if (pendingVisible) {
                        segmentVisible = true
                        hasOutput = true
                        lastCommittedTail = AgyTail(null)
                        lastCommittedHasVisible = true
                    }
                }
                return
            }
            head.accept(payload)
            observeVisibleLocked(payload)
            if (head.state == AgyTextHead.State.PROSE && pendingVisible) {
                segmentEmittedText = true
                segmentVisible = true
                hasOutput = true
                lastCommittedTail = AgyTail(null)
                lastCommittedHasVisible = true
                head.pending.clear()
                pendingVisible = false
                trailingHighSurrogate = '\u0000'
            }
        }
    }

    private val channels = ConcurrentHashMap<String, Channel>()

    private val client = AcpClient(
        input = stdout,
        output = stdin,
        stderr = stderr,
        scope = scope,
        onRequest = ::onRequest,
        onNotification = ::onNotification,
        permissionGuard = { id -> channels[id]?.permissionGuard() ?: { false } },
    )

    private val connectionId = kotlin.uuid.Uuid.random().toString()
    lateinit var agent: AcpAgentInfo
        private set

    val closed get() = client.closed
    val isClosed: Boolean get() = client.isClosed
    @Volatile internal var onAbandonedChannel: (() -> Unit)? = null

    fun stderrTail(): String = client.stderrTail()

    /** The open session [id], if it has a channel. */
    fun channel(id: String): Channel? = channels[id]?.takeUnless { it.verifying }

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
        var appliedMeta = newSessionMeta
        try {
            requestWithMetaFallback(
                method = "session/new",
                meta = newSessionMeta,
                onRetryWithoutMeta = { appliedMeta = null },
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
                val channel = Channel(id, appliedMeta, cwd, mcpServers)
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

    private fun sessionParams(id: String, cwd: String, mcpServers: JsonArray, meta: JsonObject?) = buildJsonObject {
        put("sessionId", id)
        put("cwd", cwd)
        put("mcpServers", mcpServers)
        if (meta != null) put("_meta", meta)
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
            client.request("session/fork", sessionParams(sourceSessionId, cwd, mcpServers, meta)) { value ->
                val result = value as? JsonObject
                val id = result?.str("sessionId")?.takeIf { it.isNotBlank() && it != sourceSessionId }
                    ?: throw AcpException(AcpException.INTERNAL_ERROR, "session/fork returned no new sessionId")
                val channel = Channel(id, meta, cwd, mcpServers, reopened = true)
                check(channel.matchesTarget(result)) { "Antigravity 返回的工作目录不一致，本轮未发送。" }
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
        val replay = RevisedReplay(expected, allowAdditional)
        val channel = Channel(id, meta, cwd, mcpServers, reopened = true)
        channel.verifying = true
        channel.receiveReplay = { replay.observe(it) }
        check(channels.putIfAbsent(id, channel) == null) { "原会话仍在使用，请等待当前操作完成。" }
        try {
            client.request("session/load", sessionParams(id, cwd, mcpServers, meta)) { result ->
                // Runs on the ordered reader. Later live updates cannot complete a short replay.
                channel.receiveReplay = null
                check(result is JsonObject && channel.matchesTarget(result) && replay.matches()) {
                    "Antigravity 返回的历史与当前选择不一致，本轮未发送。"
                }
                channel.restoreState(result)
            }
            verifyCatalog()
            currentCoroutineContext().ensureActive()
            channel.verifying = false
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
        private var invalid = history.hasAdditionalUser?.let { it != allowAdditional } == true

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
                appendedUser = !assistant && hasReplayPayload(content)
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

    /** Original-id recovery only. Neither an empty replay nor a failed RPC authorizes session/new. */
    internal suspend fun reopenAgy(
        id: String,
        cwd: String,
        mcpServers: JsonArray,
        meta: JsonObject?,
    ): ReopenResult {
        val params = sessionParams(id, cwd, mcpServers, meta)
        var opened: AcpOpened? = null
        var failure: Throwable? = null
        suspend fun attempt(method: String): Step {
            // A rejected resume cannot contribute replay or model choices to the subsequent load.
            val channel = Channel(id, meta, cwd, mcpServers, reopened = true)
            channel.verifying = true
            var replayed = false
            if (method == "session/load") channel.receiveReplay = { update ->
                val kind = update.str("sessionUpdate")
                if (!replayed && (kind == "user_message_chunk" || kind == "agent_message_chunk")) {
                    replayed = hasReplayPayload(update.obj("content"))
                }
            }
            if (channels.putIfAbsent(id, channel) != null) {
                failure = IllegalStateException("原会话仍在使用，请等待当前操作完成。")
                return Step.BUSY
            }
            try {
                var outcome = Step.MISMATCH
                client.request(method, params) { result ->
                    channel.receiveReplay = null
                    if (result is JsonObject && channel.matchesTarget(result)) {
                        if (method == "session/load" && !replayed) {
                            outcome = Step.EMPTY_REPLAY
                        } else {
                            channel.restoreState(result)
                            outcome = Step.OPENED
                        }
                    }
                }
                currentCoroutineContext().ensureActive()
                if (outcome != Step.OPENED) {
                    failure = IllegalStateException(if (outcome == Step.EMPTY_REPLAY) {
                        "Antigravity 未回放原会话的消息，本轮未发送。请稍后重试。"
                    } else {
                        "Antigravity 返回的会话或目录不一致，本轮未发送。"
                    })
                    return outcome
                }
                channel.verifying = false
                if (!channel.isOpen) throw AcpClosedException("原会话已关闭，本轮未发送。")
                opened = AcpOpened(channel, AcpOpenResult.Resumed(id))
                return Step.OPENED
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                failure = error
                return when (error) {
                    is AcpException -> error.reopenStep(id)
                    is IOException -> Step.CONNECTION
                    else -> Step.FAILED
                }
            } finally {
                channel.receiveReplay = null
                if (opened == null) channels.remove(id, channel)
            }
        }
        val resume = if (agent.canResumeSession) attempt("session/resume") else Step.UNSUPPORTED
        val load = when (resume) {
            Step.UNSUPPORTED, Step.MISSING, Step.UNREADABLE, Step.CORRUPT, Step.REJECTED, Step.FAILED ->
                if (agent.canLoadSession) attempt("session/load") else Step.UNSUPPORTED
            Step.NOT_ATTEMPTED, Step.OPENED, Step.EMPTY_REPLAY, Step.AUTH_REQUIRED, Step.BUSY,
            Step.CONNECTION, Step.MISMATCH -> Step.NOT_ATTEMPTED
        }
        opened?.let { return ReopenResult.Opened(it, resume, load) }
        val cause = when {
            resume == Step.BUSY || load == Step.BUSY -> IllegalStateException("原会话仍在使用，请稍后重试。", failure)
            resume == Step.UNSUPPORTED && load == Step.UNSUPPORTED ->
                IllegalStateException("Antigravity 暂不支持恢复原会话，本轮未发送。", failure)
            else -> checkNotNull(failure)
        }
        return ReopenResult.Unavailable(resume, load, cause)
    }

    /** Compatibility policy for callers of open() that allow the agent to replace an unavailable id. */
    private suspend fun tryReopen(
        id: String,
        cwd: String,
        mcpServers: JsonArray,
        meta: JsonObject?,
    ): AcpOpened? {
        fun buildParams(includeMeta: Boolean) = sessionParams(id, cwd, mcpServers, meta.takeIf { includeMeta })
        val canTryResume = agent.canResumeSession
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
        return outcome.response()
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
        internal val mcpEndpoint = (mcpServers.singleOrNull() as? JsonObject)?.str("url")?.substringBefore("/revision-")
        internal var recordedProfile: AgyReconstruction.Profile? = null
        internal val systemAppend = meta?.obj("antigravity")?.obj("systemPrompt")?.str("append")
        @Volatile internal var lastPromptUsed: Long? = null
            private set
        @Volatile private var turn: Turn? = null
        internal val commandChannel = kotlin.uuid.Uuid.random().toString()
        @Volatile internal var runningCommands = false
        @Volatile internal var onBackgroundUpdate: ((JsonObject) -> Unit)? = null
        @Volatile internal var replayHadHistory = false
        @Volatile internal var verifying = false
        @Volatile internal var receiveReplay: ((JsonObject) -> Unit)? = null
        @Volatile internal var compacted = false
            private set
        @Volatile internal var cliNotices: List<UIMessage.CliNotice> = emptyList()
            private set
        @Volatile internal var cliInput: List<UIMessage.CliInput> = emptyList()
            private set
        private var promptIndex = 0
        private var promptAttempt = ""
        private val seenCompactions = mutableSetOf<String>()
        @Volatile private var configEpoch = 0L
        private val operation = Mutex()
        private val promptOwner = Any()
        @Volatile private var unconfirmed = emptyMap<String, String>()
        @Volatile private var onChoiceUpdate: ((AcpRuntimeInfo) -> Unit)? = null

        internal fun matchesTarget(result: JsonObject) =
            result.str("sessionId") == sessionId && ("cwd" !in result || result.str("cwd") == cwd)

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
        val isOpen: Boolean get() = !verifying && channels[sessionId] === this && !isClosed

        private suspend fun runPrompt(block: suspend () -> AcpPromptResult): AcpPromptResult {
            check(operation.tryLock(promptOwner)) { "An operation is already active on this channel" }
            try {
                compacted = false
                cliNotices = emptyList()
                cliInput = emptyList()
                promptIndex = 0
                promptAttempt = currentCoroutineContext()[AgyRevisionSend]?.attemptId ?: Uuid.random().toString()
                return block().copy(cliInput = cliInput, cliNotices = cliNotices)
            } finally {
                operation.unlock(promptOwner)
            }
        }

        /**
         * One prompt turn. Updates of this session go to [onUpdate] (the user-message echo is dropped)
         * until the turn ends; permission requests go to [onPermission]. Cancelling the caller answers
         * open permission requests with `cancelled`, sends `session/cancel` and waits up to
         * [CANCEL_WAIT_MS] for the agent to end the turn. If it does not, this channel is given up
         * (later updates of the session are dropped), and the process is closed unless another
         * session of it is in a turn or a shared process owner handles retirement.
         */
        suspend fun prompt(
            blocks: List<JsonObject>,
            onUpdate: (JsonObject) -> Unit,
            onCancel: () -> Unit = {},
            onCancelSettled: (String?) -> Unit = {},
            onPermission: suspend (AcpPermissionRequest) -> AcpPermissionOutcome,
        ): AcpPromptResult = runPrompt {
            val work = currentCoroutineContext()[WorkRun]
            if (work != null && work.deliveryParts.isNotEmpty() &&
                blocks.any { it.obj("resource")?.str("uri") == work.resourceUri }
            ) {
                work.receivingParts = true
                try {
                    for (part in work.deliveryParts) {
                        val result = promptTurn(listOf(part), {}, onCancel, onCancelSettled = onCancelSettled, primary = false) {
                            AcpPermissionOutcome.Cancelled
                        }
                        check(
                            result.hasExplicitStopReason && result.stopReason == "end_turn" &&
                                (result.agyEnd == null || result.agyEnd.kind == AcpPromptResult.AgyEnd.Kind.COMPLETE),
                        ) {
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
                return@runPrompt promptTurn(blocks, onUpdate, onCancel, onCancelSettled = onCancelSettled, onPermission = onPermission)
            }

            val unsafe = AtomicBoolean()
            val restrictMultiMessageId = agent.isBuiltInAgy || currentCoroutineContext()[AgyRevisionSend] != null
            class PromptDraft {
                val text = StringBuilder()
                private var messageId: String? = null
                fun collect(update: JsonObject) {
                    when (update.str("sessionUpdate")) {
                        "agent_message_chunk" -> {
                            val block = update.obj("content")
                            val chunk = block?.str("text")
                            if (block?.str("type") == "text" && chunk != null) {
                                if (restrictMultiMessageId) {
                                    val id = update.str("messageId")?.takeIf { it.isNotEmpty() }
                                    if (id != null) {
                                        val current = messageId
                                        if (current == null) messageId = id
                                        else if (id != current) unsafe.set(true)
                                    }
                                }
                                text.append(chunk)
                            } else {
                                unsafe.set(true)
                            }
                        }
                        "agent_thought_chunk" -> Unit
                        else -> unsafe.set(true)
                    }
                }
            }
            val draft = PromptDraft()
            var pendingDelivery: Pair<WorkLedger.AgyDelivery, Boolean>? = null
            var last = promptTurn(blocks, { update ->
                draft.collect(update)
                onUpdate(update)
            }, onCancel, onCancelSettled = onCancelSettled, onPendingDelivery = { delivery, historyClipped ->
                pendingDelivery = delivery to historyClipped
            }) {
                unsafe.set(true)
                onPermission(it)
            }
            var total = last.usage
            val record = currentCoroutineContext()[ContextRun]
            fun AcpPromptResult.canContinue(): Boolean =
                hasExplicitStopReason && stopReason == "max_tokens" &&
                    (agyEnd == null || agyEnd.kind == AcpPromptResult.AgyEnd.Kind.MAX_TOKENS)
            while (last.canContinue() && !unsafe.get() && !work.waiting) {
                val original = draft.text.toString()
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
                val candidate = PromptDraft()
                val next = try {
                    work.continuingText = true
                    currentCoroutineContext()[AgyRevisionSend]?.continueText(sessionId, boundary.anchor)
                    currentCoroutineContext()[FreehandPrompt]?.nextPart(sessionId)
                    promptTurn(listOf(resource), { candidate.collect(it) }, onCancel, onCancelSettled = onCancelSettled, primary = false) {
                        unsafe.set(true)
                        AcpPermissionOutcome.Cancelled
                    }
                } catch (failure: Throwable) {
                    withContext(NonCancellable) {
                        if (candidate.text.isNotBlank()) work.keepContinuation(candidate.text.toString())
                        pendingDelivery?.let { (delivery, _) ->
                            runCatching { work.supplementAgyEvidence(delivery) }
                        }
                    }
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
                if (next.stopReason == "cancelled" || next.agyEnd?.kind == AcpPromptResult.AgyEnd.Kind.CANCELLED) {
                    if (candidate.text.isNotBlank()) work.keepContinuation(candidate.text.toString())
                    pendingDelivery?.let { (delivery, _) ->
                        withContext(NonCancellable) { runCatching { work.supplementAgyEvidence(delivery) } }
                    }
                    return@runPrompt next.copy(usage = total)
                }
                val nextEnd = next.agyEnd
                if (nextEnd != null &&
                    nextEnd.kind != AcpPromptResult.AgyEnd.Kind.COMPLETE &&
                    nextEnd.kind != AcpPromptResult.AgyEnd.Kind.MAX_TOKENS
                ) {
                    last = next
                    break
                }
                val suffix = if (unsafe.get() || !next.hasExplicitStopReason) null
                    else boundary.continuedText(candidate.text.toString(), next.stopReason)
                if (suffix == null) {
                    if (candidate.text.isNotBlank()) work.keepContinuation(candidate.text.toString())
                    record?.add("status", "续写衔接待核实", "保留原稿，未合并本次输出。", "continuation", failed = true)
                    break
                }
                currentCoroutineContext().ensureActive()
                draft.text.append(suffix)
                onUpdate(buildJsonObject {
                    put("sessionUpdate", "agent_message_chunk")
                    putJsonObject("content") { put("type", "text"); put("text", suffix) }
                })
                last = next
            }
            pendingDelivery?.let { (delivery, historyClipped) ->
                val completed = last.hasExplicitStopReason && last.stopReason == "end_turn" &&
                    (last.agyEnd == null || last.agyEnd.kind == AcpPromptResult.AgyEnd.Kind.COMPLETE)
                if (completed) {
                    work.settleAgyDelivery(delivery, historyClipped)
                } else {
                    work.supplementAgyEvidence(delivery)
                }
            }
            last.copy(usage = total)
        }

        internal suspend fun providerPrompt(
            blocks: List<JsonObject>,
            onUpdate: (JsonObject) -> Unit,
            onUsage: (JsonObject) -> Unit,
            attempt: AgyProviderAttempt = AgyProviderAttempt(),
            request: String = Uuid.random().toHexString(),
            onPermission: suspend (AcpPermissionRequest) -> AcpPermissionOutcome,
        ) = withContext(attempt) {
            runPrompt {
                promptTurn(blocks, onUpdate, {}, onUsage, providerRequest = request, onPermission = onPermission)
            }
        }

        private suspend fun promptTurn(
            blocks: List<JsonObject>,
            onUpdate: (JsonObject) -> Unit,
            onCancel: () -> Unit,
            providerUsage: ((JsonObject) -> Unit)? = null,
            onCancelSettled: (String?) -> Unit = {},
            providerRequest: String? = null,
            primary: Boolean = true,
            onPendingDelivery: ((WorkLedger.AgyDelivery, Boolean) -> Unit)? = null,
            onPermission: suspend (AcpPermissionRequest) -> AcpPermissionOutcome,
        ): AcpPromptResult {
            check(isOpen) { "ACP session $sessionId is not open" }
            check(turn == null) { "A prompt is already active on this channel" }
            check(agent.embeddedContext || blocks.none { it.str("type") == "resource" }) {
                "当前 CLI 未声明支持嵌入资料。成果已保留。"
            }
            val owner = currentCoroutineContext()
            val provider = owner[AgyProviderAttempt]?.takeIf { providerRequest != null }
            val revision = owner[AgyRevisionSend]?.takeIf { providerRequest == null }
            val work = if (provider != null) provider.work else owner[WorkRun]
            val record = owner[ContextRun]?.takeIf { providerRequest == null && (it.source == "agy" || it.source == "cli") }
            val source = if (provider != null) provider.source else revision?.source ?: owner[AgyPromptSource]
            val delivering = work != null && work.resuming && !work.received && (
                if (provider != null) work.hasPendingDelivery
                else blocks.any { it.obj("resource")?.str("uri") == work.resourceUri }
            )
            val input = when {
                provider != null -> AgyPromptInput.assemble(blocks, provider = provider.material)
                revision != null -> revision.prepareInput(blocks, work?.resourceUri, work?.let { it::promptParts })
                source != null || delivering -> AgyPromptInput.assemble(
                    blocks, workUri = work?.resourceUri, workParts = work?.let { it::promptParts },
                )
                else -> null
            }
            val requireEvidence = provider?.requireEvidence == true || revision != null && input?.parts?.any {
                it.kind == "history" && it.role == "assistant" && it.messageId != null
            } == true
            val attemptId = providerRequest ?: promptAttempt
            val index = promptIndex++
            val current = Turn(
                onUpdate, onPermission, record?.takeIf { it.source == "agy" }, providerUsage, source, input,
                sessionId, providerRequest, owner[Job], requireEvidence, delivering,
                tailOverride = provider?.let { { it.tailProvider?.invoke() } },
            )
            val dispatch = if (provider != null) provider.dispatch else revision?.dispatch
            var recorded = false
            fun publishEvidence() {
                if (recorded || !current.writing) return
                recorded = true
                val scan = current.authorizedScan()
                val proof = current.finalProof
                val tail = current.effectiveTail()
                val protocolCompact = current.compactions.containsValue("completed")
                if (protocolCompact || !scan?.checkpoints.isNullOrEmpty()) compacted = true
                val verifiedQuote = tail.matches(proof.modelHash)
                val budgetHit = (agent.isBuiltInAgy || revision != null || provider != null) &&
                    ((tail.candidate?.isAgyInputBudgetError() == true && !verifiedQuote) ||
                        proof.terminal == AgyCause.INPUT)
                val notices = AgyGenerationEvidence.notices(
                    attemptId, index, scan, compacted = protocolCompact,
                    budgetError = budgetHit,
                )
                cliNotices = UIMessage.CliNotice.merge(cliNotices, notices)
                if (primary) cliInput = input?.receipts(attemptId, scan).orEmpty()
                if (provider != null) {
                    provider.input = cliInput
                    provider.cliNotices = cliNotices
                    provider.proof = proof
                } else {
                    dispatch?.recordNotices(notices)
                }
            }
            lastPromptUsed = null
            turn = current
            try {
                val params = buildJsonObject {
                    put("sessionId", sessionId)
                    put("prompt", JsonArray(blocks))
                }
                record?.add("acp", "交给 CLI 的原文", params.toString(), "session/prompt")
                // Once the write starts, retain its response even if cancellation races the IO dispatcher.
                owner.ensureActive()
                if (work != null && provider == null) {
                    check(work.ledger.bind(work.task, sessionId, connectionId))
                }
                val dispatchAttemptId = if (provider != null) providerRequest else revision?.attemptId
                var agyCommit: WorkRun.CommittedAgySend? = null
                val response = withContext(NonCancellable) {
                    client.call(
                        "session/prompt",
                        params,
                        beforeOutput = {
                            owner.ensureActive()
                            dispatch?.verify()
                            if (delivering) checkNotNull(work).verifyAgySend(input, provider != null)
                            else work?.checkRequest()
                            source?.beforeWrite(sessionId, providerRequest)
                            owner.ensureActive()
                            val needsDispatchCommit = dispatch != null && dispatchAttemptId != null && !dispatch.attempted
                            if (delivering && needsDispatchCommit) {
                                var committedToken: String? = null
                                val commit = checkNotNull(work).beforeAgySend(
                                    attemptId, sessionId, connectionId, input, provider != null,
                                    onSentInTransaction = {
                                        committedToken = dispatch.writeInsideTransaction(dispatchAttemptId, sessionId)
                                    },
                                )
                                agyCommit = commit
                                if (commit != null) {
                                    committedToken?.let(dispatch::markPrepared)
                                } else {
                                    dispatch.prepare(dispatchAttemptId, sessionId)
                                }
                            } else if (delivering) {
                                agyCommit = checkNotNull(work).beforeAgySend(
                                    attemptId, sessionId, connectionId, input, provider != null,
                                )
                            } else if (needsDispatchCommit) {
                                dispatch.prepare(dispatchAttemptId, sessionId)
                            }
                        },
                        onFinalSyncCheck = {
                            if (!owner.isActive) throw CancellationException("本轮已取消，未发送。")
                            check(isOpen && turn === current) { "本轮会话已变化，未发送。" }
                            revision?.verifyChoices?.invoke()
                            provider?.verifyChoices?.invoke()
                            dispatch?.checkSync()
                        },
                        onWriting = { current.writing = true },
                        onSettled = { current.ended = true },
                        onRevertUnwritten = {
                            if (!current.writing) {
                                val commit = agyCommit
                                agyCommit = null
                                if (commit != null && delivering) {
                                    val token = dispatch?.peekUnwrittenToken()
                                    val ok = checkNotNull(work).revertUnwrittenAgySend(
                                        commit,
                                        onRevertInTransaction = if (token != null) {
                                            { dispatch.revertInsideTransaction(token) }
                                        } else null,
                                    )
                                    check(ok) { "Failed to revert unwritten AGY send" }
                                    if (token != null) dispatch.clearPrepared()
                                } else {
                                    dispatch?.revertIfUnwritten()
                                }
                            }
                        },
                    ) { value ->
                        val result = value as? JsonObject
                        check(result == null || "sessionId" !in result || result.str("sessionId") == sessionId) {
                            "ACP returned a different session"
                        }
                        if (providerUsage != null) result?.obj("usage")?.let(providerUsage)
                    }
                }
                suspend fun recordEvidence(
                    interrupted: Boolean,
                    inspect: Boolean = true,
                    allowQuoteConfirm: Boolean = false,
                ) {
                    if (recorded || !current.writing) return
                    if (inspect) {
                        suspend fun finish() {
                            current.inspection?.join()
                            val needsFinal = current.internalError || !current.hasEffectiveSegmentVisible ||
                                current.authorizedScan()?.terminalError != null || requireEvidence || delivering
                            current.inspect(needsFinal, finalRead = true)
                        }
                        if (interrupted) {
                            withTimeoutOrNull(1_500L) { finish() }
                        } else finish()
                    }
                    if (allowQuoteConfirm && provider == null && revision != null && primary && index == 0 &&
                        current.finalProof.modelHash == null
                    ) {
                        val tail = current.tail()
                        if (tail.candidate != null) {
                            val confirmed = try {
                                revision.confirmQuote?.invoke(tail)
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                null
                            }
                            if (tail.matches(confirmed)) {
                                current.finalProof = current.finalProof.copy(modelHash = confirmed)
                            }
                        }
                    }
                    publishEvidence()
                }
                var cancelled = false
                try {
                    val result = response.await() as? JsonObject
                    val reason = result?.str("stopReason")
                    if (reason == "cancelled") {
                        cancelled = true
                        onCancel()
                        onCancelSettled("cancelled")
                    }
                    record?.add("status", "CLI 回合结果", buildJsonObject {
                        reason?.let { put("stopReason", it) }
                        result?.obj("usage")?.let { put("usage", it) }
                    }.toString(), "session/prompt")
                    recordEvidence(interrupted = cancelled, allowQuoteConfirm = true)
                    val observation = current.authorizedScan()?.answer
                    if (provider != null && delivering) {
                        val evaluated = checkNotNull(work).evaluateAgyDelivery(observation)
                        provider.delivery = evaluated
                        provider.historyOnlyClipped = work.isHistoryOnlyClipped(observation, evaluated)
                    }
                    val rawPrompt = AcpPromptResult(
                        reason ?: "end_turn", result?.obj("usage"), hasExplicitStopReason = reason != null,
                        cliInput = cliInput, cliNotices = cliNotices,
                    )
                    val agyEnd = if (provider == null && (agent.isBuiltInAgy || revision != null)) {
                        decideAgyEnd(
                            result = rawPrompt,
                            tail = current.tail(),
                            stop = null,
                            proof = current.finalProof,
                            handedOff = false,
                        )
                    } else null
                    val prompt = if (agyEnd != null) rawPrompt.copy(agyEnd = agyEnd) else rawPrompt
                    if (provider == null) work?.usage(prompt.tokenUsage()?.totalTokens)
                    if (provider == null && (delivering || work?.receivingParts == true) &&
                        work?.deliveryParts?.isNotEmpty() == true
                    ) {
                        val deliveryOk = if (agyEnd != null) {
                            agyEnd.kind == AcpPromptResult.AgyEnd.Kind.COMPLETE
                        } else {
                            !current.internalError || current.tail().matches(current.finalProof.modelHash)
                        }
                        check(deliveryOk) { "本段资料未确认送达，原稿已保留。" }
                    }
                    if (provider == null && delivering && work != null && !work.receivingParts) {
                        val evaluated = work.evaluateAgyDelivery(observation)
                        val historyOnlyClipped = work.isHistoryOnlyClipped(observation, evaluated)
                        val settleOk = if (agyEnd != null) {
                            agyEnd.kind == AcpPromptResult.AgyEnd.Kind.COMPLETE
                        } else {
                            !current.internalError && reason == "end_turn"
                        }
                        val pendingOk = if (agyEnd != null) {
                            agyEnd.kind == AcpPromptResult.AgyEnd.Kind.MAX_TOKENS
                        } else {
                            !current.internalError && reason == "max_tokens"
                        }
                        if (settleOk && (current.hasAnyOutput || agyEnd?.verifiedQuote == true || work.waiting)) {
                            work.settleAgyDelivery(evaluated, historyOnlyClipped)
                        } else if (pendingOk && evaluated != null && onPendingDelivery != null) {
                            onPendingDelivery.invoke(evaluated, historyOnlyClipped)
                        } else {
                            work.supplementAgyEvidence(evaluated)
                        }
                    }
                    return prompt
                } catch (cancel: CancellationException) {
                    withContext(NonCancellable) {
                        if (!cancelled) onCancel()
                        current.scope.cancel()
                        if (!response.isCompleted) {
                            runCatching { client.notify("session/cancel", buildJsonObject { put("sessionId", sessionId) }) }
                        }
                        val ended = withTimeoutOrNull(CANCEL_WAIT_MS) {
                            runCatching { response.await() as? JsonObject }.getOrNull()
                        }
                        val cancelStopReason = ended?.str("stopReason")
                        if (!cancelled) onCancelSettled(cancelStopReason)
                        if (cancelStopReason !in setOf("cancelled", "end_turn")) work?.cancellationUnconfirmed = true
                        recordEvidence(interrupted = true, inspect = ended != null)
                        if (delivering && work != null) {
                            runCatching { work.supplementAgyEvidence(work.evaluateAgyDelivery(current.authorizedScan()?.answer)) }
                        }
                        if (ended == null) {
                            response.cancel()
                            // Leases can predate their channels. Only the owner of a shared
                            // process can tell when it is safe to retire the last one.
                            if (channels.remove(sessionId, this@Channel) && provider == null) {
                                val abandoned = onAbandonedChannel
                                if (abandoned != null) abandoned()
                                else if (channels.values.none { it.turn != null }) closeProcess()
                            }
                        }
                    }
                    throw cancel
                } catch (failure: Throwable) {
                    withContext(NonCancellable) {
                        recordEvidence(interrupted = true)
                        if (delivering && work != null) {
                            val observation = current.authorizedScan()?.answer
                            val evaluated = work.evaluateAgyDelivery(observation)
                            if (provider != null) {
                                provider.delivery = evaluated
                                provider.historyOnlyClipped = work.isHistoryOnlyClipped(observation, evaluated)
                            } else {
                                runCatching { work.supplementAgyEvidence(evaluated) }
                            }
                        }
                    }
                    throw failure
                }
            } finally {
                current.ended = true
                if (turn === current) turn = null
                withContext(NonCancellable) { current.job.cancelAndJoin() }
                // A partial write can fail before call() returns its Deferred.
                publishEvidence()
            }
        }

        internal val modelUnconfirmed: Boolean get() = isChoiceUnconfirmed(null)

        private fun choiceKey(configId: String): String {
            val category = runtime.value.configOptions.firstOrNull { it.id == configId }?.category
            return category?.takeIf { it == "model" || it == "mode" || it == "thought_level" } ?: configId
        }

        // A late catalogue can introduce (or drop) the category of a setting such as effort.
        // Keep both the wire id and its category at dispatch until an actual confirmation.
        private fun unresolvedIds(id: String): Set<String> {
            if (unconfirmed.isEmpty()) return emptySet()
            val key = choiceKey(id)
            return unconfirmed.filter { (field, category) -> field == id || category == key || choiceKey(field) == key }.keys
        }

        internal fun isChoiceUnconfirmed(configId: String?): Boolean = unresolvedIds(configId ?: "model").isNotEmpty()

        internal suspend fun applyAgyChoices(
            cli: ConversationCliSession,
            recheckTarget: (suspend () -> Unit)?,
        ): List<String> {
            val revised = cli.agyRevision != null
            val initial = runtime.value
            val pending = cli.configValues.filterValues { it.isNotBlank() }.toMutableMap()
            val wanted = linkedMapOf<String, String>()
            var adjustment: Pair<String, String>? = null

            fun takeChoice(key: String, legacy: String?): String? {
                val configured = initial.option(key)?.let { pending.remove(it.id) }
                val fallback = pending.remove(key)
                return legacy?.takeIf { it.isNotBlank() } ?: configured ?: fallback
            }

            val savedModel = takeChoice("model", cli.modelId)
            val mode = takeChoice("mode", cli.modeId)
            val initialLevel = initial.option("thought_level")
            val explicitLevel = !cli.inheritedThoughtLevel &&
                ("thought_level" in pending || initialLevel != null && initialLevel.id in pending)
            val model = if (savedModel != null && explicitLevel) initial.variantFamily(savedModel) ?: savedModel else savedModel
            if (!isOpen || revised && (!reopened || sessionId != cli.acpSessionId)) {
                return listOf(model ?: mode ?: "session")
            }
            recheckTarget?.invoke()
            if (model != null) {
                val info = runtime.value
                val field = info.option("model")
                val offered = field?.options?.any { it.id == model } == true
                val listedLegacy = info.models.any { it.id == model }
                val legacy = model == cli.modelId && (!offered || listedLegacy)
                val id = if (legacy) null else field?.id ?: "model"
                if (!info.matchesModel(model) || modelUnconfirmed) {
                    val listed = if (legacy) listedLegacy else offered
                    if (recheckTarget == null && info.hasModelCatalog && !modelUnconfirmed && !listed) return listOf(model)
                    val failure = confirmAgyChoice(id, model) { it.matchesModel(model) }
                    if (failure != null) return listOf(model)
                    recheckTarget?.invoke()
                }
            }

            // Changing the model can replace both the option IDs and the supported values.
            var legacyMode = false
            if (mode != null) {
                val info = runtime.value
                val field = info.option("mode")
                legacyMode = !cli.modeId.isNullOrBlank() && field?.currentValue != mode &&
                    field?.options?.any { it.id == mode } != true
                if (legacyMode) {
                    if (info.currentModeId != mode || isChoiceUnconfirmed("mode")) {
                        if (recheckTarget == null && info.modes.none { it.id == mode }) return listOf(mode)
                        val failure = confirmChoice("session/set_mode", null, mode) { it.currentModeId == mode }
                        if (failure != null) return listOf(mode)
                        recheckTarget?.invoke()
                    }
                } else {
                    pending[field?.id ?: "mode"] = mode
                }
            }
            for ((key, value) in pending) {
                val info = runtime.value
                val level = key == "thought_level" || initialLevel?.id == key || info.option("thought_level")?.id == key
                val option = if (level) info.option("thought_level") else info.configOptions.firstOrNull { it.id == key }
                val id = option?.id ?: initialLevel?.id?.takeIf { level } ?: key
                val label = "${option?.name?.takeIf { it.isNotBlank() } ?: id}=$value"
                wanted[id] = value
                if (option?.currentValue == value && !isChoiceUnconfirmed(id)) continue
                if (recheckTarget == null && option?.options?.any { it.id == value } != true) return listOf(label)
                val failure = confirmAgyChoice(id, value) { current ->
                    current.configOptions.any { it.id == id && it.currentValue == value }
                }
                recheckTarget?.invoke()
                if (failure == null) continue
                if (!level || !cli.inheritedThoughtLevel || failure != AcpChoiceFailure.LEVEL_UNAVAILABLE) {
                    return listOf(label)
                }
                val actual = runtime.value.option("thought_level") ?: return listOf(label)
                if (actual.id != id || actual.currentValue.isBlank() || actual.currentValue == value ||
                    actual.options.none { it.id == actual.currentValue }
                ) return listOf(label)
                adjustment = value to actual.currentValue
                wanted[id] = actual.currentValue
            }

            fun unmet(): String? {
                val now = runtime.value
                if (!isOpen || revised && sessionId != cli.acpSessionId) return model ?: mode ?: "session"
                unconfirmed.keys.firstOrNull()?.let { return it }
                if (model != null && !now.matchesModel(model)) return model
                if (legacyMode && now.currentModeId != mode) return mode
                for ((id, value) in wanted) {
                    if (now.configOptions.none { it.id == id && it.currentValue == value }) return "$id=$value"
                }
                return null
            }
            recheckTarget?.invoke()
            unmet()?.let { return listOf(it) }
            if (runtime.value.adjustedThoughtLevel != adjustment) {
                _runtime.update { it.copy(adjustedThoughtLevel = adjustment) }
            }
            currentCoroutineContext()[AgyRevisionSend]?.verifyChoices = {
                if (unmet() != null) throw AgyRevisionSend.Reopen(keepSession = true)
            }
            return emptyList()
        }

        internal suspend fun confirmAgyChoice(
            configId: String?,
            value: String,
            matches: (AcpRuntimeInfo) -> Boolean,
        ): AcpChoiceFailure? {
            val info = runtime.value
            val model = info.option("model")
            // The provider list can retain a legacy ID even after the family picker returns.
            val legacy = configId == null || model != null && configId == model.id &&
                model.currentValue != value && model.options.none { it.id == value } &&
                (info.currentModelId == value || info.models.any { it.id == value })
            return if (legacy) confirmChoice("session/set_model", null, value, matches)
            else confirmChoice("session/set_config_option", configId, value, matches)
        }

        private suspend fun confirmChoice(
            method: String,
            configId: String?,
            value: String,
            matches: (AcpRuntimeInfo) -> Boolean,
        ): AcpChoiceFailure? {
            if (operation.holdsLock(promptOwner)) return AcpChoiceFailure.CHANGED
            return operation.withLock {
                if (!isOpen) return@withLock AcpChoiceFailure.CHANGED
                val mode = method == "session/set_mode"
                val field = if (mode) "mode" else configId ?: "model"
                if (!isChoiceUnconfirmed(field)) {
                    // A load can return just modes while an ordered model catalogue is still in flight.
                    if (reopened && choiceKey(field) == "model" && !runtime.value.hasModelCatalog && !matches(runtime.value)) {
                        withTimeoutOrNull(1_000L) { runtime.first { it.hasModelCatalog } }
                    }
                    currentCoroutineContext().ensureActive()
                    if (!isOpen) return@withLock AcpChoiceFailure.CHANGED
                    if (!isChoiceUnconfirmed(field) && matches(runtime.value)) return@withLock null
                }
                // Each write has its own signal. StateFlow can otherwise conflate an actual
                // confirmation with an identical value cached before this request.
                val update = MutableStateFlow<Boolean?>(null)
                fun reported(info: AcpRuntimeInfo): Boolean? = when {
                    configId != null -> info.configOptions.singleOrNull { it.id == configId }
                        ?.currentValue?.takeIf { it.isNotBlank() }?.let { it == value }
                    mode -> info.currentModeId?.let { it == value }
                    info.currentModelId != null -> info.currentModelId == value
                    info.configOptions.any { (it.id == "model" || it.category == "model") && it.currentValue.isNotBlank() } ->
                        info.matchesModel(value)
                    else -> null
                }
                var direct: Boolean? = null
                var wrongSession = false
                var unresolved = emptySet<String>()
                val params = buildJsonObject {
                    put("sessionId", sessionId)
                    when {
                        configId != null -> {
                            put("configId", configId)
                            put("value", value)
                        }
                        mode -> put("modeId", value)
                        else -> put("modelId", value)
                    }
                }
                try {
                    val owner = currentCoroutineContext()
                    client.request(method, params, timeoutMs = AcpSessionManager.PROBE_TIMEOUT_MS, onWriting = {
                        owner.ensureActive()
                        if (!isOpen) throw AcpClosedException("ACP session is no longer current")
                        // After a failed setter a matching notification may belong to its old
                        // request. Only a response linked by RPC id can resolve that ambiguity.
                        unresolved = unresolvedIds(field)
                        if (field !in unconfirmed) unconfirmed = unconfirmed + (field to choiceKey(field))
                        if (unresolved.isEmpty()) onChoiceUpdate = { info ->
                            reported(info)?.let { update.value = it }
                        }
                    }) { response ->
                        val result = response as? JsonObject
                        if (result != null && "sessionId" in result && result.str("sessionId") != sessionId) {
                            wrongSession = true
                        } else if (result != null && isOpen) {
                            applySessionState(result)
                            direct = reported(AcpRuntimeInfo(
                                configOptions = if (result["configOptions"] is JsonArray) runtime.value.configOptions else emptyList(),
                                models = runtime.value.models,
                                currentModelId = result.obj("models")?.str("currentModelId"),
                                currentModeId = result.obj("modes")?.str("currentModeId"),
                            ))
                        }
                    }
                    if (wrongSession || !isOpen) return@withLock AcpChoiceFailure.CHANGED
                    val confirmed = direct ?: if (unresolved.isEmpty()) {
                        withTimeoutOrNull(3_000L) { update.first { it == true } } ?: update.value
                    } else null
                    currentCoroutineContext().ensureActive()
                    when {
                        confirmed == null -> AcpChoiceFailure.UNCONFIRMED
                        !confirmed || !isOpen || !matches(runtime.value) -> AcpChoiceFailure.CHANGED
                        else -> {
                            unconfirmed = unconfirmed - unresolved - field
                            null
                        }
                    }
                } catch (error: AcpException) {
                    val rejected = error.data as? JsonObject
                    if (rejected != null && ("sessionId" in rejected && rejected.str("sessionId") != sessionId ||
                            "configId" in rejected && rejected.str("configId") != configId ||
                            "value" in rejected && rejected.str("value") != value)
                    ) return@withLock AcpChoiceFailure.CHANGED
                    when (error.reopenStep(sessionId)) {
                        Step.UNSUPPORTED -> {
                            // No handler ran. An equivalent supported method can still report its own value.
                            if (unresolved.isEmpty() && update.value == null) unconfirmed = unconfirmed - field
                            AcpChoiceFailure.UNSUPPORTED
                        }
                        Step.REJECTED -> {
                            // A method error, an incomplete catalogue or an unrelated invalid parameter
                            // says nothing about whether the new model supports the inherited level.
                            if (configId != null && choiceKey(configId) == "thought_level" &&
                                error.message?.startsWith("Thinking level ${JsonPrimitive(value)} is not offered for model ") == true &&
                                unresolved.isEmpty() && update.value == null && isOpen
                            ) {
                                unconfirmed = unconfirmed - field
                                AcpChoiceFailure.LEVEL_UNAVAILABLE
                            } else AcpChoiceFailure.REJECTED
                        }
                        else -> AcpChoiceFailure.UNCONFIRMED
                    }
                } catch (_: IOException) {
                    AcpChoiceFailure.UNCONFIRMED
                } finally {
                    onChoiceUpdate = null
                }
            }
        }

        suspend fun setConfigOption(configId: String, value: String) {
            if (agent.isBuiltInAgy) {
                val failure = confirmAgyChoice(configId, value) { info ->
                    if (info.option("model")?.id == configId) info.matchesModel(value)
                    else info.configOptions.any { it.id == configId && it.currentValue == value }
                }
                check(failure == null) { "ACP option not confirmed: $configId" }
                return
            }
            val previous = configEpoch
            client.request("session/set_config_option", buildJsonObject {
                put("sessionId", sessionId)
                put("configId", configId)
                put("value", value)
            }) { result ->
                ((result as? JsonObject)?.get("configOptions") as? JsonArray)?.let(::updateOptions)
            }
            if (previous == configEpoch) {
                _runtime.update { info ->
                    info.copy(configOptions = info.configOptions.map { if (it.id == configId) it.copy(currentValue = value) else it })
                }
            }
        }

        private fun AcpRuntimeInfo.withOptions(values: List<AcpConfigOption>): AcpRuntimeInfo {
            val next = copy(configOptions = values)
            if (!agent.isBuiltInAgy) return next
            val family = next.option("model")?.currentValue
            val level = next.option("thought_level")?.currentValue
            if ((family == null || family == option("model")?.currentValue) &&
                (level == null || level == option("thought_level")?.currentValue)
            ) return next
            // AGY reports later switches through configOptions alone. Retire the old full ID
            // without inventing a new one or carrying an earlier level adjustment across models.
            return next.copy(
                currentModelId = currentModelId?.takeIf { !family.isNullOrBlank() && next.matchesModel(it) },
                adjustedThoughtLevel = null,
            )
        }

        private fun updateOptions(options: JsonArray) {
            val listener = onChoiceUpdate
            val values = parseConfigOptions(options)
            configEpoch++
            _runtime.update { it.withOptions(values) }
            listener?.invoke(AcpRuntimeInfo(configOptions = values, models = runtime.value.models))
        }

        suspend fun setModel(modelId: String) {
            if (agent.isBuiltInAgy) {
                check(confirmAgyChoice(null, modelId) { it.matchesModel(modelId) } == null) { "ACP model change not confirmed" }
                return
            }
            client.request("session/set_model", buildJsonObject {
                put("sessionId", sessionId)
                put("modelId", modelId)
            })
            _runtime.update { it.copy(currentModelId = modelId) }
        }

        suspend fun setMode(modeId: String) {
            if (agent.isBuiltInAgy) {
                check(confirmChoice("session/set_mode", null, modeId) { it.currentModeId == modeId } == null) {
                    "ACP mode change not confirmed"
                }
                return
            }
            client.request("session/set_mode", buildJsonObject {
                put("sessionId", sessionId)
                put("modeId", modeId)
            })
            _runtime.update { it.copy(currentModeId = modeId) }
        }

        /** Stops listening to this session and, best effort, tells the agent it may drop it. */
        suspend fun close() {
            if (channels.remove(sessionId, this)) {
                cancelTurn()
                releaseSession(sessionId)
            }
        }

        internal fun cancelTurn() {
            turn?.scope?.cancel()
            _runtime.update { it.copy(commands = emptyList(), commandsReady = false) }
        }

        internal fun permissionGuard(): () -> Boolean {
            val current = turn
            return { current != null && current === turn && current.active && isOpen }
        }

        internal suspend fun askPermission(request: AcpPermissionRequest): AcpPermissionOutcome {
            val current = turn?.takeIf { it.active && isOpen } ?: return AcpPermissionOutcome.Cancelled
            if (request.toolCall.str("sessionId")?.let { it != sessionId } == true) return AcpPermissionOutcome.Cancelled
            if (agent.isBuiltInAgy && (request.toolCallId.isBlank() || !current.permissions.add(request.toolCallId))) {
                return AcpPermissionOutcome.Cancelled
            }
            return try {
                current.scope.async {
                    if (turn !== current || !current.active || !isOpen) AcpPermissionOutcome.Cancelled
                    else current.onPermission(request)
                }.await().takeIf { outcome ->
                    turn === current && current.active && isOpen && (outcome !is AcpPermissionOutcome.Selected ||
                        request.options.count { it.optionId == outcome.optionId } == 1)
                } ?: AcpPermissionOutcome.Cancelled
            } catch (_: CancellationException) {
                AcpPermissionOutcome.Cancelled
            }
        }

        internal fun onUpdate(update: JsonObject) {
            receiveReplay?.invoke(update)
            val kind = update.str("sessionUpdate") ?: return
            val current = turn?.takeIf { it.receiving }
            if (current == null && kind in setOf("tool_call_update", "task_notification", "task_update")) {
                onBackgroundUpdate?.invoke(update)
                return
            }
            current?.record?.let { record ->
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
                "current_mode_update" -> {
                    val listener = onChoiceUpdate
                    val mode = update.str("currentModeId")
                    _runtime.update { it.copy(currentModeId = mode) }
                    listener?.invoke(AcpRuntimeInfo(currentModeId = mode))
                }
                "config_option_update" -> (update["configOptions"] as? JsonArray)?.let(::updateOptions)
                "compaction_update" -> {
                    val id = update.str("compactionId")?.takeIf(String::isNotBlank)
                        ?: update.long("compactionId")?.toString() ?: return
                    val fresh = seenCompactions.add(id)
                    if (current == null) return
                    val status = update.str("status") ?: return
                    val previous = current.compactions[id]
                    when (status) {
                        "in_progress" -> if (!fresh || !current.active) return
                        "completed" -> if (previous != "in_progress") return
                        "cancelled", "failed" -> if (previous == null || previous == status) return
                        else -> return
                    }
                    current.compactions[id] = status
                    if (status == "completed") current.observeBoundary()
                    current.onUpdate(update)
                }
                "usage_update" -> {
                    current?.providerUsage?.invoke(update.obj("usage") ?: update)
                    val used = update.long("used")
                    if (current != null && used != null && used > 0) {
                        lastPromptUsed = used
                        if (current.toolFinished) {
                            current.toolFinished = false
                            current.observeBoundary()
                        }
                    }
                    _runtime.update { it.copy(usedTokens = lastPromptUsed, contextTokens = update.long("size")) }
                }
                "session_info_update" -> update.str("title")?.let { title -> _runtime.update { it.copy(title = title) } }
                "user_message_chunk" -> if (current == null) replayHadHistory = true
                else -> {
                    if (current == null) {
                        if (kind == "agent_message_chunk") replayHadHistory = true
                        return
                    }
                    val call = update.str("toolCallId")
                    val known = call != null && (call in current.tools || call in current.permissions)
                    if (!current.active && kind != "tool_call_update" && kind != "task_notification" && kind != "task_update" &&
                        !(kind == "tool_call" && known && update.str("status") in setOf("completed", "failed"))
                    ) return
                    if (kind == "tool_call") {
                        if (call != null) current.tools.add(call)
                        if (current.inspection == null) current.observeBoundary()
                    }
                    // A previous ask_question can finish at the start of a new turn. Route the
                    // receipt normally, but don't count it as output or reset this reply's error.
                    if (kind == "tool_call" || kind == "tool_call_update" && (known || !agent.isBuiltInAgy)) {
                        current.hasOutput = true
                        current.resetMessageSegment()
                        if (update.str("status") in setOf("completed", "failed")) current.toolFinished = true
                    }
                    if (kind == "agent_message_chunk") {
                        val content = update.obj("content")
                        if (content?.str("type") == "text") {
                            content.str("text")?.let { current.observeMessage(it, update.str("messageId")) }
                        }
                    } else if (kind == "agent_thought_chunk") {
                        val content = update.obj("content")
                        if (content?.str("type") == "text" && content.str("text") != null) {
                            current.observeThought(update.str("messageId"))
                        }
                    }
                    current.onUpdate(update)
                }
            }
        }

        internal fun applySessionState(result: JsonObject?) {
            result ?: return
            _runtime.update { previous ->
                val info = (result["configOptions"] as? JsonArray)?.let { previous.withOptions(parseConfigOptions(it)) }
                    ?: previous
                val models = result.obj("models")
                val modes = result.obj("modes")
                info.copy(
                    models = (models?.get("availableModels") as? JsonArray)?.mapNotNull { model ->
                        val obj = model as? JsonObject ?: return@mapNotNull null
                        AcpChoice(obj.str("modelId") ?: return@mapNotNull null, obj.str("name").orEmpty(), obj.str("description"))
                    } ?: info.models,
                    currentModelId = models?.str("currentModelId") ?: info.currentModelId,
                    modes = (modes?.get("availableModes") as? JsonArray)?.mapNotNull { mode ->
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

        private fun hasReplayPayload(content: JsonObject?): Boolean = when (content?.str("type")) {
            "text" -> content.str("text")?.hasVisibleAgyText() == true
            "image", "audio" -> !content.str("data").isNullOrBlank()
            "resource" -> !content.obj("resource")?.str("uri").isNullOrBlank()
            "resource_link" -> !content.str("uri").isNullOrBlank()
            else -> false
        }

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

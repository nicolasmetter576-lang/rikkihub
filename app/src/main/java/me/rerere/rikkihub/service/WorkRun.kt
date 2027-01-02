package me.rerere.rikkihub.service

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import me.rerere.rikkihub.data.cli.AgyGenerationEvidence
import me.rerere.rikkihub.data.cli.AgyProfileStore
import me.rerere.rikkihub.data.cli.AgyPromptInput
import me.rerere.rikkihub.data.cli.AgyTextRange
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliHistory
import me.rerere.rikkihub.data.cli.obj
import okio.utf8Size
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.TOOL_STEP_START_KEY
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.core.ToolExecutionContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.rikkihub.data.board.WorkOperation
import me.rerere.rikkihub.data.board.internalRecord
import me.rerere.rikkihub.data.board.expiredCall
import me.rerere.rikkihub.data.board.evidence
import me.rerere.common.prompt.PromptTexts
import me.rerere.rikkihub.data.ai.prompts.promptTexts
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.ToolOverride
import me.rerere.rikkihub.data.board.WorkCoverage
import me.rerere.rikkihub.data.board.WorkDelivery
import me.rerere.rikkihub.data.board.WorkKind
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.data.board.WorkStage
import me.rerere.rikkihub.data.board.WorkTask
import me.rerere.rikkihub.data.board.WorkVersion
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.cli.AcpPromptResult
import me.rerere.rikkihub.data.board.callPosition
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.cli.str
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.model.toMessageNode
import me.rerere.rikkihub.utils.JsonInstant
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Immutable per-step mapping between model-visible assistant part indices and unprojected original
 * part slots. Independent of [WorkRun] so ordinary chats without a [WorkRun], [GenerationLoop]
 * (`CompletedTools` original-slot keys, `COLLABORATION_GRANT`, `freehandOutput`), and [ChatService]
 * streaming/stop/rollback all share the exact same slot resolution.
 */
internal data class StepSlotMap(
    val messageId: Uuid,
    val rootMessageId: Uuid = messageId,
    val publicBase: UIMessage? = null,
    val modelBase: UIMessage? = null,
    val originalPrefixSize: Int = publicBase?.parts?.size ?: 0,
    val projectedPrefixSlots: List<Int?>? = modelBase?.sourceSlots,
) {
    val projectedPrefixSize: Int
        get() = projectedPrefixSlots?.size ?: modelBase?.parts?.size ?: 0

    fun isSyntheticPrefixSlot(preStripModelIndex: Int): Boolean =
        projectedPrefixSlots != null &&
            preStripModelIndex in projectedPrefixSlots.indices &&
            projectedPrefixSlots[preStripModelIndex] == null

    /**
     * Resolves a pre-strip model part index to its unprojected original slot.
     * Returns `null` ONLY for explicit synthetic prefix slots (e.g. `[Correction]`).
     */
    fun modelToOriginal(preStripModelIndex: Int): Int? {
        val prefixSize = projectedPrefixSize
        if (preStripModelIndex < prefixSize) {
            val slots = projectedPrefixSlots ?: return preStripModelIndex
            return if (preStripModelIndex < slots.size) slots[preStripModelIndex] else null
        }
        return originalPrefixSize + (preStripModelIndex - prefixSize)
    }

    /**
     * Resolves a possibly preview-stripped frame index using [partSourceIndexes] (when present)
     * against this frozen step prefix map.
     */
    fun frameToOriginal(frameIndex: Int, partSourceIndexes: List<Int>?): Int? {
        val preStrip = partSourceIndexes?.getOrNull(frameIndex) ?: frameIndex
        return modelToOriginal(preStrip)
    }

    /** Finds the unique visible model index for an unprojected original slot, or `null` if hidden. */
    fun originalToModel(originalSlot: Int): Int? {
        val prefixSize = projectedPrefixSize
        val slots = projectedPrefixSlots
        if (originalSlot < originalPrefixSize) {
            if (slots == null) return originalSlot.takeIf { it < prefixSize }
            val match = slots.indices.singleOrNull { it < prefixSize && slots[it] == originalSlot }
            return match
        }
        return prefixSize + (originalSlot - originalPrefixSize)
    }

    /** Preserves the frozen step-start bases across a step-base attempt replacement (`a1 -> a2`). */
    fun forAttemptReplacement(newMessageId: Uuid): StepSlotMap = copy(messageId = newMessageId)

    companion object {
        fun forNewAssistant(messageId: Uuid): StepSlotMap = StepSlotMap(
            messageId = messageId,
            rootMessageId = messageId,
            publicBase = null,
            modelBase = null,
            originalPrefixSize = 0,
            projectedPrefixSlots = null,
        )

        fun fromBases(publicBase: UIMessage, modelBase: UIMessage): StepSlotMap {
            val slots = modelBase.sourceSlots
            val frozenSlots = when {
                slots != null && slots.size < modelBase.parts.size -> {
                    val s = slots.size
                    val extraTail = modelBase.parts.size - s
                    val pubTailStart = publicBase.parts.size - extraTail
                    val maxMapped = (slots.filterNotNull().maxOrNull() ?: -1)
                    val tailMatchesPublic = pubTailStart > maxMapped &&
                        pubTailStart >= 0 &&
                        (0 until extraTail).all { offset ->
                            val mPart = modelBase.parts[s + offset]
                            val pPart = publicBase.parts[pubTailStart + offset]
                            when {
                                mPart is UIMessagePart.Tool && pPart is UIMessagePart.Tool ->
                                    mPart.toolCallId == pPart.toolCallId &&
                                        mPart.toolName == pPart.toolName &&
                                        mPart.input == pPart.input
                                mPart !is UIMessagePart.Tool && pPart !is UIMessagePart.Tool ->
                                    mPart::class == pPart::class
                                else -> false
                            }
                        }
                    if (tailMatchesPublic) {
                        List(modelBase.parts.size) { idx ->
                            if (idx < s) slots[idx] else pubTailStart + (idx - s)
                        }
                    } else {
                        slots.toList()
                    }
                }
                slots != null -> slots.toList()
                modelBase.parts.size == publicBase.parts.size -> null
                else -> List(modelBase.parts.size) { idx -> idx.takeIf { it < publicBase.parts.size } }
            }
            return StepSlotMap(
                messageId = modelBase.id,
                rootMessageId = publicBase.id,
                publicBase = publicBase,
                modelBase = modelBase,
                originalPrefixSize = publicBase.parts.size,
                projectedPrefixSlots = frozenSlots,
            )
        }
    }
}

@Serializable
internal data class WorkTarget(
    val branch: String,
    val authorization: String,
    val tool: String = "",
    val identity: String = "",
    val model: String? = null,
    val version: String? = null,
    val workerModel: String? = null,
    val inboxId: String? = null,
    val parentAttempt: Int = 0,
    val deliveryAnchor: String? = null,
    val forwardedFrom: String? = null,
    val process: String = "",
    val permissionEpoch: String? = null,
    val format: Int = 0,
    val synchronous: Boolean? = null,
    val recipient: String? = null,
    val directory: String? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val lookupVersion: String? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val reply: String? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val source: String? = null,
)

internal suspend fun <T> WorkRun?.withProviderQueue(block: suspend (suspend () -> Unit) -> T): T {
    val owner = this ?: return block {}
    val slot = owner.slot
    if (slot == null) return block { owner.checkRequest() }
    return slot.whileWaiting("connection") { resume ->
        block {
            resume()
            owner.checkRequest()
        }
    }
}

/** Installed for a single claimed attempt. The durable wait and its ACP stop permission are separate. */
internal class WorkRun(
    val ledger: WorkLedger,
    val task: WorkTask,
    val target: WorkTarget,
    val config: CollaborationConfig,
    val events: List<WorkDelivery>,
    val delivery: String?,
    val resuming: Boolean,
    private val workspaceId: String? = null,
    val resumedText: String? = null,
    val resumedVersion: String? = null,
    private val deliveryVersion: String? = target.version,
    internal val slot: WorkCoordinator.Slot? = null,
    private val withheld: Set<String> = emptySet(),
    private val interruptedBatch: List<WorkOperation> = emptyList(),
    private val freehand: Boolean = false,
    private val filesScope: String? = null,
    private val lookupLocation: suspend (String) -> String? = { null },
    private val recipientSource: (String, String?) -> String? = { _, _ -> null },
    private val current: suspend () -> Boolean,
) : AbstractCoroutineContextElement(Key) {

    val files = WorkFiles(ledger, task, workspaceId, current)
    @Volatile var waiting = false
        private set
    @Volatile var uncertain = false
        private set
    @Volatile var continuingText = resumedText != null
    suspend fun mayContinueText(): Boolean = config.autoContinue && !waiting && approvalCurrent()
    suspend fun approvalCurrent(): Boolean = current() && ledger.canExecute(task)

    suspend fun checkRequest() {
        check(current()) { "原任务或授权已变化，未发送。" }
        if (!ledger.canStartRequest(task)) throw kotlinx.coroutines.CancellationException("任务已暂停或结束。")
    }
    var approvalMessage: String? = null
    suspend fun parentWaiting(): Boolean {
        val id = task.parentId ?: return false
        val parent = ledger.get(id) ?: return false
        return !parent.status.terminal && task.id in parent.waitIds
    }
    @Volatile var failure: String? = null
    @Volatile var body: String? = null
        private set
    @Volatile var sent = false
        private set
    @Volatile var received = false
        private set
    private var reportedTokens = 0L
    suspend fun usage(tokens: Int?) {
        if (tokens == null || tokens <= 0) return
        reportedTokens += tokens.toLong()
        ledger.recordUsage(task, reportedTokens)
    }

    var historyOmitted = false
        private set
    private var inputAfterDelivery: List<UIMessage>? = null
    private val deliveryBodies = mutableListOf<String>()
    internal var deliveryMetadata: JsonObject? = null
        private set
    val replyId get() = latest?.id
    private val documents = linkedMapOf<String, DeliveryFile>()
    var deliveryParts: List<JsonObject> = emptyList()
        private set
    private var projectedJson: String? = null
    private var historyFieldKey: String? = null
    private var preparedAgy: PreparedAgyDelivery? = null
    internal val hasPendingDelivery: Boolean get() = resuming && !received && deliveryBodies.isNotEmpty()
    @Volatile var receivingParts = false
    val documentPaths: List<String> get() = documents.keys.toList()
    val awaitingOriginal: Boolean get() = deliveryVersion != null && documents.values.any {
        it.version.id == deliveryVersion && it.receivedBytes != it.version.bytes
    }
    val resourceUri get() = "rikkihub://work/${task.id}/${task.attempt}"
    private fun resourceBlock(content: String) = buildJsonObject {
        put("type", "resource")
        putJsonObject("resource") {
            put("uri", resourceUri)
            put("mimeType", "application/json")
            put("text", content)
        }
    }

    fun resource(): JsonObject = resourceBlock(checkNotNull(delivery))

    private fun exceedsCap(agent: CliAgent, systemPrompt: String, block: JsonObject): Boolean {
        val maxMessage = agent.maxMessageBytes
        val maxTurn = agent.maxTurnBytes
        if (maxMessage == null && maxTurn == null) return false
        val message = block.toString().toByteArray().size.toLong()
        if (maxTurn != null && message + systemPrompt.toByteArray().size > maxTurn) return true
        return maxMessage != null && message > maxMessage
    }

    fun needsDocument(agent: CliAgent): Boolean =
        delivery != null && exceedsCap(agent, "", resource())

    fun historyRoom(agent: CliAgent, systemPrompt: String): Int {
        if (agent.maxMessageBytes == null && agent.maxTurnBytes == null) return CliHistory.INLINE_HISTORY_MAX_BYTES
        // If the event already needs a file, its compact projection will be sized again below.
        if (needsDocument(agent)) return CliHistory.INLINE_HISTORY_MAX_BYTES
        val blocks = delivery?.let { listOf(resourceBlock(it)) }.orEmpty()
        return CliHistory.historyBudget(agent, systemPrompt, blocks)
    }

    /** A short manifest never counts as full coverage. Files last only for the receiving prompt. */
    suspend fun project(
        agent: CliAgent,
        profile: File,
        context: String? = null,
        allowRead: Boolean = true,
        systemPrompt: String = "",
        requiredContext: String? = null,
    ): JsonObject {
        val incoming = JsonInstant.parseToJsonElement(checkNotNull(delivery)).jsonObject
        val payload = if (requiredContext.isNullOrBlank()) incoming else
            JsonObject(incoming + ("context" to JsonPrimitive(requiredContext)))
        val record = currentCoroutineContext()[ContextRun]
        fun fits(block: JsonObject) = !exceedsCap(agent, systemPrompt, block)
        fun withHistory(body: JsonObject): JsonObject {
            val baseJson = body.toString()
            val base = resourceBlock(baseJson)
            if (context.isNullOrBlank()) {
                projectedJson = baseJson
                historyFieldKey = null
                return base
            }
            val key = if ("context" in body) "history" else "context"
            val combinedJson = JsonObject(body + (key to JsonPrimitive(context))).toString()
            val combined = resourceBlock(combinedJson)
            if (fits(combined) && CliHistory.historyBudget(agent, systemPrompt, listOf(combined)) > 0) {
                projectedJson = combinedJson
                historyFieldKey = key
                return combined
            }
            historyOmitted = true
            record?.add("status", "来信已优先保留", "历史补充内容超过单轮容量，未附上。", "AGY")
            projectedJson = baseJson
            historyFieldKey = null
            return base
        }
        if (fits(resourceBlock(payload.toString())) || freehand || !allowRead) return withHistory(payload)
        check(current()) { "授权或上下文已变更，未开放文档。" }
        suspend fun reference(versionId: String, eventId: String? = null, kind: String = "document"): JsonObject {
            val version = checkNotNull(ledger.version(versionId))
            val name = "result-${Uuid.random()}.txt"
            val path = "${AgyProfileStore.GUEST_DIR}/$name"
            val target = File(profile, name)
            withContext(Dispatchers.IO) {
                Files.newOutputStream(target.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW).use { out ->
                    documents[path] = DeliveryFile(target, version, eventId, kind)
                    ledger.copyTo(versionId, out)
                }
                check(target.setReadOnly() && target.length() == version.bytes)
            }
            return buildJsonObject {
                put("file", path)
                put("version", version.id)
                put("label", version.label)
                put("bytes", version.bytes)
                put("sha256", version.sha256)
            }
        }
        // Keep small letters inline when only a large attachment needs a reference.
        val compact = payload.toMutableMap()
        val notices = incoming.getValue("events").jsonArray.toMutableList()
        val replacements = mutableListOf<Pair<Int, suspend () -> Unit>>()
        for ((index, item) in notices.withIndex()) {
            val event = item.jsonObject
            event.str("version")?.let { id ->
                replacements += event.str("text").orEmpty().toByteArray().size to suspend {
                    notices[index] = JsonObject(notices[index].jsonObject - "text" +
                        ("document" to reference(id, event.str("id"), "text")))
                }
            }
            (event["files"] as? JsonArray)?.let { files ->
                val mutableFiles = files.toMutableList()
                for ((fileIndex, element) in files.withIndex()) {
                    val file = element.jsonObject
                    replacements += file.str("text").orEmpty().toByteArray().size to suspend {
                        mutableFiles[fileIndex] = reference(checkNotNull(file.str("version")), event.str("id"), "file")
                        notices[index] = JsonObject(notices[index].jsonObject + ("files" to JsonArray(mutableFiles)))
                    }
                }
            }
        }
        for ((key, id) in listOf("document" to deliveryVersion, "progress" to task.draftId)) {
            if (id != null && key in payload) replacements += payload.str(key).orEmpty().toByteArray().size to suspend {
                compact[key] = reference(id, null, key)
            }
        }
        for ((_, replace) in replacements.sortedByDescending { it.first }) {
            replace()
            compact["events"] = JsonArray(notices)
            if (fits(resourceBlock(JsonObject(compact).toString()))) return withHistory(JsonObject(compact))
        }
        compact["goal"] = reference(task.inputId, null, "goal")
        return withHistory(JsonObject(compact))
    }

    private class DeliveryFile(val file: File, val version: WorkVersion, val eventId: String?, val kind: String) {
        val coverage = FileReadCoverage.Document(file, version.bytes, version.sha256)
        val receivedBytes get() = coverage.receivedBytes
        fun snapshot() = coverage.snapshot()
    }

    suspend fun observeAgyRead(payload: JsonObject) {
        if (documents.isEmpty() || payload.str("error") != "") return
        val tool = payload.obj("toolCall") ?: return
        if (tool.str("name") != "read_file") return
        val args = tool.obj("args") ?: return
        val item = documents[args.str("Path")] ?: return
        val result = payload.str("result") ?: return
        withContext(Dispatchers.IO) {
            try {
                item.coverage.observe(args, result)
            } catch (_: java.io.IOException) {
                // The temporary file disappeared before the result could be verified.
            }
        }
    }

    fun releaseDocuments() {
        documents.values.forEach { it.file.delete() }
        documents.clear()
    }

    internal data class PublicSlotBackfill(
        val messageId: Uuid,
        val partIndex: Int,
        val tool: UIMessagePart.Tool,
        val nodeId: Uuid? = null,
        val selectIndex: Int? = null,
    )

    internal data class ReconciledMainHistory(
        val messages: List<UIMessage>,
        val publicBackfills: List<PublicSlotBackfill>,
        val verifiedPublicSlots: Map<Pair<Uuid, Int>, List<UIMessagePart>>,
        val changedFromNormalized: Boolean,
        val pendingAssistantId: Uuid? = null,
    )

    internal data class PreparedApprovalHistory(
        val ledgerMessages: List<UIMessage>,
        val approvalMessage: UIMessage,
    )

    internal data class NormalizedMainHistory(
        val messages: List<UIMessage>,
        val unreceivedCarrierEvents: Map<Uuid, Set<String>>,
        val unreceivedToolEvents: Map<Triple<Uuid, Int, Int>, Set<String>>,
    )

    private data class MainBaseState(
        val fullHistory: List<UIMessage>,
        val publicScope: List<UIMessage>,
        val projectedPublicScope: List<UIMessage>,
        val pendingAssistantId: Uuid? = null,
        val verifiedPublicSlots: Map<Pair<Uuid, Int>, List<UIMessagePart>> = emptyMap(),
        val unreceivedCarrierEvents: Map<Uuid, Set<String>> = emptyMap(),
        val unreceivedToolEvents: Map<Triple<Uuid, Int, Int>, Set<String>> = emptyMap(),
        val stepMaps: Map<Uuid, StepSlotMap> = emptyMap(),
        val attemptAliases: Map<Uuid, Uuid> = emptyMap(),
    )

    private val suffixLock = Any()
    private var deferredDelivery = false
    private var restoredApprovalBatch = false
    private var stashedSuffixOwnerId: Uuid? = null
    private var stashedSuffix: List<UIMessage> = emptyList()
    private var confirmedMainBase: MainBaseState? = null
    private var stagedBatchBase: MainBaseState? = null
    private var pendingDeliveryCandidate: MainBaseState? = null
    private var pendingInstalledPublicBatch: Pair<List<UIMessage>, List<UIMessage>>? = null
    private var pendingUnprojectedBatchChanged = false
    private var pendingFinalHistory: List<UIMessage>? = null

    internal fun ownsExpiredCall(messageId: Uuid, partIndex: Int, tool: UIMessagePart.Tool): Boolean {
        if (interruptedBatch.isEmpty() || tool.isExecuted) return false
        val expectedPos = "$messageId:$partIndex:${tool.toolCallId}"
        val original = interruptedBatch.firstOrNull {
            it.taskId == task.id &&
                it.attempt == task.attempt - 1 &&
                it.expiredCall &&
                it.operationId.callPosition(it.attempt) == expectedPos
        } ?: return false
        return matchesExpiredOperation(original, tool)
    }

    internal fun stashSuffixFor(assistantId: Uuid, suffix: List<UIMessage>) {
        synchronized(suffixLock) {
            if (suffix.isEmpty()) {
                stashedSuffixOwnerId = null
                stashedSuffix = emptyList()
            } else {
                stashedSuffixOwnerId = assistantId
                stashedSuffix = suffix
            }
        }
    }

    internal fun clearStashedSuffix() {
        synchronized(suffixLock) {
            stashedSuffixOwnerId = null
            stashedSuffix = emptyList()
        }
    }

    internal fun hasStashedSuffixFor(assistantId: Uuid): Boolean = synchronized(suffixLock) {
        val mainBase = stagedBatchBase ?: confirmedMainBase
        if (mainBase != null) {
            val pending = mainBase.pendingAssistantId
            pending != null &&
                resolveCanonicalId(pending, mainBase.attemptAliases) ==
                resolveCanonicalId(assistantId, mainBase.attemptAliases)
        } else {
            stashedSuffixOwnerId == assistantId && stashedSuffix.isNotEmpty()
        }
    }

    internal fun currentStepMap(messageId: Uuid): StepSlotMap? = synchronized(suffixLock) {
        val base = stagedBatchBase ?: confirmedMainBase ?: return@synchronized null
        findStepMapForId(messageId, base.stepMaps, base.attemptAliases)?.let {
            if (it.messageId == messageId) it else it.forAttemptReplacement(messageId)
        }
    }

    internal fun currentVerifiedPublicSlots(): Map<Pair<Uuid, Int>, List<UIMessagePart>> = synchronized(suffixLock) {
        (stagedBatchBase ?: confirmedMainBase)?.verifiedPublicSlots.orEmpty()
    }

    /** Registers a step-base attempt replacement (`a1 -> a2`) synchronously so WorkRun keeps slot/owner identity. */
    internal fun registerAttemptReplacement(oldId: Uuid, newId: Uuid, hasStepBase: Boolean) {
        if (!hasStepBase || oldId == newId) return
        synchronized(suffixLock) {
            fun MainBaseState.withAlias(): MainBaseState {
                val nextAliases = attemptAliases + (newId to oldId)
                val existingMap = findStepMapForId(oldId, stepMaps, attemptAliases)
                val nextStepMaps = if (existingMap != null) {
                    stepMaps + (newId to existingMap.forAttemptReplacement(newId))
                } else {
                    stepMaps
                }
                val nextPending = if (
                    pendingAssistantId != null &&
                    resolveCanonicalId(pendingAssistantId, nextAliases) == resolveCanonicalId(oldId, nextAliases)
                ) newId else pendingAssistantId
                return copy(
                    pendingAssistantId = nextPending,
                    stepMaps = nextStepMaps,
                    attemptAliases = nextAliases,
                )
            }
            confirmedMainBase = confirmedMainBase?.withAlias()
            stagedBatchBase = stagedBatchBase?.withAlias()
            pendingDeliveryCandidate = pendingDeliveryCandidate?.withAlias()
            if (stashedSuffixOwnerId == oldId) {
                stashedSuffixOwnerId = newId
            }
        }
    }

    /**
     * Initializes the main-task `(H, P, M)` base for first-segment runs or legacy cards that have
     * no persisted private history yet, establishing the same single slot mapping and unprojected base.
     */
    internal fun initializeMainBase(
        unprojectedPublic: List<UIMessage>,
        projectedPublic: List<UIMessage>,
        pendingAssistantId: Uuid? = null,
    ): List<UIMessage> {
        val verified = HashMap<Pair<Uuid, Int>, List<UIMessagePart>>()
        for (msg in unprojectedPublic) {
            if (msg.role != MessageRole.ASSISTANT) continue
            for ((idx, part) in msg.parts.withIndex()) {
                if (part is UIMessagePart.Tool && part.isExecuted) {
                    verified[msg.id to idx] = part.output
                }
            }
        }
        val initial = MainBaseState(
            fullHistory = unprojectedPublic,
            publicScope = unprojectedPublic,
            projectedPublicScope = projectedPublic,
            pendingAssistantId = pendingAssistantId,
            verifiedPublicSlots = verified,
        )
        val (modelView, withMaps) = buildModelViewFromBase(initial)
        synchronized(suffixLock) {
            confirmedMainBase = withMaps
            stagedBatchBase = null
            pendingDeliveryCandidate = null
            pendingInstalledPublicBatch = null
            pendingUnprojectedBatchChanged = false
            pendingFinalHistory = null
        }
        return modelView
    }

    /**
     * Projects the complete private history `H` using ChatService's authoritative unprojected
     * [unprojectedPublic] and `ContextPolicy.project` output [projectedPublic].
     * Delegates stale, cancelled-unsent, CLEAR, local-command pairs, exclusions, tool groups,
     * temporary replacements, and corrections strictly to [projectedPublic].
     */
    internal fun projectForModel(
        unprojectedPublic: List<UIMessage>,
        projectedPublic: List<UIMessage>,
    ): List<UIMessage> {
        val existing = synchronized(suffixLock) { confirmedMainBase }
        if (existing == null) {
            return initializeMainBase(unprojectedPublic, projectedPublic)
        }
        val updated = existing.copy(
            publicScope = unprojectedPublic,
            projectedPublicScope = projectedPublic,
        )
        val (modelView, withMaps) = buildModelViewFromBase(updated)
        synchronized(suffixLock) {
            confirmedMainBase = withMaps
            stagedBatchBase = null
        }
        return modelView
    }

    /**
     * Compatibility overload for callers that have not yet switched to passing ChatService's
     * precomputed `(unprojectedPublic, projectedPublic)`. Uses `ContextPolicy.project` directly
     * rather than a duplicate filter implementation.
     */
    internal fun projectForModel(
        reconciledMessages: List<UIMessage>,
        policy: ContextPolicy,
    ): List<UIMessage> {
        val existing = synchronized(suffixLock) { confirmedMainBase }
        val publicScope = existing?.publicScope ?: reconciledMessages.filterNot(::isPrivateDeliveryMessage)
        val projectedPublic = policy.project(
            Conversation(
                assistantId = Uuid.random(),
                messageNodes = publicScope.map { it.toMessageNode() },
            ),
        ).currentMessages
        return projectForModel(publicScope, projectedPublic)
    }

    /**
     * Installs the committed `(unprojectedPublic, projectedPublic)` pair produced by ChatService
     * for `ToolBatchCompleted` before completing `decision`. Consumed once by [restoreStashedSuffixIfSettled].
     */
    internal fun installPublicBatchScope(
        unprojectedPublic: List<UIMessage>,
        projectedPublic: List<UIMessage>,
    ) {
        synchronized(suffixLock) {
            pendingInstalledPublicBatch = unprojectedPublic to projectedPublic
        }
    }

    /** True when the last [restoreStashedSuffixIfSettled] modified unprojected `H` even if model `M` stayed equal. */
    internal fun hasPendingUnprojectedBatchChange(): Boolean = synchronized(suffixLock) {
        pendingUnprojectedBatchChanged
    }

    /** Advances the confirmed base ONLY after `ledger.storeHistory` commits durably. */
    internal fun confirmLedgerHistory(persistedFullHistory: List<UIMessage>) {
        synchronized(suffixLock) {
            val active = stagedBatchBase ?: confirmedMainBase
            if (active != null) {
                confirmedMainBase = active.copy(fullHistory = persistedFullHistory)
                stagedBatchBase = null
                pendingUnprojectedBatchChanged = false
            }
        }
    }

    /** Stages the final complete private history `H_final` when `GenerationLoop` ends `COMPLETED`. */
    internal fun stageFinalHistory(messages: List<UIMessage>) {
        val candidate = historyForLedger(messages)
        synchronized(suffixLock) {
            pendingFinalHistory = candidate
        }
    }

    /**
     * Persists staged `H_final` to [WorkLedger] AFTER `ChatService` confirms the final public reply
     * has committed to Room. No-op when nothing was staged or unchanged from confirmed base.
     */
    internal suspend fun commitFinalHistoryIfNeeded(): Boolean {
        val candidate = synchronized(suffixLock) { pendingFinalHistory } ?: return false
        val currentFull = synchronized(suffixLock) { (stagedBatchBase ?: confirmedMainBase)?.fullHistory }
        if (currentFull != null && candidate == currentFull) {
            synchronized(suffixLock) { pendingFinalHistory = null }
            return false
        }
        check(ledger.storeHistory(task, JsonInstant.encodeToString(candidate))) {
            "终态私有历史保存失败，已保留原任务记录。"
        }
        synchronized(suffixLock) {
            val active = stagedBatchBase ?: confirmedMainBase
            if (active != null) {
                confirmedMainBase = active.copy(fullHistory = candidate)
                stagedBatchBase = null
            }
            pendingFinalHistory = null
        }
        return true
    }

    private fun promoteCommittedDeliveryBase() {
        synchronized(suffixLock) {
            pendingDeliveryCandidate?.let {
                confirmedMainBase = it
                stagedBatchBase = null
                pendingUnprojectedBatchChanged = false
                pendingDeliveryCandidate = null
            }
        }
    }

    /**
     * Single-pass approval preparation for `GenerationLoop.gateApprovals`:
     * computes [historyForLedger] once, locates the unique assistant matching [targetAssistantId]
     * inside `H`, verifies every pending slot maps 1:1 between model and `H` (same callId/name/input),
     * and returns both the complete ledger list and the exact `H` assistant for atomic fingerprint registration.
     */
    internal fun prepareApprovalHistory(
        modelMessages: List<UIMessage>,
        targetAssistantId: Uuid,
        pendingModelIndices: List<Int>,
        stepMap: StepSlotMap? = null,
    ): PreparedApprovalHistory {
        val ledgerMessages = historyForLedger(modelMessages)
        val ledgerAssistant = ledgerMessages.singleOrNull { it.id == targetAssistantId && it.role == MessageRole.ASSISTANT }
            ?: error("待审批助手在私有历史中缺失或存在歧义，已保留原任务记录。")
        val modelAssistant = modelMessages.lastOrNull { it.id == targetAssistantId && it.role == MessageRole.ASSISTANT }
            ?: error("待审批助手在当前模型上下文中缺失，已保留原任务记录。")
        val effectiveMap = stepMap ?: currentStepMap(targetAssistantId)
        val mappedOriginalPending = HashSet<Int>(pendingModelIndices.size)
        for (modelIdx in pendingModelIndices) {
            val origSlot = effectiveMap?.modelToOriginal(modelIdx) ?: modelIdx
            val mTool = modelAssistant.parts.getOrNull(modelIdx) as? UIMessagePart.Tool
            val hTool = ledgerAssistant.parts.getOrNull(origSlot) as? UIMessagePart.Tool
            check(
                mTool != null && hTool != null &&
                    mTool.isPending && hTool.isPending &&
                    mTool.toolCallId == hTool.toolCallId &&
                    mTool.toolName == hTool.toolName &&
                    mTool.input == hTool.input &&
                    mappedOriginalPending.add(origSlot)
            ) {
                "待审批工具槽在私有历史与模型视图中不一致，已保留原任务记录。"
            }
        }
        val ledgerPendingSlots = ledgerAssistant.parts.indices.filterTo(HashSet()) { idx ->
            val part = ledgerAssistant.parts[idx]
            part is UIMessagePart.Tool && part.isPending
        }
        check(ledgerPendingSlots == mappedOriginalPending) {
            "待审批工具集合与私有历史不一致，已保留原任务记录。"
        }
        return PreparedApprovalHistory(ledgerMessages = ledgerMessages, approvalMessage = ledgerAssistant)
    }

    private fun buildModelViewFromBase(base: MainBaseState): Pair<List<UIMessage>, MainBaseState> {
        val publicById = base.publicScope.associateBy { it.id }
        val projectedById = base.projectedPublicScope.associateBy { it.id }
        val firstProjectedPublicId = base.projectedPublicScope.firstOrNull()?.id
        val firstProjectedInH = if (firstProjectedPublicId != null) {
            base.fullHistory.indexOfFirst { it.id == firstProjectedPublicId }
        } else {
            -1
        }
        val cutoffIndex = if (base.pendingAssistantId != null) {
            val canonical = resolveCanonicalId(base.pendingAssistantId, base.attemptAliases)
            base.fullHistory.indexOfLast { resolveCanonicalId(it.id, base.attemptAliases) == canonical }
                .takeIf { it >= 0 } ?: base.fullHistory.lastIndex
        } else {
            base.fullHistory.lastIndex
        }
        val stepMaps = HashMap<Uuid, StepSlotMap>(base.stepMaps)
        val modelMessages = ArrayList<UIMessage>(base.fullHistory.size)
        for (idx in 0..cutoffIndex) {
            val hMsg = base.fullHistory[idx]
            if (isPrivateDeliveryMessage(hMsg)) {
                if (firstProjectedInH >= 0 && idx < firstProjectedInH) continue
                val unreceivedEvents = base.unreceivedCarrierEvents[hMsg.id]
                if (!unreceivedEvents.isNullOrEmpty()) {
                    val split = isolateUnreceivedEventsFromEnvelope(hMsg, unreceivedEvents)
                    if (split != null) modelMessages += split
                } else {
                    modelMessages += hMsg
                }
                continue
            }
            val proj = projectedById[hMsg.id] ?: continue
            if (hMsg.role == MessageRole.ASSISTANT) {
                val overlaid = overlayPrivateToolOutputsOnProjected(
                    privateMsg = hMsg,
                    projectedPublicMsg = proj,
                    unreceivedToolEvents = base.unreceivedToolEvents,
                )
                val pubOriginal = publicById[hMsg.id] ?: hMsg
                stepMaps[overlaid.id] = StepSlotMap.fromBases(pubOriginal, overlaid)
                modelMessages += overlaid
            } else {
                modelMessages += proj
            }
        }
        return modelMessages to base.copy(stepMaps = stepMaps)
    }

    private fun overlayPrivateToolOutputsOnProjected(
        privateMsg: UIMessage,
        projectedPublicMsg: UIMessage,
        unreceivedToolEvents: Map<Triple<Uuid, Int, Int>, Set<String>>,
    ): UIMessage {
        val slots = projectedPublicMsg.sourceSlots
        var changed = false
        val parts = projectedPublicMsg.parts.mapIndexed { projIdx, part ->
            if (part !is UIMessagePart.Tool) return@mapIndexed part
            val origSlot = if (slots == null) projIdx else slots.getOrNull(projIdx)
            if (origSlot == null) return@mapIndexed part
            val privPart = privateMsg.parts.getOrNull(origSlot) as? UIMessagePart.Tool ?: return@mapIndexed part
            if (privPart.toolCallId != part.toolCallId ||
                privPart.toolName != part.toolName ||
                privPart.input != part.input
            ) return@mapIndexed part
            if (!privPart.isExecuted) {
                val updated = if (part.approvalState != privPart.approvalState || part.startedAt != privPart.startedAt) {
                    part.copy(approvalState = privPart.approvalState, startedAt = privPart.startedAt)
                } else {
                    part
                }
                if (updated != part) changed = true
                return@mapIndexed updated
            }
            val deliveryTail = mutableListOf<UIMessagePart>()
            for (outIdx in privPart.output.indices) {
                val outPart = privPart.output[outIdx]
                if (!isMarkedDeliveryPart(outPart)) continue
                val unreceived = unreceivedToolEvents[Triple(privateMsg.id, origSlot, outIdx)]
                if (!unreceived.isNullOrEmpty() && outPart is UIMessagePart.Text) {
                    val split = isolateUnreceivedEventsFromTextPart(outPart, unreceived)
                    if (split != null) deliveryTail += split
                } else {
                    deliveryTail += outPart
                }
            }
            val baseOutput = if (part.isExecuted) {
                part.output
            } else {
                publicToolOutput(privPart.output).orEmpty()
            }
            val combined = if (deliveryTail.isEmpty()) baseOutput else baseOutput + deliveryTail
            if (combined != part.output || part.startedAt != (part.startedAt ?: privPart.startedAt) ||
                part.finishedAt != (part.finishedAt ?: privPart.finishedAt)
            ) {
                changed = true
                part.copy(
                    output = combined,
                    startedAt = part.startedAt ?: privPart.startedAt,
                    finishedAt = part.finishedAt ?: privPart.finishedAt,
                )
            } else {
                part
            }
        }
        return if (changed) projectedPublicMsg.copy(parts = parts) else projectedPublicMsg
    }

    /**
     * Pure, idempotent construction of the complete private history `H` from live model [messages].
     * Never advances [confirmedMainBase]; callers advance via [confirmLedgerHistory] after Room commit.
     */
    internal fun historyForLedger(messages: List<UIMessage>): List<UIMessage> {
        val mainBase = synchronized(suffixLock) { stagedBatchBase ?: confirmedMainBase }
        if (mainBase != null) {
            return mergeModelMessagesIntoMainBase(mainBase, messages)
        }
        // Non-main fallback: preserve stashed suffix in exact original order.
        val (ownerId, suffix) = synchronized(suffixLock) { stashedSuffixOwnerId to stashedSuffix }
        if (ownerId == null || suffix.isEmpty()) return messages
        val ownerIdx = messages.indexOfLast { it.id == ownerId }
        check(ownerIdx >= 0) { "私有历史后缀归属已丢失，已保留原任务记录。" }
        val suffixIndexById = HashMap<Uuid, Int>(suffix.size)
        for ((idx, item) in suffix.withIndex()) suffixIndexById[item.id] = idx
        for (i in 0..ownerIdx) {
            check(messages[i].id !in suffixIndexById) { "私有历史后缀位置冲突，已保留原任务记录。" }
        }
        val afterOwner = messages.subList(ownerIdx + 1, messages.size)
        var lastMatchedSuffixIdx = -1
        for (item in afterOwner) {
            val expectedIdx = suffixIndexById[item.id] ?: continue
            val expected = suffix[expectedIdx]
            check(item.role == expected.role && item.parts == expected.parts) {
                "私有历史后缀内容冲突，已保留原任务记录。"
            }
            check(expectedIdx > lastMatchedSuffixIdx) {
                "私有历史后缀顺序冲突，已保留原任务记录。"
            }
            lastMatchedSuffixIdx = expectedIdx
        }
        val leadingCheckpoints = afterOwner.takeWhile { it.activeCheckpoint && it.id !in suffixIndexById }
        val leadingCpIds = leadingCheckpoints.mapTo(HashSet()) { it.id }
        val tailRest = afterOwner.filter { it.id !in leadingCpIds && it.id !in suffixIndexById }
        val mergedAfter = buildList(leadingCheckpoints.size + suffix.size + tailRest.size) {
            addAll(leadingCheckpoints)
            addAll(suffix)
            addAll(tailRest)
        }
        if (mergedAfter == afterOwner) return messages
        return messages.subList(0, ownerIdx + 1) + mergedAfter
    }

    private fun mergeModelMessagesIntoMainBase(
        base: MainBaseState,
        modelMessages: List<UIMessage>,
    ): List<UIMessage> {
        val result = base.fullHistory.toMutableList()
        val existingIds = result.mapTo(HashSet()) { it.id }
        val pendingCutoffId = base.pendingAssistantId?.let { resolveCanonicalId(it, base.attemptAliases) }
        for (mMsg in modelMessages) {
            val canonicalId = resolveCanonicalId(mMsg.id, base.attemptAliases)
            val hIdx = result.indexOfLast { resolveCanonicalId(it.id, base.attemptAliases) == canonicalId }
            if (hIdx >= 0) {
                val hMsg = result[hIdx]
                if (mMsg.role == MessageRole.ASSISTANT && hMsg.role == MessageRole.ASSISTANT) {
                    val stepMap = findStepMapForId(mMsg.id, base.stepMaps, base.attemptAliases)
                        ?: findStepMapForId(hMsg.id, base.stepMaps, base.attemptAliases)
                        ?: StepSlotMap.fromBases(hMsg, mMsg)
                    val merged = mergeAssistantModelDeltaIntoPrivate(
                        privateMsg = hMsg,
                        modelMsg = mMsg,
                        stepMap = stepMap,
                    )
                    if (merged != hMsg) {
                        result[hIdx] = merged
                        existingIds += merged.id
                    }
                }
            } else if (mMsg.id !in existingIds) {
                // Never persist an unacknowledged delivery notice into H via storeHistory before acknowledgeDelivery commits.
                val pendingMeta = if (!received) deliveryMetadata else null
                if (pendingMeta != null &&
                    isPrivateDeliveryMessage(mMsg) &&
                    mMsg.parts.any { it is UIMessagePart.Text && it.metadata === pendingMeta }
                ) {
                    continue
                }
                // Brand-new message produced in this turn (e.g. new assistant step or confirmed delivery).
                val cleanNew = if (mMsg.sourceSlots != null || mMsg.partSourceIndexes != null) {
                    mMsg.copy(sourceSlots = null, partSourceIndexes = null)
                } else {
                    mMsg
                }
                val insertBeforeSuffixIdx = if (pendingCutoffId != null) {
                    result.indexOfLast { resolveCanonicalId(it.id, base.attemptAliases) == pendingCutoffId }
                        .takeIf { it >= 0 }?.plus(1)
                } else {
                    null
                }
                if (insertBeforeSuffixIdx != null && insertBeforeSuffixIdx < result.size) {
                    result.add(insertBeforeSuffixIdx, cleanNew)
                } else {
                    result.add(cleanNew)
                }
                existingIds += cleanNew.id
            }
        }
        return result
    }

    private fun mergeToolMetadataWithoutTemporaryStepStart(
        modelMeta: JsonObject?,
        privateMeta: JsonObject?,
        beforeMeta: JsonObject?,
    ): JsonObject? {
        if (modelMeta == null) return privateMeta
        val injectedStepStart = privateMeta?.get(TOOL_STEP_START_KEY) == null &&
            beforeMeta?.get(TOOL_STEP_START_KEY) != null &&
            modelMeta[TOOL_STEP_START_KEY] != null
        if (!injectedStepStart) return modelMeta
        val cleaned = modelMeta - TOOL_STEP_START_KEY
        return if (cleaned.isEmpty()) null else JsonObject(cleaned)
    }

    private fun mergeAssistantModelDeltaIntoPrivate(
        privateMsg: UIMessage,
        modelMsg: UIMessage,
        stepMap: StepSlotMap,
    ): UIMessage {
        val modelBase = stepMap.modelBase
        val pendingMeta = if (!received) deliveryMetadata else null
        val resultParts = privateMsg.parts.toMutableList()
        val updatedOrigSlots = HashSet<Int>()
        for ((j, mPart) in modelMsg.parts.withIndex()) {
            if (stepMap.isSyntheticPrefixSlot(j)) continue
            if (j < stepMap.projectedPrefixSize) {
                val origSlot = stepMap.modelToOriginal(j) ?: continue
                if (origSlot !in privateMsg.parts.indices || !updatedOrigSlots.add(origSlot)) continue
                val hPart = privateMsg.parts[origSlot]
                val beforePart = modelBase?.parts?.getOrNull(j)
                if (beforePart != null && mPart == beforePart) continue
                if (mPart is UIMessagePart.Tool && hPart is UIMessagePart.Tool &&
                    mPart.toolCallId == hPart.toolCallId &&
                    mPart.toolName == hPart.toolName &&
                    mPart.input == hPart.input
                ) {
                    resultParts[origSlot] = when {
                        hPart.isExecuted -> {
                            // Never overwrite original R in H with temporary-replaced R from M, and
                            // never persist unacknowledged delivery parts before acknowledgeDelivery commits.
                            val existingDeliveryCount = hPart.output.count(::isMarkedDeliveryPart)
                            val confirmedModelDeliveries = mPart.output.filter { outPart ->
                                isMarkedDeliveryPart(outPart) &&
                                    (pendingMeta == null || outPart.metadata !== pendingMeta)
                            }
                            if (confirmedModelDeliveries.size > existingDeliveryCount) {
                                hPart.copy(output = hPart.output + confirmedModelDeliveries.drop(existingDeliveryCount))
                            } else {
                                hPart
                            }
                        }
                        mPart.isExecuted -> mPart.copy(
                            metadata = mergeToolMetadataWithoutTemporaryStepStart(
                                modelMeta = mPart.metadata,
                                privateMeta = hPart.metadata,
                                beforeMeta = (beforePart as? UIMessagePart.Tool)?.metadata,
                            ),
                        )
                        else -> hPart.copy(
                            approvalState = mPart.approvalState,
                            startedAt = mPart.startedAt,
                            metadata = mergeToolMetadataWithoutTemporaryStepStart(
                                modelMeta = mPart.metadata,
                                privateMeta = hPart.metadata,
                                beforeMeta = (beforePart as? UIMessagePart.Tool)?.metadata,
                            ),
                        )
                    }
                } else if (mPart is UIMessagePart.Text && hPart is UIMessagePart.Text && beforePart is UIMessagePart.Text) {
                    if (hPart.text == beforePart.text) {
                        resultParts[origSlot] = mPart
                    } else if (mPart.text.startsWith(beforePart.text)) {
                        val appended = mPart.text.removePrefix(beforePart.text)
                        if (appended.isNotEmpty()) {
                            resultParts[origSlot] = hPart.copy(text = hPart.text + appended)
                        }
                    }
                } else if (hPart !is UIMessagePart.Tool && mPart !is UIMessagePart.Tool) {
                    resultParts[origSlot] = mPart
                }
            } else {
                resultParts += mPart
            }
        }
        return privateMsg.copy(
            id = modelMsg.id,
            parts = resultParts,
            finishedAt = modelMsg.finishedAt ?: privateMsg.finishedAt,
            usage = modelMsg.usage ?: privateMsg.usage,
            lastUsage = modelMsg.lastUsage ?: privateMsg.lastUsage,
            stepCount = modelMsg.stepCount ?: privateMsg.stepCount,
            stopReason = modelMsg.stopReason ?: privateMsg.stopReason,
            sourceSlots = null,
            partSourceIndexes = null,
        )
    }

    internal fun restoreStashedSuffixIfSettled(
        messages: List<UIMessage>,
        publicReplacement: List<UIMessage>? = null,
    ): List<UIMessage> {
        var mainBase: MainBaseState? = null
        var installedPair: Pair<List<UIMessage>, List<UIMessage>>? = null
        var hasPendingDelivery = false
        synchronized(suffixLock) {
            mainBase = stagedBatchBase ?: confirmedMainBase
            installedPair = pendingInstalledPublicBatch
            pendingInstalledPublicBatch = null
            hasPendingDelivery = pendingDeliveryCandidate != null
        }
        val activeBase = mainBase
        if (activeBase != null) {
            val hWithDelta = mergeModelMessagesIntoMainBase(activeBase, messages)
            val pendingId = activeBase.pendingAssistantId
            var settledOwnerIdx = -1
            if (pendingId != null) {
                val canonicalPending = resolveCanonicalId(pendingId, activeBase.attemptAliases)
                val ownerIdx = hWithDelta.indexOfLast {
                    resolveCanonicalId(it.id, activeBase.attemptAliases) == canonicalPending
                }
                check(ownerIdx >= 0) { "私有历史后缀归属已丢失，已保留原任务记录。" }
                val ownerMsg = hWithDelta[ownerIdx]
                if (ownerMsg.role == MessageRole.ASSISTANT && ownerMsg.getTools().any { !it.isExecuted }) {
                    return messages
                }
                settledOwnerIdx = ownerIdx
            }
            if (installedPair == null && publicReplacement.isNullOrEmpty()) {
                // Never stage a stale base over an unacknowledged delivery when there is no
                // pending approval to unlock and no new model delta in H.
                if (pendingId == null && !received && hasPendingDelivery && hWithDelta == activeBase.fullHistory) {
                    return messages
                }
                // Without a refreshed public replacement, preserve all live model messages
                // (newly created assistants A2, attempt replacements a2, and newly executed tool slots)
                // instead of filtering them through the stale pre-step projectedPublicScope.
                val nextPublicUnprojected = activeBase.publicScope.toMutableList()
                val nextPublicProjected = activeBase.projectedPublicScope.toMutableList()
                val nextStepMaps = HashMap<Uuid, StepSlotMap>(activeBase.stepMaps)
                val hById = hWithDelta.associateBy { it.id }
                for (mMsg in messages) {
                    if (isPrivateDeliveryMessage(mMsg)) continue
                    val canonicalId = resolveCanonicalId(mMsg.id, activeBase.attemptAliases)
                    val existingMap = findStepMapForId(mMsg.id, nextStepMaps, activeBase.attemptAliases)
                    val pubIdx = nextPublicUnprojected.indexOfLast {
                        resolveCanonicalId(it.id, activeBase.attemptAliases) == canonicalId
                    }
                    val pubCandidate = if (mMsg.role == MessageRole.ASSISTANT) {
                        if (existingMap != null) {
                            if (existingMap.publicBase != null && mMsg == existingMap.modelBase) {
                                existingMap.publicBase
                            } else {
                                projectAssistantForPublic(
                                    incoming = mMsg,
                                    stepMap = existingMap,
                                    verifiedPublicSlots = activeBase.verifiedPublicSlots,
                                    isStepBaseReplacement = false,
                                    framePartSourceIndexes = null,
                                ) ?: sanitizePublicAssistantMessage(
                                    message = hById[mMsg.id] ?: mMsg,
                                    publicFallback = existingMap.publicBase,
                                    verifiedPublicSlots = activeBase.verifiedPublicSlots,
                                    alreadyPublic = false,
                                )
                            }
                        } else {
                            sanitizePublicAssistantMessage(
                                message = mMsg,
                                publicFallback = null,
                                verifiedPublicSlots = activeBase.verifiedPublicSlots,
                                alreadyPublic = false,
                            )
                        }
                    } else {
                        null
                    }
                    if (mMsg.role == MessageRole.ASSISTANT && pubCandidate != null) {
                        if (pubIdx >= 0) {
                            nextPublicUnprojected[pubIdx] = pubCandidate
                        } else {
                            nextPublicUnprojected += pubCandidate
                        }
                    } else if (pubIdx < 0) {
                        // Only append genuinely new non-assistant messages; never clobber existing
                        // unprojected USER/notice messages with their projected/temporary M copy.
                        nextPublicUnprojected += mMsg.copy(sourceSlots = null, partSourceIndexes = null)
                    }
                    val projIdx = nextPublicProjected.indexOfLast {
                        resolveCanonicalId(it.id, activeBase.attemptAliases) == canonicalId
                    }
                    if (projIdx >= 0) {
                        nextPublicProjected[projIdx] = mMsg
                    } else {
                        nextPublicProjected += mMsg
                    }
                    if (mMsg.role == MessageRole.ASSISTANT && pubCandidate != null) {
                        nextStepMaps[mMsg.id] = if (existingMap != null) {
                            if (mMsg == existingMap.modelBase && pubCandidate == existingMap.publicBase) {
                                existingMap
                            } else {
                                val extendedSlots = if (existingMap.projectedPrefixSlots == null &&
                                    existingMap.originalPrefixSize == existingMap.projectedPrefixSize &&
                                    pubCandidate.parts.size == mMsg.parts.size
                                ) {
                                    null
                                } else {
                                    List(mMsg.parts.size) { idx -> existingMap.modelToOriginal(idx) }
                                }
                                StepSlotMap(
                                    messageId = mMsg.id,
                                    rootMessageId = existingMap.rootMessageId,
                                    publicBase = pubCandidate,
                                    modelBase = mMsg,
                                    originalPrefixSize = pubCandidate.parts.size,
                                    projectedPrefixSlots = extendedSlots,
                                )
                            }
                        } else {
                            StepSlotMap.fromBases(pubCandidate, mMsg)
                        }
                    }
                }
                val unlockedTail = if (settledOwnerIdx >= 0 && settledOwnerIdx < hWithDelta.lastIndex) {
                    val existingModelIds = messages.mapTo(HashSet()) { it.id }
                    val projectedById = activeBase.projectedPublicScope.associateBy { it.id }
                    val appended = mutableListOf<UIMessage>()
                    for (idx in (settledOwnerIdx + 1) until hWithDelta.size) {
                        val suffixMsg = hWithDelta[idx]
                        if (suffixMsg.id in existingModelIds) continue
                        if (isPrivateDeliveryMessage(suffixMsg)) {
                            val unreceived = activeBase.unreceivedCarrierEvents[suffixMsg.id]
                            val visiblePrivate = if (!unreceived.isNullOrEmpty()) {
                                isolateUnreceivedEventsFromEnvelope(suffixMsg, unreceived)
                            } else {
                                suffixMsg
                            }
                            if (visiblePrivate != null) appended += visiblePrivate
                        } else {
                            val projNotice = projectedById[suffixMsg.id]
                            if (projNotice != null) appended += projNotice
                        }
                    }
                    appended
                } else {
                    emptyList()
                }
                val modelOut = if (unlockedTail.isEmpty()) messages else messages + unlockedTail
                val nextBase = activeBase.copy(
                    fullHistory = hWithDelta,
                    publicScope = nextPublicUnprojected,
                    projectedPublicScope = nextPublicProjected,
                    pendingAssistantId = null,
                    stepMaps = nextStepMaps,
                )
                synchronized(suffixLock) {
                    stagedBatchBase = nextBase
                    pendingUnprojectedBatchChanged = (hWithDelta != activeBase.fullHistory)
                }
                return modelOut
            }
            val nextPublicUnprojected = installedPair?.first
                ?: publicReplacement?.takeIf { it.isNotEmpty() }
                ?: activeBase.publicScope
            val nextPublicProjected = installedPair?.second
                ?: publicReplacement?.takeIf { it.isNotEmpty() }
                ?: activeBase.projectedPublicScope
            val hNext = mergePublicBatchIntoCompletePrivateHistory(hWithDelta, nextPublicUnprojected)
            val nextBase = activeBase.copy(
                fullHistory = hNext,
                publicScope = nextPublicUnprojected,
                projectedPublicScope = nextPublicProjected,
                pendingAssistantId = null,
            )
            val (modelView, withMaps) = buildModelViewFromBase(nextBase)
            synchronized(suffixLock) {
                stagedBatchBase = withMaps
                pendingUnprojectedBatchChanged = (hNext != activeBase.fullHistory)
            }
            return modelView
        }
        // Non-main fallback:
        val (ownerId, suffix) = synchronized(suffixLock) { stashedSuffixOwnerId to stashedSuffix }
        val working = if (!publicReplacement.isNullOrEmpty()) {
            mergeBatchReplacement(messages, publicReplacement)
        } else {
            messages
        }
        if (ownerId == null || suffix.isEmpty()) return working
        val ownerIdx = working.indexOfLast { it.id == ownerId }
        check(ownerIdx >= 0) { "私有历史后缀归属已丢失，已保留原任务记录。" }
        val ownerMsg = working[ownerIdx]
        if (ownerMsg.role == MessageRole.ASSISTANT && ownerMsg.getTools().any { !it.isExecuted }) {
            return working
        }
        val suffixIndexById = HashMap<Uuid, Int>(suffix.size)
        for ((idx, item) in suffix.withIndex()) suffixIndexById[item.id] = idx
        val existingBeforeOrAtOwner = working.subList(0, ownerIdx + 1).mapTo(HashSet()) { it.id }
        check(suffix.none { it.id in existingBeforeOrAtOwner }) {
            "私有历史后缀位置冲突，已保留原任务记录。"
        }
        val afterOwner = working.subList(ownerIdx + 1, working.size)
        var lastMatchedSuffixIdx = -1
        for (item in afterOwner) {
            val expectedIdx = suffixIndexById[item.id] ?: continue
            val expected = suffix[expectedIdx]
            check(item.role == expected.role && item.parts == expected.parts) {
                "私有历史后缀内容冲突，已保留原任务记录。"
            }
            check(expectedIdx > lastMatchedSuffixIdx) {
                "私有历史后缀顺序冲突，已保留原任务记录。"
            }
            lastMatchedSuffixIdx = expectedIdx
        }
        val afterOwnerById = afterOwner.associateBy { it.id }
        val leadingCheckpoints = afterOwner.takeWhile { it.activeCheckpoint && it.id !in suffixIndexById }
        val leadingCpIds = leadingCheckpoints.mapTo(HashSet()) { it.id }
        val hasPublicReplacement = !publicReplacement.isNullOrEmpty()
        val reattached = mutableListOf<UIMessage>()
        reattached += leadingCheckpoints
        for (item in suffix) {
            if (isPrivateDeliveryMessage(item)) {
                reattached += item
            } else if (!hasPublicReplacement || item.id in afterOwnerById) {
                reattached += afterOwnerById[item.id] ?: item
            }
        }
        val placedIds = reattached.mapTo(HashSet()) { it.id }
        for (item in afterOwner) {
            if (item.id !in leadingCpIds && item.id !in placedIds) {
                reattached += item
            }
        }
        clearStashedSuffix()
        return working.subList(0, ownerIdx + 1) + reattached
    }

    private fun mergePublicBatchIntoCompletePrivateHistory(
        completePrivate: List<UIMessage>,
        unprojectedPublic: List<UIMessage>,
    ): List<UIMessage> {
        if (completePrivate.isEmpty()) return unprojectedPublic
        if (unprojectedPublic.isEmpty()) return completePrivate
        var working = completePrivate
        // 1) Insert any newly committed active checkpoint C at its verified cut point.
        val latestCpIdx = unprojectedPublic.indexOfLast { it.activeCheckpoint }
        if (latestCpIdx >= 0) {
            val cp = unprojectedPublic[latestCpIdx]
            if (working.none { it.id == cp.id && it.activeCheckpoint }) {
                val pubCut = unprojectedPublic.getOrNull(latestCpIdx - 1)
                val privCutIdx = pubCut?.let { cut -> working.indexOfLast { it.id == cut.id } } ?: -1
                check(privCutIdx >= 0) { "私有历史与轮中检查点切点不匹配，已保留原任务记录。" }
                working = working.subList(0, privCutIdx + 1) + cp + working.subList(privCutIdx + 1, working.size)
            }
        }
        // 2) Append only verified missing trailing public notices while preserving ALL existing L & N in original order.
        val lastNonPrivateIdx = working.indexOfLast { !isPrivateDeliveryMessage(it) }
        check(lastNonPrivateIdx >= 0) { "私有历史缺少可对齐的公开锚点。" }
        val anchorMsg = working[lastNonPrivateIdx]
        val pubAnchorIdx = unprojectedPublic.indexOfLast { it.id == anchorMsg.id }
        check(pubAnchorIdx >= 0) { "私有历史与批次替换不匹配，已保留原任务记录。" }
        val suffix = if (pubAnchorIdx < unprojectedPublic.lastIndex) {
            unprojectedPublic.subList(pubAnchorIdx + 1, unprojectedPublic.size)
        } else {
            emptyList()
        }
        if (suffix.isEmpty()) return working
        check(suffix.all { it.isNoticeOnly() }) { "批次替换包含非通知后缀，已保留私有历史。" }
        val existingIds = working.mapTo(HashSet()) { it.id }
        val missing = suffix.filter { it.id !in existingIds }
        if (missing.isEmpty()) return working
        return working + missing
    }

    private fun appendDelivery(base: List<UIMessage>): List<UIMessage> {
        val incoming = delivery ?: return base
        // Persisted notices have the same flag. Only this batch shares this metadata instance.
        val metadata = newDeliveryMetadata()
        val bodies = mutableListOf<String>()
        val mainBase = synchronized(suffixLock) { stagedBatchBase ?: confirmedMainBase }
        if (mainBase == null) {
            val projected = if (events.isEmpty()) {
                bodies += incoming
                base + deliveryNotice(incoming, metadata)
            } else {
                pairResults(base, events, JsonInstant.parseToJsonElement(incoming).jsonObject, metadata) { bodies += it }
            }
            deliveryBodies.clear()
            deliveryBodies += bodies
            deliveryMetadata = metadata
            inputAfterDelivery = projected
            return projected
        }
        val hBase = mergeModelMessagesIntoMainBase(mainBase, base)
        val claimedEventIds = events.mapTo(HashSet()) { it.id }
        val (hDedup, nextUnreceivedCarriers, nextUnreceivedTools) = stripOverlappingUnreceivedFromHistory(
            history = hBase,
            claimedEventIds = claimedEventIds,
            unreceivedCarrierEvents = mainBase.unreceivedCarrierEvents,
            unreceivedToolEvents = mainBase.unreceivedToolEvents,
        )
        val (candidateH1, modelOut) = if (events.isEmpty()) {
            bodies += incoming
            val notice = deliveryNotice(incoming, metadata)
            (hDedup + notice) to (base + notice)
        } else {
            pairResultsIntoHistoryAndModel(
                fullHistory = hDedup,
                modelMessages = base,
                stepMaps = mainBase.stepMaps,
                attemptAliases = mainBase.attemptAliases,
                events = events,
                envelope = JsonInstant.parseToJsonElement(incoming).jsonObject,
                metadata = metadata,
                onPayload = { bodies += it },
            )
        }
        val updatedStepMaps = HashMap<Uuid, StepSlotMap>(mainBase.stepMaps)
        for (mMsg in modelOut) {
            if (mMsg.role != MessageRole.ASSISTANT) continue
            val existingMap = updatedStepMaps[mMsg.id]
            if (existingMap != null && existingMap.modelBase != mMsg) {
                // Appending delivery output never alters part slots; preserve frozen prefix slots.
                updatedStepMaps[mMsg.id] = existingMap.copy(modelBase = mMsg)
            }
        }
        deliveryBodies.clear()
        deliveryBodies += bodies
        deliveryMetadata = metadata
        inputAfterDelivery = candidateH1
        synchronized(suffixLock) {
            pendingDeliveryCandidate = mainBase.copy(
                fullHistory = candidateH1,
                unreceivedCarrierEvents = nextUnreceivedCarriers,
                unreceivedToolEvents = nextUnreceivedTools,
                stepMaps = updatedStepMaps,
            )
        }
        return modelOut
    }

    internal fun applyDeferredDeliveryIfNeeded(messages: List<UIMessage>): List<UIMessage> {
        val (hasMainPending, hasNonMainStash) = synchronized(suffixLock) {
            val base = stagedBatchBase ?: confirmedMainBase
            (base != null && base.pendingAssistantId != null) to (base == null && stashedSuffixOwnerId != null)
        }
        val restored = if (hasMainPending || hasNonMainStash) {
            restoreStashedSuffixIfSettled(messages)
        } else {
            messages
        }
        if (!deferredDelivery) return restored
        val mainBase = synchronized(suffixLock) { stagedBatchBase ?: confirmedMainBase }
        if (mainBase != null && mainBase.pendingAssistantId != null) {
            return restored
        }
        val lastNonSuffix = restored.lastOrNull { !it.isNoticeOnly() && !isPrivateDeliveryMessage(it) }
        if (lastNonSuffix != null && lastNonSuffix.role == MessageRole.ASSISTANT &&
            lastNonSuffix.getTools().any { !it.isExecuted }
        ) {
            return restored
        }
        deferredDelivery = false
        return appendDelivery(restored)
    }

    /**
     * Read-only pre-pass run BEFORE `patchInterruptedTools` on the unprojected public tree.
     * Binds exact `(nodeId, selectIndex, messageId, partIndex)` when [requestNodes] are supplied.
     * Does not mutate [WorkRun] state.
     */
    internal fun resolvePublicBackfillsForNodes(
        snapshot: WorkLedger.MainHistorySnapshot,
        requestNodes: List<MessageNode>,
        allPublicMessageIds: Set<Uuid>,
        approvedMessageId: Uuid? = null,
        approvedSlots: Set<Int>? = null,
        projectedPublicMessages: List<UIMessage>? = null,
        policy: ContextPolicy? = null,
    ): List<PublicSlotBackfill> = reconcileMainHistoryCore(
        privateHistory = snapshot.messages,
        publicMessages = requestNodes.map { it.currentMessage },
        requestNodes = requestNodes,
        projectedPublicMessages = projectedPublicMessages,
        allPublicMessageIds = allPublicMessageIds,
        approvedMessageId = approvedMessageId,
        approvedSlots = approvedSlots,
        evidence = snapshot.evidence,
        clearedExpiredSlots = emptySet(),
        policy = policy,
    ).publicBackfills

    /** Compatibility overload accepting unprojected [UIMessage] list. */
    internal fun resolvePublicBackfills(
        snapshot: WorkLedger.MainHistorySnapshot,
        unprojectedPublicMessages: List<UIMessage>,
        allPublicMessageIds: Set<Uuid>,
        approvedMessageId: Uuid? = null,
        policy: ContextPolicy? = null,
    ): List<PublicSlotBackfill> = reconcileMainHistoryCore(
        privateHistory = snapshot.messages,
        publicMessages = unprojectedPublicMessages,
        requestNodes = null,
        projectedPublicMessages = null,
        allPublicMessageIds = allPublicMessageIds,
        approvedMessageId = approvedMessageId,
        approvedSlots = null,
        evidence = snapshot.evidence,
        clearedExpiredSlots = emptySet(),
        policy = policy,
    ).publicBackfills

    /**
     * Unified main-history reconciliation on the unprojected public tree using a [WorkLedger.MainHistorySnapshot].
     * Keeps the COMPLETE ordered private history `H0` (never cuts trailing L/N), records any
     * unsettled [ReconciledMainHistory.pendingAssistantId], and installs the confirmed `(H, P)` base.
     */
    internal fun prepareMainHistory(
        snapshot: WorkLedger.MainHistorySnapshot,
        unprojectedPublicMessages: List<UIMessage>,
        allPublicMessageIds: Set<Uuid>,
        approvedMessageId: Uuid? = null,
        approvedSlots: Set<Int>? = null,
        projectedPublicMessages: List<UIMessage>? = null,
        requestNodes: List<MessageNode>? = null,
        policy: ContextPolicy? = null,
    ): ReconciledMainHistory {
        val (restoredPrivate, clearedExpiredSlots) = if (interruptedBatch.isNotEmpty() && !restoredApprovalBatch) {
            val (stripped, detached) = stripTrailingNoticesAndPrivateDeliveries(snapshot.messages)
            val tail = stripped.lastOrNull()
            if (tail != null && tail.role == MessageRole.ASSISTANT) {
                restoredApprovalBatch = true
                val (restored, cleared) = restoreApprovalBatchWithClearedSlots(stripped, interruptedBatch, task.id)
                (if (detached.isEmpty()) restored else restored + detached) to cleared
            } else {
                snapshot.messages to emptySet()
            }
        } else {
            snapshot.messages to emptySet()
        }
        val reconciled = reconcileMainHistoryCore(
            privateHistory = restoredPrivate,
            publicMessages = unprojectedPublicMessages,
            requestNodes = requestNodes,
            projectedPublicMessages = projectedPublicMessages,
            allPublicMessageIds = allPublicMessageIds,
            approvedMessageId = approvedMessageId,
            approvedSlots = approvedSlots,
            evidence = snapshot.evidence,
            clearedExpiredSlots = clearedExpiredSlots,
            policy = policy,
        )
        val installed = MainBaseState(
            fullHistory = reconciled.messages,
            publicScope = unprojectedPublicMessages,
            projectedPublicScope = projectedPublicMessages ?: unprojectedPublicMessages,
            pendingAssistantId = reconciled.pendingAssistantId,
            verifiedPublicSlots = reconciled.verifiedPublicSlots,
            unreceivedCarrierEvents = snapshot.unreceivedCarrierEvents,
            unreceivedToolEvents = snapshot.unreceivedToolEvents,
        )
        synchronized(suffixLock) {
            confirmedMainBase = installed
            stagedBatchBase = null
            pendingDeliveryCandidate = null
            pendingInstalledPublicBatch = null
            pendingUnprojectedBatchChanged = false
            pendingFinalHistory = null
        }
        return reconciled.copy(changedFromNormalized = reconciled.messages != snapshot.messages)
    }

    fun withResults(messages: List<UIMessage>): List<UIMessage> {
        val mainBase = synchronized(suffixLock) { stagedBatchBase ?: confirmedMainBase }
        if (mainBase != null) {
            if (mainBase.pendingAssistantId != null) {
                if (delivery != null) deferredDelivery = true
                return messages
            }
            return appendDelivery(messages)
        }
        val (stripped, trailingSuffix) = stripTrailingNoticesAndPrivateDeliveries(messages)
        val afterRestore = if (interruptedBatch.isNotEmpty() && !restoredApprovalBatch) {
            restoredApprovalBatch = true
            restoreApprovalBatchWithClearedSlots(stripped, interruptedBatch, task.id).first
        } else {
            stripped
        }
        val lastNonSuffix = afterRestore.lastOrNull()
        if (lastNonSuffix != null && lastNonSuffix.role == MessageRole.ASSISTANT &&
            lastNonSuffix.getTools().any { !it.isExecuted }
        ) {
            if (trailingSuffix.isNotEmpty()) {
                stashSuffixFor(lastNonSuffix.id, trailingSuffix)
            }
            if (delivery != null) deferredDelivery = true
            return afterRestore
        }
        val base = if (trailingSuffix.isNotEmpty()) afterRestore + trailingSuffix else afterRestore
        return appendDelivery(base)
    }

    private val updates = Channel<UIMessage>(Channel.CONFLATED)
    @Volatile private var latest: UIMessage? = null
    @Volatile var cancellationUnconfirmed = false

    fun progress(message: UIMessage) {
        files.observe(message)
        latest = message
        updates.trySend(message)
    }

    /** The reader must keep draining ACP frames while a previous snapshot is being saved. */
    suspend fun recording(block: suspend () -> Unit) = coroutineScope {
        var saved: UIMessage? = null
        suspend fun save(message: UIMessage) {
            val text = buildString {
                for (part in message.parts) when (part) {
                    is UIMessagePart.Text -> append(part.text)
                    is UIMessagePart.Tool -> if (!part.isExecuted) {
                        appendLine()
                        appendLine("[未完成的工具参数草稿 · ${part.toolName}]")
                        append(part.input)
                    }
                    else -> Unit
                }
            }
            if (text.isNotEmpty()) checkpoint(text)
            saved = message
        }
        val writer = launch(Dispatchers.IO) {
            for (message in updates) {
                try {
                    save(message)
                } catch (failure: java.io.IOException) {
                    android.util.Log.w("WorkRun", "Draft write failed", failure)
                } catch (failure: android.database.sqlite.SQLiteException) {
                    android.util.Log.w("WorkRun", "Draft storage failed", failure)
                }
                delay(750)
            }
        }
        var done = false
        try {
            block()
            done = true
        } finally {
            withContext(NonCancellable) {
                writer.cancelAndJoin()
                updates.close()
                if (waiting || !done || failure != null) {
                    latest?.takeUnless { it === saved }?.let { message ->
                        runCatching { save(message) }.onFailure { android.util.Log.w("WorkRun", "Draft not saved", it) }
                    }
                }
            }
        }
    }

    fun original(text: String) {
        body = text
    }

    suspend fun keepContinuation(text: String) {
        val piece = ledger.save(task.conversationId, "未合并的续写片段", text, taskId = task.id)
        ledger.linkRecord(task, "CONTINUATION", piece.id)
    }

    suspend fun checkpoint(text: String) {
        if (text.isNotEmpty()) ledger.checkpoint(task, resumedText.orEmpty() + text)
    }

    private data class TrackedItem(
        val eventId: String?,
        val version: WorkVersion,
        val kind: String,
        val bodyIndex: Int,
        val range: AgyTextRange?,
        val referenceRange: AgyTextRange?,
        val file: DeliveryFile?,
    )

    private class PreparedAgyDelivery(
        val request: String,
        val session: String,
        val connection: String,
        val events: Map<String, String?>,
        val bodyRanges: List<AgyTextRange>,
        val items: List<TrackedItem>,
        val historyRange: Pair<Int, AgyTextRange>?,
    )

    internal fun promptParts(offset: Int, rawJson: String): List<AgyPromptInput.Part> {
        if (rawJson != projectedJson && rawJson != delivery) return emptyList()
        val parsed = runCatching { JsonInstant.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return emptyList()
        if (parsed.toString() != rawJson || parsed.str("type") == "continue_truncated_text") return emptyList()
        val positions = AgyTextRange.fields(parsed)
        return buildList {
            fun addField(element: kotlinx.serialization.json.JsonElement?, kind: String) {
                val range = element?.let(positions::get) ?: return
                add(AgyPromptInput.Part(range.copy(start = offset + range.start), kind))
            }
            for (el in (parsed["events"] as? JsonArray).orEmpty()) {
                val entry = el as? JsonObject ?: continue
                if ("text" in entry) addField(entry["text"], "work")
                else addField((entry["document"] as? JsonObject)?.get("file"), "reference")
                for (fileEl in (entry["files"] as? JsonArray).orEmpty()) {
                    val fileObj = fileEl as? JsonObject ?: continue
                    if ("text" in fileObj) addField(fileObj["text"], "work")
                    else addField(fileObj["file"], "reference")
                }
            }
            when (val doc = parsed["document"]) {
                is JsonPrimitive -> if (doc.isString) addField(doc, "work")
                is JsonObject -> addField(doc["file"], "reference")
                else -> Unit
            }
            (parsed["goal"] as? JsonObject)?.let { addField(it["file"], "reference") }
            if ("context" in parsed && historyFieldKey != "context") addField(parsed["context"], "text")
            historyFieldKey?.let { key -> addField(parsed[key], "history") }
        }
    }

    private suspend fun extractItems(
        bodyIndex: Int,
        rawJson: String,
        seen: MutableSet<Triple<String?, String, String>>,
    ): Pair<List<TrackedItem>, AgyTextRange?> {
        val parsed = runCatching { JsonInstant.parseToJsonElement(rawJson).jsonObject }.getOrNull()
            ?: return emptyList<TrackedItem>() to null
        if (parsed.toString() != rawJson || parsed.str("type") == "continue_truncated_text") {
            return emptyList<TrackedItem>() to null
        }
        val positions = AgyTextRange.fields(parsed)
        val historyRange = historyFieldKey?.let { parsed[it]?.let(positions::get) }
        val result = mutableListOf<TrackedItem>()
        val eventById = events.associateBy { it.id }
        fun addUnique(item: TrackedItem) {
            if (seen.add(Triple(item.eventId, item.kind, item.version.id))) result += item
        }
        for (el in (parsed["events"] as? JsonArray).orEmpty()) {
            val entry = el as? JsonObject ?: continue
            val eid = entry.str("id") ?: continue
            val event = eventById[eid] ?: continue
            if ("text" in entry && event.versionId != null) {
                val range = entry["text"]?.let(positions::get)
                val version = ledger.version(event.versionId)
                if (range != null && version != null && version.bytes == range.value.utf8Size() &&
                    version.sha256 == CliPrompts.hash(range.value)
                ) {
                    addUnique(TrackedItem(eid, version, "text", bodyIndex, range, null, null))
                }
            } else if ("document" in entry && event.versionId != null) {
                val ref = entry["document"] as? JsonObject
                val docFile = ref?.str("file")?.let(documents::get)
                if (docFile != null && docFile.version.id == event.versionId) {
                    addUnique(TrackedItem(eid, docFile.version, "text", bodyIndex, null, ref["file"]?.let(positions::get), docFile))
                }
            }
            for (fileEl in (entry["files"] as? JsonArray).orEmpty()) {
                val fileObj = fileEl as? JsonObject ?: continue
                if ("text" in fileObj) {
                    val vid = fileObj.str("version") ?: continue
                    val range = fileObj["text"]?.let(positions::get) ?: continue
                    val version = ledger.version(vid) ?: continue
                    if (version.bytes == range.value.utf8Size() && version.sha256 == CliPrompts.hash(range.value)) {
                        addUnique(TrackedItem(eid, version, "file", bodyIndex, range, null, null))
                    }
                } else if ("file" in fileObj) {
                    val docFile = fileObj.str("file")?.let(documents::get) ?: continue
                    addUnique(TrackedItem(eid, docFile.version, "file", bodyIndex, null, fileObj["file"]?.let(positions::get), docFile))
                }
            }
        }
        if (deliveryVersion != null && "document" in parsed) {
            when (val doc = parsed["document"]) {
                is JsonPrimitive -> if (doc.isString) {
                    val range = positions[doc]
                    val version = ledger.version(deliveryVersion)
                    if (range != null && version != null && version.bytes == range.value.utf8Size() &&
                        version.sha256 == CliPrompts.hash(range.value)
                    ) {
                        addUnique(TrackedItem(null, version, "document", bodyIndex, range, null, null))
                    }
                }
                is JsonObject -> {
                    val docFile = doc.str("file")?.let(documents::get)
                    if (docFile != null && docFile.version.id == deliveryVersion) {
                        addUnique(TrackedItem(null, docFile.version, "document", bodyIndex, null, doc["file"]?.let(positions::get), docFile))
                    }
                }
                else -> Unit
            }
        }
        (parsed["goal"] as? JsonObject)?.let { goalObj ->
            val docFile = goalObj.str("file")?.let(documents::get)
            if (docFile != null && docFile.version.id == task.inputId) {
                addUnique(TrackedItem(null, docFile.version, "goal", bodyIndex, null, goalObj["file"]?.let(positions::get), docFile))
            }
        }
        return result to historyRange
    }

    /** Validates assembled provider messages without prematurely marking the task SENT. */
    suspend fun validateDelivery(assembled: List<UIMessage>) {
        if (!resuming || received || sent) return
        val metadata = deliveryMetadata
        check(metadata != null && includesDelivery(assembled, deliveryBodies, metadata)) {
            "当前上下文未包含完整来信，已保留原稿，未发送。"
        }
        check(current()) { "目标分支、上下文或授权已经改变，未发送成果。" }
    }

    /** Read-only pre-write verification run before any durable Room transition. */
    internal suspend fun verifyAgySend(input: AgyPromptInput?, provider: Boolean) {
        if (!resuming || received) return
        if (sent && deliveryParts.isEmpty()) return
        check(current()) { "目标分支、上下文或授权已经改变，未发送成果。" }
        if (sent) return
        if (provider) {
            val workParts = input?.parts.orEmpty().filter { it.kind == "work" }.toMutableList()
            check(deliveryBodies.isNotEmpty()) { "当前上下文未包含完整来信，已保留原稿，未发送。" }
            for (body in deliveryBodies) {
                val idx = workParts.indexOfFirst { it.range.value == body }
                check(idx >= 0) { "当前上下文未包含完整来信，已保留原稿，未发送。" }
                workParts.removeAt(idx)
            }
        } else {
            val json = projectedJson ?: delivery
            check(input?.workResourceRange != null || json != null) { "当前上下文未包含完整来信，已保留原稿，未发送。" }
        }
    }

    internal data class CommittedAgySend(
        val request: String,
        val priorSessionId: String?,
        val priorConnectionId: String?,
    )

    /** Reverts beforeAgySend (and optional paired queue WRITING) only when zero bytes were handed to the pipe. */
    internal suspend fun revertUnwrittenAgySend(
        commit: CommittedAgySend,
        onRevertInTransaction: (suspend () -> Unit)? = null,
    ): Boolean {
        if (!sent || received || preparedAgy?.request != commit.request) return false
        val ok = ledger.revertUnwrittenAgySend(
            task, commit.request, commit.priorSessionId, commit.priorConnectionId, onRevertInTransaction,
        )
        if (ok) {
            preparedAgy = null
            sent = false
        }
        return ok
    }

    /** Marks the batch SENT at the real AcpClient.write boundary, leaving coverage UNKNOWN until observed. */
    internal suspend fun beforeAgySend(
        request: String,
        session: String,
        connection: String,
        input: AgyPromptInput?,
        provider: Boolean,
        onSentInTransaction: (suspend () -> Unit)? = null,
    ): CommittedAgySend? {
        if (!resuming || received) return null
        if (sent && deliveryParts.isEmpty()) return null
        check(current()) { "目标分支、上下文或授权已经改变，未发送成果。" }
        if (sent) return null
        val bodyPairs: List<Pair<String, AgyTextRange>> = if (provider) {
            val workParts = input?.parts.orEmpty().filter { it.kind == "work" }.toMutableList()
            check(deliveryBodies.isNotEmpty()) { "当前上下文未包含完整来信，已保留原稿，未发送。" }
            val matched = deliveryBodies.map { body ->
                val idx = workParts.indexOfFirst { it.range.value == body }
                check(idx >= 0) { "当前上下文未包含完整来信，已保留原稿，未发送。" }
                body to workParts.removeAt(idx).range
            }
            matched.sortedBy { it.second.start }
        } else {
            val json = projectedJson ?: delivery
            val range = input?.workResourceRange
                ?: json?.let { AgyTextRange(it) }
                ?: error("当前上下文未包含完整来信，已保留原稿，未发送。")
            listOf(range.value to range)
        }
        val seen = hashSetOf<Triple<String?, String, String>>()
        val items = mutableListOf<TrackedItem>()
        var historyRange: Pair<Int, AgyTextRange>? = null
        for ((index, pair) in bodyPairs.withIndex()) {
            val (extracted, hist) = extractItems(index, pair.first, seen)
            items += extracted
            if (hist != null && historyRange == null) historyRange = index to hist
        }
        val prepared = PreparedAgyDelivery(
            request = request,
            session = session,
            connection = connection,
            events = events.associate { it.id to it.versionId },
            bodyRanges = bodyPairs.map { it.second },
            items = items,
            historyRange = historyRange,
        )
        val initial = WorkLedger.AgyDelivery(
            request = request,
            session = session,
            connection = connection,
            events = prepared.events,
            items = items.map { item ->
                WorkLedger.DeliveryEvidence(
                    eventId = item.eventId,
                    versionId = item.version.id,
                    attempt = task.attempt,
                    kind = item.kind,
                    coverage = if (item.file != null) WorkCoverage.REFERENCE else WorkCoverage.UNKNOWN,
                    retainedBytes = if (item.file != null) 0L else null,
                    totalBytes = item.version.bytes,
                    sha256 = item.version.sha256,
                    source = "submission",
                )
            },
            settled = false,
        )
        val committed = ledger.markAgySent(task, initial, onSentInTransaction)
        when (committed.decision) {
            WorkLedger.SendDecision.SENT -> Unit
            WorkLedger.SendDecision.REQUEUED -> throw kotlinx.coroutines.CancellationException("交付前有新来信，已重新排队。")
            WorkLedger.SendDecision.REJECTED -> error("任务已变更，交付未开始。")
        }
        preparedAgy = prepared
        sent = true
        return CommittedAgySend(request, committed.priorSessionId, committed.priorConnectionId)
    }

    internal fun evaluateAgyDelivery(observation: AgyGenerationEvidence.Observation?): WorkLedger.AgyDelivery? {
        val prepared = preparedAgy ?: return null
        val initialRetained = observation?.takeIf { it.first }?.retained
        val obsSource = if (initialRetained != null) "initial" else "submission"
        val evidence = prepared.items.map { item ->
            val outerRetained = prepared.bodyRanges[item.bodyIndex].retainedChars(initialRetained)
            val file = item.file
            if (file != null) {
                val (readBytes, intervals) = file.snapshot()
                when {
                    readBytes >= item.version.bytes && (item.version.bytes > 0L || intervals.isNotEmpty()) ->
                        WorkLedger.DeliveryEvidence(
                            item.eventId, item.version.id, task.attempt, item.kind,
                            WorkCoverage.FULL, item.version.bytes, item.version.bytes, item.version.sha256,
                            step = observation?.step, source = "read_file", intervals = intervals,
                        )
                    readBytes > 0L ->
                        WorkLedger.DeliveryEvidence(
                            item.eventId, item.version.id, task.attempt, item.kind,
                            WorkCoverage.PARTIAL, readBytes, item.version.bytes, item.version.sha256,
                            step = observation?.step, source = "read_file", intervals = intervals,
                        )
                    outerRetained != null && item.referenceRange != null &&
                        item.referenceRange.retainedChars(outerRetained) != item.referenceRange.value.length ->
                        WorkLedger.DeliveryEvidence(
                            item.eventId, item.version.id, task.attempt, item.kind,
                            WorkCoverage.PARTIAL, 0L, item.version.bytes, item.version.sha256,
                            step = observation?.step, source = obsSource,
                        )
                    else ->
                        WorkLedger.DeliveryEvidence(
                            item.eventId, item.version.id, task.attempt, item.kind,
                            WorkCoverage.REFERENCE, 0L, item.version.bytes, item.version.sha256,
                            step = observation?.step, source = obsSource,
                        )
                }
            } else {
                val range = item.range
                val chars = range?.retainedChars(outerRetained)
                if (range == null || chars == null) {
                    WorkLedger.DeliveryEvidence(
                        item.eventId, item.version.id, task.attempt, item.kind,
                        WorkCoverage.UNKNOWN, null, item.version.bytes, item.version.sha256,
                        step = observation?.step, source = "submission",
                    )
                } else {
                    val bytes = range.value.utf8Size(0, chars)
                    val full = bytes == item.version.bytes && (item.version.bytes > 0L || range.reached(outerRetained))
                    WorkLedger.DeliveryEvidence(
                        item.eventId, item.version.id, task.attempt, item.kind,
                        if (full) WorkCoverage.FULL else WorkCoverage.PARTIAL,
                        bytes, item.version.bytes, item.version.sha256,
                        step = observation?.step, source = obsSource,
                    )
                }
            }
        }
        return WorkLedger.AgyDelivery(
            request = prepared.request,
            session = prepared.session,
            connection = prepared.connection,
            events = prepared.events,
            items = evidence,
            settled = false,
        )
    }

    internal fun isHistoryOnlyClipped(
        observation: AgyGenerationEvidence.Observation?,
        evaluated: WorkLedger.AgyDelivery?,
    ): Boolean {
        val prepared = preparedAgy ?: return false
        val retained = observation?.takeIf { it.first }?.retained ?: return false
        val proof = evaluated ?: return false
        val (bodyIndex, range) = prepared.historyRange ?: return false
        val bodyRange = prepared.bodyRanges.getOrNull(bodyIndex) ?: return false
        val outerRetained = bodyRange.retainedChars(retained) ?: return false
        return outerRetained < bodyRange.value.length && outerRetained >= range.start &&
            proof.items.all { it.coverage == WorkCoverage.FULL || it.coverage == WorkCoverage.REFERENCE }
    }

    internal suspend fun supplementAgyEvidence(delivery: WorkLedger.AgyDelivery?) {
        if (!sent || received || delivery == null) return
        if (delivery.items.none {
                it.coverage != WorkCoverage.UNKNOWN && it.coverage != WorkCoverage.REFERENCE ||
                    it.source == "read_file" && (it.retainedBytes ?: 0L) > 0L
            }
        ) return
        ledger.supplementDeliveryEvidence(task.id, task.attempt, delivery)
    }

    internal suspend fun settleAgyDelivery(
        delivery: WorkLedger.AgyDelivery?,
        historyOnlyClipped: Boolean = false,
    ) {
        if (!sent || received) return
        if (receivingParts) return
        if (awaitingOriginal) {
            supplementAgyEvidence(delivery)
            return
        }
        val proof = checkNotNull(delivery) { "无法核实收件状态。" }
        try {
            check(ledger.acknowledgeDelivery(
                task,
                inputAfterDelivery?.let { JsonInstant.encodeToString(it) },
                delivery = proof,
            )) { "无法核实收件状态。" }
        } catch (failure: Throwable) {
            deliveryHistoryFailed = inputAfterDelivery != null && events.isEmpty()
            throw failure
        }
        if (historyOnlyClipped) {
            currentCoroutineContext()[ContextRun]?.add(
                "status",
                "历史补充仅部分送达",
                "本次实际生成记录显示仅末尾历史补充被截断，当前所有来信已完整送达模型。",
                "AGY",
            )
        }
        received = true
        promoteCommittedDeliveryBase()
        preparedAgy = null
        deliveryParts = emptyList()
        deliveryBodies.clear()
        inputAfterDelivery = null
    }

    suspend fun beforeSend(assembled: List<UIMessage>? = null) {
        if (!resuming || received) return checkRequest()
        if (assembled != null) {
            val metadata = deliveryMetadata
            check(metadata != null && includesDelivery(assembled, deliveryBodies, metadata)) {
                "当前上下文未包含完整来信，已保留原稿，未发送。"
            }
        }
        if (sent) return checkRequest()
        check(current()) { "目标分支、上下文或授权已经改变，未发送成果。" }
        val omitted = documents.values.mapNotNull { document -> document.eventId?.let { it to 0L } }.toMap()
        val coverage = if (receivingParts) WorkCoverage.PARTIAL else WorkCoverage.FULL
        when (ledger.markSent(task, coverage, omitted)) {
            WorkLedger.SendDecision.SENT -> Unit
            WorkLedger.SendDecision.REQUEUED -> throw kotlinx.coroutines.CancellationException("交付前有新来信，已重新排队。")
            WorkLedger.SendDecision.REJECTED -> error("任务已变更，交付未开始。")
        }
        sent = true
    }

    @Volatile var deliveryHistoryFailed = false
        private set

    suspend fun acknowledged() {
        if (!sent || received) return
        if (preparedAgy != null) return
        try {
            check(ledger.acknowledgeDelivery(task, inputAfterDelivery?.let { JsonInstant.encodeToString(it) })) {
                "无法核实收件状态。"
            }
        } catch (failure: Throwable) {
            deliveryHistoryFailed = inputAfterDelivery != null && events.isEmpty()
            throw failure
        }
        received = true
        promoteCommittedDeliveryBase()
        deliveryBodies.clear()
        inputAfterDelivery = null
    }

    /** Legacy non-AgyDelivery acknowledgement kept for direct callers that used [beforeSend]. */
    suspend fun acknowledgeAgy(result: AcpPromptResult, retainedUserText: String? = null) {
        if (!result.hasExplicitStopReason || result.stopReason != "end_turn" ||
            (result.agyEnd != null && result.agyEnd.kind != AcpPromptResult.AgyEnd.Kind.COMPLETE) ||
            !sent || received
        ) return
        if (receivingParts || preparedAgy != null) return
        val reads = mutableListOf<WorkLedger.DeliveryEvidence>()
        if (deliveryParts.isNotEmpty()) {
            for (item in events) {
                val version = item.versionId?.let { ledger.version(it) } ?: continue
                reads += WorkLedger.DeliveryEvidence(
                    item.id, version.id, task.attempt, "text",
                    WorkCoverage.FULL, version.bytes, version.bytes, version.sha256, source = "submission",
                )
            }
            deliveryParts = emptyList()
        }
        val docEventIds = documents.values.mapNotNullTo(hashSetOf()) { it.eventId }
        for (item in documents.values) {
            val event = item.eventId ?: continue
            val (readBytes, intervals) = item.snapshot()
            if (readBytes > 0L) {
                reads += WorkLedger.DeliveryEvidence(
                    event, item.version.id, task.attempt, item.kind,
                    if (readBytes == item.version.bytes) WorkCoverage.FULL else WorkCoverage.PARTIAL,
                    readBytes, item.version.bytes, item.version.sha256, source = "read_file", intervals = intervals,
                )
            }
        }
        if (retainedUserText != null && events.isNotEmpty()) {
            collectLegacyPartialEvidence(retainedUserText, docEventIds, reads)
        }
        if (!awaitingOriginal) {
            try {
                check(ledger.acknowledgeDelivery(
                    task, inputAfterDelivery?.let { JsonInstant.encodeToString(it) }, reads = reads,
                )) { "无法核实收件状态。" }
            } catch (failure: Throwable) {
                deliveryHistoryFailed = inputAfterDelivery != null && events.isEmpty()
                throw failure
            }
            received = true
            promoteCommittedDeliveryBase()
            deliveryBodies.clear()
            inputAfterDelivery = null
        }
    }

    private suspend fun collectLegacyPartialEvidence(
        retainedUserText: String,
        docEventIds: Set<String>,
        reads: MutableList<WorkLedger.DeliveryEvidence>,
    ) {
        val fullJson = projectedJson ?: return
        val header = "Content of $resourceUri:\n"
        val jsonStart = retainedUserText.indexOf(header).takeIf { it >= 0 }?.let { it + header.length }
            ?: retainedUserText.indexOf('{').takeIf { it >= 0 }
            ?: return
        val retainedJson = retainedUserText.substring(jsonStart)
        if (!fullJson.startsWith(retainedJson)) return
        val parsed = runCatching { JsonInstant.parseToJsonElement(fullJson).jsonObject }.getOrNull() ?: return
        if (parsed.toString() != fullJson) return
        val positions = AgyTextRange.fields(parsed)
        val entries = parsed["events"] as? JsonArray ?: return
        val entryById = entries.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            obj.str("id")?.let { it to obj }
        }.toMap()
        var anyEventTruncated = false
        for (item in events) {
            if (item.id in docEventIds) continue
            val version = item.versionId?.let { ledger.version(it) } ?: continue
            val obj = entryById[item.id] ?: continue
            val range = obj["text"]?.let(positions::get) ?: continue
            val chars = range.retainedChars(retainedJson.length) ?: continue
            val survivingBytes = range.value.utf8Size(0, chars)
            val full = survivingBytes == version.bytes && (version.bytes > 0L || range.reached(retainedJson.length))
            if (!full) {
                anyEventTruncated = true
                reads += WorkLedger.DeliveryEvidence(
                    item.id, version.id, task.attempt, "text",
                    WorkCoverage.PARTIAL, survivingBytes, version.bytes, version.sha256, source = "initial",
                )
            }
        }
        if (!anyEventTruncated && ("context" in parsed || "history" in parsed)) {
            currentCoroutineContext()[ContextRun]?.add(
                "status",
                "历史补充仅部分送达",
                "本次实际生成记录显示仅末尾历史补充被截断，当前所有来信已完整送达模型。",
                "AGY",
            )
        }
    }

    fun checkAgy(result: AcpPromptResult) {
        check(!awaitingOriginal) { "尚未核实原文已完整读取。已保留原稿，未确认本次交付。" }
        if (waiting && (!result.parked || (result.agyEnd != null && result.agyEnd.kind != AcpPromptResult.AgyEnd.Kind.COMPLETE)) ||
            result.handoffUncertain
        ) {
            uncertain = true
            error("已受理下游任务，但未核实本轮停止信号。请核对原会话与任务进度，勿重复派发。")
        }
    }

    private suspend fun operation(context: ToolExecutionContext?): String {
        val call = currentCoroutineContext()[AcpLocalBridge.McpCall]
        val position = call?.operationId ?: context?.let { "${it.messageId}:${it.partIndex}:${it.toolCallId}" }
            ?: Uuid.random().toString()
        return "${task.attempt}:$position"
    }

    suspend fun pauseAfterApproval(): Boolean {
        if (task.role != "main" || waiting || uncertain || cancellationUnconfirmed || failure != null ||
            awaitingOriginal || hasUnconfirmedNative || !ledger.canPauseAfterApproval(task)
        ) return false
        waiting = true
        return true
    }

    suspend fun pauseAtBoundary(): Boolean {
        if (!waiting && ledger.get(task.id)?.pauseRequested == true) waiting = true
        return waiting
    }

    private suspend fun waitCommitted() {
        waiting = true
        currentCoroutineContext()[AcpLocalBridge.McpCall]?.handoff?.waitCommitted()
    }

    @Volatile private var lastLookup: WorkLookup? = null
    private var publishedLookup: Pair<WorkLookup, WorkVersion>? = null
    private val publishingLookup = kotlinx.coroutines.sync.Mutex()

    private suspend fun <T> optionalLookup(read: suspend () -> T?): T? = try {
        read()
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // The original call already finished. A missing optional reference must not repeat or fail it.
        null
    }

    private fun publicAssignment() = !task.independent && !freehand && events.isEmpty() &&
        target.inboxId == null && target.forwardedFrom == null && target.version == null &&
        (task.role == "main" || task.parentId != null && target.tool == BuiltinToolIds.COMPANION_REQUEST)

    /** Only actual workspace tool implementations can record observations in the current operation. */
    suspend fun observedLookup(
        workspace: me.rerere.rikkihub.data.db.entity.WorkspaceEntity, source: String, cwd: String?, scope: String?,
        text: String, cursor: String? = null, query: String? = null, recursive: Boolean = false, command: String? = null,
    ) {
        if (workspaceId != workspace.id || scope != filesScope || !publicAssignment()) return
        val call = currentCoroutineContext()[Call] ?: return
        val result = JsonInstant.parseToJsonElement(text) as? JsonObject ?: return
        val observation = WorkLookup.capture(
            workspace, call.id, source, cwd ?: target.directory, scope, result, cursor, query, recursive, command,
        ) ?: return
        val location = optionalLookup { lookupLocation(workspace.id) } ?: return
        call.lookups.add(observation.copy(location = location))
    }

    @Synchronized
    private fun completedLookups(call: Call) {
        for (page in call.lookups) lastLookup = page.following(lastLookup)
    }

    private suspend fun lookupForDispatch(role: String, independent: Boolean): String? {
        if (independent || !publicAssignment() ||
            role != "companion" && role != "subagent" && !role.startsWith("expert:")) return null
        val result = lastLookup ?: return null
        if (result.location == null || optionalLookup { lookupLocation(result.workspace) } != result.location) return null
        return publishingLookup.withLock {
            publishedLookup?.takeIf { it.first === result }?.let { return@withLock it.second.id }
            val version = optionalLookup { ledger.saveLookup(task, JsonInstant.encodeToString(result)) } ?: return@withLock null
            publishedLookup = result to version
            version.id
        }
    }

    /** Resolve the frozen version only after the actual recipient tool directory has been authorized. */
    suspend fun assignmentLookup(
        tools: List<Tool>, allowContext: Boolean, fits: (String) -> Boolean = { true },
    ): String? {
        val id = target.lookupVersion ?: return null
        if (task.independent || target.forwardedFrom != null || task.parentId == null || target.recipient != task.role ||
            target.inboxId != null || target.version != null || freehand) return null
        val restoring = resuming || task.attempt != 1
        if (restoring && ledger.operations(task.id).none {
                it.internalRecord && it.name == "LOOKUP_ACCESS" && it.scope == id &&
                    it.stage == WorkStage.PROCESSED && it.attempt < task.attempt
            }) return null
        val version = ledger.version(id)?.takeIf {
            it.kind == "WORKSPACE_LOOKUP" && it.taskId == task.parentId && it.conversationId == task.conversationId
        } ?: return null
        val parent = ledger.get(task.parentId) ?: return null
        if (parent.independent || parent.anchor != task.anchor || parent.contextKey != task.contextKey ||
            parent.conversationId != task.conversationId || !current()) return null
        val raw = optionalLookup { ledger.text(id) } ?: return null
        val result = optionalLookup { JsonInstant.decodeFromString<WorkLookup>(raw) } ?: return null
        val scope = filesScope?.let(me.rerere.workspace.WorkspaceFilesScope::guestPath) ?: "/workspace"
        if (result.workspace != workspaceId || result.scope != scope || !result.allowed(tools, allowContext) ||
            result.location == null || result.location != optionalLookup { lookupLocation(result.workspace) }) return null
        val reader = tools.firstOrNull { tool ->
            tool.workspaceIdentity?.let {
                it.workspaceId == workspaceId && it.stableId == BuiltinToolIds.WORKSPACE_READ_FILE
            } == true && !tool.needsApproval(JsonObject(emptyMap()))
        }
        if (restoring) {
            if (reader != null) partialLookup = result.location to raw
            return null
        }
        val (body, partial) = result.project(version, reader?.name, fits) ?: return null
        if (partial) {
            ledger.linkRecord(task, "LOOKUP_ACCESS", id)
            partialLookup = result.location to raw
        }
        return body
    }

    @Volatile private var partialLookup: Pair<String, String>? = null

    suspend fun readLookup(workspace: String, path: String, cursor: String): String {
        val visible = partialLookup
        val scope = filesScope?.let(me.rerere.workspace.WorkspaceFilesScope::guestPath) ?: "/workspace"
        require(visible != null && workspace == workspaceId && path == scope && !task.independent &&
            cursor == "lookup:${target.lookupVersion}" && current() && visible.first == lookupLocation(workspace)) {
            "This lookup is not available to this task. Check the live directory."
        }
        return visible.second
    }

    suspend fun dispatch(
        role: String,
        label: String,
        tool: String,
        args: JsonObject,
        context: ToolExecutionContext?,
        identity: String,
        wait: Boolean = true,
        independent: Boolean = false,
        backend: String = task.backend,
        model: String? = null,
    ): List<UIMessagePart> {
        check(current()) { "派发权限已变更。" }
        when (task.role) {
            "main" -> check(config.mode != CollaborationMode.TRINE || role == "companion")
            "companion" -> check(role != "subagent" || config.companionSubagents)
            else -> check(config.allowRedispatch && role == "subagent")
        }
        val destination = target.copy(
            tool = tool, identity = identity, version = null, workerModel = model, inboxId = null, parentAttempt = task.attempt,
            synchronous = wait, recipient = role, lookupVersion = lookupForDispatch(role, independent),
            reply = if (task.role == "main") replyId?.toString() ?: context?.messageId ?: target.reply else target.reply,
            source = recipientSource(role, model),
        )
        if (task.role == "main" && destination.reply != null) ledger.linkRecord(task, "REPLY", destination.reply)
        val child = ledger.enqueue(
            WorkLedger.Spec(
                conversationId = task.conversationId, anchor = task.anchor, role = role, label = label,
                input = args.toString(), backend = backend, contextKey = task.contextKey,
                payload = JsonInstant.encodeToString(destination),
                autoWake = config.autoWake, independent = independent,
            ), operation(context), parent = task, wait = wait,
        )
        if (wait) waitCommitted()
        return listOf(UIMessagePart.Text(buildJsonObject {
            put("accepted", child.id)
            put("recipient", child.label)
            put("waiting", wait)
        }.toString(), buildJsonObject { put(RECEIPT, child.id) }))
    }

    private class NativeCall(val operation: String, val name: String, val args: JsonObject, val fingerprint: String) {
        val settlement = kotlinx.coroutines.sync.Mutex()
    }
    private val nativeCalls = java.util.concurrent.ConcurrentHashMap<String, NativeCall>()
    val hasUnconfirmedNative get() = nativeCalls.isNotEmpty()
    private val prompted = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val visibleQuestions = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun evidence(stable: String?, args: JsonObject): String {
        val contact = stable == BuiltinToolIds.COORDINATE
        val output = when {
            contact -> args.str("text")
            stable in setOf(BuiltinToolIds.WORKSPACE_SHELL, BuiltinToolIds.BASH, "run_command") ->
                args.str("command") ?: args.str("CommandLine")
            stable in setOf(BuiltinToolIds.WORKSPACE_EDIT_FILE, BuiltinToolIds.WORKSPACE_WRITE_FILE, "edit_file", "write_file") ->
                args.str("new_text") ?: args.str("text") ?: args.str("Content")
            else -> null
        }
        val subject = if (contact) args.str("to") else args.str("path") ?: args.str("Path") ?: args.str("cwd") ?: args.str("Cwd")
        return "call/" + JsonInstant.encodeToString(WorkLedger.ToolEvidence(
            stable, if (contact) args.str("action") else null, subject?.take(512),
            if (contact) args.str("question") else null, output?.take(240)?.dropLastWhile { it.isHighSurrogate() },
        ))
    }

    suspend fun beginNative(id: String, name: String, args: JsonObject, position: String = id): Boolean {
        val operation = "native:${task.attempt}:$position"
        val fingerprint = CliPrompts.hash(args.toString())
        if (operation.callPosition(task.attempt) in withheld || !approvalCurrent()) return false
        val call = NativeCall(operation, name, args, fingerprint)
        if (nativeCalls.putIfAbsent(id, call) != null) return false
        var recorded = false
        return try {
            recorded = ledger.beginOperation(task, operation, name, fingerprint, evidence(name, args), arguments = args)
            recorded
        } finally {
            if (!recorded) nativeCalls.remove(id, call)
        }
    }

    suspend fun endNative(id: String, stage: WorkStage, call: JsonObject? = null) {
        val original = nativeCalls[id] ?: return
        if (call != null && ((call.str("toolCallId") ?: call.str("id")) != id ||
                (call.str("name") ?: call.str("toolName")) != original.name ||
                (call.obj("rawInput") ?: call.obj("args")) != original.args)
        ) return
        withContext(NonCancellable) {
            original.settlement.withLock {
                if (nativeCalls[id] !== original || stage == WorkStage.DISCARDED && slot?.nativeIssued(id) == true) return@withLock
                if (ledger.settleOperation(task, original.operation, stage, confirmedHash = original.fingerprint)) {
                    if (stage != WorkStage.UNKNOWN) nativeCalls.remove(id, original)
                } else if (stage == WorkStage.PROCESSED) {
                    error("未能核对本次操作的回执。")
                }
            }
        }
    }

    internal class ApprovalBatch(val save: suspend () -> Unit) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<ApprovalBatch>
        val requested = kotlinx.coroutines.CompletableDeferred<Unit>()
    }

    private class Call(val id: String) : AbstractCoroutineContextElement(Key) {
        val lookups = java.util.concurrent.ConcurrentLinkedQueue<WorkLookup>()
        companion object Key : CoroutineContext.Key<Call>
    }

    internal suspend fun bindExternal(action: WorkLedger.ExternalAction, label: String, args: JsonObject): Boolean {
        val call = currentCoroutineContext()[Call] ?: return true
        return ledger.bindExternal(task, call.id, action, label, args)
    }

    suspend fun awaitDecision(id: String, request: String, await: suspend () -> Boolean): Boolean {
        val ctx = currentCoroutineContext()
        val call = ctx[Call]?.id ?: ctx[AcpLocalBridge.McpCall]?.let { "${task.attempt}:${it.operationId}" }
        val batch = ctx[ApprovalBatch]
        batch?.save?.invoke()
        if (!ledger.requestDecision(task, id, call, request)) return false
        fun WorkTask.paused() = this.id == task.id && attempt == task.attempt && lease == task.lease && pauseRequested
        suspend fun awaitResume() {
            ledger.observe(task.conversationId).first { tasks ->
                tasks.none { it.paused() }
            }
        }
        suspend fun waitForUser(): Boolean {
            batch?.requested?.complete(Unit)
            val choice = await()
            if (choice && ledger.get(task.id)?.paused() == true) awaitResume()
            return choice
        }
        val approved = try {
            val choice = slot?.awaitDecision(block = ::waitForUser) ?: waitForUser()
            // A pause can win while the accepted card waits for the shared execution slot.
            while (choice && ledger.get(task.id)?.paused() == true) {
                if (slot == null) awaitResume() else slot.awaitDecision { awaitResume() }
            }
            choice
        } catch (failure: Throwable) {
            withContext(NonCancellable) { ledger.recordDecision(task, id, call, allow = false, expired = true) }
            throw failure
        }
        val expired = approved && !approvalCurrent()
        val recorded = ledger.recordDecision(task, id, call, approved && !expired, expired)
        check(!expired) { "审批对象或授权已经变化，本次操作未执行。请按当前条件重新请求。" }
        return recorded && approved && ledger.canExecute(task)
    }

    suspend fun operation(
        id: String, name: String, args: JsonObject, stableId: String? = null,
        block: suspend () -> List<UIMessagePart>,
    ): List<UIMessagePart> {
        val communication = stableId == BuiltinToolIds.COORDINATE
        val action = if (communication) args.str("action")?.takeIf {
            it in setOf("ask", "reply", "wait", "status", "wake", "message")
        } else null
        val query = action == "status" || stableId in setOf(
            BuiltinToolIds.WORKSPACE_READ_FILE, BuiltinToolIds.WORKSPACE_LIST_FILES, BuiltinToolIds.WORKSPACE_SEARCH,
        )
        val local = communication || query || stableId in setOf(
            BuiltinToolIds.SUBAGENT, BuiltinToolIds.INVOKE_SPECIALIST, BuiltinToolIds.DISPATCH_SPECIALIST,
            BuiltinToolIds.COMPANION_REQUEST, BuiltinToolIds.BOARD_DISPATCH,
        )
        val operationName = if (communication) "coordinate.${action ?: "invalid"}" else name
        val fingerprint = CliPrompts.hash(args.toString())
        val position = id.callPosition(task.attempt)
        if (local && !query) {
            val previous = ledger.receipt(task.id, position)
            val info = previous?.evidence()
            if (previous != null && info?.receipt != null) {
                check(info.stableId == stableId && previous.parametersHash == fingerprint) {
                    "原调用对应的参数或操作已变化。未再次执行。"
                }
                val receipt = info.receipt
                val metadata = buildJsonObject { put(RECEIPT, receipt) }
                val owner = checkNotNull(ledger.get(task.id))
                if (!communication) {
                    val child = checkNotNull(ledger.get(receipt))
                    val awaiting = child.id in owner.waitIds
                    if (awaiting) waitCommitted()
                    return listOf(UIMessagePart.Text(buildJsonObject {
                        put("accepted", child.id)
                        put("recipient", child.label)
                        put("waiting", awaiting)
                    }.toString(), metadata))
                }
                if (action == "wait") {
                    if (owner.waitIds.any { it in receipt.split(',') }) waitCommitted()
                    return listOf(UIMessagePart.Text("已登记依赖。"))
                }
                if (action == "ask" && owner.questionId == receipt) waitCommitted()
                val letter = ledger.delivery(receipt)
                val text = if (letter?.error == "RECIPIENT_STOPPED") "上级已结束。原问题已保留，等待用户代答。" else receipt
                return listOf(UIMessagePart.Text(text, metadata.takeIf { action == "ask" }))
            }
        }
        check(query || position !in withheld) {
            "这次恢复已跳过该操作，未再次执行。请继续其他工作。"
        }
        suspend fun execute(): List<UIMessagePart> {
            currentCoroutineContext().ensureActive()
            check(current()) { "目标分支、上下文或授权已经改变，未执行操作。" }
            check(ledger.beginOperation(task, id, operationName, fingerprint, evidence(stableId, args), local, args)) {
                "该操作已受理或已失效，请先核实原操作。"
            }
            val call = Call(id)
            return try {
                withContext(call) { block() }.also {
                    withContext(NonCancellable) {
                        if (ledger.settleOperation(task, id, WorkStage.PROCESSED, confirmedHash = fingerprint)) {
                            completedLookups(call)
                        }
                    }
                }
            } catch (failure: Throwable) {
                withContext(NonCancellable) {
                    ledger.settleOperation(task, id, if (local) WorkStage.FAILED else WorkStage.UNKNOWN,
                        if (communication) "CONTACT_NOT_SENT" else failure.javaClass.simpleName)
                }
                throw failure
            }
        }
        return slot?.branch { execute() } ?: execute()
    }

    fun communicationTools(settings: Settings, assistant: Assistant) = communication(
        if (task.independent) config.copy(peerMessaging = false) else config,
        task.role, task.parentId != null, overrides = settings.toolOverrides, texts = settings.promptTexts(assistant),
    )

    companion object Key : CoroutineContext.Key<WorkRun> {
        internal const val RECEIPT = "rikkihub.work.receipt"
        internal const val DELIVERY = "rikkihub.work.delivery"

        private fun newDeliveryMetadata() = buildJsonObject { put(DELIVERY, true) }

        private fun legacyNormalizedDeliveryMetadata() = buildJsonObject { put(DELIVERY, true) }

        private fun deliveryNotice(text: String, metadata: JsonObject) = UIMessage(
            role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text, metadata)), isSynthetic = true,
        )

        internal fun isMarkedDeliveryPart(part: UIMessagePart): Boolean =
            part is UIMessagePart.Text && part.metadata?.get(DELIVERY) == JsonPrimitive(true)

        private fun isMarkedPrivateDeliveryPayload(message: UIMessage): Boolean =
            message.role == MessageRole.USER &&
                message.parts.isNotEmpty() &&
                message.parts.all(::isMarkedDeliveryPart)

        internal fun isPrivateDeliveryMessage(message: UIMessage): Boolean =
            message.isSynthetic && isMarkedPrivateDeliveryPayload(message)

        internal fun stripPrivateDeliveries(messages: List<UIMessage>): List<UIMessage> =
            if (messages.any(::isPrivateDeliveryMessage)) messages.filterNot(::isPrivateDeliveryMessage) else messages

        internal fun allPublicMessageIds(conversation: Conversation): Set<Uuid> = buildSet {
            for (node in conversation.messageNodes) {
                for (message in node.messages) add(message.id)
            }
        }

        /**
         * Restores the `@Transient` `isSynthetic = true` bit after cold-reading persisted HISTORY
         * messages carrying explicit `DELIVERY == true` markers. Safe for all task roles.
         */
        internal fun restoreMarkedPrivateDeliveries(
            messages: List<UIMessage>,
            publicMessageIds: Set<Uuid>? = null,
        ): List<UIMessage> {
            var changed = false
            val out = messages.map { message ->
                if (!message.isSynthetic &&
                    isMarkedPrivateDeliveryPayload(message) &&
                    (publicMessageIds == null || message.id !in publicMessageIds)
                ) {
                    changed = true
                    message.copy(isSynthetic = true)
                } else {
                    message
                }
            }
            return if (changed) out else messages
        }

        private val DISPATCH_STABLE_IDS = setOf(
            BuiltinToolIds.SUBAGENT,
            BuiltinToolIds.INVOKE_SPECIALIST,
            BuiltinToolIds.DISPATCH_SPECIALIST,
            BuiltinToolIds.COMPANION_REQUEST,
            BuiltinToolIds.BOARD_DISPATCH,
        )

        private fun resolveCanonicalId(id: Uuid, aliases: Map<Uuid, Uuid>): Uuid {
            var current = id
            var hops = 0
            while (hops < 16) {
                val prior = aliases[current] ?: break
                current = prior
                hops++
            }
            return current
        }

        private fun findStepMapForId(
            id: Uuid,
            stepMaps: Map<Uuid, StepSlotMap>,
            aliases: Map<Uuid, Uuid>,
        ): StepSlotMap? {
            var current = id
            var hops = 0
            while (hops < 16) {
                stepMaps[current]?.let { return it }
                current = aliases[current] ?: break
                hops++
            }
            return stepMaps[current]
        }

        private fun extractUnreceivedEventIds(
            text: String,
            evidence: WorkLedger.LegacyHistoryEvidence,
        ): Set<String> {
            if (!text.startsWith("{")) return emptySet()
            val obj = runCatching { JsonInstant.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return emptySet()
            val events = obj["events"] as? JsonArray ?: return emptySet()
            val out = HashSet<String>()
            for (el in events) {
                val id = (el as? JsonObject)?.str("id") ?: continue
                val row = evidence.incomingDeliveries[id] ?: continue
                if (row.receivedAt == null) out += id
            }
            return out
        }

        private fun isolateUnreceivedEventsFromTextPart(
            part: UIMessagePart.Text,
            unreceivedIds: Set<String>,
        ): UIMessagePart.Text? {
            if (unreceivedIds.isEmpty()) return part
            val obj = runCatching { JsonInstant.parseToJsonElement(part.text) as? JsonObject }.getOrNull() ?: return null
            val events = obj["events"] as? JsonArray ?: return null
            val kept = events.filter { el -> (el as? JsonObject)?.str("id") !in unreceivedIds }
            if (kept.size == events.size) return part
            val hasAuxiliaryPayload = "progress" in obj || "document" in obj || "selectedVersion" in obj || "review" in obj
            if (kept.isEmpty() && !hasAuxiliaryPayload) return null
            return part.copy(text = JsonObject(obj + ("events" to JsonArray(kept))).toString())
        }

        private fun isolateUnreceivedEventsFromEnvelope(
            message: UIMessage,
            unreceivedIds: Set<String>,
        ): UIMessage? {
            if (unreceivedIds.isEmpty()) return message
            val keptParts = message.parts.mapNotNull { part ->
                if (part is UIMessagePart.Text) isolateUnreceivedEventsFromTextPart(part, unreceivedIds) else part
            }
            return if (keptParts.isEmpty()) null else message.copy(parts = keptParts)
        }

        private fun stripOverlappingUnreceivedFromHistory(
            history: List<UIMessage>,
            claimedEventIds: Set<String>,
            unreceivedCarrierEvents: Map<Uuid, Set<String>>,
            unreceivedToolEvents: Map<Triple<Uuid, Int, Int>, Set<String>>,
        ): Triple<List<UIMessage>, Map<Uuid, Set<String>>, Map<Triple<Uuid, Int, Int>, Set<String>>> {
            if (claimedEventIds.isEmpty() || (unreceivedCarrierEvents.isEmpty() && unreceivedToolEvents.isEmpty())) {
                return Triple(history, unreceivedCarrierEvents, unreceivedToolEvents)
            }
            val nextCarriers = HashMap<Uuid, Set<String>>()
            val nextTools = HashMap<Triple<Uuid, Int, Int>, Set<String>>()
            val updated = ArrayList<UIMessage>(history.size)
            for (msg in history) {
                if (isPrivateDeliveryMessage(msg)) {
                    val unreceived = unreceivedCarrierEvents[msg.id].orEmpty()
                    val overlap = unreceived.intersect(claimedEventIds)
                    if (overlap.isEmpty()) {
                        updated += msg
                        if (unreceived.isNotEmpty()) nextCarriers[msg.id] = unreceived
                    } else {
                        val remainingMsg = isolateUnreceivedEventsFromEnvelope(msg, overlap)
                        if (remainingMsg != null) {
                            updated += remainingMsg
                            val left = unreceived - overlap
                            if (left.isNotEmpty()) nextCarriers[msg.id] = left
                        }
                    }
                    continue
                }
                if (msg.role == MessageRole.ASSISTANT) {
                    var msgChanged = false
                    val parts = msg.parts.mapIndexed { partIdx, part ->
                        if (part !is UIMessagePart.Tool || part.output.isEmpty()) return@mapIndexed part
                        var toolChanged = false
                        val newOutput = ArrayList<UIMessagePart>(part.output.size)
                        for ((outIdx, outPart) in part.output.withIndex()) {
                            val key = Triple(msg.id, partIdx, outIdx)
                            val unreceived = unreceivedToolEvents[key].orEmpty()
                            val overlap = unreceived.intersect(claimedEventIds)
                            if (overlap.isEmpty() || outPart !is UIMessagePart.Text) {
                                val nextOutIdx = newOutput.size
                                newOutput += outPart
                                if (unreceived.isNotEmpty()) nextTools[Triple(msg.id, partIdx, nextOutIdx)] = unreceived
                            } else {
                                toolChanged = true
                                val remainingPart = isolateUnreceivedEventsFromTextPart(outPart, overlap)
                                if (remainingPart != null) {
                                    val nextOutIdx = newOutput.size
                                    newOutput += remainingPart
                                    val left = unreceived - overlap
                                    if (left.isNotEmpty()) nextTools[Triple(msg.id, partIdx, nextOutIdx)] = left
                                }
                            }
                        }
                        if (toolChanged) {
                            msgChanged = true
                            part.copy(output = newOutput)
                        } else {
                            part
                        }
                    }
                    updated += if (msgChanged) msg.copy(parts = parts) else msg
                    continue
                }
                updated += msg
            }
            return Triple(updated, nextCarriers, nextTools)
        }

        private fun pairResultsIntoHistoryAndModel(
            fullHistory: List<UIMessage>,
            modelMessages: List<UIMessage>,
            stepMaps: Map<Uuid, StepSlotMap>,
            attemptAliases: Map<Uuid, Uuid>,
            events: List<WorkDelivery>,
            envelope: JsonObject,
            metadata: JsonObject,
            onPayload: (String) -> Unit,
        ): Pair<List<UIMessage>, List<UIMessage>> {
            val content = (envelope.getValue("events") as JsonArray).associateBy { it.jsonObject.str("id") }
            val selected = envelope.str("selectedVersion")
            val paired = events.mapNotNull { event ->
                val key = when (event.kind) {
                    WorkKind.RESULT -> event.senderId.takeUnless { selected != null && event.versionId == selected }
                    WorkKind.REPLY -> event.questionId
                    else -> null
                } ?: return@mapNotNull null
                key to event.id
            }.groupBy({ it.first }, { it.second }).toMutableMap()
            val pairedIds = paired.values.flatten().toSet()
            val unpairedIds = events.filterNot { it.id in pairedIds }.mapTo(mutableListOf()) { it.id }

            // Map each visible model assistant to its canonical ID in fullHistory.
            val modelIdxByCanonicalId = HashMap<Uuid, Int>()
            for ((idx, mMsg) in modelMessages.withIndex()) {
                if (mMsg.role == MessageRole.ASSISTANT) {
                    modelIdxByCanonicalId[mMsg.id] = idx
                    modelIdxByCanonicalId[resolveCanonicalId(mMsg.id, attemptAliases)] = idx
                }
            }

            val updatedHistory = fullHistory.toMutableList()
            val updatedModel = modelMessages.toMutableList()
            for ((hIdx, hMsg) in fullHistory.withIndex()) {
                if (hMsg.role != MessageRole.ASSISTANT || paired.isEmpty()) continue
                var hChanged = false
                val hParts = hMsg.parts.toMutableList()
                val hCanonicalId = resolveCanonicalId(hMsg.id, attemptAliases)
                val modelIdx = modelIdxByCanonicalId[hMsg.id] ?: modelIdxByCanonicalId[hCanonicalId]
                val mMsg = modelIdx?.let { updatedModel[it] }
                val stepMap = mMsg?.let {
                    findStepMapForId(it.id, stepMaps, attemptAliases)
                        ?: findStepMapForId(hMsg.id, stepMaps, attemptAliases)
                }
                var mChanged = false
                val mParts = mMsg?.parts?.toMutableList()

                for ((origSlot, part) in hMsg.parts.withIndex()) {
                    if (part !is UIMessagePart.Tool) continue
                    val ids = part.output.flatMap { output -> output.metadata?.str(RECEIPT)?.let(paired::remove).orEmpty() }
                    if (ids.isEmpty()) continue
                    val visibleModelSlot = if (mMsg != null && mParts != null) {
                        val candidateSlot = stepMap?.originalToModel(origSlot)
                            ?: origSlot.takeIf { it < mParts.size }
                        val candidateTool = candidateSlot?.let { mParts.getOrNull(it) as? UIMessagePart.Tool }
                        if (candidateTool != null &&
                            candidateTool.toolCallId == part.toolCallId &&
                            candidateTool.toolName == part.toolName &&
                            candidateTool.input == part.input
                        ) candidateSlot else null
                    } else null

                    if (visibleModelSlot != null && mParts != null) {
                        val payload = JsonObject(envelope + ("events" to JsonArray(ids.map(content::getValue))))
                            .toString().also(onPayload)
                        val deliveryPart = UIMessagePart.Text(payload, metadata)
                        hParts[origSlot] = part.copy(output = part.output + deliveryPart)
                        hChanged = true
                        val mTool = mParts[visibleModelSlot] as UIMessagePart.Tool
                        mParts[visibleModelSlot] = mTool.copy(output = mTool.output + deliveryPart)
                        mChanged = true
                    } else {
                        // Receipt is proven in fullHistory but hidden by current ContextPolicy:
                        // deliver authorized new events once via a single private USER envelope
                        // without exposing the hidden receipt or prior outputs.
                        unpairedIds += ids
                    }
                }
                if (hChanged) updatedHistory[hIdx] = hMsg.copy(parts = hParts)
                if (mChanged && modelIdx != null && mMsg != null && mParts != null) {
                    updatedModel[modelIdx] = mMsg.copy(parts = mParts)
                }
            }
            check(paired.isEmpty()) { "缺少任务的原始调用，已保留来信，未重新发起请求。" }
            if (unpairedIds.isNotEmpty()) {
                val orderedUnpaired = events.map { it.id }.filter { it in unpairedIds }
                val noticePayload = JsonObject(envelope + ("events" to JsonArray(orderedUnpaired.map(content::getValue))))
                    .toString().also(onPayload)
                val notice = deliveryNotice(noticePayload, metadata)
                updatedHistory += notice
                updatedModel += notice
            }
            return updatedHistory to updatedModel
        }

        internal fun normalizeMainHistory(
            rawMessages: List<UIMessage>,
            evidence: WorkLedger.LegacyHistoryEvidence,
            publicMessageIds: Set<Uuid>? = null,
        ): List<UIMessage> = normalizeMainHistoryWithCarriers(rawMessages, evidence, publicMessageIds).messages

        /**
         * Single read-boundary normalization for persisted main-task HISTORY:
         * - Restores transient `isSynthetic = true` on modern marked private deliveries.
         * - Identifies legacy unmarked standalone USER deliveries and tool-appended delivery tails
         *   strictly via container + envelope + [WorkLedger.LegacyHistoryEvidence], supporting
         *   re-claimed unsent deliveries and `senderId == null` without `"task"`.
         * - Records unreceived event IDs per carrier so non-delivery segments isolate them and
         *   re-delivery segments deduplicate cleanly without fabricating `receivedAt`.
         */
        internal fun normalizeMainHistoryWithCarriers(
            rawMessages: List<UIMessage>,
            evidence: WorkLedger.LegacyHistoryEvidence,
            publicMessageIds: Set<Uuid>? = null,
        ): NormalizedMainHistory {
            val anchorIdx = rawMessages.indexOfFirst { it.id.toString() == evidence.taskAnchor }
            val unreceivedCarriers = HashMap<Uuid, Set<String>>()
            val unreceivedTools = HashMap<Triple<Uuid, Int, Int>, Set<String>>()
            var changed = false
            val normalized = rawMessages.mapIndexed { index, message ->
                when (message.role) {
                    MessageRole.USER -> {
                        if (publicMessageIds != null && message.id in publicMessageIds) {
                            message
                        } else if (isMarkedPrivateDeliveryPayload(message)) {
                            val unreceived = message.parts
                                .filterIsInstance<UIMessagePart.Text>()
                                .flatMapTo(HashSet()) { extractUnreceivedEventIds(it.text, evidence) }
                            if (unreceived.isNotEmpty()) unreceivedCarriers[message.id] = unreceived
                            if (message.isSynthetic) message else {
                                changed = true
                                message.copy(isSynthetic = true)
                            }
                        } else if (
                            index > 0 &&
                            (anchorIdx < 0 || index > anchorIdx) &&
                            message.id.toString() != evidence.taskAnchor &&
                            !message.isContextCheckpoint &&
                            !message.isNoticeOnly() &&
                            message.parts.size == 1
                        ) {
                            val textPart = message.parts[0] as? UIMessagePart.Text
                            val hasPrecedingPublicEvidence = publicMessageIds != null &&
                                (anchorIdx >= 0 || rawMessages.subList(0, index).any { it.id in publicMessageIds })
                            if (textPart != null && textPart.metadata == null &&
                                verifyLegacyEnvelope(
                                    text = textPart.text,
                                    evidence = evidence,
                                    requiredReceipts = null,
                                    allowEmptyEvents = hasPrecedingPublicEvidence,
                                )
                            ) {
                                val unreceived = extractUnreceivedEventIds(textPart.text, evidence)
                                if (unreceived.isNotEmpty()) unreceivedCarriers[message.id] = unreceived
                                changed = true
                                message.copy(
                                    isSynthetic = true,
                                    parts = listOf(textPart.copy(metadata = legacyNormalizedDeliveryMetadata())),
                                )
                            } else {
                                message
                            }
                        } else {
                            message
                        }
                    }
                    MessageRole.ASSISTANT -> {
                        var msgChanged = false
                        val updatedParts = message.parts.mapIndexed { partIdx, part ->
                            if (part !is UIMessagePart.Tool || part.output.size < 2) return@mapIndexed part
                            var tailStart = part.output.size
                            while (tailStart > 0 && isMarkedDeliveryPart(part.output[tailStart - 1])) {
                                val outIdx = tailStart - 1
                                val outPart = part.output[outIdx]
                                if (outPart is UIMessagePart.Text) {
                                    val unreceived = extractUnreceivedEventIds(outPart.text, evidence)
                                    if (unreceived.isNotEmpty()) {
                                        unreceivedTools[Triple(message.id, partIdx, outIdx)] = unreceived
                                    }
                                }
                                tailStart--
                            }
                            val legacyIndices = HashSet<Int>()
                            for (j in (tailStart - 1) downTo 1) {
                                val candidate = part.output[j]
                                if (candidate !is UIMessagePart.Text || candidate.metadata != null) break
                                val receiptsBefore = HashSet<String>()
                                for (k in 0 until j) {
                                    val receipt = part.output[k].metadata?.str(RECEIPT)?.takeIf(String::isNotBlank)
                                    if (receipt != null) receiptsBefore += receipt
                                }
                                if (receiptsBefore.isEmpty()) break
                                if (!verifyLegacyEnvelope(
                                        text = candidate.text,
                                        evidence = evidence,
                                        requiredReceipts = receiptsBefore,
                                        allowEmptyEvents = false,
                                    )
                                ) {
                                    break
                                }
                                legacyIndices += j
                                val unreceived = extractUnreceivedEventIds(candidate.text, evidence)
                                if (unreceived.isNotEmpty()) {
                                    unreceivedTools[Triple(message.id, partIdx, j)] = unreceived
                                }
                            }
                            if (legacyIndices.isEmpty()) {
                                part
                            } else {
                                msgChanged = true
                                val updatedOutput = part.output.mapIndexed { idx, outPart ->
                                    if (idx in legacyIndices && outPart is UIMessagePart.Text) {
                                        outPart.copy(metadata = legacyNormalizedDeliveryMetadata())
                                    } else {
                                        outPart
                                    }
                                }
                                part.copy(output = updatedOutput)
                            }
                        }
                        if (msgChanged) {
                            changed = true
                            message.copy(parts = updatedParts)
                        } else {
                            message
                        }
                    }
                    else -> message
                }
            }
            return NormalizedMainHistory(
                messages = if (changed) normalized else rawMessages,
                unreceivedCarrierEvents = unreceivedCarriers,
                unreceivedToolEvents = unreceivedTools,
            )
        }

        private fun verifyLegacyEnvelope(
            text: String,
            evidence: WorkLedger.LegacyHistoryEvidence,
            requiredReceipts: Set<String>?,
            allowEmptyEvents: Boolean = requiredReceipts == null,
        ): Boolean {
            val expectedInput = evidence.taskInput ?: return false
            if (!text.startsWith("{")) return false
            val obj = runCatching { JsonInstant.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return false
            if (obj.str("source") != "RikkiHub" ||
                obj.str("type") != "internal_task_event" ||
                obj.str("task") != evidence.taskId
            ) return false
            val goal = (obj["goal"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return false
            if (goal != expectedInput) return false
            val events = obj["events"] as? JsonArray ?: return false
            if (events.isEmpty()) {
                return requiredReceipts == null && allowEmptyEvents
            }
            val seenIds = HashSet<String>(events.size)
            var historicalBatchAttempt: Int? = null
            var lastOrder = -1
            for (element in events) {
                val entry = element as? JsonObject ?: return false
                val id = entry.str("id") ?: return false
                if (!seenIds.add(id)) return false
                val row = evidence.incomingDeliveries[id] ?: return false
                if (row.targetId != evidence.taskId) return false
                val rowAttempt = row.attempt
                if (row.receivedAt != null) {
                    if (rowAttempt == null || rowAttempt > evidence.historyAttempt) return false
                    if (historicalBatchAttempt != null && historicalBatchAttempt != rowAttempt) return false
                    historicalBatchAttempt = rowAttempt
                } else if (rowAttempt != null) {
                    when {
                        rowAttempt <= evidence.historyAttempt -> {
                            if (historicalBatchAttempt != null && historicalBatchAttempt != rowAttempt) return false
                            historicalBatchAttempt = rowAttempt
                        }
                        rowAttempt <= evidence.taskAttempt -> {
                            // Re-claimed unsent delivery (k < row.attempt <= t): prove via existing WorkDelivery fields,
                            // and never use the re-claimed attempt number for original envelope batch grouping.
                            val validReclaim = row.sentAt == null &&
                                row.stage in setOf(WorkStage.CLAIMED, WorkStage.FAILED) &&
                                (rowAttempt < evidence.taskAttempt || id in evidence.currentClaimedIds)
                            if (!validReclaim) return false
                        }
                        else -> return false
                    }
                }
                val order = evidence.incomingOrder[id] ?: return false
                if (order <= lastOrder) return false
                lastOrder = order
                if (entry.str("kind") != row.kind.name) return false
                if (entry.str("sender") == null) return false
                if (row.senderId == null) {
                    if ("task" in entry) return false
                } else {
                    if (entry.str("task") != row.senderId) return false
                }
                if (row.questionId == null) {
                    if ("question" in entry) return false
                } else {
                    if (entry.str("question") != row.questionId) return false
                }
                if (row.versionId == null) {
                    if ("version" in entry || "sha256" in entry) return false
                } else {
                    if (entry.str("version") != row.versionId) return false
                    val ver = evidence.versionsById[row.versionId] ?: return false
                    if (entry.str("sha256") != ver.sha256) return false
                    val inlineText = (entry["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    if (inlineText != null && CliPrompts.hash(inlineText) != ver.sha256) return false
                }
                if (requiredReceipts != null) {
                    when (row.kind) {
                        WorkKind.RESULT -> if (row.senderId == null || row.senderId !in requiredReceipts) return false
                        WorkKind.REPLY -> if (row.questionId == null || row.questionId !in requiredReceipts) return false
                        else -> return false
                    }
                }
            }
            return true
        }

        private fun verifyPublicBackfill(
            messageId: Uuid,
            partIndex: Int,
            privTool: UIMessagePart.Tool,
            pubTool: UIMessagePart.Tool,
            evidence: WorkLedger.LegacyHistoryEvidence?,
        ): List<UIMessagePart>? {
            if (privTool.toolCallId != pubTool.toolCallId ||
                privTool.toolName != pubTool.toolName ||
                privTool.input != pubTool.input
            ) return null
            val candidatePublic = publicToolOutput(privTool.output) ?: return null
            val hasAnyDelivery = privTool.output.any(::isMarkedDeliveryPart)
            val hasAnyReceipt = candidatePublic.any { it.metadata?.str(RECEIPT)?.isNotBlank() == true }
            if (!hasAnyReceipt) {
                // Ordinary tool output without work receipt or delivery source: preserve full output.
                return if (hasAnyDelivery) null else candidatePublic
            }
            // Work receipt present while public slot is empty: strict verification required.
            if (candidatePublic.size != 1 || evidence == null) return null
            val receiptPart = candidatePublic[0] as? UIMessagePart.Text ?: return null
            val receiptId = receiptPart.metadata?.str(RECEIPT)?.takeIf(String::isNotBlank) ?: return null
            val position = "$messageId:$partIndex:${privTool.toolCallId}"
            val argsObj = runCatching {
                JsonInstant.parseToJsonElement(privTool.input.ifBlank { "{}" }) as? JsonObject
            }.getOrNull() ?: return null
            val argsFingerprint = CliPrompts.hash(argsObj.toString())
            val slotOps = evidence.operations.filter { op ->
                !op.internalRecord &&
                    op.attempt <= evidence.historyAttempt &&
                    op.operationId == "${op.attempt}:$position"
            }
            val modernSlotOps = slotOps.filter { it.evidence() != null }

            val child = evidence.childrenById[receiptId]
            if (child != null && child.parentId == evidence.taskId && child.conversationId == evidence.conversationId) {
                val receiptObj = runCatching {
                    JsonInstant.parseToJsonElement(receiptPart.text) as? JsonObject
                }.getOrNull() ?: return null
                val recipientField = receiptObj["recipient"] as? JsonPrimitive
                val waitingField = receiptObj["waiting"] as? JsonPrimitive
                if (receiptObj.keys != setOf("accepted", "recipient", "waiting") ||
                    receiptObj.str("accepted") != receiptId ||
                    recipientField == null || !recipientField.isString ||
                    waitingField == null || waitingField.isString ||
                    waitingField.content !in setOf("true", "false")
                ) return null
                if (modernSlotOps.isNotEmpty()) {
                    // Modern call/ evidence exists for this slot: never bypass contradiction via legacy key.
                    val matchedModern = modernSlotOps.any { op ->
                        val info = op.evidence()
                        op.stage == WorkStage.PROCESSED &&
                            op.parametersHash == argsFingerprint &&
                            info?.receipt == receiptId &&
                            (info.stableId in DISPATCH_STABLE_IDS || op.name == privTool.toolName)
                    }
                    return if (matchedModern) candidatePublic else null
                }
                val matchedAttempt = (1..evidence.historyAttempt).firstOrNull { attempt ->
                    child.operationKey == WorkLedger.key(evidence.taskId, "$attempt:$position")
                } ?: return null
                val legacyOp = slotOps.firstOrNull { it.attempt == matchedAttempt }
                if (legacyOp != null && (legacyOp.parametersHash != argsFingerprint || legacyOp.name != privTool.toolName)) {
                    return null
                }
                return candidatePublic
            }
            val question = evidence.sentQuestionsById[receiptId]
            if (question != null && question.senderId == evidence.taskId && question.kind == WorkKind.QUESTION) {
                val validQuestionText = receiptPart.text == receiptId ||
                    receiptPart.text == "上级已结束。原问题已保留，等待用户代答。"
                if (!validQuestionText) return null
                if (modernSlotOps.isNotEmpty()) {
                    val matchedModern = modernSlotOps.any { op ->
                        val info = op.evidence()
                        op.stage == WorkStage.PROCESSED &&
                            op.parametersHash == argsFingerprint &&
                            info?.receipt == receiptId &&
                            info.stableId == BuiltinToolIds.COORDINATE &&
                            info.action == "ask"
                    }
                    return if (matchedModern) candidatePublic else null
                }
                val matchedAttempt = (1..evidence.historyAttempt).firstOrNull { attempt ->
                    question.id == WorkLedger.key("mail", evidence.taskId, question.targetId, "$attempt:$position")
                } ?: return null
                val legacyOp = slotOps.firstOrNull { it.attempt == matchedAttempt }
                if (legacyOp != null && legacyOp.parametersHash != argsFingerprint) {
                    return null
                }
                return candidatePublic
            }
            return null
        }

        internal fun applyPublicBackfills(
            conversation: Conversation,
            backfills: List<PublicSlotBackfill>,
        ): Conversation {
            if (backfills.isEmpty()) return conversation
            var changed = false
            val matchedBackfillIndices = HashSet<Int>(backfills.size)
            val indexedBackfills = backfills.withIndex().toList()
            val updatedNodes = conversation.messageNodes.map { node ->
                val selected = node.currentMessage
                val matching = indexedBackfills.filter { (_, bf) ->
                    bf.messageId == selected.id &&
                        (bf.nodeId == null || (bf.nodeId == node.id && bf.selectIndex == node.selectIndex))
                }
                if (matching.isEmpty()) return@map node
                val slotMap = matching.associateBy { it.value.partIndex }
                var msgChanged = false
                val updatedParts = selected.parts.mapIndexed { idx, part ->
                    val entry = slotMap[idx] ?: return@mapIndexed part
                    val backfill = entry.value
                    check(
                        part is UIMessagePart.Tool &&
                            part.toolCallId == backfill.tool.toolCallId &&
                            part.toolName == backfill.tool.toolName &&
                            part.input == backfill.tool.input
                    ) {
                        "预检后公开工具槽身份已变化，已保留原始记录。"
                    }
                    matchedBackfillIndices += entry.index
                    if (part.isExecuted) {
                        check(part.output == backfill.tool.output) {
                            "预检后公开工具槽已被并发改写，已保留原始记录。"
                        }
                        part
                    } else {
                        msgChanged = true
                        backfill.tool
                    }
                }
                if (!msgChanged) {
                    node
                } else {
                    changed = true
                    val updatedMessages = node.messages.toMutableList()
                    updatedMessages[node.selectIndex] = selected.copy(parts = updatedParts)
                    node.copy(messages = updatedMessages)
                }
            }
            for ((idx, bf) in indexedBackfills) {
                if (bf.nodeId != null) {
                    check(idx in matchedBackfillIndices) {
                        "预检后目标公开节点或选版已变更，已保留原始记录。"
                    }
                }
            }
            return if (changed) conversation.copy(messageNodes = updatedNodes) else conversation
        }

        private fun safePublicToolPart(
            part: UIMessagePart.Tool,
            publicFallback: UIMessagePart.Tool?,
            verifiedOutput: List<UIMessagePart>?,
            allowFreshPublicClean: Boolean = true,
        ): UIMessagePart.Tool {
            if (!part.isExecuted) return part
            if (publicFallback != null && publicFallback.isExecuted) {
                return publicFallback
            }
            if (verifiedOutput != null) {
                return if (verifiedOutput === part.output) part else part.copy(output = verifiedOutput)
            }
            if (allowFreshPublicClean) {
                val safeOut = publicToolOutput(part.output)
                if (safeOut != null) {
                    return if (safeOut === part.output) part else part.copy(output = safeOut)
                }
            }
            if (publicFallback != null) {
                return publicFallback
            }
            val markerInput = if (part.startedAt != null) {
                part
            } else {
                part.copy(startedAt = part.finishedAt ?: Instant.fromEpochMilliseconds(0L))
            }
            return part.copy(output = closedPendingToolOutput(markerInput, "PRIVATE_OUTPUT_UNCONFIRMED"))
        }

        /**
         * Authoritative single-step projection from a model/streamed/stopped assistant [incoming]
         * onto the frozen step-start public base via [stepMap]:
         * - Preserves hidden tool slots and non-tool parts in `stepMap.publicBase`.
         * - Skips ONLY explicit synthetic prefix slots (`stepMap.isSyntheticPrefixSlot`).
         * - Never overwrites original text with temporary-replaced text from `M`.
         * - Unchanged private-history tool slots only accept outputs proven in [verifiedPublicSlots]
         *   (never guessing from bare `publicToolOutput`).
         * - Returns `null` when [isStepBaseReplacement] is true and `stepMap.publicBase == null`.
         */
        internal fun projectAssistantForPublic(
            incoming: UIMessage,
            stepMap: StepSlotMap,
            verifiedPublicSlots: Map<Pair<Uuid, Int>, List<UIMessagePart>> = emptyMap(),
            isStepBaseReplacement: Boolean = false,
            framePartSourceIndexes: List<Int>? = incoming.partSourceIndexes,
        ): UIMessage? {
            if (incoming.role != MessageRole.ASSISTANT) return incoming
            val publicOriginal = stepMap.publicBase
            val stepBase = stepMap.modelBase
            if (publicOriginal == null) {
                if (isStepBaseReplacement) return null
                val keptParts = ArrayList<UIMessagePart>(incoming.parts.size)
                for ((i, part) in incoming.parts.withIndex()) {
                    val preStrip = framePartSourceIndexes?.getOrNull(i) ?: i
                    if (stepMap.isSyntheticPrefixSlot(preStrip)) continue
                    val origSlot = stepMap.modelToOriginal(preStrip)
                    val verifiedOut = origSlot?.let {
                        verifiedPublicSlots[incoming.id to it] ?: verifiedPublicSlots[stepMap.rootMessageId to it]
                    }
                    keptParts += if (part is UIMessagePart.Tool && part.isExecuted) {
                        safePublicToolPart(part, publicFallback = null, verifiedOutput = verifiedOut, allowFreshPublicClean = true)
                    } else {
                        part
                    }
                }
                return incoming.copy(
                    parts = keptParts,
                    sourceSlots = null,
                    partSourceIndexes = null,
                )
            }
            val resultParts = publicOriginal.parts.toMutableList()
            val updatedOrigSlots = HashSet<Int>()
            for ((i, part) in incoming.parts.withIndex()) {
                val preStrip = framePartSourceIndexes?.getOrNull(i) ?: i
                if (stepMap.isSyntheticPrefixSlot(preStrip)) continue
                if (preStrip < stepMap.projectedPrefixSize) {
                    val origSlot = stepMap.modelToOriginal(preStrip) ?: continue
                    if (origSlot !in publicOriginal.parts.indices || !updatedOrigSlots.add(origSlot)) continue
                    val oldPart = publicOriginal.parts[origSlot]
                    val beforePart = stepBase?.parts?.getOrNull(preStrip)
                    if (part is UIMessagePart.Tool) {
                        if (oldPart !is UIMessagePart.Tool ||
                            oldPart.toolCallId != part.toolCallId ||
                            oldPart.toolName != part.toolName ||
                            oldPart.input != part.input
                        ) {
                            continue
                        }
                        val verifiedOut = verifiedPublicSlots[publicOriginal.id to origSlot]
                            ?: verifiedPublicSlots[incoming.id to origSlot]
                            ?: verifiedPublicSlots[stepMap.rootMessageId to origSlot]
                        resultParts[origSlot] = when {
                            beforePart is UIMessagePart.Tool && part == beforePart -> {
                                if (!oldPart.isExecuted && part.isExecuted && verifiedOut != null) {
                                    oldPart.copy(
                                        output = verifiedOut,
                                        startedAt = oldPart.startedAt ?: part.startedAt,
                                        finishedAt = oldPart.finishedAt ?: part.finishedAt,
                                    )
                                } else {
                                    oldPart
                                }
                            }
                            else -> safePublicToolPart(
                                part = part,
                                publicFallback = oldPart,
                                verifiedOutput = verifiedOut,
                                allowFreshPublicClean = beforePart !is UIMessagePart.Tool || !beforePart.isExecuted,
                            )
                        }
                    } else if (oldPart !is UIMessagePart.Tool) {
                        if (beforePart == null) {
                            resultParts[origSlot] = part
                        } else if (part != beforePart) {
                            if (beforePart is UIMessagePart.Text && part is UIMessagePart.Text && oldPart is UIMessagePart.Text) {
                                if (oldPart.text == beforePart.text) {
                                    resultParts[origSlot] = part
                                } else if (part.text.startsWith(beforePart.text)) {
                                    val appended = part.text.removePrefix(beforePart.text)
                                    if (appended.isNotEmpty()) {
                                        resultParts[origSlot] = oldPart.copy(text = oldPart.text + appended)
                                    }
                                }
                            } else {
                                resultParts[origSlot] = part
                            }
                        }
                    }
                } else {
                    val origSlot = stepMap.modelToOriginal(preStrip)
                    val verifiedOut = origSlot?.let {
                        verifiedPublicSlots[publicOriginal.id to it]
                            ?: verifiedPublicSlots[incoming.id to it]
                            ?: verifiedPublicSlots[stepMap.rootMessageId to it]
                    }
                    resultParts += if (part is UIMessagePart.Tool) {
                        safePublicToolPart(
                            part = part,
                            publicFallback = null,
                            verifiedOutput = verifiedOut,
                            allowFreshPublicClean = true,
                        )
                    } else {
                        part
                    }
                }
            }
            return incoming.copy(
                translation = publicOriginal.translation ?: incoming.translation,
                parts = resultParts,
                sourceSlots = null,
                partSourceIndexes = null,
            )
        }

        /** Compatibility wrapper building a [StepSlotMap] from `(publicOriginal, stepBase)`. */
        internal fun projectAssistantForPublic(
            incoming: UIMessage,
            publicOriginal: UIMessage?,
            stepBase: UIMessage? = null,
            verifiedPublicSlots: Map<Pair<Uuid, Int>, List<UIMessagePart>> = emptyMap(),
            isStepBaseReplacement: Boolean = false,
        ): UIMessage? {
            if (incoming.role != MessageRole.ASSISTANT) return incoming
            val stepMap = when {
                publicOriginal != null && stepBase != null -> StepSlotMap.fromBases(publicOriginal, stepBase)
                publicOriginal != null -> StepSlotMap(
                    messageId = incoming.id,
                    rootMessageId = publicOriginal.id,
                    publicBase = publicOriginal,
                    modelBase = null,
                    originalPrefixSize = publicOriginal.parts.size,
                    projectedPrefixSlots = incoming.sourceSlots,
                )
                else -> StepSlotMap(
                    messageId = incoming.id,
                    rootMessageId = incoming.id,
                    publicBase = null,
                    modelBase = stepBase,
                    originalPrefixSize = 0,
                    projectedPrefixSlots = incoming.sourceSlots ?: stepBase?.sourceSlots,
                )
            }
            val slotsAlignedToCurrentParts = stepBase == null &&
                incoming.sourceSlots?.size == incoming.parts.size
            return projectAssistantForPublic(
                incoming = incoming,
                stepMap = stepMap,
                verifiedPublicSlots = verifiedPublicSlots,
                isStepBaseReplacement = isStepBaseReplacement,
                framePartSourceIndexes = if (slotsAlignedToCurrentParts) null else incoming.partSourceIndexes,
            )
        }

        /**
         * Post-merge public sanitization for stop retention, `mergeCompletedPublic`, and protocol
         * rollback. When [alreadyPublic] is true, inspects each tool slot in-place without
         * re-applying `sourceSlots`. When [publicFallback] is null and `sourceSlots` carries
         * explicit synthetic `null` prefix entries, strips only those synthetic entries.
         */
        internal fun sanitizePublicAssistantMessage(
            message: UIMessage,
            publicFallback: UIMessage? = null,
            verifiedPublicSlots: Map<Pair<Uuid, Int>, List<UIMessagePart>> = emptyMap(),
            alreadyPublic: Boolean = false,
        ): UIMessage {
            if (message.role != MessageRole.ASSISTANT) return message
            if (!alreadyPublic && publicFallback != null && (message.sourceSlots != null || message.partSourceIndexes != null)) {
                return projectAssistantForPublic(
                    incoming = message,
                    publicOriginal = publicFallback,
                    stepBase = null,
                    verifiedPublicSlots = verifiedPublicSlots,
                    isStepBaseReplacement = false,
                ) ?: publicFallback
            }
            val slots = if (alreadyPublic) null else message.sourceSlots
            val slotsAlignedToCurrentParts = slots != null && slots.size == message.parts.size
            val preStripIndexes = if (alreadyPublic || slotsAlignedToCurrentParts) null else message.partSourceIndexes
            var changed = message.sourceSlots != null || message.partSourceIndexes != null
            val parts = ArrayList<UIMessagePart>(message.parts.size)
            for ((idx, part) in message.parts.withIndex()) {
                if (slots != null) {
                    val slotLookupIdx = if (slotsAlignedToCurrentParts) idx else (preStripIndexes?.getOrNull(idx) ?: idx)
                    if (slotLookupIdx < slots.size && slots[slotLookupIdx] == null) {
                        changed = true
                        continue
                    }
                }
                if (part !is UIMessagePart.Tool || !part.isExecuted) {
                    parts += part
                    continue
                }
                val oldTool = (publicFallback?.parts?.getOrNull(idx) as? UIMessagePart.Tool)?.takeIf {
                    it.toolCallId == part.toolCallId && it.toolName == part.toolName && it.input == part.input
                }
                val verifiedOut = verifiedPublicSlots[message.id to idx]
                    ?: publicFallback?.let { verifiedPublicSlots[it.id to idx] }
                val safe = safePublicToolPart(part, oldTool, verifiedOut, allowFreshPublicClean = true)
                if (safe !== part) changed = true
                parts += safe
            }
            return if (changed) {
                message.copy(parts = parts, sourceSlots = null, partSourceIndexes = null)
            } else {
                message
            }
        }

        internal fun stripTrailingNotices(messages: List<UIMessage>): Pair<List<UIMessage>, List<UIMessage>> {
            var end = messages.size
            while (end > 0 && messages[end - 1].isNoticeOnly()) end--
            return if (end == messages.size) messages to emptyList()
            else messages.subList(0, end) to messages.subList(end, messages.size)
        }

        internal fun stripTrailingNoticesAndPrivateDeliveries(
            messages: List<UIMessage>,
        ): Pair<List<UIMessage>, List<UIMessage>> {
            var end = messages.size
            while (end > 0 && (messages[end - 1].isNoticeOnly() || isPrivateDeliveryMessage(messages[end - 1]))) end--
            return if (end == messages.size) messages to emptyList()
            else messages.subList(0, end) to messages.subList(end, messages.size)
        }

        private fun matchesExpiredOperation(original: WorkOperation, tool: UIMessagePart.Tool): Boolean {
            if (!original.expiredCall) return false
            val args = runCatching {
                JsonInstant.parseToJsonElement(tool.input.ifBlank { "{}" }) as? JsonObject
            }.getOrNull() ?: return false
            val nameMatches = original.name == tool.toolName ||
                (original.name.startsWith("coordinate.") &&
                    original.name == "coordinate.${args.str("action") ?: "invalid"}")
            return nameMatches && original.parametersHash == CliPrompts.hash(args.toString())
        }

        internal fun publicToolOutput(privateOutput: List<UIMessagePart>): List<UIMessagePart>? {
            val stripped = privateOutput.dropLastWhile(::isMarkedDeliveryPart)
            if (stripped.any(::isMarkedDeliveryPart)) {
                return null
            }
            return stripped.takeIf { it.isNotEmpty() }
        }

        private fun isPublicPrefixOfPrivate(
            privateOutput: List<UIMessagePart>,
            publicOutput: List<UIMessagePart>,
        ): Boolean {
            if (privateOutput.size < publicOutput.size) return false
            for (i in publicOutput.indices) {
                if (privateOutput[i] != publicOutput[i]) return false
            }
            return true
        }

        private fun isPrivateAppendedDeliveryOutput(
            privateOutput: List<UIMessagePart>,
            publicOutput: List<UIMessagePart>,
        ): Boolean {
            if (privateOutput == publicOutput) return true
            if (publicOutput.isEmpty() || !isPublicPrefixOfPrivate(privateOutput, publicOutput)) return false
            return privateOutput.subList(publicOutput.size, privateOutput.size).all(::isMarkedDeliveryPart)
        }

        private data class ToolMergeResult(
            val message: UIMessage,
            val publicBackfills: List<PublicSlotBackfill>,
            val verifiedPublicSlots: Map<Pair<Uuid, Int>, List<UIMessagePart>>,
        )

        private fun applyToolDecisions(
            privateMsg: UIMessage,
            publicMsg: UIMessage,
            allowApproved: Boolean,
            approvedSlots: Set<Int>? = null,
            requireVerifiedDeliveryDiff: Boolean,
            evidence: WorkLedger.LegacyHistoryEvidence? = null,
            clearedExpiredSlots: Set<Int> = emptySet(),
            nodeId: Uuid? = null,
            selectIndex: Int? = null,
        ): ToolMergeResult {
            check(privateMsg.id == publicMsg.id && privateMsg.role == publicMsg.role && privateMsg.parts.size == publicMsg.parts.size) {
                "待审批消息已变更。"
            }
            var changed = false
            val backfills = mutableListOf<PublicSlotBackfill>()
            val verifiedSlots = HashMap<Pair<Uuid, Int>, List<UIMessagePart>>()
            val parts = privateMsg.parts.mapIndexed { index, part ->
                val shown = publicMsg.parts[index]
                if (part !is UIMessagePart.Tool) {
                    check(shown !is UIMessagePart.Tool) { "待审批的工具或参数已变更。" }
                    return@mapIndexed part
                }
                check(shown is UIMessagePart.Tool && shown.toolCallId == part.toolCallId &&
                    shown.toolName == part.toolName && shown.input == part.input) {
                    "待审批的工具或参数已变更。"
                }
                val merged = when {
                    part.isExecuted && !shown.isExecuted -> {
                        if (requireVerifiedDeliveryDiff) {
                            val verified = if (evidence != null) {
                                verifyPublicBackfill(privateMsg.id, index, part, shown, evidence)
                            } else {
                                publicToolOutput(part.output)
                            }
                            check(verified != null) {
                                "私有历史与公开记录的工具回执无法核对，已保留原始记录，未继续恢复。"
                            }
                            verifiedSlots[privateMsg.id to index] = verified
                            backfills += PublicSlotBackfill(
                                messageId = privateMsg.id,
                                partIndex = index,
                                tool = shown.copy(
                                    output = verified,
                                    startedAt = shown.startedAt ?: part.startedAt,
                                    finishedAt = shown.finishedAt ?: part.finishedAt,
                                ),
                                nodeId = nodeId,
                                selectIndex = selectIndex,
                            )
                        }
                        part
                    }
                    !part.isExecuted && shown.isExecuted -> {
                        verifiedSlots[privateMsg.id to index] = shown.output
                        shown
                    }
                    part.isExecuted && shown.isExecuted -> {
                        val compatible = if (requireVerifiedDeliveryDiff) {
                            isPrivateAppendedDeliveryOutput(part.output, shown.output)
                        } else {
                            isPublicPrefixOfPrivate(part.output, shown.output)
                        }
                        check(compatible) {
                            "私有历史与公开记录的工具结果冲突，已保留原始记录。"
                        }
                        verifiedSlots[privateMsg.id to index] = shown.output
                        part
                    }
                    else -> {
                        val partTerminalDecision = part.approvalState is ToolApprovalState.Denied ||
                            part.approvalState is ToolApprovalState.Answered
                        val shownTerminalDecision = shown.approvalState is ToolApprovalState.Denied ||
                            shown.approvalState is ToolApprovalState.Answered
                        if (partTerminalDecision && shownTerminalDecision) {
                            check(part.approvalState == shown.approvalState) {
                                "私有历史与公开记录的审批决定冲突，已保留原始记录。"
                            }
                        }
                        val effectiveStartedAt = if (index in clearedExpiredSlots) {
                            part.startedAt
                        } else {
                            part.startedAt ?: shown.startedAt
                        }
                        val slotApprovedAllowed = if (approvedSlots != null) index in approvedSlots else allowApproved
                        when {
                            partTerminalDecision -> part.copy(startedAt = effectiveStartedAt)
                            shownTerminalDecision -> shown.copy(
                                approvalState = shown.approvalState,
                                startedAt = effectiveStartedAt,
                            )
                            part.approvalState is ToolApprovalState.Pending -> when (shown.approvalState) {
                                is ToolApprovalState.Approved -> if (slotApprovedAllowed) {
                                    shown.copy(startedAt = effectiveStartedAt)
                                } else {
                                    part.copy(startedAt = effectiveStartedAt)
                                }
                                else -> part.copy(startedAt = effectiveStartedAt)
                            }
                            part.approvalState is ToolApprovalState.Approved &&
                                !slotApprovedAllowed &&
                                effectiveStartedAt == null -> {
                                part.copy(approvalState = ToolApprovalState.Pending, startedAt = null)
                            }
                            else -> part.copy(startedAt = effectiveStartedAt)
                        }
                    }
                }
                if (merged != part) changed = true
                merged
            }
            val resultMsg = if (changed) privateMsg.copy(parts = parts) else privateMsg
            return ToolMergeResult(resultMsg, backfills, verifiedSlots)
        }

        internal fun mergeToolStates(privateMsg: UIMessage, publicMsg: UIMessage): UIMessage =
            applyToolDecisions(
                privateMsg = privateMsg,
                publicMsg = publicMsg,
                allowApproved = true,
                approvedSlots = null,
                requireVerifiedDeliveryDiff = true,
            ).message

        private fun restoreApprovalBatchWithClearedSlots(
            history: List<UIMessage>,
            operations: List<WorkOperation>,
            taskId: String? = null,
        ): Pair<List<UIMessage>, Set<Int>> {
            val (stripped, suffix) = stripTrailingNoticesAndPrivateDeliveries(history)
            val last = stripped.lastOrNull()
                ?: error("原待审操作和已保存的工具批次不一致。已保留进度，未重新执行。")
            val byPosition = operations
                .filter { op ->
                    (taskId == null || op.taskId == taskId) &&
                        !op.internalRecord &&
                        op.operationId.startsWith("${op.attempt}:")
                }
                .associateBy { it.operationId.callPosition(it.attempt) }
            var found = false
            val clearedSlots = HashSet<Int>()
            val parts = last.parts.mapIndexed { index, part ->
                if (part !is UIMessagePart.Tool) return@mapIndexed part
                val original = byPosition["${last.id}:$index:${part.toolCallId}"]
                if (part.isExecuted) {
                    if (original != null && matchesExpiredOperation(original, part)) {
                        found = true
                    }
                    return@mapIndexed part
                }
                if (part.approvalState is ToolApprovalState.Denied || part.approvalState is ToolApprovalState.Answered) {
                    return@mapIndexed part
                }
                when {
                    original?.expiredCall == true -> {
                        check(matchesExpiredOperation(original, part)) {
                            "原待审操作和已保存的工具批次不一致。已保留进度，未重新执行。"
                        }
                        found = true
                        clearedSlots += index
                        part.copy(approvalState = ToolApprovalState.Auto, startedAt = null)
                    }
                    original?.error == "APPROVAL_DENIED" -> part.copy(approvalState = ToolApprovalState.Denied(""))
                    original != null -> part.copy(output = closedPendingToolOutput(part, "PREVIOUS_ATTEMPT"))
                    part.approvalState is ToolApprovalState.Approved -> part.copy(approvalState = ToolApprovalState.Auto)
                    else -> part
                }
            }
            check(found) { "原待审操作和已保存的工具批次不一致。已保留进度，未重新执行。" }
            val updated = stripped.dropLast(1) + last.copy(parts = parts)
            return (if (suffix.isEmpty()) updated else updated + suffix) to clearedSlots
        }

        internal fun restoreApprovalBatch(history: List<UIMessage>, operations: List<WorkOperation>): List<UIMessage> =
            restoreApprovalBatchWithClearedSlots(history, operations).first

        /** The chat shows a dispatch receipt. Only the private history contains the delivered body. */
        internal fun applyApproval(history: List<UIMessage>, approved: UIMessage): List<UIMessage> {
            val (stripped, suffix) = stripTrailingNoticesAndPrivateDeliveries(history)
            val last = stripped.lastOrNull() ?: error("待审批消息已变更。")
            val merged = applyToolDecisions(
                privateMsg = last,
                publicMsg = approved,
                allowApproved = true,
                approvedSlots = null,
                requireVerifiedDeliveryDiff = false,
            ).message
            val updated = stripped.dropLast(1) + merged
            return if (suffix.isEmpty()) updated else updated + suffix
        }

        /**
         * Deterministically reconstructs legacy projected views of an assistant containing
         * unexecuted/pending tools by projecting only the settled prefix before the unexecuted
         * batch via [ContextPolicy] and reattaching the unexecuted tail with exact `sourceSlots`.
         * Needed because `UIMessage.toolGroups()` returns empty when any tool is `!isExecuted`.
         */
        internal fun reconstructLegacyProjectedPendingCandidates(
            publicMsg: UIMessage,
            policy: ContextPolicy,
        ): List<UIMessage> {
            if (publicMsg.role != MessageRole.ASSISTANT) return emptyList()
            val firstUnexecuted = publicMsg.parts.indexOfFirst { it is UIMessagePart.Tool && !it.isExecuted }
            if (firstUnexecuted < 0) return emptyList()
            val idStr = publicMsg.id.toString()
            val note = policy.corrections[idStr]?.takeIf(String::isNotBlank)
            val hasRelevantPolicy = policy.excluded.any { it.startsWith("$idStr/tool/") } ||
                note != null ||
                policy.temporary.keys.any { it.startsWith("message/$idStr/") }
            if (!hasRelevantPolicy) return emptyList()

            val splitPoints = linkedSetOf<Int>()
            if (firstUnexecuted > 0) {
                var stepStart = firstUnexecuted
                if ((publicMsg.parts[firstUnexecuted] as? UIMessagePart.Tool)?.startsStep != true) {
                    while (stepStart > 0 && publicMsg.parts[stepStart - 1] is UIMessagePart.Tool) {
                        stepStart--
                        if ((publicMsg.parts[stepStart] as? UIMessagePart.Tool)?.startsStep == true) break
                    }
                }
                if (stepStart > 0) splitPoints += stepStart
                splitPoints += firstUnexecuted
            } else if (note != null) {
                splitPoints += 0
            }

            val candidates = mutableListOf<UIMessage>()
            val correctionPart = note?.let { UIMessagePart.Text("\n\n[Correction] $it") }
            for (splitIdx in splitPoints) {
                val prefixParts = publicMsg.parts.subList(0, splitIdx)
                if (prefixParts.any { it is UIMessagePart.Tool && !it.isExecuted }) continue
                val baseParts: List<UIMessagePart>
                val baseSlots: List<Int?>
                if (prefixParts.isEmpty()) {
                    baseParts = emptyList()
                    baseSlots = emptyList()
                } else {
                    val prefixMsg = publicMsg.copy(
                        parts = prefixParts,
                        sourceSlots = null,
                        referenceSlots = emptySet(),
                    )
                    val projectedPrefix = prefixMsg.projectTemporary(policy)?.projectTools(policy)
                    baseParts = projectedPrefix?.parts.orEmpty()
                    baseSlots = if (projectedPrefix == null) {
                        emptyList()
                    } else {
                        projectedPrefix.sourceSlots ?: List(baseParts.size) { it }
                    }
                }
                val tailParts = publicMsg.parts.subList(splitIdx, publicMsg.parts.size)
                val tailSlots: List<Int?> = (splitIdx until publicMsg.parts.size).toList()
                if (correctionPart == null) {
                    val reconstructed = publicMsg.copy(
                        parts = baseParts + tailParts,
                        sourceSlots = baseSlots + tailSlots,
                    )
                    if (reconstructed.parts != publicMsg.parts) {
                        candidates += reconstructed
                    }
                } else {
                    if (splitIdx > 0) {
                        candidates += publicMsg.copy(
                            parts = baseParts + correctionPart + tailParts,
                            sourceSlots = baseSlots + null + tailSlots,
                        )
                    }
                    candidates += publicMsg.copy(
                        parts = baseParts + tailParts + correctionPart,
                        sourceSlots = baseSlots + tailSlots + null,
                    )
                }
            }
            return candidates.distinctBy { it.parts to it.sourceSlots }
        }

        /**
         * If an older HISTORY stored a projected assistant whose parts match [projectedPublicMsg]
         * 1:1 (or a deterministically reconstructed settled-prefix projection for pending batches),
         * restores it onto the unprojected [publicMsg] using [StepSlotMap] without guessing.
         * Verifies executed tool non-delivery prefixes against [publicMsg] / [projectedPublicMsg]
         * so tampered or conflicting receipts are rejected instead of silently overwritten.
         */
        private fun expandLegacyProjectedAssistant(
            privateMsg: UIMessage,
            publicMsg: UIMessage,
            projectedPublicMsg: UIMessage?,
            policy: ContextPolicy? = null,
        ): UIMessage? {
            val candidates = buildList {
                if (projectedPublicMsg != null && projectedPublicMsg.id == publicMsg.id) {
                    add(projectedPublicMsg)
                } else if (policy != null && publicMsg.parts.none { it is UIMessagePart.Tool && !it.isExecuted }) {
                    val projected = publicMsg.projectTemporary(policy)?.projectTools(policy)
                    if (projected != null) {
                        val note = policy.corrections[publicMsg.id.toString()]?.takeIf(String::isNotBlank)
                        val withCorrection = if (note == null) projected else {
                            val slots = projected.sourceSlots
                            projected.copy(
                                parts = projected.parts + UIMessagePart.Text("\n\n[Correction] $note"),
                                sourceSlots = List(projected.parts.size + 1) { index ->
                                    when {
                                        index == projected.parts.size -> null
                                        slots == null -> index
                                        else -> slots.getOrNull(index)
                                    }
                                },
                            )
                        }
                        if (withCorrection.parts != publicMsg.parts) add(withCorrection)
                    }
                }
                if (policy != null) addAll(reconstructLegacyProjectedPendingCandidates(publicMsg, policy))
            }.distinctBy { it.parts to it.sourceSlots }
            for (candidate in candidates) {
                if (privateMsg.parts.size != candidate.parts.size) continue
                val stepMap = StepSlotMap.fromBases(publicMsg, candidate)
                val restoredParts = publicMsg.parts.toMutableList()
                val mappedSlots = HashSet<Int>()
                var matched = true
                for ((projIdx, privPart) in privateMsg.parts.withIndex()) {
                    if (stepMap.isSyntheticPrefixSlot(projIdx)) {
                        if (privPart is UIMessagePart.Tool) {
                            matched = false
                            break
                        }
                        continue
                    }
                    val origSlot = stepMap.modelToOriginal(projIdx)
                    if (origSlot == null || origSlot !in publicMsg.parts.indices || !mappedSlots.add(origSlot)) {
                        matched = false
                        break
                    }
                    val pubPart = publicMsg.parts[origSlot]
                    val projPart = candidate.parts.getOrNull(projIdx)
                    if (privPart is UIMessagePart.Tool) {
                        if (pubPart !is UIMessagePart.Tool ||
                            pubPart.toolCallId != privPart.toolCallId ||
                            pubPart.toolName != privPart.toolName ||
                            pubPart.input != privPart.input
                        ) {
                            matched = false
                            break
                        }
                        if (pubPart.isExecuted && privPart.isExecuted) {
                            val nonDeliveryPrefix = privPart.output.dropLastWhile(::isMarkedDeliveryPart)
                            if (nonDeliveryPrefix.isEmpty() || nonDeliveryPrefix.any(::isMarkedDeliveryPart)) {
                                matched = false
                                break
                            }
                            val deliveryTail = privPart.output.subList(nonDeliveryPrefix.size, privPart.output.size)
                            val matchesPublicPrefix = nonDeliveryPrefix == pubPart.output ||
                                (projPart is UIMessagePart.Tool && projPart.isExecuted && nonDeliveryPrefix == projPart.output)
                            if (!matchesPublicPrefix) {
                                matched = false
                                break
                            }
                            restoredParts[origSlot] = if (deliveryTail.isEmpty()) {
                                pubPart
                            } else {
                                pubPart.copy(output = pubPart.output + deliveryTail)
                            }
                        } else if (!pubPart.isExecuted && privPart.isExecuted) {
                            restoredParts[origSlot] = privPart
                        } else if (!pubPart.isExecuted && !privPart.isExecuted) {
                            restoredParts[origSlot] = pubPart.copy(
                                approvalState = privPart.approvalState,
                                startedAt = privPart.startedAt,
                            )
                        }
                    } else if (pubPart is UIMessagePart.Tool) {
                        matched = false
                        break
                    }
                }
                if (matched) return publicMsg.copy(parts = restoredParts)
            }
            return null
        }

        private fun assistantToolsAligned(lhs: UIMessage, rhs: UIMessage): Boolean =
            lhs.parts.size == rhs.parts.size && lhs.parts.indices.all { i ->
                val a = lhs.parts[i]
                val b = rhs.parts[i]
                if (a is UIMessagePart.Tool) {
                    b is UIMessagePart.Tool &&
                        a.toolCallId == b.toolCallId &&
                        a.toolName == b.toolName &&
                        a.input == b.input
                } else {
                    b !is UIMessagePart.Tool
                }
            }

        private fun reconcileMainHistoryCore(
            privateHistory: List<UIMessage>,
            publicMessages: List<UIMessage>,
            requestNodes: List<MessageNode>?,
            projectedPublicMessages: List<UIMessage>?,
            allPublicMessageIds: Set<Uuid>,
            approvedMessageId: Uuid?,
            approvedSlots: Set<Int>?,
            evidence: WorkLedger.LegacyHistoryEvidence?,
            clearedExpiredSlots: Set<Int>,
            policy: ContextPolicy? = null,
        ): ReconciledMainHistory {
            if (privateHistory.isEmpty()) {
                return ReconciledMainHistory(
                    messages = publicMessages,
                    publicBackfills = emptyList(),
                    verifiedPublicSlots = emptyMap(),
                    changedFromNormalized = false,
                    pendingAssistantId = null,
                )
            }
            var working = privateHistory

            // 1) If public tree has a newer committed active checkpoint missing from private history,
            // insert it at the verified cut point without replacing earlier private history.
            val latestPublicCpIdx = publicMessages.indexOfLast { it.activeCheckpoint }
            if (latestPublicCpIdx >= 0) {
                val latestPublicCp = publicMessages[latestPublicCpIdx]
                if (working.none { it.id == latestPublicCp.id && it.activeCheckpoint }) {
                    val pubCutMsg = publicMessages.getOrNull(latestPublicCpIdx - 1)
                    val privCutIdx = pubCutMsg?.let { cut -> working.indexOfLast { it.id == cut.id } } ?: -1
                    check(privCutIdx >= 0) { "私有历史与当前分支检查点无法关联，已保留原任务记录。" }
                    val afterCut = working.subList(privCutIdx + 1, working.size)
                    val pubAfterCp = publicMessages.subList(latestPublicCpIdx + 1, publicMessages.size)
                    val nonSyntheticAfterCut = afterCut.filterNot(::isPrivateDeliveryMessage)
                    check(nonSyntheticAfterCut.size <= pubAfterCp.size &&
                        nonSyntheticAfterCut.indices.all { i ->
                            val privMsg = nonSyntheticAfterCut[i]
                            val pubMsg = pubAfterCp[i]
                            privMsg.id == pubMsg.id &&
                                (privMsg.role == MessageRole.ASSISTANT || privMsg.parts == pubMsg.parts)
                        }
                    ) { "私有历史与当前分支检查点后缀不一致，已保留原任务记录。" }
                    working = working.subList(0, privCutIdx + 1) + latestPublicCp + afterCut
                }
            }

            // 2) Unified tail alignment for both explicit approval and automatic/cold recovery:
            val (stripped, privTrailingSuffix) = stripTrailingNoticesAndPrivateDeliveries(working)
            val tailNonSuffix = stripped.lastOrNull()
                ?: error("私有历史与当前分支不匹配，已保留原任务记录。")
            val pubAnchorIdx = if (approvedMessageId != null) {
                check(tailNonSuffix.id == approvedMessageId) { "待审批消息已变更。" }
                publicMessages.indexOfLast { it.id == approvedMessageId }.also {
                    check(it >= 0) { "审批消息已不在当前分支。" }
                }
            } else {
                publicMessages.indexOfLast { it.id == tailNonSuffix.id }.also {
                    check(it >= 0) { "私有历史与当前分支不匹配，已保留原任务记录。" }
                }
            }

            // 3) Verify earlier messages in stripped: reject unverified non-public USER envelopes,
            // verify earlier assistants' tool outputs, and collect verified slots / backfills.
            val publicById = publicMessages.associateBy { it.id }
            val nodeByMessageId = requestNodes?.associateBy { it.currentMessage.id }.orEmpty()
            val projectedById = projectedPublicMessages?.associateBy { it.id }.orEmpty()
            var cachedPolicy: ContextPolicy? = policy
            var policyLoaded = policy != null
            fun resolvedPolicy(): ContextPolicy? {
                if (!policyLoaded) {
                    policyLoaded = true
                    cachedPolicy = evidence?.conversationId?.let { Uuid.parseOrNull(it)?.let(ContextJournal::policy) }
                }
                return cachedPolicy
            }
            val verifiedPublicSlots = HashMap<Pair<Uuid, Int>, List<UIMessagePart>>()
            val collectedBackfills = mutableListOf<PublicSlotBackfill>()
            val reconciledPrefix = stripped.toMutableList()

            for (idx in 0 until stripped.size) {
                val privMsg = stripped[idx]
                if (privMsg.role == MessageRole.USER &&
                    !isPrivateDeliveryMessage(privMsg) &&
                    !privMsg.isContextCheckpoint &&
                    !privMsg.isNoticeOnly() &&
                    !privMsg.isSynthetic
                ) {
                    check(privMsg.id in allPublicMessageIds) {
                        "私有历史包含无法核对的内部来信，已保留原始记录，未继续恢复。"
                    }
                } else if (idx < stripped.lastIndex && privMsg.role == MessageRole.ASSISTANT) {
                    val pubMsg = publicById[privMsg.id] ?: continue
                    if (pubMsg.role != MessageRole.ASSISTANT) continue
                    if (privMsg.parts.none { it is UIMessagePart.Tool } &&
                        pubMsg.parts.none { it is UIMessagePart.Tool }
                    ) continue
                    val alignedPriv = if (assistantToolsAligned(privMsg, pubMsg)) {
                        privMsg
                    } else {
                        checkNotNull(
                            expandLegacyProjectedAssistant(privMsg, pubMsg, projectedById[privMsg.id], resolvedPolicy())
                        ) {
                            "私有历史与公开记录的早先工具记录冲突或无法对齐，已保留原始记录，未继续恢复。"
                        }
                    }
                    if (alignedPriv !== privMsg) reconciledPrefix[idx] = alignedPriv
                    val boundNode = nodeByMessageId[pubMsg.id]
                    for ((partIdx, part) in alignedPriv.parts.withIndex()) {
                        if (part !is UIMessagePart.Tool || !part.isExecuted) continue
                        val pubPart = pubMsg.parts[partIdx]
                        if (pubPart !is UIMessagePart.Tool ||
                            pubPart.toolCallId != part.toolCallId ||
                            pubPart.toolName != part.toolName ||
                            pubPart.input != part.input
                        ) continue
                        if (pubPart.isExecuted) {
                            check(isPrivateAppendedDeliveryOutput(part.output, pubPart.output)) {
                                "私有历史与公开记录的早先工具结果冲突，已保留原始记录。"
                            }
                            verifiedPublicSlots[privMsg.id to partIdx] = pubPart.output
                        } else if (part.output.any { it.metadata?.str(RECEIPT)?.isNotBlank() == true || isMarkedDeliveryPart(it) }) {
                            val verified = if (evidence != null) {
                                verifyPublicBackfill(privMsg.id, partIdx, part, pubPart, evidence)
                            } else {
                                publicToolOutput(part.output)
                            }
                            check(verified != null) {
                                "私有历史与公开记录的早先工具回执无法核对，已保留原始记录，未继续恢复。"
                            }
                            verifiedPublicSlots[privMsg.id to partIdx] = verified
                            collectedBackfills += PublicSlotBackfill(
                                messageId = privMsg.id,
                                partIndex = partIdx,
                                tool = pubPart.copy(
                                    output = verified,
                                    startedAt = pubPart.startedAt ?: part.startedAt,
                                    finishedAt = pubPart.finishedAt ?: part.finishedAt,
                                ),
                                nodeId = boundNode?.id,
                                selectIndex = boundNode?.selectIndex,
                            )
                        }
                    }
                }
            }

            val publicSuffix = if (pubAnchorIdx < publicMessages.lastIndex) {
                publicMessages.subList(pubAnchorIdx + 1, publicMessages.size)
            } else {
                emptyList()
            }
            check(publicSuffix.all { it.isNoticeOnly() }) {
                "私有历史与当前分支存在未对齐的新消息，已保留原任务记录。"
            }
            val privPublicNotices = privTrailingSuffix.filterNot(::isPrivateDeliveryMessage)
            check(privPublicNotices.size <= publicSuffix.size) {
                "私有历史中的通知超出当前允许分支，已保留原任务记录。"
            }
            val seenNoticeIds = HashSet<Uuid>()
            for (i in privPublicNotices.indices) {
                val privNotice = privPublicNotices[i]
                val pubNotice = publicSuffix[i]
                check(seenNoticeIds.add(privNotice.id)) {
                    "私有历史存在重复的通知标识，已保留原任务记录。"
                }
                check(privNotice.id == pubNotice.id && privNotice.parts == pubNotice.parts) {
                    "私有历史中的通知顺序或内容与当前分支不一致，已保留原任务记录。"
                }
            }
            val missingPublicNotices = publicSuffix.subList(privPublicNotices.size, publicSuffix.size)
            val existingBaseIds = stripped.mapTo(HashSet()) { it.id }
            check(missingPublicNotices.none { it.id in existingBaseIds || !seenNoticeIds.add(it.id) }) {
                "私有历史存在重复的通知标识，已保留原任务记录。"
            }

            val pubTail = publicMessages[pubAnchorIdx]
            val boundTailNode = requestNodes?.getOrNull(pubAnchorIdx)?.takeIf { it.currentMessage.id == pubTail.id }
                ?: nodeByMessageId[pubTail.id]
            val tailForMerge = if (tailNonSuffix.role == MessageRole.ASSISTANT &&
                !assistantToolsAligned(tailNonSuffix, pubTail)
            ) {
                expandLegacyProjectedAssistant(tailNonSuffix, pubTail, projectedById[pubTail.id], resolvedPolicy())
                    ?: tailNonSuffix
            } else {
                tailNonSuffix
            }
            val tailMerge = if (tailForMerge.role == MessageRole.ASSISTANT) {
                applyToolDecisions(
                    privateMsg = tailForMerge,
                    publicMsg = pubTail,
                    allowApproved = approvedMessageId != null,
                    approvedSlots = approvedSlots,
                    requireVerifiedDeliveryDiff = true,
                    evidence = evidence,
                    clearedExpiredSlots = clearedExpiredSlots,
                    nodeId = boundTailNode?.id,
                    selectIndex = boundTailNode?.selectIndex,
                )
            } else {
                ToolMergeResult(tailForMerge, emptyList(), emptyMap())
            }
            verifiedPublicSlots.putAll(tailMerge.verifiedPublicSlots)
            collectedBackfills += tailMerge.publicBackfills
            val mergedTail = tailMerge.message
            reconciledPrefix[reconciledPrefix.lastIndex] = mergedTail
            val fullOrderedSuffix = privTrailingSuffix + missingPublicNotices
            // Keep the COMPLETE ordered private history H0 (never truncate trailing L/N).
            val completeHistory = if (fullOrderedSuffix.isEmpty()) reconciledPrefix else reconciledPrefix + fullOrderedSuffix
            val pendingAssistantId = if (mergedTail.role == MessageRole.ASSISTANT &&
                mergedTail.getTools().any { !it.isExecuted }
            ) mergedTail.id else null

            return ReconciledMainHistory(
                messages = completeHistory,
                publicBackfills = collectedBackfills,
                verifiedPublicSlots = verifiedPublicSlots,
                changedFromNormalized = completeHistory != privateHistory,
                pendingAssistantId = pendingAssistantId,
            )
        }

        internal fun reconcilePrivateHistoryWithPublic(
            privateHistory: List<UIMessage>,
            publicMessages: List<UIMessage>,
            approvedMessageId: Uuid? = null,
            onDetachSuffix: ((Uuid, List<UIMessage>) -> Unit)? = null,
        ): List<UIMessage> {
            val reconciled = reconcileMainHistoryCore(
                privateHistory = privateHistory,
                publicMessages = publicMessages,
                requestNodes = null,
                projectedPublicMessages = null,
                allPublicMessageIds = publicMessages.mapTo(HashSet()) { it.id },
                approvedMessageId = approvedMessageId,
                approvedSlots = null,
                evidence = null,
                clearedExpiredSlots = emptySet(),
            )
            val pendingId = reconciled.pendingAssistantId ?: return reconciled.messages
            val ownerIdx = reconciled.messages.indexOfLast { it.id == pendingId }
            if (ownerIdx < 0 || ownerIdx == reconciled.messages.lastIndex) return reconciled.messages
            val suffix = reconciled.messages.subList(ownerIdx + 1, reconciled.messages.size)
            onDetachSuffix?.invoke(pendingId, suffix)
            return reconciled.messages.subList(0, ownerIdx + 1)
        }

        /**
         * Apply a public batch replacement (optional mid-turn checkpoint C, restored old notices,
         * and/or newly delivered notices) onto the live private WorkRun history in GenerationLoop,
         * preserving all private tool outputs and synthetic deliveries.
         */
        internal fun mergeBatchReplacement(
            privateMessages: List<UIMessage>,
            publicReplacement: List<UIMessage>,
        ): List<UIMessage> {
            if (privateMessages.isEmpty()) return publicReplacement
            if (publicReplacement.isEmpty()) return privateMessages
            var working = privateMessages

            // 1) Handle a newly committed checkpoint C in publicReplacement.
            val latestCpIdx = publicReplacement.indexOfLast { it.activeCheckpoint }
            if (latestCpIdx >= 0) {
                val cp = publicReplacement[latestCpIdx]
                if (working.none { it.id == cp.id && it.activeCheckpoint }) {
                    val pubCut = publicReplacement.getOrNull(latestCpIdx - 1)
                    val privCutIdx = pubCut?.let { cut -> working.indexOfLast { it.id == cut.id } } ?: -1
                    check(privCutIdx >= 0) { "私有历史与轮中检查点切点不匹配，已保留原任务记录。" }
                    working = working.subList(0, privCutIdx + 1) + cp + working.subList(privCutIdx + 1, working.size)
                }
            }

            // 2) Append only verified missing trailing notices after the matched tail of working.
            val lastPublicIdxInWorking = working.indexOfLast { !isPrivateDeliveryMessage(it) }
            check(lastPublicIdxInWorking >= 0) { "私有历史缺少可对齐的公开锚点。" }
            val anchorMsg = working[lastPublicIdxInWorking]
            val pubAnchorIdx = publicReplacement.indexOfLast { it.id == anchorMsg.id }
            check(pubAnchorIdx >= 0) { "私有历史与批次替换不匹配，已保留原任务记录。" }
            val suffix = if (pubAnchorIdx < publicReplacement.lastIndex) {
                publicReplacement.subList(pubAnchorIdx + 1, publicReplacement.size)
            } else {
                emptyList()
            }
            if (suffix.isEmpty()) return working
            check(suffix.all { it.isNoticeOnly() }) { "批次替换包含非通知后缀，已保留私有历史。" }
            val existingIds = working.mapTo(HashSet()) { it.id }
            check(suffix.none { it.id in existingIds }) { "批次替换包含重复通知标识，已保留私有历史。" }
            return working + suffix
        }

        internal fun includesDelivery(
            messages: List<UIMessage>,
            bodies: List<String>,
            requiredMetadata: JsonObject? = null,
        ): Boolean {
            if (bodies.isEmpty()) return false
            val remaining = bodies.toMutableList()
            for (message in messages) {
                for (part in message.parts) {
                    when (part) {
                        is UIMessagePart.Tool -> for (output in part.output) {
                            if (output is UIMessagePart.Text &&
                                (requiredMetadata == null || output.metadata === requiredMetadata)
                            ) {
                                remaining.remove(output.text)
                            }
                        }
                        is UIMessagePart.Text -> if (message.role == MessageRole.USER) {
                            if (requiredMetadata != null) {
                                if (message.isSynthetic && part.metadata === requiredMetadata) {
                                    remaining.remove(part.text)
                                }
                            } else {
                                val matchIdx = remaining.indexOfFirst { it in part.text }
                                if (matchIdx >= 0) remaining.removeAt(matchIdx)
                            }
                        }
                        else -> Unit
                    }
                }
                if (remaining.isEmpty()) return true
            }
            return remaining.isEmpty()
        }

        /** Receipts belong to a particular tool part. Provider ids alone may be empty or repeated. */
        internal fun pairResults(
            history: List<UIMessage>,
            events: List<WorkDelivery>,
            envelope: JsonObject,
            metadata: JsonObject = newDeliveryMetadata(),
            onPayload: (String) -> Unit = {},
        ): List<UIMessage> {
            val content = (envelope.getValue("events") as JsonArray).associateBy { it.jsonObject.str("id") }
            val selected = envelope.str("selectedVersion")
            val paired = events.mapNotNull { event ->
                val key = when (event.kind) {
                    WorkKind.RESULT -> event.senderId.takeUnless { selected != null && event.versionId == selected }
                    WorkKind.REPLY -> event.questionId
                    else -> null
                } ?: return@mapNotNull null
                key to event.id
            }.groupBy({ it.first }, { it.second }).toMutableMap()
            val pairedIds = paired.values.flatten().toSet()
            val unpaired = events.filterNot { it.id in pairedIds }
            val result = history.map { message ->
                if (message.role != MessageRole.ASSISTANT || paired.isEmpty()) return@map message
                val parts = message.parts.map { part ->
                    if (part !is UIMessagePart.Tool) return@map part
                    val ids = part.output.flatMap { output -> output.metadata?.str(RECEIPT)?.let(paired::remove).orEmpty() }
                    if (ids.isEmpty()) return@map part
                    val data = JsonObject(envelope + ("events" to JsonArray(ids.map(content::getValue))))
                    part.copy(output = part.output + UIMessagePart.Text(data.toString().also(onPayload), metadata))
                }
                if (parts == message.parts) message else message.copy(parts = parts)
            }
            check(paired.isEmpty()) { "缺少任务的原始调用，已保留来信，未重新发起请求。" }
            if (unpaired.isEmpty()) return result
            val notice = JsonObject(envelope + ("events" to JsonArray(unpaired.map { content.getValue(it.id) })))
            return result + deliveryNotice(notice.toString().also(onPayload), metadata)
        }

        fun communication(
            config: CollaborationConfig,
            role: String,
            child: Boolean,
            mayAssign: Boolean = true,
            overrides: Map<String, ToolOverride> = emptyMap(),
            texts: PromptTexts = PromptTexts.ORIGINAL_EN,
        ): List<Tool> {
            val canDelegate = mayAssign && when (role) {
                "main" -> config.mode != CollaborationMode.TRINE || config.mainAware
                "companion" -> config.mode == CollaborationMode.TRINE || config.companionSubagents
                else -> config.allowRedispatch
            }
            val actions = buildList {
                if (canDelegate) addAll(listOf("wait", "reply", "status"))
                else if (child && config.peerMessaging) addAll(listOf("status", "reply"))
                if (child) {
                    add("ask")
                    add("message")
                    add("wake")
                }
            }
            if (actions.isEmpty()) return emptyList()
            val purpose = overrides[BuiltinToolIds.COORDINATE]?.description?.takeIf { it.isNotBlank() }
                ?: texts.text("tool.coordinate.description")
            return listOf(
                Tool(
                    name = BuiltinToolIds.COORDINATE,
                    // The short AGY guide keeps the first sentence. Keep its actions in sync with the schema.
                    description = "[${actions.joinToString()}] $purpose",
                    parameters = { InputSchema.Obj(buildJsonObject {
                        putJsonObject("action") {
                            put("type", "string")
                            put("enum", JsonArray(actions.map(::JsonPrimitive)))
                        }
                        if (canDelegate) {
                            putJsonObject("tasks") {
                                put("type", "array")
                                put("description", texts.text("tool.coordinate.tasks"))
                                putJsonObject("items") { put("type", "string") }
                            }
                            putJsonObject("any") { put("type", "boolean"); put("description", texts.text("tool.coordinate.any")) }
                        }
                        if ("reply" in actions) putJsonObject("question") {
                            put("type", "string")
                            put("description", "Reply to the question event id. Its sender is inferred. Omit only if one visible question matches.")
                        }
                        putJsonObject("to") { put("type", "string"); put("description", texts.text("tool.coordinate.to")) }
                        putJsonObject("text") {
                            put("type", "string")
                            put("description", "Required for ask, reply, message or wake. To answer use reply, not an ordinary message or wait.")
                        }
                    }, listOf("action")) },
                    execute = { args -> checkNotNull(currentCoroutineContext()[WorkRun]).coordinate(args as JsonObject, null, actions) },
                    executeWithContext = { args, context -> checkNotNull(currentCoroutineContext()[WorkRun]).coordinate(args as JsonObject, context, actions) },
                ),
            )
        }

    }

    private suspend fun coordinate(args: JsonObject, context: ToolExecutionContext?, allowed: List<String>): List<UIMessagePart> {
        check(current()) { "本任务的联络权限已改变。" }
        val action = args.str("action")
        require(action in allowed)
        val tasks = ledger.list(task.conversationId).filter { it.anchor == task.anchor }
        val children = tasks.filter { it.parentId == task.id }
        val peers = if (task.parentId != null && config.peerMessaging && !task.independent)
            tasks.filter { it.id != task.id && it.parentId == task.parentId && !it.independent } else emptyList()
        val to = args.str("to")
        val questionId = args.str("question")
        val pending = ledger.openQuestions(task.id).filter { event ->
            event.stage in setOf(WorkStage.AWAKE, WorkStage.PROCESSED) || events.any { it.id == event.id }
        }
        suspend fun question(event: WorkDelivery) = buildJsonObject {
            visibleQuestions += event.id
            put("id", event.id)
            put("task", event.senderId)
            put("sender", tasks.find { it.id == event.senderId }?.label)
            event.versionId?.let { put("text", ledger.excerpt(it)) }
            putJsonObject("reply") { put("action", "reply"); put("question", event.id) }
        }
        suspend fun rejected(reason: String): List<UIMessagePart> {
            ledger.settleOperation(task, operation(context), WorkStage.FAILED, "CONTACT_NOT_SENT")
            return listOf(UIMessagePart.Text(buildJsonObject {
                put("sent", false)
                put("error", reason)
                put("questions", JsonArray(pending.map { question(it) }))
                args.str("text")?.let { put("draft", it) }
            }.toString()))
        }
        val answer = when (action) {
            "status" -> buildJsonArray {
                for (other in children + peers) add(buildJsonObject {
                    put("id", other.id); put("label", other.label); put("status", other.status.name)
                    other.resultId?.let { put("version", it) }
                    if (other.waitIds.isNotEmpty()) put("waitingFor", JsonArray(other.waitIds.map(::JsonPrimitive)))
                    pending.find { it.senderId == other.id }?.let { put("question", question(it)) }
                })
            }.toString()
            "wait" -> {
                val ids = (args["tasks"] as? JsonArray)?.map { (it as JsonPrimitive).content }
                    ?: children.filter { it.controlParentId == task.id }.map { it.id }
                if (ids.isEmpty() || ids.any { id -> children.none { it.id == id } }) {
                    return rejected("没有找到要等待的下级任务。请用 status 查看当前分工。")
                }
                val unanswered = pending.filter { it.senderId in ids }
                if (unanswered.isNotEmpty() && prompted.addAll(unanswered.map { it.id })) {
                    return rejected("下级正在等你答复。请先用 reply 回答，原等待关系仍保留。")
                }
                if (!ledger.declareWait(task, ids, args["any"] == JsonPrimitive(true), operation(context))) {
                    return rejected("没有尚待交付的指定成果，或任务的依赖关系已改变。")
                }
                waitCommitted()
                if (unanswered.isEmpty()) "已登记依赖。" else "原问题尚待答复。已保留原问，可由用户代答。"
            }
            else -> {
                val kind = when (action) {
                    "ask" -> WorkKind.QUESTION
                    "reply" -> WorkKind.REPLY
                    "wake" -> WorkKind.WAKE
                    else -> WorkKind.MESSAGE
                }
                val text = args.str("text")
                if (text.isNullOrBlank()) return rejected("请在 text 中填写要发送的正文。")
                val original = if (kind == WorkKind.REPLY) {
                    if (questionId != null) {
                        val event = ledger.delivery(questionId)
                        if (event?.kind != WorkKind.QUESTION || event.targetId != task.id) {
                            return rejected("找不到发给本任务的问题。请从待答问题中选择。")
                        }
                        if (to != null && to != event.senderId) return rejected("指定对象不是原提问人。请按问题答复。")
                        event
                    } else {
                        val matches = pending.filter { letter ->
                            (to == null || letter.senderId == to) &&
                                (letter.id in visibleQuestions || events.any { it.id == letter.id })
                        }
                        matches.singleOrNull() ?: return rejected(
                            if (matches.isEmpty()) "没有匹配的待答问题。请查看当前状态。"
                            else "有多个待答问题。请将所选问题的 id 填入 question。"
                        )
                    }
                } else null
                val targetId = original?.senderId ?: to ?: task.parentId
                val recipient = tasks.singleOrNull { it.id == targetId }
                    ?: return rejected("未找到收件人。请核对任务或问题。")
                if (recipient.id != task.parentId && recipient !in children && recipient !in peers ||
                    kind == WorkKind.WAKE && recipient.id != task.parentId
                ) return rejected("当前任务不能联系这个对象。")
                val event = ledger.message(task, recipient, text, operation(context), kind,
                    wake = kind != WorkKind.MESSAGE, questionId = original?.id)
                    ?: return rejected(if (original != null) "原问已答复、已结束等待或收件人已变化。答复未发送。"
                        else "未发送。请核对收件人是否已停止、已有待答问题或彼此正在等候。")
                if (kind == WorkKind.QUESTION) waitCommitted()
                if (event.stage == WorkStage.DISCARDED) {
                    val receipt = buildJsonObject { put(RECEIPT, event.id) }
                    return listOf(UIMessagePart.Text("上级已结束。原问题已保留，等待用户代答。", receipt))
                }
                event.id
            }
        }
        val receipt = if (action == "ask") buildJsonObject { put(RECEIPT, answer) } else null
        return listOf(UIMessagePart.Text(answer, receipt))
    }
}

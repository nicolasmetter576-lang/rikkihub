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
import me.rerere.rikkihub.utils.JsonInstant
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.uuid.Uuid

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

    fun withResults(messages: List<UIMessage>): List<UIMessage> {
        if (interruptedBatch.isNotEmpty()) return restoreApprovalBatch(messages, interruptedBatch)
        val incoming = delivery ?: return messages
        // Persisted notices have the same flag. Only this batch shares this metadata instance.
        val metadata = newDeliveryMetadata()
        val bodies = mutableListOf<String>()
        val projected = if (events.isEmpty()) {
            bodies += incoming
            messages + deliveryNotice(incoming, metadata)
        } else {
            pairResults(messages, events, JsonInstant.parseToJsonElement(incoming).jsonObject, metadata) { bodies += it }
        }
        deliveryBodies.clear()
        deliveryBodies += bodies
        deliveryMetadata = metadata
        inputAfterDelivery = projected
        return projected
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
        check(includesDelivery(assembled, deliveryBodies)) { "当前上下文未包含完整来信，已保留原稿，未发送。" }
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
        preparedAgy = null
        deliveryParts = emptyList()
        deliveryBodies.clear()
        inputAfterDelivery = null
    }

    suspend fun beforeSend(assembled: List<UIMessage>? = null) {
        if (!resuming || received) return checkRequest()
        if (assembled != null) {
            check(includesDelivery(assembled, deliveryBodies)) { "当前上下文未包含完整来信，已保留原稿，未发送。" }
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
        deliveryBodies.clear()
        inputAfterDelivery = null
    }

    /** Legacy non-AgyDelivery acknowledgement kept for direct callers that used [beforeSend]. */
    suspend fun acknowledgeAgy(result: AcpPromptResult, retainedUserText: String? = null) {
        if (!result.hasExplicitStopReason || result.stopReason != "end_turn" || !sent || received) return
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
        if (waiting && !result.parked || result.handoffUncertain) {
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

        private fun deliveryNotice(text: String, metadata: JsonObject) = UIMessage(
            role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text, metadata)), isSynthetic = true,
        )

        internal fun restoreApprovalBatch(history: List<UIMessage>, operations: List<WorkOperation>): List<UIMessage> {
            val last = history.last()
            val byPosition = operations.associateBy { it.operationId.callPosition(it.attempt) }
            var found = false
            val parts = last.parts.mapIndexed { index, part ->
                if (part !is UIMessagePart.Tool || part.isExecuted) return@mapIndexed part
                val original = byPosition["${last.id}:$index:${part.toolCallId}"]
                when {
                    original?.expiredCall == true -> {
                        found = true
                        part.copy(approvalState = ToolApprovalState.Auto, startedAt = null)
                    }
                    original?.error == "APPROVAL_DENIED" -> part.copy(approvalState = ToolApprovalState.Denied(""))
                    original != null -> part.copy(output = closedPendingToolOutput(part, "PREVIOUS_ATTEMPT"))
                    part.approvalState is ToolApprovalState.Approved -> part.copy(approvalState = ToolApprovalState.Auto)
                    else -> part
                }
            }
            check(found) { "原待审操作和已保存的工具批次不一致。已保留进度，未重新执行。" }
            return history.dropLast(1) + last.copy(parts = parts)
        }

        /** The chat shows a dispatch receipt. Only the private history contains the delivered body. */
        internal fun applyApproval(history: List<UIMessage>, approved: UIMessage): List<UIMessage> {
            val last = history.last()
            check(last.id == approved.id && last.parts.size == approved.parts.size) { "待审批消息已变更。" }
            val parts = last.parts.mapIndexed { index, part ->
                if (part !is UIMessagePart.Tool) return@mapIndexed part
                val shown = approved.parts[index]
                check(shown is UIMessagePart.Tool && shown.toolCallId == part.toolCallId &&
                    shown.toolName == part.toolName && shown.input == part.input) { "待审批的工具或参数已变更。" }
                if (part.isExecuted) part else shown
            }
            return history.dropLast(1) + last.copy(parts = parts)
        }

        internal fun includesDelivery(messages: List<UIMessage>, bodies: List<String>): Boolean {
            val remaining = bodies.toMutableSet()
            for (message in messages) {
                for (part in message.parts) {
                    when (part) {
                        is UIMessagePart.Tool -> for (output in part.output) {
                            if (output is UIMessagePart.Text) remaining.remove(output.text)
                        }
                        is UIMessagePart.Text -> if (message.role == MessageRole.USER) {
                            remaining.removeAll { it in part.text }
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

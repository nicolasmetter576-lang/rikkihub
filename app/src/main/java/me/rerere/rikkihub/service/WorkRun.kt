package me.rerere.rikkihub.service

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkihub.data.cli.AgyProfileStore
import me.rerere.rikkihub.data.cli.CliAgent
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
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
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.cli.AcpPromptResult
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
    val process: String = "",
    val permissionEpoch: String? = null,
)

/** Installed for a single claimed attempt. The durable wait and its ACP stop permission are separate. */
internal class WorkRun(
    val ledger: WorkLedger,
    val task: WorkTask,
    val target: WorkTarget,
    val config: CollaborationConfig,
    val events: List<WorkDelivery>,
    val delivery: String?,
    val resuming: Boolean,
    workspaceId: String? = null,
    private val current: suspend () -> Boolean,
) : AbstractCoroutineContextElement(Key) {

    val files = WorkFiles(ledger, task, workspaceId, current)
    @Volatile var waiting = false
        private set
    @Volatile var uncertain = false
        private set
    @Volatile var continuingText = false
    suspend fun mayContinueText(): Boolean = config.autoContinue && !waiting && current()
    var approvalMessage: String? = null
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

    private var coverage = WorkCoverage.FULL
    private var inputAfterDelivery: List<UIMessage>? = null
    private val deliveryBodies = mutableListOf<String>()
    val replyId get() = latest?.id
    private val documents = linkedMapOf<String, File>()
    val documentPaths: List<String> get() = documents.keys.toList()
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

    fun needsDocument(agent: CliAgent): Boolean =
        delivery != null && cliPromptOverCap(agent, "", listOf(resource())) != null

    /** A short manifest never counts as full coverage. Files last only for the receiving prompt. */
    suspend fun project(
        agent: CliAgent,
        profile: File,
        context: String? = null,
        allowRead: Boolean = true,
    ): JsonObject {
        val incoming = JsonInstant.parseToJsonElement(checkNotNull(delivery)).jsonObject
        val payload = if (context.isNullOrBlank()) incoming else JsonObject(incoming + ("context" to JsonPrimitive(context)))
        val direct = resourceBlock(payload.toString())
        if (cliPromptOverCap(agent, "", listOf(direct)) == null) return direct
        check(allowRead) { "正文超出当前输入容量，且此角色无法读取文档。原稿已保存。" }
        check(current()) { "授权或上下文已变更，未开放文档。" }
        suspend fun reference(versionId: String): JsonObject {
            val version = checkNotNull(ledger.version(versionId))
            val name = "result-${Uuid.random()}.txt"
            val path = "${AgyProfileStore.GUEST_DIR}/$name"
            val target = File(profile, name)
            withContext(Dispatchers.IO) {
                Files.newOutputStream(target.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW).use { out ->
                    documents[path] = target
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
        val compact = payload.toMutableMap()
        val notices = (payload["events"] as? JsonArray).orEmpty().map { item ->
            val event = item.jsonObject
            val version = event.str("version")
            val notice = event.toMutableMap()
            if (version != null) {
                notice.remove("text")
                notice["document"] = reference(version)
            }
            (event["files"] as? JsonArray)?.let { files ->
                notice["files"] = JsonArray(files.map { reference(checkNotNull(it.jsonObject.str("version"))) })
            }
            JsonObject(notice)
        }
        compact["events"] = JsonArray(notices)
        target.version?.let { compact["document"] = reference(it) }
        task.draftId?.let { compact["progress"] = reference(it) }
        if (cliPromptOverCap(agent, "", listOf(resourceBlock(JsonObject(compact).toString()))) != null) {
            compact["goal"] = reference(task.inputId)
        }
        coverage = WorkCoverage.REFERENCE
        return resourceBlock(JsonObject(compact).toString())
    }

    fun releaseDocuments() {
        documents.values.forEach { it.delete() }
        documents.clear()
    }

    fun withResults(messages: List<UIMessage>): List<UIMessage> {
        val incoming = delivery ?: return messages
        val projected = if (events.isEmpty()) {
            deliveryBodies += incoming
            messages + UIMessage.user(incoming).copy(isSynthetic = true)
        } else {
            pairResults(messages, events, JsonInstant.parseToJsonElement(incoming).jsonObject) { deliveryBodies += it }
        }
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

    suspend fun checkpoint(text: String) {
        if (text.isNotEmpty()) ledger.checkpoint(task, text)
    }

    suspend fun beforeSend(assembled: List<UIMessage>? = null) {
        if (!resuming || received) return
        if (assembled != null) {
            check(includesDelivery(assembled, deliveryBodies)) { "当前上下文未包含完整来信，已保留原稿，未发送。" }
        }
        if (sent) return
        check(current()) { "目标分支、上下文或授权已经改变，未发送成果。" }
        when (ledger.markSent(task, coverage)) {
            WorkLedger.SendDecision.SENT -> Unit
            WorkLedger.SendDecision.REQUEUED -> throw kotlinx.coroutines.CancellationException("交付前有新来信，已重新排队。")
            WorkLedger.SendDecision.REJECTED -> error("任务已变更，交付未开始。")
        }
        sent = true
    }

    suspend fun acknowledged() {
        if (!sent || received) return
        check(ledger.received(task) && ledger.awakened(task)) { "无法核实收件状态。" }
        received = true
        deliveryBodies.clear()
        inputAfterDelivery?.let { history ->
            check(ledger.storeHistory(task, JsonInstant.encodeToString(history)))
            inputAfterDelivery = null
        }
    }

    fun checkAgy(result: AcpPromptResult) {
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

    suspend fun pauseAtBoundary(): Boolean {
        if (!waiting && ledger.get(task.id)?.pauseRequested == true) waiting = true
        return waiting
    }

    private suspend fun waitCommitted() {
        waiting = true
        currentCoroutineContext()[AcpLocalBridge.McpCall]?.handoff?.waitCommitted()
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
        val child = ledger.enqueue(
            WorkLedger.Spec(
                conversationId = task.conversationId, anchor = task.anchor, role = role, label = label,
                input = args.toString(), backend = backend, contextKey = task.contextKey,
                payload = JsonInstant.encodeToString(target.copy(tool = tool, identity = identity, version = null, workerModel = model, inboxId = null, parentAttempt = task.attempt)),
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

    private val nativeCalls = java.util.concurrent.ConcurrentHashMap<String, String>()

    suspend fun beginNative(id: String, name: String, args: JsonObject): Boolean {
        val operation = "native:${task.attempt}:$id"
        if (!ledger.beginOperation(task, operation, name, CliPrompts.hash(args.toString()), task.role)) return false
        nativeCalls[id] = operation
        return true
    }

    suspend fun endNative(id: String, stage: WorkStage) {
        val operation = nativeCalls.remove(id) ?: return
        check(ledger.settleOperation(task, operation, stage)) { "未能核对本次操作的回执。" }
    }

    suspend fun <T> operation(id: String, name: String, args: JsonObject, block: suspend () -> T): T {
        check(ledger.beginOperation(task, id, name, CliPrompts.hash(args.toString()), task.role)) {
            "该操作已受理或已失效，请先核实原操作。"
        }
        return try {
            block().also { ledger.settleOperation(task, id, WorkStage.PROCESSED) }
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                ledger.settleOperation(task, id, WorkStage.UNKNOWN, failure.javaClass.simpleName)
            }
            throw failure
        }
    }

    fun communicationTools(settings: Settings, assistant: Assistant) = communication(
        if (task.independent) config.copy(peerMessaging = false) else config,
        task.role, task.parentId != null, overrides = settings.toolOverrides, texts = settings.promptTexts(assistant),
    )

    companion object Key : CoroutineContext.Key<WorkRun> {
        internal const val RECEIPT = "rikkihub.work.receipt"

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
            onPayload: (String) -> Unit = {},
        ): List<UIMessage> {
            val content = (envelope.getValue("events") as JsonArray).associateBy { it.jsonObject.str("id") }
            val paired = events.mapNotNull { event ->
                val key = when (event.kind) {
                    WorkKind.RESULT -> event.senderId
                    WorkKind.REPLY -> event.questionId
                    else -> null
                } ?: return@mapNotNull null
                key to event.id
            }.toMap().toMutableMap()
            val unpaired = events.filterNot { it.id in paired.values }
            val result = history.map { message ->
                if (message.role != MessageRole.ASSISTANT || paired.isEmpty()) return@map message
                val parts = message.parts.map { part ->
                    if (part !is UIMessagePart.Tool) return@map part
                    val ids = part.output.mapNotNull { it.metadata?.str(RECEIPT) }.mapNotNull(paired::remove)
                    if (ids.isEmpty()) return@map part
                    val data = JsonObject(envelope + ("events" to JsonArray(ids.map(content::getValue))))
                    part.copy(output = part.output + UIMessagePart.Text(data.toString().also(onPayload)))
                }
                if (parts == message.parts) message else message.copy(parts = parts)
            }
            check(paired.isEmpty()) { "缺少任务的原始调用，已保留来信，未重新发起请求。" }
            if (unpaired.isEmpty()) return result
            val notice = JsonObject(envelope + ("events" to JsonArray(unpaired.map { content.getValue(it.id) })))
            return result + UIMessage.user(notice.toString().also(onPayload)).copy(isSynthetic = true)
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
                    if (config.activeWake) add("wake")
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
                        if ("reply" in actions) putJsonObject("question") { put("type", "string") }
                        putJsonObject("to") { put("type", "string"); put("description", texts.text("tool.coordinate.to")) }
                        putJsonObject("text") { put("type", "string") }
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
        val answer = when (action) {
            "status" -> buildJsonArray {
                for (other in children + peers) add(buildJsonObject {
                    put("id", other.id); put("label", other.label); put("status", other.status.name)
                    other.resultId?.let { put("version", it) }
                })
            }.toString()
            "wait" -> {
                val ids = (args["tasks"] as? JsonArray)?.map { (it as JsonPrimitive).content }
                    ?: children.filter { it.controlParentId == task.id }.map { it.id }
                require(ids.isNotEmpty() && ids.all { id -> children.any { it.id == id } })
                check(ledger.declareWait(task, ids, args["any"] == JsonPrimitive(true))) { "没有尚待交付的指定成果，或任务的依赖关系已改变。" }
                waitCommitted()
                "已登记依赖。"
            }
            else -> {
                val kind = when (action) {
                    "ask" -> WorkKind.QUESTION
                    "reply" -> WorkKind.REPLY
                    "wake" -> WorkKind.WAKE
                    else -> WorkKind.MESSAGE
                }
                val targetId = args.str("to") ?: task.parentId
                val recipient = tasks.single { it.id == targetId }
                check(recipient.id == task.parentId || recipient in children || recipient in peers)
                check(kind != WorkKind.WAKE || recipient.id == task.parentId)
                val text = args.str("text")
                require(!text.isNullOrBlank())
                val event = ledger.message(task, recipient, text, operation(context), kind,
                    wake = kind != WorkKind.MESSAGE, questionId = args.str("question"))
                checkNotNull(event) { "无法投递。请核对任务状态、答复对象和等待关系。" }
                if (kind == WorkKind.QUESTION) waitCommitted()
                event.id
            }
        }
        val receipt = if (action == "ask") buildJsonObject { put(RECEIPT, answer) } else null
        return listOf(UIMessagePart.Text(answer, receipt))
    }
}

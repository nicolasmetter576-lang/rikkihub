package me.rerere.rikkihub.data.creator

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolExecutionContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.ai.tools.toolHistory
import me.rerere.rikkihub.service.WorkCoordinator
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition.ToolIds
import me.rerere.rikkihub.data.creator.runtime.CreatorCallSource
import me.rerere.rikkihub.data.creator.runtime.CreatorSkillEngine
import me.rerere.rikkihub.data.creator.runtime.CreatorToolSurface
import me.rerere.rikkihub.data.creator.session.CreatorCanonicalizer
import me.rerere.rikkihub.data.creator.session.CreatorObjectKind
import me.rerere.rikkihub.data.creator.session.CreatorOperation
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.files.SkillManager
import me.rerere.rikkihub.data.management.adapters.skills.SkillStoreOp
import me.rerere.rikkihub.data.management.common.ManagementDomain
import me.rerere.rikkihub.data.management.persistence.AtomicFileIO
import me.rerere.rikkihub.data.management.ports.ConversationCommandOp
import me.rerere.rikkihub.data.management.ports.ConversationRefStripOp
import me.rerere.rikkihub.data.management.ports.SettingsTransactionOp
import me.rerere.rikkihub.data.management.ports.StoreOperationCodec
import me.rerere.rikkihub.data.management.proposal.Proposal
import me.rerere.rikkihub.data.management.proposal.ProposalStatus
import me.rerere.rikkihub.data.management.proposal.Provenance
import me.rerere.rikkihub.data.management.recovery.AesGcmPayloadCipher
import me.rerere.rikkihub.data.management.runtime.ManagementRuntime
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.repository.CharacterRepository
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.utils.JsonInstant
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

class CreatorSkillService(
    private val context: Context,
    private val scope: AppScope,
    private val settings: SettingsStore,
    private val conversations: ConversationRepository,
    private val surface: CreatorToolSurface,
    private val characters: CharacterRepository,
    chat: Lazy<ChatService>,
    management: Lazy<ManagementRuntime>,
) {
    @Serializable
    private data class Step(
        val proposalId: String,
        val settings: SettingsUndo? = null,
        val conversations: List<ConversationUndo> = emptyList(),
        val skill: SkillUndo? = null,
        val asset: AssetUndo? = null,
        val applied: Boolean = false,
        val undone: Boolean = false,
    )

    @Serializable
    private data class Record(
        val chatId: Uuid,
        val assistantId: Uuid,
        val question: String,
        val reply: String,
        val key: String,
        val change: CreatorChange,
        val operations: Map<Int, CreatorOperation> = emptyMap(),
        val operationKeys: Map<Int, String> = emptyMap(),
        val steps: List<Step> = emptyList(),
        val created: Map<String, String> = emptyMap(),
        val deferred: Boolean = false,
        val waitingFor: Uuid? = null,
        val version: Long = 0,
        val createdAt: Long = System.currentTimeMillis(),
        val probe: String? = null,
        val undoTarget: String? = null,
    ) {
        fun state(status: String, reason: String = "") = copy(change = change.copy(
            status = status, reason = reason, waiting = status == "running" && (deferred || waitingFor != null),
        ))
    }

    private val runtime by management
    private val chatService by chat
    private val root = File(context.noBackupFilesDir, "configuration-results")
    private val cipher = AesGcmPayloadCipher.android("rikkihub.configuration.v1")
    private val io = AtomicFileIO()
    private val writes = Mutex()
    private data class Permission(val record: Record, val answer: CompletableDeferred<Boolean>)
    private val permissions = ConcurrentHashMap<String, Permission>()
    private val deferred = ConcurrentHashMap.newKeySet<Uuid>()
    private val waiting = ConcurrentHashMap<String, Job>()
    private val mutableRevision = MutableStateFlow(0L)
    val revision = mutableRevision.asStateFlow()
    private val chinese get() = context.resources.configuration.locales[0].language == "zh"
    private fun tr(zh: String, en: String) = if (chinese) zh else en

    fun hasDeferred(id: Uuid): Boolean = id in deferred

    private fun file(id: Uuid, action: String) = File(root, "$id/$action.cfg")
    private fun folder(record: Record, proposal: String) = File(root, "${record.chatId}/${record.change.id}/$proposal")

    private suspend fun store(record: Record): Record {
        val next = record.copy(version = record.version + 1)
        val data = cipher.encrypt(JsonInstant.encodeToString(next).encodeToByteArray())
        io.writeAtomicText(file(next.chatId, next.change.id), Base64.encode(data))
        mutableRevision.update { it + 1 }
        return next
    }

    private suspend fun read(file: File): Record {
        val bytes = cipher.decrypt(Base64.decode(file.readText()))
        return JsonInstant.decodeFromString<Record>(bytes.decodeToString()).also {
            check(file == this.file(it.chatId, it.change.id))
        }
    }

    private suspend fun records(id: Uuid): List<Record> =
        File(root, id.toString()).listFiles { f -> f.extension == "cfg" }.orEmpty()
            .mapNotNull { entry ->
                try {
                    read(entry)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("Configuration", "Unable to load a change: ${e.javaClass.simpleName}")
                    null
                }
            }.sortedBy { it.createdAt }

    private fun List<Record>.result(): CreatorResult {
        val first = first()
        return CreatorResult(first.chatId.toString(), first.reply, sumOf { it.version }, map { it.change })
    }

    suspend fun results(conversationId: Uuid): List<CreatorResult> = withContext(Dispatchers.IO) {
        val changes = records(conversationId).filter { it.operations.isNotEmpty() }
        val questions = permissions.values.map { it.record }.filter { it.chatId == conversationId }
        (changes + questions).groupBy { it.reply }.values.map { it.result() }
    }

    private suspend fun askInChat(source: Source, name: String, args: JsonObject): Boolean = coroutineScope {
        val reading = name == ToolIds.READ_OBJECT
        val title = if (reading) tr("读取聊天原文", "Read conversation") else tr("试发消息", "Test message")
        val reason = if (reading) {
            val id = Uuid.parse(args.getValue("id").jsonPrimitive.content)
            val conversation = conversations.managedRow(id)?.title.orEmpty()
            val count = args.getValue("lastMessages").jsonPrimitive.int
            tr("读取「$conversation」当前分支最后 $count 条消息？", "Read the last $count selected messages from $conversation?")
        } else {
            val id = args.getValue("providerId").jsonPrimitive.content
            val provider = settings.settingsSnapshot().providers.firstOrNull { it.id.toString() == id }
            val model = args["model"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val targetModel = if (model.isEmpty()) provider?.models?.firstOrNull { it.type == me.rerere.ai.provider.ModelType.CHAT }?.modelId
                else provider?.models?.find { it.id.toString() == model }?.modelId ?: model
            val target = listOfNotNull(provider?.name, targetModel).joinToString(" · ")
            val message = args["message"]?.jsonPrimitive?.contentOrNull.orEmpty().ifEmpty { "hello" }
            tr("向 $target 试发一次，可能计费。", "Send one test to $target? Charges may apply.") + "\n" + message
        }
        val initial = source.record(name, title)
        val record = initial.copy(change = initial.change.copy(
            status = "permission", permissionTool = name, reason = reason))
        val pending = Permission(record, CompletableDeferred())
        permissions[record.change.id] = pending
        mutableRevision.update { it + 1 }
        val watcher = launch {
            settings.settingsFlow.first { state ->
                !state.init && state.getAssistantById(source.assistant)?.enabledSkills?.contains(SkillManager.CONFIGURATION) != true
            }
            pending.answer.complete(false)
        }
        try {
            val work = currentCoroutineContext()[WorkRun]
            val slot = work?.slot ?: currentCoroutineContext()[WorkCoordinator.Slot]
            val allowed = if (slot == null) pending.answer.await() else slot.awaitDecision { pending.answer.await() }
            allowed && work?.approvalCurrent() != false
        } finally {
            watcher.cancel()
            permissions.remove(record.change.id)
            mutableRevision.update { it + 1 }
        }
    }

    private suspend fun Record.activeReply(): Boolean {
        val owner = conversations.managedTree(chatId) ?: return false
        if (owner.deletedAt != null || owner.assistantId != assistantId) return false
        val messages = owner.currentMessages
        val index = messages.indexOfFirst { it.id.toString() == reply && it.role == MessageRole.ASSISTANT }
        return index >= 0 && messages.take(index).lastOrNull { it.role == MessageRole.USER && !it.isContextCheckpoint }
            ?.id?.toString() == question
    }

    internal suspend fun recover() = withContext(Dispatchers.IO) {
        for (directory in root.listFiles().orEmpty()) {
            val id = Uuid.parseOrNull(directory.name) ?: continue
            writes.withLock {
                for (record in records(id)) {
                    if (record.operations.isEmpty() || record.change.status !in setOf("running", "unknown")) continue
                    if (hasDeferred(id) || waiting.containsKey(record.change.id)) continue
                    if (record.waitingFor != null || record.deferred) {
                        if (record.activeReply()) {
                            execute(store(record.copy(deferred = false, waitingFor = null).state("running")), inTurn = false)
                            continue
                        }
                    }
                    val resolved = reconcile(record.copy(deferred = false, waitingFor = null), interrupted = true)
                    if (resolved.change.status == "failed") rollback(resolved)
                }
            }
        }
    }

    // The question may be regenerated after its original answer was deleted. Keep just the execution fact.
    internal suspend fun expireReplies(id: Uuid, candidates: Set<Uuid>) = withContext(Dispatchers.IO) {
        if (!File(root, id.toString()).isDirectory) return@withContext
        writes.withLock {
            val gone = candidates.filterNot { conversations.hasOriginalMessage(id, it) }.mapTo(hashSetOf()) { it.toString() }
            for (record in records(id)) {
                if (record.reply !in gone || record.change.status in setOf("unknown", "running")) continue
                store(record.copy(operations = emptyMap(), steps = emptyList(), change = record.change.copy(diff = emptyList())))
                val folder = File(root, "$id/${record.change.id}")
                if (folder.exists()) me.rerere.workspace.WorkspaceSafeDelete.deleteTreeNoFollow(folder)
            }
        }
    }

    private suspend fun requireEnabled(id: Uuid) {
        val current = settings.settingsSnapshot().getAssistantById(id)
        check(current != null && SkillManager.CONFIGURATION in current.enabledSkills) {
            val name = current?.name?.takeIf(String::isNotBlank) ?: tr("当前助手", "This assistant")
            tr("$name 未开启「配置 RikkiHub」。可在扩展的 Skills 中开启。", "$name has Configure RikkiHub turned off. Enable it in Skills.")
        }
    }

    internal fun tools(conversation: Conversation, assistant: Assistant, end: Int?, cli: Boolean): List<Tool> {
        val messages = conversation.messageNodes
        val question = (end ?: messages.lastIndex).downTo(0).firstNotNullOfOrNull { index ->
            messages.getOrNull(index)?.currentMessage?.takeIf { it.role == MessageRole.USER && !it.isContextCheckpoint }
        }
        val chat = conversation.id
        fun ask(name: String, args: JsonObject): Boolean {
            if (args["explicitRequest"]?.jsonPrimitive?.booleanOrNull == true) return false
            return when (name) {
                ToolIds.READ_OBJECT -> args["kind"]?.jsonPrimitive?.contentOrNull?.let(CreatorObjectKind::parse) == CreatorObjectKind.CONVERSATION &&
                    args["id"]?.jsonPrimitive?.contentOrNull !in setOf(chat.toString(), "current") &&
                    (args["lastMessages"]?.jsonPrimitive?.intOrNull ?: 0) > 0
                ToolIds.TEST_PROVIDER -> "providerId" in args && args["listModels"]?.jsonPrimitive?.booleanOrNull != true
                else -> false
            }
        }
        return surface.tools(chat).map { tool ->
            val name = tool.name
            suspend fun run(input: JsonElement, execution: ToolExecutionContext?): List<UIMessagePart> {
                val args = input.jsonObject
                requireEnabled(assistant.id)
                if (cli && ask(name, args)) {
                    val ctx = checkNotNull(execution)
                    ctx.persistCheckpoint { it }
                    val source = Source(chat, assistant.id, checkNotNull(question).id.toString(), checkNotNull(ctx.messageId))
                    if (!askInChat(source, name, args)) return text(CreatorToolSurface.unavailableJson(
                        "DENIED", "The user declined this action. Continue with the supplied information."))
                    requireEnabled(assistant.id)
                }
                val kind = (args["kind"] as? JsonPrimitive)?.contentOrNull?.let(CreatorObjectKind::parse)
                val result = when (name) {
                    ToolIds.LIST_OBJECTS -> CreatorSkillEngine.listObjects(surface, requireNotNull(kind), args)
                    ToolIds.DESCRIBE -> CreatorSkillEngine.describe(requireNotNull(kind), args["command"]?.jsonPrimitive?.contentOrNull)
                    ToolIds.READ_OBJECT -> {
                        val target = if (args["id"]?.jsonPrimitive?.contentOrNull == "current") JsonObject(args +
                            ("id" to JsonPrimitive(if (kind == CreatorObjectKind.CONVERSATION) chat.toString() else assistant.id.toString())))
                        else args
                        val response = CreatorSkillEngine.readObject(surface, requireNotNull(kind), target)
                        if (kind == CreatorObjectKind.CONVERSATION && (args["lastMessages"]?.jsonPrimitive?.intOrNull ?: 0) > 0)
                            selectedMessages(response) else response
                    }
                    ToolIds.CLI_CONTEXT -> return surface.execute(name, CreatorCallSource(chat, "config:context", Uuid.random().toString()), args)
                    ToolIds.GET_CHANGE_STATUS -> withContext(Dispatchers.IO) {
                        val id = args["proposalId"]?.jsonPrimitive?.contentOrNull
                        val visible = conversation.toolHistory().mapTo(hashSetOf()) { it.id.toString() }
                        output(records(chat).asReversed().filter {
                            it.operations.isNotEmpty() && (id == null || it.change.id == id) &&
                                (it.reply in visible || it.reply == execution?.messageId)
                        })
                    }
                    else -> {
                        val request = checkNotNull(question) { "No active user request" }
                        val ctx = checkNotNull(execution) { "No active reply" }
                        val reply = checkNotNull(ctx.messageId) { "Missing reply ID" }
                        ctx.persistCheckpoint { it }
                        val source = Source(chat, assistant.id, request.id.toString(), reply)
                        withContext(Dispatchers.IO) {
                            when (name) {
                                ToolIds.TEST_PROVIDER -> probe(source, args)
                                ToolIds.PROPOSE_UNDO -> undoRequest(source, args["proposalId"]?.jsonPrimitive?.contentOrNull)
                                ToolIds.PREVIEW_CHANGE -> apply(source, args)
                                else -> error("Unknown configuration tool")
                            }
                        }
                    }
                }
                return text(result)
            }
            tool.copy(
                needsApproval = { input -> ask(name, input.jsonObject) },
                execute = { run(it, null) },
                executeWithContext = { args, ctx -> run(args, ctx) },
            )
        }
    }

    private suspend fun selectedMessages(response: String): String {
        val result = JsonInstant.parseToJsonElement(response).jsonObject
        val details = result["readOnly"] as? JsonObject ?: return response
        val nodes = details["nodes"] as? JsonArray ?: return response
        val chat = Uuid.parse(result.getValue("id").jsonPrimitive.content)
        val visible = conversations.getConversationById(chat, seedBaseline = false)?.toolHistory().orEmpty()
            .associateBy { it.id.toString() }
        val selected = nodes.mapNotNull { entry ->
            val node = entry.jsonObject
            val candidate = node["selected"] as? JsonObject ?: return@mapNotNull null
            val message = visible[candidate["messageId"]?.jsonPrimitive?.contentOrNull] ?: return@mapNotNull null
            val text = message.parts.filterIsInstance<UIMessagePart.Text>().takeIf { it.isNotEmpty() }
                ?.joinToString("\n") { it.text }?.let(CreatorSkillEngine::redactCredentials)
            JsonObject(node + ("selected" to JsonObject(candidate + ("text" to JsonPrimitive(text)))))
        }
        return JsonObject(result + ("readOnly" to JsonObject(details + ("nodes" to JsonArray(selected))))).toString()
    }

    private data class Source(val chat: Uuid, val assistant: Uuid, val question: String, val reply: String) {
        fun record(key: String, title: String, operations: Map<Int, CreatorOperation> = emptyMap()) =
            Record(chat, assistant, question, reply, key, CreatorChange(Uuid.random().toString(), title, "running"), operations)
    }

    private fun text(content: String) = listOf(UIMessagePart.Text(content))

    private fun output(records: List<Record>): String = buildJsonObject {
        put("status", records.map { it.change.status }.distinct().singleOrNull() ?: if (records.isEmpty()) "empty" else "partial")
        put("items", JsonArray(records.map { record ->
            buildJsonObject {
                put("proposalId", record.change.id)
                put("status", record.change.status)
                put("title", record.change.title)
                if (record.change.reason.isNotBlank()) put("reason", record.change.reason)
                if (record.created.isNotEmpty() && record.change.status in setOf("applied", "kept", "confirm_delete")) put("createdIds", JsonInstant.encodeToJsonElement(record.created))
            }
        }))
    }.toString()

    private suspend fun probe(source: Source, args: JsonObject): String {
        val tester = checkNotNull(surface.providerTester)
        val request = JsonObject(args - "explicitRequest")
        if (request["listModels"]?.jsonPrimitive?.booleanOrNull == true) return tester.test(request)
        val uncertain = tr("未收到回信，可能已计费。请勿自动重发。", "No reply. The provider may have billed this message. Do not resend automatically.")
        var existing: Record? = null
        var started: Record? = null
        val answer = tester.test(request) { provider, model, message ->
            // Use the resolved destination: an omitted model, its ID and its wire name may all be the same test.
            val key = "probe:" + CreatorCanonicalizer.canonicalDigest(buildJsonArray {
                add(provider.id.toString())
                add(model?.modelId)
                add(message)
            })
            writes.withLock {
                existing = records(source.chat).find { it.question == source.question && it.key == key }
                if (existing != null) return@withLock false
                requireEnabled(source.assistant)
                started = store(source.record(key, tr("试发消息", "Test message")).state("unknown", uncertain))
                true
            }
        }
        existing?.let { return it.probe ?: CreatorToolSurface.unavailableJson("UNKNOWN", uncertain) }
        val raw = JsonInstant.parseToJsonElement(answer).jsonObject
        val safe = JsonObject(raw.filterKeys { it in setOf("ok", "latencyMs", "model", "error", "note", "reason") }).toString()
        started?.let { saved ->
            withContext(NonCancellable) { writes.withLock { store(saved.copy(probe = safe)) } }
        }
        return safe
    }

    private suspend fun apply(source: Source, args: JsonObject): String {
        val raw = args.getValue("operations").jsonArray
        require(raw.isNotEmpty()) { "No changes requested" }
        val ops = raw.map { operation ->
            val op = try {
                JsonInstant.decodeFromJsonElement<CreatorOperation>(operation)
            } catch (_: IllegalArgumentException) {
                val supplied = operation as? JsonObject
                CreatorOperation(
                    kind = (supplied?.get("kind") as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    targetId = (supplied?.get("targetId") as? JsonPrimitive)?.contentOrNull,
                    command = "",
                    params = supplied?.get("params") as? JsonObject ?: JsonObject(emptyMap()),
                )
            }
            val target = when (CreatorObjectKind.parse(op.kind)) {
                CreatorObjectKind.CONVERSATION -> source.chat.toString()
                CreatorObjectKind.ASSISTANT -> source.assistant.toString()
                else -> null
            }
            val params = if ((op.params["assistantId"] as? JsonPrimitive)?.contentOrNull == "current")
                JsonObject(op.params + ("assistantId" to JsonPrimitive(source.assistant.toString()))) else op.params
            op.copy(targetId = if (op.targetId == "current" && target != null) target else op.targetId, params = params)
        }
        val groups = surface.bridge.groups(ops, settings.settingsSnapshot())
        val keys = surface.bridge.operationKeys(ops)
        val items = mutableMapOf<String, Record>()
        for (group in groups) {
            currentCoroutineContext().ensureActive()
            writes.withLock {
                val previous = records(source.chat).filter { it.question == source.question }
                val aliases = mutableMapOf<String, String>()
                val pending = linkedMapOf<Int, CreatorOperation>()
                val groupKeys = group.keys.mapTo(hashSetOf(), keys::get)
                val corrected = previous.filter { prior ->
                    prior.change.status == "failed" && prior.operationKeys.values.any { it in groupKeys } &&
                        prior.operationKeys.values.toSet() != groupKeys
                }
                for ((index, op) in group) {
                    val prior = previous.lastOrNull { keys[index] in it.operationKeys.values && it !in corrected }
                    if (prior == null) {
                        pending[index] = op
                        continue
                    }
                    val known = items.getOrPut(prior.change.id) { reconcile(prior) }
                    if (known.change.status !in setOf("applied", "kept", "confirm_delete")) return@withLock
                    val old = prior.operationKeys.entries.first { it.value == keys[index] }.key
                    for ((label, value) in known.created) {
                        if (label == "$" + old || label.startsWith("$" + old + "[")) {
                            aliases["$" + index + label.removePrefix("$" + old)] = value
                        }
                    }
                }
                if (pending.isNotEmpty()) {
                    requireEnabled(source.assistant)
                    val plan = pending.mapValues { surface.bridge.resolveIds(it.value, aliases) }
                    val change = source.record("change", tr("配置 RikkiHub", "Configure RikkiHub"), plan)
                        .copy(operationKeys = pending.keys.associateWith(keys::get))
                    val result = execute(store(change), inTurn = true)
                    items[result.change.id] = result
                    if (result.change.status == "applied") {
                        for (old in corrected) store(old.copy(operations = emptyMap(), operationKeys = emptyMap()))
                    }
                }
            }
        }
        return output(items.values.toList())
    }

    private suspend fun capture(record: Record, proposal: Proposal): Step {
        val folder = folder(record, proposal.proposalId).also { it.mkdirs() }
        val ops = proposal.steps.map { StoreOperationCodec.decode(it.opJson) }
        val before = runtime.settingsPort.settingsSnapshot()
        val step = Step(proposal.proposalId)
        return when (proposal.commandDomain) {
            ManagementDomain.CHARACTER, ManagementDomain.BOARD_ASSET, ManagementDomain.SUBAGENT_PRESET ->
                step.copy(asset = AssetUndo.capture(context, runtime, characters, proposal, folder))
            ManagementDomain.USER_SKILL ->
                step.copy(skill = SkillUndo.capture(context, proposal, folder, before))
            ManagementDomain.CONVERSATION -> step.copy(conversations = listOf(
                ConversationUndo.capture(context, conversations, ops.single() as ConversationCommandOp, folder),
            ))
            ManagementDomain.ASSISTANT, ManagementDomain.QUICK_MESSAGE, ManagementDomain.MODE_INJECTION,
            ManagementDomain.MODEL_AND_PROMPT_DEFAULTS, ManagementDomain.WORLD_BOOK, ManagementDomain.DICE ->
                step.copy(
                    settings = SettingsUndo.capture(ops.filterIsInstance<SettingsTransactionOp>().single()),
                    conversations = ops.filterIsInstance<ConversationRefStripOp>().flatMap {
                        ConversationUndo.captureReferences(conversations, it)
                    },
                )
        }
    }

    private fun createdIds(proposal: Proposal, indexes: Set<Int>): Map<String, String> {
        val ids = proposal.hostAssignedIds.mapKeys { (key, _) ->
            val label = key.removePrefix("$")
            if (label.firstOrNull()?.isDigit() == true) "$" + label
            else indexes.singleOrNull()?.let { index -> "$" + index + label.dropWhile { it != '[' } } ?: key
        }
        if (ids.isNotEmpty() || proposal.commandDomain != ManagementDomain.USER_SKILL) return ids
        val publish = StoreOperationCodec.decode(proposal.steps.first().opJson) as? SkillStoreOp.PublishTree ?: return ids
        val name = me.rerere.rikkihub.data.files.SkillFrontmatterParser.parse(publish.files.getValue("SKILL.md"))["name"]
            ?: return ids
        return mapOf("$" + indexes.first() to SkillManager.userKey(name))
    }

    private fun title(proposal: Proposal, kind: String, group: Map<Int, CreatorOperation>): String {
        val first = group.values.first()
        val fields = first.params["fields"] as? JsonObject ?: first.params
        val name = listOf("title", "name", "displayName", "toName").firstNotNullOfOrNull {
            (fields[it] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
        } ?: proposal.diffSummary.firstOrNull { it.path.endsWith(".title") || it.path.endsWith(".name") }
            ?.after?.trim('"')
        val verb = when {
            group.values.any { it.command.equals("Bind", true) } && proposal.hostAssignedIds.isNotEmpty() ->
                tr("新建并启用", "Create and enable ")
            first.command.startsWith("create", true) -> tr("新建", "Create ")
            first.command.startsWith("delete", true) || first.command == "SoftDelete" -> tr("删除", "Delete ")
            first.command.equals("Bind", true) -> tr("启用", "Enable ")
            else -> tr("修改", "Update ")
        }
        val label = name?.takeUnless(CreatorSkillEngine::containsCredential)?.let { "「$it」" }.orEmpty()
        return "$verb$kind$label"
    }

    private fun waitingReason(reason: String) = when (reason) {
        "PENDING_APPROVAL", "CLI_OPTIONS" -> tr("等待目标聊天的选择，随后自动处理", "Waiting for a decision in the target chat")
        "QUEUED_MESSAGES" -> tr("目标聊天有排队消息，随后自动处理", "Waiting for the queued messages in the target chat")
        else -> tr("目标聊天正在处理消息，结束后自动办理", "Will apply when the target chat finishes")
    }

    private suspend fun schedule(record: Record, target: Uuid, reason: String): Record {
        val saved = store(record.copy(deferred = false, waitingFor = target).state("running", waitingReason(reason)))
        val id = saved.change.id
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val self = currentCoroutineContext()[Job]!!
            var current = saved
            try {
                chatService.awaitConfigurationSlot(target) { state ->
                    val hint = waitingReason(state)
                    if (hint != current.change.reason) writes.withLock {
                        if (waiting[id] === self) current = store(current.state("running", hint))
                    }
                }
                writes.withLock {
                    if (!waiting.remove(id, self) || !file(saved.chatId, id).isFile) return@withLock
                    val next = current.copy(waitingFor = null)
                    if (!next.activeReply()) {
                        rollback(store(next.state("failed", tr("原回复已移除", "Original reply removed"))))
                    } else {
                        execute(store(next.state("running")), inTurn = false)
                    }
                }
            } finally {
                waiting.remove(id, self)
            }
        }
        waiting.put(id, job)?.cancel()
        job.start()
        return saved
    }

    private suspend fun stop(record: Record): Record {
        waiting.remove(record.change.id)?.cancel()
        val stopped = record.copy(deferred = false, waitingFor = null)
        return rollback(store(stopped.state("failed", tr("已停止", "Stopped"))))
    }

    private suspend fun execute(start: Record, inTurn: Boolean): Record {
        var record = start
        val groups = surface.bridge.executionSteps(record.operations)
        suspend fun defer(): Record {
            val saved = store(record.copy(deferred = true).state("running",
                tr("回复保存后自动处理", "Will apply after saving this reply")))
            deferred.add(record.chatId)
            return saved
        }
        try {
            for (op in record.operations.values) {
                if (CreatorObjectKind.parse(op.kind) != CreatorObjectKind.CONVERSATION) continue
                val target = op.targetId?.let(Uuid::parseOrNull) ?: continue
                if (inTurn && target == record.chatId) return defer()
                val reason = chatService.managementBusyReason(target)
                if (reason != null && reason != "PARTIALLY_LOADED") return schedule(record, target, reason)
            }
            for ((index, group) in groups.withIndex()) {
                if (index < record.steps.size && record.steps[index].applied) continue
                currentCoroutineContext().ensureActive()
                requireEnabled(record.assistantId)
                val resolved = group.mapValues { surface.bridge.resolveIds(it.value, record.created) }
                val source = Provenance(record.chatId.toString(), "config:${record.change.id}", "${record.change.id}:$index")
                val planned = surface.bridge.planGroup(resolved, source)
                val affected = planned.plan.steps.flatMap { it.objectRefs }.filter {
                    it.domain == ManagementDomain.CONVERSATION
                }.mapNotNull { Uuid.parseOrNull(it.id) }.distinct()
                if (inTurn && record.chatId in affected) return defer()
                for (target in affected) {
                    val reason = chatService.managementBusyReason(target)
                    if (reason != null && reason != "PARTIALLY_LOADED") return schedule(record, target, reason)
                }
                val proposal = runtime.freeze(planned, source)
                val step = capture(record, proposal)
                val (kind, diff) = creatorSkillReview(proposal, runtime.settingsPort.settingsSnapshot(), chinese)
                val change = record.change.copy(
                    title = if (index == 0) title(proposal, kind, resolved) else record.change.title,
                    diff = record.change.diff + diff,
                )
                record = store(record.copy(change = change, steps = record.steps + step,
                    created = record.created + createdIds(proposal, resolved.keys)))
                currentCoroutineContext().ensureActive()
                requireEnabled(record.assistantId)
                check(inTurn || record.activeReply()) { tr("原回复已切换或移除", "Original reply changed or removed") }
                record = withContext(NonCancellable) {
                    val applied = if (step.settings == null) runtime.applyConfiguration(proposal) else {
                        val id = "${proposal.proposalId}/${proposal.steps.first().stepId}"
                        val hook = SettingsStore.BeforeCommit(id) { before, after ->
                            val exact = step.copy(settings = step.settings.committed(before, after))
                            record = store(record.copy(steps = record.steps.dropLast(1) + exact))
                        }
                        withContext(hook) { runtime.applyConfiguration(proposal) }
                    }
                    if (applied.status == ProposalStatus.NEEDS_RECOVERY) {
                        return@withContext store(record.state("unknown", tr("正在核对写入结果", "Checking the saved changes")))
                    }
                    check(applied.status == ProposalStatus.APPLIED) { applied.statusReason ?: applied.status.name }
                    step.skill?.recordApplied(context, folder(record, step.proposalId))
                    store(record.copy(steps = record.steps.dropLast(1) + record.steps.last().copy(applied = true)))
                }
                if (record.change.status == "unknown") return record
            }
            return store(record.state("applied"))
        } catch (e: Exception) {
            val failed = withContext(NonCancellable) {
                val saved = reconcile(record, interrupted = true, reason = errorText(e))
                if (saved.change.status != "failed") saved else rollback(saved)
            }
            if (e is CancellationException) throw e
            return failed
        }
    }

    private fun errorText(e: Exception): String {
        if (e is CancellationException) return tr("已停止", "Stopped")
        return CreatorSkillEngine.redactCredentials(e.message?.takeIf { it.isNotBlank() }
            ?: tr("未保存，请重试", "Not saved. Retry this change."))
    }

    private suspend fun reconcile(record: Record, interrupted: Boolean = false, reason: String = ""): Record {
        if (record.deferred || record.waitingFor != null || record.change.status !in setOf("unknown", "running") || record.operations.isEmpty()) return record
        runtime.ensureStarted()
        val steps = record.steps.map { step ->
            if (step.applied) return@map step
            val actual = runtime.store.get(step.proposalId) ?: return@map step
            when (actual.status) {
                ProposalStatus.APPLIED -> {
                    step.skill?.recordApplied(context, folder(record, step.proposalId))
                    step.copy(applied = true)
                }
                ProposalStatus.APPLYING, ProposalStatus.NEEDS_RECOVERY -> return store(record.state(
                    "unknown", tr("正在核对写入结果", "Checking the saved changes")))
                else -> step
            }
        }
        val current = record.copy(steps = steps)
        if (steps.size == surface.bridge.executionSteps(record.operations).size && steps.all { it.applied }) {
            return store(current.state("applied"))
        }
        if (!interrupted) return current
        return store(current.state("failed", reason.ifBlank { tr("操作已中断，可重试", "Interrupted. Retry this change.") }))
    }

    private suspend fun rollback(record: Record): Record {
        if (record.steps.none { it.applied && !it.undone }) return record
        val restored = restore(record, confirmed = false)
        return if (restored.change.status == "undone") store(restored.state("failed", record.change.reason)) else restored
    }

    private suspend fun restore(original: Record, confirmed: Boolean): Record {
        var record = original
        val confirmText = tr("新建后有修改。撤销会删除整个对象。", "Edited since creation. Undo will delete this item.")
        val needsConfirmation = try {
            !confirmed && record.steps.any { step ->
                step.applied && !step.undone && (
                    step.settings?.editedCreation(settings.settingsSnapshot()) == true ||
                        step.skill?.editedCreation(context, folder(record, step.proposalId)) == true ||
                        step.asset?.editedCreation(runtime, characters) == true ||
                        step.conversations.any { it.editedCreation(conversations) }
                    )
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return store(record.state("applied", errorText(e)))
        }
        if (needsConfirmation) return store(record.state("confirm_delete", confirmText))
        var location = ""
        for (index in record.steps.indices.reversed()) {
            val step = record.steps[index]
            if (!step.applied || step.undone) continue
            val folder = folder(record, step.proposalId)
            val done = try {
                step.settings?.restore(settings, step.proposalId, confirmed)
                step.conversations.all { it.restore(context, chatService, conversations, folder, confirmed) } &&
                    step.skill?.restore(context, runtime, folder, confirmed) != false &&
                    step.asset?.restore(context, runtime, characters, folder, confirmed) != false
            } catch (_: ConfigurationDelta.EditedCreation) {
                false
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                return store(record.state("applied", errorText(e)))
            }
            if (!done) return store(record.state("confirm_delete", confirmText))
            step.skill?.restoredPath(folder)?.let { location = tr("已恢复至 $it", "Restored to $it") }
            val steps = record.steps.toMutableList()
            steps[index] = Step(step.proposalId, applied = true, undone = true)
            record = store(record.copy(steps = steps))
            me.rerere.workspace.WorkspaceSafeDelete.deleteTreeNoFollow(folder)
        }
        return store(record.state("undone", location))
    }

    private suspend fun undoRequest(source: Source, id: String?): String = writes.withLock {
        val all = records(source.chat)
        val previous = all.find { it.question == source.question && it.undoTarget != null }
        val target = previous?.undoTarget ?: if (id == null)
            all.lastOrNull { it.change.status in setOf("applied", "kept") && it.operations.isNotEmpty() }?.reply
        else all.find { it.change.id == id && it.operations.isNotEmpty() }?.reply
        val related = all.filter { it.reply == target && it.operations.isNotEmpty() }
        if (target == null || related.isEmpty() ||
            conversations.managedTree(source.chat)?.currentMessages?.none { it.id.toString() == target } != false
        ) return@withLock CreatorToolSurface.unavailableJson("NOT_FOUND", "No matching change in this conversation.")
        if (previous != null) return@withLock output(related)
        store(source.record("undo", tr("撤销设置", "Undo settings")).copy(undoTarget = target))
        output(related.asReversed().map { if (it.change.status in setOf("applied", "kept")) restore(it, false) else it })
    }

    suspend fun act(action: CreatorAction): CreatorResult = withContext(Dispatchers.IO) {
        val id = Uuid.parse(action.conversationId)
        if (action.action == "allow" || action.action == "deny") {
            val pending = permissions[checkNotNull(action.itemId)]
            if (pending != null && pending.record.chatId == id && pending.record.reply == action.messageId) {
                pending.answer.complete(action.action == "allow")
                permissions.remove(action.itemId, pending)
                mutableRevision.update { it + 1 }
            }
            return@withContext results(id).find { it.messageId == action.messageId }
                ?: CreatorResult(action.conversationId, action.messageId, action.revision + 1, emptyList())
        }
        writes.withLock {
            val owner = conversations.getConversationById(id, seedBaseline = false)
            check(owner?.currentMessages?.any { it.id.toString() == action.messageId } == true) {
                tr("找不到原回复", "Original reply not found")
            }
            val items = records(id).filter { it.reply == action.messageId && it.operations.isNotEmpty() }
            val latest = results(id).find { it.messageId == action.messageId }
                ?: error(tr("找不到这次改动", "Change not found"))
            if (latest.revision != action.revision) return@withLock latest
            for (record in items.asReversed()) {
                if (action.action != "undo" && record.change.id != action.itemId) continue
                when (action.action) {
                    "cancel" -> if (record.change.waiting) stop(record)
                    "retry" -> if (record.change.status == "failed") {
                        requireEnabled(record.assistantId)
                        execute(store(record.copy(steps = emptyList(), created = emptyMap(),
                            change = record.change.copy(diff = emptyList())).state("running")), inTurn = false)
                    }
                    "undo" -> if (record.change.status in setOf("applied", "kept")) restore(record, confirmed = false)
                    "delete" -> if (record.change.status == "confirm_delete") restore(record, confirmed = true)
                    "keep" -> if (record.change.status == "confirm_delete") store(record.state("kept"))
                    else -> error("Unknown configuration action")
                }
            }
            results(id).first { it.messageId == action.messageId }
        }
    }

    internal suspend fun finishTurn(id: Uuid, stopped: Boolean) {
        if (!hasDeferred(id) && !(stopped && waiting.isNotEmpty())) return
        withContext(Dispatchers.IO) {
            writes.withLock {
                try {
                    for (record in records(id).filter { it.deferred || stopped && it.waitingFor != null }) {
                        if (stopped || !record.activeReply()) stop(record)
                        else execute(store(record.copy(deferred = false).state("running")), inTurn = false)
                    }
                } finally {
                    deferred.remove(id)
                }
            }
        }
    }
}

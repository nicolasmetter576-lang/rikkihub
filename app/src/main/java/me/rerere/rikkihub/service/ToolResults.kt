package me.rerere.rikkihub.service

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.TOOL_REVIEW
import me.rerere.rikkihub.data.ai.tools.ToolReview
import me.rerere.rikkihub.data.ai.tools.declaredWorkspaceToolIds
import me.rerere.rikkihub.data.ai.tools.isFreehandCommandEnabled
import me.rerere.rikkihub.data.ai.tools.resolveFreehandBashApproval
import me.rerere.rikkihub.data.ai.tools.resolveWorkspaceToolApproval
import me.rerere.rikkihub.data.ai.tools.review
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.AgyGuardConfigStore
import me.rerere.rikkihub.data.cli.AgyGuardEvalContext
import me.rerere.rikkihub.data.cli.AgyGuardEvaluator
import me.rerere.rikkihub.data.cli.AgyProfileMode
import me.rerere.rikkihub.data.cli.AgyProfileStore
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.cli.obj
import me.rerere.rikkihub.data.cli.str
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.effectiveAssistant
import me.rerere.rikkihub.data.model.effectiveWorkspaceBindingId
import me.rerere.rikkihub.data.model.effectiveWorkspaceIds
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.sync.restoreGeneration
import me.rerere.rikkihub.data.workspace.WorkspaceRequestCapabilities
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.workspace.WorkspaceFilesScope
import org.koin.core.context.GlobalContext
import java.io.File
import java.io.RandomAccessFile
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

@Serializable
internal data class ResultRequest(
    val messageId: Uuid,
    val partIndex: Int,
    val toolCallId: String,
    val receiptId: Uuid,
    val expectedWorkspace: WorkspaceTarget,
    val action: String = "inspect",
    val offset: Long = 0,
    val limit: Int = 32768,
    val needle: String? = null,
    val stream: String? = null,
)

@Serializable
internal data class ResultPage(
    val status: String,
    val coverage: ResultCoverage? = null,
    val available: Boolean = false,
    val start: Long? = null,
    val endExclusive: Long? = null,
    val total: Long? = null,
    val nextOffset: Long? = null,
    val text: String? = null,
    val match: Long? = null,
    val reason: String? = null,
    val streams: List<String> = emptyList(),
)

private const val RESULT = "tool_result"

internal fun UIMessagePart.Tool.withToolResult(): UIMessagePart.Tool {
    val reviewResult = review?.obj(RESULT)
    val text = output.singleOrNull() as? UIMessagePart.Text
    val textResult = text?.metadata?.obj(RESULT)
    val receipt = reviewResult ?: textResult ?: return this
    val meta = metadata.orEmpty().toMutableMap()
    if (reviewResult != null) meta[TOOL_REVIEW] = JsonObject(review.orEmpty() - RESULT)
    meta[RESULT] = receipt
    val parts = if (textResult != null) {
        listOf(text.copy(metadata = (text.metadata.orEmpty() - RESULT).takeIf { it.isNotEmpty() }?.let(::JsonObject)))
    } else output
    return copy(metadata = JsonObject(meta), output = parts)
}

internal class ToolResults(
    private val context: Context,
    private val repository: WorkspaceRepository,
    private val settings: SettingsStore,
    private val guards: AgyGuardConfigStore,
    private val linux: suspend (Uuid, ConversationCliSession, String) -> File?,
    private val loginSource: suspend (String) -> String?,
    private val conversation: suspend (Uuid) -> Conversation?,
) {
    private val root by lazy {
        File(context.noBackupFilesDir, DIRECTORY).also { dir ->
            // Discard private staging files left by a process that died before publishing a verified copy.
            dir.listFiles { _, name ->
                name.endsWith(".tmp") && (name.startsWith(".result-") || name.startsWith("view-"))
            }?.forEach { it.delete() }
        }
    }
    private val turns = ConcurrentHashMap<Pair<Uuid, Uuid>, Turn>()
    private data class ViewKey(
        val chat: Uuid, val workspace: String, val receipt: Uuid, val stream: String, val access: Access,
    )
    private val views = LinkedHashMap<ViewKey, RandomAccessFile>(4, 0.75f, true)

    init {
        active = WeakReference(this)
    }

    companion object {
        private const val DIRECTORY = "agy-tool-results"
        @Volatile private var active: WeakReference<ToolResults>? = null

        fun revokeConversation(id: Uuid, disabled: Set<String>? = null) = revoke("chat-$id", disabled)

        fun revokeWorkspace(id: String, affected: Set<String>?) = revoke("workspace-$id", affected)

        private fun marker(scope: String, tool: String) = "$scope-${CliPrompts.hash(tool)}"

        @Synchronized
        private fun revoke(scope: String, tools: Set<String>?) {
            // Settings can revoke an output before any conversation has been opened after a restart.
            val service = active?.get()
            val dir = service?.root ?: GlobalContext.getOrNull()?.getOrNull<Context>()?.noBackupFilesDir?.resolve(DIRECTORY)
                ?: return
            val markers = tools?.map { marker(scope, it) } ?: listOf(scope)
            for (name in markers) {
                val file = File(dir, name)
                if (file.exists() && !file.delete()) runCatching { file.writeText("") }
            }
            service?.discard(scope, tools)
        }
    }

    private fun discard(scope: String, tools: Set<String>?) {
        synchronized(views) {
            val affected = views.keys.filter { key ->
                (scope == "workspace-${key.workspace}" || scope == "chat-${key.chat}") &&
                    (tools == null || key.access.tools.any { it in tools })
            }
            affected.forEach { runCatching { views.remove(it)?.close() } }
        }
        for (turn in turns.values) {
            if (scope != "workspace-${turn.workspace}" && scope != "chat-${turn.chatId}") continue
            if (tools == null) turn.close() else turn.revoke(tools)
        }
    }

    fun invalidate(id: Uuid) = revoke("chat-$id", null)

    private fun generation(scope: String, create: Boolean): String? = synchronized(Companion) {
        val file = File(root, scope)
        if (!file.exists()) {
            if (!create) return@synchronized null
            check(root.isDirectory || root.mkdirs())
            Files.write(file.toPath(), Uuid.random().toString().toByteArray(), StandardOpenOption.CREATE_NEW)
        }
        Uuid.parseOrNull(file.readText())?.toString()
    }

    @Serializable
    private data class Stream(val proof: ToolOutputFile.Proof, val partial: Boolean)

    @Serializable
    private data class Access(val command: String, val reader: String?, val names: Set<String>) {
        val tools get() = names + listOfNotNull(command, reader)
    }

    @Serializable
    private data class Saved(
        val receipt: Uuid,
        val chat: Uuid,
        val workspace: String,
        val message: Uuid,
        val index: Int?,
        val call: String,
        val tool: String,
        val args: String,
        val authority: String,
        val streams: Map<String, Stream>,
        val sid: String? = null,
        val step: Int? = null,
        val apiFile: String? = null,
        val execution: String? = null,
        val response: String? = null,
        val node: Uuid? = null,
        val access: Access,
    )

    private fun file(chat: Uuid, id: Uuid) = File(root, "$chat/$id.json")

    private fun persist(saved: Saved) {
        val file = file(saved.chat, saved.receipt)
        val atomic = AtomicFile(file)
        val out = atomic.startWrite()
        try {
            out.write(JsonInstant.encodeToString(Saved.serializer(), saved).toByteArray())
            atomic.finishWrite(out)
        } catch (e: Exception) {
            atomic.failWrite(out)
            throw e
        }
    }

    private suspend fun authority(
        chat: Conversation, workspace: String, sid: String?, access: Access, create: Boolean,
    ): String? {
        val config = settings.settingsFlow.value
        val assistant = chat.effectiveAssistant(config) ?: return null
        val effectiveIds = chat.effectiveWorkspaceIds(config).map { it.toString() }
        if (chat.deletedAt != null || workspace !in effectiveIds) return null
        val isPrimary = effectiveIds.firstOrNull() == workspace
        val entity = repository.getById(workspace) ?: return null
        val state = repository.runtimeGate.snapshot(workspace)
        if (state.closed || state.sealed || state.quarantined || !entity.filesReady ||
            !entity.freehand && !entity.exposeToolOutputs
        ) return null
        val policy = ContextJournal.policy(chat.id)
        val enabled = declaredWorkspaceToolIds(entity)
        val command = if (entity.freehand) BuiltinToolIds.BASH else BuiltinToolIds.WORKSPACE_SHELL
        val isExtraFreehandShell = !isPrimary && entity.freehand &&
            access.command == BuiltinToolIds.WORKSPACE_SHELL && entity.shellReady && entity.isFreehandCommandEnabled()
        if ((!isExtraFreehandShell && (command != access.command || command !in enabled)) ||
            access.reader != null && access.reader !in enabled ||
            access.tools.any { it in policy.disabledTools }
        ) return null
        val host: Any? = when {
            entity.isSsh -> repository.remoteSubagentTarget(workspace) ?: return null
            entity.isSandbox -> repository.sandboxIdentityFingerprint(workspace) ?: return null
            else -> null
        }
        val cli = chat.cliSession
        val binding = chat.effectiveWorkspaceBindingId(config)
        val native = if (sid != null) {
            if (!isPrimary || cli == null || cli.agentId != CliAgent.AGY || cli.usesSharedWorkspace || cli.hostKey != workspace ||
                cli.acpSessionId != sid || cli.localBinding.isNullOrBlank() || cli.agyBindingId != binding ||
                cli.profileMode == AgyProfileMode.RAW_AGY || cli.isFreehandAgy != entity.freehand || entity.remoteEnabled ||
                cli.runtimeGeneration != repository.cliHostGeneration(workspace) ||
                !loginCurrent(workspace, cli.agyLoginSource)
            ) return null
            val directory = repository.localWorkspaceDir(workspace, createIfMissing = false) ?: return null
            val guard = guards.load(directory)
            if (cli.profileMode == AgyProfileMode.WORKSPACE_AGENT) {
                val files = repository.localFilesDir(workspace) ?: return null
                val scope = if (chat.workspaceCwdScoped) WorkspaceFilesScope.normalize(chat.workspaceCwd) else null
                val tools = AgyProfileStore(File(context.filesDir, AgyProfileStore.DIR)).selectTools(
                    cli, entity, files, scope, assistant, guard, usesSharedWorkspace = false, allowNativeSubagents = false,
                    disabledNativeTools = policy.disabledNativeTools(cli.profileMode, cli.replaceWorkspaceAgentBody),
                ).effective
                if ("run_command" !in tools || "read_file" !in tools) return null
            }
            val guardFile = File(directory, AgyGuardConfigStore.CONFIG_FILE_NAME)
            val install = File(context.noBackupFilesDir, "cli-installation")
            listOf(
                Uuid.parse(install.readText()), config.agyAuthGeneration, cli.agyLoginSource,
                cli.acpSessionId, cli.localBinding, cli.runtimeGeneration, cli.agyRevision, cli.agyRevisionProof,
                cli.profileMode, cli.agentProfileHash, cli.permissionMode, guard,
                if (guardFile.exists()) FileReadCoverage.stamp(guardFile) else null,
            )
        } else {
            if (cli != null) return null
            null
        }
        val overrides = entity.toolApprovalOverrides()
        val approvals = setOfNotNull(command, access.reader).associateWith { tool ->
            if (tool == BuiltinToolIds.BASH) resolveFreehandBashApproval(overrides, entity.remoteEnabled)
            else resolveWorkspaceToolApproval(tool, overrides, entity.remoteEnabled)
        }
        val grants = buildList {
            for (scope in listOf("chat-${chat.id}", "workspace-$workspace")) {
                add(generation(scope, create) ?: return null)
                for (tool in access.tools.sorted()) add(generation(marker(scope, tool), create) ?: return null)
            }
        }
        return CliPrompts.hash(listOf(
            restoreGeneration(context.noBackupFilesDir), grants, chat.id, chat.generation,
            chat.assistantId, binding, chat.workspaceCwd, chat.workspaceCwdScoped, entity.id, entity.createdAt,
            entity.root, entity.backendKind.dbCode, entity.mode, entity.linuxRuntimeId, entity.exposeToolOutputs, host, native,
            approvals, access.reader, command,
        ).joinToString("\u0000"))
    }

    private suspend fun output(chat: Conversation, saved: Saved, stream: String): ToolOutputFile? {
        val app = context.filesDir
        val privateDir = context.noBackupFilesDir
        val source = when {
            saved.sid != null -> {
                val cli = chat.cliSession ?: return null
                val base = linux(chat.id, cli, saved.workspace) ?: return null
                val step = saved.step ?: return null
                File(AgyProfileStore.cliDataDir(base), "brain/${saved.sid}/.system_generated/steps/$step/output.txt")
            }
            saved.execution != null -> File(privateDir, "freehand-outputs/${saved.workspace}/${chat.id}/${saved.execution}.$stream")
            saved.apiFile != null -> File(File(app, FileFolders.TOOL_OUTPUTS), saved.apiFile)
            else -> return null
        }
        for (parent in listOf(app, privateDir)) {
            val root = parent.canonicalFile
            if (source.startsWith(parent)) return ToolOutputFile(root, root.resolve(source.relativeTo(parent)))
            if (source.startsWith(root)) return ToolOutputFile(root, source)
        }
        return null
    }

    private fun command(id: Uuid, preview: String, verified: Boolean) = buildJsonObject {
        put("v", 1)
        put("kind", "command")
        put("receiptId", id.toString())
        put("preview", preview)
        put("verified", verified)
    }

    private fun JsonObject.fingerprint() = CliPrompts.hash(JsonObject(toSortedMap()).toString())

    suspend fun apiOutput(
        conversationId: Uuid, messageId: Uuid, partIndex: Int, tool: UIMessagePart.Tool,
        capabilities: WorkspaceRequestCapabilities?, name: String?, text: String, partial: Boolean,
    ): JsonObject = withContext(Dispatchers.IO) {
        val id = Uuid.random()
        val fallback = command(id, "prefix", false)
        try {
            if (name == null || capabilities == null || !capabilities.hasReadbackTool ||
                WorkspaceRequestCapabilities.TOOL_OUTPUTS_GUEST_PATH !in capabilities.exposedTargets
            ) return@withContext fallback
            val chat = conversation(conversationId) ?: return@withContext fallback
            val ws = capabilities.workspaceId
            val readTool = capabilities.readbackStableId ?: return@withContext fallback
            val access = Access(BuiltinToolIds.WORKSPACE_SHELL, readTool, setOfNotNull(tool.toolName, capabilities.readbackWireName))
            val grant = authority(chat, ws, null, access, true) ?: return@withContext fallback
            val saved = Saved(id, chat.id, ws, messageId, partIndex, tool.toolCallId, tool.toolName,
                (tool.inputAsJson() as JsonObject).fingerprint(), grant, emptyMap(), apiFile = name,
                node = chat.getMessageNodeByMessageId(messageId)?.id, access = access)
            val proof = output(chat, saved, "")?.read() ?: return@withContext fallback
            if (proof.sha256 != CliPrompts.hash(text)) return@withContext fallback
            persist(saved.copy(streams = mapOf("" to Stream(proof, partial))))
            command(id, "prefix", true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            fallback
        }
    }

    suspend fun freehandOutput(
        conversationId: Uuid?, messageId: Uuid, partIndex: Int, tool: UIMessagePart.Tool,
        capabilities: WorkspaceRequestCapabilities?,
    ): UIMessagePart.Tool = withContext(Dispatchers.IO) {
        if (conversationId == null || capabilities == null) return@withContext tool
        val id = Uuid.random()
        fun result(ready: Boolean) = tool.copy(metadata = JsonObject(tool.metadata.orEmpty() + (RESULT to command(id, "ends", ready))))
        try {
            val execution = tool.metadata?.str("freehand_execution_id") ?: return@withContext tool
            if (Uuid.parseOrNull(execution)?.toString() != execution) return@withContext tool
            val raw = (tool.output.singleOrNull() as? UIMessagePart.Text)?.text ?: return@withContext tool
            val data = JsonInstant.parseToJsonElement(raw).jsonObject
            if (data.str("execution_id") != execution || data.str("status") != "exited") return@withContext tool
            val names = listOf("stdout", "stderr").filter { "${it}_path" in data || "${it}_notice" in data }
            if (names.isEmpty()) return@withContext tool
            val chat = conversation(conversationId) ?: return@withContext result(false)
            val ws = capabilities.workspaceId
            val access = Access(BuiltinToolIds.BASH, null, setOf(tool.toolName))
            val grant = authority(chat, ws, null, access, true) ?: return@withContext result(false)
            val saved = Saved(id, chat.id, ws, messageId, partIndex, tool.toolCallId, tool.toolName,
                (tool.inputAsJson() as JsonObject).fingerprint(), grant, emptyMap(), execution = execution,
                response = CliPrompts.hash(raw), node = chat.getMessageNodeByMessageId(messageId)?.id, access = access)
            val streams = mutableMapOf<String, Stream>()
            for (name in names) {
                val partial = data["${name}_partial"] == JsonPrimitive(true)
                val size = (data[if (partial) "${name}_saved_bytes" else "${name}_bytes"] as? JsonPrimitive)?.longOrNull ?: continue
                val proof = try {
                    output(chat, saved, name)?.read(partial = partial) ?: continue
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    continue
                }
                if (proof.size == size && size > 0) streams[name] = Stream(proof, partial)
            }
            if (streams.isEmpty()) return@withContext result(false)
            persist(saved.copy(streams = streams))
            result(true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            result(false)
        }
    }

    private fun selected(chat: Conversation, request: ResultRequest): UIMessagePart.Tool {
        fun changed(): Nothing = throw MutationConflictException("TOOL_RESULT_CHANGED")
        if (chat.deletedAt != null || chat.workspaceTarget(settings.settingsFlow.value) != request.expectedWorkspace) changed()
        val message = chat.currentMessages.singleOrNull { it.id == request.messageId } ?: changed()
        val tool = message.parts.getOrNull(request.partIndex) as? UIMessagePart.Tool ?: changed()
        if (tool.toolCallId != request.toolCallId || tool.metadata?.obj(RESULT)?.str("receiptId") != request.receiptId.toString() ||
            !tool.isExecuted || tool.approvalState is ToolApprovalState.Denied
        ) changed()
        return tool
    }

    private fun included(chat: Conversation, message: UIMessage, index: Int): Boolean {
        val id = message.id.toString()
        val policy = ContextJournal.policy(chat.id).selectedExclusions(chat)
        if (id in policy.excluded || id in policy.invalidated || id in policy.corrections ||
            policy.temporary.keys.any { it.startsWith("message/$id/$index/") }
        ) return false
        if (policy.excluded.any { it.startsWith("$id/tool/") }) {
            val key = message.toolGroups().entries.singleOrNull { index in it.value }?.key ?: return false
            if (key in policy.excluded) return false
        }
        return true
    }

    private suspend fun authorized(chat: Conversation, saved: Saved, requestedIndex: Int? = null): Boolean {
        if (saved.chat != chat.id || chat.deletedAt != null) return false
        val node = chat.messageNodes.singleOrNull { it.currentMessage.id == saved.message } ?: return false
        if (saved.node != null && saved.node != node.id) return false
        val message = node.currentMessage
        // A hook can precede the ACP card. Resolve only the single slot to which this Turn attached its receipt.
        val index = saved.index ?: message.parts.indices.singleOrNull {
            val part = message.parts[it] as? UIMessagePart.Tool ?: return@singleOrNull false
            part.toolCallId == saved.call && part.metadata?.obj(RESULT)?.str("receiptId") == saved.receipt.toString()
        } ?: return false
        if (requestedIndex != null && index != requestedIndex) return false
        if (chat.currentMessages.afterContextClear().none { it.id == message.id } || !included(chat, message, index)) return false
        val card = message.parts.getOrNull(index) as? UIMessagePart.Tool ?: return false
        val policy = ContextJournal.policy(chat.id)
        if (card.toolCallId != saved.call || card.toolName != saved.tool || card.toolName in policy.disabledTools ||
            !card.isExecuted || card.approvalState is ToolApprovalState.Denied ||
            card.metadata?.obj(RESULT)?.str("receiptId") != saved.receipt.toString() ||
            (card.inputAsJson() as? JsonObject)?.fingerprint() != saved.args
        ) return false
        if (saved.sid != null && (AcpParts.status(card) !in setOf("completed", "failed") || AcpParts.hasPlaceholderOutput(card))) return false
        if (saved.response != null) {
            val raw = (card.output.singleOrNull() as? UIMessagePart.Text)?.text ?: return false
            if (CliPrompts.hash(raw) != saved.response) return false
        }
        if (saved.execution != null && saved.execution != card.metadata?.str("freehand_execution_id")) return false
        return authority(chat, saved.workspace, saved.sid, saved.access, false) == saved.authority
    }

    private suspend fun view(key: ViewKey, source: ToolOutputFile, proof: ToolOutputFile.Proof): RandomAccessFile {
        synchronized(views) { views[key]?.let { return it } }
        val handle = source.snapshot(root, proof)
        return synchronized(views) {
            val prior = views[key]
            if (prior != null) {
                handle.close()
                prior
            } else {
                if (views.size >= 4) views.remove(views.keys.first())?.close()
                views[key] = handle
                handle
            }
        }
    }

    suspend fun query(conversationId: Uuid, request: ResultRequest): ResultPage = withContext(Dispatchers.IO) {
        val unavailable = ResultPage("unavailable")
        val expired = ResultPage("expired")
        val chat = conversation(conversationId) ?: throw MutationConflictException("TOOL_RESULT_CHANGED")
        val tool = selected(chat, request)
        val meta = tool.metadata?.obj(RESULT) ?: return@withContext unavailable
        if (meta["v"] != JsonPrimitive(1)) return@withContext unavailable
        if (meta.str("kind") == "read" || meta.str("kind") == "write") {
            val version = meta.str("version") ?: return@withContext ResultPage("preview")
            val receipts = chat.currentMessages.flatMap { message ->
                message.parts.mapIndexedNotNull { index, part ->
                    val card = part as? UIMessagePart.Tool ?: return@mapIndexedNotNull null
                    val read = card.metadata?.obj(RESULT) ?: return@mapIndexedNotNull null
                    read.takeIf { it.str("version") == version && card.isExecuted &&
                        card.approvalState !is ToolApprovalState.Denied && included(chat, message, index) }
                }
            }
            val coverage = FileReadCoverage.merge(meta, receipts) ?: return@withContext ResultPage("preview")
            return@withContext ResultPage(if (coverage.complete) "ready" else "partial", coverage)
        }
        if (meta.str("kind") != "command" || request.action !in setOf("inspect", "page", "find")) return@withContext unavailable
        if (meta["verified"] != JsonPrimitive(true)) return@withContext ResultPage("preview")
        val manifest = file(conversationId, request.receiptId)
        if (!manifest.exists()) return@withContext expired
        var keep = false
        try {
            val saved = JsonInstant.decodeFromString(Saved.serializer(), AtomicFile(manifest).readFully().decodeToString())
            if (saved.receipt != request.receiptId || saved.message != request.messageId ||
                saved.call != request.toolCallId || !authorized(chat, saved, request.partIndex)
            ) return@withContext unavailable
            val name = request.stream ?: saved.streams.keys.first()
            val stream = saved.streams[name] ?: return@withContext unavailable
            val key = ViewKey(saved.chat, saved.workspace, saved.receipt, name, saved.access)
            val source = output(chat, saved, name) ?: return@withContext unavailable
            if (!source.current(stream.proof)) return@withContext expired
            val page = if (request.action == "inspect") {
                ResultPage(if (stream.partial) "partial" else "ready", available = true, total = stream.proof.readable,
                    reason = "empty".takeIf { stream.proof.readable == 0L })
            } else {
                ToolOutputFile.page(view(key, source, stream.proof), request, stream.partial)
            }
            val latest = conversation(conversationId) ?: throw MutationConflictException("TOOL_RESULT_CHANGED")
            selected(latest, request)
            if (!authorized(latest, saved, request.partIndex)) return@withContext unavailable
            if (!source.current(stream.proof)) return@withContext expired
            currentCoroutineContext().ensureActive()
            keep = true
            page.copy(streams = saved.streams.keys.filter(String::isNotEmpty))
        } catch (changed: MutationConflictException) {
            throw changed
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: android.system.ErrnoException) {
            if (e.errno == android.system.OsConstants.ENOENT) expired else unavailable
        } catch (_: Exception) {
            unavailable
        } finally {
            if (!keep) synchronized(views) {
                val stale = views.keys.filter { it.chat == conversationId && it.receipt == request.receiptId }
                stale.forEach { runCatching { views.remove(it)?.close() } }
            }
        }
    }

    private data class Target(val file: File, val stamp: String)
    private data class Reading(val id: Uuid, val page: FileReadCoverage.Page)
    private class Draft(
        val target: Target, var version: String? = null, var source: FileReadCoverage.Source? = null,
    ) {
        val pending = linkedMapOf<String, Reading>()
    }

    private data class Native(
        val sid: String, val step: Int, val id: String, val name: String, val args: JsonObject, val target: Target?,
    )

    private data class Fact(val call: Native, val output: String, val meta: JsonObject)
    private data class Projection(val saved: Saved, val file: File, val source: ToolOutputFile)

    suspend fun turn(
        conversationId: Uuid, messageId: Uuid, workspaceId: String, profile: () -> File?,
        current: suspend () -> Boolean, publish: ((UIMessage) -> UIMessage) -> Unit,
    ): Turn = Turn(conversationId, messageId, workspaceId, profile, current, publish, currentCoroutineContext()[WorkRun]?.files).also {
        turns.put(conversationId to messageId, it)?.close()
    }

    suspend fun fileChanged(workspace: String, relative: String) {
        val file = repository.localFilesDir(workspace)?.resolve(relative) ?: return
        turns.values.filter { it.workspace == workspace }.forEach { it.forget(file) }
    }

    suspend fun loginCurrent(workspace: String, login: String?) = login != null && loginSource(workspace) == login

    private fun version(chat: Conversation, workspace: String, identity: String, digest: String): String {
        val cli = chat.cliSession ?: return CliPrompts.hash("$identity/$digest")
        return CliPrompts.hash(listOf(
            chat.id, chat.generation, chat.assistantId, workspace, cli.localBinding, cli.agyBindingId,
            cli.agyLoginSource, cli.agyRevision, cli.agyRevisionProof, cli.agentProfileHash,
            repository.runtimeGate.currentToolEpoch(workspace, BuiltinToolIds.WORKSPACE_READ_FILE), identity, digest,
        ).joinToString("\u0000"))
    }

    fun verifiedWrite(
        chat: Conversation, messageId: Uuid, callId: String, workspace: String, path: String, scope: String?, file: File?,
        review: ToolReview, after: String, identity: String?, digest: String,
    ): JsonObject {
        val before = review.before
        val id = Uuid.random()
        val version = identity?.let { version(chat, workspace, it, digest) } ?: id.toString()
        val bytes = after.toByteArray()
        val turn = turns[chat.id to messageId]?.takeIf { it.workspace == workspace }
        if (file != null && identity != null && turn != null) turn.written(callId, path, scope, file, identity, bytes, after, version)
        return buildJsonObject {
            put("v", 1)
            put("receiptId", id.toString())
            put("kind", "write")
            put("verified", true)
            put("version", version)
            put("total", bytes.size)
            val count = (review.display["count"] as? JsonPrimitive)?.intOrNull
            if (before != after && (count == null || count == 1)) {
                val a = before.orEmpty()
                var start = 0
                while (start < minOf(a.length, after.length) && a[start] == after[start]) start++
                var end = after.length
                var old = a.length
                while (end > start && old > start && a[old - 1] == after[end - 1]) {
                    end--
                    old--
                }
                var first = 1
                for (i in 0 until start) if (after[i] == '\n') first++
                var last = first
                for (i in start until end - 1) if (after[i] == '\n') last++
                put("firstLine", first)
                put("lastLine", last)
            }
        }
    }

    inner class Turn internal constructor(
        val chatId: Uuid,
        private val messageId: Uuid,
        val workspace: String,
        private val profile: () -> File?,
        private val current: suspend () -> Boolean,
        private val publish: ((UIMessage) -> UIMessage) -> Unit,
        private val workFiles: WorkFiles?,
    ) {
        private val pending = ConcurrentHashMap<String, Native>()
        private val facts = ConcurrentHashMap<String, Fact>()
        private val rawInputs = ConcurrentHashMap<String, JsonObject>()
        private val rawOutputs = ConcurrentHashMap<String, String>()
        private val reports = ConcurrentHashMap<String, JsonObject>()
        private val conflicts = ConcurrentHashMap.newKeySet<String>()
        private val drafts = ConcurrentHashMap<String, Draft>()
        private val projections = ConcurrentHashMap<String, Projection>()
        private val offers = ConcurrentHashMap.newKeySet<String>()
        private val revoked = ConcurrentHashMap.newKeySet<String>()
        private var invocation = 0
        @Volatile private var closed = false

        fun update(update: JsonObject) {
            val id = update.str("toolCallId") ?: return
            val name = update.str("name")
            if (name != null && name != "read_file" && name != "run_command") return
            (update.obj("rawInput") ?: update.obj("args"))?.takeIf { it.isNotEmpty() }?.let {
                if (rawInputs.putIfAbsent(id, it)?.let { previous -> previous != it } == true) conflicts.add(id)
            }
            val state = update.str("status")
            if (state == "completed" || state == "failed") {
                val text = update.obj("rawOutput")?.str("output") ?: (update["rawOutput"] as? JsonPrimitive)?.content
                if (text.isNullOrEmpty()) return
                if (rawOutputs.putIfAbsent(id, text)?.let { it != text } == true ||
                    facts[id]?.let { it.output != text } == true
                ) conflicts.add(id)
                if (state == "completed" && name == "read_file" && id !in facts.keys) {
                    val args = rawInputs[id] ?: return
                    val page = FileReadCoverage.page(args, text) ?: return
                    reports.putIfAbsent(id, FileReadCoverage.reported(Uuid.random(), page))
                }
            }
        }

        /** This is called by the ACP reader. All storage and original-file checks run in the hook's IO context. */
        fun attach(message: UIMessage): UIMessage {
            if (message.id != messageId) return message
            var parts: MutableList<UIMessagePart>? = null
            for ((index, part) in message.parts.withIndex()) {
                if (part !is UIMessagePart.Tool || part.approvalState is ToolApprovalState.Denied) continue
                val id = part.toolCallId
                val fact = facts[id]
                val existing = part.metadata?.obj(RESULT)
                val receipt = fact?.meta ?: reports[id]
                val result = when {
                    part.review?.obj(RESULT) != null -> part.withToolResult()
                    id in conflicts && existing != null -> part.copy(metadata = JsonObject(part.metadata.orEmpty() - RESULT))
                    receipt == null || existing == receipt || !part.isExecuted || id in conflicts -> continue
                    existing != null && existing["receiptId"] != receipt["receiptId"] -> continue
                    else -> {
                        val args = fact?.call?.args ?: rawInputs[id] ?: continue
                        val text = fact?.output ?: rawOutputs[id] ?: continue
                        val name = fact?.call?.name ?: "read_file"
                        if (part.toolName != AcpParts.TOOL_PREFIX + name || AcpParts.hasPlaceholderOutput(part) ||
                            AcpParts.status(part) != "completed" && !(name == "run_command" && AcpParts.status(part) == "failed") ||
                            rawInputs[id]?.let { it != args } == true || rawOutputs[id]?.let { it != text } == true ||
                            part.inputAsJson() != args || (part.output.singleOrNull() as? UIMessagePart.Text)?.text != text
                        ) continue
                        part.copy(metadata = JsonObject(part.metadata.orEmpty() + (RESULT to receipt)))
                    }
                }
                if (part !== result) {
                    if (parts == null) parts = message.parts.toMutableList()
                    parts[index] = result
                }
            }
            return if (parts == null) message else message.copy(parts = parts)
        }

        private suspend fun target(ctx: AgyGuardEvalContext, args: JsonObject): Target? {
            val path = AgyGuardEvaluator.normalizeGuestPath(AgyGuardEvaluator.argPath(args) ?: return null, ctx.cwd)
            val root = ctx.hostFilesDir?.canonicalFile ?: return null
            val relative = repository.filesRelativePath(workspace, path, ctx.filesScope) ?: return null
            val file = File(root, relative)
            if (!file.startsWith(root) || file.canonicalFile != file) return null
            return Target(file, FileReadCoverage.stamp(file) ?: return null)
        }

        fun forget(file: File) {
            drafts.remove(file.canonicalPath)
        }

        fun written(
            callId: String, path: String, scope: String?, file: File, stamp: String, bytes: ByteArray, text: String, version: String,
        ) {
            workFiles?.verifiedWrite(callId, workspace, path, scope, text)
            drafts[file.path] = Draft(Target(file, stamp), version, FileReadCoverage.Source(bytes))
        }

        suspend fun observe(ctx: AgyGuardEvalContext, payload: JsonObject) = withContext(Dispatchers.IO) {
            try {
                if (closed || ctx.workspaceId != workspace || ctx.usesSharedWorkspace || !current()) return@withContext
                val sid = payload.str("conversationId") ?: return@withContext
                if (ctx.currentAcpSessionIdProvider?.invoke() != sid || payload.str("rootConversationId")?.let { it != sid } == true ||
                    Uuid.parseOrNull(sid)?.toString() != sid
                ) return@withContext
                val tool = payload.obj("toolCall") ?: return@withContext
                val name = tool.str("name") ?: return@withContext
                val id = tool.str("id") ?: return@withContext
                val args = tool.obj("args") ?: return@withContext
                val step = (payload["stepIdx"] as? JsonPrimitive)?.intOrNull ?: return@withContext
                if (step < 0 || name !in ctx.allowedBuiltinTools || name !in setOf("read_file", "run_command", "write_file", "edit_file")) {
                    return@withContext
                }
                if (payload.str("hookEventName") == "PreToolUse") {
                    val file = if (name == "run_command") null else try {
                        target(ctx, args)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    if (name == "write_file" || name == "edit_file") file?.let { drafts.remove(it.file.path) }
                    pending.putIfAbsent(id, Native(sid, step, id, name, args, file))
                    return@withContext
                }
                if (payload.str("hookEventName") != "PostToolUse") return@withContext
                val call = pending.remove(id) ?: return@withContext
                if (call.sid != sid || call.step != step || call.name != name || call.args != args) return@withContext
                val result = payload.str("result") ?: return@withContext
                if (rawInputs[id]?.let { it != args } == true || rawOutputs[id]?.let { it != result } == true) {
                    conflicts.add(id)
                    publish(::attach)
                    return@withContext
                }
                when (name) {
                    "read_file" -> {
                        if (payload.str("error") != "") return@withContext
                        val path = AgyGuardEvaluator.argPath(args)
                        if (path != null && path in projections.keys) {
                            readable(path)
                            return@withContext
                        }
                        val page = FileReadCoverage.page(args, result)
                        val receipt = reports.remove(id)?.str("receiptId")?.let(Uuid::parseOrNull) ?: Uuid.random()
                        facts[id] = Fact(call, result, FileReadCoverage.reported(receipt, page))
                        if (page != null && call.target != null && target(ctx, args) == call.target) {
                            observePage(call.target, id, Reading(receipt, page))
                        }
                    }
                    "run_command" -> {
                        drafts.clear()
                        AgyGuardEvaluator.resultPath(args)?.let { readable(it) }
                        observeCommand(ctx, call, result)
                    }
                    else -> return@withContext
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A missing or changing original leaves the normal tool response available.
            }
            if (!closed && facts.isNotEmpty()) publish(::attach)
        }

        private suspend fun observePage(target: Target, id: String, read: Reading) {
            val draft = drafts.compute(target.file.path) { _, prior -> prior?.takeIf { it.target == target } ?: Draft(target) }!!
            val chat = conversation(chatId) ?: return
            synchronized(draft) {
                draft.pending[id] = read
                if (draft.source == null) {
                    if (!FileReadCoverage.mightCover(draft.pending.values.map { it.page })) return
                    val size = target.file.length()
                    if (size > AgyGuardEvaluator.MAX_LOCK_PREVIEW_BYTES) return
                    val verified = FileReadCoverage.readSource(target.file, size) ?: return
                    if (target.stamp != FileReadCoverage.stamp(target.file)) return
                    draft.source = verified
                }
                val source = checkNotNull(draft.source)
                val version = draft.version ?: version(chat, workspace, target.stamp, source.sha256).also { draft.version = it }
                val matches = draft.pending.mapNotNull { (key, entry) ->
                    val slice = source.match(entry.page) ?: return@mapNotNull null
                    val receipt = slice.receipt(entry.id, version, entry.page.next)
                    key to receipt
                }
                if (target.stamp != FileReadCoverage.stamp(target.file) || drafts[target.file.path] !== draft) return
                for ((key, meta) in matches) facts.computeIfPresent(key) { _, value -> value.copy(meta = meta) }
                draft.pending.clear()
            }
        }

        private suspend fun observeCommand(ctx: AgyGuardEvalContext, call: Native, result: String) {
            val preview = ToolOutputFile.Preview.parse(result, call.sid, call.step) ?: return
            val id = Uuid.random()
            facts[call.id] = Fact(call, result, command(id, "ends", false))
            val chat = conversation(chatId) ?: return
            val node = chat.messageNodes.singleOrNull { it.currentMessage.id == messageId }
            val message = node?.currentMessage
            val candidates = message?.parts.orEmpty().withIndex().filter { (_, part) ->
                part is UIMessagePart.Tool && part.toolCallId == call.id
            }
            val index = candidates.singleOrNull()?.index
            if (candidates.isNotEmpty()) {
                if (index == null || message == null || !included(chat, message, index)) return
                val part = message.parts[index] as UIMessagePart.Tool
                val existing = part.metadata?.obj(RESULT)?.str("receiptId")
                if (part.inputAsJson() != call.args || existing != null && existing != id.toString() ||
                    part.toolName != AcpParts.TOOL_PREFIX + call.name || part.approvalState is ToolApprovalState.Denied
                ) return
            }
            val access = if (ctx.freehand) Access(BuiltinToolIds.BASH, null, setOf("agy:run_command")) else {
                if ("read_file" !in ctx.allowedBuiltinTools) return
                Access(BuiltinToolIds.WORKSPACE_SHELL, BuiltinToolIds.WORKSPACE_READ_FILE, setOf("agy:run_command", "agy:read_file"))
            }
            if (access.tools.any { it in revoked }) return
            val grant = authority(chat, workspace, call.sid, access, true) ?: return
            val saved = Saved(id, chatId, workspace, messageId, index, call.id, AcpParts.TOOL_PREFIX + call.name,
                call.args.fingerprint(), grant, emptyMap(), sid = call.sid, step = call.step, node = node?.id,
                response = CliPrompts.hash(result), access = access)
            val source = output(chat, saved, "") ?: return
            val mount = profile()?.takeIf { it.name.startsWith(".running-") }?.canonicalFile
            val dir = mount?.let { if (ctx.freehand) File(it, "readback") else it }
            val temp = if (dir != null && Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS) && dir.canonicalFile == dir) {
                runCatching { Files.createTempFile(root.toPath(), ".result-", ".tmp") }.getOrNull()
            } else null
            try {
                var copied = false
                val proof = if (temp == null) source.read(preview) else try {
                    Files.newOutputStream(temp, LinkOption.NOFOLLOW_LINKS).use { out ->
                        source.read(preview) { buffer, n -> out.write(buffer, 0, n) }.also { copied = true }
                    }
                } catch (_: java.io.IOException) {
                    copied = false
                    source.read(preview)
                }
                if (closed || !current() || access.tools.any { it in revoked } ||
                    authority(chat, workspace, call.sid, access, false) != grant
                ) return
                val complete = saved.copy(streams = mapOf("" to Stream(proof, false)))
                persist(complete)
                facts[call.id] = Fact(call, result, command(id, "ends", true))
                if (!copied || temp == null || dir == null || !temp.toFile().setReadOnly() || closed ||
                    profile()?.canonicalFile != mount || dir.canonicalFile != dir || !source.current(proof)
                ) return
                val name = "result-${Uuid.random()}.txt"
                val guest = if (ctx.freehand) "/run/rikkihub/results/$name" else "${AgyProfileStore.GUEST_DIR}/$name"
                val projected = File(dir, name)
                Files.move(temp, projected.toPath(), StandardCopyOption.ATOMIC_MOVE)
                projections[guest] = Projection(complete, projected, source)
                offers.add(guest)
                if (closed || access.tools.any { it in revoked }) remove(guest)
            } finally {
                if (temp != null) Files.deleteIfExists(temp)
            }
        }

        private fun remove(path: String) {
            offers.remove(path)
            val file = projections.remove(path)?.file ?: return
            runCatching {
                if (file.parentFile?.canonicalFile == file.parentFile) Files.deleteIfExists(file.toPath())
            }
        }

        suspend fun readable(path: String): Boolean = withContext(Dispatchers.IO) {
            val projection = projections[path] ?: return@withContext false
            val saved = projection.saved
            val proof = saved.streams.getValue("").proof
            val ok = try {
                val chat = conversation(chatId)
                val mount = profile()?.canonicalFile
                if (closed || chat == null || mount == null || !current() || !authorized(chat, saved) ||
                    !projection.file.startsWith(mount) || !projection.source.current(proof)
                ) false else {
                    val copy = ToolOutputFile(mount, projection.file).read()
                    !closed && copy.size == proof.size && copy.sha256 == proof.sha256 &&
                        projection.source.current(proof) && current() && projections[path] === projection
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (!ok) remove(path)
            ok
        }

        suspend fun hint(invocation: Int): String? {
            val paths = synchronized(offers) {
                if (closed || invocation <= this.invocation) return null
                this.invocation = invocation
                offers.toList().also { offers.removeAll(it.toSet()) }
            }
            val hints = paths.mapNotNull { path ->
                if (!readable(path)) return@mapNotNull null
                val saved = projections[path]?.saved ?: return@mapNotNull null
                val tool = if (saved.access.reader == null) "run_command" else "read_file"
                "Command step ${saved.step} already ran. Use $tool on $path if you need more of its output. Do not repeat the original command."
            }
            return hints.takeIf { it.isNotEmpty() }?.joinToString("\n")
        }

        fun revoke(tools: Set<String>) {
            revoked.addAll(tools)
            for ((path, projection) in projections) if (projection.saved.access.tools.any { it in tools }) remove(path)
            if ("agy:read_file" in tools || BuiltinToolIds.WORKSPACE_READ_FILE in tools) drafts.clear()
        }

        fun close() {
            closed = true
            turns.remove(chatId to messageId, this)
            projections.keys.toList().forEach(::remove)
            drafts.clear()
            pending.clear()
            rawInputs.clear()
            rawOutputs.clear()
            reports.clear()
        }
    }
}

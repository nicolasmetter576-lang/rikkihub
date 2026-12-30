package me.rerere.rikkihub.data.board

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.Tool
import me.rerere.rikkihub.data.ai.tools.SpecialistBuiltinKind
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPreset
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.db.entity.BoardEntity
import me.rerere.rikkihub.data.db.entity.BoardStewardEntity
import me.rerere.rikkihub.data.db.entity.BoardStewardInboxEntity
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.effectiveWorkspaceBindingId
import me.rerere.rikkihub.data.model.effectiveWorkspaceIds
import me.rerere.rikkihub.data.model.resolveCollaboration
import me.rerere.rikkihub.data.model.automaticCollaboration
import me.rerere.rikkihub.data.model.specialistDispatch
import me.rerere.rikkihub.data.repository.SubagentPresetRepository
import me.rerere.rikkihub.data.repository.decodeSettings
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.ContextRun
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.workspace.WorkspaceFilesScope
import java.security.MessageDigest
import kotlin.uuid.Uuid

internal data class CompanionPreview(
    val names: List<String>,
    val unavailable: Map<String, String>,
    val tools: List<String>,
    val codes: Map<String, String> = emptyMap(),
    val roleTools: Map<String, List<String>> = emptyMap(),
)

internal suspend fun <T> withCollaborationContext(
    conversationId: Uuid?,
    role: String,
    path: List<String>,
    agy: Boolean,
    inboxItems: List<String> = emptyList(),
    block: suspend (ContextRun?) -> T,
): T {
    if (conversationId == null) return block(null)
    val run = ContextJournal.begin(
        conversationId, role, anchor = path.lastOrNull().orEmpty(),
        source = if (agy) "agy" else "api",
        dependencies = path, parent = currentCoroutineContext()[ContextRun],
        inboxItems = inboxItems,
    ) ?: return block(null)
    return try {
        currentCoroutineContext()[WorkRun]?.let { it.ledger.linkRecord(it.task, "CONTEXT", run.id) }
        withContext(run) { block(run) }
    } catch (failure: Throwable) {
        run.add("error", "协作", failure.javaClass.simpleName, failed = true)
        throw failure
    } finally {
        run.finish()
    }
}

/** A turn keeps its original destination. Only appends to the same chat branch are allowed. */
internal class CompanionRoute(
    val conversation: Conversation,
    val assistant: Assistant,
    val board: BoardEntity?,
    val presets: List<WorkspaceSubagentPreset>,
    val settings: Settings,
) {
    val key = conversation.id.toString()
    val config = conversation.resolveCollaboration(assistant, board?.decodeSettings())
    val mode get() = config.mode
    val dispatchEnabled = conversation.specialistDispatch(assistant)
    val canRequestBoard = config.mainAware && (dispatchEnabled || mode == CollaborationMode.FUSION)
    val automatic = conversation.automaticCollaboration(assistant)
    val legacyBoard = board != null && automatic
    val specialistId = if (mode == CollaborationMode.FUSION) config.fusionSpecialistId ?: SubagentPresetRepository.archivistId else null
    val specialist = specialistId?.let { id -> presets.firstOrNull { it.id == id && it.enabled && it.builtinKind == null } }
    private val boardRole = presets.firstOrNull {
        it.id == SubagentPresetRepository.boardMaintainerId && it.builtinKind == SpecialistBuiltinKind.BOARD_MAINTAINER
    }
    val maintainer = boardRole?.takeIf { it.enabled }
    // Existing libraries may be full or already have a different role with the built-in key.
    val maintenanceAllowed = boardRole?.enabled != false
    val fixedModelId = config.stewardModelId
    val usesAgy = fixedModelId == null && conversation.cliSession?.agentId == CliAgent.AGY
    private val apiModelId = when {
        mode == CollaborationMode.SOLO || usesAgy -> null
        fixedModelId != null -> Uuid.parseOrNull(fixedModelId)
        else -> assistant.chatModelId ?: settings.chatModelId
    }
    val apiModel = settings.findModelById(apiModelId)
    val apiProvider = apiModel?.findProvider(settings.providers)
    val flags = StewardFeed.Flags(board?.locked == true, config.mainAware, mode, specialistId, specialist?.name)
    val path by lazy { StewardFeed.fedPathOf(conversation.currentMessages) }
    val pathFingerprint by lazy { fingerprint(path) }

    fun agyWorkspaceInstructions(system: String, tools: List<Tool>): String {
        val command = tools.firstOrNull { it.workspaceIdentity?.mode == me.rerere.ai.ui.WorkspaceToolMode.FREEHAND }
        if (command != null) {
            return "$system\n\n操作用户工作区时只使用本轮的 `${me.rerere.rikkihub.data.cli.AcpLocalBridge.NATIVE_PREFIX}${command.name}` 命令工具。内置读取只用于明确提供的会话历史。"
        }
        if (tools.none { it.workspaceIdentity != null }) return system
        val scope = if (conversation.workspaceCwdScoped) WorkspaceFilesScope.normalize(conversation.workspaceCwd) else null
        val directory = scope?.let(WorkspaceFilesScope::guestPath) ?: "/workspace"
        return "$system\n\n工作区工具只能在 `$directory` 范围内使用，请通过本轮列出的桥接工具传入完整路径。" +
            "内置 read_file 只用于本会话明确提供的历史和会话文件。"
    }

    /** No message content, system prompt or credentials are saved in an inbox destination. */
    @Serializable
    private data class Destination(
        val assistant: String,
        val generation: Long,
        val mode: CollaborationMode,
        val specialist: String?,
        val execution: Long?,
        val board: String?,
        val length: Int,
        val path: String,
    )

    private fun destination(length: Int, hash: String) = Destination(
        assistant.id.toString(), conversation.generation, mode, specialistId, specialist?.executionRevision,
        board?.id, length, hash,
    )

    fun encodeDestination() = JsonInstant.encodeToString(Destination.serializer(), destination(path.size, pathFingerprint))

    @Serializable
    data class MaterialBudget(val required: Int, val available: Int, val held: Boolean = false)

    data class InboxItem(
        val row: BoardStewardInboxEntity,
        val accepted: Boolean,
        val canRetry: Boolean,
        val budget: MaterialBudget?,
        val blocking: Boolean,
        val blockedBy: String?,
    ) {
        val held get() = budget?.held == true
        val ready get() = accepted && canRetry && !held
        val needsOriginal get() = row.text.length > INBOX_PREVIEW_CHARS || materialInput(row) != null
        val revision by lazy { digest("${row.id}:${row.target}:$accepted:$canRetry:$blocking") }
    }

    /** Preserve DAO order, including the original position of a material that is held for later. */
    fun inbox(rows: List<BoardStewardInboxEntity>, cursor: BoardStewardEntity?): List<InboxItem> {
        return rows.map { row ->
            val source = CompanionEngine.Source.entries.firstOrNull { it.name == row.source }
            val canRetry = when (source) {
                CompanionEngine.Source.MAIN_TOOL -> config.mainAware &&
                    (mode != CollaborationMode.SOLO || dispatchEnabled && board?.locked == false && maintenanceAllowed)
                CompanionEngine.Source.BUTTON -> board?.locked == false && (mode == CollaborationMode.FUSION || maintenanceAllowed)
                CompanionEngine.Source.DIRECT_ROUTE, CompanionEngine.Source.STEWARD_VIEW, CompanionEngine.Source.MAIN_SYNC ->
                    mode != CollaborationMode.SOLO
                null -> false
            }
            val accepted = accepts(row, cursor)
            val budget = materialBudget(row)
            InboxItem(
                row, accepted, canRetry, budget,
                blocking = accepted && canRetry && budget != null && !budget.held,
                blockedBy = null,
            )
        }
    }

    // Keep queue state outside Destination, which is also used by reports, mail and history cursors.
    fun withBudget(row: BoardStewardInboxEntity, budget: MaterialBudget): String {
        val original = JsonInstant.parseToJsonElement(checkNotNull(row.target)).jsonObject
        return JsonObject(original + ("materialBudget" to JsonInstant.encodeToJsonElement(MaterialBudget.serializer(), budget))).toString()
    }

    fun accepts(row: BoardStewardInboxEntity, cursor: BoardStewardEntity?): Boolean {
        if (row.conversationId != key || CompanionEngine.Source.entries.none { it.name == row.source }) return false
        val target = row.target
        if (target == null) {
            if (row.source == CompanionEngine.Source.DIRECT_ROUTE.name) return false
            if (mode != CollaborationMode.TRINE || board == null || cursor?.fedBoardId != board.id) return false
            val previous = runCatching { JsonInstant.decodeFromString<List<StewardFeed.FedMessage>>(cursor.fedPath) }.getOrNull()
            return previous != null && previous == path.take(previous.size)
        }
        return acceptsDestination(target)
    }

    private fun addressedHere(target: String) =
        runCatching { JsonInstant.decodeFromString(Destination.serializer(), target) }.getOrNull()?.takeIf {
            it.copy(execution = specialist?.executionRevision) == destination(it.length, it.path) && it.length in 0..path.size
        }

    fun acceptsDestination(target: String): Boolean {
        val original = addressedHere(target) ?: return false
        val hash = if (original.length == path.size) pathFingerprint else fingerprint(path.subList(0, original.length))
        return original.path == hash
    }

    /** Compare all earlier reports with one pass through the branch, preserving the stored SHA-256 format. */
    fun acceptedDestinations(targets: Set<String>): Set<String> {
        if (targets.size < 2) return targets.filterTo(mutableSetOf(), ::acceptsDestination)
        val ordered = targets.mapNotNull { target -> addressedHere(target)?.let { it to target } }.sortedBy { it.first.length }
        val digest = MessageDigest.getInstance("SHA-256")
        var position = 0
        return buildSet {
            for ((original, target) in ordered) {
                while (position < original.length) {
                    if (position > 0) digest.update('\n'.code.toByte())
                    digest.update(path[position++].fingerprintLine().toByteArray())
                }
                val hash = try {
                    (digest.clone() as MessageDigest).digest().toHexString()
                } catch (_: CloneNotSupportedException) {
                    // Some Android providers cannot snapshot the digest.
                    return targets.filterTo(mutableSetOf(), ::acceptsDestination)
                }
                if (original.path == hash) add(target)
            }
        }
    }

    val identity: String by lazy { identityOf(conversation.cliSession) }
    val channelIdentity: String by lazy {
        val cli = conversation.cliSession
        if (cli?.agentId == CliAgent.AGY) identityOf(cli.forChannelReuse()) else identity
    }

    private fun identityOf(cli: ConversationCliSession?): String =
        digest(listOf(
            key, assistant.id, conversation.generation, automatic, board?.id,
            conversation.effectiveWorkspaceIds(settings), conversation.effectiveWorkspaceBindingId(settings),
            conversation.workspaceSelection, conversation.workspaceCwd,
            assistant.subagents, conversation.subagents,
            conversation.workspaceCwdScoped, assistant.chatModelId, cli?.agentId, cli?.modelId, cli?.modeId,
            usesAgy, fixedModelId ?: apiModelId, apiModel?.modelId, apiProvider?.id,
            assistant.enabled, assistant.enableMemory, assistant.useGlobalMemory, assistant.enableWebSearch,
            assistant.mcpServers.map { it.toString() }.sorted(), assistant.localTools,
            cli?.configValues?.toSortedMap(), cli?.profileMode, cli?.permissionMode, specialist?.executionRevision,
            boardRole?.executionRevision.takeIf { board != null }, JsonInstant.encodeToString(CollaborationConfig.serializer(), config.executionSettings()),
        ).joinToString("") { it?.toString()?.let { value -> "${value.length}:$value" } ?: "-" })

    fun isContinuationOf(earlier: CompanionRoute): Boolean =
        identity == earlier.identity && board?.locked == earlier.board?.locked &&
            board?.settings == earlier.board?.settings && path.take(earlier.path.size) == earlier.path

    fun changesRole(last: StewardFeed.Flags?): Boolean =
        last != null && (last.mode != mode || last.specialistId != specialistId)

    companion object {
        const val INBOX_PREVIEW_CHARS = 640

        fun materialInput(row: BoardStewardInboxEntity): String? {
            if (row.source != CompanionEngine.Source.DIRECT_ROUTE.name || row.target == null) return null
            return runCatching {
                (JsonInstant.parseToJsonElement(row.target).jsonObject["materialInput"] as? JsonPrimitive)?.content
            }.getOrNull()
        }

        fun withMaterialInput(target: String, versionId: String): String =
            JsonObject(JsonInstant.parseToJsonElement(target).jsonObject + ("materialInput" to JsonPrimitive(versionId))).toString()

        fun materialBudget(row: BoardStewardInboxEntity): MaterialBudget? {
            if (row.source != CompanionEngine.Source.DIRECT_ROUTE.name || row.target == null) return null
            return runCatching {
                JsonInstant.parseToJsonElement(row.target).jsonObject["materialBudget"]?.let {
                    JsonInstant.decodeFromJsonElement(MaterialBudget.serializer(), it)
                }
            }.getOrNull()
        }

        private fun digest(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).toHexString()

        private fun StewardFeed.FedMessage.fingerprintLine() = "$id:$hash"

        fun fingerprint(path: List<StewardFeed.FedMessage>) = digest(path.joinToString("\n") { it.fingerprintLine() })
    }
}

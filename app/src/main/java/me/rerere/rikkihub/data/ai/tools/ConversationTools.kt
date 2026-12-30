package me.rerere.rikkihub.data.ai.tools

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolConcurrency
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.AgyWorkspaceBinding
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.cli.obj
import me.rerere.rikkihub.data.cli.str
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.db.fts.MessageSearchResult
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.effectiveWorkspaceBindingId
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.service.effectiveHistory
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.utils.JsonInstantPretty
import me.rerere.rikkihub.utils.toLocalDate
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.uuid.Uuid

internal class ConversationToolHistory(val prefix: Conversation) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ConversationToolHistory>
}

internal suspend fun Conversation.toolHistory(): List<UIMessage> {
    val prefix = currentCoroutineContext()[ConversationToolHistory]?.prefix?.takeIf { it.id == id }
        ?: return effectiveHistory()
    if (prefix.assistantId != assistantId || prefix.generation != generation || prefix.replyEpoch != replyEpoch) return emptyList()
    val selected = messageNodes.mapTo(hashSetOf()) { it.currentMessage.id }
    return prefix.effectiveHistory().filter { it.id in selected }
}

private const val FORK_RECEIPT = "fork_tool_receipt"

private fun UIMessagePart.Tool.confirmedFileResult() =
    toolName in setOf("acp_read_file", "acp_write_file", "acp_edit_file") && toolCallId.isNotBlank() &&
        isExecuted && approvalState !is ToolApprovalState.Denied && approvalState !is ToolApprovalState.Pending &&
        AcpParts.status(this) == "completed" && !AcpParts.hasPlaceholderOutput(this)

// Binds an immutable historical result to a single child and slot. It confers no tool or file access.
private fun UIMessage.receiptDigest(
    owner: Uuid, assistant: Uuid, binding: String?, settings: Settings, slot: Int, tool: UIMessagePart.Tool, source: String, generation: Long,
): String = CliPrompts.hash(JsonInstant.encodeToString(listOf(
    owner.toString(), assistant.toString(), binding, settings.agyAuthGeneration,
    source, generation.toString(), cliToolScope, id.toString(), slot.toString(), tool.toolCallId, tool.toolName,
    tool.input, tool.metadata?.obj(AcpParts.META_KEY)?.toString(), JsonInstant.encodeToString(tool.output),
)))

private fun UIMessage.receiptOwner(
    chat: Conversation, settings: Settings, slot: Int, tool: UIMessagePart.Tool,
): Pair<Uuid, Long>? {
    val saved = tool.metadata?.obj(FORK_RECEIPT) ?: return null
    val source = saved.str("source")?.let(Uuid::parseOrNull) ?: return null
    val generation = (saved["generation"] as? JsonPrimitive)?.longOrNull ?: return null
    val binding = chat.effectiveWorkspaceBindingId(settings)
    if (saved.str("digest") != receiptDigest(chat.id, chat.assistantId, binding, settings, slot, tool, source.toString(), generation)) return null
    return source to generation
}

internal fun UIMessage.withForkToolReceipts(
    original: UIMessage, source: Conversation, childId: Uuid, settings: Settings,
    childBinding: String? = source.effectiveWorkspaceBindingId(settings),
): UIMessage {
    val cli = source.cliSession ?: return this
    val sourceBinding = source.effectiveWorkspaceBindingId(settings)
    if (cli.agentId != CliAgent.AGY || cliToolScope == null || id != original.id || cliToolScope != original.cliToolScope ||
        AgyWorkspaceBinding.managedLoginChanged(cli.agyLoginSource, settings) ||
        cli.agyBindingId?.let { it != sourceBinding } == true
    ) return this
    val copied = parts.mapIndexed { index, part ->
        if (part !is UIMessagePart.Tool || !part.confirmedFileResult()) return@mapIndexed part
        val before = original.parts.getOrNull(index) as? UIMessagePart.Tool ?: return@mapIndexed part
        if (!before.confirmedFileResult() || before.toolCallId != part.toolCallId || before.toolName != part.toolName ||
            before.input != part.input
        ) return@mapIndexed part
        val (owner, generation) = if (FORK_RECEIPT in before.metadata.orEmpty()) {
            original.receiptOwner(source, settings, index, before) ?: return@mapIndexed part
        } else source.id to source.generation
        val receipt = buildJsonObject {
            put("source", owner.toString())
            put("generation", generation)
            put("digest", receiptDigest(childId, source.assistantId, childBinding, settings, index, part, owner.toString(), generation))
        }
        part.copy(metadata = JsonObject(part.metadata.orEmpty() + (FORK_RECEIPT to receipt)))
    }
    return if (parts == copied) this else copy(parts = copied)
}

internal fun Conversation.forkResultReader(
    settings: Settings, toolScope: String?, scope: (Conversation) -> String,
): (UIMessage, Int) -> Boolean {
    val origins = mutableMapOf<Pair<Uuid, Long>, String>()
    return read@{ message, index ->
        if (toolScope == null || message.cliToolScope == null) return@read false
        if (message.cliToolScope == toolScope) return@read true
        val tool = message.parts.getOrNull(index) as? UIMessagePart.Tool ?: return@read false
        if (!tool.confirmedFileResult()) return@read false
        val slots = message.sourceSlots
        val slot = if (slots == null) index else slots.getOrNull(index) ?: return@read false
        val owner = message.receiptOwner(this, settings, slot, tool) ?: return@read false
        message.cliToolScope == origins.getOrPut(owner) { scope(copy(id = owner.first, generation = owner.second)) }
    }
}

private suspend fun ConversationRepository.searchHistory(
    query: String, limit: Int, assistants: Set<Uuid>,
): List<MessageSearchResult> {
    if (assistants.isEmpty()) return emptyList()
    val prefix = currentCoroutineContext()[ConversationToolHistory]?.prefix
    val matches = mutableListOf<MessageSearchResult>()
    var offset = 0
    while (matches.size < limit) {
        val page = searchMessagesOfAssistants(query, assistants, offset)
        if (page.isEmpty()) break
        matches += modelSearchHits(page, query, prefix, assistants)
        offset += page.size
    }
    return matches.take(limit)
}

/**
 * Tools that let the assistant query the user's past conversations on demand, instead of
 * statically injecting recent chats into the system prompt (which would break prompt caching).
 */
fun createConversationTools(
    conversationRepo: ConversationRepository,
    assistantId: Uuid,
): List<Tool> = listOf(
    Tool(
        name = BuiltinToolIds.RECENT_CHATS,
        description = BuiltinToolCatalog.require(BuiltinToolIds.RECENT_CHATS).defaultDescription,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("limit", buildJsonObject {
                        put("type", "integer")
                        put(
                            "description",
                            "Maximum number of recent conversations to return (default: 10, max: 30)"
                        )
                    })
                }
            )
        },
        execute = {
            val limit = (it.jsonObject["limit"]?.jsonPrimitive?.intOrNull ?: 10).coerceIn(1, 30)
            val recent = conversationRepo.getRecentConversationSummaries(
                assistantId = assistantId,
                limit = limit,
            )
            val payload = buildJsonArray {
                recent.forEach { conversation ->
                    add(buildJsonObject {
                        put("id", conversation.id.toString())
                        put("title", conversation.title.ifBlank { "Untitled" })
                        put("last_chat", conversation.updateAt.toLocalDate())
                    })
                }
            }
            listOf(UIMessagePart.Text(JsonInstantPretty.encodeToString(payload)))
        }
    ),
    // 和 recent_chats 一样只查当前助手的对话，防止跨助手泄漏隐私或串库 (#2372)
    conversationSearchTool { query, limit ->
        conversationRepo.searchHistory(query, limit, setOf(assistantId))
    },
)

private fun conversationSearchTool(
    search: suspend (query: String, limit: Int) -> List<MessageSearchResult>,
) = Tool(
    name = BuiltinToolIds.CONVERSATION_SEARCH,
    description = BuiltinToolCatalog.require(BuiltinToolIds.CONVERSATION_SEARCH).defaultDescription,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "Keywords to search for in past conversation messages")
                })
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put(
                        "description",
                        "Maximum number of results to return (default: 15, max: 50)"
                    )
                })
            },
            required = listOf("query")
        )
    },
    execute = {
        val query = it.jsonObject["query"]?.jsonPrimitive?.contentOrNull
            ?: error("query is required")
        val limit = (it.jsonObject["limit"]?.jsonPrimitive?.intOrNull ?: 15).coerceIn(1, 50)
        val results = search(query, limit)
        val payload = buildJsonArray {
            results.forEach { result ->
                add(buildJsonObject {
                    put("conversation_id", result.conversationId)
                    put("title", result.title.ifBlank { "Untitled" })
                    put("snippet", result.snippet)
                    put("date", result.updateAt.toLocalDate())
                })
            }
        }
        listOf(UIMessagePart.Text(JsonInstantPretty.encodeToString(payload)))
    }
)

private const val READ_DEFAULT_LIMIT = 20
private const val READ_MAX_LIMIT = 40
private const val READ_MESSAGE_LENGTH = 12_000

/** 后台记忆整理专用的读对话工具名（不进内置工具目录，不能改名） */
const val CONVERSATION_READ_TOOL = "conversation_read"

/**
 * 后台记忆整理只能读取属于 [assistantIds] 的对话，包括这些助手的 CLI 会话。
 */
fun createMemoryConversationTools(
    conversationRepo: ConversationRepository,
    assistantIds: Set<Uuid>,
): List<Tool> = createMemoryConversationTools(
    searchMessages = { query, ids -> conversationRepo.searchHistory(query, 50, ids) },
    getConversationById = { conversationRepo.getConversationById(it, seedBaseline = false) },
    conversationOwners = { ids ->
        conversationRepo.getActiveConversationSummaries(ids.map { it.toString() }).values
            .associate { Uuid.parse(it.id) to Uuid.parse(it.assistantId) }
    },
    assistantIds = assistantIds,
)

internal fun createMemoryConversationTools(
    searchMessages: suspend (query: String, assistantIds: Set<Uuid>) -> List<MessageSearchResult>,
    getConversationById: suspend (Uuid) -> Conversation?,
    assistantIds: Set<Uuid>,
    conversationOwners: suspend (Set<Uuid>) -> Map<Uuid, Uuid?> = { ids ->
        ids.associateWith { getConversationById(it)?.assistantId }
    },
): List<Tool> = listOf(
    conversationSearchTool { query, limit ->
        val hits = searchMessages(query, assistantIds)
        val owners = conversationOwners(hits.mapNotNullTo(mutableSetOf()) { Uuid.parseOrNull(it.conversationId) })
        hits.asSequence()
            .filter { owners[Uuid.parseOrNull(it.conversationId)] in assistantIds }
            .take(limit)
            .toList()
    },
    Tool(
        name = CONVERSATION_READ_TOOL,
        description = """
            Read the messages of one conversation in full, by position.
            Use it when a message you were given was cut off, or a search snippet needs its surrounding context.
            Positions are the #numbers shown next to each message.
        """.trimIndent(),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("conversation_id", buildJsonObject {
                        put("type", "string")
                        put("description", "Id of the conversation")
                    })
                    put("offset", buildJsonObject {
                        put("type", "integer")
                        put("description", "Position of the first message to return (default: 0)")
                    })
                    put("limit", buildJsonObject {
                        put("type", "integer")
                        put(
                            "description",
                            "Maximum number of messages to return (default: $READ_DEFAULT_LIMIT, max: $READ_MAX_LIMIT)"
                        )
                    })
                },
                required = listOf("conversation_id")
            )
        },
        concurrency = ToolConcurrency.Parallel,
        execute = {
            val args = it.jsonObject
            val conversation = args["conversation_id"]?.jsonPrimitive?.contentOrNull
                ?.let { id -> runCatching { Uuid.parse(id) }.getOrNull() }
                ?.let { id -> getConversationById(id) }
                ?.takeIf { conversation -> conversation.assistantId in assistantIds }
                ?: error("conversation not found")
            val offset = (args["offset"]?.jsonPrimitive?.intOrNull ?: 0).coerceAtLeast(0)
            val limit = (args["limit"]?.jsonPrimitive?.intOrNull ?: READ_DEFAULT_LIMIT).coerceIn(1, READ_MAX_LIMIT)
            val messages = conversation.toolHistory().filter { it.role == MessageRole.USER || it.role == MessageRole.ASSISTANT }
            val payload = buildJsonObject {
                put("title", conversation.title.ifBlank { "Untitled" })
                put("total", messages.size)
                put("messages", buildJsonArray {
                    messages.asSequence().drop(offset).take(limit).forEachIndexed { index, message ->
                        add(buildJsonObject {
                            put("position", offset + index)
                            put("role", message.role.name)
                            put("date", message.createdAt.date.toString())
                            put("text", message.toText().take(READ_MESSAGE_LENGTH))
                        })
                    }
                })
            }
            listOf(UIMessagePart.Text(payload.toString()))
        }
    ),
)

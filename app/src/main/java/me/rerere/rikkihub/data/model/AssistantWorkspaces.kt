package me.rerere.rikkihub.data.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.utils.JsonInstant
import kotlin.uuid.Uuid

/** 助手绑定的完整有序工作区列表（主工作区固定在前，按 UUID 去重）。 */
val Assistant.workspaceIds: List<Uuid>
    get() = when {
        workspaceId == null && extraWorkspaceIds.isEmpty() -> emptyList()
        extraWorkspaceIds.isEmpty() -> listOf(workspaceId!!)
        else -> (listOfNotNull(workspaceId) + extraWorkspaceIds).distinct()
    }

/**
 * 更新助手的有序工作区列表：主工作区实际变化时重置默认 CLI 与子代理继承；
 * 仅附加工作区变化时保留主区相关 CLI/子代理配置。
 */
fun Assistant.withWorkspaceIds(ids: List<Uuid>): Assistant {
    val normalized = ids.distinct()
    val newPrimary = normalized.firstOrNull()
    val newExtras = if (normalized.size > 1) normalized.drop(1) else emptyList()
    if (newPrimary == workspaceId && newExtras == extraWorkspaceIds) return this
    if (newPrimary == workspaceId) {
        return copy(extraWorkspaceIds = newExtras)
    }
    return copy(
        workspaceId = newPrimary,
        extraWorkspaceIds = newExtras,
        subagents = subagents.copy(
            legacyWorkspaceId = null,
            genericDefaults = subagents.genericDefaults.takeUnless { subagents.followWorkspaceDefaults },
            followWorkspaceDefaults = false,
            revision = subagents.revision + 1,
        ),
        defaultCliAgentId = null,
        defaultCliPermissionMode = null,
    )
}

/** 解除指定工作区；解除主工作区时由下一个已绑定工作区顺位接替。 */
fun Assistant.withoutWorkspace(id: Uuid): Assistant {
    val current = workspaceIds
    if (id !in current) return this
    return withWorkspaceIds(current.filterNot { it == id })
}

/** 按当前助手有序绑定列表取出对应的工作区实体（跳过尚未加载或已缺失的项）。 */
fun Assistant.boundWorkspaces(workspaces: List<WorkspaceEntity>): List<WorkspaceEntity> {
    val ids = workspaceIds
    if (ids.isEmpty()) return emptyList()
    val byId = workspaces.associateBy { it.id }
    return ids.mapNotNull { byId[it.toString()] }
}

/** 按规则规范化（最多 1 个本地置首 + 其余远程保序）并写回助手。 */
fun Assistant.withBoundWorkspaces(workspaces: List<WorkspaceEntity>): Assistant {
    val (remotes, locals) = workspaces.partition { it.remoteEnabled }
    val normalized = (locals.take(1) + remotes).mapNotNull { runCatching { Uuid.parse(it.id) }.getOrNull() }.distinct()
    return withWorkspaceIds(normalized)
}

/** 规范化结果：包含规范化后的有序 ID 列表与因重复本地被移除的附加工作区 ID。 */
data class NormalizedWorkspaceIds(
    val ids: List<Uuid>,
    val removedExtraLocalIds: List<Uuid>,
)

/**
 * 规范化有序工作区 ID 列表：
 * - 按完整 UUID 去重；
 * - 已知本地工作区最多保留首个并固定置顶为主工作区，其余本地工作区记入 [NormalizedWorkspaceIds.removedExtraLocalIds]；
 * - 远程工作区（及 [preserveUnknown] 为 true 时的未知/离线项）保持原相对顺序；
 * - 无本地工作区时首个远程工作区为主工作区。
 */
fun normalizeWorkspaceIdsWithReport(
    ids: List<Uuid>,
    workspacesById: Map<String, WorkspaceEntity>,
    preserveUnknown: Boolean = true,
): NormalizedWorkspaceIds {
    val distinctIds = ids.distinct()
    if (distinctIds.isEmpty()) return NormalizedWorkspaceIds(emptyList(), emptyList())
    var firstLocal: Uuid? = null
    val removedExtraLocals = mutableListOf<Uuid>()
    val others = mutableListOf<Uuid>()
    for (id in distinctIds) {
        val entity = workspacesById[id.toString()]
        when {
            entity == null -> if (preserveUnknown) others += id
            !entity.remoteEnabled -> {
                if (firstLocal == null) firstLocal = id
                else removedExtraLocals += id
            }
            else -> others += id
        }
    }
    val result = if (firstLocal != null) listOf(firstLocal) + others else others
    return NormalizedWorkspaceIds(result, removedExtraLocals)
}

fun normalizeWorkspaceIds(
    ids: List<Uuid>,
    workspaces: Collection<WorkspaceEntity>,
    preserveUnknown: Boolean = true,
): List<Uuid> = normalizeWorkspaceIdsWithReport(
    ids = ids,
    workspacesById = workspaces.associateBy { it.id },
    preserveUnknown = preserveUnknown,
).ids

/**
 * 会话级工作区绑定状态：
 * - [Unlocked]：开锁，始终跟随助手最新绑定；`changeId != null` 表示曾显式解锁（换号防止锁→解锁后旧请求重放）。
 * - [Locked]：闭锁，固定本会话有序工作区列表；`ids = emptyList()` 表示明确锁定为空，既不继承助手也不借用共享 CLI 主机。
 * - [Corrupted]：持久化列非空但无法按合法结构解析；必须原样回写 [rawJson]，停用工作区能力且绝不降级为开锁串读助手工作区。
 */
@Serializable(with = ChatWorkspaceSelectionSerializer::class)
sealed interface ChatWorkspaceSelection {
    data class Unlocked(val changeId: Uuid? = null) : ChatWorkspaceSelection
    data class Locked(val changeId: Uuid, val ids: List<Uuid>) : ChatWorkspaceSelection
    data class Corrupted(val rawJson: String) : ChatWorkspaceSelection

    val isLocked: Boolean
        get() = this is Locked || this is Corrupted

    val isCorrupted: Boolean
        get() = this is Corrupted

    val isUnlocked: Boolean
        get() = this is Unlocked

    val changeIdOrNull: Uuid?
        get() = when (this) {
            is Unlocked -> changeId
            is Locked -> changeId
            is Corrupted -> null
        }

    val lockedIdsOrNull: List<Uuid>?
        get() = (this as? Locked)?.ids
}

@Serializable
private data class StoredChatWorkspaceSelection(
    val changeId: Uuid,
    val ids: List<Uuid>? = null,
)

/** 编解码 `conversationentity.workspace_selection` 可空文本列。 */
internal fun encodeWorkspaceSelectionColumn(selection: ChatWorkspaceSelection): String? = when (selection) {
    is ChatWorkspaceSelection.Unlocked -> selection.changeId?.let {
        JsonInstant.encodeToString(StoredChatWorkspaceSelection.serializer(), StoredChatWorkspaceSelection(it, null))
    }
    is ChatWorkspaceSelection.Locked -> JsonInstant.encodeToString(
        StoredChatWorkspaceSelection.serializer(),
        StoredChatWorkspaceSelection(selection.changeId, selection.ids.distinct()),
    )
    is ChatWorkspaceSelection.Corrupted -> selection.rawJson
}

internal fun decodeWorkspaceSelectionColumn(raw: String?): ChatWorkspaceSelection {
    if (raw == null) return ChatWorkspaceSelection.Unlocked()
    return try {
        val element = JsonInstant.parseToJsonElement(raw)
        val obj = element as? JsonObject ?: return ChatWorkspaceSelection.Corrupted(raw)
        val changeIdPrim = obj["changeId"] as? JsonPrimitive ?: return ChatWorkspaceSelection.Corrupted(raw)
        if (!changeIdPrim.isString) return ChatWorkspaceSelection.Corrupted(raw)
        val changeId = Uuid.parse(changeIdPrim.content)
        if ("ids" !in obj) return ChatWorkspaceSelection.Corrupted(raw)
        when (val idsEl = obj["ids"]) {
            is JsonNull -> ChatWorkspaceSelection.Unlocked(changeId)
            is JsonArray -> {
                val ids = buildList(idsEl.size) {
                    for (item in idsEl) {
                        val prim = item as? JsonPrimitive ?: return ChatWorkspaceSelection.Corrupted(raw)
                        if (!prim.isString) return ChatWorkspaceSelection.Corrupted(raw)
                        add(Uuid.parse(prim.content))
                    }
                }.distinct()
                ChatWorkspaceSelection.Locked(changeId, ids)
            }
            else -> ChatWorkspaceSelection.Corrupted(raw)
        }
    } catch (_: Exception) {
        ChatWorkspaceSelection.Corrupted(raw)
    }
}

object ChatWorkspaceSelectionSerializer : KSerializer<ChatWorkspaceSelection> {
    override val descriptor: SerialDescriptor = JsonElement.serializer().descriptor

    override fun serialize(encoder: Encoder, value: ChatWorkspaceSelection) {
        val jsonEncoder = encoder as? JsonEncoder
        if (jsonEncoder == null) {
            encoder.encodeString(encodeWorkspaceSelectionColumn(value).orEmpty())
            return
        }
        val element: JsonElement = when (value) {
            is ChatWorkspaceSelection.Unlocked -> {
                if (value.changeId == null) JsonNull
                else buildJsonObject {
                    put("changeId", value.changeId.toString())
                    put("ids", JsonNull)
                }
            }
            is ChatWorkspaceSelection.Locked -> buildJsonObject {
                put("changeId", value.changeId.toString())
                put("ids", buildJsonArray { value.ids.distinct().forEach { add(JsonPrimitive(it.toString())) } })
            }
            is ChatWorkspaceSelection.Corrupted -> buildJsonObject {
                put("corruptedRaw", value.rawJson)
            }
        }
        jsonEncoder.encodeJsonElement(element)
    }

    override fun deserialize(decoder: Decoder): ChatWorkspaceSelection {
        val jsonDecoder = decoder as? JsonDecoder
            ?: return decodeWorkspaceSelectionColumn(decoder.decodeString().ifEmpty { null })
        val element = jsonDecoder.decodeJsonElement()
        if (element is JsonNull) return ChatWorkspaceSelection.Unlocked()
        val obj = element as? JsonObject ?: return ChatWorkspaceSelection.Corrupted(element.toString())
        val corruptedRaw = (obj["corruptedRaw"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (corruptedRaw != null) return ChatWorkspaceSelection.Corrupted(corruptedRaw)
        return decodeWorkspaceSelectionColumn(element.toString())
    }
}

/** 唯一事实来源：计算会话当前有效有序工作区列表（主区在前，附加区保序）。 */
fun Conversation.effectiveWorkspaceIds(settings: Settings): List<Uuid> = when (val sel = workspaceSelection) {
    is ChatWorkspaceSelection.Unlocked -> settings.getAssistantById(assistantId)?.workspaceIds.orEmpty()
    is ChatWorkspaceSelection.Locked -> sel.ids.distinct()
    is ChatWorkspaceSelection.Corrupted -> emptyList()
}

/** 唯一事实来源：会话当前有效主工作区 ID。 */
fun Conversation.effectivePrimaryWorkspaceId(settings: Settings): Uuid? =
    effectiveWorkspaceIds(settings).firstOrNull()

/** 唯一事实来源：会话当前有效附加工作区 ID 列表。 */
fun Conversation.effectiveExtraWorkspaceIds(settings: Settings): List<Uuid> {
    val ids = effectiveWorkspaceIds(settings)
    return if (ids.size > 1) ids.drop(1) else emptyList()
}

/**
 * 唯一事实来源：会话当前有效工作区绑定号。
 * - 从未锁过的会话沿用助手绑定号（保持既有单区/历史行为完全一致）；
 * - 显式解锁的会话组合 `changeId` 与助手绑定号，防止锁→解锁后旧请求重放；
 * - 闭锁会话使用独立 `lock:<changeId>`，与助手绑定号彻底隔离；
 * - 损坏态使用 `corrupted:<hash>`，绝不匹配任何合法绑定号。
 */
fun Conversation.effectiveWorkspaceBindingId(settings: Settings): String? {
    settings.getAssistantById(assistantId) ?: return null
    return when (val sel = workspaceSelection) {
        is ChatWorkspaceSelection.Unlocked -> {
            val assistantBinding = settings.workspaceBinding(assistantId)
            if (sel.changeId == null) assistantBinding else "unlock:${sel.changeId}:$assistantBinding"
        }
        is ChatWorkspaceSelection.Locked -> "lock:${sel.changeId}"
        is ChatWorkspaceSelection.Corrupted -> "corrupted:${CliPrompts.hash(sel.rawJson)}"
    }
}

val Conversation.isWorkspaceLocked: Boolean
    get() = workspaceSelection.isLocked

val Conversation.isWorkspaceSelectionCorrupted: Boolean
    get() = workspaceSelection.isCorrupted

/** 是否明确锁定为空（含损坏态）：禁止继承助手工作区，也禁止借用全局共享 CLI 主机。 */
val Conversation.isLockedToEmptyWorkspace: Boolean
    get() = when (val sel = workspaceSelection) {
        is ChatWorkspaceSelection.Unlocked -> false
        is ChatWorkspaceSelection.Locked -> sel.ids.isEmpty()
        is ChatWorkspaceSelection.Corrupted -> true
    }

/**
 * 派生本轮请求/工具/CLI 使用的瞬时助手副本（绝不回存到 SettingsStore）：
 * - 开锁：直接返回原助手；
 * - 闭锁：将有效有序列表套到副本上（主区不同时自动清空旧 CLI 默认与子代理继承）；
 * - 损坏态：返回清空工作区列表的副本。
 */
fun Conversation.effectiveAssistant(settings: Settings): Assistant? {
    val assistant = settings.getAssistantById(assistantId) ?: return null
    return when (val sel = workspaceSelection) {
        is ChatWorkspaceSelection.Unlocked -> assistant
        is ChatWorkspaceSelection.Locked -> assistant.withWorkspaceIds(sel.ids)
        is ChatWorkspaceSelection.Corrupted -> assistant.withWorkspaceIds(emptyList())
    }
}

/** Room 事务内对闭锁会话执行删除清理或 SSH→本地规范化后的变更记录，供内存会话与缓存保活同步。 */
internal data class LockedWorkspaceMutation(
    val conversationId: Uuid,
    val primaryChanged: Boolean,
    val nextSelection: ChatWorkspaceSelection.Locked,
    val nextWorkspaceCwd: String?,
    val nextWorkspaceCwdScoped: Boolean,
    val nextCliSession: ConversationCliSession?,
    val nextRevision: Long,
    val isActiveRow: Boolean,
    val removedExtraLocalIds: List<Uuid> = emptyList(),
)

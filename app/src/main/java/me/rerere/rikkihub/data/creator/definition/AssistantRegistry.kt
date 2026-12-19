package me.rerere.rikkihub.data.creator.definition

import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Assistant
import kotlin.uuid.Uuid

/**
 * 保留助手 ID 被管理链（提案）当作普通对象引用。
 * 只声明"保留不可用"，不透露任何创造 schema 细节。
 */
class ReservedAssistantIdException(
    val id: Uuid,
) : IllegalStateException("Assistant id $id is reserved and cannot be managed as an ordinary assistant")

/** 旧助手已删除，保留其 ID 防止导入或管理操作重新创建它。 */
class AssistantRegistry {

    companion object {
        /** 全部保留助手 ID。当前仅创造助手；新增保留身份在此登记。 */
        val RESERVED_ASSISTANT_IDS: Set<Uuid> = setOf(CreatorAssistantDefinition.ID)

        fun isReservedAssistantId(id: Uuid): Boolean = id in RESERVED_ASSISTANT_IDS

        fun isReservedAssistantId(id: String): Boolean =
            runCatching { Uuid.parse(id) }.getOrNull()?.let { isReservedAssistantId(it) } == true
    }

    /** 管理链的统一拒绝点：保留 ID 不能作为提案目标。 */
    fun requireOrdinaryAssistantId(id: Uuid) {
        if (isReservedAssistantId(id)) throw ReservedAssistantIdException(id)
    }

    /** 管理链可见的助手（剔除保留 ID；幂等、纯函数）。 */
    fun sanitizeOrdinaryAssistants(assistants: List<Assistant>): List<Assistant> =
        assistants.filterNot { isReservedAssistantId(it.id) }

    fun sanitizeOrdinaryAssistants(settings: Settings): Settings =
        settings.copy(assistants = sanitizeOrdinaryAssistants(settings.assistants))

    /** 按 ID 解析管理链可见的助手；保留 ID/未知 ID → null。 */
    fun resolveOrdinaryAssistant(settings: Settings, id: Uuid): Assistant? {
        if (isReservedAssistantId(id)) return null
        return sanitizeOrdinaryAssistants(settings.assistants).find { it.id == id }
    }
}

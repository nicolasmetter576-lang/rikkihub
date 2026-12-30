package me.rerere.rikkihub.data.ai.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.utils.JsonInstant

object WorkspaceToolEnablement {
    val discoveryIds = setOf(BuiltinToolIds.WORKSPACE_LIST_FILES, BuiltinToolIds.WORKSPACE_SEARCH)
    val backgroundShellIds = setOf(BuiltinToolIds.WORKSPACE_SHELL_OUTPUT, BuiltinToolIds.WORKSPACE_SHELL_KILL)
    val actionIds get() = configurableIds + discoveryIds + backgroundShellIds
    fun actionsFor(mode: WorkspaceMode): List<String> = idsFor(mode).let { ids ->
        buildList {
            addAll(ids)
            if (BuiltinToolIds.WORKSPACE_READ_FILE in ids) addAll(discoveryIds)
            if (BuiltinToolIds.WORKSPACE_SHELL in ids) addAll(backgroundShellIds)
        }
    }

    fun settingId(id: String): String = when (id) {
        in discoveryIds -> BuiltinToolIds.WORKSPACE_READ_FILE
        in backgroundShellIds -> BuiltinToolIds.WORKSPACE_SHELL
        else -> id
    }


    /**
     * 可配置的稳定 ID, 按模式区分:
     * - 普通模式: workspace_read_file / workspace_write_file / workspace_edit_file /
     *   workspace_shell / subagent
     */
    val normalIds: List<String> = listOf(
        BuiltinToolIds.WORKSPACE_READ_FILE,
        BuiltinToolIds.WORKSPACE_WRITE_FILE,
        BuiltinToolIds.WORKSPACE_EDIT_FILE,
        BuiltinToolIds.WORKSPACE_SHELL,
        BuiltinToolIds.SUBAGENT,
    )

    val freehandIds: List<String> = listOf(BuiltinToolIds.BASH)

    /** 各模式的并集; 写入校验用 */
    val configurableIds: Set<String> = (normalIds + freehandIds).toSet()

    /** 按工作区模式给出可配置 ID 列表 */
    fun idsFor(mode: WorkspaceMode): List<String> = when (mode) {
        WorkspaceMode.NORMAL -> normalIds
        WorkspaceMode.FREEHAND -> freehandIds
    }

    // Read each field independently. Keep unknown extensions in storage when a visible switch changes.
    fun parse(json: String?, invalidValue: Boolean = false): Map<String, Boolean> {
        val raw = JsonInstant.parseToJsonElement(requireNotNull(json)) as? JsonObject
            ?: throw IllegalArgumentException("Workspace tool settings must be a JSON object")
        return raw.filterKeys { it in configurableIds }.mapValues { (_, value) ->
            (value as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: invalidValue
        }
    }

    fun tryParse(json: String?): Map<String, Boolean>? = runCatching { parse(json) }.getOrNull()

    fun mergedJson(existingJson: String, patch: Map<String, Boolean>): String {
        patch.keys.forEach { id -> require(id in configurableIds) { "Unknown workspace tool id: $id" } }
        val original = JsonInstant.parseToJsonElement(existingJson) as? JsonObject
            ?: throw IllegalArgumentException("Workspace tool settings must be a JSON object")
        return JsonObject(original + patch.mapValues { JsonPrimitive(it.value) }).toString()
    }

    /** Reset known switches while leaving settings owned by extensions untouched. */
    fun validatedJson(overrides: Map<String, Boolean>, existingJson: String? = null): String {
        overrides.keys.forEach { id ->
            require(id in configurableIds) { "Unknown workspace tool id: $id" }
        }
        val prior = existingJson?.let { runCatching { JsonInstant.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        return JsonObject((prior.orEmpty() - configurableIds) + overrides.mapValues { JsonPrimitive(it.value) }).toString()
    }
}

/** 该工具的启用状态: 缺键启用, 显式 false 禁用; [toolId] 应为可配置稳定 ID */
fun Map<String, Boolean>.toolEnabled(toolId: String): Boolean = this[WorkspaceToolEnablement.settingId(toolId)] ?: true

/**
 * 工作区实体维度的判定入口.
 * - [toolId] 不是可配置稳定 ID → false (不认识的工具不会由此放行);
 * - 配置损坏 → false (fail-closed, 调用方据此报错/拒绝);
 * - 缺键 → true, 显式 false → false.
 * T1 执行守卫应使用此入口, 不要自行 runCatching 放行.
 */
fun WorkspaceEntity.isToolEnabled(toolId: String): Boolean {
    if (toolId !in WorkspaceToolEnablement.actionIds) return false
    if (mode == WorkspaceMode.FREEHAND) return toolId == BuiltinToolIds.BASH && isFreehandCommandEnabled()
    return WorkspaceToolEnablement.tryParse(toolEnablement)?.toolEnabled(toolId) ?: false
}

fun WorkspaceEntity.isFreehandCommandEnabled(): Boolean {
    val parsed = WorkspaceToolEnablement.tryParse(toolEnablement) ?: return false
    return parsed.toolEnabled(BuiltinToolIds.BASH) && parsed.toolEnabled(BuiltinToolIds.WORKSPACE_SHELL)
}

/** 严格解码实体上的配置; 损坏抛 [IllegalArgumentException] */
fun WorkspaceEntity.toolEnablementOverrides(): Map<String, Boolean> =
    WorkspaceToolEnablement.parse(toolEnablement)

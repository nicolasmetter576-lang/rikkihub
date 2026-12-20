package me.rerere.rikkihub.service

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.CodemodeMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.rikkihub.data.ai.COLLABORATION_GRANT
import me.rerere.rikkihub.data.ai.tools.BuiltinToolCatalog
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.ToolOverride
import me.rerere.rikkihub.data.ai.tools.WORKSPACE_TOOL_IDENTITY
import me.rerere.rikkihub.data.ai.tools.issuedWorkspaceIdentity
import me.rerere.rikkihub.data.ai.tools.WorkspaceGateToolRunner
import me.rerere.rikkihub.data.ai.tools.toolImplementationId
import me.rerere.rikkihub.data.ai.tools.workspaceToolIdentity
import me.rerere.rikkihub.data.ai.tools.wireName
import me.rerere.rikkihub.data.ai.tools.WorkspaceToolEnablement
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPresets
import me.rerere.rikkihub.data.ai.tools.subagentString
import me.rerere.rikkihub.data.ai.tools.declaredWorkspaceToolIds
import me.rerere.rikkihub.data.ai.tools.forbiddenWorkspaceToolNames
import me.rerere.rikkihub.data.ai.tools.resolvedName
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.specialistDispatch
import me.rerere.rikkihub.data.model.allowsGenericSubagent

/**
 * pending 清理纯逻辑：会话树里「未开始/未执行」的工作区工具调用
 * 按当前真实状态精确复核，不可用的写非空 unavailable 输出解除阻塞。
 *
 * 本文件不依赖 Android/协程/DB，可纯 JVM 单测。与 GenerationLoop 执行侧
 * 的分工：loop 负责在途取消（outcome_unknown）与准入拒绝（unavailable）的
 * 实时产出；这里负责 gate 事件之后、会话历史里残留的 `!isExecuted` part
 * （Pending 审批/被中断的 Auto），且**只动未完成 part**——已完成历史
 * 与整消息一律不改不删。
 *
 * 输出词表与守卫/loop 对齐：status="unavailable"（未开始，零执行），
 * 供 hasUnexecutedOutcome 统计剔除；已开始（有 startedAt）的写 "outcome_unknown"；
 * 不冒充成功，不伪造执行结果。
 */

enum class WorkspacePendingToolStatus {
    /** 仍是当前可用的工作区调用或非工作区调用可放行——保持未执行待恢复。 */
    READY,

    /** 已不可用：禁用/归属无效/撞名——写非空 unavailable 输出。 */
    UNAVAILABLE,

    /** 与工作区无关的普通工具 part：清理完全不干预。 */
    NOT_WORKSPACE,
}

data class WorkspacePendingToolResolution(
    val status: WorkspacePendingToolStatus,
    /** 机器可读原因（守卫 reason / 自定义词），进输出 JSON。 */
    val reason: String? = null,
)

/**
 * part 粒度的判定口。非 suspend、纯内存——会话态更新在 `state.update` 的
 * CAS 循环里可重放，实现必须无副作用且幂等。
 *
 * @param hostMessageId 宿主 `UIMessage.id`
 */
fun interface WorkspacePendingToolJudge {
    fun resolve(
        part: UIMessagePart.Tool,
        hostMessageId: String,
    ): WorkspacePendingToolResolution
}

data class WorkspacePendingToolPatchResult(
    val conversation: Conversation,
    /** 被写成 unavailable / outcome_unknown 的 part 数 */
    val patchedParts: Int,
    /** 被复核的未完成工具 part 总数 */
    val examinedParts: Int,
)

private const val TOOL_STATUS_UNAVAILABLE = "unavailable"
private const val TOOL_STATUS_OUTCOME_UNKNOWN = "outcome_unknown"

/** 启用工具表内两个 stableId 解析出同一 wire 名：归属显式歧义，拒绝恢复。 */
internal const val NAME_COLLISION_REASON = "NAME_COLLISION"

/** 工作区形状的调用，但会话当前没有可用（READY）工作区。 */
internal const val WORKSPACE_UNAVAILABLE_REASON = "WORKSPACE_UNAVAILABLE"

/** checkInvalidMessages 兜底标记词：未执行且不可恢复的调用。 */
internal const val UNRESUMABLE_TOOL_CALL_REASON = "UNRESUMABLE_TOOL_CALL"

/**
 * 关闭一个不再执行的未完成调用：未开始的写 unavailable（零执行）；
 * 已开始（有 startedAt）却没留下结果的写 outcome_unknown（可能有部分副作用）。
 */
internal fun closedPendingToolOutput(
    part: UIMessagePart.Tool,
    reason: String,
): List<UIMessagePart> =
    if (part.startedAt != null) outcomeUnknownOutput(part, reason) else unavailableOutput(part, reason)

private fun unavailableOutput(
    part: UIMessagePart.Tool,
    reason: String,
): List<UIMessagePart> = listOf(
    UIMessagePart.Text(
        buildJsonObject {
            put("status", TOOL_STATUS_UNAVAILABLE)
            put("reason", reason)
            put("tool", part.toolName)
            put(
                "error",
                "Pending workspace tool call '${part.toolName}' is unavailable ($reason); " +
                    "it was never executed.",
            )
        }.toString(),
    ),
)

private fun outcomeUnknownOutput(
    part: UIMessagePart.Tool,
    reason: String,
): List<UIMessagePart> = listOf(
    UIMessagePart.Text(
        buildJsonObject {
            put("status", TOOL_STATUS_OUTCOME_UNKNOWN)
            put("started", true)
            put("reason", reason)
            put("tool", part.toolName)
            put(
                "error",
                "Workspace tool call '${part.toolName}' was interrupted after it started ($reason); " +
                    "it may have partially executed.",
            )
        }.toString(),
    ),
)

/**
 * 复核 [Conversation] 全树（所有节点、所有分支消息，不限 currentMessages）
 * 中 `!isExecuted` 的 Tool part；judge 判 UNAVAILABLE 的写非空 unavailable
 * （已开始的写 outcome_unknown）输出（copy 只换 output，metadata/approvalState/input 全保留）。
 * 任何已完成 part、非 Tool part、节点结构与 selectIndex 一律不动；
 * 无变更时返回原实例（幂等，供调用方跳过持久化）。
 */
internal fun Conversation.patchWorkspacePendingToolCalls(
    judge: WorkspacePendingToolJudge,
): WorkspacePendingToolPatchResult {
    var patched = 0
    var examined = 0
    var changed = false
    val nodes = messageNodes.map { node ->
        var nodeChanged = false
        val messages = node.messages.map { message ->
            var msgChanged = false
            val parts = message.parts.map { part ->
                if (part !is UIMessagePart.Tool || part.isExecuted) {
                    return@map part
                }
                examined++
                val resolution = judge.resolve(part, message.id.toString())
                if (resolution.status == WorkspacePendingToolStatus.UNAVAILABLE) {
                    patched++
                    msgChanged = true
                    part.copy(
                        output = closedPendingToolOutput(
                            part,
                            resolution.reason ?: TOOL_STATUS_UNAVAILABLE,
                        ),
                    )
                } else {
                    part
                }
            }
            if (msgChanged) {
                nodeChanged = true
                message.copy(parts = parts)
            } else {
                message
            }
        }
        if (nodeChanged) {
            changed = true
            node.copy(messages = messages)
        } else {
            node
        }
    }
    return WorkspacePendingToolPatchResult(
        conversation = if (changed) copy(messageNodes = nodes) else this,
        patchedParts = patched,
        examinedParts = examined,
    )
}

internal fun retiredWorkspaceToolNames(overrides: Map<String, ToolOverride>): Map<String, Set<String>> {
    val names = mutableMapOf<String, MutableSet<String>>()
    for (id in listOf("str_replace_editor", "book_contents", "book_read", "book_search", "book_update")) {
        names.getOrPut(id) { mutableSetOf() } += id
        overrides[id]?.name?.trim()?.takeIf { it.isNotEmpty() }?.let { alias ->
            names.getOrPut(alias) { mutableSetOf() } += id
        }
    }
    return names
}

/** Older calls have no identity. Accept a reused name only when the input identifies a current reader. */
internal fun UIMessagePart.Tool.isRetiredWorkspaceCall(
    retiredNames: Map<String, Set<String>>,
    currentId: String?,
): Boolean {
    val previous = retiredNames[toolName] ?: return false
    if (issuedWorkspaceIdentity != null) return false
    val args = inputAsJson() as? JsonObject ?: return true
    fun text(key: String) = (args[key] as? JsonPrimitive)?.let { it.isString && it.content.isNotBlank() } == true
    return when (currentId) {
        BuiltinToolIds.WORKSPACE_READ_FILE ->
            !text("path") || args.keys.any { it !in setOf("path", "offset", "max_chars", "cursor") }
        BuiltinToolIds.WORKSPACE_LIST_FILES ->
            args.keys.any { it !in setOf("path", "recursive", "cursor") } || args.isEmpty() && "book_contents" in previous
        BuiltinToolIds.WORKSPACE_SEARCH ->
            !text("query") || args.keys.any { it !in setOf("query", "path", "recursive", "cursor") } ||
                "book_search" in previous && args.size == 1
        else -> true
    }
}

/**
 * 构建一次清理的判定器（同一轮复用快照表，不逐 part 查 DB）。
 *
 * 判定只看当前状态：会话工作区 READY 且该名字是当前启用、唯一解析的工作区工具 →
 * READY（保持待恢复，执行时由守卫按最新 DB 复核）；名字落在禁用面 → TOOL_DISABLED；
 * 撞名 → NAME_COLLISION；工作区形状的名字但会话没有可用工作区 → WORKSPACE_UNAVAILABLE。
 *
 * @param sessionWorkspace 会话**当前**归属工作区（conversation.assistantId →
 *   assistant.workspaceId 重读的最新实体）；null = 归属无效/无工作区
 * @param toolOverrides    当前全局别名表（只用于识别「当前名」）
 */
internal fun buildWorkspacePendingToolJudge(
    sessionWorkspace: WorkspaceEntity?,
    toolOverrides: Map<String, ToolOverride>,
    conversation: Conversation? = null,
    assistant: Assistant? = null,
    runtimeGate: WorkspaceRuntimeGate? = null,
): WorkspacePendingToolJudge {
    val resolvedNames: Map<String, String> =
        if (sessionWorkspace != null) {
            declaredWorkspaceToolIds(sessionWorkspace).associate { stableId ->
                stableId to BuiltinToolCatalog.require(stableId).resolvedName(toolOverrides)
            }
        } else {
            emptyMap()
        }
    val wireNameCounts = resolvedNames.values.groupingBy { it }.eachCount()
    val collidedWireNames: Set<String> = wireNameCounts.filterValues { it > 1 }.keys
    val sessionWireNames: Set<String> = wireNameCounts.filterValues { it == 1 }.keys

    // 会话工作区当前禁用/模式外 stableId 的解析名（非 READY 时含全部可配置 ID）。
    val sessionForbidden: Map<String, String> = sessionWorkspace
        ?.let { forbiddenWorkspaceToolNames(it, toolOverrides) }
        ?: emptyMap()

    // 兜底别名表：会话无工作区时仍能把「工作区形状的 pending part」挑出来关闭，
    // 而不是留在 pending 卡队列。
    val retiredNames = retiredWorkspaceToolNames(toolOverrides)
    val globalAliasStableIds: Map<String, String> =
        WorkspaceToolEnablement.actionIds.associate { stableId ->
            BuiltinToolCatalog.require(stableId).resolvedName(toolOverrides) to stableId
        }

    val codemodeWireName = BuiltinToolCatalog.require(BuiltinToolIds.CODEMODE).resolvedName(toolOverrides)
    val codemodeEnabled = sessionWorkspace != null &&
        sessionWorkspace.filesReady &&
        sessionWorkspace.effectiveCodemodeMode != CodemodeMode.OFF
    val codemodeOnly = codemodeEnabled && sessionWorkspace?.effectiveCodemodeMode == CodemodeMode.ONLY
    val dispatchName = BuiltinToolCatalog.require(BuiltinToolIds.SUBAGENT).resolvedName(toolOverrides)
    val bashName = BuiltinToolCatalog.require(BuiltinToolIds.BASH).resolvedName(toolOverrides)
    val currentBash = if (sessionWorkspace?.mode == WorkspaceMode.FREEHAND && runtimeGate != null) {
        workspaceToolIdentity(sessionWorkspace, BuiltinToolIds.BASH, WorkspaceGateToolRunner(runtimeGate))
    } else null

    return WorkspacePendingToolJudge { part, _ ->
        val issued = part.issuedWorkspaceIdentity
        if (part.isRetiredWorkspaceCall(retiredNames, globalAliasStableIds[part.toolName])) {
            return@WorkspacePendingToolJudge WorkspacePendingToolResolution(
                WorkspacePendingToolStatus.UNAVAILABLE, "TOOL_RETIRED",
            )
        }
        if (WORKSPACE_TOOL_IDENTITY in part.metadata.orEmpty()) {
            if (issued == null || sessionWorkspace == null || issued.workspaceId != sessionWorkspace.id ||
                issued.mode != sessionWorkspace.mode.wireName() ||
                issued.implementationId != sessionWorkspace.toolImplementationId(issued.stableId)
            ) return@WorkspacePendingToolJudge WorkspacePendingToolResolution(
                WorkspacePendingToolStatus.UNAVAILABLE, "WORKSPACE_BINDING_INVALID",
            )
            if (issued.stableId != BuiltinToolIds.CODEMODE && issued.stableId !in resolvedNames) {
                return@WorkspacePendingToolJudge WorkspacePendingToolResolution(WorkspacePendingToolStatus.UNAVAILABLE, "TOOL_DISABLED")
            }
        }
        if (sessionWorkspace?.mode == WorkspaceMode.FREEHAND &&
            (part.toolName == bashName || part.toolName == BuiltinToolIds.BASH || issued?.stableId == BuiltinToolIds.BASH)
        ) {
            if (issued?.stableId != BuiltinToolIds.BASH) {
                return@WorkspacePendingToolJudge WorkspacePendingToolResolution(
                    WorkspacePendingToolStatus.UNAVAILABLE, "LEGACY_UNBOUND_IN_FREEHAND",
                )
            }
            if (currentBash != null && currentBash != issued) {
                return@WorkspacePendingToolJudge WorkspacePendingToolResolution(WorkspacePendingToolStatus.UNAVAILABLE, "EPOCH_REVOKED")
            }
            if (part.startedAt != null) {
                return@WorkspacePendingToolJudge WorkspacePendingToolResolution(WorkspacePendingToolStatus.UNAVAILABLE, "ALREADY_STARTED")
            }
        }
        val cmMeta = part.metadataAs<CodemodeMetadata>()
        val isCodemodePart = cmMeta != null ||
            part.toolName == BuiltinToolIds.CODEMODE ||
            part.toolName == codemodeWireName
        if (isCodemodePart) {
            val snapWs = cmMeta?.pendingSnapshot?.workspaceId ?: cmMeta?.approvalGrant?.workspaceId
            return@WorkspacePendingToolJudge when {
                !codemodeEnabled ->
                    WorkspacePendingToolResolution(WorkspacePendingToolStatus.UNAVAILABLE, "CODEMODE_DISABLED")
                snapWs != null && snapWs != sessionWorkspace?.id ->
                    WorkspacePendingToolResolution(WorkspacePendingToolStatus.UNAVAILABLE, "WORKSPACE_MISMATCH")
                else ->
                    WorkspacePendingToolResolution(WorkspacePendingToolStatus.READY)
            }
        }
        if (conversation != null && assistant != null && part.toolName == dispatchName && !codemodeOnly &&
            part.toolName !in collidedWireNames
        ) {
            val agent = (part.inputAsJson() as? JsonObject)?.subagentString("agent")
            val generic = agent == null || agent == WorkspaceSubagentPresets.DEFAULT_AGENT
            val allowed = if (generic) conversation.allowsGenericSubagent(assistant) else conversation.specialistDispatch(assistant)
            if (!allowed) {
                return@WorkspacePendingToolJudge WorkspacePendingToolResolution(WorkspacePendingToolStatus.UNAVAILABLE, "DISPATCH_DISABLED")
            }
            // 通用任务可能有启动审批。保留待审卡，生成循环会按本次会话和目标复核签名。
            if (generic && part.metadata?.get(COLLABORATION_GRANT) != null) {
                return@WorkspacePendingToolJudge WorkspacePendingToolResolution(WorkspacePendingToolStatus.READY)
            }
        }
        when {
            part.toolName in collidedWireNames ->
                WorkspacePendingToolResolution(WorkspacePendingToolStatus.UNAVAILABLE, NAME_COLLISION_REASON)
            part.toolName in sessionWireNames ->
                if (codemodeOnly) {
                    WorkspacePendingToolResolution(WorkspacePendingToolStatus.UNAVAILABLE, "CODEMODE_ONLY_FOLDED")
                } else {
                    WorkspacePendingToolResolution(WorkspacePendingToolStatus.READY)
                }
            sessionForbidden.containsKey(part.toolName) ->
                WorkspacePendingToolResolution(WorkspacePendingToolStatus.UNAVAILABLE, "TOOL_DISABLED")
            globalAliasStableIds.containsKey(part.toolName) ->
                WorkspacePendingToolResolution(WorkspacePendingToolStatus.UNAVAILABLE, WORKSPACE_UNAVAILABLE_REASON)
            else -> WorkspacePendingToolResolution(WorkspacePendingToolStatus.READY)
        }
    }
}

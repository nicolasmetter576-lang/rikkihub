package me.rerere.rikkihub.data.ai.tools

import me.rerere.common.prompt.PromptTexts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolExecutionContext
import me.rerere.ai.provider.WorkspaceToolWirePolicy
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.WorkspaceToolIdentity
import me.rerere.ai.ui.WorkspaceToolMode
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceEpochs
import me.rerere.rikkihub.data.workspace.WorkspacePolicyCancellationException
import me.rerere.rikkihub.data.workspace.WorkspaceRequestCapabilities
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import me.rerere.rikkihub.data.workspace.deviceCpuArch
import me.rerere.rikkihub.data.workspace.rootfsEnvironmentPromptLines
import me.rerere.rikkihub.data.workspace.workspaceReminderPrompt
import me.rerere.rikkihub.data.workspace.WorkspaceUnavailableException
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.workspace.WorkspaceShellStatus

/**
 * T1 工具快照与双执行守卫的类型装配面。
 *
 * 流水线：候选 Tool（填 [Tool.workspaceIdentity]，activationEpoch 取
 * [WorkspaceToolRunner.currentToolEpoch] 当前值）→ 按最新 enablement/READY/模式过滤 →
 * 双执行守卫包装 → applyBuiltinOverrides → 精确 wireName→Tool 映射（重名即抛）。
 * 执行判定一律走 [Tool.workspaceIdentity]，禁止用 ToolOverride/BuiltinToolCatalog 反查旧 alias。
 */

/** 工具来源分类（用于上下文用量分项统计）。 */
enum class ToolCategory {
    LOCAL,
    WORKSPACE,
    SKILLS,
    MCP,
}

/**
 * Public read-only projection of why [me.rerere.rikkihub.data.ai.GenerationLoop] wants to reuse
 * an existing [ChatToolSnapshot] within the current step's tool batch.
 */
sealed interface ToolReuseTarget {
    /** Full provider request assembly (never reused across requests/retries). */
    data object Request : ToolReuseTarget

    /** Approval gating at batch start (requires authoritative catalog). */
    data object Approval : ToolReuseTarget

    /** Executing a single tool call inside the current step's batch. */
    data class Execute(
        val wireName: String,
        val stableId: String?,
        val category: ToolCategory?,
        val implementationId: String? = null,
    ) : ToolReuseTarget

    /** Checking truncation / readback capability after a tool call finishes. */
    data class Readback(
        val wireName: String,
        val stableId: String?,
        val category: ToolCategory?,
        val implementationId: String? = null,
    ) : ToolReuseTarget
}

/**
 * 一次生成请求的工具快照。由 [ChatToolFactory.createSnapshot] 产出；
 * [createTools] 保持兼容（等价于 `createSnapshot(...).tools`）。
 *
 * @param tools 最终 wire 面（已应用 Override），顺序即发出顺序
 * @param bindings 精确 wireName → Tool 映射（identity 直接读 [Tool.workspaceIdentity]）。
 *        任意两个工具解析出相同 wireName 即抛 [DuplicateToolWireNameException]
 * @param forbiddenWorkspaceToolNames 禁用/非本模式 workspace 稳定 ID 在当前 Override 下
 *        解析出的 wire 名集合（非 READY 时含全部可配置 ID）。启用工具名与禁用别名重合
 *        是显式冲突（[ForbiddenWorkspaceToolNameException]），不得静默删其他来源工具。
 *        无工作区绑定时为 null。与 [wirePolicy] 同源。
 * @param wirePolicy 从 [forbiddenWorkspaceToolNames] 派生的最终 wire 保护策略，
 *        供 TextGenerationParams.workspaceToolPolicy 在各协议收口点消费。
 * @param workspaceCapabilities 本次请求的工作区能力快照（供 transformer/截断计划
 *        按真实能力渲染）。绑定了工作区但非 READY 时仍是空能力对象（非 null），
 *        避免回退到旧式固定工具清单提示；完全未绑定工作区时为 null。
 */
data class ChatToolSnapshot(
    val tools: List<Tool>,
    val bindings: Map<String, Tool>,
    val forbiddenWorkspaceToolNames: Set<String>? = null,
    val wirePolicy: WorkspaceToolWirePolicy? = null,
    val workspaceCapabilities: WorkspaceRequestCapabilities? = null,
    /**
     * 本请求生效的 provider wire 改名表：原 wire 名 → 发出名（由
     * `withProviderWireToolRenames` 在请求构建处按 provider 写入；装配期
     * 恒为空）。非空时生成循环同步到 `TextGenerationParams.toolWireRenames`，
     * 历史消息中的调用名在 wire 构建时按同一映射回放。
     */
    val wireRenames: Map<String, String> = emptyMap(),
    /** 伪工具读写开着时两个工具的线上名；null = 本快照没有这两个工具。 */
    val pseudoIo: me.rerere.rikkihub.data.ai.tools.local.PseudoIoNames? = null,
    /** wireName → 工具来源分类（本地 / 工作区 / 技能 / MCP）。 */
    val toolCategories: Map<String, ToolCategory> = emptyMap(),
    /**
     * 快照时效回调（请求一致性）：装配时由工厂捕获 gate epoch 读数，
     * 生成循环在请求构建完、发出前复查；false = 策略/视图已变化，本快照
     * 构成的提示/能力/工具表是半更新面，调用方必须整份重建 attempt。
     * 默认恒 true（固定 tools 的旧调用方无时效概念）。非 suspend 纯内存读。
     */
    val isCurrent: () -> Boolean = { true },
    /**
     * 可选的步内复用校验器：仅由完成全量依赖采集的主聊快照设置。
     * null 表示不声明复用资格，生成循环退回原动态 provider 逐调用重建。
     */
    val validateReuse: (suspend (ToolReuseTarget) -> Boolean)? = null,
    /** 本次生成的提示词模板（整次生成共用一份，随快照传给生成循环）。 */
    val texts: PromptTexts = PromptTexts.ORIGINAL_EN,
    /** 全局模板：搜索工具的文字只跟它。 */
    val globalTexts: PromptTexts = PromptTexts.ORIGINAL_EN,
    /** Wire name to the destination frozen when the request was assembled. A null result rejects the arguments. */
    val collaborationIdentities: Map<String, (JsonElement) -> String?> = emptyMap(),
    val workerRoles: Map<String, String> = emptyMap(),
    val projectAccess: me.rerere.rikkihub.data.projects.ProjectAccess? = null,
    val sensitiveContent: Boolean = false,
    /** 有序绑定工作区切片列表（主区在前，单区 0/1 项，多区 >= 2 项）。 */
    val boundWorkspaces: List<BoundWorkspace> = emptyList(),
    /** 装配快照时的有效会话工作区绑定号（由 `Conversation.effectiveWorkspaceBindingId` 唯一计算）。 */
    val workspaceBindingId: String? = null,
    /** 多工作区路由表：wireName → (精确 workspace 标签 → 目标工作区原 Tool)。单区为空。 */
    val routedWorkspaceTools: Map<String, Map<String, Tool>> = emptyMap(),
) {
    /** 有效绑定数 >= 2 即视为多工作区，绝不因某区离线退化成单区。 */
    val isMultiWorkspace: Boolean get() = boundWorkspaces.size >= 2

    /** 按精确 workspace 路由标签解析目标切片。 */
    fun boundWorkspaceByLabel(label: String): BoundWorkspace? =
        boundWorkspaces.firstOrNull { it.label == label }

    /** 按工作区完整 UUID 查找目标切片。 */
    fun boundWorkspaceById(workspaceId: String): BoundWorkspace? =
        boundWorkspaces.firstOrNull { it.id == workspaceId }

    /**
     * 解析一次工具调用的工作区目标：
     * - 多区路由工具：按完整 `workspace` 字符串精确查表（不切 `#`、不猜主区），剥离 `workspace` 参数后返回目标原 Tool；
     * - 单区工作区工具：若参数携带过期 `workspace` 字段，拒绝执行（防过期多区调用误落单区）；否则返回原 Tool；
     * - 非工作区工具：返回 [WorkspaceRouteResolution.NotWorkspace]。
     */
    fun resolveWorkspaceTool(wireName: String, args: JsonElement): WorkspaceRouteResolution {
        val routed = routedWorkspaceTools[wireName]
        if (routed != null) {
            val obj = args as? JsonObject
                ?: return WorkspaceRouteResolution.Rejected(
                    reason = "WORKSPACE_REQUIRED",
                    message = "Missing required parameter '$WORKSPACE_ROUTED_PARAM'. Valid values: ${routed.keys.joinToString(", ")}",
                    allowedLabels = routed.keys,
                )
            val rawLabel = (obj[WORKSPACE_ROUTED_PARAM] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            if (rawLabel.isNullOrEmpty()) {
                return WorkspaceRouteResolution.Rejected(
                    reason = "WORKSPACE_REQUIRED",
                    message = "Missing required parameter '$WORKSPACE_ROUTED_PARAM'. Valid values: ${routed.keys.joinToString(", ")}",
                    allowedLabels = routed.keys,
                )
            }
            val targetTool = routed[rawLabel]
                ?: return WorkspaceRouteResolution.Rejected(
                    reason = "WORKSPACE_INVALID",
                    message = "Workspace '$rawLabel' is not available for tool '$wireName'. Valid values: ${routed.keys.joinToString(", ")}",
                    allowedLabels = routed.keys,
                )
            val bound = boundWorkspaceByLabel(rawLabel)
                ?: return WorkspaceRouteResolution.Rejected(
                    reason = "WORKSPACE_INVALID",
                    message = "Workspace '$rawLabel' is not bound in this request snapshot. Valid values: ${routed.keys.joinToString(", ")}",
                    allowedLabels = routed.keys,
                )
            val stripped = JsonObject(obj - WORKSPACE_ROUTED_PARAM)
            return WorkspaceRouteResolution.Resolved(
                tool = targetTool,
                strippedArgs = stripped,
                workspace = bound,
                capabilities = bound.slice.capabilities,
                label = rawLabel,
            )
        }
        val direct = bindings[wireName] ?: return WorkspaceRouteResolution.NotWorkspace
        val identity = direct.workspaceIdentity ?: return WorkspaceRouteResolution.NotWorkspace
        if (isMultiWorkspace && identity.stableId == BuiltinToolIds.SUBAGENT) {
            val rawLabel = (args as? JsonObject)?.subagentString(WORKSPACE_ROUTED_PARAM)?.trim()?.takeIf { it.isNotEmpty() }
            val targetBound = if (rawLabel == null) boundWorkspaces.firstOrNull() else boundWorkspaceByLabel(rawLabel)
            if (targetBound == null) {
                return WorkspaceRouteResolution.Rejected(
                    reason = "WORKSPACE_INVALID",
                    message = "Workspace '$rawLabel' is not bound in this request snapshot. Valid values: ${boundWorkspaces.joinToString(", ") { it.label }}",
                    allowedLabels = boundWorkspaces.mapTo(LinkedHashSet()) { it.label },
                )
            }
            if (!targetBound.isPrimary) {
                val targetIdentity = targetBound.subagentIdentity
                    ?: return WorkspaceRouteResolution.Rejected(
                        reason = "SUBAGENT_UNAVAILABLE",
                        message = "Subagent dispatch is not available for workspace '${targetBound.label}'.",
                        allowedLabels = boundWorkspaces
                            .filter { it.isPrimary || it.subagentIdentity != null }
                            .mapTo(LinkedHashSet()) { it.label },
                    )
                return WorkspaceRouteResolution.Resolved(
                    tool = direct.copy(workspaceIdentity = targetIdentity),
                    strippedArgs = args,
                    workspace = targetBound,
                    capabilities = targetBound.slice.capabilities,
                    label = targetBound.label,
                )
            }
            return WorkspaceRouteResolution.Resolved(
                tool = direct,
                strippedArgs = args,
                workspace = targetBound,
                capabilities = targetBound.slice.capabilities,
                label = rawLabel ?: targetBound.label,
            )
        }
        if (!isMultiWorkspace &&
            identity.stableId != BuiltinToolIds.CODEMODE &&
            args is JsonObject &&
            WORKSPACE_ROUTED_PARAM in args
        ) {
            return WorkspaceRouteResolution.Rejected(
                reason = "WORKSPACE_STALE_LABEL",
                message = "Parameter '$WORKSPACE_ROUTED_PARAM' is no longer valid because only one workspace is bound. Retry without '$WORKSPACE_ROUTED_PARAM'.",
                allowedLabels = emptySet(),
            )
        }
        val bound = boundWorkspaceById(identity.workspaceId)
        return WorkspaceRouteResolution.Resolved(
            tool = direct,
            strippedArgs = args,
            workspace = bound,
            capabilities = bound?.slice?.capabilities ?: workspaceCapabilities,
            label = null,
        )
    }
}

/** 单个已绑定工作区的快照切片（ChatToolSnapshot 内部路由与提示同源）。 */
data class BoundWorkspace(
    val id: String,
    val name: String,
    val label: String,
    val isPrimary: Boolean,
    val slice: WorkspaceToolSnapshot,
    val unavailableReason: String? = null,
    val subagentIdentity: WorkspaceToolIdentity? = null,
)

/** [ChatToolSnapshot.resolveWorkspaceTool] 的精确路由结果。 */
sealed interface WorkspaceRouteResolution {
    data object NotWorkspace : WorkspaceRouteResolution
    data class Resolved(
        val tool: Tool,
        val strippedArgs: JsonElement,
        val workspace: BoundWorkspace?,
        val capabilities: WorkspaceRequestCapabilities?,
        val label: String?,
    ) : WorkspaceRouteResolution
    data class Rejected(
        val reason: String,
        val message: String,
        val allowedLabels: Set<String>,
    ) : WorkspaceRouteResolution
}

internal const val WORKSPACE_ROUTED_PARAM = "workspace"
internal const val WORKSPACE_TOOL_LABEL = "workspaceToolLabel"
internal const val WORKSPACE_TOOL_BINDING_ID = "workspaceToolBindingId"
internal const val EXTRA_FREEHAND_SHELL_IMPLEMENTATION_ID = "extra_freehand_shell"

internal val UIMessagePart.Tool.issuedWorkspaceLabel: String?
    get() = (metadata?.get(WORKSPACE_TOOL_LABEL) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }

internal val UIMessagePart.Tool.issuedWorkspaceBindingId: String?
    get() = (metadata?.get(WORKSPACE_TOOL_BINDING_ID) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }

internal fun isRoutedWorkspaceLabel(label: String): Boolean {
    val idx = label.lastIndexOf('#')
    if (idx <= 0) return false
    val suffix = label.substring(idx + 1)
    return suffix.length >= 6 && suffix.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == '-' }
}

/**
 * 从防重名路由标识 `${name}#${idPrefix}` 提取展示用工作区名（从右侧剥离 `#<hex-prefix>`，保留名称里合法的 `#`）。
 */
internal fun extractWorkspaceDisplayNameFromLabel(label: String): String {
    if (!isRoutedWorkspaceLabel(label)) return label.trim()
    val idx = label.lastIndexOf('#')
    return label.substring(0, idx).trim().ifEmpty { label.trim() }
}

/**
 * 为一组有序 `(workspaceId, workspaceName)` 生成唯一防重名路由标签 `${name}#${id.take(8)}`；
 * 若存在同名同前缀碰撞，将碰撞项的 UUID 前缀逐步延长直至全部唯一。
 */
internal fun buildBoundWorkspaceLabels(entries: List<Pair<String, String>>): Map<String, String> {
    if (entries.isEmpty()) return emptyMap()
    val names = entries.associate { (id, rawName) -> id to rawName.trim().ifEmpty { "workspace" } }
    val prefixLengths = entries.associate { (id, _) -> id to 8 }.toMutableMap()
    while (true) {
        val current = entries.associate { (id, _) ->
            val len = prefixLengths.getValue(id).coerceAtMost(id.length)
            id to "${names.getValue(id)}#${id.take(len)}"
        }
        val collisions = current.entries.groupBy({ it.value }, { it.key }).filterValues { it.size > 1 }
        if (collisions.isEmpty()) return current
        var extended = false
        for (ids in collisions.values) {
            for (id in ids) {
                val prev = prefixLengths.getValue(id)
                if (prev < id.length) {
                    prefixLengths[id] = (prev + 4).coerceAtMost(id.length)
                    extended = true
                }
            }
        }
        if (!extended) return current
    }
}

/**
 * 工作区工具切片快照（ChatToolFactory 与子代理 child 装配共用）。
 * [tools] 是守卫包装后、未过 Override 的 workspace 工具（子代理直接使用；
 * 父面之后统一 applyBuiltinOverrides，capabilities 的 wire 名由调用方按
 * 最终 tools 重算）。
 */
data class WorkspaceToolSnapshot(
    val tools: List<Tool>,
    val capabilities: WorkspaceRequestCapabilities,
    /** wireName → stableId（已按调用方 overrides 解析） */
    val forbidden: Map<String, String>,
    val wirePolicy: WorkspaceToolWirePolicy,
    val policyEpoch: Long,
    /** 装配时刻视图指纹；工作区不可用切片为 null */
    val viewFingerprint: String?,
    /**
     * 与 [ChatToolSnapshot.isCurrent] 同契约的切片时效回调：工厂在 gate
     * 读数处捕获 epochs，组装后策略再变即返回 false。默认恒 true。
     */
    val isCurrent: () -> Boolean = { true },
    /** 装配这份切片用的提示词模板；子代理的生成循环靠它翻译回传。 */
    val texts: PromptTexts = PromptTexts.ORIGINAL_EN,
    /** 与本次快照同源读取的工作区实体（供 ChatToolFactory 装配 Codemode，避免二次读库）。 */
    val workspaceEntity: WorkspaceEntity? = null,
    /** 以 [WorkspaceToolCaller.CODEMODE_NESTED] 守卫包装的同源工作区工具（供 Codemode 内部调用，ONLY 模式放行）。 */
    val codemodeNestedTools: List<Tool> = emptyList(),
)

internal fun List<Tool>.subagentWorkspaceTools(
    preset: WorkspaceSubagentPreset?,
    allowedStableIds: Set<String>?,
    workspaceId: String?,
    allowWrites: Boolean = true,
    independent: Boolean = false,
): List<Tool> = mapNotNull { tool ->
    val identity = tool.workspaceIdentity ?: return@mapNotNull null
    if (workspaceId != null && workspaceId != identity.workspaceId) return@mapNotNull null
    val id = identity.stableId
    if (id in WorkspaceToolEnablement.backgroundShellIds) return@mapNotNull null
    if (!preset.allowsWorkspaceTool(id) || (id != BuiltinToolIds.CODEMODE && allowedStableIds != null && id !in allowedStableIds)) return@mapNotNull null
    when {
        id == BuiltinToolIds.BASH -> tool.takeIf { allowWrites && identity.mode == WorkspaceToolMode.FREEHAND }
        (!allowWrites || independent) && id in setOf(BuiltinToolIds.WORKSPACE_WRITE_FILE,
            BuiltinToolIds.WORKSPACE_EDIT_FILE, BuiltinToolIds.WORKSPACE_SHELL) -> null
        else -> tool
    }
}

/** 两种执行后端共用同一份收窄后的声明、守卫、回读能力和提示。审批由派活入口处理。 */
internal fun WorkspaceToolSnapshot.forSubagent(
    preset: WorkspaceSubagentPreset?,
    allowedStableIds: Set<String>? = null,
    allowWrites: Boolean = true,
    independent: Boolean = false,
): WorkspaceToolSnapshot {
    val filtered = tools.subagentWorkspaceTools(preset, allowedStableIds, capabilities.workspaceId, allowWrites, independent)
    val names = filtered.associate { it.workspaceIdentity!!.stableId to it.name }
    val denied = forbidden.toMutableMap()
    for (id in WorkspaceToolEnablement.actionIds + BuiltinToolIds.CODEMODE) {
        if (id !in names && id !in names.values) denied[id] = id
    }
    for (tool in tools) {
        val id = tool.workspaceIdentity?.stableId ?: continue
        if (id !in names) denied[tool.name] = id
    }
    checkForbiddenNameConflicts(filtered, denied)
    val hasShell = BuiltinToolIds.WORKSPACE_SHELL in names || BuiltinToolIds.BASH in names
    val caps = capabilities.copy(
        availableToolNames = names,
        instructionsEligible = capabilities.instructionsEligible && names.isNotEmpty(),
        exposedTargets = capabilities.exposedTargets.takeIf { names.isNotEmpty() }.orEmpty(),
        shellReady = capabilities.shellReady && hasShell,
        rootfsEnvironment = if (hasShell) capabilities.rootfsEnvironment else "",
        useSkillWireName = null,
    )
    val reminder = if (names.isEmpty() || wirePolicy.freehandCommandName != null) "" else workspaceReminderPrompt(
        workspaceName = caps.workspaceName,
        exposedTargets = caps.exposedTargets,
        cwd = caps.instructionsCwd,
        overrides = caps.effectiveReminderOverrides.orEmpty(),
        capabilities = caps,
        texts = texts,
    )
    return copy(
        tools = filtered,
        capabilities = caps.copy(reminderPrompt = reminder),
        forbidden = denied,
        wirePolicy = wirePolicy.copy(
            forbiddenWireNames = wirePolicy.forbiddenWireNames + denied.keys,
            freehandCommandName = wirePolicy.freehandCommandName?.takeIf { it in names.values },
        ),
        codemodeNestedTools = emptyList(),
    )
}

/** 任意来源工具解析出重复 wireName。 */
class DuplicateToolWireNameException(
    val wireName: String,
) : IllegalStateException("Duplicate tool wire name: $wireName")

/** 启用工具 wire 名与禁用/非本模式 workspace 工具别名重合（含被 Override 撞名）。 */
class ForbiddenWorkspaceToolNameException(
    val wireName: String,
    val stableId: String,
) : IllegalStateException(
    "Tool name '$wireName' conflicts with disabled workspace tool '$stableId'; " +
        "rename the override or re-enable the workspace tool",
)

/**
 * 工作区工具准入被拒绝的控制信号：守卫把它转成普通工具结果（status=unavailable），
 * 不置 Pending、不静默放行；gate 适配层也应抛它（reason=GATE_DENIED）。
 */
class WorkspaceToolUnavailableException(
    val identity: WorkspaceToolIdentity,
    val reason: Reason,
    message: String? = null,
) : IllegalStateException(
    message ?: "Workspace tool '${identity.stableId}' is unavailable: $reason",
) {
    enum class Reason {
        WORKSPACE_MISSING,
        NOT_READY,
        MODE_MISMATCH,
        TOOL_DISABLED,
        CONFIG_INVALID,
        VIEW_STALE,
        GATE_DENIED,
        /** 签发身份的 activationSession 与运行准入层的进程 nonce 不一致 */
        SESSION_MISMATCH,
    }
}

internal const val WORKSPACE_TOOL_IDENTITY = "workspaceToolIdentity"

internal val UIMessagePart.Tool.issuedWorkspaceIdentity: WorkspaceToolIdentity?
    get() = metadata?.get(WORKSPACE_TOOL_IDENTITY)?.let {
        runCatching { JsonInstant.decodeFromJsonElement<WorkspaceToolIdentity>(it) }.getOrNull()
    }

/** 守卫调用方归属：父会话工具面 / Codemode 内部嵌套调用 / 子代理内部工具面（共用 merged，不递归） */
enum class WorkspaceToolCaller { PARENT, CODEMODE_NESTED, SUBAGENT_CHILD }

/** 守卫递交给运行准入层的载荷；WorkspaceRuntimeGate 适配器消费同一结构。 */
data class WorkspaceToolCallAdmission(
    val identity: WorkspaceToolIdentity,
    /** 装配时名（Override 前）；最终 wire 名经 ChatToolSnapshot.bindings 查 */
    val wireName: String,
    val caller: WorkspaceToolCaller,
    /** executeWithContext 路径有值；execute 路径为 null */
    val toolCallId: String? = null,
    /**
     * 装配时刻的 per-tool epoch，恒等于 [WorkspaceToolIdentity.activationEpoch]。
     * disable→enable 重开后该值递增，旧工具实例由此被拒绝复活。
     */
    val expectedToolEpoch: Long = 0L,
    /** 由宿主按本次调用的实际参数判定，混合编辑器的 view 不占写许可。 */
    val writesFiles: Boolean = false,
    val writeTargets: (suspend () -> Collection<WorkspaceRuntimeGate.WriteTarget>)? = null,
)

internal fun isWorkspaceEditorView(args: JsonElement): Boolean =
    ((args as? JsonObject)?.get("command") as? JsonPrimitive)?.content?.trim() == "view"

internal fun workspaceToolWritesFiles(stableId: String, args: JsonElement): Boolean = when (stableId) {
    BuiltinToolIds.WORKSPACE_WRITE_FILE, BuiltinToolIds.WORKSPACE_EDIT_FILE -> true
    else -> false
}

/**
 * 执行准入 seam（gate 挂点）。守卫把校验载荷交给实现方：
 *
 * - [validate]：**必须在实现方的准入临界区（admission lock）内执行**——它做最新
 *   DB 读（行存在/READY/模式/enablement/结构指纹），抛 [WorkspaceToolUnavailableException]
 *   即拒绝；适配层应原样传播该异常（reason 保留），不可吞成普通 false 丢原因。
 * - [operation]：真实工具 body（日志/metadata/bash 等全部 side effect 都在此之后）。
 * - 准入拒绝（WorkspaceUnavailableException 等 gate 拒绝）→ 实现方映射为
 *   [WorkspaceToolUnavailableException]（reason=GATE_DENIED）；victim 取消应让
 *   [WorkspacePolicyCancellationException] 原样上抛（守卫据此映射 outcome_unknown）。
 *   其余 CancellationException 不属于策略取消，守卫判别后原样传播。
 */
fun interface WorkspaceToolRunner {
    suspend fun run(
        admission: WorkspaceToolCallAdmission,
        validate: suspend () -> Unit,
        operation: suspend () -> List<UIMessagePart>,
    ): List<UIMessagePart>

    /**
     * 装配时刻的 per-tool epoch 读数（workspaceId+stableId 粒度，disable→enable 递增）。
     * 非 suspend 纯内存读；gate 未接入时默认 0 表示不校验。
     * 填入 [WorkspaceToolIdentity.activationEpoch] 并经 admission.expectedToolEpoch 回传。
     */
    fun currentToolEpoch(workspaceId: String, stableId: String): Long = 0L

    /** 装配时刻的 policy/view epoch（非 suspend 内存读）；无 gate 返回 null。 */
    fun currentEpochs(workspaceId: String): WorkspaceEpochs? = null

    /**
     * 进程级激活会话 nonce（gate 的 `WorkspaceRuntimeGate.activationSession`）。
     * 填入 [WorkspaceToolIdentity.activationSession] 参与签发/验签：进程重启后
     * epoch 归零，单靠 epoch 比对会让旧 pending 绑定与重新递增到同值的纪元
     * 碰撞复活；session 不同必失配 → EPOCH_REVOKED。无 gate 时为 null（兼容
     * 旧绑定字段缺省）。
     */
    val activationSession: String? get() = null

    /**
     * 该 workspace 当前是否处于不可准入态（closed/sealed/quarantined）。
     * 非 suspend 纯内存读；无 gate 返回 false。[ChatToolSnapshot.isCurrent]
     * 用它区分「快照期间的准入阻塞」与真正的策略漂移。
     */
    fun isWorkspaceBlocked(workspaceId: String): Boolean = false
}

/**
 * 当前工具面的结构指纹：`root:<root>:mode:<mode>`。
 * 刻意不含 enablement——启用配置变化只影响守卫准入，不作废已签发绑定
 * （policy 漂移不炸旧 part）；以后可由视图层替换/叠加 merged view 指纹。
 */
internal fun workspaceToolViewFingerprint(
    workspace: WorkspaceEntity,
    viewEpoch: Long = 0L,
    sandboxToken: String? = null,
): String {
    val mode = workspace.mode.wireName()
    val backendSuffix = if (workspace.isLocal) "" else ":backend:${workspace.backendKind.dbCode}"
    val sandboxSuffix = if (workspace.isSandbox && !sandboxToken.isNullOrBlank()) ":sb:$sandboxToken" else ""
    val base = "root:${workspace.root}:mode:$mode$backendSuffix$sandboxSuffix"
    // Each published device structure/activation transition owns a different view instance.
    // The separately signed process nonce prevents reuse of this counter after restart.
    return if (viewEpoch == 0L) base else "$base:view:$viewEpoch"
}

// Codemode 也可以按名字派活，等待审批期间不能把同名的新角色交给旧脚本。
internal fun WorkspaceEntity.toolImplementationId(stableId: String): String {
    if (mode == WorkspaceMode.FREEHAND && stableId == BuiltinToolIds.BASH) return FREEHAND_BASH_IMPLEMENTATION_ID
    if (mode == WorkspaceMode.FREEHAND && stableId == BuiltinToolIds.WORKSPACE_SHELL) return EXTRA_FREEHAND_SHELL_IMPLEMENTATION_ID
    if (stableId != BuiltinToolIds.SUBAGENT && stableId != BuiltinToolIds.CODEMODE) return stableId
    val catalogue = WorkspaceSubagentPresets.implementationId(subagentPresets, subagentModelId, subagentAllowContext)
    return when {
        stableId == BuiltinToolIds.SUBAGENT -> catalogue
        catalogue == BuiltinToolIds.SUBAGENT || !isToolEnabled(BuiltinToolIds.SUBAGENT) -> stableId
        else -> "$stableId:$catalogue"
    }
}

internal fun workspaceToolIdentity(
    workspace: WorkspaceEntity,
    stableId: String,
    toolRunner: WorkspaceToolRunner? = null,
    sandboxToken: String? = null,
): WorkspaceToolIdentity = WorkspaceToolIdentity(
    workspaceId = workspace.id,
    stableId = stableId,
    implementationId = workspace.toolImplementationId(stableId),
    mode = workspace.mode.wireName(),
    viewFingerprint = workspaceToolViewFingerprint(
        workspace = workspace,
        viewEpoch = toolRunner?.currentEpochs(workspace.id)?.viewEpoch ?: 0L,
        sandboxToken = sandboxToken,
    ),
    activationEpoch = toolRunner?.currentToolEpoch(workspace.id, stableId) ?: 0L,
    activationSession = toolRunner?.activationSession,
)

/**
 * 按工作区当前模式+enablement 计算**应出现在 schema** 的稳定 ID 集合。
 * tool_enablement 损坏 → 空集（fail-closed：一个工具都不声明，仍守卫兜底）。
 */
internal fun enabledWorkspaceToolIds(workspace: WorkspaceEntity): Set<String> {
    if (workspace.mode == WorkspaceMode.FREEHAND) {
        return if (workspace.isFreehandCommandEnabled()) linkedSetOf(BuiltinToolIds.BASH) else emptySet()
    }
    val parsed = WorkspaceToolEnablement.tryParse(workspace.toolEnablement) ?: return emptySet()
    return WorkspaceToolEnablement.actionsFor(workspace.mode)
        .filterTo(LinkedHashSet()) { parsed.toolEnabled(it) }
}

internal fun WorkspaceMode.wireName(): String = when (this) {
    WorkspaceMode.NORMAL -> WorkspaceToolMode.NORMAL
    WorkspaceMode.FREEHAND -> WorkspaceToolMode.FREEHAND
}

/** 工具的运行条件：命令行工具需要 [WorkspaceEntity.shellReady]；文件/作品/子代理/codemode 工具需要 [WorkspaceEntity.filesReady]（BROKEN 全闭锁）。 */
internal fun WorkspaceEntity.hasToolBackend(stableId: String): Boolean = when (stableId) {
    BuiltinToolIds.CODEMODE -> filesReady
    BuiltinToolIds.WORKSPACE_SHELL, BuiltinToolIds.BASH -> shellReady
    BuiltinToolIds.WORKSPACE_SHELL_OUTPUT, BuiltinToolIds.WORKSPACE_SHELL_KILL ->
        isLocal && mode == WorkspaceMode.NORMAL && shellReady
    else -> filesReady
}

/** 当前真正声明给模型的稳定 ID：启用且具备运行条件。 */
internal fun declaredWorkspaceToolIds(workspace: WorkspaceEntity): Set<String> =
    enabledWorkspaceToolIds(workspace).filterTo(LinkedHashSet()) { workspace.hasToolBackend(it) }

/**
 * 禁用/非本模式 workspace 稳定 ID 的当前解析 wire 名（wireName → stableId）。
 * 非 READY / 损坏配置 → enabled 为空，全部可配置 ID 进禁用面。
 */
internal fun forbiddenWorkspaceToolNames(
    workspace: WorkspaceEntity?,
    overrides: Map<String, ToolOverride>,
    excludeSubagent: Boolean = false,
    excludeBackgroundShell: Boolean = false,
    disabledTools: Set<String> = emptySet(),
): Map<String, String> {
    // 非 READY / 缺失工作区不声明任何工具：全部可配置 ID 进禁用面
    val enabled = workspace?.let(::declaredWorkspaceToolIds).orEmpty()
    val guarded = if (workspace?.mode == WorkspaceMode.FREEHAND) {
        WorkspaceToolEnablement.actionIds + BuiltinToolIds.CODEMODE
    } else {
        WorkspaceToolEnablement.actionIds
    }
    return forbiddenWireNameMap(overrides, guarded) {
        it !in enabled ||
            excludeSubagent && it == BuiltinToolIds.SUBAGENT ||
            excludeBackgroundShell && it in WorkspaceToolEnablement.backgroundShellIds ||
            disabledTools.isNotEmpty() && BuiltinToolCatalog.require(it).resolvedName(overrides) in disabledTools
    }
}

/** 全部可配置稳定 ID 的禁用别名表（工作区缺失/不可用的 all-forbidden 口径）。 */
internal fun forbiddenAllWorkspaceToolNames(
    overrides: Map<String, ToolOverride>,
): Map<String, String> = forbiddenWireNameMap(
    overrides,
    WorkspaceToolEnablement.actionIds,
) { true }

/**
 * 禁用面的 wire 名映射：每个进禁用面的 stableId 同时保护**稳定原名与 Override
 * 生效名**（customBody/choice 可用任一形态把禁用工具写回 wire）。同一 wire 名
 * 被两个不同 stableId 声明（Override 互相撞名）是显式冲突，抛
 * [ForbiddenWorkspaceToolNameException]，绝不用 associate 静默覆盖隐藏冲突。
 */
private fun forbiddenWireNameMap(
    overrides: Map<String, ToolOverride>,
    guarded: Set<String>,
    include: (String) -> Boolean,
): Map<String, String> {
    val map = LinkedHashMap<String, String>()
    fun claim(wireName: String, stableId: String) {
        val existing = map[wireName]
        if (existing != null && existing != stableId) {
            throw ForbiddenWorkspaceToolNameException(wireName, stableId)
        }
        map[wireName] = stableId
    }
    for (id in guarded) {
        if (!include(id)) continue
        val wire = BuiltinToolCatalog.require(id).resolvedName(overrides)
        val isDerived = id in WorkspaceToolEnablement.discoveryIds || id in WorkspaceToolEnablement.backgroundShellIds
        if (!isDerived || wire == id) claim(id, id)
        claim(wire, id)
    }
    return map
}

/** 精确 wireName→Tool 映射；任何重名（含 Override 撞名/MCP 撞名）抛异常。 */
internal fun buildToolBindings(tools: List<Tool>): Map<String, Tool> {
    val bindings = LinkedHashMap<String, Tool>(tools.size)
    for (tool in tools) {
        val previous = bindings.put(tool.name, tool)
        if (previous != null) throw DuplicateToolWireNameException(tool.name)
    }
    return bindings
}

/** 启用工具 wire 名撞上禁用 workspace 别名 → 显式冲突，不静默删改。 */
internal fun checkForbiddenNameConflicts(
    tools: List<Tool>,
    forbidden: Map<String, String>?,
) {
    if (forbidden.isNullOrEmpty()) return
    for (tool in tools) {
        val stableId = forbidden[tool.name] ?: continue
        throw ForbiddenWorkspaceToolNameException(tool.name, stableId)
    }
}

/**
 * 守卫的 DB 验证部分（[WorkspaceToolRunner.validate] 的实现体）：重读实体后逐项校验，
 * 拒绝抛 [WorkspaceToolUnavailableException]；必须在准入临界区内、任何 side effect
 * （日志/metadata/bash）之前执行。
 */
internal fun requireWorkspaceToolAdmissible(
    identity: WorkspaceToolIdentity,
    workspace: WorkspaceEntity?,
    viewEpoch: Long = 0L,
    caller: WorkspaceToolCaller = WorkspaceToolCaller.PARENT,
    sandboxToken: String? = null,
) {
    val entity = workspace
        ?: throw WorkspaceToolUnavailableException(
            identity,
            WorkspaceToolUnavailableException.Reason.WORKSPACE_MISSING,
            "Workspace ${identity.workspaceId} no longer exists",
        )
    if (entity.id != identity.workspaceId) {
        throw WorkspaceToolUnavailableException(
            identity,
            WorkspaceToolUnavailableException.Reason.WORKSPACE_MISSING,
            "Workspace id mismatch: ${entity.id} != ${identity.workspaceId}",
        )
    }
    if ((identity.stableId == BuiltinToolIds.SUBAGENT || identity.stableId == BuiltinToolIds.CODEMODE) &&
        identity.implementationId != entity.toolImplementationId(identity.stableId)
    ) {
        throw WorkspaceToolUnavailableException(identity,
            WorkspaceToolUnavailableException.Reason.CONFIG_INVALID,
            "Workspace subagent catalogue or defaults changed; request a fresh tool snapshot")
    }
    if (identity.stableId == BuiltinToolIds.CODEMODE) {
        if (!entity.hasToolBackend(BuiltinToolIds.CODEMODE)) {
            throw WorkspaceToolUnavailableException(
                identity,
                WorkspaceToolUnavailableException.Reason.NOT_READY,
                "Workspace ${identity.workspaceId} files area is unavailable (status=${entity.shellStatus})",
            )
        }
        if (entity.effectiveCodemodeMode == CodemodeMode.OFF) {
            throw WorkspaceToolUnavailableException(
                identity,
                WorkspaceToolUnavailableException.Reason.TOOL_DISABLED,
                "Codemode is disabled for workspace ${identity.workspaceId}",
            )
        }
        val currentMode = entity.mode.wireName()
        if (identity.mode != currentMode) {
            throw WorkspaceToolUnavailableException(
                identity,
                WorkspaceToolUnavailableException.Reason.MODE_MISMATCH,
                "Codemode identity (mode=${identity.mode}) does not match workspace mode $currentMode",
            )
        }
        val currentFingerprint = workspaceToolViewFingerprint(entity, viewEpoch, sandboxToken)
        if (identity.viewFingerprint != null && identity.viewFingerprint != currentFingerprint) {
            throw WorkspaceToolUnavailableException(
                identity,
                WorkspaceToolUnavailableException.Reason.VIEW_STALE,
                "Workspace view fingerprint changed (was ${identity.viewFingerprint}, now $currentFingerprint)",
            )
        }
        return
    }
    if (caller == WorkspaceToolCaller.PARENT && entity.effectiveCodemodeMode == CodemodeMode.ONLY) {
        throw WorkspaceToolUnavailableException(
            identity,
            WorkspaceToolUnavailableException.Reason.MODE_MISMATCH,
            "Workspace ${identity.workspaceId} is in Codemode ONLY mode; invoke '${identity.stableId}' inside codemode",
        )
    }
    if (!entity.hasToolBackend(identity.stableId)) {
        throw WorkspaceToolUnavailableException(
            identity,
            WorkspaceToolUnavailableException.Reason.NOT_READY,
            "Workspace ${identity.workspaceId} shell status is ${entity.shellStatus}, not READY",
        )
    }
    val currentMode = entity.mode.wireName()
    val isExtraFreehandShell = entity.mode == WorkspaceMode.FREEHAND &&
        identity.stableId == BuiltinToolIds.WORKSPACE_SHELL &&
        identity.implementationId == EXTRA_FREEHAND_SHELL_IMPLEMENTATION_ID
    if (identity.mode != currentMode ||
        (!isExtraFreehandShell && identity.stableId !in WorkspaceToolEnablement.actionsFor(entity.mode)) ||
        (identity.stableId == BuiltinToolIds.BASH && identity.implementationId != entity.toolImplementationId(identity.stableId))
    ) {
        throw WorkspaceToolUnavailableException(
            identity,
            WorkspaceToolUnavailableException.Reason.MODE_MISMATCH,
            "Tool '${identity.stableId}' (mode=${identity.mode}) does not belong to mode $currentMode",
        )
    }
    val enabled = if (entity.mode == WorkspaceMode.FREEHAND) {
        entity.isFreehandCommandEnabled()
    } else {
        WorkspaceToolEnablement.tryParse(entity.toolEnablement)?.toolEnabled(identity.stableId)
            ?: throw WorkspaceToolUnavailableException(
                identity,
                WorkspaceToolUnavailableException.Reason.CONFIG_INVALID,
                "Workspace ${identity.workspaceId} tool_enablement is corrupt; refusing execution",
            )
    }
    if (!enabled) {
        throw WorkspaceToolUnavailableException(
            identity,
            WorkspaceToolUnavailableException.Reason.TOOL_DISABLED,
            "Workspace tool '${identity.stableId}' is disabled",
        )
    }
    val currentFingerprint = workspaceToolViewFingerprint(entity, viewEpoch, sandboxToken)
    if (identity.viewFingerprint != null && identity.viewFingerprint != currentFingerprint) {
        throw WorkspaceToolUnavailableException(
            identity,
            WorkspaceToolUnavailableException.Reason.VIEW_STALE,
            "Workspace view fingerprint changed (was ${identity.viewFingerprint}, now $currentFingerprint)",
        )
    }
}

/**
 * 准入失败的普通工具结果（status=unavailable）。非空输出 → 终止 pending、不冒充
 * 成功执行；结构化字段供模型与上层判定。
 */
internal fun workspaceToolUnavailableParts(
    identity: WorkspaceToolIdentity,
    reason: WorkspaceToolUnavailableException.Reason,
    detail: String?,
): List<UIMessagePart> = listOf(
    UIMessagePart.Text(
        buildJsonObject {
            put("status", "unavailable")
            put("reason", reason.name)
            put("tool", identity.stableId)
            put("error", detail ?: "workspace tool is unavailable")
        }.toString(),
    ),
)

/**
 * 已开始执行后被策略变更取消的普通工具结果（status=outcome_unknown）。
 * `started=true` 明确声明该调用可能已产生部分副作用，不冒充零执行。
 */
internal fun workspaceToolOutcomeUnknownParts(
    identity: WorkspaceToolIdentity,
    detail: String?,
): List<UIMessagePart> = listOf(
    UIMessagePart.Text(
        buildJsonObject {
            put("status", "outcome_unknown")
            put("started", JsonPrimitive(true))
            put("tool", identity.stableId)
            put(
                "error",
                detail ?: "workspace operation was cancelled by a workspace configuration change; " +
                    "the call may have partially executed",
            )
        }.toString(),
    ),
)

/**
 * 双执行守卫包装：对 [Tool.execute] 与 [Tool.executeWithContext]（若有）统一在最前
 * 做准入（validate 经 [toolRunner] 进入 admission lock 做最新 DB 读），再执行真实 body。
 *
 * 结果语义（异常分类严格按类型，不靠字符串/class name 判别）：
 * - [WorkspaceToolUnavailableException] / gate 的 [WorkspaceUnavailableException]
 *   → 普通工具结果 status=unavailable（未开始，明确零执行）；
 * - [WorkspacePolicyCancellationException]（gate victim 取消，已开始）
 *   → 普通工具结果 status=outcome_unknown 且 started=true；
 * - 其余 CancellationException 经 [ensureActive] 判别：调用方协程已取消→原样重抛；
 *   仍 active 的非策略 CE 不属于本守卫分类，同样原样传播（不吞为工具结果）；
 * - runner/body 其他异常原样传播。
 */
internal fun Tool.withWorkspaceExecutionGuard(
    identity: WorkspaceToolIdentity,
    loadWorkspace: suspend (String) -> WorkspaceEntity?,
    toolRunner: WorkspaceToolRunner?,
    caller: WorkspaceToolCaller,
    workspaceRepository: WorkspaceRepository? = null,
    filesScope: String? = null,
): Tool {
    val wireName = name

    suspend fun admit(
        toolCallId: String?,
        args: JsonElement,
        body: suspend () -> List<UIMessagePart>,
    ): List<UIMessagePart> {
        val writes = identity.implementationId == FREEHAND_BASH_IMPLEMENTATION_ID ||
            identity.stableId == BuiltinToolIds.WORKSPACE_SHELL || identity.stableId == BuiltinToolIds.BASH ||
            workspaceToolWritesFiles(identity.stableId, args)
        val admission = WorkspaceToolCallAdmission(
            identity = identity,
            wireName = wireName,
            caller = caller,
            toolCallId = toolCallId,
            expectedToolEpoch = identity.activationEpoch,
            writesFiles = writes,
            writeTargets = if (writes && workspaceRepository != null && args is JsonObject) suspend {
                val workspace = loadWorkspace(identity.workspaceId)
                if (workspace == null) emptyList() else ToolReview.writeTargets(
                    workspaceRepository, workspace, identity.stableId, args, filesScope, cwd = null,
                )
            } else null,
        )
        suspend fun execute() = body().also {
            if (writes) currentCoroutineContext()[ToolReview.Execution]?.verifyWrite()
        }
        val validate: suspend () -> Unit = {
            val currentWorkspace = loadWorkspace(identity.workspaceId)
            val currentSandboxToken = if (currentWorkspace?.isSandbox == true) {
                workspaceRepository?.sandboxViewToken(identity.workspaceId)
            } else {
                null
            }
            requireWorkspaceToolAdmissible(
                identity = identity,
                workspace = currentWorkspace,
                viewEpoch = toolRunner?.currentEpochs(identity.workspaceId)?.viewEpoch ?: 0L,
                caller = caller,
                sandboxToken = currentSandboxToken,
            )
        }
        return try {
            // 进程 nonce 比对先于一切准入/body：签发身份与当前 runner 分属不同
            // 激活会话（如同进程换 gate 实例）一律拒绝，不让旧会话工具复活。
            val runnerSession = toolRunner?.activationSession
            if (runnerSession != null && identity.activationSession != runnerSession) {
                throw WorkspaceToolUnavailableException(
                    identity,
                    WorkspaceToolUnavailableException.Reason.SESSION_MISMATCH,
                    "Tool identity was issued under a different activation session",
                )
            }
            if (toolRunner != null) {
                // gate 准入：validate 在 admission lock 内跑最新 DB 读
                toolRunner.run(admission, validate, ::execute)
            } else {
                // 无 gate：守卫自行验证后直跑 body
                validate()
                execute()
            }
        } catch (policyCancelled: WorkspacePolicyCancellationException) {
            // 强类型政策取消：已开始执行被配置变更打断 → outcome_unknown。
            // 但若调用方协程同时已被用户整体取消，绝不能吞掉 user CE 伪报成功
            // 结束——先 ensureActive 让真实取消传播，仍 active 才归 outcome_unknown。
            currentCoroutineContext().ensureActive()
            workspaceToolOutcomeUnknownParts(identity, policyCancelled.message)
        } catch (denied: WorkspaceToolUnavailableException) {
            workspaceToolUnavailableParts(denied.identity, denied.reason, denied.message)
        } catch (gateDenied: WorkspaceUnavailableException) {
            // 防御：适配层若原样抛 gate 拒绝,仍归入 unavailable（不丢 reason 语义到输出）
            workspaceToolUnavailableParts(
                identity,
                WorkspaceToolUnavailableException.Reason.GATE_DENIED,
                gateDenied.message,
            )
        } catch (cancelled: CancellationException) {
            // 调用方协程真实取消 → ensureActive 重抛；仍 active 的非策略 CE
            // 不是本守卫的归口（可能来自操作内部），同样传播不误分类。
            currentCoroutineContext().ensureActive()
            throw cancelled
        }
    }

    return copy(
        // 双保险：守卫包装把 workspaceIdentity 定格为签发身份——直接对裸 Tool
        // 调用守卫（如测试 dummy）也保证身份非 null，与 buildWorkspaceTools
        // 的 guard copy 同源。
        workspaceIdentity = identity,
        execute = { args -> admit(null, args) { execute(args) } },
        executeWithContext = executeWithContext?.let { original ->
            { args: kotlinx.serialization.json.JsonElement, ctx: ToolExecutionContext ->
                admit(ctx.toolCallId, args) { original(args, ctx) }
            }
        },
    )
}

/**
 * 工作区工具切片快照的统一天装配入口（Factory 父面与子代理 child 共用）：
 * 候选→过滤→守卫包装，并附带能力/禁用别名/wire 策略。
 *
 * - [overrides] 在本函数内对切片工具应用一次（改名/描述/prompt 插值），
 *   [placeholders] 为插值表（child 传空 map 即不应用 Override）；调用方不得
 *   再对切片工具二次 applyBuiltinOverrides——Override 名恰为另一 builtin ID
 *   时二次套用会按别人 spec 重写 name/schema/prompt，身份与 wire 名错位；
 * - [capabilities].availableToolNames 直接用切片工具的最终 wire 名（已是
 *   Override 后名，与 bindings/forbidden 同源）；
 * - 非 READY 实体也返回非 null capabilities（空能力面），供提示层不做旧式回退；
 * - [isCurrent] 捕获装配时刻的 runner 双 epoch/激活 nonce/准入阻塞态：之后任一
 *   变化（policy/view epoch、session、closed/sealed/quarantined）即返回 false，
 *   调用方须整份重建快照（不消息/schema 混版）。无 runner 时恒 true。
 */
internal fun createWorkspaceToolSnapshot(
    workspace: WorkspaceEntity,
    workspaceRepository: WorkspaceRepository?,
    cwd: String? = null,
    subagentHost: WorkspaceSubagentHost? = null,
    includeSubagent: Boolean = true,
    toolRunner: WorkspaceToolRunner? = null,
    caller: WorkspaceToolCaller = WorkspaceToolCaller.PARENT,
    loadWorkspace: suspend (String) -> WorkspaceEntity?,
    overrides: Map<String, ToolOverride> = emptyMap(),
    placeholders: Map<String, String> = emptyMap(),
    /** gate.withSnapshot 锁内读取时刻的双 epoch；null 时回落 runner.currentEpochs（无 gate→0） */
    snapshotEpochs: WorkspaceEpochs? = null,
    /** Guest targets validated from the same request snapshot (never host source paths). */
    exposedTargets: Set<String> = workspace.exposedMountTargets(),
    /** Working-directory confinement of this request; null = whole workspace. */
    filesScope: String? = null,
    /** Raw configured remote directory path (when workspace.isSsh == true). */
    remotePath: String? = null,
    /** Final wire name of the skill loader tool in this request; null when unavailable. */
    useSkillWireName: String? = BuiltinToolIds.USE_SKILL,
    texts: PromptTexts = PromptTexts.ORIGINAL_EN,
    childToolIds: Set<String>? = null,
    disabledTools: Set<String> = emptySet(),
    backgroundContext: WorkspaceBackgroundContext? = null,
    /** Cloud sandbox prompt & identity metadata (zero-network, populated when workspace.isSandbox == true). */
    sandboxWorkspaceDir: String? = null,
    sandboxEffectivePublicHost: String? = null,
    sandboxPublicAccessEnabled: Boolean = !sandboxEffectivePublicHost.isNullOrBlank(),
    sandboxIdleMinutes: Int? = null,
    sandboxAutoPause: Boolean = true,
    sandboxViewToken: String? = null,
): WorkspaceToolSnapshot {
    // 切片工具在此统一过 Override（有且仅有一次）：wire 名、bindings、
    // capabilities.availableToolNames、禁用别名全部以最终发出名同源。
    val freehand = workspace.mode == WorkspaceMode.FREEHAND
    val catalog = if (!freehand && includeSubagent && subagentHost != null) {
        captureSubagentCatalog(workspace, subagentHost)
    } else null
    val effectiveBackgroundContext = if (caller != WorkspaceToolCaller.SUBAGENT_CHILD) backgroundContext else null
    val candidates = buildWorkspaceTools(
        workspace = workspace,
        workspaceRepository = workspaceRepository,
        cwd = cwd,
        subagentHost = subagentHost,
        includeSubagent = includeSubagent,
        toolRunner = toolRunner,
        caller = caller,
        loadWorkspace = loadWorkspace,
        subagentCatalog = catalog,
        filesScope = filesScope,
        remotePath = remotePath,
        allowedStableIds = childToolIds,
        backgroundContext = effectiveBackgroundContext,
        sandboxWorkspaceDir = sandboxWorkspaceDir,
        sandboxEffectivePublicHost = sandboxEffectivePublicHost,
        sandboxPublicAccessEnabled = sandboxPublicAccessEnabled,
        sandboxViewToken = sandboxViewToken,
    )
    val remoteContext = if (workspace.isSsh) {
        me.rerere.rikkihub.data.workspace.buildRemotePromptContext(remotePath, filesScope)
    } else {
        null
    }
    if (catalog?.available?.isNotEmpty() == true && subagentHost != null &&
        candidates.any { it.workspaceIdentity?.stableId == BuiltinToolIds.SUBAGENT } &&
        (subagentHost.parentAssistant.customBodies + subagentHost.parentModel.customBodies).any {
            it.key.substringBefore('.').substringBefore('[').substringBefore('/') in setOf("tools", "functions")
        }) {
        // A raw declaration override could replace the selector enum/directory with disabled roles.
        // Fail closed rather than silently remove user configuration or expose a second tool surface.
        error("Raw custom body tool declarations cannot override the workspace subagent preset catalogue")
    }
    // Overrides intentionally replace the static description. Finalize the mandatory directory
    // from the very same captured catalogue used by parameters/dispatch, once and only once.
    val defaultDescriptionOverride: ((String) -> String?)? = when {
        workspace.isSandbox -> { id ->
            me.rerere.rikkihub.data.workspace.sandboxWorkspaceToolDescription(
                stableId = id,
                workspaceDir = sandboxWorkspaceDir,
                effectivePublicHost = sandboxEffectivePublicHost,
                publicAccessEnabled = sandboxPublicAccessEnabled,
            )
        }
        remoteContext != null -> { id ->
            me.rerere.rikkihub.data.workspace.remoteWorkspaceToolDescription(
                stableId = id,
                context = remoteContext,
                texts = texts,
            )
        }
        else -> null
    }
    val disabledNames = if (freehand) {
        val commandDisabled = listOf(BuiltinToolIds.BASH, BuiltinToolIds.WORKSPACE_SHELL).any { id ->
            id in disabledTools || BuiltinToolCatalog.require(id).resolvedName(overrides) in disabledTools
        }
        if (commandDisabled || workspace.remoteEnabled && filesScope != null) {
            disabledTools + BuiltinToolCatalog.require(BuiltinToolIds.BASH).resolvedName(overrides)
        } else disabledTools
    } else disabledTools
    val readDisabled = BuiltinToolCatalog.require(BuiltinToolIds.WORKSPACE_READ_FILE).resolvedName(overrides) in disabledNames
    val shellDisabled = BuiltinToolCatalog.require(BuiltinToolIds.WORKSPACE_SHELL).resolvedName(overrides) in disabledNames
    val tools = candidates.applyBuiltinOverrides(
        overrides = overrides,
        placeholders = placeholders,
        defaultDescriptionOverride = defaultDescriptionOverride,
        remoteEnabled = workspace.isSsh,
        allowRealAbsolutePath = remoteContext?.allowRealAbsolutePathInFileTools == true,
        texts = texts,
    ).mapNotNull { tool ->
        val sid = tool.workspaceIdentity?.stableId
        if (tool.name in disabledNames ||
            (readDisabled && sid in WorkspaceToolEnablement.discoveryIds) ||
            (shellDisabled && sid in WorkspaceToolEnablement.backgroundShellIds)
        ) return@mapNotNull null
        if (sid == BuiltinToolIds.SUBAGENT && catalog?.available?.isNotEmpty() == true) {
            tool.copy(description = tool.description + "\n\n" + subagentPresetDirectory(catalog.available, catalog.allowGeneric))
        } else tool
    }
    val capturedEpochs = snapshotEpochs ?: toolRunner?.currentEpochs(workspace.id)
    val capturedSession = toolRunner?.activationSession
    val capturedBlocked = toolRunner?.isWorkspaceBlocked(workspace.id) ?: false
    val policyEpoch = capturedEpochs?.policyEpoch ?: 0L
    val viewFingerprint = workspaceToolViewFingerprint(workspace, capturedEpochs?.viewEpoch ?: 0L, sandboxViewToken)
    val capabilities = WorkspaceRequestCapabilities(
        workspaceId = workspace.id,
        workspaceName = workspace.name,
        availableToolNames = tools.associate { it.workspaceIdentity!!.stableId to it.name },
        instructionsCwd = cwd,
        instructionsEligible = workspace.filesReady && !freehand,
        exposedTargets = exposedTargets,
        policyEpoch = policyEpoch,
        viewFingerprint = viewFingerprint,
        filesScope = filesScope,
        rootfsEnvironment = rootfsEnvironmentPromptLines(workspaceRepository?.rootfsEnvironment(workspace), deviceCpuArch, texts),
        remoteEnabled = workspace.remoteEnabled,
        remotePath = if (workspace.isSsh) remotePath else null,
        shellReady = workspace.shellReady,
        useSkillWireName = useSkillWireName.takeUnless { freehand },
        effectiveReminderOverrides = overrides,
        backendKind = workspace.backendKind,
        sandboxWorkspaceDir = if (workspace.isSandbox) sandboxWorkspaceDir else null,
        sandboxEffectivePublicHost = if (workspace.isSandbox) sandboxEffectivePublicHost else null,
        sandboxPublicAccessEnabled = if (workspace.isSandbox) sandboxPublicAccessEnabled else false,
        sandboxIdleMinutes = if (workspace.isSandbox) sandboxIdleMinutes else null,
        sandboxAutoPause = if (workspace.isSandbox) sandboxAutoPause else true,
    )
    val forbidden = forbiddenWorkspaceToolNames(
        workspace, overrides,
        excludeSubagent = caller == WorkspaceToolCaller.PARENT &&
            tools.none { it.workspaceIdentity?.stableId == BuiltinToolIds.SUBAGENT },
        excludeBackgroundShell = effectiveBackgroundContext == null ||
            tools.none { it.workspaceIdentity?.stableId in WorkspaceToolEnablement.backgroundShellIds },
        disabledTools = disabledNames,
    )
    val codemodeNestedTools = if (caller == WorkspaceToolCaller.PARENT && workspace.filesReady &&
        workspace.effectiveCodemodeMode != CodemodeMode.OFF
    ) {
        buildWorkspaceTools(
            workspace = workspace,
            workspaceRepository = workspaceRepository,
            cwd = cwd,
            subagentHost = subagentHost,
            includeSubagent = includeSubagent,
            toolRunner = toolRunner,
            caller = WorkspaceToolCaller.CODEMODE_NESTED,
            loadWorkspace = loadWorkspace,
            subagentCatalog = catalog,
            filesScope = filesScope,
            remotePath = remotePath,
            backgroundContext = effectiveBackgroundContext,
            sandboxWorkspaceDir = sandboxWorkspaceDir,
            sandboxEffectivePublicHost = sandboxEffectivePublicHost,
            sandboxPublicAccessEnabled = sandboxPublicAccessEnabled,
            sandboxViewToken = sandboxViewToken,
        ).applyBuiltinOverrides(
            overrides = overrides,
            placeholders = placeholders,
            defaultDescriptionOverride = defaultDescriptionOverride,
            remoteEnabled = workspace.isSsh,
            allowRealAbsolutePath = remoteContext?.allowRealAbsolutePathInFileTools == true,
            texts = texts,
        ).mapNotNull { tool ->
            val sid = tool.workspaceIdentity?.stableId
            if (tool.name in disabledNames ||
                (readDisabled && sid in WorkspaceToolEnablement.discoveryIds) ||
                (shellDisabled && sid in WorkspaceToolEnablement.backgroundShellIds)
            ) return@mapNotNull null
            if (sid == BuiltinToolIds.SUBAGENT && catalog?.available?.isNotEmpty() == true) {
                tool.copy(description = tool.description + "\n\n" + subagentPresetDirectory(catalog.available, catalog.allowGeneric))
            } else tool
        }
    } else {
        emptyList()
    }
    return WorkspaceToolSnapshot(
        tools = tools,
        capabilities = capabilities.copy(
            reminderPrompt = if (freehand) "" else workspaceReminderPrompt(
                workspaceName = workspace.name,
                exposedTargets = exposedTargets,
                cwd = cwd,
                overrides = overrides,
                capabilities = capabilities,
                texts = texts,
            ),
        ),
        forbidden = forbidden,
        wirePolicy = WorkspaceToolWirePolicy(
            forbiddenWireNames = forbidden.keys,
            freehandCommandName = if (freehand) tools.singleOrNull()?.name else null,
            workspaceId = workspace.id,
            policyEpoch = policyEpoch,
            viewFingerprint = viewFingerprint,
        ),
        policyEpoch = policyEpoch,
        viewFingerprint = viewFingerprint,
        texts = texts,
        workspaceEntity = workspace,
        codemodeNestedTools = codemodeNestedTools,
        isCurrent = {
            sliceIsCurrent(toolRunner, workspace.id, capturedEpochs, capturedSession, capturedBlocked)() &&
                (catalog == null || subagentHost?.settingsStore?.settingsFlow?.value?.providers == catalog.providerSnapshot)
        },
    )
}

/**
 * 工作区不可用（缺失/closed/quarantined）时的显式空切片：tools 空、
 * capabilities 空表（非 null，提示层不走旧式固定清单回退）、forbidden 为
 * all-forbidden 口径（稳定原名+Override 生效名全保护）。
 */
internal fun unavailableWorkspaceToolSlice(
    workspaceId: String,
    overrides: Map<String, ToolOverride>,
    toolRunner: WorkspaceToolRunner?,
    /** 捕获时刻的 gate 读数；catch(closed) 路径传 runner 当前读数 */
    snapshotEpochs: WorkspaceEpochs? = null,
    blockedAtCapture: Boolean = false,
    texts: PromptTexts = PromptTexts.ORIGINAL_EN,
): WorkspaceToolSnapshot {
    val capturedEpochs = snapshotEpochs ?: toolRunner?.currentEpochs(workspaceId)
    val capturedSession = toolRunner?.activationSession
    val forbidden = forbiddenAllWorkspaceToolNames(overrides)
    val capabilities = WorkspaceRequestCapabilities(
        workspaceId = workspaceId,
        workspaceName = "",
        availableToolNames = emptyMap(),
        instructionsEligible = false,
        exposedTargets = emptySet(),
        policyEpoch = capturedEpochs?.policyEpoch ?: 0L,
        viewFingerprint = null,
    )
    return WorkspaceToolSnapshot(
        tools = emptyList(),
        capabilities = capabilities.copy(
            reminderPrompt = workspaceReminderPrompt(
                workspaceName = "",
                exposedTargets = emptySet(),
                cwd = null,
                overrides = overrides,
                capabilities = capabilities,
                texts = texts,
            ),
        ),
        texts = texts,
        forbidden = forbidden,
        wirePolicy = WorkspaceToolWirePolicy(
            forbiddenWireNames = forbidden.keys,
            workspaceId = workspaceId,
            policyEpoch = capturedEpochs?.policyEpoch,
            viewFingerprint = null,
        ),
        policyEpoch = capturedEpochs?.policyEpoch ?: 0L,
        viewFingerprint = null,
        isCurrent = sliceIsCurrent(
            toolRunner, workspaceId, capturedEpochs, capturedSession, blockedAtCapture,
        ),
    )
}

/**
 * 切片/快照时效闭包：装配时刻捕获的 epoch+session+阻塞态与 runner 当前读数比对。
 * 等值且阻塞态未变 → true；任何漂移 → false（调用方整份重建）。无 runner → 恒 true。
 */
private fun sliceIsCurrent(
    toolRunner: WorkspaceToolRunner?,
    workspaceId: String,
    capturedEpochs: WorkspaceEpochs?,
    capturedSession: String?,
    capturedBlocked: Boolean,
): () -> Boolean = {
    val runner = toolRunner
    when {
        runner == null -> true
        runner.activationSession != capturedSession -> false
        runner.currentEpochs(workspaceId) != capturedEpochs -> false
        else -> runner.isWorkspaceBlocked(workspaceId) == capturedBlocked
    }
}

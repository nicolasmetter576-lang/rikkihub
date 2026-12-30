package me.rerere.rikkihub.data.workspace

import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.workspace.ssh.WorkspaceBackendKind

/**
 * 单个 provider 请求的工作区能力快照（提示/输出按真实能力渲染）。
 *
 * 由 ChatToolFactory 在装配 ChatToolSnapshot 时一次性构造，经
 * `TransformerContext.workspaceCapabilities` 传给输入 transformer；
 * 不依赖 WorkspaceEntity / Android，纯 Kotlin 可 JVM 单测。
 *
 * 请求绑定了工作区时非 null，未 READY/已失效也提供空能力面；null = 未传快照的旧调用。
 * 提示与工具表同源，动态请求不重新查 DB 或借用旧固定清单。
 *
 * @property availableToolNames 已启用的工作区工具：stableId → 本次请求实际 wire 名
 *   （ToolOverride 改名后的发出名）。禁用工具与模式外工具不出现在此表。
 * @property exposedTargets 挂载目标快照（`/skills`/`/upload`/`/tool_outputs`/
 *   `/subagent_runs`，设备视图落地后含 `/device/<alias>`）。
 * @property policyEpoch 装配时刻的 workspace 策略 epoch（tool_enablement 等准入策略；
 *   见 WorkspaceRuntimeGate.currentEpochs）。无 gate 来源时传 0。
 * @property viewFingerprint 装配时刻的视图指纹（binding 签发用的
 *   workspaceToolViewFingerprint / 未来 merged view 指纹），无则 null。
 */
/**
 * 多工作区提示词总览中的单个工作区摘要信息（纯数据，无 Android/DB 依赖）。
 * 单工作区时 [WorkspaceRequestCapabilities.boundWorkspaces] 为空，完全沿用旧单区模板。
 */
data class BoundWorkspacePromptInfo(
    val workspaceId: String,
    val workspaceName: String,
    val label: String,
    val isPrimary: Boolean,
    val remoteEnabled: Boolean,
    val remotePath: String?,
    val freehandMode: Boolean,
    val filesReady: Boolean,
    val shellReady: Boolean,
    val unavailableReason: String? = null,
    val cwd: String? = null,
    val filesScope: String? = null,
    val exposedTargets: Set<String> = emptySet(),
    val availableToolNames: Map<String, String> = emptyMap(),
    val rootfsEnvironment: String = "",
    val codemodeMode: CodemodeMode = CodemodeMode.OFF,
    val codemodeCallableTools: Map<String, String> = emptyMap(),
    val backendKind: WorkspaceBackendKind = if (remoteEnabled) WorkspaceBackendKind.SSH_DIRECT else WorkspaceBackendKind.LOCAL,
    val sandboxWorkspaceDir: String? = null,
    val sandboxEffectivePublicHost: String? = null,
    val sandboxPublicAccessEnabled: Boolean = false,
    val sandboxIdleMinutes: Int? = null,
    val sandboxAutoPause: Boolean = true,
) {
    val isSsh: Boolean get() = backendKind == WorkspaceBackendKind.SSH_DIRECT
    val isSandbox: Boolean get() = backendKind == WorkspaceBackendKind.SANDBOX
}

data class WorkspaceRequestCapabilities(
    val workspaceId: String,
    val workspaceName: String,
    val availableToolNames: Map<String, String>,
    val exposedTargets: Set<String>,
    val policyEpoch: Long = 0L,
    val viewFingerprint: String? = null,
    /** Fully rendered reminder from this same request snapshot (including current overrides). */
    val reminderPrompt: String? = null,
    /** Captured cwd, including explicit null; never borrow a later/earlier context cwd. */
    val instructionsCwd: String? = null,
    /** READY is independent of tool enablement. Unavailable/legacy snapshots default closed. */
    val instructionsEligible: Boolean = false,
    /** FILES directory the agent is confined to in this request; null = whole workspace. */
    val filesScope: String? = null,
    /** Rendered `{{rootfs_environment}}` lines (shell + distribution) captured with this snapshot. */
    val rootfsEnvironment: String = "",
    /** Remote SSH workspaces: shell tools execute on the remote PC and cannot access phone-local `/tool_outputs` or `/subagent_runs`. */
    val remoteEnabled: Boolean = false,
    /** Raw configured remote directory path (never trimmed) captured for remote prompt/tool rendering. */
    val remotePath: String? = null,
    /** Whether a Linux/remote shell environment is ready (false for lightweight no-Linux local workspaces). */
    val shellReady: Boolean = true,
    /** Final wire name of the skill loader tool in this request; null when no skill tool is declared (e.g. no enabled skills or subagent child). */
    val useSkillWireName: String? = BuiltinToolIds.USE_SKILL,
    /** Effective overrides captured at snapshot time so provider wire renames re-render with the same overrides. */
    val effectiveReminderOverrides: Map<String, me.rerere.rikkihub.data.ai.tools.ToolOverride>? = null,
    /** Active Codemode mode for this request (`OFF` keeps prompts/surfaces byte-for-byte identical). */
    val codemodeMode: CodemodeMode = CodemodeMode.OFF,
    /** Stable ID -> JS identifier inside `tools.*` for tools callable inside Codemode. */
    val codemodeCallableTools: Map<String, String> = emptyMap(),
    /** Pre-rendered Codemode routing note (`HYBRID`) or compact TS catalog (`ONLY`) injected outside user templates. */
    val codemodeCatalogBlock: String = "",
    /** Final wire name of `codemode` when exposed in this request. */
    val codemodeWireName: String? = null,
    /** Total tools callable inside Codemode (for context usage breakdown UI). */
    val codemodeManagedToolCount: Int = 0,
    /** Deferred MCP tools callable inside Codemode without top-level schema bloat. */
    val codemodeDeferredMcpCount: Int = 0,
    /** 多工作区绑定时的有序工作区能力摘要；单区为空列表以保持旧模板与旧行为逐字节一致。 */
    val boundWorkspaces: List<BoundWorkspacePromptInfo> = emptyList(),
    /** 后端类型：LOCAL / SSH_DIRECT / SANDBOX（默认由 remoteEnabled 兼容派生）。 */
    val backendKind: WorkspaceBackendKind = if (remoteEnabled) WorkspaceBackendKind.SSH_DIRECT else WorkspaceBackendKind.LOCAL,
    /** 云沙箱工作目录（如 `/home/user`），仅 SANDBOX 有效。 */
    val sandboxWorkspaceDir: String? = null,
    /** 方案 A 生效公网主机（`<sandboxId>.<domain>`）；仅活实例、非 LOST 且公网开启时非空，关闭/未建/LOST 恒 null。 */
    val sandboxEffectivePublicHost: String? = null,
    /** 方案 A 公网访问是否开启且非 LOST（含尚未懒创建的首轮对话，用于输出 `$SANDBOX_HOST` 模板与安全警示）。 */
    val sandboxPublicAccessEnabled: Boolean = false,
    /** 云沙箱空闲超时（分钟），用于公网端口失效说明。 */
    val sandboxIdleMinutes: Int? = null,
    /** 云沙箱空闲后是否自动暂停保留文件（false 表示直接终止并清除文件）。 */
    val sandboxAutoPause: Boolean = true,
) {
    val isSsh: Boolean get() = backendKind == WorkspaceBackendKind.SSH_DIRECT
    val isSandbox: Boolean get() = backendKind == WorkspaceBackendKind.SANDBOX
    /** [stableId] 对应的本次 wire 名（null = 未启用/不在快照）。 */
    fun wireNameOf(stableId: String): String? = availableToolNames[stableId]

    /** [stableId] 本次是否可用（顶层直接可用或 Codemode 内部可调）。 */
    fun hasTool(stableId: String): Boolean =
        stableId in availableToolNames || (codemodeMode != CodemodeMode.OFF && stableId in codemodeCallableTools)

    /**
     * 按偏好序取第一个可用回读工具的 stableId：
     * - 本地工作区：shell 族优先于查看族；
     * - 远程 SSH 工作区：shell 跑在远端电脑，读不到手机本地 `/tool_outputs` 与 `/subagent_runs`，仅允许文件读取工具；
     * - Codemode ONLY 模式：顶层折叠工具仍可通过 `codemode` 内 `tools.*` 回读 `/tool_outputs`。
     */
    val readbackStableId: String?
        get() {
            val candidates = if (remoteEnabled) LOCAL_FILE_READBACK_TOOL_IDS else READBACK_TOOL_IDS
            return candidates.firstOrNull { it in availableToolNames }
                ?: if (codemodeMode == CodemodeMode.ONLY && codemodeWireName != null) {
                    candidates.firstOrNull { it in codemodeCallableTools }
                } else {
                    null
                }
        }

    /** 任一可回读 `/tool_outputs` 的工具可用：本地为 read/bash/shell/editor 之一，远程为 read/editor 之一。 */
    val hasReadbackTool: Boolean get() = readbackStableId != null

    /** 回读工具的 wire 名（ONLY 折叠时返回 `tools.<jsName>` 供指引按脚本调用）。 */
    val readbackWireName: String?
        get() = readbackStableId?.let { id ->
            availableToolNames[id] ?: codemodeCallableTools[id]?.let { "tools.$it" }
        }

    /** `/tool_outputs` 是否在本次快照的挂载目标里。 */
    val exposesToolOutputs: Boolean get() = TOOL_OUTPUTS_GUEST_PATH in exposedTargets

    /**
     * 是否允许「截断输出全文落盘 + 回读指引」：必须同时有可回读工具与
     * `/tool_outputs` 挂载，否则只许「明确截断、不保存、不假称可回读」。
     */
    val canSaveToolOutputs: Boolean get() = exposesToolOutputs && hasReadbackTool

    companion object {
        const val TOOL_OUTPUTS_GUEST_PATH = "/tool_outputs"

        /** 可回读手机本地挂载目录的文件读取工具稳定 ID（远程工作区专用）。 */
        val LOCAL_FILE_READBACK_TOOL_IDS: List<String> = listOf(
            BuiltinToolIds.WORKSPACE_READ_FILE,
        )

        /** 可回读工具输出的稳定 ID，按提示偏好排序（shell 族优先，可直接 grep/cat）。 */
        val READBACK_TOOL_IDS: List<String> = listOf(
            BuiltinToolIds.BASH,
            BuiltinToolIds.WORKSPACE_SHELL,
            BuiltinToolIds.WORKSPACE_READ_FILE,
        )
    }
}

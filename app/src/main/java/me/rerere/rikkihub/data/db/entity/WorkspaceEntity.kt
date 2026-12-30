package me.rerere.rikkihub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.data.ai.tools.WorkspaceToolEnablement
import me.rerere.workspace.Workspace
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.ssh.WorkspaceBackendKind

enum class WorkspaceMode(val id: String) {
    NORMAL("normal"),
    FREEHAND("freehand"),
}

enum class CodemodeMode(val id: String) {
    OFF("off"),
    HYBRID("hybrid"),
    ONLY("only");

    companion object {
        /** Reads stored DB value fail-closed (unknown/corrupt falls back to OFF). */
        fun fromStored(raw: String?): CodemodeMode =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: OFF

        /** Validates explicit writes fail-closed (rejects unknown values). */
        fun parseStrict(raw: String): CodemodeMode =
            entries.firstOrNull { it.id == raw }
                ?: throw IllegalArgumentException("Invalid codemode_mode: $raw")
    }
}

enum class CodemodeApprovalPolicy(val id: String) {
    FOLLOW_TOOLS("follow_tools"),
    ALWAYS("always"),
    NEVER("never");

    companion object {
        /** Reads stored DB value fail-closed (unknown/corrupt falls back to ALWAYS). */
        fun fromStored(raw: String?): CodemodeApprovalPolicy =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: ALWAYS

        /** Validates explicit writes fail-closed (rejects unknown values). */
        fun parseStrict(raw: String): CodemodeApprovalPolicy =
            entries.firstOrNull { it.id == raw }
                ?: throw IllegalArgumentException("Invalid codemode_approval: $raw")
    }
}

@Entity(
    tableName = "workspaces",
    indices = [
        Index(value = ["root"], unique = true),
        Index(value = ["updated_at"]),
    ],
)
data class WorkspaceEntity(
    @PrimaryKey
    val id: String,
    @ColumnInfo("name")
    val name: String,
    @ColumnInfo("root")
    val root: String,
    @ColumnInfo("shell_status")
    val shellStatus: String = WorkspaceShellStatus.DISABLED.name,
    @ColumnInfo("created_at")
    val createdAt: Long,
    @ColumnInfo("updated_at")
    val updatedAt: Long,
    @ColumnInfo("last_access_at")
    val lastAccessAt: Long? = null,
    // 工具审批的用户覆盖项 (toolName -> needsApproval)，未覆盖的工具沿用默认值
    @ColumnInfo("tool_approvals", defaultValue = "{}")
    val toolApprovals: String = "{}",
    // 逐工具启用开关 (稳定内建 ID -> enabled)，默认 "{}" 缺键启用;
    // 解码/校验见 data.ai.tools.WorkspaceToolEnablement, 损坏配置 fail-closed
    @ColumnInfo("tool_enablement", defaultValue = "{}")
    val toolEnablement: String = "{}",
    @ColumnInfo("expose_upload", defaultValue = "1")
    val exposeUpload: Boolean = true,
    @ColumnInfo("expose_skills", defaultValue = "1")
    val exposeSkills: Boolean = true,
    @ColumnInfo("expose_tool_outputs", defaultValue = "1")
    val exposeToolOutputs: Boolean = true,
    @ColumnInfo("subagent_model_id")
    val subagentModelId: String? = null,
    @ColumnInfo("subagent_allow_context", defaultValue = "0")
    val subagentAllowContext: Boolean = false,
    // Strict codec: WorkspaceSubagentPresets. Corrupt stored JSON is preserved until explicit repair.
    @ColumnInfo("subagent_presets", defaultValue = "[]")
    val subagentPresets: String = "[]",
    @ColumnInfo("shell_compatibility_mode", defaultValue = "0")
    val shellCompatibilityMode: Boolean = false,
    // 会话第一条用户消息附带工作目录的一层文件列表（相当于 ls），见 data/workspace/WorkspaceFileSnapshot.kt
    @ColumnInfo("first_message_file_snapshot", defaultValue = "0")
    val firstMessageFileSnapshot: Boolean = false,
    // 文件列表展开的层数（1 = 只列工作目录本身，相当于 ls），范围见 WORKSPACE_FILE_SNAPSHOT_MAX_DEPTH
    @ColumnInfo("first_message_file_snapshot_depth", defaultValue = "1")
    val firstMessageFileSnapshotDepth: Int = 1,
    @ColumnInfo("previous_workspace_config")
    val previousWorkspaceConfig: String? = null,
    // 物理列 remote_enabled (INTEGER NOT NULL DEFAULT 0) 按固定码映射到 WorkspaceBackendKind: 0=LOCAL, 1=SSH_DIRECT, 2=SANDBOX
    @ColumnInfo("remote_enabled", defaultValue = "0")
    val backendKind: WorkspaceBackendKind = WorkspaceBackendKind.LOCAL,
    // 脚本编排（Codemode）运行方式：off | hybrid | only（DB50 -> DB51）
    @ColumnInfo("codemode_mode", defaultValue = "off")
    val codemodeMode: String = CodemodeMode.OFF.id,
    // 脚本编排三档审批策略：follow_tools | always | never（DB50 -> DB51）
    @ColumnInfo("codemode_approval", defaultValue = "follow_tools")
    val codemodeApproval: String = CodemodeApprovalPolicy.FOLLOW_TOOLS.id,
    // Linux 运行环境绑定：NULL = 独立环境，"shared" = 全局共享环境，"__legacy_unmigrated__" = DB51 一次性待迁移老行（DB51 -> DB52）
    @ColumnInfo("linux_runtime_id", defaultValue = "'__legacy_unmigrated__'")
    val linuxRuntimeId: String? = null,
    @ColumnInfo("freehand", defaultValue = "0")
    val freehand: Boolean = false,
) {
    val isLocal: Boolean
        get() = backendKind == WorkspaceBackendKind.LOCAL

    val isSsh: Boolean
        get() = backendKind == WorkspaceBackendKind.SSH_DIRECT

    val isSandbox: Boolean
        get() = backendKind == WorkspaceBackendKind.SANDBOX

    /** 兼容投影：非本地后端（SSH 或云沙箱）均为 true；需区分 SSH 与云沙箱时必须用 [isSsh] / [isSandbox] / [backendKind]。 */
    val remoteEnabled: Boolean
        get() = backendKind != WorkspaceBackendKind.LOCAL

    fun withBackendKind(kind: WorkspaceBackendKind): WorkspaceEntity = copy(backendKind = kind)

    val mode: WorkspaceMode
        get() = if (freehand) WorkspaceMode.FREEHAND else WorkspaceMode.NORMAL

    fun withMode(target: WorkspaceMode): WorkspaceEntity = copy(freehand = target == WorkspaceMode.FREEHAND)

    val previousMode: String?
        get() = previousWorkspaceConfig?.let { raw ->
            runCatching { JsonInstant.parseToJsonElement(raw).jsonObject["mode"]?.jsonPrimitive?.content }.getOrNull()
        }

    val effectiveCodemodeMode: CodemodeMode
        get() = if (mode == WorkspaceMode.FREEHAND) CodemodeMode.OFF else resolvedCodemodeMode

    val resolvedCodemodeMode: CodemodeMode
        get() = CodemodeMode.fromStored(codemodeMode)

    val resolvedCodemodeApproval: CodemodeApprovalPolicy
        get() = CodemodeApprovalPolicy.fromStored(codemodeApproval)

    /** 本机工作区是否绑定全局共享 Linux 环境。 */
    val isSharedRuntime: Boolean
        get() = isLocal && linuxRuntimeId == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED

    /** 命令行工具、交互终端与本机 CLI 智能体是否就绪。 */
    val shellReady: Boolean
        get() = remoteEnabled || shellStatus == WorkspaceShellStatus.READY.name

    /** 工作区文件区是否完好可用（不因 Linux Rootfs 未装或安装失败而阻断）。 */
    val filesReady: Boolean
        get() = remoteEnabled || shellStatus != WorkspaceShellStatus.BROKEN.name


    fun toolApprovalOverrides(): Map<String, Boolean> = runCatching {
        WorkspaceToolEnablement.parse(toolApprovals, invalidValue = true)
    }.getOrElse { WorkspaceToolEnablement.configurableIds.associateWith { true } }

    fun exposedMountTargets(): Set<String> = buildSet {
        if (mode == WorkspaceMode.FREEHAND) return emptySet()
        if (isLocal && exposeSkills) add("/skills")
        if (isLocal && exposeUpload) add("/upload")
        // /subagent_runs 与 /tool_outputs 共用一个暴露开关, 避免为日志目录新增 DB 列
        if (exposeToolOutputs) {
            add("/tool_outputs")
            add("/subagent_runs")
        }
    }

    fun toWorkspace(): Workspace = Workspace(
        id = id,
        name = name,
        root = root,
        shellStatus = runCatching { WorkspaceShellStatus.valueOf(shellStatus) }
            .getOrDefault(WorkspaceShellStatus.DISABLED),
        createdAt = createdAt,
        updatedAt = updatedAt,
        lastAccessAt = lastAccessAt,
    )
}

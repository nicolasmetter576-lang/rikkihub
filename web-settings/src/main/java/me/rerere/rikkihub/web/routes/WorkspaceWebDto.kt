package me.rerere.rikkihub.web.dto

import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.ai.tools.WorkspaceToolEnablement
import me.rerere.rikkihub.data.db.entity.CodemodeApprovalPolicy
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.ssh.WorkspaceBackendKind

@Serializable
data class WorkspaceSandboxUpsertRequest(
    val service: String = "e2b",
    val apiUrl: String? = null,
    val domain: String? = null,
    val apiKey: String? = null,
    val template: String? = null,
    val workspaceDir: String? = null,
    val idleMinutes: Int? = null,
    val autoPause: Boolean = true,
    val publicAccess: Boolean = false,
    val resetActiveSandbox: Boolean = false,
    val forceClearLocalWithoutKill: Boolean = false,
)

@Serializable
data class WorkspaceSandboxResetRequest(
    val forceClearLocalWithoutKill: Boolean = false,
)

@Serializable
data class WorkspaceSandboxWebDto(
    val service: String,
    val apiUrl: String,
    val domain: String,
    val template: String,
    val workspaceDir: String,
    val idleMinutes: Int,
    val minIdleMinutes: Int,
    val autoPause: Boolean,
    val publicAccess: Boolean,
    val sandboxId: String? = null,
    val status: String? = null,
    val hasApiKey: Boolean = false,
    val needsConfiguration: Boolean = false,
    val uncertainCreate: Boolean = false,
    val effectivePublicHost: String? = null,
    val pendingAbandonedSandboxIds: List<String> = emptyList(),
    val updatedAt: Long = 0L,
)

@Serializable
data class WorkspaceSandboxTestResponse(
    val ok: Boolean = true,
)

@Serializable
data class WorkspaceRemoteUpsertRequest(
    val host: String,
    val port: Int = 22,
    val username: String,
    val authType: String = "PASSWORD",
    val remotePath: String,
    val password: String? = null,
    val privateKey: String? = null,
    val passphrase: String? = null,
    val trustedFingerprint: String? = null,
    val trustedKeyType: String? = null,
)

@Serializable
data class WorkspaceRemoteWebDto(
    val host: String,
    val port: Int,
    val username: String,
    val authType: String,
    val remotePath: String,
    val trustedFingerprint: String? = null,
    val trustedKeyType: String? = null,
    val hasSecret: Boolean = false,
)

@Serializable
data class WorkspaceRemoteStatusResponse(
    val enabled: Boolean,
    val remote: WorkspaceRemoteWebDto? = null,
    /** Converted to local: sync back and reconnect are available. */
    val converted: Boolean = false,
    /** Not bound and the phone folder has files: binding hides them (they stay on the phone). */
    val localFiles: Boolean = false,
)

@Serializable
data class WorkspaceRemoteProbeRequest(
    val host: String,
    val port: Int = 22,
    val username: String,
    val authType: String = "PASSWORD",
    val remotePath: String = "~",
    val password: String? = null,
    val privateKey: String? = null,
    val passphrase: String? = null,
    val trustedFingerprint: String? = null,
    val trustedKeyType: String? = null,
    val browsePath: String? = null,
    val acceptNewHostKey: Boolean = false,
    val acceptChangedFingerprint: String? = null,
)

@Serializable
data class WorkspaceRemoteDirectoryDto(
    val name: String,
    val path: String,
)

@Serializable
data class WorkspaceRemoteProbeResponse(
    val fingerprint: String,
    val keyType: String,
    val resolvedPath: String,
    val parentPath: String? = null,
    val directories: List<WorkspaceRemoteDirectoryDto>,
)

@Serializable
data class WorkspaceRemoteHostKeyConflictDto(
    val error: String,
    val code: Int = 409,
    val errorCode: String,
    val fingerprint: String,
    val keyType: String,
    val expectedFingerprint: String? = null,
)

@Serializable
data class CreateWorkspaceRequest(
    val name: String? = null,
    /** 显式模式须与同时开启的旧模式位一致。 */
    val mode: String? = null,
    val bookMode: Boolean = false,
    val harnessMinimal: Boolean = false,
    val remote: WorkspaceRemoteUpsertRequest? = null,
    val sandbox: WorkspaceSandboxUpsertRequest? = null,
    /** "off" | "hybrid" | "only"; null = off. */
    val codemodeMode: String? = null,
    /** "follow_tools" | "always" | "never"; null = follow_tools. */
    val codemodeApproval: String? = null,
    /** Optional: also trigger installing global shared Linux runtime after creating a local workspace. */
    val setupSharedEnv: Boolean = false,
    /** Optional mirror preference ("CHINA" | "OFFICIAL") when [setupSharedEnv] is true. */
    val mirror: String? = null,
    val freehand: Boolean = false,
)

@Serializable
data class WorkspaceModeChangePreflightRequest(
    val mode: String? = null,
    val bookMode: Boolean? = null,
    val harnessMinimal: Boolean? = null,
    val codemodeMode: String? = null,
    val freehand: Boolean? = null,
)

@Serializable
data class WorkspaceModeChangePreflightResponse(
    val hasActiveModelExecution: Boolean,
    val hasActiveCliGeneration: Boolean,
    val requiresConfirmation: Boolean,
    val reasons: List<String> = emptyList(),
    val currentMode: String = WorkspaceMode.NORMAL.id,
    val currentUpdatedAt: Long = 0L,
    val currentPolicyEpoch: Long = 0L,
)

@Serializable
data class WorkspaceModeChangeConflictDto(
    val error: String,
    val code: Int = 409,
    val errorCode: String = "MODE_CHANGE_CONFIRMATION_REQUIRED",
    val preflight: WorkspaceModeChangePreflightResponse,
)

@Serializable
data class WorkspaceDto(
    val id: String,
    val name: String,
    val root: String,
    val shellStatus: String,
    val createdAt: Long,
    val updatedAt: Long,
    val lastAccessAt: Long? = null,
    val toolApprovals: Map<String, Boolean> = emptyMap(),
    val mode: String = WorkspaceMode.NORMAL.id,
    val exposeUpload: Boolean = true,
    val exposeSkills: Boolean = true,
    val exposeToolOutputs: Boolean = true,
    val subagentModelId: String? = null,
    val subagentAllowContext: Boolean = false,
    val shellCompatibilityMode: Boolean = false,
    val firstMessageFileSnapshot: Boolean = false,
    val firstMessageFileSnapshotDepth: Int = 1,
    // 逐工具启用开关 (稳定内建 ID -> enabled), 缺键=启用;
    // 存储 JSON 损坏时为 null 且 toolEnablementCorrupt=true (fail-closed, UI 显示受限)
    val toolEnablement: Map<String, Boolean>? = null,
    val toolEnablementCorrupt: Boolean = false,
    /** "local" | "ssh" | "sandbox" */
    val backendKind: String = "local",
    val remoteEnabled: Boolean = false,
    val remote: WorkspaceRemoteWebDto? = null,
    val sandbox: WorkspaceSandboxWebDto? = null,
    val codemodeMode: String = CodemodeMode.OFF.id,
    val codemodeApproval: String = CodemodeApprovalPolicy.FOLLOW_TOOLS.id,
    val linuxRuntimeId: String? = null,
    val filesReady: Boolean = true,
    val shellReady: Boolean = false,
    val isolatedLinuxBytes: Long? = null,
    val hasOrphanIsolatedDir: Boolean = false,
    val freehand: Boolean = false,
)

@Serializable
data class SharedRuntimeDto(
    val status: String,
    val ready: Boolean,
    val installing: Boolean,
    val runtimeGeneration: String = "",
    val distro: String? = null,
    val agyInstalled: Boolean = false,
    val curlAvailable: Boolean = false,
    val sharedWorkspaceIds: List<String> = emptyList(),
    val hasSharedCliState: Boolean = false,
    val shellCompatibilityMode: Boolean = false,
    val mirror: String = "OFFICIAL",
    val sharedSizeBytes: Long? = null,
    val rootfsCacheBytes: Long? = null,
    val systemCacheBytes: Long? = null,
    val orphanIsolatedWorkspaceIds: List<String> = emptyList(),
    val installState: me.rerere.rikkihub.data.workspace.RootfsInstallState? = null,
    val defaultRootfsUrl: String = "",
    val builtinChinaUrl: String = "",
    val builtinOfficialUrl: String = "",
    val revision: Long = 0L,
)

@Serializable
data class SharedRuntimeInstallRequest(
    val url: String? = null,
    val mirror: String? = null,
    val confirmReplace: Boolean = false,
)

@Serializable
data class SharedRuntimeSettingsRequest(
    val shellCompatibilityMode: Boolean? = null,
    val mirror: String? = null,
)

@Serializable
data class SharedRuntimeCleanCacheRequest(
    val scope: String = "download_cache",
)

@Serializable
data class SharedRuntimePromoteRequest(
    val workspaceId: String,
)

@Serializable
data class RuntimeModePreflightRequest(
    val mode: String,
)

@Serializable
data class RuntimeModePreflightDto(
    val allowed: Boolean,
    val activeModelExecution: Boolean = false,
    val activeCliGeneration: Boolean = false,
    val requiredFreeBytes: Long? = null,
    val availableFreeBytes: Long? = null,
    val insufficientStorage: Boolean = false,
)

@Serializable
data class RuntimeModeSwitchRequest(
    val mode: String,
    val confirm: Boolean = false,
)

@Serializable
data class EnvSetupStartRequest(
    val components: List<String> = emptyList(),
    val mirror: String? = null,
    val installSharedIfNeeded: Boolean = false,
)

@Serializable
data class EnvComponentStatusDto(
    val id: String,
    val installed: Boolean,
    val version: String? = null,
)

@Serializable
data class EnvSetupStatusDto(
    val active: Boolean = false,
    val running: Boolean = false,
    val stage: String? = null,
    val error: String? = null,
    val log: String = "",
    val selectedComponents: List<String> = emptyList(),
    val components: List<EnvComponentStatusDto> = emptyList(),
)

@Serializable
data class SharedRuntimeReplaceConflictDto(
    val error: String,
    val code: Int = 409,
    val errorCode: String = "SHARED_RUNTIME_CONFIRM_REQUIRED",
    val sharedWorkspaceIds: List<String> = emptyList(),
    val hasSharedCliState: Boolean = false,
)

@Serializable
data class WorkspaceFileEntryDto(
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val updatedAt: Long,
    // Present after a conditional editor save. Listing/legacy writes remain compatible.
    val revision: String? = null,
)

@Serializable
data class WorkspaceFileListResponse(
    val area: String,
    val path: String,
    val entries: List<WorkspaceFileEntryDto>,
)

@Serializable
data class WorkspaceFileContentDto(
    val path: String,
    val area: String,
    val content: String,
    val editable: Boolean,
    val revision: String? = null,
    val runtimeKey: String? = null,
)

@Serializable
data class WriteWorkspaceFileRequest(
    val content: String,
    val overwrite: Boolean = true,
    val expectedRevision: String? = null,
)

@Serializable
data class CreateWorkspaceDirectoryRequest(
    val path: String,
    // Existing imports may use the legacy recursive mkdir contract. New UI
    // creates one empty directory exclusively, without adopting an existing one.
    val exclusive: Boolean = false,
)

@Serializable
data class MoveWorkspaceFileRequest(
    val source: String,
    val target: String,
    val overwrite: Boolean = false,
)

@Serializable
data class MoveWorkspaceFileResponse(
    val source: String,
    val target: String,
)

/** 「移动到 / 复制到」：放进 [targetWorkspaceId]（省略 = 本工作区）FILES 区的 [targetDir]，重名自动改名 */
@Serializable
data class TransferWorkspaceFilesRequest(
    val paths: List<String>,
    val targetWorkspaceId: String? = null,
    val targetDir: String = "",
    /** "move" | "copy" */
    val mode: String,
)

@Serializable
data class WorkspaceTransferItemDto(
    val source: String,
    val ok: Boolean,
    val target: String? = null,
    val isDirectory: Boolean = false,
    val renamed: Boolean = false,
    val skippedLinks: Int = 0,
    val errorCode: String? = null,
    val error: String? = null,
)

@Serializable
data class TransferWorkspaceFilesResponse(
    val targetWorkspaceId: String,
    val targetDir: String,
    val items: List<WorkspaceTransferItemDto>,
)

@Serializable
data class WorkspaceBatchDeleteFailureDto(
    val path: String,
    val error: String,
)

@Serializable
data class WorkspaceBatchDeleteResponse(
    val deletedPaths: List<String>,
    val failures: List<WorkspaceBatchDeleteFailureDto>,
)

@Serializable
data class WorkspaceTerminalSessionDto(
    val id: String,
    val workspaceId: String,
    val createdAt: Long,
    val cols: Int,
    val rows: Int,
)

fun me.rerere.rikkihub.data.workspace.WorkspaceRemoteStatus.toRemoteDto(): WorkspaceRemoteWebDto =
    WorkspaceRemoteWebDto(
        host = config.host,
        port = config.port,
        username = config.username,
        authType = config.authType,
        remotePath = config.remotePath,
        trustedFingerprint = config.trustedFingerprint,
        trustedKeyType = config.trustedKeyType,
        hasSecret = hasSecret,
    )

fun me.rerere.rikkihub.data.workspace.WorkspaceSandboxStatusSnapshot.toSandboxDto(): WorkspaceSandboxWebDto {
    val preset = config.resolvedPreset()
    return WorkspaceSandboxWebDto(
        service = preset.dbValue,
        apiUrl = config.apiUrl,
        domain = config.domain,
        template = config.template,
        workspaceDir = config.normalizedWorkspaceDir(),
        idleMinutes = config.effectiveIdleMinutes(),
        minIdleMinutes = preset.minIdleMinutes,
        autoPause = config.autoPause,
        publicAccess = config.publicAccess,
        sandboxId = config.sandboxId?.trim()?.takeIf { it.isNotEmpty() },
        status = status?.name,
        hasApiKey = hasApiKey,
        needsConfiguration = needsConfiguration,
        uncertainCreate = uncertainCreate,
        effectivePublicHost = effectivePublicHost,
        pendingAbandonedSandboxIds = pendingAbandonedSandboxIds,
        updatedAt = config.updatedAt,
    )
}

fun WorkspaceEntity.toDto(
    remoteStatus: me.rerere.rikkihub.data.workspace.WorkspaceRemoteStatus? = null,
    storageStats: me.rerere.rikkihub.data.workspace.RuntimeStorageStats? = null,
    sandboxStatus: me.rerere.rikkihub.data.workspace.WorkspaceSandboxStatusSnapshot? = null,
): WorkspaceDto = WorkspaceDto(
    id = id,
    name = name,
    root = root,
    shellStatus = shellStatus,
    createdAt = createdAt,
    updatedAt = updatedAt,
    lastAccessAt = lastAccessAt,
    toolApprovals = toolApprovalOverrides(),
    mode = mode.id,
    freehand = freehand,
    exposeUpload = exposeUpload,
    exposeSkills = exposeSkills,
    exposeToolOutputs = exposeToolOutputs,
    subagentModelId = subagentModelId,
    subagentAllowContext = subagentAllowContext,
    shellCompatibilityMode = shellCompatibilityMode,
    firstMessageFileSnapshot = firstMessageFileSnapshot,
    firstMessageFileSnapshotDepth = firstMessageFileSnapshotDepth,
    toolEnablement = WorkspaceToolEnablement.tryParse(toolEnablement),
    toolEnablementCorrupt = WorkspaceToolEnablement.tryParse(toolEnablement) == null,
    backendKind = when (backendKind) {
        WorkspaceBackendKind.LOCAL -> "local"
        WorkspaceBackendKind.SSH_DIRECT -> "ssh"
        WorkspaceBackendKind.SANDBOX -> "sandbox"
    },
    remoteEnabled = remoteEnabled,
    remote = if (isSsh) remoteStatus?.toRemoteDto() else null,
    sandbox = if (isSandbox) sandboxStatus?.toSandboxDto() else null,
    codemodeMode = resolvedCodemodeMode.id,
    codemodeApproval = resolvedCodemodeApproval.id,
    linuxRuntimeId = linuxRuntimeId,
    filesReady = filesReady,
    shellReady = shellReady,
    isolatedLinuxBytes = storageStats?.isolatedSizes?.get(id),
    hasOrphanIsolatedDir = storageStats?.orphanIsolatedWorkspaceIds?.contains(id) == true,
)

fun WorkspaceFileEntry.toDto(): WorkspaceFileEntryDto = WorkspaceFileEntryDto(
    path = path,
    name = name,
    isDirectory = isDirectory,
    sizeBytes = sizeBytes,
    updatedAt = updatedAt,
)

/* ------------------------------------------------------------------ */
/* 设备目录直连 (无 COW): /workspaces/{id}/device/...                   */
/* 注意: 任何响应里只回 alias + 卷根相对路径, 绝不回宿主绝对路径。      */
/* ------------------------------------------------------------------ */

@Serializable
data class WorkspaceDeviceAvailabilityDto(
    /** READY / UNSUPPORTED_API / PERMISSION_REQUIRED / PRIMARY_VOLUME_UNAVAILABLE */
    val status: String,
    /** 仅 READY 时可浏览/连接/读写 */
    val canBrowse: Boolean,
    /** PERMISSION_REQUIRED: 授权动作只能在 App 端发起 (Web 只提示) */
    val needsPermission: Boolean,
)

@Serializable
data class WorkspaceDeviceMountDto(
    val id: String,
    val workspaceId: String,
    /** guest /device/<alias> 别名 */
    val alias: String,
    /** 主共享存储卷根下的相对路径 (非宿主绝对路径) */
    val sourceRelativePath: String,
    val enabled: Boolean,
    /** 运行态: 授权+目录校验通过 (resolveMounts 产物); enabled 但 false = 失效, 挂只读占位 */
    val active: Boolean,
    /** Freshness only, not authorization. Rejects edits/picker results from an old view. */
    val viewToken: String = "",
    /** rootfs 内固定挂载点 /device/<alias> (仅展示) */
    val guestPath: String,
    val createdAt: Long,
    val updatedAt: Long,
)

@Serializable
data class CreateDeviceMountRequest(
    val alias: String,
    val sourceRelativePath: String,
)

@Serializable
data class WorkspaceDeviceBrowseEntryDto(
    val name: String,
    val relativePath: String,
)

@Serializable
data class WorkspaceDeviceBrowseResponse(
    val path: String,
    val entries: List<WorkspaceDeviceBrowseEntryDto>,
)

@Serializable
data class WorkspaceDeviceFileListResponse(
    val mount: String,
    val path: String,
    val entries: List<WorkspaceFileEntryDto>,
)

@Serializable
data class WorkspaceDeviceFileContentDto(
    val mount: String,
    val path: String,
    val content: String,
    val editable: Boolean = true,
    val revision: String? = null,
)

fun me.rerere.rikkihub.data.db.entity.WorkspaceDeviceMountEntity.toDeviceDto(
    active: Boolean,
    viewToken: String = "",
): WorkspaceDeviceMountDto = WorkspaceDeviceMountDto(
    id = id,
    workspaceId = workspaceId,
    alias = alias,
    sourceRelativePath = sourceRelativePath,
    enabled = enabled,
    active = active,
    viewToken = viewToken,
    guestPath = "${me.rerere.workspace.WorkspaceDeviceDirectoryGuard.DEVICE_GUEST_ROOT}/$alias",
    createdAt = createdAt,
    updatedAt = updatedAt,
)

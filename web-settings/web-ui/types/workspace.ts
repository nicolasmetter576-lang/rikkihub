export type { WorkspaceSubagentPreset, SubagentPresetDraft, SubagentPresetsResponse } from "./subagent-preset";

export type WorkspaceShellStatus = "DISABLED" | "INSTALLING" | "READY" | "BROKEN";

export type WorkspaceBackendKind = "local" | "ssh" | "sandbox";

export type SandboxServicePreset = "e2b" | "qwen" | "custom";

export type SandboxStatus = "NONE" | "RUNNING" | "PAUSED" | "LOST";

export interface WorkspaceSandboxDto {
  service: SandboxServicePreset | string;
  apiUrl: string;
  domain: string;
  template: string;
  workspaceDir: string;
  idleMinutes: number;
  minIdleMinutes: number;
  autoPause: boolean;
  publicAccess: boolean;
  sandboxId?: string | null;
  status?: SandboxStatus | null;
  hasApiKey: boolean;
  needsConfiguration: boolean;
  uncertainCreate?: boolean;
  effectivePublicHost?: string | null;
  pendingAbandonedSandboxIds?: string[];
  updatedAt?: number;
}

export interface WorkspaceSandboxUpsertPayload {
  service: SandboxServicePreset;
  apiUrl?: string;
  domain?: string;
  apiKey?: string | null;
  template?: string;
  workspaceDir?: string;
  idleMinutes?: number;
  autoPause: boolean;
  publicAccess: boolean;
  resetActiveSandbox?: boolean;
  forceClearLocalWithoutKill?: boolean;
}

export interface WorkspaceSandboxTestResponse {
  ok: boolean;
}

/** 工作区模式（前端本地值） */
export type WorkspaceMode = "normal" | "freehand";

/** 服务端统一工作区模式枚举 */
export type WorkspaceApiMode = WorkspaceMode | "book" | "minimal" | "harness_minimal";

export type CodemodeMode = "off" | "hybrid" | "only";

export type CodemodeApprovalPolicy = "follow_tools" | "always" | "never";


export type WorkspaceStorageArea = "FILES" | "LINUX";

export interface WorkspaceModeChangePreflightRequest {
  freehand?: boolean;
  mode?: WorkspaceApiMode;
  bookMode?: boolean;
  harnessMinimal?: boolean;
  codemodeMode?: CodemodeMode;
}

export interface WorkspaceModeChangePreflightResponse {
  hasActiveModelExecution: boolean;
  hasActiveCliGeneration: boolean;
  requiresConfirmation: boolean;
  reasons: string[];
  currentMode?: WorkspaceApiMode;
  currentUpdatedAt?: number;
  currentPolicyEpoch?: number;
}

export interface WorkspaceModeChangeConflict {
  error: string;
  code: number;
  errorCode: "MODE_CHANGE_CONFIRMATION_REQUIRED";
  preflight: WorkspaceModeChangePreflightResponse;
}

export interface Workspace {
  id: string;
  name: string;
  root: string;
  shellStatus: WorkspaceShellStatus;
  createdAt: number;
  updatedAt: number;
  lastAccessAt?: number | null;
  toolApprovals?: Record<string, boolean>;
  mode?: WorkspaceApiMode;
  freehand?: boolean;
  modeConflict?: boolean;
  hasConflictingModeFlags?: boolean;
  policyEpoch?: number;
  effectiveCodemodeMode?: CodemodeMode;
  harnessMinimal?: boolean;
  /** 作品模式：标准工具面 + 作品工具，写作向提示词；不装 Rootfs 也能用 */
  bookMode?: boolean;
  codemodeMode?: CodemodeMode;
  codemodeApproval?: CodemodeApprovalPolicy;
  exposeUpload?: boolean;
  exposeSkills?: boolean;
  exposeToolOutputs?: boolean;
  subagentModelId?: string | null;
  subagentAllowContext?: boolean;
  shellCompatibilityMode?: boolean;
  /** 会话第一条用户消息附带工作目录的文件列表（相当于 ls），默认关 */
  firstMessageFileSnapshot?: boolean;
  /** 文件列表层数 1..10（1 = 只列工作目录本身） */
  firstMessageFileSnapshotDepth?: number;
  /** 逐工具启用开关 (稳定 ID -> enabled)，缺键=启用；存储损坏时为 null/undefined */
  toolEnablement?: Record<string, boolean> | null;
  /** 存储 JSON 损坏标志：true 时 fail-closed（全部视为禁用），UI 显示受限 + 重置入口 */
  toolEnablementCorrupt?: boolean;
  /** 后端类型："local" | "ssh" | "sandbox" */
  backendKind?: WorkspaceBackendKind;
  /** 是否非本地后端（SSH 或云沙箱；兼容旧投影，区分请用 backendKind） */
  remoteEnabled?: boolean;
  /** 远程连接摘要（永不含密码或私钥明文） */
  remote?: WorkspaceRemoteDto | null;
  /** 云沙箱配置与状态摘要（永不含 API Key / secretRef / envd token） */
  sandbox?: WorkspaceSandboxDto | null;
  /** 绑定的 Linux 运行环境 ID："shared" 为全局共享，null 为独立目录 */
  linuxRuntimeId?: string | null;
  /** 文件区是否就绪（含轻量就绪的无 Linux 工作区） */
  filesReady?: boolean;
  /** 终端 / Shell 工具是否就绪 */
  shellReady?: boolean;
  /** 该工作区独立 Linux 目录占用字节数 */
  isolatedLinuxBytes?: number | null;
  /** 是否存在未清理的独立 Linux 残留目录 */
  hasOrphanIsolatedDir?: boolean;
}

export interface SharedRuntimeDto {
  status: string;
  ready: boolean;
  installing: boolean;
  runtimeGeneration: string;
  distro?: string | null;
  agyInstalled: boolean;
  curlAvailable: boolean;
  sharedWorkspaceIds: string[];
  hasSharedCliState: boolean;
  shellCompatibilityMode: boolean;
  mirror: string;
  sharedSizeBytes?: number | null;
  rootfsCacheBytes?: number | null;
  systemCacheBytes?: number | null;
  orphanIsolatedWorkspaceIds: string[];
  installState?: RootfsInstallState | null;
  defaultRootfsUrl: string;
  builtinChinaUrl: string;
  builtinOfficialUrl: string;
  revision: number;
}

export interface SharedRuntimeReplaceConflict {
  error: string;
  code: number;
  errorCode: "SHARED_RUNTIME_CONFIRM_REQUIRED";
  sharedWorkspaceIds: string[];
  hasSharedCliState: boolean;
}

export type RuntimeModeAction =
  | "promote_to_shared"
  | "isolated_clone"
  | "isolated_fresh"
  | "merge_to_shared"
  | "clean_orphan";

export interface RuntimeModePreflightResponse {
  allowed: boolean;
  activeModelExecution: boolean;
  activeCliGeneration: boolean;
  requiredFreeBytes?: number | null;
  availableFreeBytes?: number | null;
  insufficientStorage: boolean;
}

export interface EnvComponentStatusDto {
  id: string;
  installed: boolean;
  version?: string | null;
}

export interface EnvSetupStatusDto {
  active: boolean;
  running: boolean;
  stage?: string | null;
  error?: string | null;
  log: string;
  selectedComponents: string[];
  components: EnvComponentStatusDto[];
}

export type WorkspaceRemoteAuthType = "PASSWORD" | "PRIVATE_KEY";

export interface WorkspaceRemoteDto {
  host: string;
  port: number;
  username: string;
  authType: WorkspaceRemoteAuthType | string;
  remotePath: string;
  trustedFingerprint?: string | null;
  trustedKeyType?: string | null;
  hasSecret: boolean;
}

export interface WorkspaceRemoteStatusResponse {
  enabled: boolean;
  remote?: WorkspaceRemoteDto | null;
  /** Converted to local: sync back and reconnect are available. */
  converted?: boolean;
  /** Not bound and the phone folder has files: binding hides them (they stay on the phone). */
  localFiles?: boolean;
}

/** Convert-to-local preflight (POST /workspaces/{id}/convert-local/preflight). Sizes leave out node_modules. */
export interface ConversionPreflight {
  fileCount: number;
  totalBytes: number;
  topLevelBytes: Record<string, number>;
  skippedCount: number;
  nodeModulesDirs: string[];
  freeBytes: number;
  existingLocalFiles: number;
  resumable: boolean;
}

export type PushbackMode = "SYNC_ONLY" | "SYNC_AND_RECONNECT";

export type PushbackAction =
  | "UPLOAD_NEW"
  | "UPLOAD_MODIFIED"
  | "CREATE_REMOTE_DIR"
  | "DELETE_REMOTE"
  | "DELETE_REMOTE_DIR"
  | "CONFLICT"
  | "PULL"
  | "DELETE_LOCAL"
  | "CREATE_LOCAL_DIR"
  | "DELETE_LOCAL_DIR";

export interface PushbackItem {
  id: string;
  path: string;
  action: PushbackAction;
  localSize?: number | null;
  localMtimeMs?: number | null;
  remoteSize?: number | null;
  remoteMtimeSec?: number | null;
}

export interface PushbackPreview {
  previewId: string;
  mode: PushbackMode;
  items: PushbackItem[];
}

export interface PushbackOutcome {
  path: string;
  action: PushbackAction;
  status: "DONE" | "CONFLICT_COPY" | "KEPT_REMOTE" | "LOCKED" | "FAILED" | "UNCHECKED";
  reason?: string | null;
  conflictCopy?: string | null;
}

export interface WorkspaceTransferState {
  workspaceId: string;
  kind: "CONVERT" | "PUSHBACK";
  status: "RUNNING" | "STOPPED" | "DONE";
  phase?: "SCANNING" | "DOWNLOADING" | "CATCHING_UP" | "APPLYING" | null;
  doneFiles?: number;
  totalFiles?: number;
  doneBytes?: number;
  totalBytes?: number;
  currentPath?: string | null;
  /** cancelled | connection_lost | no_space | remote_root_missing | config_changed, or a message. */
  error?: string | null;
  requiredBytes?: number;
  conversion?: {
    downloadedFiles: number;
    skipped: Record<string, string>;
    vanished: string[];
    stillChanging: string[];
    failed: Record<string, string>;
    savedAsideName?: string | null;
    detachedDuplicateLocalBindings?: number;
  } | null;
  pushback?: {
    mode: PushbackMode;
    outcomes: PushbackOutcome[];
    failedCount: number;
    uncheckedCount: number;
    reconnected: boolean;
  } | null;
}

export interface WorkspaceRemoteUpsertPayload {
  host: string;
  port: number;
  username: string;
  authType: WorkspaceRemoteAuthType;
  remotePath: string;
  password?: string | null;
  privateKey?: string | null;
  passphrase?: string | null;
  trustedFingerprint?: string | null;
  trustedKeyType?: string | null;
}

export interface WorkspaceRemoteProbePayload {
  host: string;
  port: number;
  username: string;
  authType: WorkspaceRemoteAuthType;
  remotePath?: string;
  password?: string | null;
  privateKey?: string | null;
  passphrase?: string | null;
  trustedFingerprint?: string | null;
  trustedKeyType?: string | null;
  browsePath?: string | null;
  acceptNewHostKey?: boolean;
  acceptChangedFingerprint?: string | null;
}

export interface WorkspaceRemoteDirectory {
  name: string;
  path: string;
}

export interface WorkspaceRemoteProbeResponse {
  fingerprint: string;
  keyType: string;
  resolvedPath: string;
  parentPath?: string | null;
  directories: WorkspaceRemoteDirectory[];
}

export interface WorkspaceRemoteHostKeyConflict {
  error: string;
  code: number;
  errorCode: "SSH_HOST_KEY_UNTRUSTED" | "SSH_HOST_KEY_CHANGED";
  fingerprint: string;
  keyType: string;
  expectedFingerprint?: string | null;
}

export interface WorkspaceFileEntry {
  /** Present on confirmed CAS writes. Absent for legacy list/create operations. */
  revision?: string;
  path: string;
  name: string;
  isDirectory: boolean;
  sizeBytes: number;
  updatedAt: number;
}

/** 「移动到 / 复制到」 */
export type WorkspaceTransferMode = "move" | "copy";

export interface WorkspaceTransferItem {
  source: string;
  ok: boolean;
  /** 落点路径（相对目标 FILES 根）；失败为 null */
  target?: string | null;
  isDirectory?: boolean;
  /** 目标里已有同名项，落点改成了 "name (n)" */
  renamed?: boolean;
  skippedLinks?: number;
  errorCode?: string | null;
  error?: string | null;
}

export interface WorkspaceTransferResponse {
  targetWorkspaceId: string;
  targetDir: string;
  items: WorkspaceTransferItem[];
}

export interface WorkspaceFileListResponse {
  area: WorkspaceStorageArea;
  path: string;
  entries: WorkspaceFileEntry[];
}

/** Existing mkdir endpoint; exclusive defaults to false for legacy/import callers. */
export interface CreateWorkspaceDirectoryRequest {
  path: string;
  exclusive?: boolean;
}

export interface WorkspaceFileContent {
  runtimeKey?: string | null;
  /** SHA-256 of raw bytes; absence means editor must not save. */
  revision?: string;
  path: string;
  area: WorkspaceStorageArea;
  content: string;
  editable: boolean;
}

export interface WorkspaceTerminalSession {
  id: string;
  workspaceId: string;
  createdAt: number;
  cols: number;
  rows: number;
}

export type WorkspaceFileKind = "text" | "image" | "other";

/** `/api/events` 的 `workspace_update` 事件负载：相邻快照 diff 出的受影响 id。 */
export interface WorkspaceUpdateEvent {
  workspaceIds: string[];
  timestamp: number;
}

/* ------------------------------------------------------------------ */
/* 设备目录直连（无 COW）：/workspaces/{id}/device/*                      */
/* 响应只含 alias + 卷根相对路径，绝不暴露宿主绝对路径。                  */
/* ------------------------------------------------------------------ */

export type WorkspaceDeviceAvailabilityStatus =
  | "READY"
  | "UNSUPPORTED_API"
  | "PERMISSION_REQUIRED"
  | "PRIMARY_VOLUME_UNAVAILABLE";

export interface WorkspaceDeviceAvailability {
  status: WorkspaceDeviceAvailabilityStatus;
  /** 仅 READY 时可浏览/连接/读写 */
  canBrowse: boolean;
  /** PERMISSION_REQUIRED：授权只能在 App 端发起，Web 只提示 */
  needsPermission: boolean;
}

export interface WorkspaceDeviceMount {
  id: string;
  workspaceId: string;
  alias: string;
  sourceRelativePath: string;
  enabled: boolean;
  /** 运行态：授权+激活+目录校验全部通过 */
  active: boolean;
  /** Opaque opened-view freshness marker, not an authorization credential. */
  viewToken?: string;
  /** rootfs 内固定挂载点 /device/<alias>（仅展示） */
  guestPath: string;
  createdAt: number;
  updatedAt: number;
}

export interface WorkspaceDeviceBrowseEntry {
  name: string;
  relativePath: string;
}

export interface WorkspaceDeviceBrowseResponse {
  path: string;
  entries: WorkspaceDeviceBrowseEntry[];
}

export interface WorkspaceDeviceFileListResponse {
  mount: string;
  path: string;
  entries: WorkspaceFileEntry[];
}

export interface WorkspaceDeviceFileContent {
  revision?: string;
  mount: string;
  path: string;
  content: string;
  editable: boolean;
}

/** Rootfs install shared by the App page and the Web page. */
export interface RootfsInstallState {
  workspaceId: string;
  status: "installing" | "failed";
  url: string;
  stage?: "DOWNLOADING" | "EXTRACTING" | "INSTALLED" | null;
  bytesRead?: number;
  totalBytes?: number | null;
  entriesExtracted?: number;
  error?: string | null;
}

export interface RootfsInstallStatus {
  /** null = nothing running and no failure to show */
  state: RootfsInstallState | null;
  defaultUrl: string;
}

export type WorkspaceArchiveFormat =
  | "ZIP" | "SEVEN_ZIP" | "RAR" | "TAR" | "TAR_GZ" | "TAR_BZ2" | "TAR_XZ" | "GZ" | "BZ2" | "XZ";

export interface WorkspaceExtractResult {
  /** Path (FILES area) of the single item the archive landed as */
  path: string;
  name: string;
  isDirectory: boolean;
  format: WorkspaceArchiveFormat;
  files: number;
  directories: number;
  skipped: number;
  nameEncoding?: string | null;
}

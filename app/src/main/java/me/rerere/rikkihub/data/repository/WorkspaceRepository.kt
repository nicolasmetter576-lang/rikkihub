package me.rerere.rikkihub.data.repository

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.data.ai.tools.SubagentPresetConflictException
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPreset
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPresets
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.WorkspaceToolEnablement
import me.rerere.rikkihub.data.ai.tools.WorkspaceToolDefaultApprovals
import me.rerere.rikkihub.data.ai.tools.isFreehandCommandEnabled
import me.rerere.rikkihub.data.ai.tools.toolEnabled
import me.rerere.rikkihub.data.cli.AGY_SUBAGENT_TOOLS
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import me.rerere.rikkihub.data.workspace.WorkspaceOperationKind
import me.rerere.rikkihub.data.workspace.WorkspaceHandleClass
import me.rerere.rikkihub.data.workspace.readBoundedAgentsText
import me.rerere.rikkihub.data.workspace.formatWorkspaceFileTree
import me.rerere.rikkihub.data.workspace.WorkspaceChangeSpec
import me.rerere.rikkihub.data.workspace.WorkspaceLegacySessionInvalidation
import me.rerere.rikkihub.data.workspace.WorkspaceDeviceDirectoryService
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.data.datastore.SettingsLedger.WorkspaceOrigin
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.dao.WorkspaceRemoteConfigDAO
import me.rerere.rikkihub.data.db.dao.WorkspaceSandboxConfigDAO
import me.rerere.rikkihub.data.db.entity.CodemodeApprovalPolicy
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceRemoteConfigEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceSandboxConfigEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.model.LockedWorkspaceMutation
import me.rerere.rikkihub.data.model.normalizeWorkspaceIdsWithReport
import me.rerere.rikkihub.data.model.withWorkspaceIds
import me.rerere.rikkihub.data.model.withoutWorkspace
import me.rerere.rikkihub.data.model.workspaceIds
import me.rerere.workspace.RootfsInstallProgress
import me.rerere.workspace.WorkspaceArchiveResult
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceDeleteResult
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceFileOperationException
import me.rerere.workspace.WorkspaceImportNode
import me.rerere.workspace.WorkspaceImportResult
import me.rerere.workspace.WorkspaceFileRevisionConflictException
import me.rerere.workspace.WorkspaceTextSnapshot
import me.rerere.workspace.WorkspaceTextWriteGuard
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.WorkspaceFilesScope
import me.rerere.workspace.WorkspaceSubprocess
import me.rerere.workspace.WorkspaceSubprocessRequest
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceMountSelection
import me.rerere.workspace.WorkspaceDeviceMountSpec
import me.rerere.workspace.WorkspacePathInfo
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.WorkspaceTransferItemResult
import me.rerere.workspace.WorkspaceTransferMode
import me.rerere.workspace.WorkspaceTransferProgress
import me.rerere.workspace.WorkspaceTransferResult
import me.rerere.workspace.sandbox.SandboxNotCreatedException
import me.rerere.workspace.sandbox.SandboxPausedException
import me.rerere.workspace.sandbox.SandboxWorkspaceBackend
import me.rerere.workspace.sandbox.normalizeSandboxWorkspaceDir
import me.rerere.workspace.ssh.SshWorkspaceBackend
import me.rerere.workspace.ssh.WorkspaceBackendKind
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import kotlin.uuid.Uuid

class WorkspaceRepository internal constructor(
    private val dao: WorkspaceDAO,
    private val manager: WorkspaceBackend,
    private val settingsStore: SettingsStore,
    val runtimeGate: WorkspaceRuntimeGate = WorkspaceRuntimeGate(),
    val sessionInvalidation: WorkspaceLegacySessionInvalidation = WorkspaceLegacySessionInvalidation(),
    private val deviceDirectoryService: WorkspaceDeviceDirectoryService? = null,
    private val prepareBuiltinSkillsMount: () -> Unit = {},
    /** Drops data kept for a workspace outside its directory; runs after its sessions are closed and its row is gone. */
    private val onDeleted: suspend (workspaceId: String) -> Unit = {},
    private val onBackendTopologyChanged: (WorkspaceEntity) -> Unit = {},
    private val remoteConfigDao: WorkspaceRemoteConfigDAO? = null,
    private val sandboxConfigDao: WorkspaceSandboxConfigDAO? = null,
    private val sandboxBackend: SandboxWorkspaceBackend? = null,
    private val onSandboxDelete: (suspend (workspaceId: String, skipRemoteKill: Boolean, remove: () -> Unit) -> Unit)? = null,
    private val onSandboxSecretDeleted: (secretRef: String?) -> Unit = {},
    val runtimeCoordinator: me.rerere.rikkihub.data.workspace.WorkspaceRuntimeCoordinator? = null,
    private val runtimeManagerProvider: (() -> me.rerere.rikkihub.data.workspace.WorkspaceRuntimeManager)? = null,
    private val localWorkspaceManager: WorkspaceManager? = null,
    private val onTopologyDeleted: (root: String) -> Unit = {},
    private val restoreGeneration: () -> String = { "" },
    private val directSsh: SshWorkspaceBackend? = null,
    private val deleteRowAndCleanReferences: (suspend (workspaceId: String) -> Pair<Int, List<LockedWorkspaceMutation>>)? = null,
    private val normalizeLockedConversationsAfterLocal: (suspend (workspaceId: String) -> List<LockedWorkspaceMutation>)? = null,
    private val onWorkspaceBindingsMutated: (suspend (List<LockedWorkspaceMutation>) -> Unit)? = null,
    private val unavailableDeviceNoteFile: File? = null,
    private val stopBackgroundTasksForWorkspace: (suspend (workspaceId: String, reason: String) -> Unit)? = null,
    private val purgeBackgroundTasksForWorkspace: (suspend (workspaceId: String) -> Unit)? = null,
    private val activeBackgroundTaskCountForWorkspace: ((workspaceId: String) -> Int)? = null,
    private val hasUnconfirmedBackgroundTaskForWorkspace: ((workspaceId: String) -> Boolean)? = null,
) {
    fun listFlow(): Flow<List<WorkspaceEntity>> = dao.listFlow()

    fun getByIdFlow(id: String): Flow<WorkspaceEntity?> =
        dao.listFlow().map { workspaces -> workspaces.firstOrNull { it.id == id } }.distinctUntilChanged()

    suspend fun list(): List<WorkspaceEntity> = dao.getAll()

    suspend fun checkIntegrity() = withContext(Dispatchers.IO) {
        val rtManager = runtimeManagerProvider?.invoke()
        // 1. Crash recovery MUST happen BEFORE any stale cleanup or integrity checks.
        rtManager?.recoverTransactionsOnStartup()

        val initialWorkspaces = dao.getAll()
        initialWorkspaces.forEach { onBackendTopologyChanged(it) }

        val sharedReady = rtManager?.isSharedReady() == true
        val sharedInstalling = rtManager?.isSharedInstalling() == true
        val sharedIdsToSync = mutableListOf<String>()

        for (workspace in initialWorkspaces) {
            if (workspace.remoteEnabled) continue

            // Real files/ directory check (not just empty outer workspace dir).
            if (!manager.workspaceExists(workspace.root)) {
                Log.w(TAG, "Workspace files directory missing, marking as broken: id=${workspace.id}, root=${workspace.root}")
                if (workspace.shellStatus != WorkspaceShellStatus.BROKEN.name) {
                    updateShellState(workspace.id, WorkspaceShellStatus.BROKEN.name)
                }
                continue
            }

            // 2. One-shot DB51 -> DB52 migration for legacy rows carrying LEGACY_UNMIGRATED sentinel.
            var effectiveRuntimeId = workspace.linuxRuntimeId
            if (effectiveRuntimeId == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.LEGACY_UNMIGRATED) {
                val privLinux = localWorkspaceManager?.privateLinuxDir(workspace.root)
                val privHasContent = privLinux != null && (
                    WorkspaceManager.isUsableRootfs(privLinux) ||
                        (privLinux.isDirectory && !privLinux.list().isNullOrEmpty())
                    )
                val migratedRuntimeId = if (!privHasContent && rtManager != null) {
                    me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED
                } else {
                    null
                }
                val now = System.currentTimeMillis()
                dao.updateLinuxRuntimeId(workspace.id, migratedRuntimeId, now)
                effectiveRuntimeId = migratedRuntimeId
                dao.getById(workspace.id)?.let(onBackendTopologyChanged)
            }

            // 3. Reconcile shell status cleanly (also heals legacy DB51 failed-download BROKEN rows!).
            if (effectiveRuntimeId == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED) {
                sharedIdsToSync += workspace.id
            } else {
                val hasPrivateRootfs = manager.hasRootfs(workspace.root)
                val expectedStatus = if (hasPrivateRootfs) {
                    WorkspaceShellStatus.READY.name
                } else {
                    WorkspaceShellStatus.DISABLED.name
                }
                if (workspace.shellStatus == WorkspaceShellStatus.BROKEN.name ||
                    workspace.shellStatus == WorkspaceShellStatus.INSTALLING.name ||
                    (workspace.shellStatus == WorkspaceShellStatus.READY.name && !hasPrivateRootfs)
                ) {
                    Log.w(TAG, "Reconciling isolated workspace shell status: id=${workspace.id}, ${workspace.shellStatus} -> $expectedStatus")
                    updateShellState(workspace.id, expectedStatus)
                }
            }
        }

        // 4. Single-source-of-truth batch sync for all non-BROKEN shared workspaces via publishPreparedMany.
        if (sharedIdsToSync.isNotEmpty()) {
            val expectedSharedStatus = when {
                sharedInstalling -> WorkspaceShellStatus.INSTALLING.name
                sharedReady -> WorkspaceShellStatus.READY.name
                else -> WorkspaceShellStatus.DISABLED.name
            }
            val currentById = dao.getAll().associateBy { it.id }
            val needsUpdate = sharedIdsToSync.filter { id ->
                val cur = currentById[id]
                cur != null && !cur.remoteEnabled && cur.shellStatus != expectedSharedStatus
            }
            if (needsUpdate.isNotEmpty()) {
                val now = System.currentTimeMillis()
                runtimeGate.publishPreparedMany(
                    workspaceIds = needsUpdate,
                    prepare = { needsUpdate.associateWith { WorkspaceChangeSpec.structural() } },
                    publish = {
                        // Also clear legacy BROKEN on intact shared rows before updating eligible IDs.
                        for (id in needsUpdate) {
                            dao.updateShellStatus(id, expectedSharedStatus, now)
                        }
                    },
                )
            }
        }
        rtManager?.refreshSharedSnapshot()
        rtManager?.refreshStorageStatsAsync()
    }

    suspend fun getById(id: String): WorkspaceEntity? = dao.getById(id)

    /** Lightweight remote_path projection (zero network, no KeyStore, preserves raw value without trimming). */
    internal suspend fun remoteSubagentTarget(workspaceId: String) =
        remoteConfigDao?.getByWorkspaceId(workspaceId)?.toEndpointConfig()

    suspend fun remotePath(workspaceId: String): String? {
        val workspace = dao.getById(workspaceId) ?: return null
        if (!workspace.isSsh) return null
        return remoteConfigDao?.getRemotePathByWorkspaceId(workspaceId)?.takeIf { it.isNotBlank() }
    }

    /** Zero-network, zero-Keystore cloud sandbox config lookup. */
    suspend fun sandboxConfig(workspaceId: String): WorkspaceSandboxConfigEntity? =
        sandboxConfigDao?.getByWorkspaceId(workspaceId)

    /** Normalized POSIX workspace directory for a cloud sandbox workspace; null for non-sandbox workspaces. */
    suspend fun sandboxWorkspaceDir(workspaceId: String): String? {
        val workspace = dao.getById(workspaceId) ?: return null
        if (!workspace.isSandbox) return null
        return sandboxConfigDao?.getByWorkspaceId(workspaceId)?.normalizedWorkspaceDir()
    }

    /** Zero-network Plan A effective public host (`<sandboxId>.<domain>`) when live, non-LOST, and public access is enabled. */
    suspend fun sandboxEffectivePublicHost(workspaceId: String): String? {
        val workspace = dao.getById(workspaceId) ?: return null
        if (!workspace.isSandbox) return null
        val (cfg, projection) = readConsistentSandboxConfigAndProjection(workspaceId) ?: return null
        val activeSandboxId = cfg.sandboxId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val status = projection?.status?.takeIf { projection.statusSandboxId == activeSandboxId }
        return me.rerere.rikkihub.data.workspace.computeEffectiveSandboxPublicHost(cfg, projection, status)
    }

    /**
     * Zero-network Plan A public port intent/active check (excludes LOST instances).
     * True when `publicAccess == true` and either the sandbox has not yet been lazily created (`sandboxId == null`)
     * or the tracked instance is not known to be [me.rerere.workspace.sandbox.SandboxStatus.LOST].
     */
    suspend fun sandboxPublicAccessEnabled(workspaceId: String): Boolean {
        val workspace = dao.getById(workspaceId) ?: return false
        if (!workspace.isSandbox) return false
        val (cfg, projection) = readConsistentSandboxConfigAndProjection(workspaceId) ?: return false
        if (!cfg.publicAccess) return false
        val activeSandboxId = cfg.sandboxId?.trim()?.takeIf { it.isNotEmpty() }
        if (
            activeSandboxId != null &&
            projection != null &&
            projection.status == me.rerere.workspace.sandbox.SandboxStatus.LOST &&
            projection.statusSandboxId == activeSandboxId
        ) {
            return false
        }
        return true
    }

    private suspend fun readConsistentSandboxConfigAndProjection(
        workspaceId: String,
    ): Pair<WorkspaceSandboxConfigEntity, me.rerere.workspace.sandbox.SandboxSessions.RuntimeProjection?>? {
        val configDao = sandboxConfigDao ?: return null
        val backend = sandboxBackend ?: return configDao.getByWorkspaceId(workspaceId)?.let { it to null }
        var lastEntity: WorkspaceSandboxConfigEntity? = null
        var lastProjection: me.rerere.workspace.sandbox.SandboxSessions.RuntimeProjection? = null
        repeat(3) {
            val before = backend.runtimeProjectionByWorkspaceId(workspaceId)
            val entity = configDao.getByWorkspaceId(workspaceId) ?: return null
            val after = backend.runtimeProjectionByWorkspaceId(workspaceId)
            if (
                before.entryId == after.entryId &&
                before.stateVersion == after.stateVersion &&
                before.generation == after.generation
            ) {
                return entity to after
            }
            lastEntity = entity
            lastProjection = after
        }
        val entity = lastEntity ?: return null
        return entity to (lastProjection ?: backend.runtimeProjectionByWorkspaceId(workspaceId))
    }

    /**
     * Zero-network, secret-free identity fingerprint for approvals, previews, and read-coverage tracking.
     * Anchored on [WorkspaceSandboxConfigEntity.revision] (and creation/dir config) rather than `sandboxId`
     * so first-turn lazy creation (`null -> id` under the same revision) does not invalidate in-flight approvals,
     * while any config edit, reset, or instance clear atomically rotates `revision` and revokes stale grants.
     */
    internal suspend fun sandboxIdentityFingerprint(workspaceId: String): String? {
        val cfg = sandboxConfigDao?.getByWorkspaceId(workspaceId) ?: return null
        return listOf(
            cfg.service,
            cfg.apiUrl,
            cfg.domain,
            cfg.template,
            cfg.normalizedWorkspaceDir(),
            cfg.publicAccess,
            cfg.revision,
        ).joinToString("\u0000")
    }

    /**
     * Short token embedded in [workspaceToolViewFingerprint] to revoke pending tools on sandbox edit/reset.
     * Anchored strictly on `revision` (rotated atomically on every config edit, reset, or sandbox clear)
     * so first lazy-create (`null -> created`) in a multi-tool turn never triggers spurious `VIEW_STALE`.
     */
    internal suspend fun sandboxViewToken(workspaceId: String): String? {
        val cfg = sandboxConfigDao?.getByWorkspaceId(workspaceId) ?: return null
        return cfg.revision.takeIf { it.isNotBlank() }
    }

    /** Publishes a cloud sandbox config/reset change through [runtimeGate] so pending tools and sessions invalidate. */
    internal suspend fun notifySandboxConfigChanged(id: String) {
        var baseline: WorkspaceEntity? = null
        runtimeGate.publishPrepared(
            workspaceId = id,
            prepare = {
                val current = dao.getById(id)
                baseline = current
                if (current == null || !current.isSandbox) null else WorkspaceChangeSpec.structural()
            },
            publish = {
                val current = baseline ?: return@publishPrepared Unit
                sessionInvalidation.closeWorkspace(current.id, current.root, affectedStableIds = null)
                val now = maxOf(System.currentTimeMillis(), current.updatedAt + 1L)
                dao.touchUpdatedAt(id, now)
                dao.getById(id)?.let { updated ->
                    runCatching { onBackendTopologyChanged(updated) }
                }
            },
        )
    }

    /** 所有 App/Web 配置写入都在同一发布通道：先封准入并等待受影响操作，再事务写列差分。 */
    suspend fun update(
        id: String,
        transform: suspend (WorkspaceEntity) -> WorkspaceEntity,
    ): WorkspaceEntity? = applyConfigPatch(id, transform)

    /** [transform] must be side-effect-free: preview for cancellation, then merge again inside Room transaction. */
    suspend fun applyConfigPatch(
        id: String,
        transform: suspend (WorkspaceEntity) -> WorkspaceEntity,
    ): WorkspaceEntity? {
        var baseline: WorkspaceEntity? = null
        var prepared: WorkspaceEntity? = null
        var preparedSpec: WorkspaceChangeSpec? = null
        return runtimeGate.publishPrepared(
            workspaceId = id,
            prepare = {
                val current = dao.getById(id)
                baseline = current
                val next = current?.let { transform(it) }
                prepared = next
                if (current == null || next == null) null else {
                    require(next.id == current.id && next.root == current.root &&
                        next.createdAt == current.createdAt
                    ) { "Workspace identity cannot be changed" }
                    if (next.codemodeMode != current.codemodeMode) {
                        CodemodeMode.parseStrict(next.codemodeMode)
                    }
                    if (next.codemodeApproval != current.codemodeApproval) {
                        CodemodeApprovalPolicy.parseStrict(next.codemodeApproval)
                    }
                    WorkspaceToolEnablement.parse(next.toolEnablement)
                    if (next.subagentPresets != current.subagentPresets) {
                        validateLinkedPresetOwnership(current, next)
                    }
                    workspaceConfigChangeSpec(current, next).also { spec ->
                        preparedSpec = spec
                    }
                }
            },
            publish = {
                val next = prepared
                preparedSpec?.let { spec ->
                    // Structural changes close existing terminals; a tool toggle only closes
                    // model resources explicitly registered for that stable ID (never user terminals).
                    baseline?.let {
                        sessionInvalidation.closeWorkspace(it.id, it.root, spec.affectedStableIds)
                    }
                }
                val base = baseline
                if (base != null && next != null) {
                    if (base.mode != next.mode || base.backendKind != next.backendKind || base.linuxRuntimeId != next.linuxRuntimeId) {
                        check(!hasUnconfirmedFreehandCommand(id)) { "Freehand 命令尚未确认退出，请检查运行环境后再切换。" }
                        check(!hasUnconfirmedBackgroundTask(id)) { "后台命令尚未确认退出，请检查运行环境后再切换。" }
                    }
                }
                if (next == null) null else dao.updateInTransaction(id) { latest ->
                    // Fail rather than publish a stale entity if a caller bypassed this repository.
                    check(latest == baseline) { "Workspace changed outside the configuration publication gate" }
                    // JSON maps are read/merged inside the Room transaction, not written from a UI entity.
                    val merged = transform(latest)
                    check(merged == next) { "Workspace configuration transform must be deterministic" }
                    merged
                }?.also { updated ->
                    if (base != null && updated.backendKind != base.backendKind) {
                        runCatching { onBackendTopologyChanged(updated) }
                    }
                }
            },
        )
    }

    /** Trusted library projector only: sorted gates, complete preparation, then one caller-owned Room transaction. */
    internal suspend fun <T> publishPresetLibraryBatch(
        workspaceIds: Collection<String>,
        prepare: suspend () -> Map<String, Pair<WorkspaceEntity, WorkspaceEntity>>,
        publish: suspend (Map<String, Pair<WorkspaceEntity, WorkspaceEntity>>) -> T,
    ): T {
        val ids = workspaceIds.toSet()
        var plans: Map<String, Pair<WorkspaceEntity, WorkspaceEntity>> = emptyMap()
        return runtimeGate.publishPreparedMany(ids, prepare = {
            plans = prepare().toMap()
            require(plans.keys == ids) { "Publication must include exactly its prepared workspaces" }
            plans.mapValues { (id, pair) ->
                val (current, next) = pair
                require(current.id == id && next.id == current.id && next.root == current.root &&
                    next.createdAt == current.createdAt && next.mode == current.mode &&
                    next.freehand == current.freehand
                ) { "Workspace identity cannot be changed" }
                if (next.toolEnablement != current.toolEnablement) WorkspaceToolEnablement.parse(next.toolEnablement)
                if (next.subagentPresets != current.subagentPresets) WorkspaceSubagentPresets.parse(next.subagentPresets)
                workspaceConfigChangeSpec(current, next)
            }
        }, publish = {
            plans.values.forEach { (current, next) ->
                workspaceConfigChangeSpec(current, next)?.let { spec ->
                    sessionInvalidation.closeWorkspace(current.id, current.root, spec.affectedStableIds)
                }
            }
            publish(plans)
        })
    }

    /** Must be invoked inside the library's outer Room transaction; no whole-row UPDATE/REPLACE. */
    internal suspend fun writePreparedPresetLibraryBatch(plans: Map<String, Pair<WorkspaceEntity, WorkspaceEntity>>) {
        for ((id, pair) in plans.toSortedMap()) {
            val (baseline, next) = pair
            if (next == baseline) {
                if (dao.getById(id) != baseline) throw SubagentPresetConflictException("Workspace changed concurrently")
                continue
            }
            val saved = dao.updateInTransaction(id) { latest ->
                if (latest != baseline) throw SubagentPresetConflictException("Workspace changed concurrently")
                next
            }
            if (saved == null) throw NoSuchElementException("Workspace not found: $id")
        }
    }

    /** Local editors may reorder shared snapshots but cannot edit/remove/forge their provenance. */
    private fun validateLinkedPresetOwnership(current: WorkspaceEntity, next: WorkspaceEntity) {
        val before = WorkspaceSubagentPresets.tryParse(current.subagentPresets)
        val after = WorkspaceSubagentPresets.parse(next.subagentPresets)
        require(after.none { it.builtinKind != null }) { "System specialists cannot be workspace presets" }
        if (before == null) {
            require(after.none { it.libraryPresetId != null }) { "Corrupt workspace repair cannot create shared links" }
            return
        }
        val oldById = before.associateBy { it.id }
        for (preset in after.filter { it.libraryPresetId != null }) {
            val old = oldById[preset.id]
                ?: throw SubagentPresetConflictException("Enable shared presets through the preset library")
            if (preset.copy(sortOrder = old.sortOrder, version = old.version) != old || preset.version < old.version) {
                throw SubagentPresetConflictException("Edit shared presets through the preset library")
            }
        }
        val afterById = after.associateBy { it.id }
        for (old in before.filter { it.libraryPresetId != null }) {
            val retained = afterById[old.id]
                ?: throw SubagentPresetConflictException("Disable shared presets through the preset library")
            if (retained.copy(sortOrder = old.sortOrder, version = old.version) != old || retained.version < old.version) {
                throw SubagentPresetConflictException("Edit shared presets through the preset library")
            }
        }
    }

    suspend fun create(
        name: String,
        mode: WorkspaceMode = WorkspaceMode.NORMAL,
        remoteEnabled: Boolean = false,
        codemodeMode: CodemodeMode = CodemodeMode.OFF,
        codemodeApproval: CodemodeApprovalPolicy = CodemodeApprovalPolicy.FOLLOW_TOOLS,
        linuxRuntimeIdOverride: String? = UNSPECIFIED_RUNTIME_OVERRIDE,
        backendKind: WorkspaceBackendKind = if (remoteEnabled) WorkspaceBackendKind.SSH_DIRECT else WorkspaceBackendKind.LOCAL,
    ): WorkspaceEntity {
        if (backendKind == WorkspaceBackendKind.SANDBOX) {
            require(mode == WorkspaceMode.NORMAL) {
                "Cloud sandbox workspaces do not support Freehand mode"
            }
        }
        val isNonLocal = backendKind != WorkspaceBackendKind.LOCAL
        val exposeSharedFiles = mode != WorkspaceMode.FREEHAND
        val id = Uuid.random().toString()
        val now = System.currentTimeMillis()
        val finalName = name.trim().ifBlank { "Workspace" }
        require(!isNameTaken(finalName, excludeId = null)) {
            "Workspace name already exists: $finalName"
        }
        val rtManager = runtimeManagerProvider?.invoke()
        val buildAndInsert: suspend () -> WorkspaceEntity = {
            val resolvedRuntimeId: String? = when {
                isNonLocal -> null
                linuxRuntimeIdOverride != UNSPECIFIED_RUNTIME_OVERRIDE -> linuxRuntimeIdOverride
                rtManager != null -> me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED
                else -> null
            }
            val initialShellStatus = when {
                isNonLocal -> WorkspaceShellStatus.DISABLED.name
                resolvedRuntimeId == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED && rtManager != null -> {
                    val maint = runtimeCoordinator?.maintenanceMode(
                        me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.RUNTIME_KEY_SHARED,
                    )
                    when {
                        maint == me.rerere.rikkihub.data.workspace.RuntimeMaintenanceMode.INSTALLING ||
                            maint == me.rerere.rikkihub.data.workspace.RuntimeMaintenanceMode.UNINSTALLING ->
                            WorkspaceShellStatus.INSTALLING.name
                        rtManager.isSharedReady() -> WorkspaceShellStatus.READY.name
                        else -> WorkspaceShellStatus.DISABLED.name
                    }
                }
                else -> WorkspaceShellStatus.DISABLED.name
            }
            val workspace = WorkspaceEntity(
                id = id,
                name = finalName,
                root = id,
                shellStatus = initialShellStatus,
                createdAt = now,
                updatedAt = now,
                lastAccessAt = null,
                exposeUpload = exposeSharedFiles,
                exposeSkills = exposeSharedFiles,
                exposeToolOutputs = mode != WorkspaceMode.FREEHAND,
                // 新工作区默认关闭子代理工具（可在「工具启用」里打开）；已有工作区不受影响
                toolEnablement = WorkspaceToolEnablement.validatedJson(mapOf(BuiltinToolIds.SUBAGENT to false)),
                backendKind = backendKind,
                codemodeMode = codemodeMode.id,
                codemodeApproval = codemodeApproval.id,
                linuxRuntimeId = resolvedRuntimeId,
            ).withMode(mode)
            onBackendTopologyChanged(workspace)
            if (backendKind == WorkspaceBackendKind.LOCAL) {
                manager.ensureWorkspace(workspace.root)
            }
            dao.insert(workspace)
            workspace
        }
        val created = if (runtimeCoordinator != null) {
            runtimeCoordinator.withMembershipLock(buildAndInsert)
        } else {
            buildAndInsert()
        }
        rtManager?.refreshSharedSnapshot()
        return created
    }

    suspend fun rename(id: String, name: String): Boolean = applyConfigPatch(id) { workspace ->
        val finalName = name.trim().ifBlank { workspace.name }
        require(!isNameTaken(finalName, excludeId = id)) {
            "Workspace name already exists: $finalName"
        }
        workspace.copy(name = finalName)
    } != null

    /** 名字是否已被其他 workspace 占用（trim 后精确匹配，排除 [excludeId] 自身） */
    suspend fun isNameTaken(name: String, excludeId: String?): Boolean {
        val target = name.trim()
        return dao.getAll().any { it.id != excludeId && it.name.trim() == target }
    }

    /** 原子切换工作区工具模式，同时写入互斥位且保持挂载开关原样不动。 */
    suspend fun setMode(id: String, mode: WorkspaceMode): Boolean =
        applyConfigPatch(id) { ws ->
            if (ws.isSandbox && mode == WorkspaceMode.FREEHAND) {
                throw IllegalArgumentException("Cloud sandbox workspaces do not support Freehand mode")
            }
            ws.withMode(mode)
        } != null

    suspend fun setCodemodeMode(id: String, mode: CodemodeMode): Boolean =
        applyConfigPatch(id) { it.copy(codemodeMode = mode.id) } != null

    suspend fun setCodemodeApproval(id: String, policy: CodemodeApprovalPolicy): Boolean =
        applyConfigPatch(id) { it.copy(codemodeApproval = policy.id) } != null

    /** SSH-only toggle between LOCAL(0) and SSH_DIRECT(1); explicitly rejects cloud sandbox workspaces. */
    suspend fun setRemoteEnabled(id: String, enabled: Boolean): Boolean =
        applyConfigPatch(id) { ws ->
            require(!ws.isSandbox) { "Cloud sandbox workspaces cannot be toggled via SSH remote settings" }
            val nextKind = if (enabled) WorkspaceBackendKind.SSH_DIRECT else WorkspaceBackendKind.LOCAL
            val nextShellStatus = if (enabled) ws.shellStatus else projectLocalShellStatus(ws)
            ws.copy(backendKind = nextKind, shellStatus = nextShellStatus)
        }?.also { ws ->
            if (enabled) clearSharedCliWorkspaceIfMatches(id)
        } != null

    /**
     * Publishes a remote SSH endpoint/enablement change inside the workspace structural publication gate:
     * seals & drains in-flight operations first, then runs [applyRemoteChange], clears remote sync state,
     * updates [WorkspaceEntity.remoteEnabled] (and re-projects local shellStatus when unbinding remote),
     * and notifies backend topology listeners before unsealing.
     */
    internal data class LocalConversionBindingReport(
        val detachedAssistantCount: Int = 0,
        val detachedConversationCount: Int = 0,
        val removedExtraLocalCount: Int = 0,
    )

    suspend fun publishRemoteConfigChange(
        id: String,
        enabled: Boolean,
        applyRemoteChange: suspend (WorkspaceEntity) -> Unit,
    ): Boolean = publishRemoteConfigChangeWithReport(id, enabled, applyRemoteChange).first

    internal suspend fun publishRemoteConfigChangeWithReport(
        id: String,
        enabled: Boolean,
        applyRemoteChange: suspend (WorkspaceEntity) -> Unit,
    ): Pair<Boolean, LocalConversionBindingReport> {
        var baseline: WorkspaceEntity? = null
        val saved = runtimeGate.publishPrepared(
            workspaceId = id,
            prepare = {
                val current = dao.getById(id)
                baseline = current
                if (current == null) {
                    null
                } else {
                    require(!current.isSandbox) { "Cloud sandbox workspaces cannot be modified via SSH remote settings" }
                    WorkspaceChangeSpec.structural()
                }
            },
            publish = {
                val current = baseline ?: return@publishPrepared null
                require(!current.isSandbox) { "Cloud sandbox workspaces cannot be modified via SSH remote settings" }
                sessionInvalidation.closeWorkspace(current.id, current.root, affectedStableIds = null)
                withContext(Dispatchers.IO) {
                    applyRemoteChange(current)
                }
                val nextKind = if (enabled) WorkspaceBackendKind.SSH_DIRECT else WorkspaceBackendKind.LOCAL
                val reprojectedShell = if (enabled) current.shellStatus else withContext(Dispatchers.IO) {
                    projectLocalShellStatus(current)
                }
                dao.updateInTransaction(id) { latest ->
                    check(latest == current) { "Workspace changed outside the configuration publication gate" }
                    latest.copy(backendKind = nextKind, shellStatus = reprojectedShell)
                }?.also { updated ->
                    runCatching { onBackendTopologyChanged(updated) }
                }
            },
        )
        if (saved == null) return false to LocalConversionBindingReport()
        if (enabled) {
            clearSharedCliWorkspaceIfMatches(id)
            return true to LocalConversionBindingReport()
        }
        val report = runCatching { normalizeBindingsAfterLocalConversion(id) }
            .onFailure { Log.w(TAG, "Failed to normalize workspace bindings after local conversion ($id)", it) }
            .getOrDefault(LocalConversionBindingReport())
        return true to report
    }

    /**
     * 远端工作区转为本地后，规范化全量助手与闭锁会话（含软删除行）：
     * - 已有本地主区时移除该附加绑定并保留原主区及其数据；
     * - 无本地主区时将新本地工作区置首并由下游按主区变更清 cwd。
     */
    internal suspend fun normalizeBindingsAfterLocalConversion(workspaceId: String): LocalConversionBindingReport {
        val convertedUuid = Uuid.parseOrNull(workspaceId) ?: return LocalConversionBindingReport()
        val allById = dao.getAll().associateBy { it.id }
        var detachedAssistants = 0
        var removedFromAssistants = 0
        settingsStore.mutate(workspaceOrigin = WorkspaceOrigin.OTHER) { settings ->
            var anyChanged = false
            val nextAssistants = settings.assistants.map { assistant ->
                val currentIds = assistant.workspaceIds
                if (convertedUuid !in currentIds) return@map assistant
                val norm = normalizeWorkspaceIdsWithReport(currentIds, allById, preserveUnknown = true)
                if (norm.ids == currentIds) return@map assistant
                anyChanged = true
                if (norm.removedExtraLocalIds.isNotEmpty()) {
                    detachedAssistants++
                    removedFromAssistants += norm.removedExtraLocalIds.size
                }
                assistant.withWorkspaceIds(norm.ids)
            }
            if (anyChanged) settings.copy(assistants = nextAssistants) else settings
        }
        val lockedMutations = normalizeLockedConversationsAfterLocal?.invoke(workspaceId).orEmpty()
        if (lockedMutations.isNotEmpty()) {
            runCatching { onWorkspaceBindingsMutated?.invoke(lockedMutations) }
                .onFailure { Log.w(TAG, "Failed to notify in-memory sessions after local conversion ($workspaceId)", it) }
        }
        val detachedConversations = lockedMutations.count { it.removedExtraLocalIds.isNotEmpty() }
        val removedFromConversations = lockedMutations.sumOf { it.removedExtraLocalIds.size }
        return LocalConversionBindingReport(
            detachedAssistantCount = detachedAssistants,
            detachedConversationCount = detachedConversations,
            removedExtraLocalCount = removedFromAssistants + removedFromConversations,
        )
    }

    private fun projectLocalShellStatus(ws: WorkspaceEntity): String {
        val localMgr = localWorkspaceManager
        if (localMgr != null && !localMgr.filesDir(ws.root).isDirectory) {
            return WorkspaceShellStatus.BROKEN.name
        }
        val rtManager = runtimeManagerProvider?.invoke()
        return when {
            ws.linuxRuntimeId == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED && rtManager != null -> {
                if (rtManager.isSharedInstalling()) WorkspaceShellStatus.INSTALLING.name
                else if (rtManager.isSharedReady()) WorkspaceShellStatus.READY.name
                else WorkspaceShellStatus.DISABLED.name
            }
            localMgr != null -> if (localMgr.hasRootfs(ws.root)) WorkspaceShellStatus.READY.name else WorkspaceShellStatus.DISABLED.name
            else -> if (manager.hasRootfs(ws.root)) WorkspaceShellStatus.READY.name else WorkspaceShellStatus.DISABLED.name
        }
    }

    suspend fun <T> withFilesRoot(id: String, block: suspend (File) -> T): T = runtimeGate.withOperation(
        workspaceId = id,
        kind = WorkspaceOperationKind.FILE_OPERATION,
        handleClass = WorkspaceHandleClass.FILE_OPERATION,
        waitIfSealed = true,
        validate = { dao.getById(id) != null },
    ) {
        val workspace = requireWorkspace(id)
        withContext(Dispatchers.IO) { block(manager.filesDir(workspace.root)) }
    }

    suspend fun setExposedMount(id: String, target: String, exposed: Boolean): Boolean {
        if (target !in setOf("/upload", "/skills", "/tool_outputs")) return false
        return applyConfigPatch(id) { workspace ->
            when (target) {
                "/upload" -> workspace.copy(exposeUpload = exposed)
                "/skills" -> workspace.copy(exposeSkills = exposed)
                else -> workspace.copy(exposeToolOutputs = exposed)
            }
        } != null
    }

    suspend fun setSubagentModel(id: String, modelId: String?): Boolean = applyConfigPatch(id) {
        it.copy(subagentModelId = modelId?.trim()?.takeIf(String::isNotEmpty))
    } != null

    suspend fun setSubagentAllowContext(id: String, allowContext: Boolean): Boolean = applyConfigPatch(id) {
        it.copy(subagentAllowContext = allowContext)
    } != null

    /** Allocate identity outside the twice-executed transform; callers cannot choose server IDs/versions. */
    suspend fun createSubagentPreset(
        workspaceId: String,
        preset: WorkspaceSubagentPreset,
        /** Management gateway only: host-allocated ID frozen in an approved proposal. */
        assignedId: String? = null,
    ): WorkspaceSubagentPreset {
        require(preset.libraryPresetId == null) { "Local presets cannot forge a library association" }
        assignedId?.let { require(runCatching { Uuid.parse(it) }.isSuccess) { "Invalid assigned preset id" } }
        val newId = assignedId ?: Uuid.random().toString()
        val draft = if (preset.builtinKind != null || (assignedId == null && preset.legacyWorkspaceAccess)) {
            WorkspaceSubagentPresets.independentCopy(preset)
        } else preset
        val normalized = WorkspaceSubagentPresets.normalize(draft).copy(
            id = newId,
            version = if (assignedId == null) 1 else draft.version,
            executionRevision = if (assignedId == null) 1 else draft.executionRevision,
        )
        val saved = applyConfigPatch(workspaceId) { workspace ->
            val current = WorkspaceSubagentPresets.parse(workspace.subagentPresets)
            if (current.any { it.id == newId }) throw SubagentPresetConflictException("Preset id already exists")
            val sortOrder = if (assignedId != null && normalized.version > 1) normalized.sortOrder
                else current.maxOfOrNull { it.sortOrder }?.let { Math.addExact(it, 1) } ?: 0
            workspace.copy(subagentPresets = WorkspaceSubagentPresets.encode(
                current + normalized.copy(sortOrder = sortOrder),
            ))
        } ?: throw NoSuchElementException("Workspace not found: $workspaceId")
        return WorkspaceSubagentPresets.parse(saved.subagentPresets).first { it.id == newId }
    }

    /** Key/identity are immutable; order and counters remain server-owned (use reorder for order). */
    suspend fun updateSubagentPreset(
        workspaceId: String,
        preset: WorkspaceSubagentPreset,
        expectedVersion: Long,
    ): WorkspaceSubagentPreset = updateSubagentPreset(workspaceId, preset.id, expectedVersion) { preset }

    suspend fun updateSubagentPreset(
        workspaceId: String,
        presetId: String,
        expectedVersion: Long,
        edit: (WorkspaceSubagentPreset) -> WorkspaceSubagentPreset,
    ): WorkspaceSubagentPreset {
        val saved = applyConfigPatch(workspaceId) { workspace ->
            val current = WorkspaceSubagentPresets.parse(workspace.subagentPresets)
            val old = current.firstOrNull { it.id == presetId }
                ?: throw NoSuchElementException("Subagent preset not found: $presetId")
            checkSubagentPresetVersion(old, expectedVersion)
            if (old.libraryPresetId != null) throw SubagentPresetConflictException("Edit shared presets through the preset library")
            val normalized = WorkspaceSubagentPresets.normalize(edit(old).keepExtensions(old))
            WorkspaceSubagentPresets.validateEdit(old, normalized)
            val updated = normalized.copy(
                sortOrder = old.sortOrder,
                version = Math.addExact(old.version, 1L),
                executionRevision = if (WorkspaceSubagentPresets.sameExecution(old, normalized)) {
                    old.executionRevision
                } else Math.addExact(old.executionRevision, 1L),
            )
            workspace.copy(subagentPresets = WorkspaceSubagentPresets.encode(
                current.map { if (it.id == old.id) updated else it },
            ))
        } ?: throw NoSuchElementException("Workspace not found: $workspaceId")
        return WorkspaceSubagentPresets.parse(saved.subagentPresets).first { it.id == presetId }
    }

    suspend fun deleteSubagentPreset(workspaceId: String, presetId: String, expectedVersion: Long) {
        applyConfigPatch(workspaceId) { workspace ->
            val current = WorkspaceSubagentPresets.parse(workspace.subagentPresets)
            val old = current.firstOrNull { it.id == presetId }
                ?: throw NoSuchElementException("Subagent preset not found: $presetId")
            checkSubagentPresetVersion(old, expectedVersion)
            if (old.libraryPresetId != null) throw SubagentPresetConflictException("Disable shared presets through the preset library")
            workspace.copy(subagentPresets = WorkspaceSubagentPresets.encode(
                current.filterNot { it.id == presetId },
            ))
        } ?: throw NoSuchElementException("Workspace not found: $workspaceId")
    }

    /** Exact membership and every expected version are checked before changing any order. */
    suspend fun reorderSubagentPresets(
        workspaceId: String,
        presetIds: List<String>,
        expectedVersions: Map<String, Long>,
    ): List<WorkspaceSubagentPreset> {
        // Snapshot mutable caller collections before preview/transaction execution.
        val ids = presetIds.toList()
        val versions = expectedVersions.toMap()
        val saved = applyConfigPatch(workspaceId) { workspace ->
            val current = WorkspaceSubagentPresets.parse(workspace.subagentPresets)
            val byId = current.associateBy { it.id }
            ids.forEach { id ->
                if (id !in byId) throw NoSuchElementException("Subagent preset not found: $id")
            }
            require(ids.size == byId.size && ids.toSet() == byId.keys) {
                "Preset order must contain the entire exact ID set without duplicates"
            }
            require(versions.keys == byId.keys) { "Expected versions must contain the entire exact ID set" }
            current.forEach { checkSubagentPresetVersion(it, versions.getValue(it.id)) }
            val reordered = ids.mapIndexed { order, id ->
                val old = byId.getValue(id)
                if (old.sortOrder == order) old else old.copy(
                    sortOrder = order, version = Math.addExact(old.version, 1L),
                )
            }
            workspace.copy(subagentPresets = WorkspaceSubagentPresets.encode(reordered))
        } ?: throw NoSuchElementException("Workspace not found: $workspaceId")
        return WorkspaceSubagentPresets.parse(saved.subagentPresets).sortedBy { it.sortOrder }
    }

    /** Explicit recovery only: healthy catalogs must be edited/deleted through version-checked APIs. */
    suspend fun resetSubagentPresets(workspaceId: String) {
        applyConfigPatch(workspaceId) { workspace ->
            require(WorkspaceSubagentPresets.tryParse(workspace.subagentPresets) == null) {
                "Only a corrupt subagent preset collection can be reset"
            }
            workspace.copy(subagentPresets = WorkspaceSubagentPresets.encode(emptyList()))
        } ?: throw NoSuchElementException("Workspace not found: $workspaceId")
    }

    private fun checkSubagentPresetVersion(preset: WorkspaceSubagentPreset, expectedVersion: Long) {
        if (preset.version != expectedVersion) throw SubagentPresetConflictException()
    }

    suspend fun setShellCompatibilityMode(id: String, enabled: Boolean) {
        applyConfigPatch(id) { it.copy(shellCompatibilityMode = enabled) }
    }

    /**
     * 「首条消息附带文件列表」：列会话工作目录 [workspaceCwd]（null = `/workspace`；限定到该目录时也是它）
     * 的一层或指定层数。开关关、未 READY、目录不存在、被配置变更取消或读不到时返回 null（不附带、不阻断发送）。
     */
    suspend fun fileSnapshotForFirstMessage(
        id: String,
        workspaceCwd: String?,
        workspaceCwdScoped: Boolean = false,
    ): String? {
        val relative = runCatching { me.rerere.workspace.WorkspaceFilesScope.normalize(workspaceCwd) ?: "" }
            .getOrNull() ?: return null
        val filesScope = if (workspaceCwdScoped && relative.isNotEmpty()) relative else null
        var captured: WorkspaceEntity? = null
        var capturedRemotePath: String? = null
        return try {
            runtimeGate.withOperation(
                workspaceId = id,
                kind = WorkspaceOperationKind.FILE_OPERATION,
                handleClass = WorkspaceHandleClass.FILE_OPERATION,
                validate = {
                    val ws = dao.getById(id)
                    if (ws == null || !ws.firstMessageFileSnapshot || !ws.filesReady) {
                        false
                    } else {
                        captured = ws
                        capturedRemotePath = if (ws.isSsh) remotePath(id) else null
                        true
                    }
                },
            ) {
                val workspace = captured ?: return@withOperation null
                val rawRemotePath = capturedRemotePath
                val guestPath = if (relative.isEmpty()) "/workspace" else "/workspace/$relative"
                val useScopedRootfsList = workspace.remoteEnabled && filesScope != null
                val mounts = if (useScopedRootfsList) agentMounts(workspace, filesScope) else null

                suspend fun listDir(dirPath: String, isGuest: Boolean): List<WorkspaceFileEntry>? {
                    currentCoroutineContext().ensureActive()
                    return try {
                        runInterruptible(Dispatchers.IO) {
                            requireFilesAvailable(workspace)
                            if (workspace.isSandbox) {
                                val sb = sandboxBackend ?: return@runInterruptible null
                                if (!sb.workspaceExists(workspace.root)) return@runInterruptible null
                                if (useScopedRootfsList) {
                                    val targetGuest = if (isGuest) dirPath else "/workspace/$dirPath"
                                    sb.listRootfsWithoutWake(workspace.root, targetGuest, mounts!!)
                                } else {
                                    val targetRel = if (isGuest) {
                                        me.rerere.workspace.ssh.SshRemotePaths.stripVirtualWorkspacePrefix(dirPath)
                                    } else {
                                        dirPath
                                    }
                                    sb.listFilesWithoutWake(workspace.root, targetRel, WorkspaceStorageArea.FILES)
                                }
                            } else if (useScopedRootfsList) {
                                val targetGuest = if (isGuest) dirPath else "/workspace/$dirPath"
                                manager.listRootfs(workspace.root, targetGuest, mounts!!)
                            } else {
                                val targetRel = if (isGuest) {
                                    me.rerere.workspace.ssh.SshRemotePaths.stripVirtualWorkspacePrefix(dirPath)
                                } else {
                                    dirPath
                                }
                                manager.listFiles(workspace.root, targetRel, WorkspaceStorageArea.FILES)
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        currentCoroutineContext().ensureActive()
                        null
                    }
                }

                val rootEntries = listDir(if (useScopedRootfsList) guestPath else relative, isGuest = useScopedRootfsList)
                    ?: return@withOperation null

                val remoteDisplayPath = if (workspace.isSsh && filesScope == null && rawRemotePath != null) {
                    val fullRemote = if (relative.isEmpty()) {
                        rawRemotePath
                    } else {
                        runCatching { me.rerere.workspace.ssh.SshRemotePaths.joinRemote(rawRemotePath, relative) }.getOrNull()
                    }
                    if (me.rerere.rikkihub.data.workspace.isSafePromptPath(rawRemotePath) &&
                        me.rerere.rikkihub.data.workspace.isSafePromptPath(fullRemote)
                    ) {
                        fullRemote
                    } else {
                        null
                    }
                } else {
                    null
                }

                me.rerere.rikkihub.data.workspace.formatWorkspaceFileTreeSuspending(
                    guestPath = guestPath,
                    depth = workspace.firstMessageFileSnapshotDepth,
                    rootEntries = rootEntries,
                    isRemote = workspace.remoteEnabled,
                    remoteDisplayPath = remoteDisplayPath,
                ) { dir ->
                    listDir(dir.path, isGuest = useScopedRootfsList)
                }
            }
        } catch (_: me.rerere.rikkihub.data.workspace.WorkspacePolicyCancellationException) {
            currentCoroutineContext().ensureActive()
            null
        } catch (_: me.rerere.rikkihub.data.workspace.WorkspaceUnavailableException) {
            currentCoroutineContext().ensureActive()
            null
        }
    }

    suspend fun setToolApproval(id: String, toolName: String, needsApproval: Boolean): Boolean {
        require(toolName in WorkspaceToolDefaultApprovals) { "Unknown workspace tool id: $toolName" }
        return applyConfigPatch(id) {
            it.copy(toolApprovals = WorkspaceToolEnablement.mergedJson(it.toolApprovals, mapOf(toolName to needsApproval)))
        } != null
    }

    /** 增量 patch 仅接受稳定 ID；损坏配置拒绝写入，不静默恢复全开。 */
    suspend fun setToolEnablement(id: String, toolId: String, enabled: Boolean): Boolean = applyConfigPatch(id) {
        it.copy(toolEnablement = WorkspaceToolEnablement.mergedJson(it.toolEnablement, mapOf(toolId to enabled)))
    } != null

    suspend fun installRootfs(
        id: String,
        url: String,
        onProgress: (RootfsInstallProgress) -> Unit = {},
    ): Boolean {
        val workspace = dao.getById(id) ?: return false
        if (workspace.remoteEnabled) {
            throw IllegalStateException("Rootfs installation is not supported for remote SSH workspaces")
        }
        val wsKey = me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.runtimeKeyFor(workspace.id, workspace.linuxRuntimeId, false)
        val token = runtimeCoordinator?.beginMaintenance(
            listOf(wsKey),
            me.rerere.rikkihub.data.workspace.RuntimeMaintenanceMode.INSTALLING,
            allowRecoverFromQuarantine = true,
        )
        var keepQuarantined = false
        try {
            if (runtimeCoordinator != null && !runtimeCoordinator.awaitLeasesDrained(wsKey)) {
                keepQuarantined = true
                throw IllegalStateException("Timed out waiting for workspace leases to drain before rootfs installation")
            }
            updateShellState(workspace, WorkspaceShellStatus.INSTALLING.name)
            // runInterruptible 让协程取消转成线程中断, 打断 install 内阻塞的下载/解压循环
            runInterruptible(Dispatchers.IO) {
                manager.installRootfs(workspace.root, url, onProgress)
            }
            if (dao.getById(id)?.remoteEnabled == true) {
                restoreShellState(workspace)
                throw IllegalStateException("Workspace was bound to a remote SSH folder during rootfs installation")
            }
            updateShellState(workspace, WorkspaceShellStatus.READY.name)
            return true
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                restoreShellStateFromDisk(workspace)
            }
            throw e
        } catch (e: InterruptedException) {
            withContext(NonCancellable) {
                restoreShellStateFromDisk(workspace)
            }
            throw CancellationException("Rootfs install cancelled").also { it.initCause(e) }
        } catch (e: Throwable) {
            Log.e(TAG, "installRootfs failed: workspace=${workspace.id}, root=${workspace.root}, url=$url", e)
            withContext(NonCancellable) {
                if (dao.getById(id)?.remoteEnabled != true) {
                    // Never mark an intact workspace BROKEN on download/extract failure; restore real disk state!
                    restoreShellStateFromDisk(workspace)
                }
            }
            throw e
        } finally {
            token?.release(keepQuarantined = keepQuarantined)
            runtimeManagerProvider?.invoke()?.refreshStorageStatsAsync()
        }
    }

    private suspend fun restoreShellStateFromDisk(workspace: WorkspaceEntity) {
        val next = withContext(Dispatchers.IO) {
            if (!manager.workspaceExists(workspace.root)) WorkspaceShellStatus.BROKEN.name
            else if (manager.hasRootfs(workspace.root)) WorkspaceShellStatus.READY.name
            else WorkspaceShellStatus.DISABLED.name
        }
        updateShellState(workspace.id, next)
    }

    private fun requireFilesAvailable(workspace: WorkspaceEntity) {
        if (!workspace.remoteEnabled && workspace.shellStatus == WorkspaceShellStatus.BROKEN.name) {
            throw IllegalStateException("Workspace directory is missing or broken: ${workspace.id}")
        }
    }

    private suspend fun <T> withLinuxAreaGuard(
        workspace: WorkspaceEntity,
        area: WorkspaceStorageArea,
        requireReady: Boolean,
        block: suspend () -> T,
    ): T {
        if (workspace.remoteEnabled || area != WorkspaceStorageArea.LINUX) {
            return block()
        }
        if (requireReady && !workspace.shellReady) {
            throw IllegalStateException("Linux environment is not ready for workspace ${workspace.id}")
        }
        val lease = runtimeCoordinator?.acquireLease(runtimeKeyOf(workspace))
        return try {
            block()
        } finally {
            lease?.close()
        }
    }

    suspend fun listFiles(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
    ): List<WorkspaceFileEntry> = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: return@withContext emptyList()
        requireFilesAvailable(workspace)
        if (!workspace.remoteEnabled && area == WorkspaceStorageArea.LINUX && !workspace.shellReady) {
            return@withContext emptyList()
        }
        withLinuxAreaGuard(workspace, area, requireReady = false) {
            manager.listFiles(workspace.root, path, area)
        }
    }

    /**
     * Zero-wakeup variant of [listFiles] for read-only file browsing and `@` file completion.
     * Cloud sandboxes never lazily create (empty root / [me.rerere.workspace.sandbox.SandboxNotCreatedException])
     * and never wake a paused instance (cold start checks read-only status first and throws
     * [me.rerere.workspace.sandbox.SandboxPausedException] if paused).
     */
    suspend fun listFilesWithoutWake(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
    ): List<WorkspaceFileEntry> = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: return@withContext emptyList()
        requireFilesAvailable(workspace)
        if (!workspace.remoteEnabled && area == WorkspaceStorageArea.LINUX && !workspace.shellReady) {
            return@withContext emptyList()
        }
        withLinuxAreaGuard(workspace, area, requireReady = false) {
            if (workspace.isSandbox) {
                val sb = requireNotNull(sandboxBackend) { "Cloud sandbox backend is unavailable" }
                sb.listFilesWithoutWake(workspace.root, path, area)
            } else {
                manager.listFiles(workspace.root, path, area)
            }
        }
    }

    suspend fun readText(
        id: String,
        path: String,
    ): String = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        requireFilesAvailable(workspace)
        manager.readText(workspace.root, path)
    }

    /**
     * Zero-wakeup variant of [readText] for read-only background helpers such as `@` completion `.gitignore` reads:
     * - Local / SSH workspaces preserve exact [readText] behavior.
     * - Cloud sandbox workspaces never lazily create and never wake a paused instance.
     */
    suspend fun readTextWithoutWake(
        id: String,
        path: String,
    ): String = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        requireFilesAvailable(workspace)
        if (workspace.isSandbox) {
            val sb = requireNotNull(sandboxBackend) { "Cloud sandbox backend is unavailable" }
            sb.readTextWithoutWake(workspace.root, path)
        } else {
            manager.readText(workspace.root, path)
        }
    }

    suspend fun writeText(
        id: String,
        path: String,
        text: String,
        overwrite: Boolean,
    ): WorkspaceFileEntry = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        requireFilesAvailable(workspace)
        manager.ensureWorkspace(workspace.root)
        manager.writeText(workspace.root, path, text, overwrite)
    }

    /** Manual editor snapshot: resource gate, not model tool/shell enablement. Never wakes PAUSED cloud sandboxes. */
    suspend fun readTextSnapshotForPreview(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
    ): me.rerere.workspace.WorkspaceTextSnapshot = runtimeGate.withOperation(
        workspaceId = id,
        kind = WorkspaceOperationKind.FILE_OPERATION,
        handleClass = WorkspaceHandleClass.FILE_OPERATION,
        waitIfSealed = true,
        validate = { dao.getById(id) != null },
    ) {
        withContext(Dispatchers.IO) {
            val workspace = requireWorkspace(id)
            requireFilesAvailable(workspace)
            withLinuxAreaGuard(workspace, area, requireReady = false) {
                if (workspace.isSandbox) {
                    val sb = requireNotNull(sandboxBackend) { "Cloud sandbox backend is unavailable" }
                    sb.readTextSnapshotWithoutWake(workspace.root, path, area)
                } else {
                    manager.readTextSnapshot(workspace.root, path, area)
                }
            }
        }
    }

    private fun fileStamp(file: File): String {
        val path = file.toPath()
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!attrs.isRegularFile) throw EditorSourceChanged()
        val changed = runCatching { Files.getAttribute(path, "unix:ctime", LinkOption.NOFOLLOW_LINKS) }.getOrNull()
        val stamp = listOf(attrs.fileKey() ?: editorProcess, attrs.creationTime(), attrs.lastModifiedTime(), changed)
        return sourceDigest(stamp.toString().encodeToByteArray())
    }

    private fun sourceDigest(bytes: ByteArray) =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

    private suspend fun <T> previewAccess(
        id: String, path: String, filesScope: String?,
        read: (workspace: WorkspaceEntity, backend: WorkspaceBackend, root: String, mounts: WorkspaceMountSelection, source: () -> String) -> T,
    ): T = runtimeGate.withOperation(
        workspaceId = id,
        kind = WorkspaceOperationKind.FILE_OPERATION,
        handleClass = WorkspaceHandleClass.FILE_OPERATION,
        waitIfSealed = true,
        validate = { dao.getById(id) != null },
    ) {
        withContext(Dispatchers.IO) {
            val workspace = dao.getById(id) ?: throw EditorSourceChanged()
            requireFilesAvailable(workspace)
            val mounts = agentMounts(workspace, filesScope)
            val sshRemote = if (workspace.isSsh) remoteConfigDao?.getByWorkspaceId(id) ?: throw EditorSourceChanged() else null
            val sandbox = if (workspace.isSandbox) sandboxConfigDao?.getByWorkspaceId(id) ?: throw EditorSourceChanged() else null
            val location = listOf(
                restoreGeneration(), id, workspace.root, workspace.createdAt, workspace.backendKind.dbCode,
                (workspace.previousMode == "BOOK"), workspace.linuxRuntimeId, path, filesScope,
                sshRemote?.host, sshRemote?.port, sshRemote?.username, sshRemote?.remotePath, sshRemote?.trustedFingerprint,
                sshRemote?.updatedAt,
                sandbox?.service, sandbox?.apiUrl, sandbox?.domain, sandbox?.appliedDomain, sandbox?.workspaceDir,
                sandbox?.sandboxId, sandbox?.revision, sandbox?.updatedAt,
                if (workspace.isLocal) null else editorProcess,
            ).joinToString("\u0000")
            val reader = manager
            read(workspace, reader, workspace.root, mounts) {
                val target = when {
                    workspace.isLocal -> {
                        val file = manager.resolveRootfsFile(workspace.root, path, mounts) ?: throw EditorSourceChanged()
                        listOf(file.canonicalPath, fileStamp(file))
                    }
                    workspace.isSandbox -> {
                        val stat = sandboxBackend?.rootfsStatWithoutWake(workspace.root, path, mounts)
                            ?: reader.rootfsStat(workspace.root, path, mounts)
                        if (!stat.isFile) throw EditorSourceChanged()
                        listOf(stat.path, stat.sizeBytes, stat.updatedAt)
                    }
                    else -> {
                        val stat = reader.rootfsStat(workspace.root, path, mounts)
                        if (!stat.isFile) throw EditorSourceChanged()
                        listOf(stat.path, stat.sizeBytes, stat.updatedAt)
                    }
                }
                sourceDigest((location + target).encodeToByteArray())
            }
        }
    }

    internal suspend fun matchesPreviewSource(id: String, path: String, filesScope: String?, expected: String): Boolean =
        previewAccess(id, path, filesScope) { _, _, _, _, source -> source() == expected.substringBefore(':') }

    internal suspend fun readEditorPreview(
        id: String, path: String, filesScope: String?, expectedSource: String? = null,
    ): Pair<ByteArray, String> = previewAccess(id, path, filesScope) { workspace, backend, root, mounts, source ->
        val before = source()
        if (expectedSource != null && expectedSource.substringBefore(':') != before) throw EditorSourceChanged()
        val bytes = if (workspace.isSandbox && sandboxBackend != null) {
            sandboxBackend.readRootfsFileBoundedWithoutWake(root, path, 8L * 1024 * 1024, mounts) { it.readBytes() }
        } else {
            backend.readRootfsFileBounded(root, path, 8L * 1024 * 1024, mounts) { it.readBytes() }
        }
        // An SFTP/sandbox replacement may have the same size and whole-second timestamp as the displayed file.
        val identity = "$before:${sourceDigest(bytes)}"
        if (before != source() || expectedSource != null && identity != expectedSource) throw EditorSourceChanged()
        bytes to identity
    }

    internal class ReplyEdit(val range: IntRange, val valid: () -> Boolean)
    internal class EditorSourceChanged : IllegalStateException("Editor source changed")
    internal class UnconfirmedEditorWrite : IllegalStateException("Cannot verify the remote save")

    /** Editor reads and commits must identify the same backend *after* admission. Never ensure a missing root. */
    internal inner class EditorFile(val id: String, val area: WorkspaceStorageArea, val path: String) {
        private suspend fun <T> access(
            block: (
                workspace: WorkspaceEntity,
                source: () -> String,
                remote: WorkspaceRemoteConfigEntity?,
                sandbox: WorkspaceSandboxConfigEntity?,
            ) -> T,
        ): T = runtimeGate.withOperation(
            workspaceId = id,
            kind = WorkspaceOperationKind.FILE_OPERATION,
            handleClass = WorkspaceHandleClass.FILE_OPERATION,
            waitIfSealed = true,
            validate = { dao.getById(id) != null },
        ) {
            withContext(Dispatchers.IO) {
                val workspace = dao.getById(id) ?: throw EditorSourceChanged()
                requireFilesAvailable(workspace)
                if (workspace.remoteEnabled && area == WorkspaceStorageArea.LINUX) {
                    throw UnsupportedOperationException("Remote workspace has no Linux area")
                }
                val remote = if (workspace.isSsh) {
                    remoteConfigDao?.getByWorkspaceId(id) ?: throw EditorSourceChanged()
                } else null
                val sandbox = if (workspace.isSandbox) {
                    sandboxConfigDao?.getByWorkspaceId(id) ?: throw EditorSourceChanged()
                } else null
                val root = when (area) {
                    WorkspaceStorageArea.FILES -> manager.filesDir(workspace.root)
                    WorkspaceStorageArea.LINUX -> checkNotNull(localWorkspaceManager).linuxDir(workspace.root)
                }.canonicalFile
                val location = when (workspace.backendKind) {
                    WorkspaceBackendKind.LOCAL, WorkspaceBackendKind.SSH_DIRECT -> listOf(
                        restoreGeneration(), id, workspace.createdAt, workspace.root, root.path,
                        (workspace.previousMode == "BOOK"), area.name, path,
                        remote?.host, remote?.port, remote?.username, remote?.remotePath, remote?.trustedFingerprint, remote?.updatedAt,
                        if (remote == null) null else "ssh",
                    )
                    WorkspaceBackendKind.SANDBOX -> listOf(
                        restoreGeneration(), id, workspace.createdAt, workspace.root, workspace.backendKind.dbCode, root.path,
                        (workspace.previousMode == "BOOK"), area.name, path,
                        null, null, null, null, null, null,
                        sandbox?.service, sandbox?.apiUrl, sandbox?.domain, sandbox?.appliedDomain, sandbox?.workspaceDir,
                        sandbox?.sandboxId, sandbox?.revision, sandbox?.updatedAt,
                        "sandbox",
                    )
                }.joinToString("\u0000")
                fun source(): String = when (workspace.backendKind) {
                    WorkspaceBackendKind.LOCAL -> {
                        val file = File(root, path).canonicalFile
                        if (!file.toPath().startsWith(root.toPath())) throw EditorSourceChanged()
                        val stamp = fileStamp(file)
                        val digest = sourceDigest(
                            listOf(location, file.path, null, null).joinToString("\u0000").encodeToByteArray(),
                        )
                        "$digest/$stamp"
                    }
                    WorkspaceBackendKind.SSH_DIRECT -> {
                        val file = File(root, path).canonicalFile
                        sourceDigest(
                            listOf(location, file.path, null, null).joinToString("\u0000").encodeToByteArray(),
                        )
                    }
                    WorkspaceBackendKind.SANDBOX -> {
                        val virtualPath = File("/", path).normalize().path
                        sourceDigest(
                            listOf(location, virtualPath, null, null).joinToString("\u0000").encodeToByteArray(),
                        )
                    }
                }
                withLinuxAreaGuard(workspace, area, requireReady = false) { block(workspace, ::source, remote, sandbox) }
            }
        }

        private fun matchesSource(expected: String, current: String) =
            current == expected.substringBefore(':')

        suspend fun reviewEndpoint(expected: String): String? = access { _, source, remote, sandbox ->
            if (!matchesSource(expected, source())) throw EditorSourceChanged()
            when {
                remote != null -> "${remote.username}@${remote.host}:${remote.port} · ${remote.remotePath}"
                sandbox != null -> "Cloud Sandbox · ${sandbox.service} · ${sandbox.normalizedWorkspaceDir()}"
                else -> null
            }
        }

        suspend fun sameTarget(otherArea: WorkspaceStorageArea, otherPath: String): Boolean = access { workspace, _, _, _ ->
            if (workspace.remoteEnabled) {
                area == otherArea && File("/", path).normalize() == File("/", otherPath).normalize()
            } else {
                val local = checkNotNull(localWorkspaceManager)
                Files.isSameFile(
                    local.resolveFile(workspace.root, path, area).toPath(),
                    local.resolveFile(workspace.root, otherPath, otherArea).toPath(),
                )
            }
        }

        suspend fun read(expected: String?, cleanRevision: String? = null): Pair<WorkspaceTextSnapshot, String> = access { workspace, source, _, _ ->
            val before = source()
            val changed = expected != null && !matchesSource(expected, before)
            if (expected != null && changed) {
                if (cleanRevision == null || expected.substringBefore('/') != before.substringBefore('/') ||
                    expected.substringAfter(':', "") != before.substringAfter(':', "")
                ) throw EditorSourceChanged()
            }
            val snapshot = manager.readTextSnapshot(workspace.root, path, area)
            val after = source()
            if (!matchesSource(before, after) && (expected != null || !workspace.remoteEnabled)) throw EditorSourceChanged()
            if (changed && snapshot.revision == cleanRevision) throw EditorSourceChanged()
            snapshot to after
        }

        suspend fun poll(revision: String, expected: String?): WorkspaceTextSnapshot? = access { workspace, source, _, _ ->
            if (expected == null || !matchesSource(expected, source())) throw EditorSourceChanged()
            manager.checkFileChanged(workspace.root, path, revision, area)
        }

        suspend fun write(
            text: String, revision: String, expected: String?, reply: ReplyEdit?,
        ): Pair<String, String> {
            return access { workspace, source, _, _ ->
                if (expected == null || !matchesSource(expected, source())) throw EditorSourceChanged()
                var committed: String = expected
                var replacing = false
                val guard = WorkspaceTextWriteGuard(
                    validate = {
                        if (reply?.valid?.invoke() == false) throw WorkspaceFileRevisionConflictException()
                        if (!matchesSource(expected, source())) throw EditorSourceChanged()
                    },
                    beforeWrite = { _, _, _ ->
                        replacing = true
                    },
                    written = { committed = source() },
                )
                val result = try {
                    writeEditorText(workspace, area, path, text, revision, guard).revision
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (!workspace.remoteEnabled || !replacing || failure is WorkspaceFileRevisionConflictException ||
                        failure is me.rerere.workspace.WorkspaceLockedException || failure is EditorSourceChanged
                    ) throw failure
                    // A disconnected upload may already be installed. Read the PC, never the cached mirror.
                    val disk = runCatching {
                        manager.readTextSnapshot(workspace.root, path, area)
                    }.getOrElse { throw UnconfirmedEditorWrite() }
                    if (disk.revision == revision) throw failure
                    if (disk.content != text) throw WorkspaceFileRevisionConflictException()
                    committed = source()
                    disk.revision
                }
                result to committed
            }
        }
    }

    private fun writeEditorText(
        workspace: WorkspaceEntity,
        area: WorkspaceStorageArea,
        path: String,
        text: String,
        revision: String,
        guard: WorkspaceTextWriteGuard? = null,
    ): me.rerere.workspace.WorkspaceTextWriteResult = when (area) {
        WorkspaceStorageArea.FILES -> manager.writeTextWithRevision(workspace.root, path, text, revision, guard)
        WorkspaceStorageArea.LINUX -> {
            if (workspace.remoteEnabled) throw UnsupportedOperationException("Remote workspace has no Linux area")
            checkNotNull(localWorkspaceManager).writeTextWithRevision(workspace.root, path, text, revision, guard, area)
        }
    }

    suspend fun writeTextWithRevision(
        id: String,
        path: String,
        text: String,
        expectedRevision: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
        expectedRuntime: String? = null,
    ): me.rerere.workspace.WorkspaceTextWriteResult = runtimeGate.withOperation(
        workspaceId = id,
        kind = WorkspaceOperationKind.FILE_OPERATION,
        handleClass = WorkspaceHandleClass.FILE_OPERATION,
        waitIfSealed = true,
        validate = { dao.getById(id) != null },
    ) {
        withContext(Dispatchers.IO) {
            val workspace = requireWorkspace(id)
            withLinuxAreaGuard(workspace, area, requireReady = true) {
                if (area == WorkspaceStorageArea.LINUX && expectedRuntime != null && runtimeKeyOf(workspace) != expectedRuntime) {
                    throw WorkspaceFileRevisionConflictException()
                }
                writeEditorText(workspace, area, path, text, expectedRevision)
            }
        }
    }

    internal suspend fun listNoteDestinations(id: String, directory: String): List<WorkspaceFileEntry> =
        withContext(Dispatchers.IO) {
            val workspace = requireWorkspace(id)
            val root = manager.filesDir(workspace.root).canonicalFile
            if (directory.isNotEmpty()) requireNoteDestination(root, directory)
            manager.listFiles(workspace.root, directory, WorkspaceStorageArea.FILES).filter { entry ->
                !Files.isSymbolicLink(File(root, entry.path).toPath())
            }
        }

    /** A note can only target a regular FILES path. */
    suspend fun appendNoteToFile(id: String, path: String, content: String, create: Boolean): WorkspaceFileEntry =
        runtimeGate.withOperation(
            workspaceId = id,
            kind = WorkspaceOperationKind.FILE_OPERATION,
            handleClass = WorkspaceHandleClass.FILE_OPERATION,
            waitIfSealed = true,
            validate = { dao.getById(id) != null },
        ) {
            withContext(Dispatchers.IO) {
                val workspace = requireWorkspace(id)
                val root = manager.filesDir(workspace.root).canonicalFile
                requireNoteDestination(root, path)

                fun write(): WorkspaceFileEntry {
                    if (create) return manager.createFile(workspace.root, path, content)
                    val snapshot = manager.readTextSnapshot(workspace.root, path, WorkspaceStorageArea.FILES)
                    val separator = if (snapshot.content.isEmpty() || snapshot.content.endsWith('\n')) "" else "\n"
                    return manager.writeTextWithRevision(
                        workspace.root, path, snapshot.content + separator + content, snapshot.revision,
                    ).entry
                }

                write()
            }
        }

    private fun requireNoteDestination(root: File, path: String) {
        val target = File(root, path)
        if (path != path.trim() || '\\' in path || '\u0000' in path ||
            path.split('/').any { it.isEmpty() || it == "." || it == ".." } ||
            target.canonicalFile != target
        ) {
            throw WorkspaceFileOperationException(WorkspaceFileOperationException.INVALID_PATH, "Invalid note destination")
        }
    }

    /** Manual FILES creation: user resource access, never a model tool invocation. */
    suspend fun createFile(
        id: String,
        path: String,
        text: String = "",
        charset: java.nio.charset.Charset = Charsets.UTF_8,
    ): WorkspaceFileEntry = runtimeGate.withOperation(
        workspaceId = id,
        kind = WorkspaceOperationKind.FILE_OPERATION,
        handleClass = WorkspaceHandleClass.FILE_OPERATION,
        waitIfSealed = true,
        validate = { dao.getById(id) != null },
    ) {
        withContext(Dispatchers.IO) {
            val workspace = requireWorkspace(id)
            // Do not manufacture a missing parent or depend on shell/tool enablement.
            require(charset == Charsets.UTF_8) { "Only UTF-8 text files can be created" }
            manager.createFile(workspace.root, path, text)
        }
    }

    /** Exclusive empty directory creation. Unlike legacy mkdir, never creates a parent chain. */
    suspend fun createDirectory(id: String, path: String): WorkspaceFileEntry =
        createDirectory(id = id, area = WorkspaceStorageArea.FILES, path = path)

    /** Exclusive empty directory creation in [area] (FILES or LINUX); never creates a parent chain. */
    suspend fun createDirectory(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
    ): WorkspaceFileEntry = runtimeGate.withOperation(
        workspaceId = id,
        kind = WorkspaceOperationKind.FILE_OPERATION,
        handleClass = WorkspaceHandleClass.FILE_OPERATION,
        waitIfSealed = true,
        validate = { dao.getById(id) != null },
    ) {
        withContext(Dispatchers.IO) {
            val workspace = requireWorkspace(id)
            requireFilesAvailable(workspace)
            withLinuxAreaGuard(workspace, area, requireReady = true) {
                if (area == WorkspaceStorageArea.FILES) manager.ensureWorkspace(workspace.root)
                manager.createDirectory(workspace.root, path, area)
            }
        }
    }

    suspend fun mkdir(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
    ): WorkspaceFileEntry = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        requireFilesAvailable(workspace)
        withLinuxAreaGuard(workspace, area, requireReady = true) {
            if (area == WorkspaceStorageArea.FILES) manager.ensureWorkspace(workspace.root)
            manager.mkdir(workspace.root, path, area)
        }
    }

    suspend fun importFile(
        id: String,
        area: WorkspaceStorageArea,
        destinationPath: String,
        fileName: String,
        inputStream: InputStream,
    ): WorkspaceFileEntry = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        requireFilesAvailable(workspace)
        withLinuxAreaGuard(workspace, area, requireReady = true) {
            if (area == WorkspaceStorageArea.FILES) manager.ensureWorkspace(workspace.root)
            manager.importFile(workspace.root, destinationPath, area, fileName, inputStream)
        }
    }

    /**
     * 整文件夹导入: [treeRoot] 由 UI 侧用 DocumentsContract 适配 OpenDocumentTree
     * 返回的 uri (WorkspaceFolderImporter), 本层只管调度到 IO 线程并交给 manager.
     * 保留根文件夹与全部层级/空目录, 同名根目录整体重命名, 失败时清掉半成品.
     */
    suspend fun importFolder(
        id: String,
        area: WorkspaceStorageArea,
        destinationPath: String,
        treeRoot: WorkspaceImportNode,
    ): WorkspaceImportResult = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        requireFilesAvailable(workspace)
        withLinuxAreaGuard(workspace, area, requireReady = true) {
            if (area == WorkspaceStorageArea.FILES) manager.ensureWorkspace(workspace.root)
            manager.importFolder(workspace.root, destinationPath, area, treeRoot)
        }
    }

    /**
     * 把选中的若干文件/目录打包成 ZIP 流式写入 [outputStream] (由 workspace 层关闭).
     * 空选择/根目录/越界路径/符号链接都会在 manager 层被拒绝.
     */
    suspend fun exportArchive(
        id: String,
        area: WorkspaceStorageArea,
        paths: List<String>,
        outputStream: OutputStream,
    ): WorkspaceArchiveResult = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        requireFilesAvailable(workspace)
        withLinuxAreaGuard(workspace, area, requireReady = false) {
            manager.exportArchive(workspace.root, paths, area, outputStream)
        }
    }

    /** 解压 FILES 区里的压缩包 (App 与 Web 共用), 细节见 [me.rerere.workspace.WorkspaceArchiveExtractor]. */
    suspend fun extractArchive(
        id: String,
        path: String,
        password: CharArray? = null,
        nameEncoding: String? = null,
        onProgress: (me.rerere.workspace.WorkspaceExtractProgress) -> Unit = {},
    ): me.rerere.workspace.WorkspaceExtractResult = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        requireFilesAvailable(workspace)
        manager.ensureWorkspace(workspace.root)
        manager.extractArchive(workspace.root, path, WorkspaceStorageArea.FILES, password, nameEncoding, onProgress)
    }

    suspend fun fileSize(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
    ): Long = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        requireFilesAvailable(workspace)
        withLinuxAreaGuard(workspace, area, requireReady = false) {
            manager.fileSize(workspace.root, path, area)
        }
    }

    /** Returns the local host file for thumbnail/preview when stored directly on this device; null for remote workspaces. */
    suspend fun resolveLocalFile(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
    ): File? = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: return@withContext null
        if (workspace.remoteEnabled || !workspace.filesReady) return@withContext null
        withLinuxAreaGuard(workspace, area, requireReady = false) {
            manager.resolveLocalFile(workspace.root, path, area)
        }
    }

    suspend fun exportFile(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
        outputStream: OutputStream,
    ) = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        requireFilesAvailable(workspace)
        withLinuxAreaGuard(workspace, area, requireReady = false) {
            manager.exportFile(workspace.root, path, area, outputStream)
        }
    }

    /** Zero-wakeup variant of [exportFile] for read-only previews (never wakes PAUSED cloud sandboxes). */
    suspend fun exportFileWithoutWake(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
        outputStream: OutputStream,
    ) = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        requireFilesAvailable(workspace)
        withLinuxAreaGuard(workspace, area, requireReady = false) {
            if (workspace.isSandbox) {
                val sb = requireNotNull(sandboxBackend) { "Cloud sandbox backend is unavailable" }
                sb.exportFileWithoutWake(workspace.root, path, area, outputStream)
            } else {
                manager.exportFile(workspace.root, path, area, outputStream)
            }
        }
    }

    /** Automatic AGENTS IO, not a model tool invocation. Structural changes revoke this read.
     * Uses the existing canonical resolver (not race-proof/no-symlink traversal).
     * Never lazily creates or wakes a PAUSED cloud sandbox.
     */
    internal suspend fun readAgentsInstructions(id: String, path: String, filesScope: String? = null): String =
        runtimeGate.withOperation(
            workspaceId = id,
            kind = WorkspaceOperationKind.FILE_OPERATION,
            handleClass = WorkspaceHandleClass.FILE_OPERATION,
            validate = { dao.getById(id)?.filesReady == true },
        ) {
            withContext(Dispatchers.IO) {
                val workspace = requireWorkspace(id)
                require(workspace.filesReady) { "Workspace is not ready" }
                val mounts = agentMounts(workspace, filesScope)
                if (workspace.isSandbox) {
                    val sb = sandboxBackend ?: throw java.io.FileNotFoundException("Sandbox backend unavailable")
                    if (!sb.workspaceExists(workspace.root)) {
                        throw java.io.FileNotFoundException("Sandbox not created yet")
                    }
                    val stat = sb.rootfsStatWithoutWake(workspace.root, path, mounts)
                    if (!stat.exists || !stat.isFile) {
                        throw java.io.FileNotFoundException("File not found: $path")
                    }
                    readBoundedAgentsText(stat.sizeBytes) { output ->
                        sb.readRootfsFileBoundedWithoutWake(workspace.root, path, maxOf(stat.sizeBytes, 1L), mounts) { input ->
                            input.copyTo(output)
                        }
                    }
                } else {
                    readBoundedAgentsText(
                        manager.rootfsFileSize(workspace.root, path, mounts),
                    ) { output -> manager.exportRootfsFile(workspace.root, path, output, mounts) }
                }
            }
        }

    /** 按 Rootfs 内绝对路径读取文件大小, 支持 /workspace、bind mount 与 Rootfs 内部路径 */
    suspend fun rootfsFileSize(
        id: String,
        path: String,
        filesScope: String? = null,
        backgroundLogOwnerDir: File? = null,
    ): Long = withContext(Dispatchers.IO) {
        val workspace = requireWorkspace(id)
        val bgMounts = verifiedReadOnlyBackgroundLogMounts(workspace, path, backgroundLogOwnerDir)
        if (bgMounts != null) {
            checkNotNull(localWorkspaceManager).rootfsFileSize(
                workspace.root, path, bgMounts, filesScope, workspace.shellReady,
            )
        } else {
            manager.rootfsFileSize(workspace.root, path, agentMounts(workspace, filesScope))
        }
    }

    /** 按 Rootfs 内绝对路径导出文件内容, 支持 /workspace、bind mount 与 Rootfs 内部路径 */
    suspend fun exportRootfsFile(
        id: String,
        path: String,
        outputStream: OutputStream,
        filesScope: String? = null,
        backgroundLogOwnerDir: File? = null,
    ) = withContext(Dispatchers.IO) {
        val workspace = requireWorkspace(id)
        val bgMounts = verifiedReadOnlyBackgroundLogMounts(workspace, path, backgroundLogOwnerDir)
        if (bgMounts != null) {
            checkNotNull(localWorkspaceManager).exportRootfsFile(
                workspace.root, path, outputStream, bgMounts, filesScope, workspace.shellReady,
            )
        } else {
            manager.exportRootfsFile(workspace.root, path, outputStream, agentMounts(workspace, filesScope))
        }
    }

    /** Zero-wakeup variant of [exportRootfsFile] for chat image & raw previews (never wakes PAUSED cloud sandboxes). */
    suspend fun exportRootfsFileWithoutWake(
        id: String,
        path: String,
        outputStream: OutputStream,
        filesScope: String? = null,
        backgroundLogOwnerDir: File? = null,
    ) = withContext(Dispatchers.IO) {
        val workspace = requireWorkspace(id)
        val bgMounts = verifiedReadOnlyBackgroundLogMounts(workspace, path, backgroundLogOwnerDir)
        if (bgMounts != null) {
            checkNotNull(localWorkspaceManager).exportRootfsFile(
                workspace.root, path, outputStream, bgMounts, filesScope, workspace.shellReady,
            )
        } else if (workspace.isSandbox) {
            val sb = requireNotNull(sandboxBackend) { "Cloud sandbox backend is unavailable" }
            sb.exportRootfsFileWithoutWake(workspace.root, path, outputStream, agentMounts(workspace, filesScope))
        } else {
            manager.exportRootfsFile(workspace.root, path, outputStream, agentMounts(workspace, filesScope))
        }
    }

    internal suspend fun readRootfsBytesBounded(
        id: String,
        path: String,
        maxBytes: Long,
        filesScope: String?,
        backgroundLogOwnerDir: File? = null,
    ): ByteArray = readRootfsBounded(id, path, maxBytes, filesScope, backgroundLogOwnerDir) { it.readBytes() }

    internal suspend fun readRootfsTextWindow(
        id: String,
        path: String,
        maxBytes: Long,
        offset: Int,
        maxWindowChars: Int,
        filesScope: String?,
        digest: java.security.MessageDigest? = null,
        observe: ((CharArray, Int) -> Unit)? = null,
        backgroundLogOwnerDir: File? = null,
    ): WorkspaceTextWindow = readRootfsBounded(id, path, maxBytes, filesScope, backgroundLogOwnerDir) { input ->
        val source = if (digest == null) input else java.security.DigestInputStream(input, digest)
        val reader = source.bufferedReader(Charsets.UTF_8)
        // Keep one character on either side to align both ends of the page to code points.
        val startOffset = (offset - 1).coerceAtLeast(0)
        val windowLimit = maxWindowChars + 2
        val window = StringBuilder()
        val buffer = CharArray(4096)
        var totalChars = 0
        while (true) {
            val count = reader.read(buffer)
            if (count < 0) break
            observe?.invoke(buffer, count)
            if (window.length < windowLimit) {
                val first = (startOffset - totalChars).coerceIn(0, count)
                window.append(buffer, first, minOf(count - first, windowLimit - window.length))
            }
            totalChars += count
        }
        WorkspaceTextWindow(startOffset.coerceAtMost(totalChars), window.toString(), totalChars)
    }

    internal suspend fun <T> readRootfsBounded(
        id: String,
        path: String,
        maxBytes: Long,
        filesScope: String?,
        backgroundLogOwnerDir: File? = null,
        read: (InputStream) -> T,
    ): T = withContext(Dispatchers.IO) {
        val workspace = requireWorkspace(id)
        val bgMounts = verifiedReadOnlyBackgroundLogMounts(workspace, path, backgroundLogOwnerDir)
        if (bgMounts != null) {
            checkNotNull(localWorkspaceManager).openRootfsFileBounded(
                workspace.root, path, maxBytes, bgMounts, filesScope, workspace.shellReady,
            ).use(read)
        } else {
            manager.readRootfsFileBounded(workspace.root, path, maxBytes, agentMounts(workspace, filesScope), read)
        }
    }

    internal suspend fun rootfsFileSha256OrNull(
        id: String,
        path: String,
        filesScope: String?,
        backgroundLogOwnerDir: File? = null,
    ): String? = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: return@withContext null
        val bgMounts = runCatching {
            verifiedReadOnlyBackgroundLogMounts(workspace, path, backgroundLogOwnerDir)
        }.getOrNull()
        if (bgMounts != null) {
            return@withContext null
        }
        val mounts = try {
            agentMounts(workspace, filesScope)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@withContext null
        }
        manager.rootfsFileSha256OrNull(workspace.root, path, mounts)
    }

    data class RootfsPreviewResult(
        val resolvedPath: String,
        val sizeBytes: Long,
        /** Null when [tooLarge] is true. */
        val bytes: ByteArray?,
        val tooLarge: Boolean = false,
    )

    suspend fun readRootfsPreview(
        id: String,
        path: String,
        maxBytes: Long,
        filesScope: String? = null,
        fallbackPath: String? = null,
    ): RootfsPreviewResult = runtimeGate.withOperation(
        workspaceId = id,
        kind = WorkspaceOperationKind.FILE_OPERATION,
        handleClass = WorkspaceHandleClass.FILE_OPERATION,
        waitIfSealed = true,
        validate = { dao.getById(id) != null },
    ) {
        withContext(Dispatchers.IO) {
            val workspace = requireWorkspace(id)
            requireFilesAvailable(workspace)
            val mounts = agentMounts(workspace, filesScope)
            val lease = if (!workspace.remoteEnabled) runtimeCoordinator?.acquireLease(runtimeKeyOf(workspace)) else null
            try {
                fun statCandidate(candidate: String) = runCatching {
                    if (workspace.isSandbox && sandboxBackend != null) {
                        sandboxBackend.rootfsStatWithoutWake(workspace.root, candidate, mounts)
                    } else {
                        manager.rootfsStat(workspace.root, candidate, mounts)
                    }
                }
                val primaryStat = statCandidate(path)
                val (targetPath, info) = if (
                    fallbackPath != null && fallbackPath != path &&
                    (primaryStat.isFailure || primaryStat.getOrNull()?.let { !it.exists || !it.isFile } == true)
                ) {
                    val altStat = statCandidate(fallbackPath)
                    if (altStat.getOrNull()?.let { it.exists && it.isFile } == true) {
                        fallbackPath to altStat.getOrThrow()
                    } else {
                        path to primaryStat.getOrThrow()
                    }
                } else {
                    path to primaryStat.getOrThrow()
                }
                if (!info.exists || !info.isFile) {
                    throw java.io.FileNotFoundException("File not found: $targetPath")
                }
                if (info.sizeBytes > maxBytes) {
                    return@withContext RootfsPreviewResult(
                        resolvedPath = targetPath,
                        sizeBytes = info.sizeBytes,
                        bytes = null,
                        tooLarge = true,
                    )
                }
                val bytes = try {
                    if (workspace.isSandbox && sandboxBackend != null) {
                        sandboxBackend.readRootfsFileBoundedWithoutWake(workspace.root, targetPath, maxBytes, mounts) { it.readBytes() }
                    } else {
                        manager.readRootfsFileBounded(workspace.root, targetPath, maxBytes, mounts) { it.readBytes() }
                    }
                } catch (_: me.rerere.workspace.WorkspaceFileReadLimitExceededException) {
                    return@withContext RootfsPreviewResult(
                        resolvedPath = targetPath,
                        sizeBytes = maxOf(info.sizeBytes, maxBytes + 1),
                        bytes = null,
                        tooLarge = true,
                    )
                }
                RootfsPreviewResult(
                    resolvedPath = targetPath,
                    sizeBytes = bytes.size.toLong(),
                    bytes = bytes,
                    tooLarge = false,
                )
            } finally {
                lease?.close()
            }
        }
    }

    suspend fun statRootfs(
        id: String,
        path: String,
        filesScope: String? = null,
        backgroundLogOwnerDir: File? = null,
    ): WorkspacePathInfo = withContext(Dispatchers.IO) {
        val workspace = requireWorkspace(id)
        val bgMounts = verifiedReadOnlyBackgroundLogMounts(workspace, path, backgroundLogOwnerDir)
        if (bgMounts != null) {
            checkNotNull(localWorkspaceManager).rootfsStat(
                workspace.root, path, bgMounts, filesScope, workspace.shellReady,
            )
        } else {
            manager.rootfsStat(workspace.root, path, agentMounts(workspace, filesScope))
        }
    }

    /** Zero-wakeup variant of [statRootfs] for approval & chat image previews (never wakes PAUSED cloud sandboxes). */
    suspend fun statRootfsWithoutWake(
        id: String,
        path: String,
        filesScope: String? = null,
        backgroundLogOwnerDir: File? = null,
    ): WorkspacePathInfo = withContext(Dispatchers.IO) {
        val workspace = requireWorkspace(id)
        val bgMounts = verifiedReadOnlyBackgroundLogMounts(workspace, path, backgroundLogOwnerDir)
        if (bgMounts != null) {
            checkNotNull(localWorkspaceManager).rootfsStat(
                workspace.root, path, bgMounts, filesScope, workspace.shellReady,
            )
        } else if (workspace.isSandbox && sandboxBackend != null) {
            sandboxBackend.rootfsStatWithoutWake(workspace.root, path, agentMounts(workspace, filesScope))
        } else {
            manager.rootfsStat(workspace.root, path, agentMounts(workspace, filesScope))
        }
    }

    /** Zero-wakeup variant of [readRootfsBytesBounded] for approval previews. */
    internal suspend fun readRootfsBytesBoundedWithoutWake(
        id: String,
        path: String,
        maxBytes: Long,
        filesScope: String?,
    ): ByteArray = readRootfsBoundedWithoutWake(id, path, maxBytes, filesScope) { it.readBytes() }

    /** Zero-wakeup variant of [readRootfsBounded] for approval previews. */
    internal suspend fun <T> readRootfsBoundedWithoutWake(
        id: String,
        path: String,
        maxBytes: Long,
        filesScope: String?,
        read: (InputStream) -> T,
    ): T = withContext(Dispatchers.IO) {
        val workspace = requireWorkspace(id)
        val mounts = agentMounts(workspace, filesScope)
        if (workspace.isSandbox && sandboxBackend != null) {
            sandboxBackend.readRootfsFileBoundedWithoutWake(workspace.root, path, maxBytes, mounts, read)
        } else {
            manager.readRootfsFileBounded(workspace.root, path, maxBytes, mounts, read)
        }
    }

    /** Unlike preview links, an approval can refer to a directory or a file that has yet to be created. */
    internal suspend fun approvalFile(workspace: WorkspaceEntity, path: String, scope: String?): File? =
        manager.resolveRootfsFile(workspace.root, path, agentMounts(workspace, scope))

    /** Already inside the workspace tool's admission. Check the grant again before the atomic replace. */
    internal suspend fun writeApprovedText(
        workspace: WorkspaceEntity, relative: String, text: String, revision: String, current: () -> Boolean,
    ): WorkspaceFileEntry = withContext(Dispatchers.IO) {
        val owner = currentCoroutineContext().job
        val guard = WorkspaceTextWriteGuard(
            validate = { if (!owner.isActive || !current()) throw WorkspaceFileRevisionConflictException() },
            beforeWrite = { _, _, _ -> },
            written = {},
        )
        manager.writeTextWithRevision(workspace.root, relative, text, revision, guard).entry
    }

    /**
     * Host file behind a guest [path], seen exactly as the model sees the workspace (same mounts and
     * [filesScope]). Null when the path is refused, missing or not a regular file.
     */
    suspend fun resolveRootfsFile(
        id: String,
        path: String,
        filesScope: String? = null,
        backgroundLogOwnerDir: File? = null,
    ): File? = withContext(Dispatchers.IO) {
        if (id == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID) {
            return@withContext runtimeManagerProvider?.invoke()?.resolveSharedTempFile(path)?.takeIf { it.isFile }
        }
        val workspace = dao.getById(id) ?: return@withContext null
        val bgMounts = runCatching {
            verifiedReadOnlyBackgroundLogMounts(workspace, path, backgroundLogOwnerDir)
        }.getOrNull()
        if (bgMounts != null) {
            return@withContext runCatching {
                checkNotNull(localWorkspaceManager).resolveRootfsFile(
                    workspace.root, path, bgMounts, filesScope, workspace.shellReady,
                )
            }.getOrNull()?.takeIf { it.isFile }
        }
        val mounts = try {
            agentMounts(workspace, filesScope)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withContext null
        }
        runCatching { manager.resolveRootfsFile(workspace.root, path, mounts) }
            .getOrNull()
            ?.takeIf { it.isFile }
    }

    /**
     * Where a guest [path] lands inside the workspace's FILES directory, resolved the way the model's
     * writes resolve it (links followed): a `/`-separated relative path, `""` for the directory itself,
     * or null when it lands elsewhere or is refused.
     */
    suspend fun filesRelativePath(id: String, path: String, filesScope: String? = null): String? = withContext(Dispatchers.IO) {
        val workspace = requireWorkspace(id)
        if (workspace.isSsh) {
            val remote = remoteConfigDao?.getByWorkspaceId(id) ?: return@withContext null
            return@withContext runCatching {
                me.rerere.workspace.ssh.SshRemotePaths.resolveRemoteRelativeFromGuestPath(
                    remoteBase = remote.remotePath,
                    guestPath = path,
                    filesScope = filesScope,
                )
            }.getOrNull()
        }
        if (workspace.isSandbox) {
            val sandbox = sandboxConfigDao?.getByWorkspaceId(id) ?: return@withContext null
            return@withContext runCatching {
                me.rerere.workspace.ssh.SshRemotePaths.resolveRemoteRelativeFromGuestPath(
                    remoteBase = sandbox.normalizedWorkspaceDir(),
                    guestPath = path,
                    filesScope = filesScope,
                )
            }.getOrNull()
        }
        val mounts = agentMounts(workspace, filesScope)
        val target = runCatching { manager.resolveRootfsFile(workspace.root, path, mounts) }.getOrNull()?.toPath()
            ?: return@withContext null
        val files = manager.filesDir(workspace.root).canonicalFile.toPath()
        if (target.startsWith(files)) files.relativize(target).joinToString("/") else null
    }

    suspend fun listRootfs(
        id: String,
        path: String,
        filesScope: String? = null,
        backgroundLogOwnerDir: File? = null,
    ): List<WorkspaceFileEntry> = withContext(Dispatchers.IO) {
        val workspace = requireWorkspace(id)
        val bgMounts = verifiedReadOnlyBackgroundLogMounts(workspace, path, backgroundLogOwnerDir)
        if (bgMounts != null) {
            checkNotNull(localWorkspaceManager).listRootfs(
                workspace.root, path, bgMounts, filesScope, workspace.shellReady,
            )
        } else {
            manager.listRootfs(workspace.root, path, agentMounts(workspace, filesScope))
        }
    }

    suspend fun writeRootfsText(
        id: String,
        path: String,
        text: String,
        overwrite: Boolean,
        filesScope: String? = null,
        createMissingParents: Boolean = false,
    ): WorkspaceFileEntry = withContext(Dispatchers.IO) {
        if (id == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID) {
            val rt = runtimeManagerProvider?.invoke() ?: error("Shared runtime manager is not configured")
            val written = rt.writeSharedTempText(path, text)
            return@withContext WorkspaceFileEntry(
                name = written.name,
                path = path,
                isDirectory = false,
                sizeBytes = written.length(),
                updatedAt = written.lastModified(),
            )
        }
        val workspace = requireWorkspace(id)
        manager.writeRootfsText(
            root = workspace.root,
            path = path,
            text = text,
            overwrite = overwrite,
            mounts = agentMounts(workspace, filesScope),
            createMissingParents = createMissingParents,
        ).also { entry ->
            currentCoroutineContext()[WorkRun]?.files?.written(id, path, text, filesScope, entry)
        }
    }

    /** Deletes a single file via guest-path resolution (honoring per-workspace `/tmp` isolation). */
    suspend fun deleteRootfsFile(
        id: String,
        path: String,
        filesScope: String? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        if (id == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID) {
            return@withContext runtimeManagerProvider?.invoke()?.deleteSharedTempFile(path) == true
        }
        val workspace = dao.getById(id) ?: return@withContext false
        manager.deleteRootfsFile(workspace.root, path, agentMounts(workspace, filesScope))
    }

    suspend fun deleteFile(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
        recursive: Boolean,
    ): Boolean {
        val deleted = withContext(Dispatchers.IO) {
            val workspace = dao.getById(id) ?: return@withContext false
            requireFilesAvailable(workspace)
            withLinuxAreaGuard(workspace, area, requireReady = true) {
                manager.deleteFile(workspace.root, path, recursive, area)
            }
        }
        return deleted
    }

    /** 多选批量删除; [paths] 为发起时的快照, 语义见 WorkspaceManager.deleteFiles */
    suspend fun deleteFiles(
        id: String,
        area: WorkspaceStorageArea,
        paths: List<String>,
    ): WorkspaceDeleteResult = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        requireFilesAvailable(workspace)
        withLinuxAreaGuard(workspace, area, requireReady = true) {
            manager.deleteFiles(workspace.root, paths, area)
        }
    }

    suspend fun moveFile(
        id: String,
        source: String,
        target: String,
        overwrite: Boolean,
    ): WorkspaceFileEntry = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        requireFilesAvailable(workspace)
        manager.ensureWorkspace(workspace.root)
        manager.moveFile(workspace.root, source, target, overwrite)
    }

    /**
     * 「移动到 / 复制到」：把 [sourceId] FILES 区的 [paths] 放进 [targetId]（可与源相同）FILES 区的 [targetDir]，
     * 保留原名、重名自动改名，逐项结果见 [me.rerere.workspace.WorkspaceFileTransfer]。
     */
    suspend fun transferFiles(
        sourceId: String,
        paths: List<String>,
        targetId: String,
        targetDir: String,
        mode: WorkspaceTransferMode,
        onProgress: (WorkspaceTransferProgress) -> Unit = {},
    ): WorkspaceTransferResult = withContext(Dispatchers.IO) {
        val source = dao.getById(sourceId) ?: throw WorkspaceTransferWorkspaceNotFoundException(sourceId)
        val target = if (targetId == sourceId) source else dao.getById(targetId)
            ?: throw WorkspaceTransferWorkspaceNotFoundException(targetId)
        requireFilesAvailable(source)
        requireFilesAvailable(target)
        manager.ensureWorkspace(source.root)
        manager.ensureWorkspace(target.root)
        manager.transferFiles(source.root, paths, target.root, targetDir, mode, onProgress)
    }

    /** Built-in file manager import: copies [paths] of the host folder [sourceRoot] into [area]/[targetDir]. */
    suspend fun importHostFiles(
        id: String,
        area: WorkspaceStorageArea,
        sourceRoot: File,
        paths: List<String>,
        targetDir: String,
        onProgress: (WorkspaceTransferProgress) -> Unit = {},
    ): WorkspaceTransferResult = withContext(Dispatchers.IO) {
        val workspace = requireWorkspace(id)
        requireFilesAvailable(workspace)
        withLinuxAreaGuard(workspace, area, requireReady = true) {
            manager.importFromHost(sourceRoot, paths, workspace.root, area, targetDir, onProgress)
        }
    }

    /** Built-in file manager import of a whole folder (a workspace folder of the library) as [name]. */
    suspend fun importHostFolder(
        id: String,
        area: WorkspaceStorageArea,
        sourceDir: File,
        name: String,
        targetDir: String,
        onProgress: (WorkspaceTransferProgress) -> Unit = {},
    ): WorkspaceTransferItemResult = withContext(Dispatchers.IO) {
        val workspace = requireWorkspace(id)
        requireFilesAvailable(workspace)
        withLinuxAreaGuard(workspace, area, requireReady = true) {
            manager.importFolderFromHost(sourceDir, name, workspace.root, area, targetDir, onProgress)
        }
    }

    suspend fun executeCommand(
        id: String,
        command: String,
        cwd: String = "",
        timeoutMillis: Long = WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS,
        stdin: ByteArray? = null,
        filesScope: String? = null,
        backgroundLogOwnerDir: File? = null,
    ): WorkspaceCommandResult {
        if (id == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID) {
            val rt = runtimeManagerProvider?.invoke() ?: error("Shared runtime manager is not configured")
            return runInterruptible(Dispatchers.IO) {
                rt.executeSharedCommand(command = command, cwd = cwd, timeoutMillis = timeoutMillis, stdin = stdin, usePureChatWorkspace = true)
            }
        }
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        val mounts = agentMounts(workspace, filesScope)
        val lease = if (!workspace.remoteEnabled) {
            runtimeCoordinator?.acquireLease(runtimeKeyOf(workspace))
        } else null
        // runInterruptible 让协程取消转化为线程中断，从而打断阻塞的 Process.waitFor 并杀掉进程
        return try {
            runInterruptible(Dispatchers.IO) {
                manager.ensureWorkspace(workspace.root)
                val localMgr = localWorkspaceManager
                if (backgroundLogOwnerDir != null && !workspace.remoteEnabled && localMgr != null) {
                    val bgMount = localMgr.prepareBackgroundLogBindMount(workspace.root, backgroundLogOwnerDir)
                    localMgr.executeCommand(
                        root = workspace.root,
                        command = command,
                        cwd = cwd,
                        timeoutMillis = timeoutMillis,
                        stdin = stdin,
                        exposedTargets = mounts.exposedTargets,
                        shellCompatibilityMode = workspace.shellCompatibilityMode,
                        deviceMounts = resolveLocalDeviceMounts(mounts),
                        filesScope = mounts.filesScope,
                        extraBinds = listOf(bgMount),
                    )
                } else {
                    manager.executeCommand(
                        root = workspace.root,
                        command = command,
                        cwd = cwd,
                        timeoutMillis = timeoutMillis,
                        stdin = stdin,
                        mounts = mounts,
                        shellCompatibilityMode = workspace.shellCompatibilityMode,
                    )
                }
            }
        } finally {
            lease?.close()
        }
    }

    /**
     * Starts a local-only PRoot background command through [localWorkspaceManager], verifying inside the
     * repository that the target workspace is local, NORMAL mode, and shell-ready. Caller owns the
     * returned [StartedLocalBackgroundCommand.runtimeLease] and must release it only after confirmed exit.
     */
    internal suspend fun startBackgroundCommand(
        id: String,
        command: String,
        taskId: String,
        ownerLogDir: File,
        cwd: String = "",
        filesScope: String? = null,
        maxLogBytes: Long = me.rerere.workspace.WorkspaceBackgroundLog.DEFAULT_MAX_LOG_BYTES,
    ): StartedLocalBackgroundCommand {
        require(id != me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID) {
            "Background shell commands require a bound local workspace"
        }
        val workspace = dao.getById(id) ?: throw NoSuchElementException("Workspace not found: $id")
        require(!workspace.remoteEnabled) {
            "Background shell commands are only supported on local workspaces"
        }
        require(workspace.mode == WorkspaceMode.NORMAL) {
            "Background shell commands are only supported in normal workspace mode"
        }
        require(workspace.shellReady) {
            "Linux environment is not ready for workspace $id"
        }
        val localMgr = requireNotNull(localWorkspaceManager) {
            "Local workspace manager is unavailable"
        }
        val mounts = agentMounts(workspace, filesScope)
        val runtimeKey = runtimeKeyOf(workspace)
        val lease = runtimeCoordinator?.acquireLease(runtimeKey)
        return try {
            val started = runInterruptible(Dispatchers.IO) {
                localMgr.ensureWorkspace(workspace.root)
                localMgr.startBackgroundCommand(
                    root = workspace.root,
                    command = command,
                    taskId = taskId,
                    ownerLogDir = ownerLogDir,
                    cwd = cwd,
                    exposedTargets = mounts.exposedTargets,
                    shellCompatibilityMode = workspace.shellCompatibilityMode,
                    deviceMounts = resolveLocalDeviceMounts(mounts),
                    filesScope = mounts.filesScope,
                    maxLogBytes = maxLogBytes,
                )
            }
            StartedLocalBackgroundCommand(
                command = started,
                runtimeLease = lease,
                workspaceName = workspace.name,
                workspaceRoot = workspace.root,
                runtimeKey = runtimeKey,
            )
        } catch (t: Throwable) {
            lease?.close()
            throw t
        }
    }

    /** Active local background task count for pre-delete / runtime-switch confirmation UI. */
    fun activeBackgroundTaskCount(workspaceId: String): Int =
        activeBackgroundTaskCountForWorkspace?.invoke(workspaceId) ?: 0

    /** True when any local background task on [workspaceId] failed to confirm termination. */
    fun hasUnconfirmedBackgroundTask(workspaceId: String): Boolean =
        hasUnconfirmedBackgroundTaskForWorkspace?.invoke(workspaceId) == true

    private fun verifiedReadOnlyBackgroundLogMounts(
        workspace: WorkspaceEntity,
        guestPath: String,
        ownerLogDir: File?,
    ): List<WorkspaceBindMount>? {
        if (ownerLogDir == null || workspace.remoteEnabled || localWorkspaceManager == null) return null
        val normalized = guestPath.replace('\\', '/').trim()
        if (!WorkspaceManager.isReadOnlyFileToolPath(normalized)) return null
        val verifiedDir = me.rerere.workspace.WorkspaceBackgroundLog.resolveOwnerLogDir(
            ownerLogDir,
            createIfMissing = false,
        )
        return listOf(
            WorkspaceBindMount(
                source = verifiedDir,
                target = WorkspaceManager.BACKGROUND_LOG_GUEST_DIR,
                required = true,
            )
        )
    }

    private fun resolveLocalDeviceMounts(mounts: WorkspaceMountSelection): List<me.rerere.workspace.WorkspaceDeviceMount> {
        if (mounts.deviceMounts.isEmpty() && mounts.unavailableDeviceAliases.isEmpty()) return emptyList()
        val resolved = mounts.deviceMounts.map { spec ->
            me.rerere.workspace.WorkspaceDeviceMount(spec.id, spec.alias, File(spec.sourcePath))
        }
        val placeholder = unavailableDeviceNoteFile?.takeIf { mounts.unavailableDeviceAliases.isNotEmpty() }?.let { note ->
            if (!note.isFile) {
                runCatching {
                    note.parentFile?.mkdirs()
                    note.writeText("This device directory is currently unavailable. Re-enable permission in Workspace settings.\n")
                }
            }
            note.takeIf { it.isFile }
        }
        val unavailable = if (placeholder != null) {
            mounts.unavailableDeviceAliases.distinct()
                .filter { alias -> resolved.none { it.alias == alias } }
                .map { alias -> me.rerere.workspace.WorkspaceDeviceMount("unavailable:$alias", alias, placeholder) }
        } else emptyList()
        return resolved + unavailable
    }

    /**
     * Runs a local-only rootfs command (e.g. env probe) inside [runtimeGate] so a concurrent remote bind
     * seals/cancels it instead of letting the local script execute against a remote SSH host.
     */
    internal suspend fun executeLocalCommand(
        id: String,
        command: String,
        timeoutMillis: Long = 30_000L,
    ): WorkspaceCommandResult {
        if (id == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID) {
            val rt = runtimeManagerProvider?.invoke() ?: error("Shared runtime manager is not configured")
            return runtimeGate.withOperation(
                workspaceId = me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_RUNTIME_GATE_ID,
                kind = WorkspaceOperationKind.FILE_OPERATION,
                handleClass = WorkspaceHandleClass.FILE_OPERATION,
                waitIfSealed = true,
                validate = { rt.isSharedReady() },
            ) {
                runInterruptible(Dispatchers.IO) {
                    rt.executeSharedCommand(command = command, timeoutMillis = timeoutMillis, usePureChatWorkspace = true)
                }
            }
        }
        return runtimeGate.withOperation(
            workspaceId = id,
            kind = WorkspaceOperationKind.FILE_OPERATION,
            handleClass = WorkspaceHandleClass.FILE_OPERATION,
            waitIfSealed = true,
            validate = {
                val ws = dao.getById(id) ?: throw NoSuchElementException("Workspace not found: $id")
                if (ws.remoteEnabled) {
                    throw IllegalStateException("Local environment check is not supported for remote SSH workspaces")
                }
                true
            },
        ) {
            val workspace = requireWorkspace(id)
            if (workspace.remoteEnabled) {
                throw IllegalStateException("Local environment check is not supported for remote SSH workspaces")
            }
            val mounts = agentMounts(workspace, null)
            val lease = runtimeCoordinator?.acquireLease(runtimeKeyOf(workspace))
            try {
                runInterruptible(Dispatchers.IO) {
                    manager.ensureWorkspace(workspace.root)
                    manager.executeCommand(
                        root = workspace.root,
                        command = command,
                        cwd = "",
                        timeoutMillis = timeoutMillis,
                        stdin = null,
                        mounts = mounts,
                        shellCompatibilityMode = workspace.shellCompatibilityMode,
                    )
                }
            } finally {
                lease?.close()
            }
        }
    }

    suspend fun delete(id: String, skipRemoteSandboxKill: Boolean = false): Boolean {
        val workspace = dao.getById(id) ?: return false
        check(!hasUnconfirmedFreehandCommand(id)) { "Freehand 命令尚未确认退出，请检查运行环境后再删除。" }
        check(!hasUnconfirmedBackgroundTask(id)) { "后台命令尚未确认退出，请检查运行环境后再删除。" }
        stopBackgroundTasksForWorkspace?.invoke(id, "WORKSPACE_DELETED")
        if (workspace.isSandbox) {
            val deleteHook = onSandboxDelete
            if (deleteHook != null) {
                var deleted = false
                // Recoverable seal: remote kill runs BEFORE runtimeGate.closeWorkspace & DB delete.
                // If remote kill fails, the workspace row and credentials stay intact for retry.
                deleteHook.invoke(id, skipRemoteSandboxKill) {
                    kotlinx.coroutines.runBlocking {
                        withContext(NonCancellable) {
                            // Capture secretRef inside lifecycleLock right before deleting the DB row
                            // so a concurrent saveConfig key rotation cannot leave an orphan secret file.
                            val latestSecretRef = sandboxConfigDao?.getByWorkspaceId(id)?.secretRef
                            deleted = finalizeLocalWorkspaceDelete(workspace, latestSecretRef)
                        }
                    }
                }
                return deleted
            }
            val latestSecretRef = sandboxConfigDao?.getByWorkspaceId(id)?.secretRef
            return finalizeLocalWorkspaceDelete(workspace, latestSecretRef)
        }
        return finalizeLocalWorkspaceDelete(workspace, capturedSecretRef = null)
    }

    private suspend fun finalizeLocalWorkspaceDelete(
        workspace: WorkspaceEntity,
        capturedSecretRef: String?,
    ): Boolean {
        val id = workspace.id
        runtimeGate.closeWorkspace(id)
        sessionInvalidation.closeWorkspace(workspace.id, workspace.root)
        val (deletedRows, lockedMutations) = settingsStore.withWorkspaceDeleteLock {
            if (deleteRowAndCleanReferences != null) {
                deleteRowAndCleanReferences.invoke(id)
            } else {
                dao.deleteById(id) to emptyList()
            }
        }
        if (deletedRows <= 0) return false
        val cleanupErrors = mutableListOf<Throwable>()
        runCatching { cleanupAssistantReferences(id) }.onFailure { cleanupErrors += it }
        if (lockedMutations.isNotEmpty()) {
            runCatching { onWorkspaceBindingsMutated?.invoke(lockedMutations) }.onFailure { cleanupErrors += it }
        }
        withContext(Dispatchers.IO) {
            runCatching { purgeBackgroundTasksForWorkspace?.invoke(id) }.onFailure { cleanupErrors += it }
            runCatching { onDeleted(id) }.onFailure { cleanupErrors += it }
            if (capturedSecretRef != null) {
                runCatching { onSandboxSecretDeleted(capturedSecretRef) }.onFailure { cleanupErrors += it }
            }
            runCatching { onTopologyDeleted(workspace.root) }.onFailure { cleanupErrors += it }
            runCatching { manager.deleteWorkspace(workspace.root) }.onFailure { cleanupErrors += it }
        }
        runCatching { runtimeManagerProvider?.invoke()?.refreshSharedSnapshot() }
        runCatching { runtimeManagerProvider?.invoke()?.refreshStorageStatsAsync() }
        if (cleanupErrors.isNotEmpty()) {
            val primary = cleanupErrors.first()
            cleanupErrors.drop(1).forEach { primary.addSuppressed(it) }
            throw primary
        }
        return true
    }

    private suspend fun requireWorkspace(id: String): WorkspaceEntity {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        manager.ensureWorkspace(workspace.root)
        return workspace
    }

    /**
     * Exposed mount targets + enabled device directories (unavailable ones become read-only placeholders).
     * Confined to [filesScope]: only that FILES directory plus `/tool_outputs` (if exposed); no other
     * global mount and no device directory.
     */
    private suspend fun agentMounts(workspace: WorkspaceEntity, filesScope: String? = null): WorkspaceMountSelection {
        val allowSystemRootfs = workspace.shellReady
        if (filesScope != null) {
            return WorkspaceMountSelection(
                exposedTargets = workspace.exposedMountTargets() intersect SCOPED_MOUNT_TARGETS,
                filesScope = filesScope,
                allowSystemRootfs = allowSystemRootfs,
            )
        }
        val exposed = workspace.exposedMountTargets()
        if ("/skills" in exposed) {
            withContext(Dispatchers.IO) { prepareBuiltinSkillsMount() }
        }
        val devices = if (workspace.remoteEnabled) null else deviceDirectoryService?.resolveMountSet(workspace.id)
        return WorkspaceMountSelection(
            exposedTargets = exposed,
            deviceMounts = devices?.available.orEmpty().map {
                WorkspaceDeviceMountSpec(it.id, it.alias, it.source.absolutePath)
            },
            unavailableDeviceAliases = devices?.unavailableAliases.orEmpty(),
            allowSystemRootfs = allowSystemRootfs,
        )
    }

    /** Mount selection used for commands and shells of [workspaceId]. */
    suspend fun executionMounts(workspaceId: String, filesScope: String? = null): WorkspaceMountSelection {
        val workspace = dao.getById(workspaceId) ?: error("Workspace not found: $workspaceId")
        return agentMounts(workspace, filesScope)
    }

    /** Read-only exposed target set for previews: never triggers builtin skill publication or device mount prep. */
    suspend fun exposedTargetsReadOnly(workspaceId: String, filesScope: String? = null): Set<String> {
        val workspace = dao.getById(workspaceId) ?: return emptySet()
        val exposed = workspace.exposedMountTargets()
        return if (filesScope != null) exposed intersect SCOPED_MOUNT_TARGETS else exposed
    }

    /** Opens an interactive bash inside the workspace rootfs ([filesScope]: model shells only). */
    suspend fun openShell(
        workspaceId: String,
        request: me.rerere.workspace.WorkspaceShellRequest,
        filesScope: String? = null,
        onCreated: ((me.rerere.workspace.WorkspacePty) -> Unit)? = null,
    ): me.rerere.workspace.WorkspacePty =
        withContext(Dispatchers.IO) {
            if (workspaceId == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID) {
                val rt = runtimeManagerProvider?.invoke() ?: error("Shared runtime manager is not configured")
                val pty = rt.openSharedShell(request)
                try {
                    onCreated?.invoke(pty)
                    return@withContext pty
                } catch (t: Throwable) {
                    if (onCreated == null) {
                        withContext(NonCancellable) { runCatching { pty.close() } }
                    }
                    throw t
                }
            }
            val workspace = requireWorkspace(workspaceId)
            if (workspace.isSandbox) {
                throw UnsupportedOperationException("Cloud sandbox workspaces do not support interactive PTY terminals")
            }
            val mounts = agentMounts(workspace, filesScope)
            val lease = if (!workspace.remoteEnabled) runtimeCoordinator?.acquireLease(runtimeKeyOf(workspace)) else null
            val rawPty = try {
                manager.openShell(
                    workspace.root,
                    request.copy(
                        mounts = mounts,
                        shellCompatibilityMode = workspace.shellCompatibilityMode,
                    ),
                )
            } catch (t: Throwable) {
                lease?.close()
                throw t
            }
            val pty = if (lease != null) LeasedWorkspacePty(rawPty, lease) else rawPty
            try {
                onCreated?.invoke(pty)
                pty
            } catch (t: Throwable) {
                if (onCreated == null) {
                    withContext(NonCancellable) { runCatching { pty.close() } }
                }
                throw t
            }
        }

    /** Starts a long-lived program on plain pipes inside the workspace rootfs ([filesScope]: confined like model shells). */
    private val freehandCommands = java.util.concurrent.ConcurrentHashMap<String, Mutex>()
    private val freehandProcesses = java.util.concurrent.ConcurrentHashMap<String, WorkspaceSubprocess>()
    private val unknownRemoteCommands = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val unconfirmedAgyCommands = java.util.concurrent.ConcurrentHashMap<Uuid, Set<String>>()

    internal val freehandContextUsage get() = settingsStore.settingsFlow.value.toolExecution.freehandContextUsage
    internal val freehandContextEditing get() = settingsStore.settingsFlow.value.toolExecution.freehandContextEditing

    /** 这两个开关由所有 Freehand 工作区共用。 */
    suspend fun setFreehandContextEditing(enabled: Boolean) = settingsStore.update {
        it.copy(toolExecution = it.toolExecution.copy(freehandContextEditing = enabled))
    }

    suspend fun setFreehandContextUsage(enabled: Boolean) = settingsStore.update {
        it.copy(toolExecution = it.toolExecution.copy(freehandContextUsage = enabled))
    }

    internal fun trackFreehandAgyCommands(conversationId: Uuid, targets: Set<String>) {
        if (targets.isEmpty()) unconfirmedAgyCommands.remove(conversationId)
        else unconfirmedAgyCommands[conversationId] = targets
    }

    internal fun freehandRemote(
        workspace: WorkspaceEntity, endpoint: me.rerere.workspace.ssh.SshEndpointConfig,
        cwd: String?, filesScope: String?, token: String,
    ) = checkNotNull(directSsh).FreehandRemote(workspace.root, endpoint, cwd, filesScope, token)

    internal suspend fun freehandDeviceFingerprint(workspaceId: String, filesScope: String?): String? =
        if (filesScope == null) deviceDirectoryService?.snapshotFingerprint(workspaceId) else null

    internal suspend fun freehandMounts(workspace: WorkspaceEntity, filesScope: String?) =
        agentMounts(workspace, filesScope).copy(exposedTargets = emptySet())

    internal enum class CommandState { AVAILABLE, MISSING_BASH, DISABLED, UNKNOWN }

    internal data class AgyHookCapabilities(
        val bash: Boolean?,
        val curl: Boolean?,
        val files: Boolean,
        private val missingHttpHelper: Boolean = false,
    ) {
        val fileOnly get() = bash == false && curl == false
        val disabledNativeTools = buildSet {
            if (bash == false || missingHttpHelper) add("run_command")
            if (fileOnly || missingHttpHelper) {
                // Without the hook, the native reader can open a file without asking ACP.
                add("read_file")
                addAll(AGY_SUBAGENT_TOOLS)
                if (!files) {
                    add("write_file")
                    add("edit_file")
                    add("search_web")
                    add("ask_question")
                    add("update_steps")
                }
            }
        }
    }

    // Resolve absolute symlinks in the guest, including BusyBox applets and merged /usr layouts.
    private fun File.hasGuestProgram(path: String): Boolean {
        val root = toPath()
        var guest = File("/$path").toPath().normalize()
        repeat(40) {
            var entry = root
            for (part in guest) {
                entry = entry.resolve(part)
                if (Files.isSymbolicLink(entry)) {
                    val link = Files.readSymbolicLink(entry)
                    val absolute = File("/").toPath().resolve(root.relativize(entry))
                    guest = absolute.resolveSibling(link).resolve(absolute.relativize(guest)).normalize()
                    return@repeat
                }
            }
            if (path.endsWith("/bash") && entry.fileName.toString() in setOf("sh", "dash", "ash", "busybox")) return false
            return try {
                val attrs = Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                attrs.isRegularFile && attrs.size() > 0 && Files.isExecutable(entry)
            } catch (_: NoSuchFileException) {
                false
            }
        }
        return false
    }

    internal suspend fun agyHookCapabilities(workspaceId: String): AgyHookCapabilities = withContext(Dispatchers.IO) {
        val unknown = AgyHookCapabilities(null, null, false)
        try {
            val linux = localLinuxDir(workspaceId) ?: return@withContext unknown
            if (!linux.isDirectory || !linux.canRead() || !linux.hasGuestProgram("bin/sh")) return@withContext unknown
            val path = listOf("usr/bin", "bin", "usr/local/bin", "usr/local/sbin", "usr/sbin", "sbin", "root/.local/bin")
            fun installed(name: String): Boolean? = try {
                path.any { linux.hasGuestProgram("$it/$name") }
            } catch (_: java.io.IOException) {
                null
            }
            val bash = installed("bash")
            val curl = installed("curl")
            val files = curl == false && bash == false &&
                listOf("head", "mktemp", "mv", "sleep", "timeout", "rm").all { installed(it) == true }
            val missingHttpHelper = (curl == true || bash == true) && (installed("cat") == false || installed("rm") == false)
            AgyHookCapabilities(bash, curl, files, missingHttpHelper)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            unknown
        }
    }

    internal suspend fun freehandCommandAvailable(
        workspace: WorkspaceEntity, cwd: String?, filesScope: String?,
    ): Boolean = freehandCommandState(workspace, cwd, filesScope) == CommandState.AVAILABLE

    internal suspend fun freehandCommandState(
        workspace: WorkspaceEntity, cwd: String?, filesScope: String?,
    ): CommandState = withContext(Dispatchers.IO) {
        if (workspace.isSandbox) return@withContext CommandState.DISABLED
        if (!workspace.isFreehandCommandEnabled() ||
            !workspace.remoteEnabled && workspace.shellStatus == WorkspaceShellStatus.DISABLED.name
        ) return@withContext CommandState.DISABLED
        if (!workspace.shellReady) return@withContext CommandState.UNKNOWN
        try {
            if (workspace.isSsh) {
                if (filesScope != null || directSsh == null) CommandState.DISABLED
                else if (remoteSubagentTarget(workspace.id) != null) CommandState.AVAILABLE else CommandState.UNKNOWN
            } else {
                if (freehandBashPath(workspace, WorkspaceFilesScope.normalize(cwd)) != null) CommandState.AVAILABLE
                else CommandState.MISSING_BASH
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            CommandState.UNKNOWN
        }
    }

    internal suspend fun freehandBash(workspace: WorkspaceEntity, cwd: String?): String =
        freehandBashPath(workspace, cwd) ?: error("当前 Linux 没有可用的 Bash，仅有 sh 无法运行 Freehand。")

    private suspend fun freehandBashPath(workspace: WorkspaceEntity, cwd: String?): String? {
        check(workspace.shellReady && rootfsReady(workspace.id)) { "请先为工作区安装并启用 Linux。" }
        val linux = checkNotNull(localLinuxDir(workspace.id)) { "Linux 运行环境不可用。" }
        val files = checkNotNull(localFilesDir(workspace.id)) { "工作区目录不可用。" }
        check(files.isDirectory) { "工作区目录不存在。" }
        if (cwd != null) WorkspaceFilesScope.resolveSource(files, cwd)
        return listOf("/bin/bash", "/usr/bin/bash").firstOrNull { linux.hasGuestProgram(it) }
    }

    internal suspend fun <T> withFreehandProcess(
        workspace: WorkspaceEntity,
        cwd: String?,
        mounts: WorkspaceMountSelection,
        exchange: File,
        remote: SshWorkspaceBackend.FreehandRemote?,
        execution: String,
        command: String,
        consume: suspend (WorkspaceSubprocess) -> T,
    ): T = withContext(Dispatchers.IO) {
        freehandCommands.getOrPut(workspace.id) { Mutex() }.withLock {
            val live = requireWorkspace(workspace.id)
            check(live.mode == WorkspaceMode.FREEHAND && live.remoteEnabled == (remote != null) &&
                live.root == workspace.root && live.linuxRuntimeId == workspace.linuxRuntimeId &&
                live.toolApprovals == workspace.toolApprovals && live.toolEnablement == workspace.toolEnablement &&
                freehandMounts(live, mounts.filesScope) == mounts) { "工作区或授权已变更，请重新发起命令。" }
            val lease = if (remote == null) runtimeCoordinator?.acquireLease(runtimeKeyOf(live)) else null
            var process: WorkspaceSubprocess? = null
            try {
                currentCoroutineContext().ensureActive()
                val proc = if (remote != null) remote.start(command) else {
                    val bash = freehandBash(live, cwd)
                    val mountPoint = File(checkNotNull(localLinuxDir(live.id)), ".freehand")
                    check(!Files.isSymbolicLink(mountPoint.toPath()) && (mountPoint.isDirectory || mountPoint.mkdir()))
                    check(!Files.isSymbolicLink(exchange.toPath()))
                    val canonicalExchange = exchange.canonicalFile
                    manager.openSubprocess(live.root, WorkspaceSubprocessRequest(
                        command = listOf(bash, "-c", command),
                        cwd = cwd?.let(WorkspaceFilesScope::guestPath) ?: "/workspace",
                        env = mapOf("FREEHAND_DIR" to "/.freehand"),
                        mounts = mounts,
                        shellCompatibilityMode = live.shellCompatibilityMode,
                        extraBinds = listOf(WorkspaceBindMount(canonicalExchange, "/.freehand", required = true)),
                    ))
                }
                process = proc
                freehandProcesses[live.id] = proc
                runCatching { proc.stdin.close() }
                consume(proc)
            } finally {
                // Keep the gate operation and runtime lease until the actual waiter confirms exit.
                withContext(NonCancellable) {
                    process?.let { proc ->
                        proc.close()
                        val code = proc.awaitExit()
                        if (remote != null && code < 0) unknownRemoteCommands.add("${live.id}/$execution")
                        freehandProcesses.remove(live.id, proc)
                    }
                    lease?.close()
                }
            }
        }
    }

    internal fun hasUnconfirmedFreehandCommand(workspaceId: String) =
        workspaceId in freehandProcesses.keys || unknownRemoteCommands.any { it.startsWith("$workspaceId/") } ||
            unconfirmedAgyCommands.values.any { workspaceId in it }

    suspend fun openSubprocess(
        workspaceId: String,
        request: me.rerere.workspace.WorkspaceSubprocessRequest,
        filesScope: String? = null,
    ): me.rerere.workspace.WorkspaceSubprocess =
        withContext(Dispatchers.IO) {
            if (workspaceId == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID) {
                val rt = runtimeManagerProvider?.invoke() ?: error("Shared runtime manager is not configured")
                return@withContext rt.openSharedSubprocess(request)
            }
            val workspace = requireWorkspace(workspaceId)
            if (workspace.isSandbox) {
                throw UnsupportedOperationException("Cloud sandbox workspaces do not support local subprocesses")
            }
            val resolvedMounts = if (request.isolatedEmptyWorkspace) {
                // Layer 1 isolation: NEVER call agentMounts(workspace, ...) for shared pure-chat containers,
                // so the shared workspace's device directories, /tool_outputs, and /subagent_runs never leak.
                request.mounts.copy(deviceMounts = emptyList(), filesScope = null)
            } else if (request.freehandMountIsolation) {
                check(!workspace.remoteEnabled && workspace.mode == WorkspaceMode.FREEHAND) {
                    me.rerere.rikkihub.data.cli.FREEHAND_AGY_UNAVAILABLE
                }
                freehandMounts(workspace, filesScope)
            } else {
                agentMounts(workspace, filesScope)
            }
            val lease = if (!workspace.remoteEnabled) runtimeCoordinator?.acquireLease(runtimeKeyOf(workspace)) else null
            val rawProc = try {
                manager.openSubprocess(
                    workspace.root,
                    request.copy(
                        mounts = resolvedMounts,
                        shellCompatibilityMode = workspace.shellCompatibilityMode,
                    ),
                )
            } catch (t: Throwable) {
                lease?.close()
                throw t
            }
            if (lease != null) LeasedWorkspaceSubprocess(rawProc, lease) else rawProc
        }

    /** Which installed programs the workspace has, looked up in the login shell PATH plus ~/.local/bin. */
    internal suspend fun installedExecutables(workspaceId: String, executables: List<String>): Set<String> {
        if (executables.isEmpty()) return emptySet()
        val names = executables.joinToString(" ") { "'" + it.replace("'", "'\\''") + "'" }
        val result = executeLocalCommand(
            workspaceId,
            "export PATH=\"\$HOME/.local/bin:\$PATH\"; for e in $names; do command -v -- \"\$e\" >/dev/null 2>&1 && printf '%s\\n' \"\$e\"; done; :",
            timeoutMillis = 30_000,
        )
        check(result.exitCode == 0 && !result.timedOut && !result.stdoutTruncated)
        return result.stdout.lines().filter { it.isNotBlank() }.toSet()
    }

    /** Fast host-side check whether built-in `agy` binary is installed in this local workspace/shared runtime rootfs. */
    suspend fun hasInstalledAgy(workspaceId: String): Boolean = withContext(Dispatchers.IO) {
        if (workspaceId == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID) {
            return@withContext runtimeManagerProvider?.invoke()?.hasSharedAgy() == true
        }
        val linuxDir = localLinuxDir(workspaceId) ?: return@withContext false
        if (!linuxDir.isDirectory) return@withContext false
        listOf(
            "root/.local/bin/agy",
            "usr/local/bin/agy",
            "usr/bin/agy",
        ).any { rel ->
            val f = java.io.File(linuxDir, rel)
            f.exists() || java.nio.file.Files.isSymbolicLink(f.toPath())
        }
    }

    /**
     * Resolves the pure-chat shared CLI runtime target (`null` = disabled, `"__shared_runtime__"` = global shared
     * Linux runtime, `"auto"` = global shared runtime with `agy` first, then first local READY workspace with `agy`,
     * or explicit local READY workspace id). Returns null if unavailable.
     */
    suspend fun resolveSharedCliTarget(settingValue: String?): me.rerere.rikkihub.data.workspace.CliHostTarget? {
        val raw = settingValue?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val rt = runtimeManagerProvider?.invoke()
        if (raw == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID) {
            return if (rt?.isSharedReady() == true) me.rerere.rikkihub.data.workspace.CliHostTarget.SharedRuntime else null
        }
        if (raw == me.rerere.rikkihub.data.datastore.Settings.SHARED_CLI_WORKSPACE_AUTO) {
            if (rt?.isSharedReady() == true && rt.hasSharedAgy()) {
                return me.rerere.rikkihub.data.workspace.CliHostTarget.SharedRuntime
            }
            val locals = dao.getAll().filter { !it.remoteEnabled && it.shellStatus == WorkspaceShellStatus.READY.name }
            return locals.firstOrNull { hasInstalledAgy(it.id) }?.id?.let {
                me.rerere.rikkihub.data.workspace.CliHostTarget.Workspace(it)
            }
        }
        val target = dao.getById(raw) ?: return null
        if (target.remoteEnabled || target.shellStatus != WorkspaceShellStatus.READY.name) return null
        return me.rerere.rikkihub.data.workspace.CliHostTarget.Workspace(target.id)
    }

    /** Backwards-compatible ID view of [resolveSharedCliTarget] (returns `SHARED_CLI_HOST_ID` for standalone shared runtime). */
    suspend fun resolveSharedCliWorkspaceId(settingValue: String?): String? =
        resolveSharedCliTarget(settingValue)?.hostKey

    fun cliHostGateId(hostId: String): String =
        if (hostId == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID) {
            me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_RUNTIME_GATE_ID
        } else {
            hostId
        }

    suspend fun cliHostGeneration(hostId: String): String? {
        val rt = runtimeManagerProvider?.invoke() ?: return null
        if (hostId == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID) {
            return rt.currentGeneration()
        }
        val ws = dao.getById(hostId)
        return if (ws?.isSharedRuntime == true) rt.currentGeneration() else null
    }

    fun sharedRuntimeManager(): me.rerere.rikkihub.data.workspace.WorkspaceRuntimeManager? =
        runtimeManagerProvider?.invoke()

    private suspend fun clearSharedCliWorkspaceIfMatches(workspaceId: String) {
        runCatching {
            if (settingsStore.settingsFlow.value.sharedCliWorkspaceId == workspaceId) {
                settingsStore.update { current ->
                    if (current.sharedCliWorkspaceId == workspaceId) current.copy(sharedCliWorkspaceId = null) else current
                }
            }
        }
    }

    /** Local-only variant of [openSubprocess] guarded by [runtimeGate] so env setup never launches over SSH. */
    internal suspend fun openLocalSubprocess(
        workspaceId: String,
        request: me.rerere.workspace.WorkspaceSubprocessRequest,
    ): me.rerere.workspace.WorkspaceSubprocess = runtimeGate.withOperation(
        workspaceId = workspaceId,
        kind = WorkspaceOperationKind.FILE_OPERATION,
        handleClass = WorkspaceHandleClass.FILE_OPERATION,
        waitIfSealed = true,
        validate = {
            val ws = dao.getById(workspaceId) ?: throw NoSuchElementException("Workspace not found: $workspaceId")
            if (ws.remoteEnabled) {
                throw IllegalStateException("Local environment setup is not supported for remote SSH workspaces")
            }
            true
        },
    ) {
        withContext(Dispatchers.IO) {
            val workspace = requireWorkspace(workspaceId)
            if (workspace.remoteEnabled) {
                throw IllegalStateException("Local environment setup is not supported for remote SSH workspaces")
            }
            manager.openSubprocess(
                workspace.root,
                request.copy(
                    mounts = agentMounts(workspace, null),
                    shellCompatibilityMode = workspace.shellCompatibilityMode,
                ),
            )
        }
    }

    /** Returns false for cloud sandbox (no persistent PTY) or a non-POSIX SSH shell (e.g. Windows cmd.exe / PowerShell). */
    suspend fun supportsPersistentPosixShell(workspaceId: String): Boolean =
        withContext(Dispatchers.IO) {
            val workspace = requireWorkspace(workspaceId)
            when (workspace.backendKind) {
                WorkspaceBackendKind.LOCAL -> true
                WorkspaceBackendKind.SSH_DIRECT -> manager.supportsPersistentPosixShell(workspace.root)
                WorkspaceBackendKind.SANDBOX -> false
            }
        }

    suspend fun nonPosixRemoteShellLabel(workspaceId: String): String? =
        withContext(Dispatchers.IO) {
            val workspace = requireWorkspace(workspaceId)
            if (!workspace.isSsh) null else manager.nonPosixRemoteShellLabel(workspace.root)
        }

    /**
     * Shell and distribution of a READY workspace's rootfs for the system prompt; null otherwise.
     * Two small host-side file reads, no PRoot.
     */
    fun rootfsEnvironment(workspace: WorkspaceEntity): me.rerere.workspace.RootfsEnvironment? =
        if (!workspace.remoteEnabled && workspace.shellStatus != WorkspaceShellStatus.READY.name) null
        else runCatching { manager.rootfsEnvironment(workspace.root) }.getOrNull()

    /** Rootfs presence for the workspace (or standalone shared runtime host). */
    suspend fun rootfsReady(workspaceId: String): Boolean = withContext(Dispatchers.IO) {
        if (workspaceId == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID) {
            return@withContext runtimeManagerProvider?.invoke()?.isSharedReady() == true
        }
        val workspace = dao.getById(workspaceId) ?: return@withContext false
        manager.hasRootfs(workspace.root)
    }

    /** Host private workspace directory (`<base>/<root>`, or `shared-cli/` for standalone shared host); null for remote or broken workspaces. */
    suspend fun localWorkspaceDir(id: String, createIfMissing: Boolean = true): File? = withContext(Dispatchers.IO) {
        if (id == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID) {
            val rt = runtimeManagerProvider?.invoke() ?: return@withContext null
            if (createIfMissing) {
                rt.ensureSharedCliDirs()
                return@withContext rt.sharedCliDir
            }
            return@withContext rt.sharedCliDir.takeIf { it.isDirectory }
        }
        val workspace = dao.getById(id) ?: return@withContext null
        if (workspace.remoteEnabled || !workspace.filesReady) return@withContext null
        manager.filesDir(workspace.root).parentFile
    }

    /** Host `files/` directory of a local workspace; null for remote, broken, or standalone shared runtime host. */
    suspend fun localFilesDir(id: String): File? = withContext(Dispatchers.IO) {
        if (id == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID) return@withContext null
        val workspace = dao.getById(id) ?: return@withContext null
        if (workspace.remoteEnabled || !workspace.filesReady) return@withContext null
        manager.filesDir(workspace.root)
    }

    /** Host `linux/` rootfs directory of a local workspace (shared or isolated) or standalone shared host; null for remote workspaces. */
    suspend fun localLinuxDir(id: String): File? = withContext(Dispatchers.IO) {
        if (id == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID) {
            return@withContext runtimeManagerProvider?.invoke()?.let { rt ->
                rt.sharedLinuxDir.takeIf { rt.isSharedReady() }
            }
        }
        val workspace = dao.getById(id) ?: return@withContext null
        if (workspace.remoteEnabled) return@withContext null
        if (workspace.isSharedRuntime) {
            return@withContext runtimeManagerProvider?.invoke()?.let { rt ->
                rt.sharedLinuxDir.takeIf { rt.isSharedReady() }
            }
        }
        localWorkspaceManager?.privateLinuxDir(workspace.root)
            ?: File(manager.filesDir(workspace.root).parentFile ?: return@withContext null, "linux")
    }

    fun runtimeKeyOf(workspace: WorkspaceEntity): String =
        me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.runtimeKeyFor(
            workspace.id,
            workspace.linuxRuntimeId,
            workspace.remoteEnabled,
        )

    /** Fast host-first check for `curl` inside a local workspace rootfs, falling back to a quick container probe. */
    suspend fun hasRootfsCurl(id: String): Boolean {
        val linuxDir = localLinuxDir(id) ?: return false
        val fastFound = withContext(Dispatchers.IO) {
            listOf("usr/bin/curl", "bin/curl", "usr/local/bin/curl").any { rel ->
                val f = File(linuxDir, rel)
                f.isFile || java.nio.file.Files.isSymbolicLink(f.toPath())
            }
        }
        if (fastFound) return true
        return runCatching {
            executeLocalCommand(
                id = id,
                command = "export PATH=\"\$HOME/.local/bin:\$PATH\"; command -v curl >/dev/null 2>&1",
                timeoutMillis = 15_000L,
            ).exitCode == 0
        }.getOrDefault(false)
    }

    /** Explicit per-workspace device list for bounded completion; never scans unconnected storage. */
    suspend fun deviceMounts(workspaceId: String): List<me.rerere.workspace.WorkspaceDeviceMount> =
        deviceDirectoryService?.resolveMounts(workspaceId).orEmpty()

    /** Materialize these alongside tool schemas under the caller's admission snapshot. */
    suspend fun executionMountTargets(workspaceId: String, filesScope: String? = null): Set<String> {
        val workspace = dao.getById(workspaceId) ?: error("Workspace not found: $workspaceId")
        return executionMountTargets(workspace, filesScope)
    }

    /** Use the same guest names as execution without preparing mounts or publishing skills. */
    internal suspend fun previewMountTargets(workspace: WorkspaceEntity, filesScope: String?): Set<String> {
        val exposed = workspace.exposedMountTargets()
        if (filesScope != null) return exposed intersect SCOPED_MOUNT_TARGETS
        val aliases = if (workspace.remoteEnabled) emptyList()
            else deviceDirectoryService?.resolveMounts(workspace.id).orEmpty().map { it.alias }
        return agentTargets(exposed, aliases)
    }

    /** Entity-reusing overload for snapshot assembly under admission lock. */
    suspend fun executionMountTargets(workspace: WorkspaceEntity, filesScope: String? = null): Set<String> =
        agentMounts(workspace, filesScope).let { mounts ->
            agentTargets(mounts.exposedTargets, mounts.deviceMounts.map { it.alias })
        }

    private fun agentTargets(exposed: Set<String>, aliases: List<String>): Set<String> =
        WorkspaceManager.OPTIONAL_AGENT_MOUNT_TARGETS.filterTo(linkedSetOf()) { target ->
            when (target) {
                "/skills", "/builtin_skills" -> "/skills" in exposed
                else -> target in exposed
            }
        } + aliases.map { "${me.rerere.workspace.WorkspaceDeviceDirectoryGuard.DEVICE_GUEST_ROOT}/$it" }

    private suspend fun cleanupAssistantReferences(workspaceId: String) {
        val removedUuid = Uuid.parseOrNull(workspaceId)
        settingsStore.mutate(workspaceOrigin = WorkspaceOrigin.DELETE) { settings ->
            settings.copy(
                sharedCliWorkspaceId = settings.sharedCliWorkspaceId.takeUnless { it == workspaceId },
                assistants = settings.assistants.map { assistant ->
                    if (removedUuid != null && removedUuid in assistant.workspaceIds) {
                        assistant.withoutWorkspace(removedUuid)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    private suspend fun restoreShellState(workspace: WorkspaceEntity) {
        updateShellState(workspace.id, workspace.shellStatus)
    }

    private suspend fun updateShellState(
        workspace: WorkspaceEntity,
        shellStatus: String,
    ) = updateShellState(workspace.id, shellStatus)

    private suspend fun updateShellState(
        workspaceId: String,
        shellStatus: String,
    ) {
        applyConfigPatch(workspaceId) { it.copy(shellStatus = shellStatus) }
    }

    companion object {
        // SFTP has no portable persistent object ID. Reopening a remote pin after restart needs reselection.
        private val editorProcess = Uuid.random().toString()
        private const val TAG = "WorkspaceRepository"
        private const val UNSPECIFIED_RUNTIME_OVERRIDE = "__unspecified__"

        /** Global mounts still visible when confined to a working directory. */
        val SCOPED_MOUNT_TARGETS = setOf(me.rerere.rikkihub.data.workspace.WorkspaceRequestCapabilities.TOOL_OUTPUTS_GUEST_PATH)
    }
}

private class LeasedWorkspacePty(
    private val delegate: me.rerere.workspace.WorkspacePty,
    private val lease: me.rerere.rikkihub.data.workspace.WorkspaceRuntimeCoordinator.RuntimeLease,
) : me.rerere.workspace.WorkspacePty by delegate {
    private val closeWatcherStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    override suspend fun awaitExit(): Int = try {
        delegate.awaitExit()
    } finally {
        lease.close()
    }

    override suspend fun awaitClosed(timeoutMillis: Long): Boolean {
        val closed = delegate.awaitClosed(timeoutMillis)
        if (closed) lease.close()
        return closed
    }

    override fun close() {
        delegate.close()
        if (delegate.exitCode != null) {
            lease.close()
        } else if (closeWatcherStarted.compareAndSet(false, true)) {
            kotlin.concurrent.thread(name = "workspace-pty-lease-release", isDaemon = true) {
                runCatching { kotlinx.coroutines.runBlocking { delegate.awaitClosed(10_000L) } }
                lease.close()
            }
        }
    }
}

private class LeasedWorkspaceSubprocess(
    private val delegate: me.rerere.workspace.WorkspaceSubprocess,
    private val lease: me.rerere.rikkihub.data.workspace.WorkspaceRuntimeCoordinator.RuntimeLease,
) : me.rerere.workspace.WorkspaceSubprocess by delegate {
    private val closeWatcherStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    override suspend fun awaitExit(): Int = try {
        delegate.awaitExit()
    } finally {
        lease.close()
    }

    override suspend fun awaitClosed(timeoutMillis: Long): Boolean {
        val closed = delegate.awaitClosed(timeoutMillis)
        if (closed) lease.close()
        return closed
    }

    override fun close() {
        delegate.close()
        if (!delegate.isAlive) {
            lease.close()
        } else if (closeWatcherStarted.compareAndSet(false, true)) {
            kotlin.concurrent.thread(name = "workspace-proc-lease-release", isDaemon = true) {
                runCatching { kotlinx.coroutines.runBlocking { delegate.awaitClosed(10_000L) } }
                lease.close()
            }
        }
    }
}

/** 移动/复制的源或目标工作区不存在（已被删除）。 */
internal data class WorkspaceTextWindow(val startOffset: Int, val text: String, val totalChars: Int)

internal data class StartedLocalBackgroundCommand(
    val command: me.rerere.workspace.WorkspaceBackgroundCommand,
    val runtimeLease: me.rerere.rikkihub.data.workspace.WorkspaceRuntimeCoordinator.RuntimeLease?,
    val workspaceName: String,
    val workspaceRoot: String,
    val runtimeKey: String,
)

class WorkspaceTransferWorkspaceNotFoundException(val workspaceId: String) :
    IllegalArgumentException("Workspace not found: $workspaceId")

package me.rerere.rikkihub.data.workspace

import android.os.StatFs
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.workspace.ProotShellRunner
import me.rerere.workspace.RootfsInstallProgress
import me.rerere.workspace.RootfsInstallStage
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceSafeDelete
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceRuntimeTxn
import me.rerere.workspace.readRootfsEnvironment
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

enum class CacheCleanScope {
    DOWNLOAD_CACHE,
    ALL,
}

data class RuntimeModePreflightResult(
    val allowed: Boolean,
    val activeModelExecution: Boolean = false,
    val activeCliGeneration: Boolean = false,
    val requiredFreeBytes: Long? = null,
    val availableFreeBytes: Long? = null,
    val insufficientStorage: Boolean = false,
)

/**
 * Owns lifecycle, crash recovery, storage stats, cache cleanup, and environment transitions
 * (install / reinstall / uninstall / promote / merge / clone / detach) for the global shared
 * Linux runtime (`filesDir/workspace_runtimes/shared`) and its standalone pure-chat CLI host
 * (`filesDir/workspace_runtimes/shared-cli`).
 */
class WorkspaceRuntimeManager(
    private val filesRoot: File,
    private val cacheDir: File,
    private val workspaceManager: WorkspaceManager,
    private val installer: RootfsInstaller,
    private val dao: WorkspaceDAO,
    private val runtimeGate: WorkspaceRuntimeGate,
    val coordinator: WorkspaceRuntimeCoordinator,
    private val scope: CoroutineScope,
    private val onTopologyChanged: (WorkspaceEntity) -> Unit = {},
    private val closeRuntimeSessions: suspend (runtimeKey: String, participants: List<Pair<String, String>>) -> Unit = { _, _ -> },
    private val nativeLibraryDir: File? = null,
    private val urlHandoffDir: File? = null,
) {
    val runtimeBaseDir: File = File(filesRoot, "workspace_runtimes")
    val sharedLinuxDir: File = File(runtimeBaseDir, "shared")
    val sharedCliDir: File = File(runtimeBaseDir, "shared-cli")
    val pureChatWorkspaceDir: File = File(sharedCliDir, "pure_chat_workspace")
    val adminWorkspaceDir: File = File(sharedCliDir, "admin_workspace")
    val setupWorkspaceDir: File = File(sharedCliDir, "setup_workspace")
    val sharedCliTempDir: File = File(sharedCliDir, "tmp")
    val sharedCliShellStateDir: File = File(sharedCliDir, "shell_state")

    private val revisionCounter = AtomicLong(0L)
    private val _sharedState = MutableStateFlow(SharedRuntimeSnapshot())
    val sharedRuntimeState: StateFlow<SharedRuntimeSnapshot> = _sharedState.asStateFlow()

    private val _storageStats = MutableStateFlow<RuntimeStorageStats?>(null)
    val storageStats: StateFlow<RuntimeStorageStats?> = _storageStats.asStateFlow()

    fun isSharedReady(): Boolean = WorkspaceManager.isUsableRootfs(sharedLinuxDir)

    fun currentMeta(): SharedRuntimeMeta = SharedRuntimeMeta.read(runtimeBaseDir)

    fun currentGeneration(): String = currentMeta().runtimeGeneration

    fun isSharedInstalling(): Boolean =
        coordinator.maintenanceMode(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED) == RuntimeMaintenanceMode.INSTALLING

    fun hasSharedAgy(): Boolean =
        isSharedReady() && listOf("root/.local/bin/agy", "usr/local/bin/agy", "usr/bin/agy").any { rel ->
            val f = File(sharedLinuxDir, rel)
            f.exists() || Files.isSymbolicLink(f.toPath())
        }

    fun hasSharedCurlFast(): Boolean =
        isSharedReady() && listOf("usr/bin/curl", "bin/curl", "usr/local/bin/curl").any { rel ->
            val f = File(sharedLinuxDir, rel)
            f.isFile || Files.isSymbolicLink(f.toPath())
        }

    fun hasSharedCliState(): Boolean =
        hasSharedAgy() || File(sharedLinuxDir, "root/.gemini/antigravity-cli").isDirectory

    fun ensureSharedCliDirs() {
        runtimeBaseDir.mkdirs()
        sharedCliDir.mkdirs()
        pureChatWorkspaceDir.mkdirs()
        adminWorkspaceDir.mkdirs()
        setupWorkspaceDir.mkdirs()
        sharedCliTempDir.mkdirs()
        sharedCliShellStateDir.mkdirs()
    }

    /** Clears only `pure_chat_workspace/` before starting a fresh pure-chat CLI session (never touches `admin_workspace/`). */
    fun preparePureChatWorkspace(): File {
        ensureSharedCliDirs()
        WorkspaceSafeDelete.cleanDirectoryContentsNoFollow(pureChatWorkspaceDir)
        return pureChatWorkspaceDir.canonicalFile
    }

    /** Bind mounts for standalone global shared runtime sessions (pure-chat CLI, shared terminal, `!cmd`). */
    fun sharedCliBindMounts(exposedTargets: Set<String> = emptySet()): List<me.rerere.workspace.WorkspaceBindMount> =
        buildList {
            addAll(workspaceManager.agentBindMounts(exposedTargets))
            addAll(WorkspaceManager.perWorkspaceIsolationBinds(sharedCliTempDir, sharedCliShellStateDir))
            urlHandoffDir?.let { handoff ->
                add(
                    me.rerere.workspace.WorkspaceBindMount(
                        source = handoff.apply { mkdirs() }.canonicalFile,
                        target = me.rerere.workspace.WorkspaceUrlHandoff.GUEST_DIR,
                        required = false,
                    ),
                )
            }
        }.distinct()

    /** Opens an interactive terminal on the global shared Linux runtime (`admin_workspace/`, isolated history). */
    fun openSharedShell(
        request: me.rerere.workspace.WorkspaceShellRequest,
    ): me.rerere.workspace.WorkspacePty {
        require(isSharedReady()) { "Global shared Linux runtime is not installed" }
        val libDir = nativeLibraryDir ?: error("Native library directory is not configured")
        ensureSharedCliDirs()
        val lease = coordinator.acquireLease(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED)
        val rawPty = try {
            val patcher = me.rerere.workspace.RootfsPatcher()
            val histFile = if (request.disableHistory) "/dev/null" else WorkspaceManager.SHARED_HISTFILE
            me.rerere.workspace.WorkspaceInteractiveShell.start(
                nativeLibraryDir = libDir,
                filesDir = adminWorkspaceDir.canonicalFile,
                linuxDir = sharedLinuxDir.canonicalFile,
                tempDir = sharedCliTempDir.canonicalFile,
                bindMounts = sharedCliBindMounts(request.mounts.exposedTargets),
                rows = request.rows.coerceIn(1, 500),
                columns = request.columns.coerceIn(1, 1000),
                extraEnv = request.extraEnv,
                patcher = patcher,
                patchOptions = me.rerere.workspace.RootfsPatchOptions(
                    nameservers = request.patchOptions.nameservers.take(8),
                ),
                shellCompatibilityMode = currentMeta().shellCompatibilityMode,
                filesScope = null,
                histFile = histFile,
            )
        } catch (t: Throwable) {
            lease.close()
            throw t
        }
        return SharedLeasedPty(rawPty, lease)
    }

    /** Opens a long-lived subprocess (ACP CLI agent) on the global shared Linux runtime (`pure_chat_workspace/`). */
    fun openSharedSubprocess(
        request: me.rerere.workspace.WorkspaceSubprocessRequest,
    ): me.rerere.workspace.WorkspaceSubprocess {
        require(isSharedReady()) { "Global shared Linux runtime is not installed" }
        val libDir = nativeLibraryDir ?: error("Native library directory is not configured")
        ensureSharedCliDirs()
        val targetWorkspace = when {
            request.explicitWorkspaceDir != null -> request.explicitWorkspaceDir!!
            request.isolatedEmptyWorkspace -> preparePureChatWorkspace()
            else -> pureChatWorkspaceDir
        }.canonicalFile
        val lease = coordinator.acquireLease(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED)
        val rawProc = try {
            val patcher = me.rerere.workspace.RootfsPatcher()
            me.rerere.workspace.WorkspaceSubprocess.start(
                nativeLibraryDir = libDir,
                filesDir = targetWorkspace,
                linuxDir = sharedLinuxDir.canonicalFile,
                tempDir = sharedCliTempDir.canonicalFile,
                bindMounts = sharedCliBindMounts(request.mounts.exposedTargets),
                request = request.copy(
                    shellCompatibilityMode = currentMeta().shellCompatibilityMode,
                    explicitWorkspaceDir = targetWorkspace,
                ),
                patcher = patcher,
            )
        } catch (t: Throwable) {
            lease.close()
            throw t
        }
        return SharedLeasedSubprocess(rawProc, lease)
    }

    /** Executes a one-shot command on the global shared Linux runtime (`pure_chat_workspace/` by default). */
    fun executeSharedCommand(
        command: String,
        cwd: String = "",
        timeoutMillis: Long = WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS,
        stdin: ByteArray? = null,
        usePureChatWorkspace: Boolean = true,
    ): me.rerere.workspace.WorkspaceCommandResult {
        require(command.isNotBlank()) { "Command is required" }
        require(isSharedReady()) { "Global shared Linux runtime is not installed" }
        val libDir = nativeLibraryDir ?: error("Native library directory is not configured")
        ensureSharedCliDirs()
        val targetWs = (if (usePureChatWorkspace) pureChatWorkspaceDir else adminWorkspaceDir).canonicalFile
        val workingDir = if (cwd.isBlank()) targetWs else File(targetWs, cwd).canonicalFile
        require(workingDir.toPath().startsWith(targetWs.toPath()) && workingDir.isDirectory) {
            "Working directory does not exist: $cwd"
        }
        val lease = coordinator.acquireLease(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED)
        return try {
            ProotShellRunner(nativeLibraryDir = libDir).execute(
                me.rerere.workspace.WorkspaceShellContext(
                    root = WorkspaceRuntimeIds.SHARED_CLI_HOST_ID,
                    command = command,
                    cwd = cwd,
                    filesDir = targetWs,
                    linuxDir = sharedLinuxDir.canonicalFile,
                    tempDir = sharedCliTempDir.canonicalFile,
                    workingDir = workingDir,
                    timeoutMillis = timeoutMillis,
                    stdin = stdin,
                    bindMounts = sharedCliBindMounts(emptySet()),
                    shellCompatibilityMode = currentMeta().shellCompatibilityMode,
                ),
            )
        } finally {
            lease.close()
        }
    }

    /** Resolves a guest `/tmp/...` or `/var/tmp/...` file path inside `shared-cli/tmp/guest-*`. */
    fun resolveSharedTempFile(guestPath: String): File? {
        val norm = guestPath.replace('\\', '/').trim()
        val (baseSubdir, rel) = when {
            norm.startsWith("/tmp/") -> WorkspaceManager.GUEST_TMP_SUBDIR to norm.removePrefix("/tmp/")
            norm.startsWith("/var/tmp/") -> WorkspaceManager.GUEST_VAR_TMP_SUBDIR to norm.removePrefix("/var/tmp/")
            else -> return null
        }
        if (rel.isBlank() || rel.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
        val hostRoot = WorkspaceManager.ensureGuestTempDir(File(sharedCliTempDir, baseSubdir))
        val target = File(hostRoot, rel)
        if (!target.toPath().normalize().startsWith(hostRoot.toPath().normalize())) return null
        return target
    }

    fun writeSharedTempText(guestPath: String, text: String): File {
        val target = resolveSharedTempFile(guestPath)
            ?: throw IllegalArgumentException("Shared runtime temp write only supports /tmp or /var/tmp: $guestPath")
        target.parentFile?.mkdirs()
        if (Files.isSymbolicLink(target.toPath())) {
            throw IllegalArgumentException("Refusing to write through symlink: $guestPath")
        }
        target.writeText(text, Charsets.UTF_8)
        return target
    }

    fun deleteSharedTempFile(guestPath: String): Boolean {
        val target = resolveSharedTempFile(guestPath) ?: return false
        return runCatching { Files.deleteIfExists(target.toPath()) }.getOrDefault(false)
    }

    /** Cleans `shared-cli/tmp` on app startup without touching `agy_guard_*` or `shell_state/.bash_history`. */
    fun cleanupSharedCliTempOnStartup() {
        if (sharedCliTempDir.exists()) {
            WorkspaceSafeDelete.deleteTreeNoFollow(sharedCliTempDir)
        }
        if (pureChatWorkspaceDir.isDirectory) {
            WorkspaceSafeDelete.cleanDirectoryContentsNoFollow(pureChatWorkspaceDir)
        }
        if (setupWorkspaceDir.isDirectory) {
            WorkspaceSafeDelete.cleanDirectoryContentsNoFollow(setupWorkspaceDir)
        }
    }

    fun updateSharedSettings(shellCompatibilityMode: Boolean? = null, mirror: WorkspaceEnvMirror? = null) {
        val current = currentMeta()
        val updated = current.copy(
            shellCompatibilityMode = shellCompatibilityMode ?: current.shellCompatibilityMode,
            mirror = mirror?.name ?: current.mirror,
        )
        SharedRuntimeMeta.writeAtomic(runtimeBaseDir, updated)
        val parsedMirror = runCatching { WorkspaceEnvMirror.valueOf(updated.mirror) }.getOrDefault(WorkspaceEnvMirror.OFFICIAL)
        _sharedState.update { snap ->
            snap.copy(
                shellCompatibilityMode = updated.shellCompatibilityMode,
                mirror = parsedMirror,
            )
        }
        scope.launch(Dispatchers.IO) { refreshSharedSnapshot() }
    }

    /**
     * Startup crash recovery (MUST run BEFORE any stale-dir deletion or integrity checks!).
     * Recovers interrupted `swap` / `uninstall` / `promote` transactions and sweeps `*.trash.*`.
     */
    suspend fun recoverTransactionsOnStartup() = withContext(Dispatchers.IO) {
        runtimeBaseDir.mkdirs()
        val pendingPromote = RootfsInstaller.recoverRuntimeTransactions(runtimeBaseDir, "shared")
        if (pendingPromote != null && pendingPromote.op == WorkspaceRuntimeTxn.OP_PROMOTE) {
            val wsId = pendingPromote.workspaceId
            val wsRoot = pendingPromote.workspaceRoot
            val srcLinux = wsRoot?.let { workspaceManager.privateLinuxDir(it) }
            if (isSharedReady() && (srcLinux == null || !WorkspaceManager.isUsableRootfs(srcLinux))) {
                // Filesystem move succeeded before crash; roll forward DB commit.
                if (wsId != null) {
                    val now = System.currentTimeMillis()
                    dao.getById(wsId)?.let { ws ->
                        if (ws.linuxRuntimeId != WorkspaceRuntimeIds.SHARED) {
                            dao.updateLinuxRuntimeId(wsId, WorkspaceRuntimeIds.SHARED, now)
                        }
                        if (!ws.remoteEnabled && ws.shellStatus != WorkspaceShellStatus.BROKEN.name) {
                            dao.updateShellStatus(wsId, WorkspaceShellStatus.READY.name, now)
                        }
                        dao.getById(wsId)?.let(onTopologyChanged)
                    }
                }
                bumpMetaGeneration(sourceUrl = "promoted:${wsId.orEmpty()}")
            }
            WorkspaceRuntimeTxn.delete(runtimeBaseDir)
        }

        // Sweep any residual per-workspace `linux.trash.*` or `linux.staging.*` left by merge/clone crashes.
        val workspacesBase = File(filesRoot, "workspaces")
        workspacesBase.listFiles()?.filter { it.isDirectory }?.forEach { wsDir ->
            wsDir.listFiles().orEmpty().forEach { entry ->
                if (entry.name.startsWith("linux.trash.") || entry.name.startsWith("linux.staging.")) {
                    WorkspaceSafeDelete.deleteTreeNoFollow(entry)
                }
            }
        }
        refreshSharedSnapshot()
    }

    suspend fun refreshSharedSnapshot(): SharedRuntimeSnapshot = withContext(Dispatchers.IO) {
        val ready = isSharedReady()
        val installing = isSharedInstalling()
        val meta = currentMeta()
        val distro = if (ready) runCatching { readRootfsEnvironment(sharedLinuxDir).distro }.getOrNull() ?: meta.distro else null
        val allWorkspaces = runCatching { dao.getAll() }.getOrDefault(emptyList())
        val sharedIds = allWorkspaces.filter { it.isSharedRuntime }.map { it.id }
        val status = when {
            installing -> WorkspaceShellStatus.INSTALLING.name
            ready -> WorkspaceShellStatus.READY.name
            else -> WorkspaceShellStatus.DISABLED.name
        }
        val mirror = WorkspaceEnvMirror.entries.firstOrNull { it.name == meta.mirror } ?: WorkspaceEnvMirror.OFFICIAL
        val snapshot = SharedRuntimeSnapshot(
            ready = ready,
            installing = installing,
            status = status,
            runtimeGeneration = meta.runtimeGeneration,
            distro = distro,
            agyInstalled = hasSharedAgy(),
            curlAvailable = hasSharedCurlFast(),
            sharedWorkspaceIds = sharedIds,
            hasSharedCliState = hasSharedCliState(),
            shellCompatibilityMode = meta.shellCompatibilityMode,
            mirror = mirror,
            stats = _storageStats.value,
            revision = revisionCounter.incrementAndGet(),
        )
        _sharedState.value = snapshot
        snapshot
    }

    fun refreshStorageStatsAsync() {
        scope.launch(Dispatchers.IO) {
            runCatching { computeStorageStats() }
        }
    }

    suspend fun computeStorageStats(): RuntimeStorageStats = withContext(Dispatchers.IO) {
        val sharedBytes = if (sharedLinuxDir.isDirectory) WorkspaceSafeDelete.directorySizeBytesNoFollow(sharedLinuxDir) else 0L
        val rootfsCacheBytes = RootfsInstaller.downloadCacheSizeBytes(cacheDir)
        val systemCacheBytes = if (sharedLinuxDir.isDirectory) {
            SYSTEM_CACHE_RELATIVE_DIRS.sumOf { rel ->
                val dir = File(sharedLinuxDir, rel)
                if (dir.isDirectory) WorkspaceSafeDelete.directorySizeBytesNoFollow(dir) else 0L
            }
        } else 0L
        val workspaces = runCatching { dao.getAll() }.getOrDefault(emptyList())
        val isolatedSizes = LinkedHashMap<String, Long>()
        val orphanIds = LinkedHashSet<String>()
        for (ws in workspaces) {
            if (ws.remoteEnabled) continue
            val privLinux = workspaceManager.privateLinuxDir(ws.root)
            if (!privLinux.isDirectory) continue
            val size = WorkspaceSafeDelete.directorySizeBytesNoFollow(privLinux)
            if (size <= 0L) continue
            if (ws.isSharedRuntime) {
                orphanIds += ws.id
                isolatedSizes[ws.id] = size
            } else {
                isolatedSizes[ws.id] = size
            }
        }
        val stats = RuntimeStorageStats(
            sharedSizeBytes = sharedBytes,
            rootfsCacheBytes = rootfsCacheBytes,
            systemCacheBytes = systemCacheBytes,
            isolatedSizes = isolatedSizes,
            orphanIsolatedWorkspaceIds = orphanIds,
            computedAt = System.currentTimeMillis(),
        )
        _storageStats.value = stats
        _sharedState.update { it.copy(stats = stats, revision = revisionCounter.incrementAndGet()) }
        stats
    }

    /**
     * Installs or reinstalls the global shared Linux runtime using the 4-layer lock order:
     * download/extract runs outside `publishPreparedMany` so `/workspace` editing never stalls;
     * swap runs inside a fresh member resnapshot + drained leases + `.txn.json` recovery journal.
     */
    suspend fun installShared(
        url: String? = null,
        mirror: WorkspaceEnvMirror = WorkspaceEnvMirror.OFFICIAL,
        onProgress: (RootfsInstallProgress) -> Unit = {},
    ) {
        val spec = BuiltinUbuntuBaseRootfs.specFor()
        val resolvedUrl = url?.trim()?.takeIf { it.isNotEmpty() }
        val builtinMatch = resolvedUrl?.let(BuiltinUbuntuBaseRootfs::matchBuiltinUrl) ?: if (resolvedUrl == null) spec else null
        val (primaryUrl, fallbackUrls) = when {
            builtinMatch != null -> builtinMatch.urlsFor(mirror)
            else -> resolvedUrl!! to emptyList()
        }
        val expectedSha256 = builtinMatch?.sha256
        val cacheKey = builtinMatch?.cacheKey

        val token = coordinator.beginMaintenance(
            listOf(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED),
            RuntimeMaintenanceMode.INSTALLING,
            allowRecoverFromQuarantine = true,
        )
        var keepQuarantined = false
        try {
            refreshSharedSnapshot()
            // Phase 1: mark live shared members INSTALLING and shut down active shell/CLI sessions.
            publishSharedStatusAndCloseSessions(WorkspaceShellStatus.INSTALLING.name)

            // Phase 2: download + extract + patch in staging (outside publishPreparedMany so /workspace edits stay live!).
            runInterruptible(Dispatchers.IO) {
                installer.installTo(
                    targetLinuxDir = sharedLinuxDir,
                    stagingParentDir = runtimeBaseDir,
                    primaryUrl = primaryUrl,
                    fallbackUrls = fallbackUrls,
                    expectedSha256 = expectedSha256,
                    cacheDir = cacheDir,
                    cacheKey = cacheKey,
                    writeTxnJournal = true,
                    onBeforeSwap = null,
                    onProgress = onProgress,
                )
            }

            // Phase 3: final member resnapshot + verify drained + commit READY.
            coordinator.withMembershipLock {
                val liveMembers = liveSharedWorkspaces()
                val participants = participantIdsForShared(liveMembers)
                runtimeGate.publishPreparedMany(
                    workspaceIds = participants,
                    prepare = { participants.associateWith { WorkspaceChangeSpec.structural() } },
                    publish = {
                        closeRuntimeSessions(
                            WorkspaceRuntimeIds.RUNTIME_KEY_SHARED,
                            liveMembers.map { it.id to it.root } + (WorkspaceRuntimeIds.SHARED_RUNTIME_GATE_ID to WorkspaceRuntimeIds.SHARED_CLI_HOST_ID),
                        )
                        val drained = coordinator.awaitLeasesDrained(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED)
                        if (!drained) {
                            keepQuarantined = true
                            error("Timed out waiting for shared runtime leases to drain")
                        }
                        val distro = runCatching { readRootfsEnvironment(sharedLinuxDir).distro }.getOrNull()
                        bumpMetaGeneration(sourceUrl = primaryUrl, mirror = mirror, distro = distro)
                        val eligibleIds = liveMembers.filter { it.shellStatus != WorkspaceShellStatus.BROKEN.name }.map { it.id }
                        if (eligibleIds.isNotEmpty()) {
                            dao.updateShellStatusForIds(eligibleIds, WorkspaceShellStatus.READY.name, System.currentTimeMillis())
                        }
                    },
                )
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                restoreSharedMembersFromDisk()
            }
            throw cancelled
        } catch (interrupted: InterruptedException) {
            withContext(NonCancellable) {
                restoreSharedMembersFromDisk()
            }
            throw CancellationException("Shared rootfs install cancelled").also { it.initCause(interrupted) }
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                restoreSharedMembersFromDisk()
            }
            throw error
        } finally {
            token.release(keepQuarantined = keepQuarantined)
            withContext(NonCancellable) {
                refreshSharedSnapshot()
                refreshStorageStatsAsync()
            }
        }
    }

    /** Uninstalls the global shared Linux runtime safely after draining all sessions & leases. */
    suspend fun uninstallShared() {
        val token = coordinator.beginMaintenance(
            listOf(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED),
            RuntimeMaintenanceMode.UNINSTALLING,
            allowRecoverFromQuarantine = true,
        )
        var keepQuarantined = false
        var trashDir: File? = null
        try {
            coordinator.withMembershipLock {
                val liveMembers = liveSharedWorkspaces()
                val participants = participantIdsForShared(liveMembers)
                runtimeGate.publishPreparedMany(
                    workspaceIds = participants,
                    prepare = { participants.associateWith { WorkspaceChangeSpec.structural() } },
                    publish = {
                        closeRuntimeSessions(
                            WorkspaceRuntimeIds.RUNTIME_KEY_SHARED,
                            liveMembers.map { it.id to it.root } + (WorkspaceRuntimeIds.SHARED_RUNTIME_GATE_ID to WorkspaceRuntimeIds.SHARED_CLI_HOST_ID),
                        )
                        val drained = coordinator.awaitLeasesDrained(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED)
                        if (!drained) {
                            keepQuarantined = true
                            error("Timed out waiting for shared runtime leases to drain before uninstall")
                        }
                        if (sharedLinuxDir.exists()) {
                            val trash = File(runtimeBaseDir, "shared.trash.${UUID.randomUUID().toString().take(10)}")
                            WorkspaceRuntimeTxn.writeAtomic(
                                runtimeBaseDir,
                                WorkspaceRuntimeTxn(
                                    op = WorkspaceRuntimeTxn.OP_UNINSTALL,
                                    targetName = "shared",
                                    trashName = trash.name,
                                ),
                            )
                            require(sharedLinuxDir.renameTo(trash)) { "Failed to move shared runtime to trash" }
                            trashDir = trash
                        }
                        ProotShellRunner.invalidatePatchedLinuxDir(sharedLinuxDir)
                        bumpMetaGeneration(sourceUrl = null, distro = null)
                        val eligibleIds = liveMembers.filter { it.shellStatus != WorkspaceShellStatus.BROKEN.name }.map { it.id }
                        if (eligibleIds.isNotEmpty()) {
                            dao.updateShellStatusForIds(eligibleIds, WorkspaceShellStatus.DISABLED.name, System.currentTimeMillis())
                        }
                        WorkspaceRuntimeTxn.delete(runtimeBaseDir)
                    },
                )
            }
        } finally {
            token.release(keepQuarantined = keepQuarantined)
            withContext(NonCancellable) {
                if (!isSharedReady()) {
                    _storageStats.update { it?.copy(sharedSizeBytes = 0L, systemCacheBytes = 0L) }
                }
                refreshSharedSnapshot()
                trashDir?.let { trash ->
                    scope.launch(Dispatchers.IO) {
                        WorkspaceSafeDelete.deleteTreeNoFollow(trash)
                        refreshStorageStatsAsync()
                    }
                } ?: refreshStorageStatsAsync()
            }
        }
    }

    /** Zero-copy same-filesystem atomic promotion of an isolated workspace's `linux/` into `workspace_runtimes/shared/`. */
    suspend fun promoteWorkspaceToShared(workspaceId: String) {
        val targetWs = dao.getById(workspaceId) ?: throw NoSuchElementException("Workspace not found: $workspaceId")
        require(!targetWs.remoteEnabled) { "Remote SSH workspace cannot be promoted" }
        require(!targetWs.isSharedRuntime) { "Workspace is already using the shared runtime" }
        val sourceLinux = workspaceManager.privateLinuxDir(targetWs.root)
        require(WorkspaceManager.isUsableRootfs(sourceLinux)) { "Workspace does not have a usable Linux rootfs to promote" }
        require(!isSharedReady()) { "Global shared Linux runtime is already installed" }

        val wsKey = WorkspaceRuntimeIds.runtimeKeyFor(workspaceId, null, false)
        val token = coordinator.beginMaintenance(
            listOf(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED, wsKey),
            RuntimeMaintenanceMode.PROMOTING,
        )
        var keepQuarantined = false
        try {
            coordinator.withMembershipLock {
                val liveMembers = liveSharedWorkspaces()
                val allMembers = (liveMembers + targetWs).distinctBy { it.id }
                val participants = participantIdsForShared(allMembers)
                runtimeGate.publishPreparedMany(
                    workspaceIds = participants,
                    prepare = { participants.associateWith { WorkspaceChangeSpec.structural() } },
                    publish = {
                        closeRuntimeSessions(
                            WorkspaceRuntimeIds.RUNTIME_KEY_SHARED,
                            allMembers.map { it.id to it.root } + (WorkspaceRuntimeIds.SHARED_RUNTIME_GATE_ID to WorkspaceRuntimeIds.SHARED_CLI_HOST_ID),
                        )
                        val drainedShared = coordinator.awaitLeasesDrained(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED)
                        val drainedWs = coordinator.awaitLeasesDrained(wsKey)
                        if (!drainedShared || !drainedWs) {
                            keepQuarantined = true
                            error("Timed out waiting for active sessions to exit before promote")
                        }
                        runtimeBaseDir.mkdirs()
                        if (sharedLinuxDir.exists() && !isSharedReady()) {
                            WorkspaceSafeDelete.deleteTreeNoFollow(sharedLinuxDir)
                        }
                        WorkspaceRuntimeTxn.writeAtomic(
                            runtimeBaseDir,
                            WorkspaceRuntimeTxn(
                                op = WorkspaceRuntimeTxn.OP_PROMOTE,
                                targetName = "shared",
                                workspaceId = workspaceId,
                                workspaceRoot = targetWs.root,
                            ),
                        )
                        require(sourceLinux.renameTo(sharedLinuxDir)) {
                            "Atomic rename failed when promoting workspace rootfs to shared runtime"
                        }
                        ProotShellRunner.invalidatePatchedLinuxDir(sourceLinux)
                        ProotShellRunner.invalidatePatchedLinuxDir(sharedLinuxDir)
                        WorkspaceRuntimeTxn.markComplete(sharedLinuxDir)
                        val distro = runCatching { readRootfsEnvironment(sharedLinuxDir).distro }.getOrNull()
                        bumpMetaGeneration(sourceUrl = "promoted:$workspaceId", distro = distro)

                        val now = System.currentTimeMillis()
                        dao.updateLinuxRuntimeId(workspaceId, WorkspaceRuntimeIds.SHARED, now)
                        val eligibleIds = allMembers
                            .filter { it.shellStatus != WorkspaceShellStatus.BROKEN.name }
                            .map { it.id }
                        if (eligibleIds.isNotEmpty()) {
                            dao.updateShellStatusForIds(eligibleIds, WorkspaceShellStatus.READY.name, now)
                        }
                        dao.getById(workspaceId)?.let(onTopologyChanged)
                        WorkspaceRuntimeTxn.delete(runtimeBaseDir)
                    },
                )
            }
        } finally {
            token.release(keepQuarantined = keepQuarantined)
            withContext(NonCancellable) {
                refreshSharedSnapshot()
                refreshStorageStatsAsync()
            }
        }
    }

    /**
     * Switches an isolated workspace onto the shared runtime and reclaims its private `linux/`.
     * Atomically renames `W/linux` -> `W/linux.trash.<uuid>` inside the exclusive window BEFORE unsealing
     * so a subsequent clone or fresh install can NEVER race with the background deletion.
     */
    suspend fun mergeIsolatedToShared(workspaceId: String) {
        require(isSharedReady()) { "Global shared Linux runtime is not installed" }
        val ws = dao.getById(workspaceId) ?: throw NoSuchElementException("Workspace not found: $workspaceId")
        require(!ws.remoteEnabled) { "Remote SSH workspace cannot use local shared runtime" }
        if (ws.isSharedRuntime) return

        val wsKey = WorkspaceRuntimeIds.runtimeKeyFor(workspaceId, null, false)
        val token = coordinator.beginMaintenance(listOf(wsKey), RuntimeMaintenanceMode.PROMOTING)
        var keepQuarantined = false
        var trashDir: File? = null
        try {
            coordinator.withMembershipLock {
                val targetShellStatus = when {
                    ws.shellStatus == WorkspaceShellStatus.BROKEN.name -> WorkspaceShellStatus.BROKEN.name
                    isSharedInstalling() -> WorkspaceShellStatus.INSTALLING.name
                    isSharedReady() -> WorkspaceShellStatus.READY.name
                    else -> WorkspaceShellStatus.DISABLED.name
                }
                runtimeGate.publishPreparedMany(
                    workspaceIds = listOf(workspaceId),
                    prepare = { mapOf(workspaceId to WorkspaceChangeSpec.structural()) },
                    publish = {
                        closeRuntimeSessions(wsKey, listOf(workspaceId to ws.root))
                        if (!coordinator.awaitLeasesDrained(wsKey)) {
                            keepQuarantined = true
                            error("Timed out waiting for workspace sessions to close before merge")
                        }
                        val privLinux = workspaceManager.privateLinuxDir(ws.root)
                        if (privLinux.exists()) {
                            val trash = File(privLinux.parentFile, "linux.trash.${UUID.randomUUID().toString().take(10)}")
                            require(privLinux.renameTo(trash)) { "Failed to isolate old workspace linux directory for cleanup" }
                            ProotShellRunner.invalidatePatchedLinuxDir(privLinux)
                            trashDir = trash
                        }
                        val now = System.currentTimeMillis()
                        dao.updateLinuxRuntimeId(workspaceId, WorkspaceRuntimeIds.SHARED, now)
                        if (targetShellStatus != WorkspaceShellStatus.BROKEN.name) {
                            dao.updateShellStatus(workspaceId, targetShellStatus, now)
                        }
                        dao.getById(workspaceId)?.let(onTopologyChanged)
                    },
                )
            }
        } finally {
            token.release(keepQuarantined = keepQuarantined)
            withContext(NonCancellable) {
                refreshSharedSnapshot()
                trashDir?.let { trash ->
                    scope.launch(Dispatchers.IO) {
                        WorkspaceSafeDelete.deleteTreeNoFollow(trash)
                        refreshStorageStatsAsync()
                    }
                } ?: refreshStorageStatsAsync()
            }
        }
    }

    /** Preflight check for runtime-mode switch (active generation + free space check for clone). */
    suspend fun preflightRuntimeModeSwitch(workspaceId: String, mode: String): RuntimeModePreflightResult =
        withContext(Dispatchers.IO) {
            val activeModel = runtimeGate.hasActiveModelExecution(workspaceId)
            val activeCli = runtimeGate.hasActiveCliGeneration(workspaceId)
            if (mode == "isolated_clone") {
                val sharedBytes = _storageStats.value?.sharedSizeBytes?.takeIf { it > 0L }
                    ?: WorkspaceSafeDelete.directorySizeBytesNoFollow(sharedLinuxDir)
                val required = (sharedBytes * 1.2).toLong() + CLONE_SAFETY_MARGIN_BYTES
                val available = availableBytesFor(filesRoot)
                val insufficient = available < required
                RuntimeModePreflightResult(
                    allowed = !insufficient,
                    activeModelExecution = activeModel,
                    activeCliGeneration = activeCli,
                    requiredFreeBytes = required,
                    availableFreeBytes = available,
                    insufficientStorage = insufficient,
                )
            } else {
                RuntimeModePreflightResult(
                    allowed = true,
                    activeModelExecution = activeModel,
                    activeCliGeneration = activeCli,
                )
            }
        }

    /**
     * Detaches a shared workspace to an isolated copy cloned from `shared/`.
     * Acquires a quiescent `CLONING` maintenance window on `shared` so `/usr` and `/var/lib/dpkg`
     * are copied consistently without holding `publishPreparedMany` across the copy I/O.
     */
    suspend fun detachSharedToIsolatedClone(
        workspaceId: String,
        onEntryCopied: ((Int) -> Unit)? = null,
    ) {
        require(isSharedReady()) { "Global shared Linux runtime is not installed" }
        val ws = dao.getById(workspaceId) ?: throw NoSuchElementException("Workspace not found: $workspaceId")
        require(!ws.remoteEnabled) { "Remote SSH workspace cannot clone local runtime" }

        val sharedBytes = withContext(Dispatchers.IO) { WorkspaceSafeDelete.directorySizeBytesNoFollow(sharedLinuxDir) }
        val required = (sharedBytes * 1.2).toLong() + CLONE_SAFETY_MARGIN_BYTES
        val available = availableBytesFor(filesRoot)
        require(available >= required) {
            "Insufficient storage for clone: need ${required / (1024 * 1024)} MB, available ${available / (1024 * 1024)} MB"
        }

        val wsKey = WorkspaceRuntimeIds.runtimeKeyFor(workspaceId, null, false)
        val token = coordinator.beginMaintenance(
            listOf(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED, wsKey),
            RuntimeMaintenanceMode.CLONING,
        )
        var keepQuarantined = false
        val privLinux = workspaceManager.privateLinuxDir(ws.root)
        val staging = File(privLinux.parentFile, "linux.staging.${UUID.randomUUID().toString().take(10)}")
        var oldTrash: File? = null
        try {
            // Phase 1: Drain active sessions/leases on shared so /usr + dpkg are quiescent during copy.
            coordinator.withMembershipLock {
                val liveMembers = liveSharedWorkspaces()
                val participants = participantIdsForShared((liveMembers + ws).distinctBy { it.id })
                runtimeGate.publishPreparedMany(
                    workspaceIds = participants,
                    prepare = { participants.associateWith { WorkspaceChangeSpec.structural() } },
                    publish = {
                        closeRuntimeSessions(
                            WorkspaceRuntimeIds.RUNTIME_KEY_SHARED,
                            liveMembers.map { it.id to it.root } + (WorkspaceRuntimeIds.SHARED_RUNTIME_GATE_ID to WorkspaceRuntimeIds.SHARED_CLI_HOST_ID),
                        )
                        val drainedShared = coordinator.awaitLeasesDrained(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED)
                        val drainedWs = coordinator.awaitLeasesDrained(wsKey)
                        if (!drainedShared || !drainedWs) {
                            keepQuarantined = true
                            error("Timed out waiting for shared sessions to pause before cloning")
                        }
                    },
                )
            }

            // Phase 2: Copy tree outside Gate while `CLONING` maintenance keeps shared quiescent.
            runInterruptible(Dispatchers.IO) {
                WorkspaceSafeDelete.copyTreeNoFollow(sharedLinuxDir, staging, onEntry = onEntryCopied)
                WorkspaceRuntimeTxn.markComplete(staging)
            }

            // Phase 3: Atomically swap into W/linux and commit DB.
            coordinator.withMembershipLock {
                runtimeGate.publishPreparedMany(
                    workspaceIds = listOf(workspaceId),
                    prepare = { mapOf(workspaceId to WorkspaceChangeSpec.structural()) },
                    publish = {
                        if (privLinux.exists()) {
                            val trash = File(privLinux.parentFile, "linux.trash.${UUID.randomUUID().toString().take(10)}")
                            require(privLinux.renameTo(trash)) { "Failed to displace existing workspace linux directory" }
                            oldTrash = trash
                        }
                        require(staging.renameTo(privLinux)) { "Failed to commit cloned rootfs into workspace" }
                        ProotShellRunner.invalidatePatchedLinuxDir(privLinux)
                        val now = System.currentTimeMillis()
                        dao.updateLinuxRuntimeId(workspaceId, null, now)
                        if (ws.shellStatus != WorkspaceShellStatus.BROKEN.name) {
                            dao.updateShellStatus(workspaceId, WorkspaceShellStatus.READY.name, now)
                        }
                        dao.getById(workspaceId)?.let(onTopologyChanged)
                    },
                )
            }
        } catch (e: Throwable) {
            WorkspaceSafeDelete.deleteTreeNoFollow(staging)
            throw e
        } finally {
            token.release(keepQuarantined = keepQuarantined)
            withContext(NonCancellable) {
                refreshSharedSnapshot()
                oldTrash?.let { trash ->
                    scope.launch(Dispatchers.IO) {
                        WorkspaceSafeDelete.deleteTreeNoFollow(trash)
                        refreshStorageStatsAsync()
                    }
                } ?: refreshStorageStatsAsync()
            }
        }
    }

    /** Detaches a shared workspace to explicit isolated (`NULL`, `DISABLED`) so the user can install a fresh custom rootfs. */
    suspend fun detachSharedToFreshIsolated(workspaceId: String) {
        val ws = dao.getById(workspaceId) ?: throw NoSuchElementException("Workspace not found: $workspaceId")
        require(!ws.remoteEnabled) { "Remote SSH workspace cannot switch local runtime mode" }
        val wsKey = WorkspaceRuntimeIds.runtimeKeyFor(workspaceId, null, false)
        val token = coordinator.beginMaintenance(listOf(wsKey), RuntimeMaintenanceMode.PROMOTING)
        var keepQuarantined = false
        var oldTrash: File? = null
        try {
            coordinator.withMembershipLock {
                runtimeGate.publishPreparedMany(
                    workspaceIds = listOf(workspaceId),
                    prepare = { mapOf(workspaceId to WorkspaceChangeSpec.structural()) },
                    publish = {
                        closeRuntimeSessions(wsKey, listOf(workspaceId to ws.root))
                        if (!coordinator.awaitLeasesDrained(wsKey)) {
                            keepQuarantined = true
                            error("Timed out waiting for workspace sessions to exit")
                        }
                        val privLinux = workspaceManager.privateLinuxDir(ws.root)
                        if (privLinux.exists()) {
                            val trash = File(privLinux.parentFile, "linux.trash.${UUID.randomUUID().toString().take(10)}")
                            if (privLinux.renameTo(trash)) oldTrash = trash
                            ProotShellRunner.invalidatePatchedLinuxDir(privLinux)
                        }
                        val now = System.currentTimeMillis()
                        dao.updateLinuxRuntimeId(workspaceId, null, now)
                        if (ws.shellStatus != WorkspaceShellStatus.BROKEN.name) {
                            dao.updateShellStatus(workspaceId, WorkspaceShellStatus.DISABLED.name, now)
                        }
                        dao.getById(workspaceId)?.let(onTopologyChanged)
                    },
                )
            }
        } finally {
            token.release(keepQuarantined = keepQuarantined)
            withContext(NonCancellable) {
                refreshSharedSnapshot()
                oldTrash?.let { trash ->
                    scope.launch(Dispatchers.IO) {
                        WorkspaceSafeDelete.deleteTreeNoFollow(trash)
                        refreshStorageStatsAsync()
                    }
                } ?: refreshStorageStatsAsync()
            }
        }
    }

    /**
     * Cleans caches:
     * - `DOWNLOAD_CACHE`: safe anytime via per-`canonicalKey` cache locks;
     * - `ALL`: also cleans in-rootfs apt/pip/npm caches inside a quiescent `CLEANING_SYSTEM_CACHE`
     *   maintenance window (throws [WorkspaceRuntimeBusyException] if active leases exist and `!forceCloseSessions`).
     */
    suspend fun cleanCache(scopeMode: CacheCleanScope, forceCloseSessions: Boolean = false): Long =
        withContext(Dispatchers.IO) {
            var freed = RootfsInstaller.cleanDownloadCache(cacheDir)
            if (scopeMode == CacheCleanScope.ALL && sharedLinuxDir.isDirectory) {
                if (!forceCloseSessions && coordinator.activeLeaseCount(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED) > 0) {
                    throw WorkspaceRuntimeBusyException(
                        WorkspaceRuntimeIds.RUNTIME_KEY_SHARED,
                        RuntimeMaintenanceMode.CLEANING_SYSTEM_CACHE,
                        "Active shell or CLI sessions are using the shared runtime",
                    )
                }
                val token = coordinator.beginMaintenance(
                    listOf(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED),
                    RuntimeMaintenanceMode.CLEANING_SYSTEM_CACHE,
                )
                var keepQuarantined = false
                try {
                    if (forceCloseSessions) {
                        coordinator.withMembershipLock {
                            val liveMembers = liveSharedWorkspaces()
                            val participants = participantIdsForShared(liveMembers)
                            runtimeGate.publishPreparedMany(
                                workspaceIds = participants,
                                prepare = { participants.associateWith { WorkspaceChangeSpec.structural() } },
                                publish = {
                                    closeRuntimeSessions(
                                        WorkspaceRuntimeIds.RUNTIME_KEY_SHARED,
                                        liveMembers.map { it.id to it.root } + (WorkspaceRuntimeIds.SHARED_RUNTIME_GATE_ID to WorkspaceRuntimeIds.SHARED_CLI_HOST_ID),
                                    )
                                },
                            )
                        }
                    }
                    if (!coordinator.awaitLeasesDrained(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED)) {
                        keepQuarantined = true
                        error("Timed out waiting for shared runtime leases to drain before cleaning system cache")
                    }
                    for (rel in SYSTEM_CACHE_RELATIVE_DIRS) {
                        val dir = File(sharedLinuxDir, rel)
                        if (dir.isDirectory) {
                            val before = WorkspaceSafeDelete.directorySizeBytesNoFollow(dir)
                            WorkspaceSafeDelete.cleanDirectoryContentsNoFollow(dir)
                            val after = WorkspaceSafeDelete.directorySizeBytesNoFollow(dir)
                            freed += (before - after).coerceAtLeast(0L)
                        }
                    }
                } finally {
                    token.release(keepQuarantined = keepQuarantined)
                }
            }
            refreshStorageStatsAsync()
            freed
        }

    /** Removes an orphaned private `workspaces/<root>/linux/` directory on a workspace already bound to shared. */
    suspend fun cleanOrphanIsolatedDir(workspaceId: String): Long = withContext(Dispatchers.IO) {
        val ws = dao.getById(workspaceId) ?: return@withContext 0L
        require(ws.isSharedRuntime) { "Workspace is not using the shared runtime" }
        val privLinux = workspaceManager.privateLinuxDir(ws.root)
        if (!privLinux.exists()) return@withContext 0L
        val size = WorkspaceSafeDelete.directorySizeBytesNoFollow(privLinux)
        val trash = File(privLinux.parentFile, "linux.trash.${UUID.randomUUID().toString().take(10)}")
        if (privLinux.renameTo(trash)) {
            WorkspaceSafeDelete.deleteTreeNoFollow(trash)
        } else {
            WorkspaceSafeDelete.deleteTreeNoFollow(privLinux)
        }
        refreshStorageStatsAsync()
        size
    }

    private suspend fun publishSharedStatusAndCloseSessions(shellStatus: String) {
        coordinator.withMembershipLock {
            val liveMembers = liveSharedWorkspaces()
            val participants = participantIdsForShared(liveMembers)
            runtimeGate.publishPreparedMany(
                workspaceIds = participants,
                prepare = { participants.associateWith { WorkspaceChangeSpec.structural() } },
                publish = {
                    closeRuntimeSessions(
                        WorkspaceRuntimeIds.RUNTIME_KEY_SHARED,
                        liveMembers.map { it.id to it.root } + (WorkspaceRuntimeIds.SHARED_RUNTIME_GATE_ID to WorkspaceRuntimeIds.SHARED_CLI_HOST_ID),
                    )
                    val eligibleIds = liveMembers
                        .filter { it.shellStatus != WorkspaceShellStatus.BROKEN.name }
                        .map { it.id }
                    if (eligibleIds.isNotEmpty()) {
                        dao.updateShellStatusForIds(eligibleIds, shellStatus, System.currentTimeMillis())
                    }
                },
            )
        }
    }

    private suspend fun restoreSharedMembersFromDisk() {
        runCatching {
            val targetStatus = if (isSharedReady()) WorkspaceShellStatus.READY.name else WorkspaceShellStatus.DISABLED.name
            coordinator.withMembershipLock {
                val liveMembers = liveSharedWorkspaces()
                val participants = participantIdsForShared(liveMembers)
                runtimeGate.publishPreparedMany(
                    workspaceIds = participants,
                    prepare = { participants.associateWith { WorkspaceChangeSpec.structural() } },
                    publish = {
                        val eligibleIds = liveMembers
                            .filter { it.shellStatus != WorkspaceShellStatus.BROKEN.name }
                            .map { it.id }
                        if (eligibleIds.isNotEmpty()) {
                            dao.updateShellStatusForIds(eligibleIds, targetStatus, System.currentTimeMillis())
                        }
                    },
                )
            }
        }.onFailure { Log.w(TAG, "restoreSharedMembersFromDisk failed", it) }
    }

    private suspend fun liveSharedWorkspaces(): List<WorkspaceEntity> =
        dao.getAll().filter { ws ->
            ws.isSharedRuntime && !runtimeGate.snapshot(ws.id).closed
        }

    private fun participantIdsForShared(members: List<WorkspaceEntity>): List<String> =
        (members.map { it.id } + WorkspaceRuntimeIds.SHARED_RUNTIME_GATE_ID).distinct().sorted()

    private fun bumpMetaGeneration(
        sourceUrl: String? = currentMeta().sourceUrl,
        mirror: WorkspaceEnvMirror? = null,
        distro: String? = currentMeta().distro,
    ) {
        val current = currentMeta()
        SharedRuntimeMeta.writeAtomic(
            runtimeBaseDir,
            current.copy(
                runtimeGeneration = UUID.randomUUID().toString(),
                sourceUrl = sourceUrl,
                mirror = mirror?.name ?: current.mirror,
                installedAt = if (isSharedReady()) System.currentTimeMillis() else 0L,
                distro = distro,
            ),
        )
    }

    private fun availableBytesFor(dir: File): Long = runCatching {
        dir.mkdirs()
        StatFs(dir.absolutePath).availableBytes
    }.getOrDefault(Long.MAX_VALUE)

    companion object {
        private const val TAG = "WorkspaceRuntimeManager"
        private const val CLONE_SAFETY_MARGIN_BYTES = 200L * 1024 * 1024
        val SYSTEM_CACHE_RELATIVE_DIRS = listOf(
            "var/cache/apt/archives",
            "var/lib/apt/lists",
            "root/.cache/pip",
            "root/.npm/_cacache",
        )
    }
}

private class SharedLeasedPty(
    private val delegate: me.rerere.workspace.WorkspacePty,
    private val lease: WorkspaceRuntimeCoordinator.RuntimeLease,
) : me.rerere.workspace.WorkspacePty by delegate {
    private val closeWatcherStarted = java.util.concurrent.atomic.AtomicBoolean(false)
    override suspend fun awaitExit(): Int = try { delegate.awaitExit() } finally { lease.close() }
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
            kotlin.concurrent.thread(name = "shared-pty-lease-release", isDaemon = true) {
                runCatching { kotlinx.coroutines.runBlocking { delegate.awaitClosed(10_000L) } }
                lease.close()
            }
        }
    }
}

private class SharedLeasedSubprocess(
    private val delegate: me.rerere.workspace.WorkspaceSubprocess,
    private val lease: WorkspaceRuntimeCoordinator.RuntimeLease,
) : me.rerere.workspace.WorkspaceSubprocess by delegate {
    private val closeWatcherStarted = java.util.concurrent.atomic.AtomicBoolean(false)
    override suspend fun awaitExit(): Int = try { delegate.awaitExit() } finally { lease.close() }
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
            kotlin.concurrent.thread(name = "shared-subproc-lease-release", isDaemon = true) {
                runCatching { kotlinx.coroutines.runBlocking { delegate.awaitClosed(10_000L) } }
                lease.close()
            }
        }
    }
}

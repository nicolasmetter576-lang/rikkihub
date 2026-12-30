package me.rerere.rikkihub.data.workspace

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.dao.WorkspaceSandboxConfigDAO
import me.rerere.rikkihub.data.db.entity.CodemodeApprovalPolicy
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.SandboxServicePreset
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.db.entity.WorkspaceSandboxConfigEntity
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.workspace.sandbox.SandboxConfigMissingException
import me.rerere.workspace.sandbox.SandboxConnectionConfig
import me.rerere.workspace.sandbox.SandboxIdStore
import me.rerere.workspace.sandbox.SandboxRecord
import me.rerere.workspace.sandbox.SandboxSessions
import me.rerere.workspace.sandbox.SandboxStatus
import me.rerere.workspace.sandbox.SandboxStatusSupersededException
import me.rerere.workspace.sandbox.SandboxWorkspaceTarget
import me.rerere.workspace.sandbox.normalizeSandboxApiUrl
import me.rerere.workspace.sandbox.normalizeSandboxDomain
import me.rerere.workspace.sandbox.normalizeSandboxWorkspaceDir
import me.rerere.workspace.sandbox.parseSandboxApiUrl
import me.rerere.workspace.sandbox.parseSandboxDomain
import me.rerere.workspace.sandbox.validateSandboxId
import me.rerere.workspace.ssh.WorkspaceBackendKind
import kotlin.uuid.Uuid

/**
 * Editable cloud sandbox configuration draft (never carries secrets).
 */
data class WorkspaceSandboxDraft(
    val service: SandboxServicePreset = SandboxServicePreset.E2B,
    val apiUrl: String = service.defaultApiUrl,
    val domain: String = service.defaultDomain,
    val template: String = service.defaultTemplate,
    val workspaceDir: String = SandboxConnectionConfig.DEFAULT_WORKSPACE_DIR,
    val idleMinutes: Int = service.defaultIdleMinutes,
    val autoPause: Boolean = true,
    val publicAccess: Boolean = false,
) {
    fun normalized(): WorkspaceSandboxDraft {
        val rawApiUrl = apiUrl.trim().ifEmpty { service.defaultApiUrl }
        val normalizedApiUrl = normalizeSandboxApiUrl(rawApiUrl)
        val rawDomain = domain.trim().ifEmpty {
            if (service == SandboxServicePreset.E2B) service.defaultDomain else ""
        }
        val normalizedDomain = normalizeSandboxDomain(rawDomain)
        val normalizedTemplate = template.trim().ifEmpty { service.defaultTemplate }
        val normalizedDir = normalizeSandboxWorkspaceDir(workspaceDir)
        val clampedIdle = service.clampIdleMinutes(idleMinutes)
        return copy(
            apiUrl = normalizedApiUrl,
            domain = normalizedDomain,
            template = normalizedTemplate,
            workspaceDir = normalizedDir,
            idleMinutes = clampedIdle,
        )
    }

    fun toConnectionConfig(apiKey: String, revision: String = ""): SandboxConnectionConfig {
        val norm = normalized()
        return SandboxConnectionConfig(
            apiUrl = norm.apiUrl,
            domain = norm.domain,
            apiKey = apiKey,
            template = norm.template,
            workspaceDir = norm.workspaceDir,
            idleTimeoutSeconds = norm.idleMinutes * 60,
            autoPause = norm.autoPause,
            publicAccess = norm.publicAccess,
            dialect = norm.service.dialect,
            revision = revision,
        )
    }
}

/**
 * Safe non-secret projection of a cloud sandbox workspace's config and runtime state.
 * [status] is always [SandboxStatus.NONE] when `config.sandboxId == null`; after a cold start
 * with an existing `sandboxId`, [status] may be null until a read-only refresh runs.
 */
data class WorkspaceSandboxStatusSnapshot(
    val workspaceId: String,
    val config: WorkspaceSandboxConfigEntity,
    val hasApiKey: Boolean,
    val needsConfiguration: Boolean,
    val status: SandboxStatus?,
    val effectivePublicHost: String?,
    val pendingAbandonedSandboxIds: List<String>,
    val uncertainCreate: Boolean = false,
)

/**
 * Pre-restore summary of a local workspace holding a live cloud sandbox instance,
 * used by App BackupPage and Web restore endpoints before overwriting the local database.
 */
data class ActiveSandboxInstanceInfo(
    val workspaceId: String,
    val workspaceName: String,
    val service: SandboxServicePreset,
    val sandboxId: String,
    val publicAccess: Boolean,
    val autoPause: Boolean,
    val hasApiKey: Boolean,
    val cachedStatus: SandboxStatus?,
)

/**
 * Plan A guard: thrown when attempting to save modified creation-time parameters
 * (`service`, `apiUrl`, `domain`, `template`, `autoPause`, `publicAccess`) while an active
 * `sandboxId` exists without explicitly resetting that instance.
 */
class SandboxCreationConfigLockedException(
    message: String = "An active cloud sandbox exists. Reset the sandbox to apply creation-time changes.",
) : IllegalStateException(message)

/**
 * Credential reuse guard: thrown when `apiKey` is omitted while `(service/dialect, apiUrl, domain)`
 * differs from the stored configuration.
 */
class SandboxApiKeyRequiredForEndpointChangeException(
    message: String = "API key is required when changing the cloud sandbox service, API URL, or domain.",
) : IllegalArgumentException(message)

/**
 * Room-backed [SandboxIdStore] implementing atomic CAS create persistence and explicit-kill clear.
 */
class RoomSandboxIdStore(
    private val dao: WorkspaceSandboxConfigDAO,
) : SandboxIdStore {
    override fun load(workspaceId: String): SandboxRecord? =
        dao.getByWorkspaceIdBlocking(workspaceId)?.toSandboxRecord()

    override fun saveCreated(workspaceId: String, expectedRevision: String, record: SandboxRecord): Boolean =
        dao.saveCreatedCasBlocking(
            workspaceId = workspaceId,
            expectedRevision = expectedRevision,
            sandboxId = record.sandboxId,
            appliedDomain = record.appliedDomain,
            updatedAt = System.currentTimeMillis(),
        ) > 0

    override fun clear(workspaceId: String, expectedSandboxId: String): Boolean =
        dao.clearSandboxIdBlocking(
            workspaceId = workspaceId,
            expectedSandboxId = expectedSandboxId,
            newRevision = Uuid.random().toString(),
            updatedAt = System.currentTimeMillis(),
        ) > 0

    override fun revision(workspaceId: String): String? =
        dao.getRevisionBlocking(workspaceId)

    override fun updateAppliedDomain(workspaceId: String, sandboxId: String, appliedDomain: String) {
        dao.updateAppliedDomainBlocking(
            workspaceId = workspaceId,
            sandboxId = sandboxId,
            appliedDomain = appliedDomain,
            updatedAt = System.currentTimeMillis(),
        )
    }
}

/**
 * Resolves [SandboxWorkspaceTarget] for [me.rerere.workspace.sandbox.SandboxWorkspaceBackend]
 * without introducing a circular DI dependency with [WorkspaceRepository].
 */
class WorkspaceSandboxTargetResolver(
    private val workspaceDao: WorkspaceDAO,
    private val sandboxConfigDao: WorkspaceSandboxConfigDAO,
    private val secretStore: WorkspaceSandboxSecretStore,
    private val sessions: SandboxSessions,
) {
    suspend fun resolveByWorkspaceId(workspaceId: String): SandboxWorkspaceTarget? {
        val workspace = workspaceDao.getById(workspaceId) ?: return null
        if (!workspace.isSandbox) return null
        val config = sandboxConfigDao.getByWorkspaceId(workspace.id) ?: return null
        if (config.apiUrl.isBlank() || runCatching { parseSandboxApiUrl(config.apiUrl) }.isFailure) {
            return null
        }
        val apiKey = secretStore.loadSecret(config.secretRef) ?: return null
        return SandboxWorkspaceTarget(
            workspaceId = workspace.id,
            config = config.toConnectionConfig(apiKey),
        )
    }

    suspend fun resolveByRoot(root: String): SandboxWorkspaceTarget? {
        val workspace = workspaceDao.getAll().firstOrNull { it.root == root } ?: return null
        if (!workspace.isSandbox) return null
        return resolveByWorkspaceId(workspace.id)
    }

    /** Zero-network, zero-Keystore effective public host lookup under Plan A (excludes LOST). */
    suspend fun effectivePublicHost(workspaceId: String): String? {
        val (config, projection) = readConsistentSandboxConfigAndProjection(workspaceId, sandboxConfigDao, sessions)
            ?: return null
        val activeSandboxId = config.sandboxId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val status = projection.status?.takeIf { projection.statusSandboxId == activeSandboxId }
        return computeEffectiveSandboxPublicHost(config, projection, status)
    }
}

internal suspend fun readConsistentSandboxConfigAndProjection(
    workspaceId: String,
    sandboxConfigDao: WorkspaceSandboxConfigDAO,
    sessions: SandboxSessions,
): Pair<WorkspaceSandboxConfigEntity, SandboxSessions.RuntimeProjection>? {
    var lastEntity: WorkspaceSandboxConfigEntity? = null
    var lastProjection: SandboxSessions.RuntimeProjection? = null
    repeat(3) {
        val before = sessions.runtimeProjection(workspaceId)
        val entity = sandboxConfigDao.getByWorkspaceId(workspaceId) ?: return null
        val after = sessions.runtimeProjection(workspaceId)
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
    val projection = lastProjection ?: sessions.runtimeProjection(workspaceId)
    return entity to projection
}

internal fun computeEffectiveSandboxPublicHost(
    entity: WorkspaceSandboxConfigEntity,
    projection: SandboxSessions.RuntimeProjection?,
    resolvedStatus: SandboxStatus?,
): String? {
    val activeSandboxId = entity.sandboxId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (!entity.publicAccess) return null
    if (resolvedStatus == SandboxStatus.LOST) return null
    if (projection != null && projection.status == SandboxStatus.LOST && projection.statusSandboxId == activeSandboxId) {
        return null
    }
    val validId = runCatching { validateSandboxId(activeSandboxId) }.getOrNull() ?: return null
    val domainText = entity.appliedDomain?.trim()?.takeIf { it.isNotEmpty() }
        ?: projection?.sessionDomain?.takeIf { projection.sessionSandboxId == validId }
        ?: entity.domain.trim().takeIf { it.isNotEmpty() }
        ?: return null
    val parsedDomain = runCatching { parseSandboxDomain(domainText) }.getOrNull() ?: return null
    return "$validId.${parsedDomain.canonical()}"
}

/**
 * Application service coordinating cloud sandbox workspaces, encrypted API keys, Plan A
 * configuration rules, instance lifecycle (verify/status/pause/reset/delete), and pre-restore checks.
 */
class WorkspaceSandboxService(
    private val workspaceDao: WorkspaceDAO,
    private val sandboxConfigDao: WorkspaceSandboxConfigDAO,
    private val secretStore: WorkspaceSandboxSecretStore,
    private val sessions: SandboxSessions,
    private val repository: WorkspaceRepository,
) {
    private val runtimeStateVersion = MutableStateFlow(0L)
    private val _runtimeStateChangedIds = MutableSharedFlow<String>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Emits `workspaceId` whenever in-memory sandbox state (`status`/`uncertainCreate`/`pendingAbandonedIds`) changes. */
    val runtimeStateChangedIds: SharedFlow<String> = _runtimeStateChangedIds.asSharedFlow()

    init {
        sessions.addStateChangeListener(::notifyRuntimeStateChanged)
    }

    private fun bumpRuntimeStateVersion() {
        runtimeStateVersion.update { it + 1L }
    }

    private fun notifyRuntimeStateChanged(workspaceId: String) {
        runtimeStateVersion.update { it + 1L }
        _runtimeStateChangedIds.tryEmit(workspaceId)
    }

    fun observeConfig(workspaceId: String): Flow<WorkspaceSandboxConfigEntity?> =
        sandboxConfigDao.observeByWorkspaceId(workspaceId)

    fun observeAllConfigs(): Flow<Map<String, WorkspaceSandboxConfigEntity>> =
        sandboxConfigDao.observeAll().map { list -> list.associateBy { it.workspaceId } }

    /** Zero-network observable projection of config + cached runtime status (reacts to runtime state changes). */
    fun observeStatus(workspaceId: String): Flow<WorkspaceSandboxStatusSnapshot?> =
        combine(
            sandboxConfigDao.observeByWorkspaceId(workspaceId),
            runtimeStateVersion,
        ) { entity, _ ->
            if (entity == null) {
                null
            } else {
                readConsistentSandboxConfigAndProjection(workspaceId, sandboxConfigDao, sessions)
                    ?.let { (latestEntity, projection) -> buildSnapshot(latestEntity, projection) }
            }
        }.flowOn(Dispatchers.IO)

    /**
     * Loads the current cloud sandbox status.
     * - [refreshRemote] = false: zero network, never wakes or creates.
     * - [refreshRemote] = true: read-only status query (`GET /sandboxes/{id}`), never wakes, creates, or extends lease.
     */
    suspend fun getStatus(
        workspaceId: String,
        refreshRemote: Boolean = false,
    ): WorkspaceSandboxStatusSnapshot? = withContext(Dispatchers.IO) {
        val workspace = workspaceDao.getById(workspaceId) ?: return@withContext null
        if (!workspace.isSandbox) return@withContext null
        if (!refreshRemote) {
            return@withContext readConsistentSandboxConfigAndProjection(workspaceId, sandboxConfigDao, sessions)
                ?.let { (entity, projection) -> buildSnapshot(entity, projection) }
        }
        val entity = sandboxConfigDao.getByWorkspaceId(workspaceId) ?: return@withContext null
        if (entity.sandboxId.isNullOrBlank()) {
            return@withContext readConsistentSandboxConfigAndProjection(workspaceId, sandboxConfigDao, sessions)
                ?.let { (latest, projection) -> buildSnapshot(latest, projection) }
        }
        val apiKey = secretStore.loadSecret(entity.secretRef)
            ?: return@withContext readConsistentSandboxConfigAndProjection(workspaceId, sandboxConfigDao, sessions)
                ?.let { (latest, projection) -> buildSnapshot(latest, projection) }
        val config = entity.toConnectionConfig(apiKey)
        try {
            runInterruptible(Dispatchers.IO) {
                sessions.status(workspaceId, config)
            }
        } catch (_: SandboxStatusSupersededException) {
            // Revision changed or cold read was superseded by newer state: re-read authoritative local state.
        }
        val latestWorkspace = workspaceDao.getById(workspaceId)
        if (latestWorkspace == null || !latestWorkspace.isSandbox) return@withContext null
        readConsistentSandboxConfigAndProjection(workspaceId, sandboxConfigDao, sessions)
            ?.let { (latestEntity, projection) -> buildSnapshot(latestEntity, projection) }
    }

    /**
     * Read-only credential & endpoint probe (`GET /v2/sandboxes?limit=1` or `/sandboxes?limit=1`).
     * Never creates, wakes, or extends any sandbox instance.
     * Reusing the stored API key (blank [apiKeyInput]) is permitted only when the normalized
     * `(dialect, apiUrl, domain)` matches the existing stored configuration.
     */
    suspend fun testConnection(
        workspaceId: String?,
        draft: WorkspaceSandboxDraft,
        apiKeyInput: String?,
    ) = withContext(Dispatchers.IO) {
        val normalized = draft.normalized()
        val apiKey = resolveApiKeyForEndpoint(
            workspaceId = workspaceId,
            existing = workspaceId?.let { sandboxConfigDao.getByWorkspaceId(it) },
            normalizedDraft = normalized,
            apiKeyInput = apiKeyInput,
        )
        val connectionConfig = normalized.toConnectionConfig(apiKey)
        runInterruptible(Dispatchers.IO) {
            sessions.verify(connectionConfig)
        }
    }

    /**
     * Creates a new cloud sandbox workspace (`WorkspaceBackendKind.SANDBOX`, `WorkspaceMode.NORMAL`)
     * without creating any remote cloud instance yet (lazy creation happens on first command/write).
     */
    suspend fun createSandboxWorkspace(
        name: String,
        draft: WorkspaceSandboxDraft,
        apiKey: String,
        codemodeMode: CodemodeMode = CodemodeMode.OFF,
        codemodeApproval: CodemodeApprovalPolicy = CodemodeApprovalPolicy.FOLLOW_TOOLS,
    ): WorkspaceEntity = withContext(Dispatchers.IO) {
        val trimmedKey = apiKey.trim()
        require(trimmedKey.isNotEmpty()) { "Cloud sandbox API key is required" }
        val normalized = draft.normalized()
        val newSecretRef = secretStore.saveNewSecret(trimmedKey)
        var createdWorkspace: WorkspaceEntity? = null
        try {
            val workspace = repository.create(
                name = name,
                mode = WorkspaceMode.NORMAL,
                backendKind = WorkspaceBackendKind.SANDBOX,
                codemodeMode = codemodeMode,
                codemodeApproval = codemodeApproval,
            )
            createdWorkspace = workspace
            val now = System.currentTimeMillis()
            sandboxConfigDao.upsert(
                WorkspaceSandboxConfigEntity(
                    workspaceId = workspace.id,
                    service = normalized.service.dbValue,
                    apiUrl = normalized.apiUrl,
                    domain = normalized.domain,
                    template = normalized.template,
                    workspaceDir = normalized.workspaceDir,
                    idleMinutes = normalized.idleMinutes,
                    autoPause = normalized.autoPause,
                    publicAccess = normalized.publicAccess,
                    appliedDomain = null,
                    secretRef = newSecretRef,
                    revision = Uuid.random().toString(),
                    sandboxId = null,
                    updatedAt = now,
                ),
            )
            repository.getById(workspace.id) ?: workspace
        } catch (t: Throwable) {
            createdWorkspace?.let { ws ->
                runCatching { repository.delete(ws.id, skipRemoteSandboxKill = true) }
            }
            runCatching { secretStore.deleteSecret(newSecretRef) }
            throw t
        }
    }

    /**
     * Updates cloud sandbox configuration under Plan A:
     * - If an active `sandboxId` exists and any creation-time parameter (`service`, `apiUrl`, `domain`,
     *   `template`, `autoPause`, `publicAccess`) changed:
     *   - [resetActiveSandbox] = false: throws [SandboxCreationConfigLockedException] without mutating DB.
     *   - [resetActiveSandbox] = true: kills the active remote instance first using the OLD endpoint/key,
     *     then atomically saves the new config with `sandboxId = null` and a bumped `revision`.
     *   - If the stored Keystore secret is unreadable/quarantined while [apiKeyInput] is supplied for the
     *     **same endpoint**, allows using [apiKeyInput] to perform the remote `kill` (never sends a new key
     *     to a different endpoint).
     *   - If remote termination is impossible (unreadable secret on a different endpoint, or remote unreachable)
     *     and the user explicitly confirmed "clear local instance record only (check provider console manually)",
     *     pass [forceClearLocalWithoutKill] = true to clear the local `sandboxId` and proceed.
     * - Omitting [apiKeyInput] reuses the existing secret only when `(dialect, normalizedApiUrl, normalizedDomain)`
     *   is identical; otherwise throws [SandboxApiKeyRequiredForEndpointChangeException].
     * - New API keys are written to a new random `.enc` file first, committed to Room, and only then
     *   is the superseded `.enc` file deleted (rolled back on failure).
     */
    suspend fun saveConfig(
        workspaceId: String,
        draft: WorkspaceSandboxDraft,
        apiKeyInput: String?,
        resetActiveSandbox: Boolean = false,
        forceClearLocalWithoutKill: Boolean = false,
        expectedResetSandboxId: String? = null,
    ): WorkspaceSandboxConfigEntity = withContext(Dispatchers.IO) {
        val workspace = workspaceDao.getById(workspaceId)
            ?: throw NoSuchElementException("Workspace not found: $workspaceId")
        require(workspace.isSandbox) { "Workspace is not a cloud sandbox workspace: $workspaceId" }
        val normalized = draft.normalized()

        val saved = runInterruptible(Dispatchers.IO) {
            sessions.exclusive(workspaceId) {
                val existing = sandboxConfigDao.getByWorkspaceIdBlocking(workspaceId)
                val currentSandboxId = existing?.sandboxId?.trim()?.takeIf { it.isNotEmpty() }
                if (expectedResetSandboxId != null && currentSandboxId != expectedResetSandboxId) {
                    throw IllegalStateException(
                        "Cloud sandbox instance changed before reset ($expectedResetSandboxId -> ${currentSandboxId ?: "none"})",
                    )
                }
                val existingConfigForCompare = existing?.takeIf {
                    it.apiUrl.isNotBlank() && runCatching { parseSandboxApiUrl(it.apiUrl) }.isSuccess
                }?.toConnectionConfig("")
                val nextConfigForCompare = normalized.toConnectionConfig("")

                val hasActiveInstance = !existing?.sandboxId.isNullOrBlank()
                val creationChanged = hasActiveInstance &&
                    (existingConfigForCompare == null || !existingConfigForCompare.sameCreationConfigAs(nextConfigForCompare))

                if (creationChanged && !resetActiveSandbox) {
                    throw SandboxCreationConfigLockedException()
                }

                val incomingKey = apiKeyInput?.trim()?.takeIf { it.isNotEmpty() }
                val sameEndpoint = existingConfigForCompare != null &&
                    existingConfigForCompare.sameEndpointAs(nextConfigForCompare)
                if (incomingKey == null) {
                    if (existing == null || !secretStore.hasSecret(existing.secretRef)) {
                        throw SandboxConfigMissingException("Cloud sandbox API key is missing; please enter an API key.")
                    }
                    if (!sameEndpoint) {
                        throw SandboxApiKeyRequiredForEndpointChangeException()
                    }
                }

                // If resetting an active sandbox, terminate the old remote instance with OLD endpoint & OLD key first.
                // If old Keystore secret is unreadable/quarantined, allow using incomingKey ONLY when endpoint matches.
                val shouldReset = hasActiveInstance && (resetActiveSandbox || creationChanged)
                if (shouldReset) {
                    if (forceClearLocalWithoutKill) {
                        sessions.forceClearLocal(workspaceId)
                    } else {
                        val fallbackKeyForSameEndpoint = if (sameEndpoint) incomingKey else null
                        val oldConfig = loadActiveConnectionConfigBlocking(
                            existing = existing!!,
                            fallbackApiKeyForSameEndpoint = fallbackKeyForSameEndpoint,
                        )
                        sessions.kill(workspaceId, oldConfig)
                    }
                }

                val newSecretRef = incomingKey?.let { secretStore.saveNewSecret(it) }
                val effectiveSecretRef = newSecretRef ?: existing?.secretRef
                val now = System.currentTimeMillis()
                val nextEntity = WorkspaceSandboxConfigEntity(
                    workspaceId = workspaceId,
                    service = normalized.service.dbValue,
                    apiUrl = normalized.apiUrl,
                    domain = normalized.domain,
                    template = normalized.template,
                    workspaceDir = normalized.workspaceDir,
                    idleMinutes = normalized.idleMinutes,
                    autoPause = normalized.autoPause,
                    publicAccess = normalized.publicAccess,
                    appliedDomain = if (shouldReset) null else existing?.appliedDomain,
                    secretRef = effectiveSecretRef,
                    revision = Uuid.random().toString(),
                    sandboxId = if (shouldReset) null else existing?.sandboxId,
                    updatedAt = now,
                )
                try {
                    sandboxConfigDao.upsertBlocking(nextEntity)
                } catch (t: Throwable) {
                    if (newSecretRef != null) {
                        runCatching { secretStore.deleteSecret(newSecretRef) }
                    }
                    throw t
                }
                if (newSecretRef != null && existing?.secretRef != null && existing.secretRef != newSecretRef) {
                    runCatching { secretStore.deleteSecret(existing.secretRef) }
                }
                sessions.evictCache(workspaceId)
                nextEntity
            }
        }
        bumpRuntimeStateVersion()
        repository.notifySandboxConfigChanged(workspaceId)
        saved
    }

    /** Pauses the running cloud sandbox while keeping `sandboxId` and its files intact. */
    suspend fun pause(workspaceId: String) = withContext(Dispatchers.IO) {
        val workspace = workspaceDao.getById(workspaceId)
            ?: throw NoSuchElementException("Workspace not found: $workspaceId")
        require(workspace.isSandbox) { "Workspace is not a cloud sandbox workspace: $workspaceId" }
        try {
            runInterruptible(Dispatchers.IO) {
                sessions.pause(workspaceId) {
                    val existing = sandboxConfigDao.getByWorkspaceIdBlocking(workspaceId)
                        ?: throw SandboxConfigMissingException("Cloud sandbox configuration is missing for workspace: $workspaceId")
                    loadActiveConnectionConfigBlocking(existing)
                }
            }
        } finally {
            bumpRuntimeStateVersion()
        }
    }

    /**
     * Explicitly terminates the remote cloud sandbox (using old endpoint/key), clears `sandboxId`
     * only after 2xx/404 confirmation, bumps `revision`, and invalidates stale pending tools.
     * - On remote failure, preserves `sandboxId` and credentials so the user can retry.
     * - If the stored Keystore secret was lost/quarantined, [apiKeyOverride] may be passed to
     *   authenticate `kill` against the existing stored endpoint.
     * - Pass [forceClearLocalWithoutKill] = true ONLY after explicit user secondary confirmation
     *   ("clear local instance record only; I will check the provider console manually").
     */
    suspend fun reset(
        workspaceId: String,
        apiKeyOverride: String? = null,
        forceClearLocalWithoutKill: Boolean = false,
        expectedSandboxId: String? = null,
    ) = withContext(Dispatchers.IO) {
        val workspace = workspaceDao.getById(workspaceId)
            ?: throw NoSuchElementException("Workspace not found: $workspaceId")
        require(workspace.isSandbox) { "Workspace is not a cloud sandbox workspace: $workspaceId" }
        runInterruptible(Dispatchers.IO) {
            sessions.exclusive(workspaceId) {
                val existing = sandboxConfigDao.getByWorkspaceIdBlocking(workspaceId)
                    ?: throw SandboxConfigMissingException("Cloud sandbox configuration is missing for workspace: $workspaceId")
                val currentSandboxId = existing.sandboxId?.trim()?.takeIf { it.isNotEmpty() }
                if (expectedSandboxId != null && currentSandboxId != expectedSandboxId) {
                    throw IllegalStateException(
                        "Cloud sandbox instance changed before reset ($expectedSandboxId -> ${currentSandboxId ?: "none"})",
                    )
                }
                if (currentSandboxId != null) {
                    if (forceClearLocalWithoutKill) {
                        sessions.forceClearLocal(workspaceId)
                    } else {
                        val config = loadActiveConnectionConfigBlocking(
                            existing = existing,
                            fallbackApiKeyForSameEndpoint = apiKeyOverride?.trim()?.takeIf { it.isNotEmpty() },
                        )
                        sessions.kill(workspaceId, config)
                    }
                } else {
                    sessions.clearUncertainCreate(workspaceId)
                }
                sandboxConfigDao.updateRevisionBlocking(
                    workspaceId = workspaceId,
                    revision = Uuid.random().toString(),
                    updatedAt = System.currentTimeMillis(),
                )
            }
        }
        bumpRuntimeStateVersion()
        repository.notifySandboxConfigChanged(workspaceId)
    }

    /** Clears the uncertain-create guard after the user checks their provider console. */
    fun clearUncertainCreate(workspaceId: String) {
        sessions.clearUncertainCreate(workspaceId)
        bumpRuntimeStateVersion()
    }

    /**
     * Recoverable-seal cloud deletion wrapper used by [WorkspaceRepository.delete]:
     * runs remote `kill` BEFORE `runtimeGate.closeWorkspace` and DB deletion. If remote kill fails,
     * [removeLocal] is not called and the workspace remains intact & retryable.
     * Pass [skipRemoteKill] = true only after explicit user secondary confirmation ("delete local record only").
     */
    internal suspend fun deleteWorkspaceWithSandbox(
        workspaceId: String,
        skipRemoteKill: Boolean,
        removeLocal: () -> Unit,
    ) = withContext(Dispatchers.IO) {
        runInterruptible(Dispatchers.IO) {
            sessions.delete(
                workspaceId = workspaceId,
                config = {
                    if (skipRemoteKill) {
                        null
                    } else {
                        val existing = sandboxConfigDao.getByWorkspaceIdBlocking(workspaceId)
                        if (existing == null || existing.sandboxId.isNullOrBlank()) {
                            null
                        } else {
                            loadActiveConnectionConfigBlocking(existing)
                        }
                    }
                },
                remove = removeLocal,
            )
        }
    }

    /**
     * Lists all local workspaces that currently track an active cloud `sandbox_id` (zero network).
     * Used by BackupPage (local file, WebDAV, local snapshot restore) and Web restore endpoints
     * to warn about continued cloud billing before overwriting the local database.
     */
    suspend fun listActiveSandboxInstances(): List<ActiveSandboxInstanceInfo> = withContext(Dispatchers.IO) {
        val activeConfigs = sandboxConfigDao.listActiveInstances()
        if (activeConfigs.isEmpty()) return@withContext emptyList()
        val workspacesById = workspaceDao.getAll().associateBy { it.id }
        activeConfigs.mapNotNull { cfg ->
            val sid = cfg.sandboxId?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val ws = workspacesById[cfg.workspaceId] ?: return@mapNotNull null
            if (!ws.isSandbox) return@mapNotNull null
            ActiveSandboxInstanceInfo(
                workspaceId = cfg.workspaceId,
                workspaceName = ws.name,
                service = cfg.resolvedPreset(),
                sandboxId = sid,
                publicAccess = cfg.publicAccess,
                autoPause = cfg.autoPause,
                hasApiKey = secretStore.hasSecret(cfg.secretRef),
                cachedStatus = sessions.cachedStatus(cfg.workspaceId),
            )
        }
    }

    /** Best-effort batch pause of all active cloud sandboxes prior to a database restore overwrite. */
    suspend fun pauseAllActiveSandboxes(): Map<String, Result<Unit>> = withContext(Dispatchers.IO) {
        val active = listActiveSandboxInstances()
        buildMap(active.size) {
            for (info in active) {
                put(info.workspaceId, runCatching { pause(info.workspaceId) })
            }
        }
    }

    /** Best-effort batch termination of all active cloud sandboxes prior to a database restore overwrite. */
    suspend fun killAllActiveSandboxes(): Map<String, Result<Unit>> = withContext(Dispatchers.IO) {
        val active = listActiveSandboxInstances()
        buildMap(active.size) {
            for (info in active) {
                put(info.workspaceId, runCatching { reset(info.workspaceId) })
            }
        }
    }

    /**
     * Sweeps unreferenced encrypted sandbox secret files on startup.
     * Skips cleanly whenever a backup or pending restore is in progress.
     */
    suspend fun sweepOrphanSecrets(canSweepNow: () -> Boolean): Int = withContext(Dispatchers.IO) {
        if (!canSweepNow()) return@withContext 0
        val refs = sandboxConfigDao.listSecretRefs().toSet()
        if (!canSweepNow()) return@withContext 0
        secretStore.sweepOrphans(refs)
    }

    private fun buildSnapshot(
        entity: WorkspaceSandboxConfigEntity,
        projection: SandboxSessions.RuntimeProjection,
    ): WorkspaceSandboxStatusSnapshot {
        val hasKey = secretStore.hasSecret(entity.secretRef)
        val validUrl = entity.apiUrl.isNotBlank() && runCatching { parseSandboxApiUrl(entity.apiUrl) }.isSuccess
        val activeSandboxId = entity.sandboxId?.trim()?.takeIf { it.isNotEmpty() }
        val status = if (activeSandboxId == null) {
            SandboxStatus.NONE
        } else {
            projection.status?.takeIf { projection.statusSandboxId == activeSandboxId }
        }
        val effectiveHost = computeEffectiveSandboxPublicHost(entity, projection, status)
        return WorkspaceSandboxStatusSnapshot(
            workspaceId = entity.workspaceId,
            config = entity,
            hasApiKey = hasKey,
            needsConfiguration = !hasKey || !validUrl,
            status = status,
            effectivePublicHost = effectiveHost,
            pendingAbandonedSandboxIds = projection.pendingAbandonedSandboxIds,
            uncertainCreate = projection.uncertainCreate,
        )
    }

    private fun resolveApiKeyForEndpoint(
        workspaceId: String?,
        existing: WorkspaceSandboxConfigEntity?,
        normalizedDraft: WorkspaceSandboxDraft,
        apiKeyInput: String?,
    ): String {
        val explicit = apiKeyInput?.trim()?.takeIf { it.isNotEmpty() }
        if (explicit != null) return explicit
        if (workspaceId == null || existing == null) {
            throw SandboxConfigMissingException("Cloud sandbox API key is required.")
        }
        val existingValidUrl = existing.apiUrl.isNotBlank() &&
            runCatching { parseSandboxApiUrl(existing.apiUrl) }.isSuccess
        if (!existingValidUrl || !existing.toConnectionConfig("").sameEndpointAs(normalizedDraft.toConnectionConfig(""))) {
            throw SandboxApiKeyRequiredForEndpointChangeException()
        }
        return secretStore.loadSecret(existing.secretRef)
            ?: throw SandboxConfigMissingException("Stored cloud sandbox API key is missing or unreadable; please re-enter it.")
    }

    private fun loadActiveConnectionConfigBlocking(
        existing: WorkspaceSandboxConfigEntity,
        fallbackApiKeyForSameEndpoint: String? = null,
    ): SandboxConnectionConfig {
        if (existing.apiUrl.isBlank() || runCatching { parseSandboxApiUrl(existing.apiUrl) }.isFailure) {
            throw SandboxConfigMissingException("Cloud sandbox API URL is missing or invalid; please reconfigure it.")
        }
        val apiKey = secretStore.loadSecret(existing.secretRef)
            ?: fallbackApiKeyForSameEndpoint?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw SandboxConfigMissingException("Cloud sandbox API key is missing; please reconfigure it before managing the remote instance.")
        return existing.toConnectionConfig(apiKey)
    }
}

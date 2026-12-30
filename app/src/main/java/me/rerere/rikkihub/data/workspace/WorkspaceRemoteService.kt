package me.rerere.rikkihub.data.workspace

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.dao.WorkspaceRemoteConfigDAO
import me.rerere.rikkihub.data.db.entity.CodemodeApprovalPolicy
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.db.entity.WorkspaceRemoteConfigEntity
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.workspace.ssh.SshAuthType
import me.rerere.workspace.ssh.SshConnectionPool
import me.rerere.workspace.ssh.SshEndpointConfig
import me.rerere.workspace.ssh.SshProbeResult
import me.rerere.workspace.ssh.SshSecret
import me.rerere.workspace.ssh.SshTarget
import me.rerere.workspace.ssh.WorkspaceBackendKind

/**
 * Safe non-secret projection of a workspace's remote SSH configuration.
 */
data class WorkspaceRemoteStatus(
    val config: WorkspaceRemoteConfigEntity,
    val hasSecret: Boolean,
)

data class WorkspaceRemoteDraft(
    val host: String,
    val port: Int = 22,
    val username: String,
    val authType: SshAuthType,
    val remotePath: String,
    val trustedFingerprint: String? = null,
    val trustedKeyType: String? = null,
)

/**
 * Resolves [SshTarget] for [SshConnectionPool] without introducing a circular DI dependency
 * between [WorkspaceRepository] and [WorkspaceRemoteService].
 */
class WorkspaceRemoteTargetResolver(
    private val workspaceDao: WorkspaceDAO,
    private val remoteDao: WorkspaceRemoteConfigDAO,
    private val secretStore: WorkspaceRemoteSecretStore,
) {
    /** The saved connection of [workspaceId] whether or not it is bound right now (converted workspaces keep theirs). */
    suspend fun resolveStored(workspaceId: String): SshTarget? {
        val config = remoteDao.getByWorkspaceId(workspaceId) ?: return null
        val secret = secretStore.loadSecret(workspaceId) ?: return null
        return SshTarget(config.toEndpointConfig(), secret)
    }

    suspend fun resolveByRoot(root: String): SshTarget? {
        val workspace = workspaceDao.getAll().firstOrNull { it.root == root } ?: return null
        if (!workspace.isSsh) return null
        val config = remoteDao.getByWorkspaceId(workspace.id) ?: return null
        val secret = secretStore.loadSecret(workspace.id) ?: return null
        return SshTarget(config.toEndpointConfig(), secret)
    }
}

/**
 * Application service coordinating remote SSH workspace configuration, TOFU host-key trust,
 * encrypted credential persistence, directory browsing, and workspace binding.
 */
class WorkspaceRemoteService(
    private val workspaceDao: WorkspaceDAO,
    private val remoteDao: WorkspaceRemoteConfigDAO,
    private val secretStore: WorkspaceRemoteSecretStore,
    private val pool: SshConnectionPool,
    private val repository: WorkspaceRepository,
) {
    fun observeStatus(workspaceId: String): Flow<WorkspaceRemoteStatus?> =
        remoteDao.observeByWorkspaceId(workspaceId).map { entity ->
            entity?.let { WorkspaceRemoteStatus(it, secretStore.hasSecret(workspaceId)) }
        }.flowOn(Dispatchers.IO)

    fun observeAllConfigs(): Flow<Map<String, WorkspaceRemoteConfigEntity>> =
        remoteDao.observeAll().map { list -> list.associateBy { it.workspaceId } }

    suspend fun getStatus(workspaceId: String): WorkspaceRemoteStatus? = withContext(Dispatchers.IO) {
        val config = remoteDao.getByWorkspaceId(workspaceId) ?: return@withContext null
        WorkspaceRemoteStatus(config, secretStore.hasSecret(workspaceId))
    }

    suspend fun testAndBrowse(
        workspaceId: String?,
        draft: WorkspaceRemoteDraft,
        secretInput: SshSecret?,
        browsePath: String? = null,
        acceptNewHostKey: Boolean = false,
        acceptChangedFingerprint: String? = null,
    ): SshProbeResult = withContext(Dispatchers.IO) {
        require(draft.host.trim().isNotEmpty()) { "Host is required" }
        require(draft.port in 1..65535) { "Port must be between 1 and 65535" }
        require(draft.username.trim().isNotEmpty()) { "Username is required" }
        val existingConfig = workspaceId?.let { remoteDao.getByWorkspaceId(it) }
        val secret = resolveSecret(workspaceId, draft.authType, secretInput)
        val pinnedFingerprint = when {
            acceptChangedFingerprint != null -> acceptChangedFingerprint
            !draft.trustedFingerprint.isNullOrBlank() -> draft.trustedFingerprint.trim()
            existingConfig != null &&
                existingConfig.host.trim().equals(draft.host.trim(), ignoreCase = true) &&
                existingConfig.port == draft.port ->
                existingConfig.trustedFingerprint
            else -> null
        }
        val endpoint = SshEndpointConfig(
            host = draft.host.trim(),
            port = draft.port,
            username = draft.username.trim(),
            authType = draft.authType,
            remotePath = draft.remotePath.trim().ifEmpty { "~" },
            trustedFingerprint = pinnedFingerprint,
        )
        pool.probeAndBrowse(
            config = endpoint,
            secret = secret,
            acceptNewHostKey = acceptNewHostKey || acceptChangedFingerprint != null,
            browsePath = browsePath,
        )
    }

    suspend fun createRemoteWorkspace(
        name: String,
        mode: WorkspaceMode,
        draft: WorkspaceRemoteDraft,
        secret: SshSecret,
        codemodeMode: CodemodeMode = CodemodeMode.OFF,
        codemodeApproval: CodemodeApprovalPolicy = CodemodeApprovalPolicy.FOLLOW_TOOLS,
    ): WorkspaceEntity = withContext(Dispatchers.IO) {
        validateDraft(draft)
        val workspace = repository.create(
            name = name,
            mode = mode,
            backendKind = WorkspaceBackendKind.SSH_DIRECT,
            codemodeMode = codemodeMode,
            codemodeApproval = codemodeApproval,
        )
        try {
            saveConfigAndSecret(workspace.id, draft, secret)
        } catch (t: Throwable) {
            runCatching { repository.delete(workspace.id) }
            throw t
        }
        repository.getById(workspace.id) ?: workspace
    }

    suspend fun saveAndEnable(
        workspaceId: String,
        draft: WorkspaceRemoteDraft,
        secretInput: SshSecret?,
    ) = withContext(Dispatchers.IO) {
        validateDraft(draft)
        val existing = repository.getById(workspaceId)
            ?: throw NoSuchElementException("Workspace not found: $workspaceId")
        require(!existing.isSandbox) { "Cloud sandbox workspaces cannot be configured as SSH remote workspaces" }
        val published = repository.publishRemoteConfigChange(workspaceId, enabled = true) { ws ->
            val resolvedSecret = resolveSecret(workspaceId, draft.authType, secretInput)
            saveConfigAndSecret(workspaceId, draft, resolvedSecret)
            pool.evict(ws.root)
        }
        if (!published) throw NoSuchElementException("Workspace not found: $workspaceId")
    }

    suspend fun disableRemote(
        workspaceId: String,
        clearCredentials: Boolean = false,
    ): Boolean = withContext(Dispatchers.IO) {
        val existing = repository.getById(workspaceId) ?: return@withContext false
        require(!existing.isSandbox) { "Cloud sandbox workspaces cannot disable SSH remote" }
        repository.publishRemoteConfigChange(workspaceId, enabled = false) { ws ->
            pool.evict(ws.root)
            if (clearCredentials) {
                secretStore.deleteSecret(workspaceId)
                remoteDao.deleteByWorkspaceId(workspaceId)
            }
        }
    }

    suspend fun trustHostKey(
        workspaceId: String,
        fingerprint: String,
        keyType: String?,
    ) = withContext(Dispatchers.IO) {
        val workspace = repository.getById(workspaceId) ?: return@withContext
        require(!workspace.isSandbox) { "Cloud sandbox workspaces do not use SSH host keys" }
        remoteDao.updateTrustedHostKey(
            workspaceId = workspaceId,
            fingerprint = fingerprint,
            keyType = keyType,
            updatedAt = System.currentTimeMillis(),
        )
        pool.evict(workspace.root)
    }

    suspend fun cleanupWorkspaceCredentials(workspaceId: String, root: String) = withContext(Dispatchers.IO) {
        pool.evict(root)
        secretStore.deleteSecret(workspaceId)
    }

    private suspend fun saveConfigAndSecret(
        workspaceId: String,
        draft: WorkspaceRemoteDraft,
        secret: SshSecret,
    ) = withContext(Dispatchers.IO) {
        secretStore.saveSecret(workspaceId, secret)
        remoteDao.upsert(
            WorkspaceRemoteConfigEntity(
                workspaceId = workspaceId,
                host = draft.host.trim(),
                port = draft.port.coerceIn(1, 65535),
                username = draft.username.trim(),
                authType = draft.authType.name,
                remotePath = draft.remotePath.trim(),
                trustedFingerprint = draft.trustedFingerprint?.trim()?.takeIf { it.isNotEmpty() },
                trustedKeyType = draft.trustedKeyType?.trim()?.takeIf { it.isNotEmpty() },
                updatedAt = System.currentTimeMillis(),
            ),
        )
    }

    private fun resolveSecret(
        workspaceId: String?,
        authType: SshAuthType,
        secretInput: SshSecret?,
    ): SshSecret {
        if (secretInput != null) {
            when (secretInput) {
                is SshSecret.Password -> require(secretInput.password.isNotEmpty()) { "SSH password is required" }
                is SshSecret.PrivateKey -> require(secretInput.pem.isNotBlank()) { "SSH private key PEM is required" }
            }
            return secretInput
        }
        val stored = workspaceId?.let { secretStore.loadSecret(it) }
            ?: throw IllegalArgumentException("SSH credentials are required")
        when (authType) {
            SshAuthType.PASSWORD -> require(stored is SshSecret.Password) { "Please re-enter the SSH password" }
            SshAuthType.PRIVATE_KEY -> require(stored is SshSecret.PrivateKey) { "Please provide the SSH private key" }
        }
        return stored
    }

    private fun validateDraft(draft: WorkspaceRemoteDraft) {
        require(draft.host.trim().isNotEmpty()) { "Host is required" }
        require(draft.port in 1..65535) { "Port must be between 1 and 65535" }
        require(draft.username.trim().isNotEmpty()) { "Username is required" }
        require(draft.remotePath.trim().isNotEmpty()) { "Remote directory path is required" }
        require(me.rerere.workspace.ssh.SshRemotePaths.isAbsoluteRemotePath(draft.remotePath)) {
            "Remote directory path must be an absolute path (test or browse first to expand ~)"
        }
    }
}

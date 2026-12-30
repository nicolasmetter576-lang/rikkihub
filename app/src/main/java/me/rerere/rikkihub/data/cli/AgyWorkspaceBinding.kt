package me.rerere.rikkihub.data.cli

import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsLedger
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.effectiveAssistant
import me.rerere.rikkihub.data.model.effectivePrimaryWorkspaceId
import me.rerere.rikkihub.data.model.effectiveWorkspaceBindingId
import me.rerere.rikkihub.data.model.isLockedToEmptyWorkspace
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds
import me.rerere.rikkihub.service.applyCliChoices
import me.rerere.workspace.WorkspaceFilesScope
import me.rerere.workspace.WorkspaceManager
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.Uuid

/** Prepare the selected native prefix under the destination's actual mounts, without sending a prompt. */
internal class AgyWorkspaceBinding(
    private val workspaces: WorkspaceRepository,
    private val revisions: AgyRevisionStore,
    private val manager: AcpSessionManager,
    private val localBinding: suspend (Conversation, String, String) -> String,
    private val settings: () -> Settings,
) {
    class Unavailable(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

    data class Target(
        val cli: ConversationCliSession,
        val launch: CliLaunch,
        val systemAppend: String,
        val tools: Map<String, BridgeTool>,
        val guard: AgyGuardEvalContext?,
        val history: List<CliPrompts.TranscriptEntry>,
    )

    companion object {
        private const val MANAGED = "managed/"
        private const val TERMINAL = "terminal/"

        private fun Settings.managedLogin(): String? =
            agyAuthGeneration?.takeIf { it.isNotBlank() }?.let { MANAGED + CliPrompts.hash(it) }

        /** A terminal token refresh alone says nothing about a change of account. */
        fun managedLoginChanged(saved: String?, settings: Settings): Boolean = when {
            saved == null -> false
            saved.startsWith(MANAGED) -> saved.substringBeforeLast('/') != settings.managedLogin()
            saved.startsWith(TERMINAL) -> settings.managedLogin() != null
            else -> false
        }

        fun pending(chat: Conversation, change: SettingsLedger.WorkspaceChange?): Boolean {
            val cli = chat.cliSession ?: return false
            if (change == null || !(change.firstBinding || change.legacyUnbound) || change.from != null || change.to == null ||
                change.previousId == null || change.id.isBlank() || change.id == change.previousId ||
                change.origin != SettingsLedger.WorkspaceOrigin.MANUAL.name &&
                change.origin != SettingsLedger.WorkspaceOrigin.SKILL.name
            ) return false
            if (chat.deletedAt != null || cli.agentId != CliAgent.AGY || cli.isFreehandAgy ||
                !cli.usesSharedWorkspace || cli.acpSessionId.isNullOrBlank() || cli.agyBindingId == change.id ||
                !change.legacyUnbound && cli.agyBindingId != null && cli.agyBindingId != change.previousId
            ) return false
            val recorded = cli.agyBindingSource ?: return true
            return recorded.targetBindingId == change.id && recorded.acpSessionId == cli.acpSessionId &&
                recorded.hostKey == cli.hostKey && recorded.localBinding == cli.localBinding
        }

        fun rememberSource(chat: Conversation, change: SettingsLedger.WorkspaceChange): ConversationCliSession {
            val cli = checkNotNull(chat.cliSession)
            if (cli.agyBindingSource != null) return cli
            return cli.copy(
                profileMode = cli.profileMode.forSharedWorkspace(),
                agyBindingStatus = "WAITING_SOURCE",
                agyBindingSource = cli.bindingSource(chat, change.id),
            )
        }

        private fun ConversationCliSession.bindingSource(chat: Conversation, targetBindingId: String) =
            ConversationCliSession.BindingSource(
                bindingId = agyBindingId, targetBindingId = targetBindingId,
                workspaceCwd = chat.workspaceCwd, workspaceCwdScoped = chat.workspaceCwdScoped,
                hostKey = hostKey, runtimeGeneration = runtimeGeneration, loginSource = agyLoginSource,
                acpSessionId = checkNotNull(acpSessionId), localBinding = localBinding,
                agyRevision = agyRevision, agyRevisionProof = agyRevisionProof,
                agySelectionHash = agySelectionHash, historyFingerprint = historyFingerprint,
                agyFirstNode = agyFirstNode,
            )
    }

    private data class Directory(val file: File, val device: Long, val inode: Long)

    private fun directory(file: File): Directory {
        val path = file.canonicalFile
        val stat = Os.stat(path.path)
        if (!OsConstants.S_ISDIR(stat.st_mode)) throw IOException("Antigravity 的本机目录暂不可用。")
        return Directory(path, stat.st_dev, stat.st_ino)
    }

    private data class Host(
        val linux: Directory,
        val data: Directory,
        val generation: String?,
        val login: String?,
    )

    private fun login(linux: Directory, data: Directory, snapshot: Settings): String? {
        val storage = listOf(linux.device, linux.inode, data.device, data.inode).joinToString("\u0000")
        snapshot.managedLogin()?.let { return "$it/${CliPrompts.hash(storage)}" }
        // A launcher may obtain an identity from elsewhere. Its own file generation cannot attest to it.
        val token = File(data.file, "antigravity-oauth-token")
        val stat = try {
            Os.lstat(token.path)
        } catch (error: ErrnoException) {
            if (error.errno != OsConstants.ENOENT) throw error
            return null
        }
        if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_size == 0L) return null
        val evidence = listOf(
            storage, stat.st_dev, stat.st_ino, stat.st_size, stat.st_mtime, stat.st_ctime,
            if (Build.VERSION.SDK_INT >= 27) stat.st_mtim.tv_nsec else 0L,
            if (Build.VERSION.SDK_INT >= 27) stat.st_ctim.tv_nsec else 0L,
        ).joinToString("\u0000")
        return TERMINAL + CliPrompts.hash(evidence)
    }

    private suspend fun readHost(id: String, snapshot: Settings, expectedLinux: Directory? = null): Host {
        val linux = directory(workspaces.localLinuxDir(id) ?: throw IOException("原来的 Linux 环境暂不可用。"))
        if (expectedLinux != null && linux != expectedLinux) throw Unavailable("目标工作区使用不同的 Linux 环境。")
        val data = directory(AgyProfileStore.cliDataDir(linux.file))
        if (data.file != AgyProfileStore.cliDataDir(linux.file)) throw Unavailable("无法确认原来的 Antigravity 存储位置。")
        val generation = workspaces.cliHostGeneration(id)
        return Host(linux, data, generation, login(linux, data, snapshot))
    }

    suspend fun loginSource(host: String, settings: Settings): String? = withContext(Dispatchers.IO) {
        try {
            readHost(host, settings).login
        } catch (_: ErrnoException) {
            null
        } catch (_: IOException) {
            null
        } catch (_: Unavailable) {
            null
        }
    }

    suspend fun prepare(
        source: Conversation,
        target: Conversation,
        change: SettingsLedger.WorkspaceChange,
        rows: (Int) -> Pair<List<AgyHistoryRewriter.Entry>, Int>,
        launch: CliLaunch,
        systemAppend: String,
        tools: Map<String, BridgeTool>,
        guard: AgyGuardEvalContext?,
        history: List<CliPrompts.TranscriptEntry>,
        current: suspend () -> Unit,
        commit: suspend (ConversationCliSession) -> Unit,
    ): ConversationCliSession = withContext(Dispatchers.IO) {
        if (!pending(source, change) || target.id != source.id || source.generation != target.generation ||
            source.assistantId != target.assistantId || target.deletedAt != null || launch.conversationId != source.id ||
            launch.workspaceId != change.to.toString()
        ) throw MutationConflictException("WORKSPACE_CHANGED")
        val cli = rememberSource(source, change)
        val saved = checkNotNull(cli.agyBindingSource)
        val old = source.copy(workspaceCwd = saved.workspaceCwd, workspaceCwdScoped = saved.workspaceCwdScoped)
        val next = checkNotNull(target.cliSession)
        if (next.isFreehandAgy || next.usesSharedWorkspace || cli.profileMode != null && next.profileMode != cli.profileMode ||
            launch.usesSharedWorkspace
        ) throw MutationConflictException("WORKSPACE_CHANGED")
        if (cli.agyBindingId == null || cli.agyBindingId != change.previousId ||
            change.legacyUnbound && cli.agyBindingId.isBlank()
        ) throw Unavailable("无法确认原对话的本机登录来源。")
        if (cli.bindingSource(old, change.id) != saved) throw MutationConflictException("CONTEXT_CHANGED")
        val configured = next.copy(
            agyBindingId = change.id, agyBindingSource = saved, agyBindingStatus = "CONNECTED",
            agyPreviousSid = saved.acpSessionId,
        )
        prepareNative(
            old, cli, target, Target(configured, launch, systemAppend, tools, guard, history), rows, current, commit,
        )
    }

    suspend fun prepareChangedProfile(
        source: Conversation,
        projected: ConversationCliSession,
        target: Target,
        rows: (Int) -> Pair<List<AgyHistoryRewriter.Entry>, Int>,
        current: suspend () -> Unit,
        commit: suspend (ConversationCliSession) -> Unit,
    ): ConversationCliSession = withContext(Dispatchers.IO) {
        val original = checkNotNull(source.cliSession)
        val binding = requireSameWorkspace(source, projected, target)
        if (original.agyForkFromSid != null || projected.agyForkFromSid != null) {
            throw MutationConflictException("CONTEXT_CHANGED")
        }
        // The projection can be temporary. Only the committed owner belongs in the recovery record.
        val next = target.cli.copy(
            agyBindingSource = original.agyBindingSource, agyBindingStatus = original.agyBindingStatus,
            agyPreviousSid = original.acpSessionId,
            agyProfileSource = ConversationCliSession.ProfileSource(
                original.bindingSource(source, binding), original.agentProfileHash, original.agyAppliedProfile,
            ),
        )
        prepareNative(source, projected, source, target.copy(cli = next), rows, current, commit)
    }

    suspend fun adoptPrepared(
        child: Conversation,
        staged: ConversationCliSession,
        target: Target,
        validate: suspend () -> Unit,
        commit: suspend (ConversationCliSession) -> Unit,
        rows: ((Int) -> Pair<List<AgyHistoryRewriter.Entry>, Int>)? = null,
    ): ConversationCliSession = withContext(Dispatchers.IO) {
        requireSameWorkspace(child, staged, target)
        val sid = staged.acpSessionId
        if (child.cliSession?.agyForkFromSid != sid || staged.agyForkFromSid != sid ||
            staged.agyRevision == null || staged.agyRevisionProof == null || !staged.agyRevisionPending ||
            staged.agySelectionHash != target.cli.agySelectionHash || staged.agyBindingSource != null
        ) throw MutationConflictException("CONTEXT_CHANGED")
        val next = target.cli.copy(
            agyBindingSource = null, agyProfileSource = null, agyPreviousSid = null,
            agyVariableChange = null,
        )
        prepareNative(child, staged, child, target.copy(cli = next), rows, validate, commit)
    }

    private fun requireSameWorkspace(
        chat: Conversation,
        projected: ConversationCliSession,
        target: Target,
    ): String {
        val cli = checkNotNull(chat.cliSession)
        val binding = cli.agyBindingId ?: throw Unavailable("无法确认原对话的工作区归属。")
        if (chat.deletedAt != null || cli.agentId != CliAgent.AGY || cli.acpSessionId.isNullOrBlank() ||
            cli.hostKey != target.launch.workspaceId || cli.usesSharedWorkspace != target.launch.usesSharedWorkspace ||
            cli.agyBindingSource?.let { it.targetBindingId != binding } == true ||
            cli.agyRestoreStamp != null || cli.needsHistorySeed || cli.agyPendingTurn != null
        ) throw MutationConflictException("WORKSPACE_CHANGED")
        if (projected.agentId != cli.agentId || projected.acpSessionId != cli.acpSessionId ||
            projected.hostKey != cli.hostKey || projected.runtimeGeneration != cli.runtimeGeneration ||
            projected.localBinding != cli.localBinding || projected.agyLoginSource != cli.agyLoginSource ||
            projected.agyBindingId != binding || projected.usesSharedWorkspace != cli.usesSharedWorkspace ||
            cli.agyRevision != null && projected.agyRevision == null ||
            projected.agyRevision == cli.agyRevision && projected.agyRevisionProof != cli.agyRevisionProof ||
            projected.freehandWorkspaceId != cli.freehandWorkspaceId || projected.isFreehandAgy != cli.isFreehandAgy ||
            target.cli.agyBindingId != binding || target.cli.isFreehandAgy != cli.isFreehandAgy ||
            target.cli.freehandWorkspaceId != cli.freehandWorkspaceId
        ) throw MutationConflictException("CONTEXT_CHANGED")
        return binding
    }

    private suspend fun prepareNative(
        source: Conversation,
        projected: ConversationCliSession,
        destination: Conversation,
        target: Target,
        rows: ((Int) -> Pair<List<AgyHistoryRewriter.Entry>, Int>)?,
        current: suspend () -> Unit,
        commit: suspend (ConversationCliSession) -> Unit,
    ): ConversationCliSession {
        val (next, launch, _, tools, guard) = target
        val id = destination.id
        val targetId = launch.workspaceId
        val shared = launch.usesSharedWorkspace
        val freehand = next.isFreehandAgy
        val scoped = if (!shared && destination.workspaceCwdScoped) WorkspaceFilesScope.normalize(destination.workspaceCwd) else null
        val cwd = destination.workspaceCwd?.takeUnless { shared } ?: WorkspaceManager.ROOTFS_WORKSPACE_DIR
        val mode = when {
            shared -> next.profileMode.forSharedWorkspace()
            freehand -> AgyProfileMode.FREEHAND
            else -> next.profileMode ?: AgyProfileMode.RAW_AGY
        }
        val managed = mode != AgyProfileMode.RAW_AGY
        if (launch.conversationId != id || next.agentId != CliAgent.AGY || next.usesSharedWorkspace != shared ||
            launch.agent.id != CliAgent.AGY || !launch.agent.builtIn || launch.explicitWorkspaceDir != null ||
            launch.setupScript != null || launch.cwd != cwd || launch.filesScope != scoped ||
            launch.freehandMountIsolation != freehand || launch.mountConversationFolders == freehand ||
            next.historyLookup != ("rk__history_read" in tools) ||
            shared && launch.exposedTargetsOverride.any { it != "/upload" } ||
            freehand && (shared || launch.exposedTargetsOverride.isNotEmpty() || next.historyLookup ||
                guard?.config?.enabled != true || guard.allowedBuiltinTools.any { it != "run_command" } ||
                tools.isNotEmpty() && (launch.collaborationIdentity == null || tools.values.any { it is BridgeTool.ExternalMcp }))
        ) throw MutationConflictException("WORKSPACE_CHANGED")
        if (managed && (guard == null || !launch.useLocalBridge ||
                launch.agyProfileMountSource == null || launch.agyAgentName.isNullOrBlank() ||
                launch.agyProfileHash == null || launch.agyProfileHash != next.agentProfileHash) ||
            !managed && (guard != null || launch.agyProfileMountSource != null || launch.agyAgentName != null) ||
            guard != null && (guard.workspaceId != targetId || guard.usesSharedWorkspace != shared ||
                guard.freehand != freehand || guard.filesScope != scoped || guard.cwd != cwd ||
                guard.allowedMcpToolNames != tools.keys || guard.exposedTargets != launch.exposedTargetsOverride)
        ) throw MutationConflictException("WORKSPACE_CHANGED")

        val oldHost = projected.hostKey?.takeIf { it.isNotBlank() }
            ?: throw Unavailable("无法确认原对话所在的 Linux 环境。")
        val sid = checkNotNull(projected.acpSessionId)
        val login = projected.agyLoginSource
        if (login == null || !login.startsWith(MANAGED) && !login.startsWith(TERMINAL) ||
            projected.localBinding.isNullOrBlank() || projected.agyRestoreStamp != null
        ) throw Unavailable("无法确认原对话的本机登录来源。")
        if (projected.needsHistorySeed || projected.agyPendingTurn != null) error("请先核对原对话的最后一次发送。")

        current()
        val initial = settings()
        if (managedLoginChanged(login, initial)) throw Unavailable("原对话的登录来源已变化。")
        val workspace = workspaces.getById(targetId)
        val standalone = targetId == WorkspaceRuntimeIds.SHARED_CLI_HOST_ID
        if (workspace?.remoteEnabled == true || workspace == null && !(standalone && shared)) {
            throw Unavailable("目标工作区没有可供接续的本机环境。")
        }
        val original = readHost(oldHost, initial)
        val targetHost = if (oldHost == targetId) original else readHost(targetId, initial, original.linux)
        if (original.data != targetHost.data ||
            original.generation != projected.runtimeGeneration || original.generation != targetHost.generation ||
            original.generation.isNullOrBlank() && (oldHost == WorkspaceRuntimeIds.SHARED_CLI_HOST_ID ||
                workspaces.getById(oldHost)?.isSharedRuntime == true || workspace?.isSharedRuntime == true)
        ) throw Unavailable("原对话与目标工作区使用不同的 Linux 环境。")
        if (original.login == null || targetHost.login == null) error("暂时无法确认 Antigravity 登录状态。")
        if (original.login != login || targetHost.login != login ||
            localBinding(source, oldHost, sid) != projected.localBinding
        ) throw Unavailable("原对话的本机来源已变化。")

        // First binding changes the mount even when pure chat borrowed this same host.
        val targetOwner = if (projected.usesSharedWorkspace == shared) null else localBinding(destination, targetId, sid)
        val files = if (shared) null else directory(checkNotNull(workspaces.localFilesDir(targetId)))
        val workingDirectory = scoped?.let { directory(WorkspaceFilesScope.resolveSource(checkNotNull(files).file, it)) }
        suspend fun validate() {
            currentCoroutineContext().ensureActive()
            current()
            val latest = settings()
            val assistant = destination.effectiveAssistant(latest) ?: throw MutationConflictException("ASSISTANT_CHANGED")
            val effectiveBinding = destination.effectiveWorkspaceBindingId(latest)
            val effectivePrimary = destination.effectivePrimaryWorkspaceId(latest)
            val permission = checkNotNull(source.cliSession).forWorkspacePermission(latest, assistant)
            if (effectiveBinding != next.agyBindingId ||
                destination.isLockedToEmptyWorkspace ||
                shared != (effectivePrimary == null) ||
                (effectivePrimary?.toString() ?: workspaces.resolveSharedCliWorkspaceId(latest.sharedCliWorkspaceId)) != targetId ||
                freehand && !next.belongsToFreehandWorkspace(assistant, workspaces.getById(targetId)) ||
                next.permissionMode != permission.permissionMode || next.permissionModeExplicit != permission.permissionModeExplicit ||
                CliAgent.find(latest, CliAgent.AGY) != launch.agent ||
                readHost(oldHost, latest) != original || oldHost != targetId && readHost(targetId, latest) != targetHost ||
                localBinding(source, oldHost, sid) != projected.localBinding ||
                targetOwner != null && localBinding(destination, targetId, sid) != targetOwner ||
                files != null && directory(checkNotNull(workspaces.localFilesDir(targetId))) != files ||
                workingDirectory != null && directory(workingDirectory.file) != workingDirectory ||
                guard != null && (guard.hostFilesDir?.canonicalFile != files?.file ||
                    guard.isSharedRuntime != (standalone || workspace?.isSharedRuntime == true) ||
                    guard.isProjectionCurrent?.invoke() == false) ||
                tools.values.any { it is BridgeTool.ExternalMcp && !it.isCurrent() }
            ) throw MutationConflictException("WORKSPACE_CHANGED")
            check(workspaces.hasInstalledAgy(targetId) && (oldHost == targetId || workspaces.hasInstalledAgy(oldHost))) {
                "原来的 Antigravity 安装暂不可用。"
            }
        }

        validate()
        // A child already owns its sealed prefix. Never retire its parent or dispose of that saved copy.
        val staged = if (rows == null) {
            revisions.verifyReplay(revisions.linux(id, projected), sid, checkNotNull(projected.agyRevisionProof))
            projected
        } else {
            val child = projected.agyForkFromSid == sid
            if (!child) manager.retireForRevision(id, sid)
            val linux = if (projected.agyRevision == null) original.linux.file else revisions.linux(id, projected)
            val window = projected.agyRevision?.let {
                val proof = checkNotNull(projected.agyRevisionProof)
                if (child) revisions.verifyReplay(linux, sid, proof) else revisions.verifyReplayPrefix(linux, sid, proof)
                revisions.window(id, projected)
            }
            val (entries, start) = rows(revisions.userTurns(linux, sid, window, owner = projected))
            revisions.sealForBinding(id, projected, linux, entries, start)
        }
        return adopt(destination, staged, target, ::validate, commit)
    }

    private suspend fun adopt(
        destination: Conversation,
        staged: ConversationCliSession,
        target: Target,
        validate: suspend () -> Unit,
        commit: suspend (ConversationCliSession) -> Unit,
    ): ConversationCliSession {
        val id = destination.id
        val sid = checkNotNull(staged.acpSessionId)
        val sourceKey = checkNotNull(staged.agyRevision)
        val childPrefix = staged.agyForkFromSid == sid
        val launch = target.launch
        val targetId = launch.workspaceId
        val freehand = launch.freehandMountIsolation
        // A Freehand SessionStart may precede the fork response. Only the returned SID can claim it.
        val forkSession = AtomicReference(sid.takeUnless { freehand })
        var freehandStarted = false
        var candidateKey: String? = null
        var committed = false
        try {
            val newSid = withCandidate(staged, target, validate, forkSession::get) { live, servers, meta ->
                val opened = try {
                    live.session.fork(sid, launch.cwd, servers, meta)
                } catch (error: AcpException) {
                    if (error.code != AcpException.METHOD_NOT_FOUND || classifyAcpError(error) == AcpErrorKind.AUTH_REQUIRED) throw error
                    throw Unavailable("当前 Antigravity 无法在工作区接续原对话。", error)
                }
                val channel = opened.channel
                val newId = channel.sessionId
                manager.claimAgySession(live, newId)
                forkSession.set(newId)
                val server = servers.singleOrNull() as? JsonObject
                check(newId != sid && newId == opened.result.sessionId && channel.isOpen &&
                    live.session.channel(newId) === channel && channel.cwd == launch.cwd &&
                    channel.mcpEndpoint == server?.str("url") && channel.mcpName == server?.str("name") &&
                    channel.systemAppend == target.systemAppend.takeIf { it.isNotBlank() })
                if (freehand) freehandStarted = checkNotNull(live.bridge).guardStarted(newId)
                newId
            }
            validate()
            val candidate = target.cli.copy(
                acpSessionId = newSid, hostKey = targetId, runtimeGeneration = staged.runtimeGeneration,
                localBinding = localBinding(destination, targetId, newSid), agyLoginSource = staged.agyLoginSource,
                agyForkFromSid = null, agyRestoreStamp = null, agyPendingTurn = null,
                agyRevision = null, agyRevisionProof = null, agyRevisionPending = true, needsHistorySeed = false,
                agyUnsettled = if (childPrefix) emptyList() else staged.pendingTurns(),
            )
            // Only the retired fork writer's committed image may supply the new owner and proof.
            val (key, proof) = revisions.adoptForkedSession(id, staged, candidate)
            candidateKey = key
            val adopted = candidate.copy(agyRevision = key, agyRevisionProof = proof)
            val verified = withCandidate(adopted, target, validate, { newSid }) { live, servers, meta ->
                val prefix = checkNotNull(live.revisionPrefix)
                val opened = if (servers.isEmpty()) {
                    live.session.openRevised(newSid, launch.cwd, servers, meta, prefix, allowAdditional = false)
                } else {
                    checkNotNull(live.bridge).openRevisedMcp(live.session, newSid, launch.cwd, meta, prefix, allowAdditional = false)
                }
                val channel = opened.channel
                live.useMainChannel(channel)
                suspend fun recheck() {
                    validate()
                    check(manager.currentAgyChannel(live, newSid, meta) === channel)
                }
                recheck()
                // This channel closes before the business write. Do not pin the send to its choices.
                val send = currentCoroutineContext()[AgyRevisionSend]
                val previousCheck = send?.verifyChoices
                try {
                    val failed = applyCliChoices(channel, adopted, recheckTarget = ::recheck)
                    check(failed.isEmpty()) { "Antigravity 未确认所选配置（${failed.joinToString()}）。" }
                    check(manager.currentAgyChannel(live, newSid, meta) === channel)
                    try {
                        send?.verifyChoices?.invoke()
                    } catch (changed: AgyRevisionSend.Reopen) {
                        throw IllegalStateException("Antigravity 的模型设置已变化，本轮未发送。", changed)
                    }
                    if (freehand && !freehandStarted) freehandStarted = checkNotNull(live.bridge).guardStarted(newSid)
                    adopted.withConfirmedThoughtLevel(channel.runtime.value).copy(agyVersion = live.session.agent.version)
                } finally {
                    send?.verifyChoices = previousCheck
                }
            }
            revisions.verifyReplay(revisions.linux(id, verified), newSid, proof)
            validate()
            if (localBinding(destination, targetId, newSid) != verified.localBinding) {
                throw MutationConflictException("WORKSPACE_CHANGED")
            }
            if (freehandStarted) {
                checkNotNull(manager.profileStore).rememberFreehandOrigin(
                    id, newSid, checkNotNull(verified.localBinding), checkNotNull(launch.agyProfileHash),
                )
            }
            val operation = currentCoroutineContext().job
            withContext(NonCancellable) {
                operation.ensureActive()
                commit(verified)
                committed = true
                if (childPrefix) revisions.releasePrepared(id, key)
            }
            return verified
        } finally {
            // Startup can fail before we see a Live. Its mount remains registered until confirmed exit.
            val mounted = manager.mountedRevisions(id)
            if (sourceKey !in mounted && candidateKey !in mounted) {
                try {
                    if (!committed) candidateKey?.let { revisions.discard(id, it) }
                } finally {
                    if (!childPrefix) revisions.discard(id, sourceKey)
                }
            }
        }
    }

    private suspend fun <T> withCandidate(
        cli: ConversationCliSession,
        target: Target,
        validate: suspend () -> Unit,
        sessionId: () -> String?,
        open: suspend (AcpSessionManager.Live, JsonArray, JsonObject?) -> T,
    ): T {
        validate()
        val (_, launch, systemAppend, tools, guard, history) = target
        val id = launch.conversationId
        val sid = checkNotNull(cli.acpSessionId)
        val view = if (launch.mountConversationFolders) Uuid.random() else null
        val checkpoint = launch.historyCheckpointId ?: id
        val mounted = launch.copy(
            historyCheckpointId = checkpoint.takeIf { view != null }, historyViewId = view,
            agyRevisionLinux = revisions.linux(id, cli), agyRevisionSession = sid,
            agyRevisionProof = checkNotNull(cli.agyRevisionProof),
        )
        var entered = false
        try {
            if (view != null) manager.history.project(id, checkpoint, history, viewId = view)
            return manager.withAgyCandidate(mounted) { live ->
                entered = true
                val bridge = live.bridge
                val agent = live.session.agent
                if (!agent.canLoadSession) throw Unavailable("当前 Antigravity 无法核对接续后的前文。")
                if (tools.isNotEmpty() && (!agent.mcpHttp || bridge == null)) {
                    throw Unavailable("当前 Antigravity 无法连接工作区工具。")
                }
                if (guard != null) checkNotNull(bridge)
                val meta = if (systemAppend.isBlank()) null else buildJsonObject {
                    putJsonObject("antigravity") { putJsonObject("systemPrompt") { put("append", systemAppend) } }
                }
                val turn = ActiveTurnContext(
                    exposedTools = tools,
                    guardContext = guard?.copy(
                        turnKey = null, currentAcpSessionIdProvider = sessionId, nativeDispatchAllowed = { false },
                    ),
                    owner = currentCoroutineContext().job,
                    sessionId = sessionId,
                    allowExecution = false,
                )
                bridge?.updateTurnContext(turn)
                try {
                    validate()
                    val servers = live.agyMcpServers()
                    check(servers.isEmpty() == tools.isEmpty() && bridge?.exposedToolNames().orEmpty() == tools.keys) {
                        "Antigravity 工具配置已变化，本轮未发送。"
                    }
                    val result = open(live, servers, meta)
                    if (launch.freehandMountIsolation) {
                        check(checkNotNull(manager.profileStore).freehandHookCurrent(
                            checkNotNull(live.profileMount), checkNotNull(bridge),
                        )) { FREEHAND_CHECK_FAILED }
                    }
                    result
                } finally {
                    bridge?.clearActiveTurnAndJoin()
                }
            }
        } finally {
            if (!entered && view != null && cli.agyRevision !in manager.mountedRevisions(id)) {
                manager.history.releaseView(id, view)
            }
        }
    }
}

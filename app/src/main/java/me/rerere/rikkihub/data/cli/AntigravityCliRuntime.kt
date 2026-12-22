package me.rerere.rikkihub.data.cli

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.CliEffortOption
import me.rerere.ai.provider.CliModelInfo
import me.rerere.ai.provider.CliVision
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting.AntigravityCli
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceSafeDelete
import me.rerere.workspace.WorkspaceShellStatus
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

internal class CliTaskFiles(private val root: File) {
    private val active = mutableSetOf<File>()

    @Synchronized
    fun sweep() {
        root.listFiles()?.filter { it.name.startsWith("task-") && it !in active }
            ?.forEach { WorkspaceSafeDelete.deleteTreeNoFollow(it) }
    }

    @Synchronized
    fun create(): File {
        root.mkdirs()
        return Files.createTempDirectory(root.toPath(), "task-").toFile().also { active.add(it) }
    }

    @Synchronized
    fun release(dir: File) {
        if (active.remove(dir)) WorkspaceSafeDelete.deleteTreeNoFollow(dir)
    }
}

@kotlinx.serialization.Serializable
data class CliHost(
    val id: String, val installed: Boolean, val hasLogin: Boolean,
    val name: String = id, val isShared: Boolean = id == WorkspaceRuntimeIds.SHARED_CLI_HOST_ID,
    val ready: Boolean = true,
)

internal fun clearCliSession(profile: File, sessionId: String): Boolean {
    if (sessionId.isBlank() || sessionId in setOf(".", "..") || '/' in sessionId || '\\' in sessionId) return false
    val data = File(profile, "antigravity-cli")
    val conversations = File(data, "conversations")
    val brain = File(data, "brain")
    if (listOf(profile, data, conversations, brain).any { Files.isSymbolicLink(it.toPath()) }) return false
    val files = conversations.listFiles()
    if (files == null && conversations.exists()) return false
    return files.orEmpty().filter { it.name.startsWith(sessionId) }.all { WorkspaceSafeDelete.deleteTreeNoFollow(it) } &&
        WorkspaceSafeDelete.deleteTreeNoFollow(File(brain, sessionId))
}

internal fun chooseCliHost(hosts: List<CliHost>, restored: Boolean): String? {
    if (restored) return hosts.filter { it.installed }.singleOrNull()?.id
    val shared = hosts.firstOrNull { it.id == WorkspaceRuntimeIds.SHARED_CLI_HOST_ID }
    return shared?.takeIf { it.installed && it.hasLogin }?.id
        ?: hosts.firstOrNull { it != shared && it.installed }?.id ?: shared?.id ?: hosts.singleOrNull()?.id
}

internal fun AntigravityCli.withCatalog(discovered: Map<String, Pair<String, CliModelInfo>>): AntigravityCli {
    val old = models.associateBy { it.modelId }
    val ids = old.keys + discovered.keys
    val available = ids.associateWith { id ->
        discovered[id]?.second?.copy(unavailableReason = null)
            ?: catalog[id]?.copy(unavailableReason = null)
            ?: CliModelInfo(toolHandoff = true)
    }
    return copy(
        refreshError = null,
        catalog = available,
        models = ids.map { id ->
            val info = available.getValue(id)
            val previous = old[id]
            Model(
                id = previous?.id ?: Uuid.random(),
                modelId = id,
                displayName = previous?.displayName ?: discovered.getValue(id).first.ifBlank { id },
                inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
                abilities = buildList {
                    if (info.efforts.isNotEmpty()) add(ModelAbility.REASONING)
                    add(ModelAbility.TOOL)
                },
            )
        },
    )
}

internal val AcpRuntimeInfo.cliModels: List<AcpChoice>
    get() = configOptions.firstOrNull { it.category == "model" || it.id == "model" }?.options
        ?.takeIf { it.isNotEmpty() } ?: models

internal fun AcpAgentInfo.canHandoff(hooks: Set<String>) =
    mcpHttp && hooks.containsAll(setOf("PreToolUse", "PostToolUse", "PreInvocation", "Stop"))

private val AcpRuntimeInfo.thought get() = configOptions.firstOrNull { it.category == "thought_level" || it.id == "thought_level" }

internal suspend fun AcpSession.Channel.selectCliModel(id: String, effort: String?): AcpConfigOption? {
    val original = runtime.value
    val model = original.configOptions.firstOrNull { it.category == "model" || it.id == "model" }
    if (model == null) {
        if (original.currentModelId != id) setModel(id)
    } else if (model.currentValue != id) setConfigOption(model.id, id)
    val selected = runtime.value
    if (effort != null) {
        val option = selected.thought
        if (option == null) setConfigOption("thought_level", effort)
        else if (option.currentValue != effort) setConfigOption(option.id, effort)
    }
    val actual = runtime.value
    val actualModel = actual.configOptions.firstOrNull { it.category == "model" || it.id == "model" }?.currentValue
        ?: actual.currentModelId
    check(actualModel == id && (effort == null || actual.thought?.currentValue == effort)) { "CLI 未确认型号或思考档位" }
    return actual.thought
}

internal fun Settings.cliProvider() = providers.filterIsInstance<AntigravityCli>().single { it.id == AntigravityCli.ID }

class AntigravityCliRuntime(
    context: Context,
    private val settings: SettingsStore,
    private val workspaces: WorkspaceRepository,
    private val manager: AcpSessionManager,
    private val scope: AppScope,
) {
    val queue = AntigravityCliQueue()
    internal val longTextCache = me.rerere.rikkihub.data.ai.LongTextCache(File(context.cacheDir, "cli-longtext"))

    suspend fun discardLongText(taskId: String, owner: String = "") = withContext(Dispatchers.IO) {
        longTextCache.discard(taskId, owner)
    }

    suspend fun pendingLongText(owner: String = "") = withContext(Dispatchers.IO) { longTextCache.pending(owner) }
    private val files = CliTaskFiles(File(context.noBackupFilesDir.canonicalFile, "antigravity-provider"))
    private val refreshLock = Mutex()
    private val probing = MutableStateFlow(false)
    val refreshing = probing.asStateFlow()
    private val leases = Mutex()
    private var resident: Side? = null
    private var idle: Job? = null

    private data class Key(val host: String?, val generation: String?, val revision: String?, val agent: CliAgent?)
    private fun AntigravityCli.key(agent: CliAgent?) = Key(hostId, generation, sourceRevision, agent)
    private class Side(
        val key: Key, val task: File, val live: AcpSessionManager.Live, val hooks: Set<String>,
        var users: Int = 0,
    )

    init {
        scope.launch(Dispatchers.IO) {
            try {
                manager.background.collect { leases.withLock { resident?.takeIf { it.users == 0 }?.let(::scheduleIdle) } }
            } finally {
                withContext(NonCancellable) { leases.withLock { detach() } }
            }
        }
        scope.launch(Dispatchers.IO) {
            settings.settingsFlow.map {
                if (it.init) null else it.cliProvider().key(CliAgent.find(it, CliAgent.AGY))
            }.distinctUntilChanged().collect {
                leases.withLock {
                    val snapshot = settings.settingsFlow.value
                    if (!snapshot.init && resident?.key != snapshot.cliProvider().key(CliAgent.find(snapshot, CliAgent.AGY))) {
                        detach()
                    }
                }
            }
        }
        scope.launch(Dispatchers.IO) {
            files.sweep()
            launch {
                while (true) {
                    longTextCache.sweep()
                    delay(3_600_000L)
                }
            }
            val initial = settings.settingsFlow.first { !it.init }.cliProvider()
            if (initial.hostId == null && (initial.enabled || initial.needsBinding)) {
                try {
                    ensureCatalogIfNeeded()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // The group keeps the last catalogue and exposes the failure for an explicit retry.
                }
            }
        }
    }

    suspend fun hosts(): List<CliHost> = withContext(Dispatchers.IO) {
        val shared = WorkspaceRuntimeIds.SHARED_CLI_HOST_ID
        val names = mapOf(shared to "共享 Linux") + workspaces.list().filter {
            !it.remoteEnabled && !it.isSharedRuntime
        }.associate { it.id to it.name }
        names.map { (id, name) ->
            val login = workspaces.localLinuxDir(id)?.let {
                File(AgyProfileStore.cliDataDir(it), "antigravity-oauth-token").isFile
            } == true
            CliHost(id, workspaces.hasInstalledAgy(id), login, name, id == shared,
                workspaces.resolveSharedCliWorkspaceId(id) == id)
        }
    }

    suspend fun ensureCatalogIfNeeded(): AntigravityCli = withContext(Dispatchers.IO) {
        refreshLock.withLock {
            val current = settings.settingsFlow.first { !it.init }.cliProvider()
            if (current.models.isEmpty() || current.needsBinding) probe(null)
            else current
        }
    }

    private suspend fun publish(change: (AntigravityCli) -> AntigravityCli): AntigravityCli {
        settings.update { current ->
            current.copy(providers = current.providers.map {
                if (it is AntigravityCli && it.id == AntigravityCli.ID) change(it) else it
            })
        }
        return (settings.settingsFlow.value.takeUnless { it.init } ?: settings.settingsFlow.first { !it.init }).cliProvider()
    }

    suspend fun refresh(hostId: String? = null): AntigravityCli = withContext(Dispatchers.IO) {
        refreshLock.withLock { probe(hostId) }
    }

    private suspend fun probe(hostId: String?): AntigravityCli {
        probing.value = true
        try {
            val snapshot = settings.settingsFlow.first { !it.init }
            val original = snapshot.cliProvider()
            val agent = checkNotNull(CliAgent.find(snapshot, CliAgent.AGY))
            val host = hostId ?: original.hostId ?: chooseCliHost(
                hosts().filter { it.ready }.map { host ->
                    if (agent.envVars.any { it.name == "GEMINI_API_KEY" && it.value.isNotBlank() }) host.copy(hasLogin = true)
                    else host
                }, original.needsBinding,
            ) ?: return original
            if (host == WorkspaceRuntimeIds.SHARED_CLI_HOST_ID) {
                workspaces.sharedRuntimeManager()?.takeIf { it.isSharedReady() }?.ensureSharedCliDirs()
            }
            if (workspaces.resolveSharedCliWorkspaceId(host) != host) {
                if (host == original.hostId) publish { it.copy(refreshError = "本机 CLI 环境未就绪") }
                throw CliSourceException("本机 CLI 环境未就绪")
            }
            val generation = generation(host)
            val sameSource = host == original.hostId && generation == original.generation
            val existingRevision = original.sourceRevision
            val sameRevision = sameSource && existingRevision != null
            val revision = if (sameRevision) existingRevision else Uuid.random().toString()
            val candidate = original.copy(
                hostId = host,
                generation = generation,
                sourceRevision = revision,
                needsBinding = false,
                refreshError = null,
                catalog = if (sameSource) original.catalog else emptyMap(),
            )
            if ((host == original.hostId || original.hostId == null) && original.refreshError != null) {
                publish {
                    if (it.sourceRevision == original.sourceRevision) it.copy(refreshError = null) else it
                }
            }
            try {
                if (!workspaces.hasInstalledAgy(host)) throw CliSourceException("尚未安装 Antigravity CLI")
                var probeSide: Side? = null
                var probeClean = false
                try {
                    val result = withTimeoutOrNull(AcpSessionManager.PROBE_TIMEOUT_MS) {
                        queue.run(null, true) { started ->
                            if (sameRevision) {
                                process(candidate, agent) { session, _, hooks -> discoverModels(session, hooks, started) }
                            } else {
                                val side = start(candidate, agent)
                                probeSide = side
                                val turn = Turn(side.live.session)
                                try {
                                    manager.withSideOperation(side.live) {
                                        currentCoroutineContext().ensureActive()
                                        turn.discoverModels(side.live.session, side.hooks, started)
                                    }
                                } finally {
                                    withContext(NonCancellable) {
                                        val channel = turn.channel
                                        probeClean = channel != null && runCatching {
                                            val open = channel.isOpen
                                            withTimeoutOrNull(3_000L) { channel.close() } != null && open &&
                                                clearCliSession(File(side.task, "profile"), channel.sessionId)
                                        }.getOrDefault(false)
                                    }
                                }
                            }
                        }
                    } ?: throw CliSourceException("本机 CLI 启动超时")
                    val published = publish {
                        val matchesOriginal = it.hostId == original.hostId &&
                            it.generation == original.generation &&
                            it.sourceRevision == original.sourceRevision
                        if (!matchesOriginal) it
                        else it.copy(
                            hostId = host,
                            generation = generation,
                            sourceRevision = revision,
                            needsBinding = false,
                            catalog = if (host == it.hostId && generation == it.generation) it.catalog else emptyMap(),
                        ).withCatalog(result)
                    }
                    probeSide?.let { side ->
                        probeSide = null
                        withContext(NonCancellable) {
                            leases.withLock {
                                val latest = settings.settingsFlow.value
                                val tmp = File(side.task, "profile/tmp")
                                val canReuse = !latest.init &&
                                    latest.cliProvider().key(CliAgent.find(latest, CliAgent.AGY)) == side.key &&
                                    probeClean && manager.isSideAlive(side.live) &&
                                    Files.isDirectory(tmp.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
                                    WorkspaceSafeDelete.cleanDirectoryContentsNoFollow(tmp)
                                if (canReuse) {
                                    detach()
                                    resident = side
                                    scheduleIdle(side)
                                } else {
                                    retire(side)
                                }
                            }
                        }
                    }
                    return published
                } finally {
                    probeSide?.let { side ->
                        withContext(NonCancellable) { retire(side) }
                    }
                }
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                val message = when (failure) {
                    is CliSourceException -> failure.message!!
                    is CliHookDependencyMissingException -> "请先安装 curl"
                    is AcpException -> if (failure.code == -32000) "请登录 Antigravity CLI" else "请检查本机 CLI 登录并刷新"
                    else -> "请检查本机 CLI 环境并刷新"
                }
                withContext(NonCancellable) {
                    if (host == original.hostId || original.hostId == null) {
                        publish {
                            if (it.sourceRevision == original.sourceRevision) it.copy(refreshError = message) else it
                        }
                    }
                }
                throw CliSourceException(message)
            }
        } finally {
            probing.value = false
        }
    }

    private suspend fun Turn.discoverModels(
        session: AcpSession,
        hooks: Set<String>,
        started: () -> Unit,
    ): Map<String, Pair<String, CliModelInfo>> {
        val channel = open(null, JsonArray(emptyList()))
        started()
        val choices = channel.runtime.value.cliModels.distinctBy { it.id }
        check(choices.isNotEmpty())
        val handoff = session.agent.canHandoff(hooks)
        return choices.associate { choice ->
            val option = channel.selectCliModel(choice.id, null)
            choice.id to (choice.name to CliModelInfo(
                efforts = option?.options.orEmpty().map { CliEffortOption(it.id, it.name) },
                defaultEffortId = option?.currentValue,
                vision = if (session.agent.imagePrompts) CliVision.UNKNOWN else CliVision.UNSUPPORTED,
                toolHandoff = handoff,
            ))
        }
    }

    private suspend fun generation(host: String): String? {
        workspaces.cliHostGeneration(host)?.let { return it }
        val root = workspaces.localLinuxDir(host) ?: return null
        val key = runCatching {
            Files.readAttributes(root.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java).fileKey()
        }.getOrNull()
        return (key ?: root.canonicalPath).toString()
    }

    internal suspend fun requireCurrent(source: AntigravityCli): CliAgent {
        val snapshot = settings.settingsFlow.value.takeUnless { it.init } ?: settings.settingsFlow.first { !it.init }
        val live = snapshot.cliProvider()
        val host = source.hostId
        if (host == null || host != live.hostId || source.sourceRevision == null || source.sourceRevision != live.sourceRevision ||
            source.generation != generation(host) || workspaces.resolveSharedCliWorkspaceId(host) != host
        ) throw CliSourceException("本机 CLI 环境已变更，请刷新并重新发送")
        return checkNotNull(CliAgent.find(snapshot, CliAgent.AGY))
    }

    internal class Turn(private val session: AcpSession) {
        var channel: AcpSession.Channel? = null
            private set

        suspend fun open(meta: JsonObject?, servers: JsonArray): AcpSession.Channel =
            session.open(null, CWD, meta, servers).channel.also { channel = it }
    }

    internal suspend fun <T> process(
        source: AntigravityCli,
        agent: CliAgent,
        sensitiveContent: Boolean = false,
        block: suspend Turn.(AcpSession, AcpLocalBridge, Set<String>) -> T,
    ): T {
        val key = source.key(agent)
        val side = if (sensitiveContent) {
            check(agent == requireCurrent(source)) { "本机 CLI 登录配置已变更" }
            start(source, agent)
        } else leases.withLock {
            check(agent == requireCurrent(source)) { "本机 CLI 登录配置已变更" }
            idle?.cancel()
            resident?.let { if (it.key != key || !manager.isSideAlive(it.live)) detach() }
            (resident ?: start(source, agent).also { resident = it }).also { it.users++ }
        }
        val turn = Turn(side.live.session)
        try {
            return manager.withSideOperation(side.live) {
                currentCoroutineContext().ensureActive()
                turn.block(side.live.session, checkNotNull(side.live.bridge), side.hooks)
            }
        } finally {
            withContext(NonCancellable) {
                val channel = turn.channel
                val clean = channel != null && runCatching {
                    val open = channel.isOpen
                    withTimeoutOrNull(3_000L) { channel.close() } != null && open &&
                        clearCliSession(File(side.task, "profile"), channel.sessionId)
                }.getOrDefault(false)
                if (sensitiveContent) retire(side)
                else leases.withLock {
                    // TMPDIR belongs to the process. A concurrent channel may still be writing to it.
                    val last = --side.users == 0
                    val tmp = File(side.task, "profile/tmp")
                    if (resident === side && (!clean || !manager.isSideAlive(side.live) ||
                        last && (!Files.isDirectory(tmp.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) ||
                            !WorkspaceSafeDelete.cleanDirectoryContentsNoFollow(tmp)))
                    ) resident = null
                    if (last) {
                        if (resident === side) scheduleIdle(side) else retire(side)
                    }
                }
            }
        }
    }

    private fun scheduleIdle(side: Side) {
        idle?.cancel()
        idle = scope.launch(Dispatchers.IO) {
            delay(if (manager.background.value) AcpSessionManager.BACKGROUND_IDLE_TIMEOUT_MS else AcpSessionManager.IDLE_TIMEOUT_MS)
            leases.withLock { if (resident === side && side.users == 0) detach() }
        }
    }

    private suspend fun detach() {
        val old = resident ?: return
        resident = null
        if (old.users == 0) retire(old)
    }

    private suspend fun retire(side: Side) = withContext(NonCancellable) {
        try {
            manager.retireSide(side.live)
        } finally {
            files.release(side.task)
        }
    }

    private suspend fun start(source: AntigravityCli, agent: CliAgent): Side {
        val task = files.create()
        try {
            val profile = File(task, "profile").apply { mkdirs() }
            val workspace = File(task, "workspace").apply { mkdirs() }
            File(profile, "antigravity-cli").mkdirs()
            File(profile, "tmp").mkdirs()
            val markdown = AgyProfileStore.renderAgentMarkdown(
                AGENT, "RikkiHub model request", true, false, "inherit", emptyList(), false, null,
                "Use only the tools explicitly provided for this request. Never perform platform actions.",
                excludeDefaultComponents = true,
            )
            AgyProfileStore.writeConfig(profile, mapOf("$AGENT.md" to markdown),
                AgyProfileStore.renderExcludeJson(emptyList()), AgyProfileStore.renderExcludeJson(emptyList()))
            val script = File(profile, "config/hooks/guard.sh")
            script.writeText(script.readText().replace("/tmp/", "$GUEST/tmp/"))
            val launch = CliLaunch(
                Uuid.random(), agent, checkNotNull(source.hostId), null, CWD, null,
                agyProfileMountSource = profile, agyAgentName = AGENT, useLocalBridge = true,
                usesSharedWorkspace = true, mountConversationFolders = false, explicitWorkspaceDir = workspace,
                setupScript = SETUP,
            )
            val live = manager.startSide(launch)
            try {
                val bridge = checkNotNull(live.bridge)
                // Check the authenticated guest-to-host path even on runtimes without a SessionStart event.
                val hooks = if (File(profile, "hook-ready").isFile) {
                    val configuration = Json.parseToJsonElement(File(profile, "config/hooks.json").readText()) as JsonObject
                    configuration.obj("rikkihub-guard")!!.keys
                } else emptySet()
                bridge.updateTurnContext(ActiveTurnContext(allowExecution = false))
                return Side(source.key(agent), task, live, hooks)
            } catch (failure: Throwable) {
                withContext(NonCancellable) { manager.retireSide(live) }
                throw failure
            }
        } catch (failure: Throwable) {
            files.release(task)
            throw failure
        }
    }

    internal companion object {
        const val CWD = WorkspaceManager.ROOTFS_WORKSPACE_DIR
        const val AGENT = "rikkihub-model"
        private const val GUEST = AgyProfileStore.GUEST_DIR
        private val SETUP = """
            umask 077
            export TMPDIR='$GUEST/tmp' XDG_CACHE_HOME='$GUEST/cache' XDG_STATE_HOME='$GUEST/state'
            mkdir -p '$GUEST/home' || exit 1
            export PATH="/root/.local/bin:${'$'}PATH"
            export HOME='$GUEST/home'
            if printf '%s' '{"hookEventName":"RikkiHubProviderCheck"}' |
                /bin/sh '$GUEST/config/hooks/guard.sh' RikkiHubProviderCheck | grep -q '"verified":true'; then
                touch '$GUEST/hook-ready'
            fi
            src='${AgyProfileStore.CONTAINER_ANTIGRAVITY_CLI_DIR}'
            dst='$GUEST/antigravity-cli'
            for name in antigravity-oauth-token settings.json; do
                if [ -f "${'$'}src/${'$'}name" ] && [ ! -L "${'$'}src/${'$'}name" ]; then cp "${'$'}src/${'$'}name" "${'$'}dst/" || exit 1; fi
            done
        """.trimIndent()
    }
}

class CliSourceException(message: String) : IllegalStateException(message)

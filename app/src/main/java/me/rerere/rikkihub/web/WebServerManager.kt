package me.rerere.rikkihub.web

import android.content.Context
import android.util.Log
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.netty.NettyApplicationEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.ai.TranslationHandler
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.FavoriteRepository
import me.rerere.rikkihub.data.repository.FolderRepository
import me.rerere.rikkihub.data.repository.MemoryRepository
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.web.routes.WebWorkspaceTerminalManager
import me.rerere.rikkihub.web.tls.AndroidTlsMaterial
import java.net.ServerSocket

private const val TAG = "WebServerManager"
private const val HOST_ALL_INTERFACES = "0.0.0.0"
private const val HOST_LOOPBACK = "127.0.0.1"

data class WebServerState(
    val isRunning: Boolean = false,
    val isLoading: Boolean = false,
    val port: Int = 8080,
    val serviceName: String = DEFAULT_SERVICE_NAME,
    val localhostOnly: Boolean = false,
    val hostname: String? = null,
    val address: String? = null,
    val error: String? = null,
    val certificateFingerprint: String? = null,
    val certificateFilePath: String? = null,
    val secure: Boolean = false,
)

internal data class StartedWebEngine(
    val secure: Boolean,
    val certificateFingerprint: String? = null,
    val certificateFilePath: String? = null,
    val stop: suspend () -> Unit,
)

internal class WebServerRuntimeController(
    private val scope: CoroutineScope,
    mdnsEnabledFlow: Flow<Boolean>,
    private val currentMdnsEnabled: () -> Boolean,
    private val resolveLanAddress: suspend () -> String?,
    private val registerMdns: suspend (
        port: Int,
        serviceName: String,
        onRegistered: (RegisteredServiceInfo) -> Unit,
    ) -> Unit,
    private val unregisterMdns: suspend () -> Unit,
    private val startEngine: suspend (
        host: String,
        port: Int,
        serviceName: String,
    ) -> StartedWebEngine?,
    private val rotateTls: suspend () -> Unit = {},
) {
    private var runningEngine: StartedWebEngine? = null
    private var mdnsRegistered: Boolean = false

    // Serializes start/stop/restart/mDNS toggle so concurrent calls can never leave
    // two engines running or leak a late JmDNS / MulticastLock after stop.
    private val serverMutex = Mutex()

    private val _state = MutableStateFlow(WebServerState())
    val state: StateFlow<WebServerState> = _state.asStateFlow()

    init {
        scope.launch {
            mdnsEnabledFlow
                .distinctUntilChanged()
                .collect { enabled ->
                    serverMutex.withLock {
                        val current = _state.value
                        if (runningEngine == null || !current.isRunning || current.localhostOnly) {
                            return@withLock
                        }
                        if (enabled) {
                            if (!mdnsRegistered) {
                                registerMdnsLocked(port = current.port, serviceName = current.serviceName)
                            }
                        } else {
                            unregisterMdnsLocked(clearHostname = true)
                        }
                    }
                }
        }
    }

    fun start(
        port: Int = 8080,
        serviceName: String = DEFAULT_SERVICE_NAME,
        localhostOnly: Boolean = false,
    ) {
        scope.launch {
            serverMutex.withLock {
                startLocked(port, serviceName, localhostOnly)
            }
        }
    }

    private suspend fun startLocked(
        port: Int,
        serviceName: String,
        localhostOnly: Boolean,
    ) {
        if (runningEngine != null) {
            Log.w(TAG, "Server already running")
            return
        }

        // 仅本机模式绑定回环地址
        val host = if (localhostOnly) HOST_LOOPBACK else HOST_ALL_INTERFACES
        val baseState = WebServerState(
            port = port,
            serviceName = serviceName,
            localhostOnly = localhostOnly,
        )
        try {
            _state.value = _state.value.copy(isLoading = true)
            Log.i(TAG, "Starting web server on $host:$port")
            val started = startEngine(host, port, serviceName)
            if (started == null) {
                Log.w(TAG, "Port $port is already in use")
                _state.value = baseState.copy(error = "Port $port is already in use")
                return
            }
            runningEngine = started

            val lanAddress = if (!localhostOnly) {
                runCatching { resolveLanAddress() }.getOrNull()
            } else {
                null
            }
            _state.value = baseState.copy(
                isRunning = true,
                address = lanAddress,
                secure = started.secure,
                certificateFingerprint = started.certificateFingerprint,
                certificateFilePath = started.certificateFilePath,
            )

            if (!localhostOnly && currentMdnsEnabled()) {
                registerMdnsLocked(port = port, serviceName = serviceName)
            }
            Log.i(TAG, "Web server started successfully on $host:$port")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start web server", e)
            _state.value = baseState.copy(error = e.message)
        }
    }

    private suspend fun registerMdnsLocked(port: Int, serviceName: String) {
        runCatching {
            registerMdns(port, serviceName) { info ->
                mdnsRegistered = true
                if (runningEngine != null && _state.value.isRunning && _state.value.port == port) {
                    _state.value = _state.value.copy(
                        serviceName = info.serviceName,
                        hostname = info.hostname,
                        address = info.address.hostAddress ?: _state.value.address,
                    )
                }
            }
        }.onFailure {
            if (it is CancellationException) throw it
            Log.w(TAG, "NSD register failed", it)
        }
    }

    private suspend fun unregisterMdnsLocked(clearHostname: Boolean) {
        val shouldUnregister = mdnsRegistered || _state.value.hostname != null
        mdnsRegistered = false
        if (clearHostname && _state.value.hostname != null) {
            _state.value = _state.value.copy(hostname = null)
        }
        if (shouldUnregister) {
            runCatching {
                unregisterMdns()
            }.onFailure {
                if (it is CancellationException) throw it
                Log.w(TAG, "NSD unregister failed", it)
            }
        }
    }

    fun reportError(message: String) {
        _state.value = _state.value.copy(isRunning = false, isLoading = false, error = message)
    }

    fun stop() {
        _state.value =
            _state.value.copy(isRunning = false, isLoading = true, hostname = null, address = null, error = null)
        scope.launch {
            serverMutex.withLock {
                stopLocked()
            }
        }
    }

    private suspend fun stopLocked() {
        try {
            Log.i(TAG, "Stopping web server")
            val engine = runningEngine
            runningEngine = null
            engine?.stop?.invoke()
            mdnsRegistered = false
            runCatching {
                unregisterMdns()
            }.onFailure {
                if (it is CancellationException) throw it
                Log.w(TAG, "NSD unregister failed", it)
            }
            _state.value = _state.value.copy(isLoading = false)
            Log.i(TAG, "Web server stopped")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to stop web server", e)
            _state.value = _state.value.copy(isLoading = false, error = e.message)
        }
    }

    /**
     * Serial restart: the stop must finish before the start binds the port,
     * otherwise the new engine fails with "port already in use".
     */
    fun restart(
        port: Int = _state.value.port,
        serviceName: String = _state.value.serviceName,
        localhostOnly: Boolean = _state.value.localhostOnly,
    ) {
        _state.value =
            _state.value.copy(isRunning = false, isLoading = true, hostname = null, address = null, error = null)
        scope.launch {
            serverMutex.withLock {
                stopLocked()
                startLocked(port, serviceName, localhostOnly)
            }
        }
    }

    /** Rotation stops old TLS keys/sessions before generating the replacement trust root. */
    fun rotateCertificate(expectedFingerprint: String) {
        scope.launch {
            serverMutex.withLock {
                val old = _state.value
                if (old.certificateFingerprint != expectedFingerprint) return@withLock
                stopLocked()
                rotateTls()
                if (old.isRunning) startLocked(old.port, old.serviceName, old.localhostOnly)
            }
        }
    }
}

class WebServerManager(
    private val context: Context,
    private val appScope: AppScope,
    private val chatService: ChatService,
    private val conversationRepo: ConversationRepository,
    private val folderRepo: FolderRepository,
    private val settingsStore: SettingsStore,
    private val filesManager: FilesManager,
    private val memoryRepo: MemoryRepository,
    private val providerManager: ProviderManager,
    private val workspaceRepository: WorkspaceRepository,
    private val terminalManager: WebWorkspaceTerminalManager,
    private val favoriteRepo: FavoriteRepository,
    private val translationHandler: TranslationHandler,
    private val deviceService: me.rerere.rikkihub.data.workspace.WorkspaceDeviceDirectoryService? = null,
    private val deviceStorage: me.rerere.rikkihub.data.workspace.WorkspaceDeviceStorage? = null,
    private val subagentPresetRepository: me.rerere.rikkihub.data.repository.SubagentPresetRepository? = null,
    private val skillManager: me.rerere.rikkihub.data.files.SkillManager? = null,
    private val rootfsInstallService: me.rerere.rikkihub.data.workspace.WorkspaceRootfsInstallService? = null,
    private val fontDownloadService: me.rerere.rikkihub.data.fonts.FontDownloadService? = null,
    private val translationHistoryRepo: me.rerere.rikkihub.data.repository.TranslationHistoryRepository? = null,
    private val memoryScheduler: me.rerere.rikkihub.data.ai.MemoryConsolidationScheduler? = null,
    private val tavernRuntime: me.rerere.rikkihub.data.ai.tavern.TavernRuntime? = null,
    private val characterRepository: me.rerere.rikkihub.data.repository.CharacterRepository? = null,
    private val characterService: me.rerere.rikkihub.data.character.CharacterService? = null,
    private val usageStats: me.rerere.rikkihub.web.routes.WebUsageStats? = null,
    private val fileManager: me.rerere.rikkihub.data.files.FileManagerService? = null,
    private val remoteService: me.rerere.rikkihub.data.workspace.WorkspaceRemoteService? = null,
    private val acpSessionManager: me.rerere.rikkihub.data.cli.AcpSessionManager? = null,
    private val envSetupService: me.rerere.rikkihub.data.workspace.WorkspaceEnvSetupService? = null,
    private val localConversion: me.rerere.rikkihub.data.workspace.WorkspaceLocalConversion? = null,
    private val lanSync: me.rerere.rikkihub.data.lansync.LanSyncManager? = null,
    private val codexOAuth: me.rerere.rikkihub.data.codex.CodexOAuthManager? = null,
    private val modelsDevUpdater: me.rerere.rikkihub.data.ai.ModelsDevUpdater? = null,
    private val boardServices: me.rerere.rikkihub.web.routes.WebBoardServices? = null,
    private val boardMediaGenCoordinator: me.rerere.rikkihub.data.board.BoardMediaGenCoordinator? = null,
    private val boardChanges: Flow<Unit>? = null,
    private val draftHandoffs: me.rerere.rikkihub.data.repository.DraftHandoffStore? = null,
    private val creatorSkill: me.rerere.rikkihub.data.creator.CreatorSkillService? = null,
    private val distillServices: me.rerere.rikkihub.web.routes.WebDistillServices? = null,
    private val sandboxService: me.rerere.rikkihub.data.workspace.WorkspaceSandboxService? = null,
    private val backgroundShellManager: me.rerere.rikkihub.service.BackgroundShellManager? = null,
) {
    companion object {
        @Volatile
        internal var hasCreatedInstance: Boolean = false
            private set
    }

    private val tlsMaterial = AndroidTlsMaterial(context)
    private val nsdRegistrar = NsdServiceRegistrar(context)

    private val controller = WebServerRuntimeController(
        scope = appScope,
        mdnsEnabledFlow = settingsStore.settingsFlow.map { it.webServerMdnsEnabled },
        currentMdnsEnabled = { settingsStore.settingsFlow.value.webServerMdnsEnabled },
        resolveLanAddress = {
            withContext(Dispatchers.IO) {
                nsdRegistrar.resolveLanIpv4Address()?.hostAddress
            }
        },
        registerMdns = { port, serviceName, onRegistered ->
            nsdRegistrar.register(
                port = port,
                serviceName = serviceName,
                onRegistered = onRegistered,
            )
        },
        unregisterMdns = {
            nsdRegistrar.unregister()
        },
        startEngine = { host, port, serviceName ->
            // embeddedServer + engine start block; keep them off the main thread.
            val https = settingsStore.settingsFlow.value.webServerHttpsEnabled
            var material: AndroidTlsMaterial.Material? = null
            val started: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>? =
                withContext(Dispatchers.IO) {
                    if (!isPortAvailable(port)) {
                        null
                    } else {
                        if (https) material = tlsMaterial.load(serviceName)
                        startWebServer(port = port, host = host, tls = material?.config) {
                            configureWebApi(
                                context,
                                chatService,
                                conversationRepo,
                                folderRepo,
                                settingsStore,
                                filesManager,
                                memoryRepo,
                                providerManager,
                                workspaceRepository,
                                terminalManager,
                                favoriteRepo,
                                translationHandler,
                                deviceService = deviceService,
                                deviceStorage = deviceStorage,
                                subagentPresetRepository = subagentPresetRepository,
                                skillManager = skillManager,
                                rootfsInstallService = rootfsInstallService,
                                fontDownloadService = fontDownloadService,
                                translationHistoryRepo = translationHistoryRepo,
                                memoryScheduler = memoryScheduler,
                                tavernRuntime = tavernRuntime,
                                characterRepository = characterRepository,
                                characterService = characterService,
                                usageStats = usageStats,
                                fileManager = fileManager,
                                remoteService = remoteService,
                                acpSessionManager = acpSessionManager,
                                envSetupService = envSetupService,
                                localConversion = localConversion,
                                lanSync = lanSync,
                                modelsDevUpdater = modelsDevUpdater,
                                codexOAuth = codexOAuth,
                                boardServices = boardServices,
                                boardMediaGenCoordinator = boardMediaGenCoordinator,
                                boardChanges = boardChanges,
                                draftHandoffs = draftHandoffs,
                                creatorSkill = creatorSkill,
                                distillServices = distillServices,
                                sandboxService = sandboxService,
                                backgroundShellManager = backgroundShellManager,
                            )
                        }.start(wait = false)
                    }
                }
            if (started == null) {
                null
            } else {
                StartedWebEngine(
                    secure = https,
                    certificateFingerprint = material?.fingerprint,
                    certificateFilePath = material?.certificateFile?.absolutePath,
                    stop = {
                        // 先关终端会话, 让 PTY 在 server 停止前完成清理。
                        // pty.close() 内有 SIGKILL 宽限 sleep, server.stop 也会阻塞至优雅期结束,
                        // 都放到 IO 线程, 不占主线程。
                        withContext(Dispatchers.IO) {
                            runCatching { terminalManager.closeAll() }
                            started.stop(1000, 2000)
                        }
                    },
                )
            }
        },
        rotateTls = {
            withContext(Dispatchers.IO) { tlsMaterial.rotate() }
        },
    )

    init {
        hasCreatedInstance = true
    }

    val state: StateFlow<WebServerState>
        get() = controller.state

    fun start(
        port: Int = 8080,
        serviceName: String = DEFAULT_SERVICE_NAME,
        localhostOnly: Boolean = false,
    ) = controller.start(port, serviceName, localhostOnly)

    fun reportError(message: String) = controller.reportError(message)

    fun stop() = controller.stop()

    fun restart(
        port: Int = state.value.port,
        serviceName: String = state.value.serviceName,
        localhostOnly: Boolean = state.value.localhostOnly,
    ) = controller.restart(port, serviceName, localhostOnly)

    fun rotateCertificate(expectedFingerprint: String) =
        controller.rotateCertificate(expectedFingerprint)

    private fun isPortAvailable(port: Int): Boolean {
        return try {
            ServerSocket(port).use { true }
        } catch (e: Exception) {
            false
        }
    }
}

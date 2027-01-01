package me.rerere.rikkihub.web

import android.content.Context
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkihub.data.ai.ModelsDevUpdater
import me.rerere.rikkihub.data.ai.TranslationHandler
import me.rerere.rikkihub.data.creator.CreatorSkillService
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.FavoriteRepository
import me.rerere.rikkihub.data.repository.FolderRepository
import me.rerere.rikkihub.data.repository.MemoryRepository
import me.rerere.rikkihub.data.repository.SubagentPresetRepository
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceDeviceDirectoryService
import me.rerere.rikkihub.data.workspace.WorkspaceDeviceStorage
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.routes.aiIconRoutes
import me.rerere.rikkihub.web.routes.assetsRoutes
import me.rerere.rikkihub.web.routes.boardRoutes
import me.rerere.rikkihub.web.routes.boardRuntimePublicRoutes
import me.rerere.rikkihub.web.routes.conversationRoutes
import me.rerere.rikkihub.web.routes.draftHandoffRoutes
import me.rerere.rikkihub.web.routes.eventsRoutes
import me.rerere.rikkihub.web.routes.filesRoutes
import me.rerere.rikkihub.web.routes.folderRoutes
import me.rerere.rikkihub.web.routes.WebWorkspaceTerminalManager
import me.rerere.rikkihub.web.routes.installWebSettingsRoutes
import me.rerere.rikkihub.web.routes.collaborationRoutes
import me.rerere.rikkihub.web.routes.companionRoutes
import me.rerere.rikkihub.web.routes.settingsRoutes
import me.rerere.rikkihub.web.routes.workspaceAgyGuardRoutes
import java.io.File

/**
 * Configure Web API for the Ktor application.
 * This should be called from app module when starting the web server.
 *
 * Example usage:
 * ```
 * startWebServer(port = 8080) {
 *     configureWebApi(context, chatService, conversationRepo, settingsStore, filesManager)
 * }
 * ```
 */
fun Application.configureWebApi(
    context: Context,
    chatService: ChatService,
    conversationRepo: ConversationRepository,
    folderRepo: FolderRepository,
    settingsStore: SettingsStore,
    filesManager: FilesManager,
    memoryRepo: MemoryRepository,
    providerManager: ProviderManager,
    workspaceRepository: WorkspaceRepository,
    terminalManager: WebWorkspaceTerminalManager,
    favoriteRepo: FavoriteRepository,
    translationHandler: TranslationHandler,
    deviceService: WorkspaceDeviceDirectoryService? = null,
    deviceStorage: WorkspaceDeviceStorage? = null,
    subagentPresetRepository: SubagentPresetRepository? = null,
    skillManager: me.rerere.rikkihub.data.files.SkillManager? = null,
    rootfsInstallService: me.rerere.rikkihub.data.workspace.WorkspaceRootfsInstallService? = null,
    fontDownloadService: me.rerere.rikkihub.data.fonts.FontDownloadService? = null,
    translationHistoryRepo: me.rerere.rikkihub.data.repository.TranslationHistoryRepository? = null,
    memoryScheduler: me.rerere.rikkihub.data.ai.MemoryConsolidationScheduler? = null,
    tavernRuntime: me.rerere.rikkihub.data.ai.tavern.TavernRuntime? = null,
    characterRepository: me.rerere.rikkihub.data.repository.CharacterRepository? = null,
    characterService: me.rerere.rikkihub.data.character.CharacterService? = null,
    usageStats: me.rerere.rikkihub.web.routes.WebUsageStats? = null,
    fileManager: me.rerere.rikkihub.data.files.FileManagerService? = null,
    remoteService: me.rerere.rikkihub.data.workspace.WorkspaceRemoteService? = null,
    // Optional injection point for DI (AppModule); null → per-server instance
    // under filesDir/web-auth (fail-closed default, no external wiring needed).
    webAuthSecurity: WebAuthSecurity? = null,
    acpSessionManager: me.rerere.rikkihub.data.cli.AcpSessionManager? = null,
    envSetupService: me.rerere.rikkihub.data.workspace.WorkspaceEnvSetupService? = null,
    localConversion: me.rerere.rikkihub.data.workspace.WorkspaceLocalConversion? = null,
    lanSync: me.rerere.rikkihub.data.lansync.LanSyncManager? = null,
    modelsDevUpdater: ModelsDevUpdater? = null,
    codexOAuth: me.rerere.rikkihub.data.codex.CodexOAuthManager? = null,
    boardServices: me.rerere.rikkihub.web.routes.WebBoardServices? = null,
    boardMediaGenCoordinator: me.rerere.rikkihub.data.board.BoardMediaGenCoordinator? = null,
    boardChanges: kotlinx.coroutines.flow.Flow<Unit>? = null,
    draftHandoffs: me.rerere.rikkihub.data.repository.DraftHandoffStore? = null,
    creatorSkill: CreatorSkillService? = null,
    distillServices: me.rerere.rikkihub.web.routes.WebDistillServices? = null,
    sandboxService: me.rerere.rikkihub.data.workspace.WorkspaceSandboxService? = null,
    backgroundShellManager: me.rerere.rikkihub.service.BackgroundShellManager? = null,
) {
    install(ContentNegotiation) {
        json(JsonInstant)
    }

    installWebApiStatusPages()

    // Random server secret + session/ticket lifecycle. The access password is
    // verification material only — never the signing key. Lazily created under
    // filesDir/web-auth so DI modules that do not register an explicit instance
    // still get fail-closed behavior.
    val security = webAuthSecurity ?: WebAuthSecurity(File(context.filesDir, "web-auth"))
    val rateLimiter = WebAuthRateLimiter()

    val currentAuthConfig: () -> WebAuthConfig = {
        val current = settingsStore.settingsFlow.value
        WebAuthConfig(
            jwtEnabled = current.webServerJwtEnabled,
            accessPassword = current.webServerAccessPassword,
            requireHttps = current.webServerHttpsEnabled,
        )
    }

    // Authentication is always installed so the JWT provider can be challenged
    // whenever the CURRENT settings allow it. Admission is decided per request
    // (see the gate intercept below): disabling web auth or clearing/changing
    // the access password takes effect immediately for already-running servers
    // and revokes previously-issued tokens — no restart is required.
    install(Authentication) {
        installWebJwtAuth(security, currentAuthConfig)
    }

    // Gate + Origin admission for the admin surface, registered on the
    // Application Plugins phase so it runs before route-level plugins
    // (including `authenticate`) for every /api/** call — REST, SSE and the
    // WS terminal upgrade alike. The config snapshot is read per request, so
    // disabling web auth or clearing/changing the access password takes effect
    // immediately on a running server and revokes previously-issued tokens —
    // no restart is required.
    installWebApiBoundary(currentAuthConfig)
    installWebAuthMonitor(
        security = security,
        currentConfig = currentAuthConfig,
        configChanges = settingsStore.settingsFlow
            .map { current ->
                WebAuthConfig(
                    jwtEnabled = current.webServerJwtEnabled,
                    accessPassword = current.webServerAccessPassword,
                    requireHttps = current.webServerHttpsEnabled,
                )
            }
            .distinctUntilChanged(),
    )

    val mermaidMetaCache = AtomicReference<Pair<String, Long>?>(null)
    val mermaidMetaMutex = Mutex()
    suspend fun loadMermaidMeta(): Pair<String, Long> {
        mermaidMetaCache.get()?.let { return it }
        return mermaidMetaMutex.withLock {
            mermaidMetaCache.get()?.let { return@withLock it }
            val computed = withContext(Dispatchers.IO) {
                val digest = MessageDigest.getInstance("SHA-256")
                var totalBytes = 0L
                val buffer = ByteArray(16 * 1024)
                context.assets.open("html/mermaid.min.js").use { raw ->
                    DigestInputStream(raw, digest).use { dis ->
                        while (true) {
                            val read = dis.read(buffer)
                            if (read <= 0) break
                            totalBytes += read
                        }
                    }
                }
                val hex = digest.digest().joinToString("") { "%02x".format(it) }
                "W/\"$hex\"" to totalBytes
            }
            mermaidMetaCache.set(computed)
            computed
        }
    }

    routing {
        route("/api") {
            publicWebApiRoutes(
                security = security,
                rateLimiter = rateLimiter,
                currentConfig = currentAuthConfig,
            )

            aiIconRoutes(context)

            get("/vendor/mermaid.min.js") {
                val (etag, contentLength) = loadMermaidMeta()
                call.response.header(HttpHeaders.CacheControl, "public, max-age=86400")
                call.response.header(HttpHeaders.ETag, etag)
                call.response.header(HttpHeaders.Vary, HttpHeaders.AcceptEncoding)
                if (matchesIfNoneMatch(call.request.headers[HttpHeaders.IfNoneMatch], etag)) {
                    call.respond(HttpStatusCode.NotModified)
                    return@get
                }
                call.respondOutputStream(
                    contentType = ContentType.Text.JavaScript.withCharset(Charsets.UTF_8),
                    contentLength = contentLength,
                ) {
                    withContext(Dispatchers.IO) {
                        context.assets.open("html/mermaid.min.js").use { input ->
                            input.copyTo(this@respondOutputStream)
                        }
                    }
                }
            }

            boardRuntimePublicRoutes(context)

            authenticate(WEB_OPEN_PROVIDER, WEB_JWT_PROVIDER) {
                authenticatedWebAuthRoutes(
                    security = security,
                    currentConfig = currentAuthConfig,
                )
                if (codexOAuth != null) codexRoutes(
                    codexOAuth, chatService, conversationRepo, providerManager, settingsStore,
                )
                installApiRoutes(
                    chatService = chatService,
                    conversationRepo = conversationRepo,
                    folderRepo = folderRepo,
                    settingsStore = settingsStore,
                    filesManager = filesManager,
                    memoryRepo = memoryRepo,
                    providerManager = providerManager,
                    workspaceRepository = workspaceRepository,
                    terminalManager = terminalManager,
                    favoriteRepo = favoriteRepo,
                    translationHandler = translationHandler,
                    context = context,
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
                    boardServices = boardServices,
                    boardMediaGenCoordinator = boardMediaGenCoordinator,
                    boardChanges = boardChanges,
                    draftHandoffs = draftHandoffs,
                    creatorSkill = creatorSkill,
                    distillServices = distillServices,
                    sandboxService = sandboxService,
                    backgroundShellManager = backgroundShellManager,
                )
            }

            // JSON 404 for /api paths that matched nothing — the SPA fallback in
            // the static route must not answer unknown API calls with index.html.
            route("/{...}") {
                handle {
                    throw NotFoundException("Not Found")
                }
            }
        }
    }
}

/**
 * The API surface shared by the JWT-authenticated and open variants. Installed
 * once per auth branch; both must keep calling installWebSettingsRoutes.
 */
private fun Route.installApiRoutes(
    chatService: ChatService,
    conversationRepo: ConversationRepository,
    folderRepo: FolderRepository,
    settingsStore: SettingsStore,
    filesManager: FilesManager,
    memoryRepo: MemoryRepository,
    providerManager: ProviderManager,
    workspaceRepository: WorkspaceRepository,
    terminalManager: WebWorkspaceTerminalManager,
    favoriteRepo: FavoriteRepository,
    translationHandler: TranslationHandler,
    context: Context,
    deviceService: WorkspaceDeviceDirectoryService?,
    deviceStorage: WorkspaceDeviceStorage?,
    subagentPresetRepository: SubagentPresetRepository?,
    skillManager: me.rerere.rikkihub.data.files.SkillManager? = null,
    rootfsInstallService: me.rerere.rikkihub.data.workspace.WorkspaceRootfsInstallService? = null,
    fontDownloadService: me.rerere.rikkihub.data.fonts.FontDownloadService? = null,
    translationHistoryRepo: me.rerere.rikkihub.data.repository.TranslationHistoryRepository? = null,
    memoryScheduler: me.rerere.rikkihub.data.ai.MemoryConsolidationScheduler? = null,
    tavernRuntime: me.rerere.rikkihub.data.ai.tavern.TavernRuntime? = null,
    characterRepository: me.rerere.rikkihub.data.repository.CharacterRepository? = null,
    characterService: me.rerere.rikkihub.data.character.CharacterService? = null,
    usageStats: me.rerere.rikkihub.web.routes.WebUsageStats? = null,
    fileManager: me.rerere.rikkihub.data.files.FileManagerService? = null,
    remoteService: me.rerere.rikkihub.data.workspace.WorkspaceRemoteService? = null,
    acpSessionManager: me.rerere.rikkihub.data.cli.AcpSessionManager? = null,
    envSetupService: me.rerere.rikkihub.data.workspace.WorkspaceEnvSetupService? = null,
    localConversion: me.rerere.rikkihub.data.workspace.WorkspaceLocalConversion? = null,
    lanSync: me.rerere.rikkihub.data.lansync.LanSyncManager? = null,
    modelsDevUpdater: ModelsDevUpdater? = null,
    boardServices: me.rerere.rikkihub.web.routes.WebBoardServices? = null,
    boardMediaGenCoordinator: me.rerere.rikkihub.data.board.BoardMediaGenCoordinator? = null,
    boardChanges: kotlinx.coroutines.flow.Flow<Unit>? = null,
    draftHandoffs: me.rerere.rikkihub.data.repository.DraftHandoffStore? = null,
    creatorSkill: CreatorSkillService? = null,
    distillServices: me.rerere.rikkihub.web.routes.WebDistillServices? = null,
    sandboxService: me.rerere.rikkihub.data.workspace.WorkspaceSandboxService? = null,
    backgroundShellManager: me.rerere.rikkihub.service.BackgroundShellManager? = null,
) {
    if (modelsDevUpdater != null) {
        get("/providers/models-dev") { call.respond(modelsDevUpdater.status.value) }
        post("/providers/models-dev") { call.respond(modelsDevUpdater.refresh()) }
    }
    conversationRoutes(
        chatService, conversationRepo, folderRepo, settingsStore, favoriteRepo,
        displayProjector = tavernRuntime?.let { me.rerere.rikkihub.web.dto.WebDisplayProjector(settingsStore, it, characterRepository) },
        acpSessionManager = acpSessionManager,
        filesDir = filesManager.filesDir(),
        filesManager = filesManager,
        workspaceRepository = workspaceRepository,
        creatorSkill = creatorSkill,
        backgroundShellManager = backgroundShellManager,
    )
    draftHandoffs?.let { draftHandoffRoutes(it, conversationRepo) }
    collaborationRoutes(chatService, settingsStore, conversationRepo, workspaceRepository)
    companionRoutes(chatService, conversationRepo, filesManager, workspaceRepository)
    boardRoutes(chatService, conversationRepo, settingsStore, boardServices?.registry, boardMediaGenCoordinator, boardServices)
    workspaceAgyGuardRoutes(
        workspaceRepository = workspaceRepository,
        chatService = chatService,
        acpSessionManager = acpSessionManager,
    )
    folderRoutes(chatService, folderRepo, settingsStore)
    eventsRoutes(chatService, conversationRepo, folderRepo, settingsStore, workspaceRepository, subagentPresetRepository = subagentPresetRepository,
        creatorSkill = creatorSkill,
        acpSessionManager = acpSessionManager,
        boardChanges = boardChanges,
        draftHandoffChanges = draftHandoffs?.webChanges,
        backgroundShellManager = backgroundShellManager,
        sandboxService = sandboxService,
    )
    settingsRoutes(settingsStore, workspaceRepository = workspaceRepository)
    installWebSettingsRoutes(
        settingsStore,
        conversationRepo,
        memoryRepo,
        filesManager,
        providerManager,
        workspaceRepository,
        terminalManager,
        chatService,
        translationHandler,
        deviceService = deviceService,
        deviceStorage = deviceStorage,
        subagentPresetRepository = subagentPresetRepository,
        favoriteRepo = favoriteRepo,
        skillManager = skillManager,
        rootfsInstallService = rootfsInstallService,
        editorFonts = fontDownloadService?.let { me.rerere.rikkihub.data.fonts.EditorFontFiles.forContext(context, it) },
        translationHistoryRepo = translationHistoryRepo,
        memoryScheduler = memoryScheduler,
        tavernRuntime = tavernRuntime,
        characterRepository = characterRepository,
        characterService = characterService,
        usageStats = usageStats,
        fileManager = fileManager,
        remoteService = remoteService,
        envSetupService = envSetupService,
        localConversion = localConversion,
        lanSync = lanSync,
        distillServices = distillServices,
        sandboxService = sandboxService,
    )
    filesRoutes(filesManager, context, settingsStore)
    assetsRoutes(context)
}

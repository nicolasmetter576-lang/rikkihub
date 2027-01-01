package me.rerere.rikkihub.desktop.web

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.application.pluginOrNull
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.origin
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkihub.desktop.chat.DesktopChatCoordinator
import me.rerere.rikkihub.desktop.storage.DesktopConversationStore
import me.rerere.rikkihub.desktop.storage.DesktopDraftStore
import me.rerere.rikkihub.desktop.storage.DesktopFileStore
import me.rerere.rikkihub.desktop.storage.DesktopFtsIndex
import me.rerere.rikkihub.desktop.storage.DesktopSettingsStore
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.ForbiddenException
import me.rerere.rikkihub.web.NotFoundException
import me.rerere.rikkihub.web.WEB_JWT_PROVIDER
import me.rerere.rikkihub.web.WEB_OPEN_PROVIDER
import me.rerere.rikkihub.web.WebAuthConfig
import me.rerere.rikkihub.web.WebAuthRateLimiter
import me.rerere.rikkihub.web.WebAuthSecurity
import me.rerere.rikkihub.web.WebOriginDeniedException
import me.rerere.rikkihub.web.authenticatedWebAuthRoutes
import me.rerere.rikkihub.web.dto.ErrorResponse
import me.rerere.rikkihub.web.installWebApiBoundary
import me.rerere.rikkihub.web.installWebApiStatusPages
import me.rerere.rikkihub.web.installWebAuthMonitor
import me.rerere.rikkihub.web.installWebJwtAuth
import me.rerere.rikkihub.web.installWebSameOriginCors
import me.rerere.rikkihub.web.isSameOriginRequest
import me.rerere.rikkihub.web.publicWebApiRoutes
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

private val LOOPBACK_REMOTE_HOSTS = setOf("127.0.0.1", "::1", "0:0:0:0:0:0:0:1", "localhost")

fun Application.configureDesktopWebApi(
    settingsStore: DesktopSettingsStore,
    conversationStore: DesktopConversationStore,
    ftsIndex: DesktopFtsIndex,
    draftStore: DesktopDraftStore,
    fileStore: DesktopFileStore,
    fileUrlMapper: DesktopFileUrlMapper,
    providerManager: ProviderManager,
    coordinator: DesktopChatCoordinator,
    authSecretDir: File,
    shuttingDown: AtomicBoolean = AtomicBoolean(false),
    shutdownSignal: StateFlow<Boolean> = MutableStateFlow(false),
    installCors: Boolean = false,
    onShutdownRequested: () -> Unit = {},
) {
    if (installCors) {
        installWebSameOriginCors()
    }
    if (pluginOrNull(SSE) == null) {
        install(SSE)
    }
    install(ContentNegotiation) {
        json(DesktopWebJson)
    }
    installWebApiStatusPages()

    // Reject new requests once graceful shutdown has begun so no call races DB close.
    intercept(ApplicationCallPipeline.Setup) {
        if (shuttingDown.get() && call.request.path() != "/internal/shutdown") {
            call.respond(
                HttpStatusCode.ServiceUnavailable,
                ErrorResponse("Server is shutting down", HttpStatusCode.ServiceUnavailable.value),
            )
            finish()
        }
    }

    val security = WebAuthSecurity(authSecretDir)
    val rateLimiter = WebAuthRateLimiter()
    val currentAuthConfig: () -> WebAuthConfig = {
        WebAuthConfig(jwtEnabled = false, accessPassword = "", requireHttps = false)
    }

    install(Authentication) {
        installWebJwtAuth(security, currentAuthConfig)
    }
    installWebApiBoundary(currentAuthConfig)
    installWebAuthMonitor(security, currentAuthConfig)

    routing {
        // Loopback-only, same-origin graceful shutdown trigger for sidecar / CLI orchestration
        post("/internal/shutdown") {
            val remoteHost = call.request.origin.remoteHost.trim().lowercase()
            if (remoteHost !in LOOPBACK_REMOTE_HOSTS) {
                throw ForbiddenException("Shutdown endpoint is restricted to loopback")
            }
            val originHeaders = call.request.headers.getAll(HttpHeaders.Origin)
            val sameOrigin = when {
                originHeaders == null -> null
                originHeaders.size == 1 -> isSameOriginRequest(
                    originHeader = originHeaders.single(),
                    serverScheme = call.request.local.scheme,
                    hostHeader = call.request.headers[HttpHeaders.Host],
                    localPort = call.request.local.serverPort,
                )

                else -> false
            }
            if (sameOrigin == false) {
                throw WebOriginDeniedException()
            }
            call.respond(HttpStatusCode.OK, mapOf("status" to "shutting_down"))
            onShutdownRequested()
        }

        route("/api") {
            publicWebApiRoutes(
                security = security,
                rateLimiter = rateLimiter,
                currentConfig = currentAuthConfig,
            )

            desktopAiIconRoutes()
            desktopMermaidVendorRoute()

            authenticate(WEB_OPEN_PROVIDER, WEB_JWT_PROVIDER) {
                authenticatedWebAuthRoutes(
                    security = security,
                    currentConfig = currentAuthConfig,
                )
                desktopEventsRoutes(
                    settingsStore = settingsStore,
                    conversationStore = conversationStore,
                    coordinator = coordinator,
                    shutdownSignal = shutdownSignal,
                )
                desktopOnboardingRoutes(
                    settingsStore = settingsStore,
                    providerManager = providerManager,
                )
                desktopProviderRoutes(
                    settingsStore = settingsStore,
                    providerManager = providerManager,
                )
                desktopAssistantRoutes(
                    settingsStore = settingsStore,
                    conversationStore = conversationStore,
                    coordinator = coordinator,
                )
                desktopConversationRoutes(
                    coordinator = coordinator,
                    conversationStore = conversationStore,
                    ftsIndex = ftsIndex,
                    settingsStore = settingsStore,
                    fileUrlMapper = fileUrlMapper,
                    shutdownSignal = shutdownSignal,
                )
                desktopFolderRoutes(
                    conversationStore = conversationStore,
                    settingsStore = settingsStore,
                    coordinator = coordinator,
                )
                desktopFileRoutes(
                    fileStore = fileStore,
                    settingsStore = settingsStore,
                )
                desktopDraftRoutes(draftStore = draftStore)
            }

            // Explicit JSON 404 for unknown /api paths (e.g. /api/work) so SPA fallback never intercepts them.
            route("/{...}") {
                handle {
                    throw NotFoundException("Not Found")
                }
            }
        }
    }
}

private fun Route.desktopMermaidVendorRoute() {
    val cachedBytes = java.util.concurrent.atomic.AtomicReference<ByteArray?>(null)
    val loaded = AtomicBoolean(false)
    val loadMutex = Mutex()
    suspend fun loadMermaidBytes(): ByteArray? {
        if (loaded.get()) return cachedBytes.get()
        return loadMutex.withLock {
            if (loaded.get()) return@withLock cachedBytes.get()
            val bytes = withContext(Dispatchers.IO) {
                DesktopAssetIcons::class.java.classLoader
                    .getResourceAsStream("desktop-assets/html/mermaid.min.js")
                    ?.use { it.readBytes() }
            }
            cachedBytes.set(bytes)
            loaded.set(true)
            bytes
        }
    }
    get("/vendor/mermaid.min.js") {
        val bytes = loadMermaidBytes() ?: throw NotFoundException("Mermaid asset not bundled")
        call.response.header(HttpHeaders.CacheControl, "public, max-age=86400")
        call.respondBytes(
            bytes = bytes,
            contentType = ContentType.Text.JavaScript.withCharset(Charsets.UTF_8),
        )
    }
}

private fun Route.desktopAiIconRoutes() {
    route("/ai-icon") {
        get {
            val key = call.request.queryParameters["key"]?.trim()
            val name = call.request.queryParameters["name"]?.trim()
            val iconPath = when {
                !key.isNullOrEmpty() -> {
                    if (key !in me.rerere.ai.provider.BUILTIN_AI_ICON_KEYS) {
                        if (call.request.queryParameters["fallback"] == "none") {
                            call.respond(HttpStatusCode.NoContent)
                            return@get
                        }
                        throw BadRequestException("Invalid icon key")
                    }
                    key
                }
                !name.isNullOrEmpty() -> DesktopAssetIcons.matchIconFile(name)
                else -> throw BadRequestException("Missing name or key")
            }
            if (iconPath != null) {
                val bytes = withContext(Dispatchers.IO) { DesktopAssetIcons.loadIconBytes(iconPath) }
                if (bytes != null) {
                    call.response.header(HttpHeaders.CacheControl, "public, max-age=86400")
                    call.respondBytes(bytes = bytes, contentType = DesktopAssetIcons.contentTypeFor(iconPath))
                    return@get
                }
            }

            call.response.header(HttpHeaders.CacheControl, "public, max-age=3600")
            if (call.request.queryParameters["fallback"] == "none") {
                call.respond(HttpStatusCode.NoContent)
                return@get
            }
            call.respondText(
                text = DesktopAssetIcons.buildFallbackSvg(name ?: key ?: "A"),
                contentType = ContentType.Image.SVG,
            )
        }
    }
}

private object DesktopAssetIcons {
    private const val CACHE_MAX_SIZE = 512
    private val cache = ConcurrentHashMap<String, String>()

    fun loadIconBytes(fileName: String): ByteArray? =
        DesktopAssetIcons::class.java.classLoader
            .getResourceAsStream("desktop-assets/icons/$fileName")
            ?.use { it.readBytes() }

    fun contentTypeFor(path: String): ContentType = when (path.substringAfterLast('.').lowercase()) {
        "svg" -> ContentType.Image.SVG
        "png" -> ContentType.Image.PNG
        "jpg", "jpeg" -> ContentType.Image.JPEG
        "webp" -> ContentType("image", "webp")
        else -> ContentType.Application.OctetStream
    }

    fun buildFallbackSvg(name: String): String {
        val text = name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "A"
        val escaped = text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
        return """
            <svg xmlns="http://www.w3.org/2000/svg" width="64" height="64" viewBox="0 0 64 64">
              <rect x="0" y="0" width="64" height="64" rx="32" fill="#E9EAEE"/>
              <text x="32" y="36" font-family="system-ui, sans-serif" font-size="24" font-weight="600" text-anchor="middle" fill="#4E5969">$escaped</text>
            </svg>
        """.trimIndent()
    }

    fun matchIconFile(name: String): String? {
        cache[name]?.let { return it.ifEmpty { null } }
        val lower = name.lowercase()
        val result = when {
            PATTERN_CODEX.containsMatchIn(lower) -> "codex.svg"
            PATTERN_DEVIN.containsMatchIn(lower) -> "devin.svg"
            PATTERN_ANTIGRAVITY.containsMatchIn(lower) -> "google-color.svg"
            PATTERN_OPENAI.containsMatchIn(lower) -> "openai.svg"
            PATTERN_GEMINI.containsMatchIn(lower) -> "gemini-color.svg"
            PATTERN_GOOGLE.containsMatchIn(lower) -> "google-color.svg"
            PATTERN_CLAUDE.containsMatchIn(lower) -> "claude-color.svg"
            PATTERN_ANTHROPIC.containsMatchIn(lower) -> "anthropic.svg"
            PATTERN_DEEPSEEK.containsMatchIn(lower) -> "deepseek-color.svg"
            PATTERN_GROK.containsMatchIn(lower) -> "xai.svg"
            PATTERN_QWEN.containsMatchIn(lower) -> "qwen-color.svg"
            PATTERN_DOUBAO.containsMatchIn(lower) -> "doubao-color.svg"
            PATTERN_OPENROUTER.containsMatchIn(lower) -> "openrouter.svg"
            PATTERN_ZHIPU.containsMatchIn(lower) -> "zhipu-color.svg"
            PATTERN_MISTRAL.containsMatchIn(lower) -> "mistral-color.svg"
            PATTERN_META.containsMatchIn(lower) -> "meta-color.svg"
            PATTERN_HUNYUAN.containsMatchIn(lower) -> "hunyuan-color.svg"
            PATTERN_GEMMA.containsMatchIn(lower) -> "gemma-color.svg"
            PATTERN_PERPLEXITY.containsMatchIn(lower) -> "perplexity-color.svg"
            PATTERN_ALIYUN.containsMatchIn(lower) -> "alibabacloud-color.svg"
            PATTERN_BYTEDANCE.containsMatchIn(lower) -> "bytedance-color.svg"
            PATTERN_SILICON_CLOUD.containsMatchIn(lower) -> "siliconflow.svg"
            PATTERN_OLLAMA.containsMatchIn(lower) -> "ollama.svg"
            PATTERN_GITHUB.containsMatchIn(lower) -> "github.svg"
            PATTERN_CLOUDFLARE.containsMatchIn(lower) -> "cloudflare-color.svg"
            PATTERN_MINIMAX.containsMatchIn(lower) -> "minimax-color.svg"
            PATTERN_XAI.containsMatchIn(lower) -> "xai.svg"
            PATTERN_JUHENEXT.containsMatchIn(lower) -> "juhenext.png"
            PATTERN_KIMI.containsMatchIn(lower) -> "kimi-color.svg"
            PATTERN_MOONSHOT.containsMatchIn(lower) -> "moonshot.svg"
            PATTERN_302.containsMatchIn(lower) -> "302ai.svg"
            PATTERN_STEP.containsMatchIn(lower) -> "stepfun-color.svg"
            PATTERN_INTERN.containsMatchIn(lower) -> "internlm-color.svg"
            PATTERN_COHERE.containsMatchIn(lower) -> "cohere-color.svg"
            PATTERN_TAVERN.containsMatchIn(lower) -> "tavern.png"
            PATTERN_CEREBRAS.containsMatchIn(lower) -> "cerebras-color.svg"
            PATTERN_NVIDIA.containsMatchIn(lower) -> "nvidia-color.svg"
            PATTERN_SENSENOVA.containsMatchIn(lower) -> "sensenova-color.svg"
            PATTERN_PPIO.containsMatchIn(lower) -> "ppio-color.svg"
            PATTERN_VERCEL.containsMatchIn(lower) -> "vercel.svg"
            PATTERN_GROQ.containsMatchIn(lower) -> "groq.svg"
            PATTERN_TOKENPONY.containsMatchIn(lower) -> "tokenpony.svg"
            PATTERN_THINKING_MACHINES.containsMatchIn(lower) -> "thinkingmachines.svg"
            PATTERN_LING.containsMatchIn(lower) -> "ling.png"
            PATTERN_MIMO.containsMatchIn(lower) -> "xiaomimimo.svg"
            PATTERN_LONGCAT.containsMatchIn(lower) -> "longcat-color.svg"
            PATTERN_ELEVENLABS.containsMatchIn(lower) -> "elevenlabs.svg"
            PATTERN_FISH_AUDIO.containsMatchIn(lower) -> "fish-audio.svg"
            PATTERN_RIKKIHUB.containsMatchIn(lower) -> "rikkihub.svg"
            PATTERN_SEARCH_ANYSEARCH.containsMatchIn(lower) -> "anysearch-color.svg"
            else -> null
        }
        if (cache.size >= CACHE_MAX_SIZE) cache.clear()
        cache.putIfAbsent(name, result ?: "")
        return result
    }

    private val PATTERN_RIKKIHUB = Regex("rikki|auto")
    private val PATTERN_CODEX = Regex("codex")
    private val PATTERN_DEVIN = Regex("devin")
    private val PATTERN_ANTIGRAVITY = Regex("antigravity")
    private val PATTERN_OPENAI = Regex("(gpt|openai|o\\d)")
    private val PATTERN_GEMINI = Regex("(gemini|nano-banana)")
    private val PATTERN_GOOGLE = Regex("google")
    private val PATTERN_ANTHROPIC = Regex("anthropic")
    private val PATTERN_CLAUDE = Regex("claude")
    private val PATTERN_DEEPSEEK = Regex("deepseek")
    private val PATTERN_GROK = Regex("grok")
    private val PATTERN_QWEN = Regex("qwen|qwq|qvq|happywan|\\bwanx?[\\d-]")
    private val PATTERN_DOUBAO = Regex("doubao|豆包|火山")
    private val PATTERN_OPENROUTER = Regex("openrouter")
    private val PATTERN_ZHIPU = Regex("zhipu|智谱|glm")
    private val PATTERN_MISTRAL = Regex("mistral")
    private val PATTERN_META = Regex("meta\\b|(?<!o)llama|muse")
    private val PATTERN_HUNYUAN = Regex("hunyuan|tencent|\\bhy(\\b|\\d)")
    private val PATTERN_GEMMA = Regex("gemma")
    private val PATTERN_PERPLEXITY = Regex("perplexity")
    private val PATTERN_BYTEDANCE = Regex("bytedance|火山")
    private val PATTERN_ALIYUN = Regex("aliyun|阿里云|百炼")
    private val PATTERN_SILICON_CLOUD = Regex("silicon|硅基")
    private val PATTERN_OLLAMA = Regex("ollama")
    private val PATTERN_GITHUB = Regex("github")
    private val PATTERN_CLOUDFLARE = Regex("cloudflare")
    private val PATTERN_MINIMAX = Regex("minimax")
    private val PATTERN_XAI = Regex("xai")
    private val PATTERN_JUHENEXT = Regex("juhenext")
    private val PATTERN_KIMI = Regex("kimi|k3")
    private val PATTERN_MOONSHOT = Regex("moonshot|月之暗面")
    private val PATTERN_302 = Regex("302")
    private val PATTERN_STEP = Regex("step|阶跃")
    private val PATTERN_INTERN = Regex("intern|书生")
    private val PATTERN_COHERE = Regex("cohere|command-.+")
    private val PATTERN_TAVERN = Regex("tavern")
    private val PATTERN_CEREBRAS = Regex("cerebras")
    private val PATTERN_NVIDIA = Regex("nvidia|nemotron|英伟达")
    private val PATTERN_SENSENOVA = Regex("sensenova|sensetime|sensechat|商汤|日日新")
    private val PATTERN_PPIO = Regex("ppio|派欧")
    private val PATTERN_VERCEL = Regex("vercel")
    private val PATTERN_GROQ = Regex("groq")
    private val PATTERN_TOKENPONY = Regex("tokenpony|小马算力")
    private val PATTERN_THINKING_MACHINES = Regex("thinking.?machines|inkling")
    private val PATTERN_LING = Regex("\\b(ling|ring)(?![a-z])|百灵")
    private val PATTERN_MIMO = Regex("mimo|xiaomi|小米")
    private val PATTERN_LONGCAT = Regex("longcat")
    private val PATTERN_ELEVENLABS = Regex("elevenlabs")
    private val PATTERN_FISH_AUDIO = Regex("fish.?audio|fishaudio")
    private val PATTERN_SEARCH_ANYSEARCH = Regex("anysearch")
}

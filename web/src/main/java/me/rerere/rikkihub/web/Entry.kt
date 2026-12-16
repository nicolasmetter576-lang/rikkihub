package me.rerere.rikkihub.web

import io.ktor.http.CacheControl
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.content.CachingOptions
import io.ktor.http.withCharset
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.engine.connector
import io.ktor.server.engine.sslConnector
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.content.staticResources
import io.ktor.server.plugins.cachingheaders.CachingHeaders
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.compression.excludeContentType
import io.ktor.server.plugins.conditionalheaders.ConditionalHeaders
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.defaultheaders.DefaultHeaders
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.netty.buffer.PooledByteBufAllocator
import io.netty.channel.ChannelOption
import kotlin.time.Duration.Companion.seconds

private val WEB_BYTE_BUF_ALLOCATOR = PooledByteBufAllocator(
    /* preferDirect = */ true,
    /* nHeapArena = */ 1,
    /* nDirectArena = */ 1,
    /* pageSize = */ 8192,
    /* maxOrder = */ 7,
    /* smallCacheSize = */ 64,
    /* normalCacheSize = */ 16,
    /* useCacheForAllThreads = */ false,
    /* directMemoryCacheAlignment = */ 0,
)

private val IMMUTABLE_ASSET_CACHE_CONTROL = object : CacheControl(Visibility.Public) {
    override fun toString(): String = "public, max-age=31536000, immutable"
}

fun Application.installWebCompression() {
    install(Compression) {
        // SSE streams must not be buffered by the compression encoder.
        excludeContentType(ContentType.Text.EventStream)
    }
}

fun Application.installWebCachingHeaders() {
    install(CachingHeaders) {
        options { call, outgoingContent ->
            val contentType = outgoingContent.contentType?.withoutParameters()
            if (
                call.request.path().startsWith("/assets/") &&
                contentType != null &&
                contentType != ContentType.Text.Html
            ) {
                CachingOptions(IMMUTABLE_ASSET_CACHE_CONTROL)
            } else {
                null
            }
        }
    }
}

/**
 * CORS for the embedded web server: same-origin only.
 *
 * With zero allowed hosts the plugin grants no cross-origin access —
 * cross-origin simple requests and preflights get a 403 from the plugin, and
 * same-origin requests are skipped by CORS entirely (allowSameOrigin default).
 * `Origin: null` is not same-origin and is denied. This is defense-in-depth:
 * `installWebApiBoundary` additionally enforces Origin admission on /api.
 * The vite dev proxy rewrites Origin to the target origin (changeOrigin) and
 * therefore keeps working.
 *
 * Extracted (not inline) so app-module route tests can install the exact
 * production CORS policy.
 */
fun Application.installWebSameOriginCors() {
    install(CORS) {
        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Authorization)
        allowHeader(HttpHeaders.Upgrade)
        allowNonSimpleContentTypes = true
        // Deliberately no `anyHost()`/`allowHost(...)`: no origin is allowed
        // cross-origin; same-origin requests skip CORS entirely.
    }
}

/**
 * The web UI bundle, with `index.html` as the fallback for client-side routes.
 *
 * Extracted (not inline) so app-module route tests can install the exact
 * production static routes.
 */
fun Application.installWebStaticRoutes() {
    // The APK's ZIP entries have identical timestamps across releases. Serving index.html
    // as a jar entry would let ConditionalHeaders return 304 for a previous bundle.
    val index by lazy {
        checkNotNull(environment.classLoader.getResourceAsStream("static/index.html")).use { it.readBytes() }
    }
    suspend fun ApplicationCall.serveIndex() {
        response.header(HttpHeaders.CacheControl, "no-store")
        respondBytes(index, ContentType.Text.Html.withCharset(Charsets.UTF_8))
    }
    routing {
        for (path in listOf("/", "/index.html")) {
            get(path) { call.serveIndex() }
            head(path) { call.serveIndex() }
        }
        staticResources("/", "static", null) {
            fallback { _, call -> call.serveIndex() }
            enableAutoHeadResponse()
        }
    }
}

fun startWebServer(
    port: Int = 8080,
    host: String = "0.0.0.0",
    tls: WebTlsConfig? = null,
    module: suspend Application.() -> Unit
): EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration> {
    require(port in 0..65535)
    return embeddedServer(Netty, configure = {
        connectionGroupSize = 1
        workerGroupSize = 2
        callGroupSize = 2
        configureBootstrap = {
            option(ChannelOption.ALLOCATOR, WEB_BYTE_BUF_ALLOCATOR)
            childOption(ChannelOption.ALLOCATOR, WEB_BYTE_BUF_ALLOCATOR)
        }
        // Preserve the prior HTTP/1.1 Host/Origin contract. Netty otherwise
        // enables HTTP/2 implicitly and strips Host into :authority; admitting
        // that new protocol before its authority policy is audited is unsafe.
        enableHttp2 = false
        enableH2c = false
        if (tls != null) {
            sslConnector(tls.keyStore, tls.keyAlias, tls.keyStorePassword, tls.privateKeyPassword) {
                this.port = port; this.host = host
            }
        } else {
            connector { this.port = port; this.host = host }
        }
    }, module = {
        installWebCompression()
        install(ConditionalHeaders)
        installWebCachingHeaders()
        installWebSameOriginCors()
        install(SSE)
        install(WebSockets) {
            pingPeriod = 15.seconds
        }
        install(DefaultHeaders)
        installWebStaticRoutes()
        module()
    })
}

package me.rerere.rikkihub.web

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.http.content.suppressCompression
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.sse.sse
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Lorebook
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread

/**
 * Verifies:
 * 1. R-Gamma F-1: `installWebCompression()` compresses only whitelisted text/JSON/JS/CSS/SVG
 *    responses >= 1024 bytes, and NEVER compresses binary formats (JPEG/PNG/WebP/ZIP/PDF/WOFF2/
 *    audio/video/octet-stream), < 1024 B responses, `text/event-stream`, attachments,
 *    `no-transform`, `/api/auth/` routes, or `Accept-Encoding: gzip;q=0`.
 * 2. Blocker-1: `installWebAuthMonitor` + `runWhileAuthValid` immediately terminates active SSE
 *    streams on `POST /api/auth/logout` (`jti` revocation), password rotation, auth disable/clear,
 *    and `requireHttps` toggle over plain HTTP without disturbing unrelated valid sessions.
 * 3. `WebSettingsSnapshotCache` & `/api/settings/snapshot`: strong SHA-256 ETags, identity vs
 *    gzip representation separation, `If-None-Match` -> `304 Not Modified`, `canUseSiwc` cache
 *    isolation, single-flight deduplication, lorebook version bump, and > maxTotalBytes fallback.
 */
class WebCompressionAndAuthRevocationTest {

    @get:Rule
    val tmp: TemporaryFolder = TemporaryFolder()

    // ---------- 1. F-1 Compression Whitelist & Exclusions ----------

    @Test
    fun `compression compresses whitelisted text payloads at or above 1 KiB and skips binaries small bodies and sse`() =
        testApplication {
            val textPayload = "rikkihub-compressible-segment-".repeat(80) // 2400 bytes
            val smallJson = """{"ok":true}""" // 11 bytes (< 1024)
            val binaryPayload = ByteArray(4096) { (it % 251).toByte() }
            val ssePayload = ("data: " + "x".repeat(200) + "\n\n").repeat(12)

            application {
                installWebCompression()
                routing {
                    get("/json-large") { call.respondText("""{"data":"$textPayload"}""", ContentType.Application.Json) }
                    get("/json-small") { call.respondText(smallJson, ContentType.Application.Json) }
                    get("/js-large") { call.respondText("console.log('$textPayload');", ContentType.Text.JavaScript) }
                    get("/app-js-large") { call.respondText("console.log('$textPayload');", ContentType.Application.JavaScript) }
                    get("/css-large") { call.respondText("body{content:'$textPayload';}", ContentType.Text.CSS) }
                    get("/html-large") { call.respondText("<html><body>$textPayload</body></html>", ContentType.Text.Html) }
                    get("/plain-large") { call.respondText(textPayload, ContentType.Text.Plain) }
                    get("/svg-large") { call.respondText("<svg>$textPayload</svg>", ContentType.Image.SVG) }

                    get("/bin-jpeg") { call.respondBytes(binaryPayload, ContentType.Image.JPEG) }
                    get("/bin-png") { call.respondBytes(binaryPayload, ContentType.Image.PNG) }
                    get("/bin-webp") { call.respondBytes(binaryPayload, ContentType.parse("image/webp")) }
                    get("/bin-zip") { call.respondBytes(binaryPayload, ContentType.Application.Zip) }
                    get("/bin-pdf") { call.respondBytes(binaryPayload, ContentType.Application.Pdf) }
                    get("/bin-woff2") { call.respondBytes(binaryPayload, ContentType.parse("font/woff2")) }
                    get("/bin-octet") { call.respondBytes(binaryPayload, ContentType.Application.OctetStream) }
                    get("/bin-mp3") { call.respondBytes(binaryPayload, ContentType.Audio.MPEG) }
                    get("/bin-mp4") { call.respondBytes(binaryPayload, ContentType.Video.MP4) }

                    get("/sse") { call.respondText(ssePayload, ContentType.Text.EventStream) }
                    get("/attachment-json") {
                        call.response.header(HttpHeaders.ContentDisposition, """attachment; filename="export.json"""")
                        call.respondText("""{"data":"$textPayload"}""", ContentType.Application.Json)
                    }
                    get("/no-transform-json") {
                        call.response.header(HttpHeaders.CacheControl, "private, no-transform")
                        call.respondText("""{"data":"$textPayload"}""", ContentType.Application.Json)
                    }
                    get("/api/auth/large") {
                        call.respondText("""{"data":"$textPayload"}""", ContentType.Application.Json)
                    }
                }
            }

            val client = createClient { }

            // Whitelisted >= 1 KiB types MUST be gzipped and round-trip cleanly
            for ((path, expected) in listOf(
                "/json-large" to """{"data":"$textPayload"}""",
                "/js-large" to "console.log('$textPayload');",
                "/app-js-large" to "console.log('$textPayload');",
                "/css-large" to "body{content:'$textPayload';}",
                "/html-large" to "<html><body>$textPayload</body></html>",
                "/plain-large" to textPayload,
                "/svg-large" to "<svg>$textPayload</svg>",
            )) {
                val resp = client.get(path) { header(HttpHeaders.AcceptEncoding, "gzip") }
                assertEquals(path, HttpStatusCode.OK, resp.status)
                assertEquals("$path must be gzipped", "gzip", resp.headers[HttpHeaders.ContentEncoding])
                val decoded = GZIPInputStream(resp.bodyAsBytes().inputStream())
                    .bufferedReader(Charsets.UTF_8)
                    .use { it.readText() }
                assertEquals(path, expected, decoded)
            }

            // Accept-Encoding: gzip;q=0 must NOT be gzipped
            val qZero = client.get("/json-large") { header(HttpHeaders.AcceptEncoding, "gzip;q=0") }
            assertEquals(HttpStatusCode.OK, qZero.status)
            assertNull("gzip;q=0 must not be compressed", qZero.headers[HttpHeaders.ContentEncoding])

            // < 1024 B JSON must NOT be gzipped
            val smallResp = client.get("/json-small") { header(HttpHeaders.AcceptEncoding, "gzip") }
            assertEquals(HttpStatusCode.OK, smallResp.status)
            assertNull("< 1 KiB JSON must not be compressed", smallResp.headers[HttpHeaders.ContentEncoding])
            assertEquals(smallJson, smallResp.bodyAsText())

            // Already-compressed / binary formats MUST NOT be gzipped
            for (path in listOf(
                "/bin-jpeg",
                "/bin-png",
                "/bin-webp",
                "/bin-zip",
                "/bin-pdf",
                "/bin-woff2",
                "/bin-octet",
                "/bin-mp3",
                "/bin-mp4",
            )) {
                val resp = client.get(path) { header(HttpHeaders.AcceptEncoding, "gzip") }
                assertEquals(path, HttpStatusCode.OK, resp.status)
                assertNull("$path must NEVER be compressed", resp.headers[HttpHeaders.ContentEncoding])
                assertArrayEquals(path, binaryPayload, resp.bodyAsBytes())
            }

            // SSE, attachment download, no-transform, and /api/auth/* MUST NOT be gzipped
            for (path in listOf("/sse", "/attachment-json", "/no-transform-json", "/api/auth/large")) {
                val resp = client.get(path) { header(HttpHeaders.AcceptEncoding, "gzip") }
                assertEquals(path, HttpStatusCode.OK, resp.status)
                assertNull("$path must NOT be compressed", resp.headers[HttpHeaders.ContentEncoding])
            }
        }

    // ---------- 2. Blocker-1 Real-Time SSE Auth Revocation ----------

    @Test(timeout = 30_000)
    fun `active sse stream disconnects immediately on logout jti revocation password rotation auth toggle and https requirement`() =
        runBlocking<Unit> {
            val security = WebAuthSecurity(tmp.newFolder("sse-auth-revoke"))
            val configFlow = MutableStateFlow(
                WebAuthConfig(jwtEnabled = true, accessPassword = "pw-v1", requireHttps = false),
            )
            val server = startWebServer(0, "127.0.0.1", tls = null) {
                install(ContentNegotiation) { json(JsonInstant) }
                installWebApiStatusPages()
                installWebApiBoundary { configFlow.value }
                install(Authentication) { installWebJwtAuth(security) { configFlow.value } }
                installWebAuthMonitor(
                    security = security,
                    currentConfig = { configFlow.value },
                    configChanges = configFlow,
                    pollFallbackMillis = 60_000L, // long fallback proves push events do the real-time closing
                )
                routing {
                    route("/api") {
                        publicWebApiRoutes(
                            security = security,
                            rateLimiter = WebAuthRateLimiter(globalAttemptLimit = 1000, hostFailureLimit = 1000),
                        ) { configFlow.value }
                        authenticate(WEB_OPEN_PROVIDER, WEB_JWT_PROVIDER) {
                            authenticatedWebAuthRoutes(security) { configFlow.value }
                            sse("/live") {
                                runWhileAuthValid {
                                    send(data = """{"ok":true}""", event = "ready")
                                    awaitCancellation()
                                }
                            }
                        }
                    }
                }
            }.start(wait = false)

            try {
                val port = server.engine.resolvedConnectors().single().port
                val base = "http://127.0.0.1:$port"
                val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

                fun login(password: String): String {
                    val req = HttpRequest.newBuilder(URI("$base/api/auth/token"))
                        .header("Content-Type", "application/json")
                        .header("Origin", base)
                        .POST(HttpRequest.BodyPublishers.ofString("""{"password":"$password"}"""))
                        .build()
                    val resp = http.send(req, HttpResponse.BodyHandlers.ofString())
                    assertEquals(200, resp.statusCode())
                    return Json.parseToJsonElement(resp.body()).jsonObject["token"]!!.jsonPrimitive.content
                }

                data class SseHandle(
                    val ready: CountDownLatch,
                    val closed: CountDownLatch,
                    val cancel: () -> Unit,
                )

                fun openSse(token: String?): SseHandle {
                    val ready = CountDownLatch(1)
                    val closed = CountDownLatch(1)
                    val builder = HttpRequest.newBuilder(URI("$base/api/live"))
                        .header("Accept", "text/event-stream")
                        .GET()
                    if (token != null) builder.header("Authorization", "Bearer $token")
                    val streamHolder = arrayOfNulls<java.io.InputStream>(1)
                    thread(isDaemon = true) {
                        try {
                            val resp = http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
                            if (resp.statusCode() != 200) return@thread
                            streamHolder[0] = resp.body()
                            BufferedReader(InputStreamReader(resp.body(), Charsets.UTF_8)).use { reader ->
                                while (true) {
                                    val line = reader.readLine() ?: break
                                    if (line.startsWith("event:") && line.removePrefix("event:").trim() == "ready") {
                                        ready.countDown()
                                    }
                                }
                            }
                        } catch (_: Throwable) {
                        } finally {
                            closed.countDown()
                        }
                    }
                    return SseHandle(ready, closed) { runCatching { streamHolder[0]?.close() } }
                }

                // Case A: POST /api/auth/logout revokes ONLY the logged-out session jti; sibling session stays live
                val token1 = login("pw-v1")
                val token2 = login("pw-v1")
                val sse1 = openSse(token1)
                val sse2 = openSse(token2)
                assertTrue("sse1 should become ready", sse1.ready.await(5, TimeUnit.SECONDS))
                assertTrue("sse2 should become ready", sse2.ready.await(5, TimeUnit.SECONDS))

                val logoutReq = HttpRequest.newBuilder(URI("$base/api/auth/logout"))
                    .header("Authorization", "Bearer $token1")
                    .header("Origin", base)
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build()
                assertEquals(200, http.send(logoutReq, HttpResponse.BodyHandlers.ofString()).statusCode())

                assertTrue("Revoked session SSE must close immediately on logout", sse1.closed.await(3, TimeUnit.SECONDS))
                assertFalse("Sibling session SSE must remain open", sse2.closed.await(250, TimeUnit.MILLISECONDS))

                // Case B: Password rotation closes remaining SSE immediately
                configFlow.value = configFlow.value.copy(accessPassword = "pw-v2")
                assertTrue("SSE must close immediately on password rotation", sse2.closed.await(3, TimeUnit.SECONDS))

                // Case C: Enabling requireHttps over plain HTTP closes active SSE immediately
                val token3 = login("pw-v2")
                val sse3 = openSse(token3)
                assertTrue("sse3 should become ready", sse3.ready.await(5, TimeUnit.SECONDS))
                configFlow.value = configFlow.value.copy(requireHttps = true)
                assertTrue("Plain-HTTP SSE must close when requireHttps becomes true", sse3.closed.await(3, TimeUnit.SECONDS))

                // Case D: Switching auth disabled -> active closes open unauthenticated SSE immediately
                configFlow.value = WebAuthConfig(jwtEnabled = false, accessPassword = "", requireHttps = false)
                val openSseConn = openSse(token = null)
                assertTrue("open SSE should become ready", openSseConn.ready.await(5, TimeUnit.SECONDS))
                configFlow.value = WebAuthConfig(jwtEnabled = true, accessPassword = "pw-v3", requireHttps = false)
                assertTrue(
                    "Unauthenticated SSE must close immediately when JWT auth is enabled",
                    openSseConn.closed.await(3, TimeUnit.SECONDS),
                )
            } finally {
                server.stop(100, 1000)
            }
        }

    // ---------- 3. Settings Snapshot Cache, Strong ETag/304 & canUseSiwc Isolation ----------

    @Test
    fun `settings snapshot cache enforces strong etag 304 siwc isolation single flight and memory budget`() =
        runBlocking {
            val projectorCalls = AtomicInteger(0)
            val cache = WebSettingsSnapshotCache(
                maxTotalBytes = 4 * 1024 * 1024,
                gzipMinBytes = 64,
                projector = { settings, canUseSiwc ->
                    projectorCalls.incrementAndGet()
                    buildJsonObject {
                        put("canUseSiwc", JsonPrimitive(canUseSiwc))
                        put("port", JsonPrimitive(settings.webServerPort))
                        put("pad", JsonPrimitive("settings-body-".repeat(20)))
                    }
                },
            )

            val settings = Settings(
                webServerPort = 8080,
                lorebooks = listOf(Lorebook(name = "World")),
            )

            // 1. Single-flight deduplication across concurrent callers for identical key
            val concurrent = (1..6).map {
                async { cache.getOrCompute(settings, canUseSiwc = false) }
            }.awaitAll()
            assertEquals("Concurrent identical snapshot requests must compute once", 1, projectorCalls.get())
            val first = concurrent.first() as WebSettingsSnapshotResult.Cached
            assertTrue("Identity ETag must be strong SHA-256", first.identityEtag.matches(Regex("^\"[0-9a-f]{64}\"$")))
            assertNotNull("Large enough snapshot should precompute gzip bytes", first.gzipBytes)
            assertNotNull("Gzip representation must have its own strong ETag", first.gzipEtag)
            assertNotEquals("Identity and gzip ETags must be distinct", first.identityEtag, first.gzipEtag)

            // 2. Subsequent hit on same Settings reference reuses cached entry without recomputing
            val hit = cache.getOrCompute(settings, canUseSiwc = false) as WebSettingsSnapshotResult.Cached
            assertEquals(1, projectorCalls.get())
            assertEquals(first.identityEtag, hit.identityEtag)

            // 3. Strict canUseSiwc isolation: canUseSiwc=true NEVER reuses canUseSiwc=false entry
            val siwcTrue = cache.getOrCompute(settings, canUseSiwc = true) as WebSettingsSnapshotResult.Cached
            assertEquals(2, projectorCalls.get())
            assertNotEquals(first.identityEtag, siwcTrue.identityEtag)
            assertTrue(siwcTrue.identityBytes.toString(Charsets.UTF_8).contains("\"canUseSiwc\":true"))
            assertTrue(first.identityBytes.toString(Charsets.UTF_8).contains("\"canUseSiwc\":false"))
            assertEquals(2, cache.cachedSlotCount())

            // 4. Lorebook projection version bump invalidates even for same Settings reference
            bumpWebLorebookProjectionVersion()
            cache.getOrCompute(settings, canUseSiwc = false)
            assertEquals(3, projectorCalls.get())

            // 5. Budget cap: oversized snapshot falls back to Uncached without caching bytes
            val tinyCache = WebSettingsSnapshotCache(maxTotalBytes = 64)
            val oversized = tinyCache.getOrCompute(settings, canUseSiwc = false)
            assertTrue(oversized is WebSettingsSnapshotResult.Uncached)
            assertEquals(0, tinyCache.cachedByteCount())
            assertEquals(0, tinyCache.cachedSlotCount())

            // 6. RFC 9110 If-None-Match and Accept-Encoding helpers
            assertTrue(matchesIfNoneMatch(first.identityEtag, first.identityEtag))
            assertTrue(matchesIfNoneMatch("""W/${first.identityEtag}""", first.identityEtag))
            assertTrue(matchesIfNoneMatch(""""other", ${first.identityEtag}""", first.identityEtag))
            assertTrue(matchesIfNoneMatch("*", first.identityEtag))
            assertFalse(matchesIfNoneMatch(first.gzipEtag, first.identityEtag))
            assertFalse(matchesIfNoneMatch(null, first.identityEtag))

            assertTrue(acceptsGzipEncoding("gzip"))
            assertTrue(acceptsGzipEncoding("deflate, gzip;q=0.8, br"))
            assertTrue(acceptsGzipEncoding("*;q=0.5"))
            assertFalse(acceptsGzipEncoding("gzip;q=0"))
            assertFalse(acceptsGzipEncoding("br, deflate"))
            assertFalse(acceptsGzipEncoding("*;q=0"))
            assertFalse(acceptsGzipEncoding(null))
        }

    @Test
    fun `settings snapshot endpoint serves strong etag 304 vary and isolates siwc over http`() = testApplication {
        val snapshotCache = WebSettingsSnapshotCache(gzipMinBytes = 64)
        var settings = Settings(webServerPort = 8081)

        application {
            installWebCompression()
            routing {
                get("/api/settings/snapshot") {
                    val canUseSiwc = call.request.headers["X-Test-Siwc"] == "true"
                    val wantsGzip = acceptsGzipEncoding(call.request.headers[HttpHeaders.AcceptEncoding])
                    val result = snapshotCache.getOrCompute(settings, canUseSiwc = canUseSiwc)
                    call.response.header(HttpHeaders.CacheControl, "private, no-cache")
                    call.response.header(HttpHeaders.Vary, HttpHeaders.AcceptEncoding)
                    val cached = result as WebSettingsSnapshotResult.Cached
                    val useGzip = wantsGzip && cached.gzipBytes != null && cached.gzipEtag != null
                    val etag = if (useGzip) cached.gzipEtag!! else cached.identityEtag
                    call.response.header(HttpHeaders.ETag, etag)
                    call.suppressCompression()
                    if (matchesIfNoneMatch(call.request.headers[HttpHeaders.IfNoneMatch], etag)) {
                        call.respond(HttpStatusCode.NotModified)
                        return@get
                    }
                    if (useGzip) call.response.header(HttpHeaders.ContentEncoding, "gzip")
                    call.respondBytes(
                        bytes = if (useGzip) cached.gzipBytes!! else cached.identityBytes,
                        contentType = ContentType.Application.Json.withCharset(Charsets.UTF_8),
                    )
                }
            }
        }

        val client = createClient { }

        // 1. Plain identity request -> 200 with strong ETag, private no-cache, Vary: Accept-Encoding
        val plain1 = client.get("/api/settings/snapshot")
        assertEquals(HttpStatusCode.OK, plain1.status)
        assertNull(plain1.headers[HttpHeaders.ContentEncoding])
        assertEquals("private, no-cache", plain1.headers[HttpHeaders.CacheControl])
        assertEquals(HttpHeaders.AcceptEncoding, plain1.headers[HttpHeaders.Vary])
        val plainEtag = plain1.headers[HttpHeaders.ETag]
        assertNotNull(plainEtag)
        assertFalse(plainEtag!!.startsWith("W/"))

        // 2. Conditional identity request -> 304 Not Modified
        val plain304 = client.get("/api/settings/snapshot") {
            header(HttpHeaders.IfNoneMatch, plainEtag)
        }
        assertEquals(HttpStatusCode.NotModified, plain304.status)
        assertEquals(plainEtag, plain304.headers[HttpHeaders.ETag])
        assertEquals(0, plain304.bodyAsBytes().size)

        // 3. Gzip request carrying identity ETag must NOT match (distinct representation ETag) -> 200 gzip
        val gz1 = client.get("/api/settings/snapshot") {
            header(HttpHeaders.AcceptEncoding, "gzip")
            header(HttpHeaders.IfNoneMatch, plainEtag)
        }
        assertEquals(HttpStatusCode.OK, gz1.status)
        assertEquals("gzip", gz1.headers[HttpHeaders.ContentEncoding])
        val gzEtag = gz1.headers[HttpHeaders.ETag]
        assertNotNull(gzEtag)
        assertNotEquals(plainEtag, gzEtag)
        val decodedGz = GZIPInputStream(gz1.bodyAsBytes().inputStream())
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
        assertEquals(plain1.bodyAsText(), decodedGz)

        // 4. Conditional gzip request with gzip ETag -> 304 Not Modified
        val gz304 = client.get("/api/settings/snapshot") {
            header(HttpHeaders.AcceptEncoding, "gzip")
            header(HttpHeaders.IfNoneMatch, gzEtag!!)
        }
        assertEquals(HttpStatusCode.NotModified, gz304.status)
        assertEquals(gzEtag, gz304.headers[HttpHeaders.ETag])

        // 5. After Settings instance updates, stale ETag returns 200 with new ETag
        settings = settings.copy(webServerPort = 9099)
        val afterUpdate = client.get("/api/settings/snapshot") {
            header(HttpHeaders.IfNoneMatch, plainEtag)
        }
        assertEquals(HttpStatusCode.OK, afterUpdate.status)
        assertNotEquals(plainEtag, afterUpdate.headers[HttpHeaders.ETag])
    }
}

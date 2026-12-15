package me.rerere.rikkihub.data.update

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tests for [AppUpdateChecker]: SemVer comparison, redirect probe, API fallback,
 * redirect host/path validation, daily first-open deduplication, failure cooldown,
 * and concurrent invocation safety. Runs offline against a loopback HttpServer.
 */
class AppUpdateCheckerTest {
    private lateinit var server: HttpServer
    private lateinit var baseUrl: String

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    private fun releaseLatestUrl() = "$baseUrl/nicolasmetter576-lang/rikkihub/releases/latest"
    private fun apiLatestUrl() = "$baseUrl/repos/nicolasmetter576-lang/rikkihub/releases/latest"

    @Test
    fun `version comparison handles numeric segments, prefixes, and pre-releases`() {
        assertTrue(AppUpdateChecker.isNewerVersion("v2.124.0", "2.123.0"))
        assertTrue(AppUpdateChecker.isNewerVersion("V2.123.1", "2.123.0"))
        assertTrue(AppUpdateChecker.isNewerVersion("v2.100.0", "2.99.0"))
        assertTrue(AppUpdateChecker.isNewerVersion("3.0.0", "2.999.9"))
        assertTrue(AppUpdateChecker.isNewerVersion("v2.124", "2.123.9"))
        assertTrue(AppUpdateChecker.isNewerVersion("v2.124.0", "2.124.0-rc.1"))

        assertFalse(AppUpdateChecker.isNewerVersion("v2.123.0", "2.123.0"))
        assertFalse(AppUpdateChecker.isNewerVersion("v2.123", "2.123.0"))
        assertFalse(AppUpdateChecker.isNewerVersion("v2.122.0", "2.123.0"))
        assertFalse(AppUpdateChecker.isNewerVersion("v2.124.0-beta.1", "2.123.0"))
        assertFalse(AppUpdateChecker.isNewerVersion("not-a-version", "2.123.0"))
        assertFalse(AppUpdateChecker.isNewerVersion("v2", "2.123.0"))
        assertFalse(AppUpdateChecker.isNewerVersion("v2.124.0-", "2.123.0"))
    }

    @Test
    fun `daily first open detects newer release via redirect and deduplicates same-day checks`() = runBlocking {
        val redirectHits = AtomicInteger()
        val apiHits = AtomicInteger()
        server.createContext("/nicolasmetter576-lang/rikkihub/releases/latest") { exchange ->
            redirectHits.incrementAndGet()
            exchange.responseHeaders.add(
                "Location",
                "$baseUrl/nicolasmetter576-lang/rikkihub/releases/tag/v2.124.0?ref=test#top",
            )
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.createContext("/repos/nicolasmetter576-lang/rikkihub/releases/latest") { exchange ->
            apiHits.incrementAndGet()
            exchange.sendResponseHeaders(500, -1)
            exchange.close()
        }

        var lastCheckedDay = Long.MIN_VALUE
        var today = 20_800L
        val checker = AppUpdateChecker(
            createClient = { OkHttpClient() },
            isAutoCheckEnabled = { true },
            readLastCheckedDay = { lastCheckedDay },
            writeLastCheckedDay = { lastCheckedDay = it },
            currentVersionProvider = { "2.123.0" },
            todayEpochDay = { today },
            releaseLatestUrl = releaseLatestUrl(),
            apiLatestUrl = apiLatestUrl(),
        )

        checker.checkIfDue()

        val expectedUrl = "$baseUrl/nicolasmetter576-lang/rikkihub/releases/tag/v2.124.0"
        assertEquals(1, redirectHits.get())
        assertEquals(0, apiHits.get())
        assertEquals(20_800L, lastCheckedDay)
        val prompt = checker.pendingPrompt.value
        assertNotNull(prompt)
        assertEquals("v2.124.0", prompt?.tag)
        assertEquals(expectedUrl, prompt?.url)
        assertEquals(UpdateCheckStatus.Available(prompt!!), checker.status.value)

        // Consuming clears pending prompt; stale release does not clear a newer one.
        checker.consumePrompt(ReleaseInfo("v9.9.9", "https://example.invalid"))
        assertEquals(prompt, checker.pendingPrompt.value)
        checker.consumePrompt(prompt)
        assertNull(checker.pendingPrompt.value)

        // Second open on the same day does not hit the network or re-prompt.
        checker.checkIfDue()
        assertEquals(1, redirectHits.get())
        assertNull(checker.pendingPrompt.value)

        // Next calendar day triggers a fresh check.
        today = 20_801L
        checker.checkIfDue()
        assertEquals(2, redirectHits.get())
        assertEquals(20_801L, lastCheckedDay)
        assertEquals("v2.124.0", checker.pendingPrompt.value?.tag)
    }

    @Test
    fun `rejects cross-host redirect and falls back to GitHub API with canonical URL`() = runBlocking {
        server.createContext("/nicolasmetter576-lang/rikkihub/releases/latest") { exchange ->
            exchange.responseHeaders.add(
                "Location",
                "http://evil.example/nicolasmetter576-lang/rikkihub/releases/tag/v9.9.9",
            )
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.createContext("/repos/nicolasmetter576-lang/rikkihub/releases/latest") { exchange ->
            val body = """
                {
                  "tag_name": "v2.125.0",
                  "html_url": "https://evil.example/phish",
                  "draft": false,
                  "prerelease": false
                }
            """.trimIndent().toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }

        var lastCheckedDay = Long.MIN_VALUE
        val checker = AppUpdateChecker(
            createClient = { OkHttpClient() },
            isAutoCheckEnabled = { true },
            readLastCheckedDay = { lastCheckedDay },
            writeLastCheckedDay = { lastCheckedDay = it },
            currentVersionProvider = { "2.123.0" },
            todayEpochDay = { 20_800L },
            releaseLatestUrl = releaseLatestUrl(),
            apiLatestUrl = apiLatestUrl(),
        )

        val status = checker.checkNow()
        val available = status as? UpdateCheckStatus.Available
        assertNotNull("Expected Available status, got $status", available)
        assertEquals("v2.125.0", available!!.release.tag)
        assertEquals("$baseUrl/nicolasmetter576-lang/rikkihub/releases/tag/v2.125.0", available.release.url)
        // Manual check updates status directly without queuing the automatic popup prompt.
        assertNull(checker.pendingPrompt.value)
    }

    @Test
    fun `ignores draft and prerelease API responses`() = runBlocking {
        server.createContext("/nicolasmetter576-lang/rikkihub/releases/latest") { exchange ->
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.createContext("/repos/nicolasmetter576-lang/rikkihub/releases/latest") { exchange ->
            val body = """{"tag_name":"v2.126.0","draft":false,"prerelease":true}""".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }

        val checker = AppUpdateChecker(
            createClient = { OkHttpClient() },
            isAutoCheckEnabled = { true },
            readLastCheckedDay = { Long.MIN_VALUE },
            writeLastCheckedDay = {},
            currentVersionProvider = { "2.123.0" },
            releaseLatestUrl = releaseLatestUrl(),
            apiLatestUrl = apiLatestUrl(),
        )

        assertEquals(UpdateCheckStatus.Failed, checker.checkNow())
        assertNull(checker.pendingPrompt.value)
    }

    @Test
    fun `auto check disabled skips automatic probe while manual check still runs`() = runBlocking {
        val hits = AtomicInteger()
        server.createContext("/nicolasmetter576-lang/rikkihub/releases/latest") { exchange ->
            hits.incrementAndGet()
            exchange.responseHeaders.add(
                "Location",
                "$baseUrl/nicolasmetter576-lang/rikkihub/releases/tag/v2.123.0",
            )
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }

        val checker = AppUpdateChecker(
            createClient = { OkHttpClient() },
            isAutoCheckEnabled = { false },
            readLastCheckedDay = { Long.MIN_VALUE },
            writeLastCheckedDay = {},
            currentVersionProvider = { "2.123.0" },
            releaseLatestUrl = releaseLatestUrl(),
            apiLatestUrl = apiLatestUrl(),
        )

        checker.checkIfDue()
        assertEquals(0, hits.get())
        assertEquals(UpdateCheckStatus.Idle, checker.status.value)

        val manual = checker.checkNow()
        assertEquals(1, hits.get())
        assertEquals(UpdateCheckStatus.UpToDate("v2.123.0"), manual)
        assertNull(checker.pendingPrompt.value)
    }

    @Test
    fun `failed automatic check does not consume daily slot and retries after cooldown`() = runBlocking {
        val shouldFail = AtomicInteger(1)
        val hits = AtomicInteger()
        server.createContext("/nicolasmetter576-lang/rikkihub/releases/latest") { exchange ->
            hits.incrementAndGet()
            if (shouldFail.get() == 1) {
                exchange.sendResponseHeaders(503, -1)
            } else {
                exchange.responseHeaders.add(
                    "Location",
                    "$baseUrl/nicolasmetter576-lang/rikkihub/releases/tag/v2.124.0",
                )
                exchange.sendResponseHeaders(302, -1)
            }
            exchange.close()
        }
        server.createContext("/repos/nicolasmetter576-lang/rikkihub/releases/latest") { exchange ->
            exchange.sendResponseHeaders(503, -1)
            exchange.close()
        }

        var lastCheckedDay = Long.MIN_VALUE
        var clock = 1_000L
        val checker = AppUpdateChecker(
            createClient = { OkHttpClient() },
            isAutoCheckEnabled = { true },
            readLastCheckedDay = { lastCheckedDay },
            writeLastCheckedDay = { lastCheckedDay = it },
            currentVersionProvider = { "2.123.0" },
            todayEpochDay = { 20_800L },
            nowMillis = { clock },
            releaseLatestUrl = releaseLatestUrl(),
            apiLatestUrl = apiLatestUrl(),
            failureCooldownMillis = 60_000L,
        )

        checker.checkIfDue()
        assertEquals(1, hits.get())
        assertEquals(Long.MIN_VALUE, lastCheckedDay)
        // Silent failure must not leave a scary error state on About page.
        assertEquals(UpdateCheckStatus.Idle, checker.status.value)

        // Within cooldown: skipped.
        shouldFail.set(0)
        clock += 10_000L
        checker.checkIfDue()
        assertEquals(1, hits.get())

        // After cooldown: retries and succeeds on the same day.
        clock += 60_000L
        checker.checkIfDue()
        assertEquals(2, hits.get())
        assertEquals(20_800L, lastCheckedDay)
        assertEquals("v2.124.0", checker.pendingPrompt.value?.tag)
    }

    @Test
    fun `concurrent checkIfDue calls deduplicate to one network request`() = runBlocking {
        val hits = AtomicInteger()
        val requestStarted = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        server.createContext("/nicolasmetter576-lang/rikkihub/releases/latest") { exchange ->
            hits.incrementAndGet()
            requestStarted.countDown()
            allowFinish.await(5, TimeUnit.SECONDS)
            exchange.responseHeaders.add(
                "Location",
                "$baseUrl/nicolasmetter576-lang/rikkihub/releases/tag/v2.124.0",
            )
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }

        var lastCheckedDay = Long.MIN_VALUE
        val checker = AppUpdateChecker(
            createClient = { OkHttpClient() },
            isAutoCheckEnabled = { true },
            readLastCheckedDay = { lastCheckedDay },
            writeLastCheckedDay = { lastCheckedDay = it },
            currentVersionProvider = { "2.123.0" },
            todayEpochDay = { 20_800L },
            releaseLatestUrl = releaseLatestUrl(),
            apiLatestUrl = apiLatestUrl(),
        )

        val first = async(Dispatchers.IO) { checker.checkIfDue() }
        assertTrue(requestStarted.await(5, TimeUnit.SECONDS))
        val second = async(Dispatchers.IO) { checker.checkIfDue() }
        allowFinish.countDown()
        awaitAll(first, second)

        assertEquals(1, hits.get())
        assertEquals("v2.124.0", checker.pendingPrompt.value?.tag)
    }
}

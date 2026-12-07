package me.rerere.search

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class SsrfGuardTest {
    private fun stub200(body: String = "<html><title>OK</title><body>hello</body></html>"): Interceptor =
        Interceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody("text/html; charset=utf-8".toMediaType()))
                .build()
        }

    @Test
    fun localHttpFetch_blocksLoopbackPrivateCgnatMappedIpv6AndObfuscatedIps() = runBlocking {
        val original = SearchService.httpClient
        SearchService.httpClient = OkHttpClient.Builder().addInterceptor(stub200()).build()
        try {
            val blockedUrls = listOf(
                "http://127.0.0.1:8080/api/workspaces",
                "http://localhost:8080/api/workspaces",
                "http://sub.localhost/api",
                "http://[::1]:8080/api/workspaces",
                "http://[::ffff:127.0.0.1]:8080/api/workspaces",
                "http://0x7f000001:8080/api",
                "http://2130706433:8080/api",
                "http://0177.0.0.1:8080/api",
                "http://10.0.0.1/secret",
                "http://172.16.0.5/secret",
                "http://192.168.1.1/router",
                "http://169.254.169.254/latest/meta-data",
                "http://100.64.0.1/cgnat",
                "http://mybox.local/api",
            )
            for (url in blockedUrls) {
                val res = LocalHttpFetch.fetch(url)
                assertTrue("Expected SSRF block for $url, got success", res.isFailure)
                assertTrue(
                    "Expected SsrfBlockedException for $url, got ${res.exceptionOrNull()}",
                    res.exceptionOrNull() is SsrfBlockedException,
                )
            }
        } finally {
            SearchService.httpClient = original
        }
    }

    @Test
    fun localHttpFetch_blocks302RedirectToLoopback() = runBlocking {
        val original = SearchService.httpClient
        SearchService.httpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                if (chain.request().url.host == "public.example.com") {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", "http://127.0.0.1:8080/api/workspaces")
                        .body("".toResponseBody())
                        .build()
                } else {
                    stub200().intercept(chain)
                }
            }
            .build()
        try {
            val res = LocalHttpFetch.fetch("https://public.example.com/jump")
            assertTrue(res.isFailure)
            assertTrue("Expected redirect SSRF block, got ${res.exceptionOrNull()}", res.exceptionOrNull() is SsrfBlockedException)
        } finally {
            SearchService.httpClient = original
        }
    }

    @Test
    fun guardingDns_blocksResolvedLoopbackAndMappedIpv6() {
        val fakeBase = OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = when (hostname) {
                    "rebind-loopback.test" -> listOf(
                        InetAddress.getByName("93.184.216.34"),
                        InetAddress.getByName("127.0.0.1"),
                    )
                    "rebind-mapped.test" -> listOf(
                        InetAddress.getByAddress(
                            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 127, 0, 0, 1)
                        )
                    )
                    "lan-searxng.test" -> listOf(InetAddress.getByName("192.168.1.50"))
                    else -> listOf(InetAddress.getByName("93.184.216.34"))
                }
            })
            .build()

        val fullGuarded = SsrfGuard.buildGuardedClient(fakeBase, SsrfPolicy.FULL_PUBLIC_ONLY)
        val loopbackOnly = SsrfGuard.buildGuardedClient(fakeBase, SsrfPolicy.BLOCK_LOOPBACK_ONLY)

        assertTrue(runCatching { fullGuarded.dns.lookup("rebind-loopback.test") }.exceptionOrNull() is SsrfBlockedException)
        assertTrue(runCatching { fullGuarded.dns.lookup("rebind-mapped.test") }.exceptionOrNull() is SsrfBlockedException)
        assertTrue(runCatching { fullGuarded.dns.lookup("lan-searxng.test") }.exceptionOrNull() is SsrfBlockedException)

        // User-authored search script allows LAN SearXNG while still blocking loopback
        assertEquals(1, loopbackOnly.dns.lookup("lan-searxng.test").size)
        assertTrue(runCatching { loopbackOnly.dns.lookup("rebind-loopback.test") }.exceptionOrNull() is SsrfBlockedException)
    }

    @Test
    fun customJsSearch_allowsLanInSearch_butBlocksLanAndLoopbackInScrape() = runBlocking {
        val original = SearchService.httpClient
        SearchService.httpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                val body = if (url.contains("searx")) {
                    """{"items":[{"title":"LAN Result","url":"https://example.com","text":"ok"}]}"""
                } else {
                    """{"urls":[{"url":"$url","content":"secret"}]}"""
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        try {
            val lanSearch = CustomJsSearchService.search(
                params = buildJsonObject { put("query", "hello") },
                commonOptions = SearchCommonOptions(),
                serviceOptions = SearchServiceOptions.CustomJsOptions(
                    searchScript = """
                        function search(q) {
                            const r = fetch("http://192.168.1.50:8888/searx?q=" + q);
                            return r.json();
                        }
                    """.trimIndent(),
                ),
            )
            assertTrue("LAN self-hosted search must succeed, got: ${lanSearch.exceptionOrNull()}", lanSearch.isSuccess)
            assertEquals("LAN Result", lanSearch.getOrThrow().items.single().title)

            val loopbackSearch = CustomJsSearchService.search(
                params = buildJsonObject { put("query", "hello") },
                commonOptions = SearchCommonOptions(),
                serviceOptions = SearchServiceOptions.CustomJsOptions(
                    searchScript = """
                        function search(q) {
                            const r = fetch("http://127.0.0.1:8080/api/workspaces");
                            return r.json();
                        }
                    """.trimIndent(),
                ),
            )
            assertTrue("Loopback in Custom JS search must be blocked", loopbackSearch.isFailure)

            val lanScrape = CustomJsSearchService.scrape(
                params = buildJsonObject {
                    put("urls", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("http://192.168.1.1/admin")) })
                },
                commonOptions = SearchCommonOptions(),
                serviceOptions = SearchServiceOptions.CustomJsOptions(
                    scrapeScript = """
                        function scrape(urls) {
                            const r = fetch(urls[0]);
                            return r.json();
                        }
                    """.trimIndent(),
                ),
            )
            assertTrue("LAN in Custom JS scrape must be blocked", lanScrape.isFailure)
        } finally {
            SearchService.httpClient = original
        }
    }
}

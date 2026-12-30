package me.rerere.search

import android.content.Context
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.InputSchema
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.internal.closeQuietly
import okio.IOException
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
import kotlin.uuid.Uuid

internal const val SEARCH_QUERY_DESCRIPTION =
    "Concise search keywords, not a full sentence. Write them in the language the best sources on the topic " +
        "are written in: usually English for technology, science and international topics; the local language " +
        "for region-specific topics such as local news, policies, communities or products. " +
        "Keep proper nouns, product names and error messages verbatim."

interface SearchService<T : SearchServiceOptions> {
    val name: String

    fun parameters(options: T): InputSchema?

    fun scrapingParameters(options: T): InputSchema?

    @Composable
    fun Description()

    suspend fun search(
        params: JsonObject,
        commonOptions: SearchCommonOptions,
        serviceOptions: T
    ): Result<SearchResult>

    suspend fun scrape(
        params: JsonObject,
        commonOptions: SearchCommonOptions,
        serviceOptions: T
    ): Result<ScrapedResult>

    companion object {
        @Suppress("UNCHECKED_CAST")
        fun <T : SearchServiceOptions> getService(options: T): SearchService<T> {
            return when (options) {
                is SearchServiceOptions.TavilyOptions -> TavilySearchService
                is SearchServiceOptions.ExaOptions -> ExaSearchService
                is SearchServiceOptions.ZhipuOptions -> ZhipuSearchService
                is SearchServiceOptions.DoubaoOptions -> DoubaoSearchService
                is SearchServiceOptions.BingLocalOptions -> BingSearchService
                is SearchServiceOptions.DuckDuckGoOptions -> DuckDuckGoSearchService
                is SearchServiceOptions.SearXNGOptions -> SearXNGService
                is SearchServiceOptions.LinkUpOptions -> LinkUpService
                is SearchServiceOptions.BraveOptions -> BraveSearchService
                is SearchServiceOptions.MetasoOptions -> MetasoSearchService
                is SearchServiceOptions.OllamaOptions -> OllamaSearchService
                is SearchServiceOptions.PerplexityOptions -> PerplexitySearchService
                is SearchServiceOptions.FirecrawlOptions -> FirecrawlSearchService
                is SearchServiceOptions.JinaOptions -> JinaSearchService
                is SearchServiceOptions.BochaOptions -> BochaSearchService
                is SearchServiceOptions.GrokOptions -> GrokSearchService
                is SearchServiceOptions.TinyfishOptions -> TinyfishSearchService
                is SearchServiceOptions.SerperOptions -> SerperSearchService
                is SearchServiceOptions.DeepSeekOptions -> DeepSeekSearchService
                is SearchServiceOptions.KimiOptions -> KimiSearchService
                is SearchServiceOptions.AnySearchOptions -> AnySearchService
                is SearchServiceOptions.CustomJsOptions -> CustomJsSearchService
            } as SearchService<T>
        }

        @Volatile
        internal var httpClient: OkHttpClient = OkHttpClient.Builder()
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()

        @Volatile
        internal var keyRoulette: SearchKeyRoulette = SearchKeyRoulette.default()

        fun init(client: OkHttpClient, context: Context? = null) {
            httpClient = client.newBuilder()
                .callTimeout(60, TimeUnit.SECONDS)
                .build()
            keyRoulette = if (context != null) SearchKeyRoulette.lru(context) else SearchKeyRoulette.default()
        }

        internal val json by lazy {
            Json {
                ignoreUnknownKeys = true
                explicitNulls = false
            }
        }
    }
}

@Serializable
data class SearchCommonOptions(
    val resultSize: Int = 10
)

@Serializable
data class SearchResult(
    val answer: String? = null,
    val items: List<SearchResultItem>,
    val images: List<String> = emptyList(),
    /** Local time at which this result was retrieved; not a publication date. */
    val retrievedAt: String? = null,
) {
    @Serializable
    data class SearchResultItem(
        val title: String,
        val url: String,
        val text: String,
        /** Provider-supplied publication date. Null means that no date was supplied. */
        val publishedDate: String? = null,
        val highlights: List<String> = emptyList(),
    )
}

@Serializable
data class ScrapedResult(
    val urls: List<ScrapedResultUrl>,
    /** Local time at which this result was retrieved; not a publication date. */
    val retrievedAt: String? = null,
)

@Serializable
data class ScrapedResultUrl(
    val url: String,
    val content: String,
    val metadata: ScrapedResultMetadata? = null,
)

@Serializable
data class ScrapedResultMetadata(
    val title: String? = null,
    val description: String? = null,
    val language: String? = null,
    /** Provider-supplied publication date. Null means that no date was supplied. */
    val publishedDate: String? = null,
)

@Serializable
sealed class SearchServiceOptions {
    abstract val id: Uuid

    open val displayName: String
        get() = TYPES[this::class]?.displayName ?: "Unknown"

    /** A selectable search service: its display name and a factory for default options. */
    class Type(val displayName: String, val create: () -> SearchServiceOptions)

    companion object {
        val DEFAULT = DuckDuckGoOptions()

        val TYPES = mapOf(
            DuckDuckGoOptions::class to Type("DuckDuckGo", ::DuckDuckGoOptions),
            BingLocalOptions::class to Type("Bing", ::BingLocalOptions),
            ZhipuOptions::class to Type("智谱", ::ZhipuOptions),
            DoubaoOptions::class to Type("豆包", ::DoubaoOptions),
            TavilyOptions::class to Type("Tavily", ::TavilyOptions),
            ExaOptions::class to Type("Exa", ::ExaOptions),
            SearXNGOptions::class to Type("SearXNG", ::SearXNGOptions),
            LinkUpOptions::class to Type("LinkUp", ::LinkUpOptions),
            BraveOptions::class to Type("Brave", ::BraveOptions),
            MetasoOptions::class to Type("秘塔", ::MetasoOptions),
            OllamaOptions::class to Type("Ollama", ::OllamaOptions),
            PerplexityOptions::class to Type("Perplexity", ::PerplexityOptions),
            FirecrawlOptions::class to Type("Firecrawl", ::FirecrawlOptions),
            JinaOptions::class to Type("Jina", ::JinaOptions),
            BochaOptions::class to Type("博查", ::BochaOptions),
            GrokOptions::class to Type("Grok", ::GrokOptions),
            TinyfishOptions::class to Type("Tinyfish", ::TinyfishOptions),
            SerperOptions::class to Type("Serper", ::SerperOptions),
            DeepSeekOptions::class to Type("DeepSeek", ::DeepSeekOptions),
            KimiOptions::class to Type("Kimi", ::KimiOptions),
            AnySearchOptions::class to Type("AnySearch", ::AnySearchOptions),
            CustomJsOptions::class to Type("Custom JS", ::CustomJsOptions),
        )
    }

    @Serializable
    @SerialName("duckduckgo")
    data class DuckDuckGoOptions(
        override val id: Uuid = Uuid.random()
    ) : SearchServiceOptions()

    @Serializable
    @SerialName("bing_local")
    data class BingLocalOptions(
        override val id: Uuid = Uuid.random()
    ) : SearchServiceOptions()

    @Serializable
    @SerialName("zhipu")
    data class ZhipuOptions(
        override val id: Uuid = Uuid.random(),
        val apiKey: String = "",
    ) : SearchServiceOptions()

    @Serializable
    @SerialName("doubao")
    data class DoubaoOptions(
        override val id: Uuid = Uuid.random(),
        val apiKey: String = "",
        val mode: DoubaoSearchMode = DoubaoSearchMode.CUSTOM,
    ) : SearchServiceOptions()

    @Serializable
    @SerialName("tavily")
    data class TavilyOptions(
        override val id: Uuid = Uuid.random(),
        val apiKey: String = "",
        val depth: String = "advanced",
        val includeAnswer: Boolean = true,
    ) : SearchServiceOptions()

    @Serializable
    @SerialName("exa")
    data class ExaOptions(
        override val id: Uuid = Uuid.random(),
        val apiKey: String = "",
    ) : SearchServiceOptions()

    @Serializable
    @SerialName("searxng")
    data class SearXNGOptions(
        override val id: Uuid = Uuid.random(),
        val url: String = "",
        val engines: String = "",
        val language: String = "",
        val username: String = "",
        val password: String = "",
    ) : SearchServiceOptions()

    @Serializable
    @SerialName("linkup")
    data class LinkUpOptions(
        override val id: Uuid = Uuid.random(),
        val apiKey: String = "",
        val depth: String = "standard",
    ) : SearchServiceOptions()

    @Serializable
    @SerialName("brave")
    data class BraveOptions(
        override val id: Uuid = Uuid.random(),
        val apiKey: String = "",
    ) : SearchServiceOptions()

    @Serializable
    @SerialName("metaso")
    data class MetasoOptions(
        override val id: Uuid = Uuid.random(),
        val apiKey: String = "",
    ) : SearchServiceOptions()

    @Serializable
    @SerialName("ollama")
    data class OllamaOptions(
        override val id: Uuid = Uuid.random(),
        val apiKey: String = "",
    ) : SearchServiceOptions()

    @Serializable
    @SerialName("perplexity")
    data class PerplexityOptions(
        override val id: Uuid = Uuid.random(),
        val apiKey: String = "",
        val maxTokens: Int? = null,
        val maxTokensPerPage: Int? = null,
    ) : SearchServiceOptions()

    @Serializable
    @SerialName("firecrawl")
    data class FirecrawlOptions(
        override val id: Uuid = Uuid.random(),
        val apiKey: String = "",
    ) : SearchServiceOptions()

    @Serializable
    @SerialName("jina")
    data class JinaOptions(
        override val id: Uuid = Uuid.random(),
        val apiKey: String = "",
        val searchUrl: String = "https://s.jina.ai/",
        val scrapeUrl: String = "https://r.jina.ai/",
    ) : SearchServiceOptions()

    @Serializable
    @SerialName("bocha")
    data class BochaOptions(
        override val id: Uuid = Uuid.random(),
        val apiKey: String = "",
        val summary: Boolean = true,
    ) : SearchServiceOptions()

    @Serializable
    @SerialName("grok")
    data class GrokOptions(
        override val id: Uuid = Uuid.random(),
        val apiKey: String = "",
        val model: String = "grok-4-1-fast-non-reasoning",
        val customUrl: String = "https://api.x.ai/v1/responses",
        val systemPrompt: String = "You are a helpful search assistant. Search the web to find accurate and up-to-date information for the user's query. Provide a comprehensive answer with citations.",
    ) : SearchServiceOptions()

    @Serializable
    @SerialName("tinyfish")
    data class TinyfishOptions(
        override val id: Uuid = Uuid.random(),
        val apiKey: String = "",
    ) : SearchServiceOptions()

    @Serializable
    @SerialName("serper")
    data class SerperOptions(
        override val id: Uuid = Uuid.random(),
        val apiKey: String = "",
    ) : SearchServiceOptions()

    @Serializable
    @SerialName("deepseek")
    data class DeepSeekOptions(
        override val id: Uuid = Uuid.random(),
        val apiKey: String = "",
    ) : SearchServiceOptions()

    @Serializable
    @SerialName("kimi")
    data class KimiOptions(
        override val id: Uuid = Uuid.random(),
        val apiKey: String = "",
        val baseUrl: String = KimiSearchService.DEFAULT_BASE_URL,
    ) : SearchServiceOptions()

    @Serializable
    @SerialName("anysearch")
    data class AnySearchOptions(
        override val id: Uuid = Uuid.random(),
        /** 可留空，留空时使用按 IP 限制的匿名额度 */
        val apiKey: String = "",
    ) : SearchServiceOptions()

    @Serializable
    @SerialName("custom_js")
    data class CustomJsOptions(
        override val id: Uuid = Uuid.random(),
        val name: String = "",
        val searchScript: String = DEFAULT_SEARCH_SCRIPT,
        val scrapeScript: String = "",
    ) : SearchServiceOptions() {
        override val displayName: String
            get() = name.ifBlank { "Custom JS" }
        companion object {
            const val DEFAULT_SCRAPE_SCRIPT = """// Implement scrape(urls) function
// urls is an array of URL strings
// Use fetch(url, options?) for HTTP requests
// fetch() returns { status, ok, text(), json() }
// Return { urls: [{ url, content, metadata?: { title?, description?, language? } }] }

function scrape(urls) {
  return {
    urls: urls.map(function(url) {
      const res = fetch(url);
      const body = res.text();
      return { url: url, content: body };
    })
  };
}"""

            const val DEFAULT_SEARCH_SCRIPT = """// Implement search(query, resultSize) function
// Use fetch(url, options?) for HTTP requests
// fetch() returns { status, ok, text(), json() }
// Return { items: [{ title, url, text }], answer?: string }

function search(query, resultSize) {
  const encoded = encodeURIComponent(query);
  const res = fetch("https://example.com/search?q=" + encoded + "&limit=" + resultSize);
  const data = res.json();
  return {
    items: data.results.map(function(r) {
      return { title: r.title, url: r.url, text: r.snippet };
    })
  };
}"""
        }
    }
}

@Serializable
enum class DoubaoSearchMode {
    @SerialName("global")
    GLOBAL,

    @SerialName("custom")
    CUSTOM,
}

internal suspend fun Call.await(): Response {
    return suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation {
            cancel()
        }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) {
                    continuation.resumeWithException(e)
                }
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resume(response) { cause, _, _ ->
                    response.closeQuietly()
                }
            }
        })
    }
}

@Composable
internal fun DescriptionLink(
    url: String,
    label: @Composable () -> Unit = { Text(stringResource(R.string.click_to_get_api_key)) },
) {
    val uriHandler = LocalUriHandler.current
    TextButton(onClick = { uriHandler.openUri(url) }) {
        label()
    }
}

internal interface SearchKeyRoulette {
    fun next(keys: String, providerId: String = ""): String

    companion object {
        fun default(): SearchKeyRoulette = DefaultSearchKeyRoulette()
        fun lru(context: Context): SearchKeyRoulette = LruSearchKeyRoulette(context)
    }
}

private val SEARCH_SPLIT_KEY_REGEX = "[\\s,]+".toRegex()

private fun splitSearchKeys(keys: String): List<String> = keys
    .split(SEARCH_SPLIT_KEY_REGEX)
    .map { it.trim() }
    .filter { it.isNotBlank() }
    .distinct()

private class DefaultSearchKeyRoulette : SearchKeyRoulette {
    override fun next(keys: String, providerId: String): String {
        val list = splitSearchKeys(keys)
        return if (list.isNotEmpty()) list.random() else ""
    }
}

private const val SEARCH_LRU_CACHE_FILE = "lru_key_roulette.json"
private const val SEARCH_EXPIRE_DURATION_MS = 24 * 60 * 60 * 1000L
private const val SEARCH_PERSIST_DEBOUNCE_MS = 2_000L

private object SearchLruFileLock
private var searchSharedCache: MutableMap<String, MutableMap<String, Long>>? = null
private var searchSharedCacheDir: File? = null
private var searchDirty = false
private var searchPersistJob: Job? = null
private val searchPersistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

private class LruSearchKeyRoulette(
    private val context: Context,
) : SearchKeyRoulette {
    override fun next(keys: String, providerId: String): String {
        val list = splitSearchKeys(keys)
        if (list.isEmpty()) return ""

        synchronized(SearchLruFileLock) {
            val now = System.currentTimeMillis()
            val allCache = ensureLoaded()
            val providerCache = (allCache[providerId] ?: emptyMap())
                .filter { (k, lastUsed) -> k in list && now - lastUsed < SEARCH_EXPIRE_DURATION_MS }
                .toMutableMap()

            val selected = list.firstOrNull { it !in providerCache }
                ?: providerCache.minByOrNull { it.value }!!.key

            providerCache[selected] = now
            allCache[providerId] = providerCache
            allCache.entries.removeIf { (id, cache) ->
                id != providerId && cache.values.all { now - it >= SEARCH_EXPIRE_DURATION_MS }
            }

            searchDirty = true
            schedulePersistLocked()
            return selected
        }
    }

    private fun ensureLoaded(): MutableMap<String, MutableMap<String, Long>> {
        searchSharedCache?.let { return it }
        val loaded = loadCache().mapValuesTo(mutableMapOf()) { (_, v) -> v.toMutableMap() }
        searchSharedCache = loaded
        searchSharedCacheDir = context.cacheDir
        return loaded
    }

    private fun schedulePersistLocked() {
        if (searchPersistJob?.isActive == true) return
        searchPersistJob = searchPersistScope.launch {
            delay(SEARCH_PERSIST_DEBOUNCE_MS)
            synchronized(SearchLruFileLock) {
                if (!searchDirty) return@launch
                searchDirty = false
                searchSharedCache?.let { saveCache(it) }
            }
        }
    }

    private fun loadCache(): Map<String, Map<String, Long>> = try {
        val file = File(context.cacheDir, SEARCH_LRU_CACHE_FILE)
        if (!file.exists()) emptyMap() else Json.decodeFromString(file.readText())
    } catch (_: Exception) {
        emptyMap()
    }

    private fun saveCache(cache: Map<String, Map<String, Long>>) {
        try {
            val dir = searchSharedCacheDir ?: context.cacheDir
            File(dir, SEARCH_LRU_CACHE_FILE).writeText(Json.encodeToString(cache))
        } catch (_: Exception) {
        }
    }
}

package me.rerere.search

import androidx.compose.runtime.Composable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.search.SearchResult.SearchResultItem
import me.rerere.search.SearchService.Companion.httpClient
import me.rerere.search.SearchService.Companion.json
import me.rerere.search.SearchService.Companion.keyRoulette
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

object TinyfishSearchService : SearchService<SearchServiceOptions.TinyfishOptions> {
    override val name: String = "Tinyfish"

    @Composable
    override fun Description() {
        DescriptionLink("https://agent.tinyfish.ai/api-keys")
    }

    override fun parameters(options: SearchServiceOptions.TinyfishOptions): InputSchema? =
        InputSchema.Obj(
            properties = buildJsonObject {
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", SEARCH_QUERY_DESCRIPTION)
                })
                put("purpose", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Optional. The goal the results will be used for, e.g. \"Find an open-source library for parsing PDF invoices in Python\". Improves result relevance."
                    )
                })
            },
            required = listOf("query")
        )

    override fun scrapingParameters(options: SearchServiceOptions.TinyfishOptions): InputSchema? =
        InputSchema.Obj(
            properties = buildJsonObject {
                put("url", buildJsonObject {
                    put("type", "string")
                    put("description", "url to scrape")
                })
            },
            required = listOf("url")
        )

    override suspend fun search(
        params: JsonObject,
        commonOptions: SearchCommonOptions,
        serviceOptions: SearchServiceOptions.TinyfishOptions
    ): Result<SearchResult> = withContext(Dispatchers.IO) {
        runCatching {
            val query = params["query"]?.jsonPrimitive?.content ?: error("query is required")
            val purpose = params["purpose"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            val url = buildString {
                append("https://api.search.tinyfish.ai")
                append("?query=${java.net.URLEncoder.encode(query, "UTF-8")}")
                if (purpose != null) {
                    append("&purpose=${java.net.URLEncoder.encode(purpose, "UTF-8")}")
                }
            }

            val apiKey = keyRoulette.next(serviceOptions.apiKey, serviceOptions.id.toString())
            val request = Request.Builder()
                .url(url)
                .addHeader("X-API-Key", apiKey)
                .build()

            httpClient.newCall(request).await().use { response ->
                if (response.isSuccessful) {
                    val responseBody = response.body.string()
                    val searchResponse = json.decodeFromString<TinyfishSearchResponse>(responseBody)

                    val items = searchResponse.results.map { result ->
                        SearchResultItem(
                            title = result.title,
                            url = result.url,
                            text = result.snippet
                        )
                    }

                    return@withContext Result.success(
                        SearchResult(
                            answer = null,
                            items = items
                        )
                    )
                } else {
                    error("Tinyfish search failed with code ${response.code}: ${response.body.string().take(500)}")
                }
            }
        }
    }

    override suspend fun scrape(
        params: JsonObject,
        commonOptions: SearchCommonOptions,
        serviceOptions: SearchServiceOptions.TinyfishOptions
    ): Result<ScrapedResult> = withContext(Dispatchers.IO) {
        runCatching {
            val url = params["url"]?.jsonPrimitive?.content ?: error("url is required")
            val body = buildJsonObject {
                put("urls", kotlinx.serialization.json.buildJsonArray {
                    add(kotlinx.serialization.json.JsonPrimitive(url))
                })
                put("format", "markdown")
            }

            val apiKey = keyRoulette.next(serviceOptions.apiKey, serviceOptions.id.toString())
            val request = Request.Builder()
                .url("https://api.fetch.tinyfish.ai")
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .addHeader("X-API-Key", apiKey)
                .build()

            httpClient.newCall(request).await().use { response ->
                if (response.isSuccessful) {
                    val responseBody = response.body.string()
                    val fetchResponse = json.decodeFromString<TinyfishFetchResponse>(responseBody)

                    return@withContext Result.success(
                        ScrapedResult(
                            urls = fetchResponse.results.map {
                                ScrapedResultUrl(
                                    url = it.url,
                                    content = it.text ?: "",
                                    metadata = ScrapedResultMetadata(
                                        title = it.title,
                                        description = it.description,
                                        language = it.language,
                                    )
                                )
                            }
                        )
                    )
                } else {
                    error("Tinyfish fetch failed with code ${response.code}: ${response.body.string().take(500)}")
                }
            }
        }
    }

    @Serializable
    data class TinyfishSearchResponse(
        val query: String? = null,
        val results: List<TinyfishSearchResultItem> = emptyList(),
        @SerialName("total_results")
        val totalResults: Int? = null,
        val page: Int? = null,
    )

    @Serializable
    data class TinyfishSearchResultItem(
        val position: Int? = null,
        @SerialName("site_name")
        val siteName: String? = null,
        val title: String,
        val snippet: String = "",
        val url: String,
    )

    @Serializable
    data class TinyfishFetchResponse(
        val results: List<TinyfishFetchResultItem> = emptyList(),
        val errors: List<TinyfishFetchError> = emptyList(),
    )

    @Serializable
    data class TinyfishFetchResultItem(
        val url: String,
        @SerialName("final_url")
        val finalUrl: String? = null,
        val title: String? = null,
        val description: String? = null,
        val language: String? = null,
        val text: String? = null,
    )

    @Serializable
    data class TinyfishFetchError(
        val url: String? = null,
        val error: String? = null,
    )
}

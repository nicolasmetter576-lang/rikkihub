package me.rerere.rikkihub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.search.SearchServiceOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchToolsTest {
    @Test
    fun `exa search tool exposes optional evidence parameters`() {
        val settings = Settings(
            searchServices = listOf(SearchServiceOptions.ExaOptions()),
            searchServiceSelected = 0,
        )
        val searchTool = createSearchTools(settings).single { it.name == "search_web" }
        val schema = searchTool.parameters() as InputSchema.Obj

        assertEquals(listOf("query"), schema.required)
        assertTrue(schema.properties.containsKey("startPublishedDate"))
        assertTrue(schema.properties.containsKey("endPublishedDate"))
        assertTrue(schema.properties.containsKey("includeDomains"))
        assertTrue(schema.properties.containsKey("excludeDomains"))
        assertTrue(schema.properties.containsKey("maxAgeHours"))
    }

    @Test
    fun `exa scrape tool keeps url required and freshness optional`() {
        val settings = Settings(
            searchServices = listOf(SearchServiceOptions.ExaOptions()),
            searchServiceSelected = 0,
        )
        val scrapeTool = createSearchTools(settings).single { it.name == "scrape_web" }
        val schema = scrapeTool.parameters() as InputSchema.Obj

        assertEquals(listOf("url"), schema.required)
        assertTrue(schema.properties.containsKey("maxAgeHours"))
    }

    @Test
    fun `custom js scrape tool runs the script with the urls array it declares`() = runBlocking<Unit> {
        val settings = Settings(
            searchServices = listOf(
                SearchServiceOptions.CustomJsOptions(
                    scrapeScript = """
                        function scrape(urls) {
                            return {urls: [{url: urls[0], content: "page of " + urls.length}]};
                        }
                    """.trimIndent(),
                ),
            ),
            searchServiceSelected = 0,
        )
        val scrapeTool = createSearchTools(settings).single { it.name == "scrape_web" }
        assertEquals(listOf("urls"), (scrapeTool.parameters() as InputSchema.Obj).required)

        val parts = scrapeTool.execute(buildJsonObject {
            put("urls", buildJsonArray { add("https://example.com"); add("https://example.org") })
        })

        val payload = Json.parseToJsonElement((parts.single() as UIMessagePart.Text).text).jsonObject
        val scraped = payload.getValue("urls").jsonArray.single().jsonObject
        assertEquals("https://example.com", scraped.getValue("url").jsonPrimitive.content)
        assertEquals("page of 2", scraped.getValue("content").jsonPrimitive.content)
    }
}

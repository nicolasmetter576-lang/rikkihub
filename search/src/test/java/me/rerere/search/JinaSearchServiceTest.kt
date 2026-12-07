package me.rerere.search

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.InputSchema
import org.junit.Assert.assertEquals
import org.junit.Test

class JinaSearchServiceTest {
    @Test
    fun `scrape without a url names the url parameter its schema declares`() = runBlocking<Unit> {
        val options = SearchServiceOptions.JinaOptions()
        val declared = (JinaSearchService.scrapingParameters(options) as InputSchema.Obj).required
        assertEquals(listOf("url"), declared)

        val error = JinaSearchService.scrape(JsonObject(emptyMap()), SearchCommonOptions(), options)
            .exceptionOrNull()

        assertEquals("url is required", error?.message)
    }
}

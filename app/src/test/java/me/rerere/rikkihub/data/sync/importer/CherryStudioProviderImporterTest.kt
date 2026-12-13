package me.rerere.rikkihub.data.sync.importer

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class CherryStudioProviderImporterTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun read(providers: String): List<ProviderSetting> {
        val persisted = buildJsonObject { put("llm", """{"providers":$providers}""") }
        val data = buildJsonObject {
            putJsonObject("localStorage") { put("persist:cherry-studio", persisted.toString()) }
        }
        val backup = temporaryFolder.newFile()
        ZipOutputStream(backup.outputStream()).use {
            it.putNextEntry(ZipEntry("data.json"))
            it.write(data.toString().toByteArray())
            it.closeEntry()
        }
        return CherryStudioProviderImporter.importProviders(backup)
    }

    private val valid = """{"apiKey":"SENTINEL","models":[{"id":"demo","endpoint_type":"openai-response"}]}"""

    @Test
    fun `null provider lists and missing credentials produce no providers`() {
        assertTrue(read("null").isEmpty())
        assertTrue(read("""[{"apiKey":"  ","models":null}]""").isEmpty())
    }

    @Test
    fun `reject null models before deduplication in either order`() {
        val bad = """{"apiKey":"SENTINEL","models":null}"""
        for ((index, items) in listOf("$bad,$valid", "$valid,$bad").withIndex()) {
            val failure = assertThrows(IllegalArgumentException::class.java) { read("[null,$items]") }
            assertTrue(failure.message!!.contains("providers[${index + 1}].models"))
            assertFalse(failure.stackTraceToString().contains("SENTINEL"))
        }
    }

    @Test
    fun `missing or empty models keep first provider and endpoint inference`() {
        for (first in listOf("""{"apiKey":"SENTINEL"}""", """{"apiKey":"SENTINEL","models":[]}""")) {
            assertFalse((read("[$first,$valid]").single() as ProviderSetting.OpenAI).useResponseApi)
            val provider = read("[$valid,$first]").single() as ProviderSetting.OpenAI
            assertTrue(provider.useResponseApi)
            assertEquals("demo", provider.models.single().modelId)
        }
    }
}

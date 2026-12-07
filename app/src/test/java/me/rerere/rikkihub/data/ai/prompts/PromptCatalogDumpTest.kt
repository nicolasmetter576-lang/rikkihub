package me.rerere.rikkihub.data.ai.prompts

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkihub.data.ai.tools.BuiltinToolCatalog
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 把目录里全部规格的默认文字导出到 build/prompt-dump/catalog.json，供生成内置模板资源时取英文原文。 */
class PromptCatalogDumpTest {
    @Test
    fun dumpCatalog() {
        val specs = BuiltinToolCatalog.all.map { spec ->
            JsonObject(
                mapOf(
                    "id" to JsonPrimitive(spec.id),
                    "category" to JsonPrimitive(spec.category.name),
                    "isTool" to JsonPrimitive(spec.isTool),
                    "renamable" to JsonPrimitive(spec.renamable),
                    "variantOf" to (spec.variantOf?.let(::JsonPrimitive) ?: JsonNull),
                    "defaultName" to JsonPrimitive(spec.defaultName),
                    "description" to JsonPrimitive(spec.defaultDescription),
                    "systemPrompt" to (spec.defaultSystemPrompt?.let(::JsonPrimitive) ?: JsonNull),
                    "mergeSystemPrompt" to JsonPrimitive(spec.mergeSystemPrompt),
                    "placeholders" to JsonArray(spec.placeholders.map(::JsonPrimitive)),
                ),
            )
        }
        val out = File("build/prompt-dump").apply { mkdirs() }.resolve("catalog.json")
        out.writeText(Json { prettyPrint = true }.encodeToString(JsonArray.serializer(), JsonArray(specs)))
        assertTrue(specs.isNotEmpty())
    }
}

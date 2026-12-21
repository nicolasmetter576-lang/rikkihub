package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.stream.DecodeResult
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.provider.stream.StreamChunkDecoder
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.util.json
import java.io.IOException

/** Both Codex transports use the same item ledger. A text item's phase may arrive only at item.done. */
class CodexEvents(
    private val account: String,
    interrupted: (IOException) -> Exception,
) : StreamChunkDecoder {
    private val delegate = ResponseApiStreamDecoder(interrupted)
    private val text = mutableMapOf<String, StringBuilder>()
    private val phases = mutableMapOf<String, String>()
    private val done = mutableSetOf<String>()
    private val citations = linkedSetOf<UIMessageAnnotation.UrlCitation>()
    private val items = sortedMapOf<Int, JsonObject>()
    var completedOutput: List<JsonObject> = emptyList()
        private set
    var responseId: String? = null
        private set
    var confirmedModel: String? = null
        private set
    var confirmedTier: String? = null
        private set
    private var meaningful = false

    override fun onClosed() = delegate.onClosed()

    override fun accept(event: SseEvent): DecodeResult {
        if (event.data.trim() == "[DONE]") return delegate.accept(event)
        val data = json.parseToJsonElement(event.data).jsonObject
        val type = data.field("type")
        val item = data["item"] as? JsonObject
        val id = item?.field("id") ?: data.field("item_id")
        val index = (data["output_index"] as? JsonPrimitive)?.intOrNull
        val chunks = mutableListOf<StreamChunk>()
        when (type) {
            "response.output_item.added" -> if (id != null) item?.field("phase")?.let { phases[id] = it }
            "response.output_text.delta" -> {
                val part = (data["content_index"] as? JsonPrimitive)?.intOrNull ?: 0
                text.getOrPut("$id:text:$part") { StringBuilder() }.append(data.field("delta").orEmpty())
            }
            "response.content_part.done", "response.output_text.done" -> {
                val part = data["part"] as? JsonObject
                if (type == "response.content_part.done" && part?.field("type") != "output_text") return DecodeResult()
                val full = data.field("text") ?: part?.field("text") ?: return DecodeResult()
                val indexInMessage = (data["content_index"] as? JsonPrimitive)?.intOrNull ?: 0
                val key = "$id:text:$indexInMessage"
                val prefix = text.getOrPut(key) { StringBuilder() }
                if (full.length <= prefix.length || !full.startsWith(prefix)) return DecodeResult()
                val suffix = full.drop(prefix.length)
                prefix.append(suffix)
                if (suffix.isNotBlank()) meaningful = true
                return DecodeResult(listOf(StreamChunk.TextDelta(key, suffix)))
            }
            "response.output_text.annotation.added" -> {
                addCitation(data["annotation"] as? JsonObject, chunks)
                return DecodeResult(chunks)
            }
            "response.output_item.done" -> if (item != null) {
                if (item.field("type") == "image_generation_call" && item.field("result").isNullOrBlank() &&
                    item.field("status") !in setOf("failed", "cancelled")) return DecodeResult()
                if (index != null) items[index] = item
                if (id != null && !done.add(id) && item.field("type") == "message") return DecodeResult()
                finishText(item, chunks)
            }
            "response.completed", "response.incomplete" -> {
                val response = data["response"] as? JsonObject ?: error("Missing Codex response")
                val output = (response["output"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
                if (type == "response.completed") {
                    check(response.field("status") in listOf(null, "completed")) { "Codex response not complete" }
                    responseId = (response["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
                    completedOutput = output.ifEmpty { items.values.toList() }
                    output.forEachIndexed { position, value ->
                        if (value.field("id") in done || position in items) return@forEachIndexed
                        finishText(value, chunks)
                        if (value.field("type") != "message") {
                            val snapshot = buildJsonObject {
                                put("type", "response.output_item.done")
                                put("output_index", position)
                                put("item", value)
                            }
                            chunks += delegate.acceptPayload(snapshot).chunks
                        }
                    }
                    check(meaningful || chunks.any { it.isOutput() }) { "Codex returned an empty response" }
                }
                confirmedModel = response.field("model")?.takeIf { it.isNotBlank() }
                confirmedTier = response.field("service_tier")?.takeIf { it.isNotBlank() }
            }
        }
        val result = delegate.acceptPayload(data)
        chunks += result.chunks
        if (!meaningful && chunks.any { it.isOutput() }) meaningful = true
        return DecodeResult(chunks.map { chunk ->
            when (chunk) {
                is StreamChunk.ReasoningEnd -> chunk.copy(metadata = JsonObject(
                    chunk.metadata.orEmpty() + ("codex_account" to JsonPrimitive(account))
                ))
                is StreamChunk.ServerToolEnd -> chunk.copy(metadata = JsonObject(
                    chunk.metadata.orEmpty() + ("codex_account" to JsonPrimitive(account))
                ))
                else -> chunk
            }
        }, result.completed)
    }

    private fun StreamChunk.isOutput() = when (this) {
        is StreamChunk.TextDelta -> text.isNotBlank()
        is StreamChunk.ToolCallStart, is StreamChunk.ToolCallEnd, is StreamChunk.ImageSnapshot -> true
        else -> false
    }

    private fun finishText(item: JsonObject, chunks: MutableList<StreamChunk>) {
        if (item.field("type") != "message") return
        val id = item.field("id") ?: return
        val phase = item.field("phase") ?: phases[id]
        (item["content"] as? JsonArray)?.forEachIndexed { index, part ->
            if (part !is JsonObject) return@forEachIndexed
            val full = part.field("text") ?: part.field("refusal") ?: return@forEachIndexed
            val key = "$id:text:$index"
            val previous = text[key]
            if (previous != null && !full.startsWith(previous)) {
                if (previous.startsWith(full)) return@forEachIndexed
                error("Conflicting Codex text snapshot")
            }
            val suffix = full.drop(previous?.length ?: 0)
            val metadata = buildJsonObject {
                if (phase == "commentary" || phase == "final_answer") put("phase", phase)
                put("codex_item", id)
            }
            if (previous == null) chunks += StreamChunk.TextStart(key, metadata)
            chunks += StreamChunk.TextDelta(key, suffix, metadata)
            chunks += StreamChunk.TextEnd(key)
            (part["annotations"] as? JsonArray)?.forEach { addCitation(it as? JsonObject, chunks) }
        }
    }

    private fun addCitation(data: JsonObject?, chunks: MutableList<StreamChunk>) {
        if (data?.field("type") != "url_citation") return
        val url = data.field("url") ?: return
        if (!url.startsWith("https://") && !url.startsWith("http://")) return
        val citation = UIMessageAnnotation.UrlCitation(data.field("title") ?: url, url)
        if (citations.add(citation)) chunks += StreamChunk.Annotations(listOf(citation))
    }

    private fun JsonObject.field(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
}

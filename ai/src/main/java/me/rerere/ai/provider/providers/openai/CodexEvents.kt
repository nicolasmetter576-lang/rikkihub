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
    private val delegate = ResponseApiStreamDecoder(interrupted, strictImageSettlement = true)
    private val text = mutableMapOf<String, StringBuilder>()
    private val endedTextKeys = mutableSetOf<String>()
    private val phases = mutableMapOf<String, String>()
    private val doneMessages = mutableSetOf<String>()
    private val doneNonMessages = mutableSetOf<String>()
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
    val hasImageGeneration: Boolean
        get() = delegate.hasImageGeneration
    val failedImageCount: Int
        get() = delegate.failedImageCount
    val partialImageFailure: Boolean
        get() = failedImageCount > 0
    private var meaningful = false

    override fun onClosed() = delegate.onClosed()

    override fun accept(event: SseEvent): DecodeResult {
        if (delegate.isFinished) return DecodeResult(completed = true)
        if (event.data.trim() == "[DONE]") return delegate.accept(event)
        val data = try {
            json.parseToJsonElement(event.data).jsonObject
        } catch (error: Throwable) {
            delegate.abort()
            throw error
        }
        return try {
            acceptObject(data)
        } catch (error: Throwable) {
            delegate.abort()
            throw error
        }
    }

    private fun acceptObject(data: JsonObject): DecodeResult {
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
                val emitted = listOf<StreamChunk>(StreamChunk.TextDelta(key, suffix))
                return DecodeResult(emitted)
            }
            "response.output_text.annotation.added" -> {
                addCitation(data["annotation"] as? JsonObject, chunks)
                return DecodeResult(chunks)
            }
            "response.output_item.done" -> if (item != null) {
                when (item.field("type")) {
                    "image_generation_call" -> {
                        if (index != null &&
                            !item.field("result").isNullOrBlank() &&
                            item.field("status") !in FAILED_IMAGE_STATUSES
                        ) {
                            items[index] = stripImageResult(item)
                        }
                    }
                    "message" -> {
                        if (index != null) items[index] = item
                        if (id != null) item.field("phase")?.let { phases[id] = it }
                        val alreadyDone = id != null && id in doneMessages
                        val produced = finishText(item, chunks)
                        if (alreadyDone && chunks.isEmpty()) return DecodeResult()
                        if (id != null && produced) doneMessages.add(id)
                    }
                    else -> {
                        if (index != null) items[index] = item
                        val key = id ?: item.field("call_id")
                        if (key != null) doneNonMessages.add(key)
                    }
                }
            }
            "response.completed" -> {
                val response = data["response"] as? JsonObject ?: error("Missing Codex response")
                check(response.field("status") in listOf(null, "completed")) { "Codex response not complete" }
                val output = (response["output"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
                responseId = (response["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
                completedOutput = output.ifEmpty { items.values.toList() }.map(::stripImageResult)
                confirmedModel = response.field("model")?.takeIf { it.isNotBlank() }
                confirmedTier = response.field("service_tier")?.takeIf { it.isNotBlank() }

                output.forEachIndexed { position, value ->
                    val itemType = value.field("type")
                    val itemId = value.field("id")
                    when (itemType) {
                        "message" -> {
                            // 即使同一 message ID 先前收到过空/部分 output_item.done，
                            // 仍按已收文本前缀安全补尾并去重，绝不漏掉 response.completed 才补全的正文。
                            val produced = finishText(value, chunks)
                            if (itemId != null && produced) doneMessages.add(itemId)
                        }
                        "image_generation_call" -> {
                            val snapshot = buildJsonObject {
                                put("type", "response.output_item.done")
                                put("output_index", position)
                                put("item", value)
                            }
                            chunks += delegate.acceptPayload(snapshot).chunks
                        }
                        "function_call" -> {
                            val key = itemId ?: value.field("call_id")
                            val canRecover = value.field("status") in setOf(null, "completed")
                            val alreadyDone = key != null && key in doneNonMessages
                            if (canRecover && !alreadyDone) {
                                key?.let { doneNonMessages.add(it) }
                                val snapshot = buildJsonObject {
                                    put("type", "response.output_item.done")
                                    put("output_index", position)
                                    put("item", value)
                                }
                                chunks += delegate.acceptPayload(snapshot).chunks
                            }
                        }
                        else -> {
                            val alreadyDone = itemId != null && !doneNonMessages.add(itemId)
                            if (!alreadyDone) {
                                val snapshot = buildJsonObject {
                                    put("type", "response.output_item.done")
                                    put("output_index", position)
                                    put("item", value)
                                }
                                chunks += delegate.acceptPayload(snapshot).chunks
                            }
                        }
                    }
                }
                if (!meaningful && chunks.any { it.isOutput() }) meaningful = true

                val result = delegate.acceptCompleted(
                    payload = data,
                    externalHasOutput = meaningful,
                    requireNonEmptyOutput = true,
                    recoverFromOutput = false,
                )
                chunks += result.chunks
                if (!meaningful && chunks.any { it.isOutput() }) meaningful = true
                return DecodeResult(chunks.tagCodexAccount(), result.completed)
            }
            "response.incomplete" -> {
                val response = data["response"] as? JsonObject ?: error("Missing Codex response")
                confirmedModel = response.field("model")?.takeIf { it.isNotBlank() }
                confirmedTier = response.field("service_tier")?.takeIf { it.isNotBlank() }
            }
        }
        val result = delegate.acceptPayload(data)
        chunks += result.chunks
        if (!meaningful && chunks.any { it.isOutput() }) meaningful = true
        return DecodeResult(chunks.tagCodexAccount(), result.completed)
    }

    private fun List<StreamChunk>.tagCodexAccount(): List<StreamChunk> = map { chunk ->
        when (chunk) {
            is StreamChunk.ReasoningEnd -> chunk.copy(metadata = JsonObject(
                chunk.metadata.orEmpty() + ("codex_account" to JsonPrimitive(account))
            ))
            is StreamChunk.ServerToolEnd -> chunk.copy(metadata = JsonObject(
                chunk.metadata.orEmpty() + ("codex_account" to JsonPrimitive(account))
            ))
            else -> chunk
        }
    }

    private fun stripImageResult(item: JsonObject): JsonObject =
        if (item.field("type") == "image_generation_call" && "result" in item) {
            JsonObject(item - "result")
        } else {
            item
        }

    private fun StreamChunk.isOutput() = when (this) {
        is StreamChunk.TextDelta -> text.isNotBlank()
        is StreamChunk.ImageSnapshot -> !isTemporaryPreview
        else -> false
    }

    private fun finishText(item: JsonObject, chunks: MutableList<StreamChunk>): Boolean {
        if (item.field("type") != "message") return false
        val id = item.field("id") ?: return false
        val phase = item.field("phase") ?: phases[id]
        var hasContent = false
        (item["content"] as? JsonArray)?.forEachIndexed { index, part ->
            if (part !is JsonObject) return@forEachIndexed
            val full = part.field("text") ?: part.field("refusal") ?: return@forEachIndexed
            val key = "$id:text:$index"
            val previous = text[key]
            if (previous != null && !full.startsWith(previous)) {
                if (previous.startsWith(full)) {
                    if (previous.isNotEmpty()) hasContent = true
                    return@forEachIndexed
                }
                error("Conflicting Codex text snapshot")
            }
            if (full.isNotEmpty()) hasContent = true
            val suffix = full.drop(previous?.length ?: 0)
            val alreadyEnded = key in endedTextKeys
            if (previous == null && full.isEmpty()) {
                (part["annotations"] as? JsonArray)?.forEach { addCitation(it as? JsonObject, chunks) }
                return@forEachIndexed
            }
            if (alreadyEnded && suffix.isEmpty()) {
                (part["annotations"] as? JsonArray)?.forEach { addCitation(it as? JsonObject, chunks) }
                return@forEachIndexed
            }
            text.getOrPut(key) { StringBuilder() }.append(suffix)
            val metadata = buildJsonObject {
                if (phase == "commentary" || phase == "final_answer") put("phase", phase)
                put("codex_item", id)
            }
            if (previous == null || alreadyEnded) chunks += StreamChunk.TextStart(key, metadata)
            chunks += StreamChunk.TextDelta(key, suffix, metadata)
            chunks += StreamChunk.TextEnd(key)
            endedTextKeys.add(key)
            (part["annotations"] as? JsonArray)?.forEach { addCitation(it as? JsonObject, chunks) }
        }
        return hasContent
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

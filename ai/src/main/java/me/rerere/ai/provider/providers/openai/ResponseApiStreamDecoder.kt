package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.GenerationTrace
import me.rerere.ai.provider.TextRequestCapture
import me.rerere.ai.provider.providers.deepseek.extractJsonTitleString
import me.rerere.ai.provider.stream.DecodeResult
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.provider.stream.StreamChunkDecoder
import me.rerere.ai.provider.stream.ToolStreamProtocolException
import me.rerere.ai.ui.IMAGE_STAGE_PENDING
import me.rerere.ai.ui.IMAGE_STAGE_PREVIEW
import me.rerere.ai.ui.OpenAIReasoningMetadata
import me.rerere.ai.ui.ReasoningType
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.imageStageMetadata
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.json
import me.rerere.common.http.jsonObjectOrNull
import java.io.IOException
import java.util.Base64
import kotlin.time.Clock
import kotlin.time.Instant

internal val FAILED_IMAGE_STATUSES = setOf("failed", "cancelled", "incomplete")
const val IMAGE_GENERATION_FAILED_FINISH_REASON = "incomplete:image_generation_failed"

enum class CodexExplicitFailureKind {
    IMAGE_GENERATION_FAILED,
    CONTENT_REJECTED,
    PARAMETER_REJECTED,
    LOCAL_IMAGE_UNAVAILABLE,
    LOCAL_STORAGE_FAILED,
}

open class CodexExplicitFailureException(
    val kind: CodexExplicitFailureKind,
    message: String,
    val errorCode: String? = null,
    val param: String? = null,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

private val CONTENT_REJECTION_ERROR_CODES = setOf(
    "content_policy_violation",
    "content_filter",
    "incomplete:content_filter",
    "moderation_blocked",
    "safety_system",
    "image_safety",
    "image_prohibited_content",
)
private val IMAGE_REJECTION_ERROR_CODES = setOf(
    "image_generation_user_error",
    "image_generation_failed",
)
private val PARAM_REJECTION_ERROR_CODES = setOf(
    "invalid_value",
    "unsupported_value",
    "unsupported_parameter",
)
private const val MAX_SAFE_ERROR_LENGTH = 360

class ResponseApiStreamDecoder(
    interruptedFinalAnswer: ((IOException) -> Exception)? = null,
    private val clock: () -> Instant = { Clock.System.now() },
    private val strictImageSettlement: Boolean = false,
) : StreamChunkDecoder {
    private val state = ResponseStreamState()
    private val completedItems = mutableSetOf<String>()
    private val previewIndexes = mutableMapOf<String, Int>()
    private val seenImageIds = linkedSetOf<String>()
    private val completedImageIds = linkedSetOf<String>()
    private val completedImagePayloads = mutableMapOf<String, Pair<String, String>>()
    private val failedImageIds = linkedSetOf<String>()
    private val malformedImageIds = linkedSetOf<String>()
    private val explicitFailedImageIds = linkedSetOf<String>()
    private val conflictedImageIds = linkedSetOf<String>()
    private var anonymousFailedImageCount = 0
    private var anonymousImageSeq = 0
    private val imageIdByOutputIndex = mutableMapOf<Int, String>()
    private val ambiguousImageOutputIndexes = mutableSetOf<Int>()
    private var hasNonBlankText = false
    var hasImageGeneration: Boolean = false
        private set
    val failedImageCount: Int
        get() = failedImageIds.size + conflictedImageIds.size + anonymousFailedImageCount
    internal val isFinished: Boolean
        get() = state.finished
    private val finalAnswer = interruptedFinalAnswer?.let(::FinalAnswerTracker)

    override fun accept(event: SseEvent): DecodeResult {
        if (state.finished) return DecodeResult(completed = true)
        if (event.data.trim() == "[DONE]") failMissingTerminal()

        val payload = try {
            json.parseToJsonElement(event.data).jsonObject
        } catch (error: Throwable) {
            state.abort()
            throw error
        }
        return acceptPayload(payload)
    }

    fun acceptPayload(payload: JsonObject): DecodeResult {
        if (state.finished) return DecodeResult(completed = true)
        val chunks = try {
            parseEvent(payload)
        } catch (e: Throwable) {
            // 协议错误/解析失败同样中止状态机：后续 onClosed() 不得把半成品 flush 成成功
            state.abort()
            throw e
        }
        return DecodeResult(chunks, completed = state.finished)
    }

    internal fun acceptCompleted(
        payload: JsonObject,
        externalHasOutput: Boolean,
        requireNonEmptyOutput: Boolean,
        recoverFromOutput: Boolean = true,
    ): DecodeResult {
        if (state.finished) return DecodeResult(completed = true)
        val chunks = try {
            parseTerminalResponse(
                payload = payload,
                externalHasOutput = externalHasOutput,
                requireNonEmptyOutput = requireNonEmptyOutput,
                recoverFromOutput = recoverFromOutput,
            )
        } catch (e: Throwable) {
            state.abort()
            throw e
        }
        return DecodeResult(chunks, completed = state.finished)
    }

    internal fun abort() {
        state.abort()
    }

    override fun onClosed(): List<StreamChunk> {
        if (state.finished) return emptyList()
        failMissingTerminal()
    }

    private fun failMissingTerminal(): Nothing {
        state.abort()
        throw streamFailure(GenerationTrace.IncompleteStream("Responses stream ended without a terminal event"))
    }

    fun streamFailure(error: IOException): Exception = finalAnswer?.failure(error) ?: error

    // Codex 的 commentary 也会发 output_item.done。只有最终消息快照与实际下发的正文
    // 一致、没有工具或后续事件时，断流才应保留首稿并交给用户决定是否重试。
    private class FinalAnswerTracker(private val interrupted: (IOException) -> Exception) {
        private var itemId: String? = null
        private val text = StringBuilder()
        private var excluded = false
        private var received = false

        fun observe(type: String, id: String?, payload: JsonObject) {
            if (excluded) return
            if (received || "_call" in type) {
                excluded = true
                return
            }
            when (type) {
                "response.output_text.delta" -> {
                    if (id != itemId) {
                        itemId = id
                        text.clear()
                    }
                    text.append(payload.string("delta").orEmpty())
                }
                "response.output_item.added", "response.output_item.done" -> {
                    val item = payload["item"] as? JsonObject ?: return
                    when (item.string("type")) {
                        "reasoning" -> Unit
                        "message" -> if (type == "response.output_item.done") {
                            received = matchesFinalAnswer(item)
                        }
                        else -> excluded = true
                    }
                }
            }
        }

        private fun matchesFinalAnswer(item: JsonObject): Boolean {
            if (itemId.isNullOrBlank() || item.string("id") != itemId ||
                item.string("role") != "assistant" || item.string("phase") != "final_answer" ||
                item.string("status") != "completed" || text.isBlank()
            ) return false
            val content = item["content"] as? JsonArray ?: return false
            var offset = 0
            for (part in content) {
                if (part !is JsonObject || part.string("type") != "output_text") return false
                val value = part.string("text") ?: return false
                if (!text.regionMatches(offset, value, 0, value.length)) return false
                offset += value.length
            }
            return offset == text.length
        }

        private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull

        fun failure(error: IOException): Exception =
            if (received && !excluded) interrupted(error) else error
    }

    private fun parseEvent(payload: JsonObject): List<StreamChunk> {
        val chunkType = payload["type"]?.jsonPrimitive?.content ?: error("chunk type not found")
        val itemId = payload["item_id"]?.jsonPrimitive?.contentOrNull
        finalAnswer?.observe(chunkType, itemId, payload)
        val outputIndex = payload["output_index"]?.jsonPrimitive?.intOrNull
        val contentIndex = payload["content_index"]?.jsonPrimitive?.intOrNull ?: 0
        val summaryIndex = payload["summary_index"]?.jsonPrimitive?.intOrNull ?: contentIndex
        val textId = itemId?.let { "$it:text:$contentIndex" }
        val summaryReasoningId = itemId?.let { "$it:reasoning:summary:$summaryIndex" }
        val contentReasoningId = itemId?.let { "$it:reasoning:content:$contentIndex" }

        return when (chunkType) {
            "response.output_text.delta" -> observeTextChunks(
                state.textDelta(
                    textId ?: error("item_id not found"),
                    payload["delta"]?.jsonPrimitive?.contentOrNull ?: "",
                )
            )
            "response.reasoning_summary_text.delta" -> state.reasoningDelta(
                summaryReasoningId ?: error("item_id not found"),
                payload["delta"]?.jsonPrimitive?.contentOrNull ?: "",
                state.reasoningMetadata[itemId],
                ReasoningType.SUMMARY_TEXT,
                state.reasoningStartedAt[itemId],
            )
            "response.reasoning_text.delta" -> state.reasoningDelta(
                contentReasoningId ?: error("item_id not found"),
                payload["delta"]?.jsonPrimitive?.contentOrNull ?: "",
                state.reasoningMetadata[itemId],
                ReasoningType.REASONING_TEXT,
                state.reasoningStartedAt[itemId],
            )
            "response.content_part.added" -> {
                val part = payload["part"]?.jsonObject ?: return emptyList()
                if (part["type"]?.jsonPrimitive?.contentOrNull == "output_text") {
                    state.startText(textId ?: error("item_id not found"))
                } else emptyList()
            }
            "response.content_part.done", "response.output_text.done" -> {
                val part = payload["part"] as? JsonObject
                if (chunkType == "response.content_part.done" && part?.stringField("type") != "output_text") {
                    return emptyList()
                }
                val full = payload.stringField("text") ?: part?.stringField("text")
                observeTextChunks(state.completeText(textId ?: error("item_id not found"), full))
            }
            "response.reasoning_summary_part.added" -> state.startReasoning(
                summaryReasoningId ?: error("item_id not found"),
                state.reasoningMetadata[itemId],
                ReasoningType.SUMMARY_TEXT,
                state.reasoningStartedAt[itemId],
            )
            "response.reasoning_summary_part.done",
            "response.reasoning_summary_text.done",
            "response.reasoning_text.done" -> {
                val summary = chunkType != "response.reasoning_text.done"
                val key = (if (summary) summaryReasoningId else contentReasoningId) ?: return emptyList()
                state.reasoningSnapshot(
                    key, payload.stringField("text") ?: (payload["part"] as? JsonObject)?.stringField("text"),
                    state.reasoningMetadata[itemId],
                    if (summary) ReasoningType.SUMMARY_TEXT else ReasoningType.REASONING_TEXT,
                    state.reasoningStartedAt[itemId],
                )
            }
            "response.output_item.added" -> {
                val item = payload["item"]?.jsonObject ?: error("chunk item not found")
                val type = item["type"]?.jsonPrimitive?.content ?: error("chunk type not found")
                if (type == "function_call") {
                    // function_call 的 item.id 规范上可选：只有 call_id 也是合法身份；
                    // 空白 id 仍由账本按缺失/冲突语义 fail-closed，不在这里放宽其他类型
                    state.addFunctionCallItem(
                        itemId = item["id"]?.jsonPrimitive?.contentOrNull,
                        wireCallId = item["call_id"]?.jsonPrimitive?.contentOrNull
                            ?.takeUnless { it.isBlank() },
                        outputIndex = outputIndex,
                        name = item["name"]?.jsonPrimitive?.contentOrNull ?: "",
                        initialArguments = item["arguments"]?.jsonPrimitive?.contentOrNull ?: "",
                    )
                } else if (type == "function_call_output") {
                    functionCallOutput(item)
                } else if (type == "image_generation_call") {
                    handleImageAdded(item, outputIndex)
                } else {
                    val id = item["id"]?.jsonPrimitive?.content ?: error("chunk id not found")
                    when (type) {
                        "reasoning" -> {
                            state.reasoningStartedAt.putIfAbsent(id, clock())
                            state.reasoningMetadata[id] = OpenAIReasoningMetadata(
                                reasoningId = id,
                                encryptedContent = item["encrypted_content"]?.jsonPrimitive?.contentOrNull,
                            ).toMetadata()
                            emptyList()
                        }
                        else -> if (isOpenAIServerToolCall(type)) {
                            state.startServerTool(item.toOpenAIServerTool())
                        } else emptyList()
                    }
                }
            }
            "response.output_item.done" -> {
                val item = payload["item"]?.jsonObject ?: error("chunk item not found")
                val type = item["type"]?.jsonPrimitive?.content ?: error("chunk type not found")
                if (type == "function_call") {
                    return state.completeFunctionCallItem(
                        itemId = item["id"]?.jsonPrimitive?.contentOrNull,
                        wireCallId = item["call_id"]?.jsonPrimitive?.contentOrNull
                            ?.takeUnless { it.isBlank() },
                        outputIndex = outputIndex,
                        finalName = item["name"]?.jsonPrimitive?.contentOrNull,
                        finalArguments = item["arguments"]?.jsonPrimitive?.contentOrNull,
                    )
                }
                if (type == "function_call_output") {
                    return functionCallOutput(item)
                }
                if (type == "image_generation_call") {
                    return handleImageDone(item, outputIndex)
                }
                val id = item["id"]?.jsonPrimitive?.content ?: error("chunk id not found")
                return when (type) {
                    "message", "reasoning" -> recoverOutput(id, item)
                    else -> if (isOpenAIServerToolCall(type)) {
                        val tool = item.toOpenAIServerTool()
                        state.endServerTool(
                            id = tool.toolCallId,
                            input = tool.input,
                            output = tool.output,
                            status = tool.status.takeUnless { it == ServerToolStatus.IN_PROGRESS }
                                ?: ServerToolStatus.COMPLETED,
                            metadata = tool.metadata,
                        )
                    } else emptyList()
                }
            }
            "response.function_call_arguments.delta" -> state.toolArgumentsDelta(
                itemId = itemId,
                wireCallId = payload["call_id"]?.jsonPrimitive?.contentOrNull
                    ?.takeUnless { it.isBlank() },
                outputIndex = outputIndex,
                delta = payload["delta"]?.jsonPrimitive?.contentOrNull ?: "",
            )
            "response.function_call_arguments.done" -> state.completeToolCall(
                itemId = itemId,
                wireCallId = payload["call_id"]?.jsonPrimitive?.contentOrNull
                    ?.takeUnless { it.isBlank() },
                outputIndex = outputIndex,
                finalName = null,
                finalArguments = payload["arguments"]?.jsonPrimitive?.contentOrNull,
            )
            "response.image_generation_call.in_progress",
            "response.image_generation_call.generating" ->
                handleImageProgress(itemId, outputIndex)
            "response.image_generation_call.partial_image" ->
                handleImagePartial(payload, itemId, outputIndex)
            "response.image_generation_call.completed" ->
                handleImageCompletedSubEvent(itemId, outputIndex)
            "response.image_generation_call.failed",
            "response.image_generation_call.cancelled",
            "response.image_generation_call.incomplete" ->
                handleImageFailureSubEvent(itemId, outputIndex)
            "response.completed", "response.incomplete" -> parseTerminalResponse(payload)
            "response.failed" -> failWithResponseError(payload)
            "response.cancelled" -> failCancelledResponse(payload)
            "error" -> failWithError(payload)
            else -> parseServerToolStatusEvent(chunkType, itemId)
        }
    }

    private fun observeTextChunks(chunks: List<StreamChunk>): List<StreamChunk> {
        if (!hasNonBlankText && chunks.any { it is StreamChunk.TextDelta && it.text.isNotBlank() }) {
            hasNonBlankText = true
        }
        return chunks
    }

    private fun bindImageOutputIndex(id: String, outputIndex: Int?) {
        if (outputIndex == null || outputIndex < 0 || outputIndex in ambiguousImageOutputIndexes) return
        val existing = imageIdByOutputIndex[outputIndex]
        if (existing == null) {
            imageIdByOutputIndex[outputIndex] = id
        } else if (existing != id) {
            imageIdByOutputIndex.remove(outputIndex)
            ambiguousImageOutputIndexes.add(outputIndex)
        }
    }

    private fun resolveImageId(itemId: String?, outputIndex: Int?): String? {
        itemId?.takeIf { it.isNotBlank() }?.let { return it }
        if (outputIndex == null || outputIndex < 0 || outputIndex in ambiguousImageOutputIndexes) return null
        return imageIdByOutputIndex[outputIndex]
    }

    private fun recordAnonymousImageFailure() {
        if (strictImageSettlement) anonymousFailedImageCount++
    }

    private fun markImageFailed(id: String, explicit: Boolean) {
        malformedImageIds.remove(id)
        if (id in completedImageIds) {
            conflictedImageIds.add(id)
            return
        }
        failedImageIds.add(id)
        if (explicit) explicitFailedImageIds.add(id)
        state.dropOpenImage(id)
    }

    private fun emitFinalImage(id: String, mimeType: String, base64: String): List<StreamChunk> =
        state.startImage(id, metadata = imageStageMetadata(IMAGE_STAGE_PENDING)) +
            StreamChunk.ImageSnapshot(id, base64, metadata = null, mimeType = mimeType) +
            state.endImage(id)

    private fun handleImageAdded(item: JsonObject, outputIndex: Int?): List<StreamChunk> {
        hasImageGeneration = true
        val id = resolveImageId(item.stringField("id"), outputIndex)
        if (id == null) {
            recordAnonymousImageFailure()
            return emptyList()
        }
        bindImageOutputIndex(id, outputIndex)
        if (id in completedImageIds) {
            if (item.stringField("status") in FAILED_IMAGE_STATUSES) conflictedImageIds.add(id)
            return emptyList()
        }
        if (id in failedImageIds) return emptyList()
        seenImageIds.add(id)
        if (item.stringField("status") in FAILED_IMAGE_STATUSES) {
            markImageFailed(id, explicit = true)
            return emptyList()
        }
        return state.startImage(id, metadata = imageStageMetadata(IMAGE_STAGE_PENDING))
    }

    private fun handleImageProgress(itemId: String?, outputIndex: Int?): List<StreamChunk> {
        hasImageGeneration = true
        val id = resolveImageId(itemId, outputIndex)
        if (id == null) {
            recordAnonymousImageFailure()
            return emptyList()
        }
        bindImageOutputIndex(id, outputIndex)
        if (id in completedImageIds || id in failedImageIds) return emptyList()
        seenImageIds.add(id)
        return state.startImage(id, metadata = imageStageMetadata(IMAGE_STAGE_PENDING))
    }

    private fun handleImagePartial(payload: JsonObject, itemId: String?, outputIndex: Int?): List<StreamChunk> {
        hasImageGeneration = true
        val requiredItemId = resolveImageId(itemId, outputIndex)
        if (requiredItemId == null) {
            recordAnonymousImageFailure()
            return emptyList()
        }
        bindImageOutputIndex(requiredItemId, outputIndex)
        if (requiredItemId in completedImageIds || requiredItemId in failedImageIds) return emptyList()
        seenImageIds.add(requiredItemId)
        val (mime, base64) = payload.extractValidatedImage(payload.stringField("partial_image_b64"))
            ?: return emptyList()
        val position = (payload["partial_image_index"] as? JsonPrimitive)?.intOrNull
        if (position != null) {
            if (position <= (previewIndexes[requiredItemId] ?: -1)) return emptyList()
            previewIndexes[requiredItemId] = position
        }
        return state.startImage(requiredItemId, metadata = imageStageMetadata(IMAGE_STAGE_PENDING)) +
            StreamChunk.ImageSnapshot(
                id = requiredItemId,
                data = base64,
                metadata = imageStageMetadata(IMAGE_STAGE_PREVIEW),
                mimeType = mime,
            )
    }

    private fun handleImageCompletedSubEvent(itemId: String?, outputIndex: Int?): List<StreamChunk> {
        hasImageGeneration = true
        val id = resolveImageId(itemId, outputIndex)
        if (id == null) {
            recordAnonymousImageFailure()
            return emptyList()
        }
        bindImageOutputIndex(id, outputIndex)
        if (id in completedImageIds || id in failedImageIds) return emptyList()
        seenImageIds.add(id)
        return emptyList()
    }

    private fun handleImageFailureSubEvent(itemId: String?, outputIndex: Int?): List<StreamChunk> {
        hasImageGeneration = true
        val id = resolveImageId(itemId, outputIndex)
        if (id == null) {
            anonymousFailedImageCount++
            return emptyList()
        }
        bindImageOutputIndex(id, outputIndex)
        markImageFailed(id, explicit = true)
        return emptyList()
    }

    private fun handleImageDone(item: JsonObject, outputIndex: Int?): List<StreamChunk> {
        hasImageGeneration = true
        val id = resolveImageId(item.stringField("id"), outputIndex)
        if (id == null) {
            if (strictImageSettlement) {
                anonymousFailedImageCount++
                return emptyList()
            }
            if (item.stringField("status") in FAILED_IMAGE_STATUSES) {
                anonymousFailedImageCount++
                return emptyList()
            }
            val validated = item.extractValidatedImage(item.stringField("result")) ?: return emptyList()
            val anonId = "image_anon_${++anonymousImageSeq}"
            completedImageIds.add(anonId)
            completedItems.add(anonId)
            completedImagePayloads[anonId] = validated
            return emitFinalImage(anonId, validated.first, validated.second)
        }
        bindImageOutputIndex(id, outputIndex)
        if (id in completedImageIds) {
            if (item.stringField("status") in FAILED_IMAGE_STATUSES) {
                conflictedImageIds.add(id)
                return emptyList()
            }
            val rawResult = item.stringField("result")
            if (!rawResult.isNullOrBlank()) {
                val validated = item.extractValidatedImage(rawResult)
                if (validated == null || validated != completedImagePayloads[id]) {
                    conflictedImageIds.add(id)
                }
            }
            return emptyList()
        }
        if (id in failedImageIds) return emptyList()
        seenImageIds.add(id)

        if (item.stringField("status") in FAILED_IMAGE_STATUSES) {
            markImageFailed(id, explicit = true)
            return emptyList()
        }
        val rawResult = item.stringField("result")
        if (rawResult.isNullOrBlank()) {
            // 尚未附带 result：登记为已见，等待后续 done 或 response.completed 补齐。
            return emptyList()
        }
        val validated = item.extractValidatedImage(rawResult)
        if (validated == null) {
            // 暂未拿到合法编码的坏结果允许后续 done / response.completed 覆盖恢复，
            // 仅在最终结算时仍未拿到有效成图才记为明确失败。
            malformedImageIds.add(id)
            return emptyList()
        }
        malformedImageIds.remove(id)
        val (mime, base64) = validated
        completedImageIds.add(id)
        completedItems.add(id)
        completedImagePayloads[id] = validated
        return emitFinalImage(id, mime, base64)
    }

    private fun recoverMessage(id: String, item: JsonObject): List<StreamChunk> = observeTextChunks(buildList {
        (item["content"] as? JsonArray)?.forEachIndexed { index, value ->
            val part = value as? JsonObject ?: return@forEachIndexed
            val field = when (part.stringField("type")) {
                "output_text" -> "text"
                "refusal" -> "refusal"
                else -> return@forEachIndexed
            }
            val key = "$id:text:$index"
            addAll(state.completeText(key, part.stringField(field)))
        }
    })

    private fun recoverReasoning(id: String, item: JsonObject): List<StreamChunk> {
        val metadata = OpenAIReasoningMetadata(
            reasoningId = id,
            encryptedContent = item.stringField("encrypted_content"),
        ).toMetadata()
        state.reasoningMetadata[id] = metadata
        val startedAt = state.reasoningStartedAt[id]
        return buildList {
            for (field in listOf("summary", "content")) {
                val summary = field == "summary"
                val type = if (summary) ReasoningType.SUMMARY_TEXT else ReasoningType.REASONING_TEXT
                (item[field] as? JsonArray)?.forEachIndexed { index, value ->
                    val part = value as? JsonObject ?: return@forEachIndexed
                    if (part.stringField("type") != if (summary) "summary_text" else "reasoning_text") return@forEachIndexed
                    addAll(state.reasoningSnapshot(
                        "$id:reasoning:$field:$index", part.stringField("text"), metadata, type, startedAt,
                    ))
                }
            }
            addAll(state.endReasoningItem(id, metadata))
        }
    }

    private fun recoverOutput(id: String, item: JsonObject): List<StreamChunk> {
        if (id in completedItems) return emptyList()
        completedItems.add(id)
        return when (item.stringField("type")) {
            "message" -> if (finalAnswer == null) recoverMessage(id, item) else emptyList()
            "reasoning" -> recoverReasoning(id, item)
            else -> emptyList()
        }
    }

    private fun parseTerminalResponse(
        payload: JsonObject,
        externalHasOutput: Boolean = false,
        requireNonEmptyOutput: Boolean = false,
        recoverFromOutput: Boolean = true,
    ): List<StreamChunk> {
        val response = payload["response"]?.jsonObjectOrNull
        val status = response?.get("status")?.jsonPrimitive?.contentOrNull
            ?: payload["type"]?.jsonPrimitive?.contentOrNull?.removePrefix("response.")
        val incompleteReason = response?.get("incomplete_details")?.jsonObjectOrNull
            ?.get("reason")?.jsonPrimitive?.contentOrNull
        val finishReason = if (status == "incomplete" && incompleteReason != null) {
            "$status:$incompleteReason"
        } else {
            status
        }

        val conversationTitle = extractJsonTitleString(response?.get("title"))
        val chunks = mutableListOf<StreamChunk>()
        if (status == "completed") {
            if (recoverFromOutput) {
                (response?.get("output") as? JsonArray)?.forEachIndexed { position, value ->
                    val item = value as? JsonObject ?: return@forEachIndexed
                    val itemType = item.stringField("type")
                    if (itemType == "image_generation_call") {
                        chunks += handleImageDone(item, position)
                    } else {
                        val id = item.stringField("id")
                        if (id != null && itemType in setOf("message", "reasoning")) {
                            chunks += recoverOutput(id, item)
                        }
                    }
                }
            }

            if (!strictImageSettlement) {
                check(state.imagesComplete()) { "Image generation ended without a final image" }
            }

            for (id in seenImageIds) {
                if (id !in completedImageIds) {
                    markImageFailed(id, explicit = id in malformedImageIds)
                }
            }

            val hasDeliveredOutput = externalHasOutput ||
                hasNonBlankText ||
                completedImageIds.isNotEmpty() ||
                state.hasExecutedToolCall() ||
                state.hasServerToolOutput()

            if (strictImageSettlement && failedImageCount > 0) {
                if (!hasDeliveredOutput) {
                    val message = if (explicitFailedImageIds.isNotEmpty() || anonymousFailedImageCount > 0) {
                        "Image generation failed"
                    } else {
                        "Image generation ended without a final image"
                    }
                    throw HttpException(
                        message = message,
                        cause = CodexExplicitFailureException(
                            kind = CodexExplicitFailureKind.IMAGE_GENERATION_FAILED,
                            message = message,
                            errorCode = "image_generation_failed",
                        ),
                    )
                }
                parseResponsesUsage(response?.get("usage") as? JsonObject)?.let { chunks += StreamChunk.Usage(it) }
                chunks += state.finish(
                    finishReason = IMAGE_GENERATION_FAILED_FINISH_REASON,
                    responseId = response?.get("id")?.jsonPrimitive?.contentOrNull,
                    model = response?.get("model")?.jsonPrimitive?.contentOrNull,
                    conversationTitle = conversationTitle,
                    flushUnconfirmedTools = false,
                )
                return chunks
            }

            if (!strictImageSettlement &&
                failedImageCount > 0 &&
                !hasDeliveredOutput &&
                !state.hasAnyToolCall() &&
                !state.hasAnyServerTool()
            ) {
                val message = if (explicitFailedImageIds.isNotEmpty() || anonymousFailedImageCount > 0) {
                    "Image generation failed"
                } else {
                    "Image generation ended without a final image"
                }
                throw HttpException(
                    message = message,
                    cause = CodexExplicitFailureException(
                        kind = CodexExplicitFailureKind.IMAGE_GENERATION_FAILED,
                        message = message,
                        errorCode = "image_generation_failed",
                    ),
                )
            }

            if (requireNonEmptyOutput && !hasDeliveredOutput && !state.hasAnyToolCall() && !state.hasAnyServerTool()) {
                error("Codex returned an empty response")
            }
        }

        parseResponsesUsage(response?.get("usage") as? JsonObject)?.let { chunks += StreamChunk.Usage(it) }
        chunks += state.finish(
            finishReason = finishReason,
            responseId = response?.get("id")?.jsonPrimitive?.contentOrNull,
            model = response?.get("model")?.jsonPrimitive?.contentOrNull,
            conversationTitle = conversationTitle,
        )
        return chunks
    }

    // 部分兼容网关会在服务端执行函数工具并下发 function_call_output，需挂到对应工具上，避免客户端重复执行
    private fun functionCallOutput(item: JsonObject): List<StreamChunk> {
        val callId = item["call_id"]?.jsonPrimitive?.contentOrNull?.takeUnless { it.isBlank() } ?: return emptyList()
        state.markToolCallExecuted(callId)
        return listOf(StreamChunk.ToolCallOutput(callId, item.functionCallOutputText()))
    }

    private fun failWithResponseError(payload: JsonObject): Nothing {
        val response = payload["response"]?.jsonObjectOrNull
        state.abort()
        throw buildSafeResponseError(payload, response, defaultMessage = "Response failed")
    }

    private fun failCancelledResponse(payload: JsonObject): Nothing {
        val response = payload["response"]?.jsonObjectOrNull
        state.abort()
        val responseError = response?.get("error")?.takeUnless { it is JsonNull }
        val incompleteReason = response?.get("incomplete_details")?.jsonObjectOrNull
            ?.stringField("reason")?.takeIf { it.isNotBlank() }
        throw if (responseError != null) {
            extractSafeError(
                error = responseError,
                defaultMessage = "Response was cancelled by server",
                incompleteReason = incompleteReason,
            )
        } else {
            buildStructuredHttpException(
                detail = incompleteReason ?: "Response was cancelled by server",
                code = incompleteReason,
                type = null,
                param = null,
                incompleteReason = incompleteReason,
                defaultMessage = "Response was cancelled by server",
            )
        }
    }

    private fun failWithError(payload: JsonObject): Nothing {
        state.abort()
        val nested = payload["error"]?.takeUnless { it is JsonNull }
        throw if (nested != null) {
            extractSafeError(nested, defaultMessage = "Response error")
        } else {
            buildSafeResponseError(payload, payload["response"]?.jsonObjectOrNull, defaultMessage = "Response error")
        }
    }

    private fun buildSafeResponseError(
        payload: JsonObject,
        response: JsonObject?,
        defaultMessage: String,
    ): HttpException {
        val responseError = response?.get("error")?.takeUnless { it is JsonNull }
        val incompleteReason = response?.get("incomplete_details")?.jsonObjectOrNull
            ?.stringField("reason")?.takeIf { it.isNotBlank() }
        if (responseError != null) {
            return extractSafeError(responseError, defaultMessage, incompleteReason = incompleteReason)
        }
        val topMessage = payload.stringField("message")?.takeIf { it.isNotBlank() }
            ?: response?.stringField("message")?.takeIf { it.isNotBlank() }
        val topCode = payload.stringField("code")?.takeIf { it.isNotBlank() }
            ?: response?.stringField("code")?.takeIf { it.isNotBlank() }
        val topParam = payload.stringField("param")?.takeIf { it.isNotBlank() }
            ?: response?.stringField("param")?.takeIf { it.isNotBlank() }
        if (topMessage != null) {
            return buildStructuredHttpException(
                detail = topMessage,
                code = topCode,
                type = null,
                param = topParam,
                incompleteReason = incompleteReason,
                defaultMessage = defaultMessage,
            )
        }
        val status = response?.stringField("status")?.takeIf { it.isNotBlank() }
        val topType = payload.stringField("type")?.takeIf {
            it.isNotBlank() && it != "response.failed" && it != "error"
        } ?: response?.stringField("type")?.takeIf { it.isNotBlank() }
        val summary = listOfNotNull(
            status?.let { "Response $it" },
            incompleteReason,
            topCode,
            topParam,
            topType,
        ).distinct().joinToString(" · ")
        return buildStructuredHttpException(
            detail = summary.ifBlank { defaultMessage },
            code = topCode ?: incompleteReason,
            type = topType,
            param = topParam,
            incompleteReason = incompleteReason,
            defaultMessage = defaultMessage,
        )
    }

    private fun extractSafeError(
        error: JsonElement,
        defaultMessage: String,
        incompleteReason: String? = null,
        depth: Int = 0,
    ): HttpException {
        if (depth > 4) return HttpException(defaultMessage)
        return when (error) {
            is JsonPrimitive -> {
                val text = error.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }
                buildStructuredHttpException(
                    detail = text,
                    code = incompleteReason,
                    type = null,
                    param = null,
                    incompleteReason = incompleteReason,
                    defaultMessage = defaultMessage,
                )
            }
            is JsonArray -> {
                val first = error.firstOrNull { it !is JsonNull }
                    ?: return buildStructuredHttpException(
                        detail = incompleteReason ?: defaultMessage,
                        code = incompleteReason,
                        type = null,
                        param = null,
                        incompleteReason = incompleteReason,
                        defaultMessage = defaultMessage,
                    )
                extractSafeError(first, defaultMessage, incompleteReason, depth + 1)
            }
            is JsonObject -> {
                val nested = error["error"]?.takeUnless { it is JsonNull }
                if (nested != null) {
                    return extractSafeError(nested, defaultMessage, incompleteReason, depth + 1)
                }
                val detail = error.stringField("message")?.takeIf { it.isNotBlank() }
                    ?: error.stringField("detail")?.takeIf { it.isNotBlank() }
                    ?: error.stringField("description")?.takeIf { it.isNotBlank() }
                val type = error.stringField("type")?.takeIf { it.isNotBlank() }
                val code = error.stringField("code")?.takeIf { it.isNotBlank() }
                val param = error.stringField("param")?.takeIf { it.isNotBlank() }
                buildStructuredHttpException(
                    detail = detail,
                    code = code,
                    type = type,
                    param = param,
                    incompleteReason = incompleteReason,
                    defaultMessage = defaultMessage,
                )
            }
        }
    }

    private fun buildStructuredHttpException(
        detail: String?,
        code: String?,
        type: String?,
        param: String?,
        incompleteReason: String?,
        defaultMessage: String,
    ): HttpException {
        val safeDetail = detail?.let(::sanitizeErrorText)?.takeIf { it.isNotBlank() }
        val safeCode = code?.let(::sanitizeErrorText)?.takeIf { it.isNotBlank() }
        val safeType = type?.let(::sanitizeErrorText)?.takeIf { it.isNotBlank() }
        val safeParam = param?.let(::sanitizeErrorText)?.takeIf { it.isNotBlank() }
        val safeIncomplete = incompleteReason?.let(::sanitizeErrorText)?.takeIf { it.isNotBlank() }
        val explicitKind = classifyExplicitFailureKind(safeCode, safeType, safeParam, safeIncomplete)

        val message = if (safeDetail != null) {
            if (explicitKind != null) {
                val tags = listOfNotNull(
                    safeCode?.takeUnless { safeDetail.contains(it, ignoreCase = true) },
                    safeParam?.takeUnless { safeDetail.contains(it, ignoreCase = true) },
                ).distinct()
                if (tags.isNotEmpty()) {
                    sanitizeErrorText("${tags.joinToString(" · ")}: $safeDetail")
                } else {
                    safeDetail
                }
            } else {
                safeDetail
            }
        } else {
            listOfNotNull(safeType, safeCode, safeParam, safeIncomplete)
                .distinct()
                .joinToString(" · ")
                .ifBlank { defaultMessage }
        }
        val cause = explicitKind?.let { kind ->
            CodexExplicitFailureException(
                kind = kind,
                message = message,
                errorCode = safeCode ?: safeIncomplete ?: safeType,
                param = safeParam,
            )
        }
        return HttpException(message = message, cause = cause)
    }

    private fun classifyExplicitFailureKind(
        code: String?,
        type: String?,
        param: String?,
        incompleteReason: String?,
    ): CodexExplicitFailureKind? {
        val normalizedCode = code?.lowercase()
        val normalizedType = type?.lowercase()
        val normalizedParam = param?.lowercase()
        val normalizedIncomplete = incompleteReason?.lowercase()
        return when {
            normalizedCode in CONTENT_REJECTION_ERROR_CODES ||
                normalizedType in CONTENT_REJECTION_ERROR_CODES ||
                normalizedIncomplete in CONTENT_REJECTION_ERROR_CODES -> CodexExplicitFailureKind.CONTENT_REJECTED
            normalizedCode in IMAGE_REJECTION_ERROR_CODES ||
                normalizedType in IMAGE_REJECTION_ERROR_CODES -> CodexExplicitFailureKind.IMAGE_GENERATION_FAILED
            normalizedCode in PARAM_REJECTION_ERROR_CODES ||
                normalizedParam == "complexity" -> CodexExplicitFailureKind.PARAMETER_REJECTED
            else -> null
        }
    }

    private fun sanitizeErrorText(raw: String): String =
        TextRequestCapture.sanitizeErrorText(raw, maxLength = MAX_SAFE_ERROR_LENGTH)

    private fun parseServerToolStatusEvent(chunkType: String, itemId: String?): List<StreamChunk> {
        val event = chunkType.removePrefix("response.")
        val itemType = event.substringBeforeLast('.', missingDelimiterValue = "")
        val providerStatus = event.substringAfterLast('.', missingDelimiterValue = "")
        if (!isOpenAIServerToolCall(itemType) || itemId == null) return emptyList()

        return when (providerStatus) {
            "completed" -> state.endServerTool(itemId, status = ServerToolStatus.COMPLETED)
            "failed", "cancelled", "incomplete" ->
                state.endServerTool(itemId, status = ServerToolStatus.FAILED)
            else -> state.startServerTool(itemId, itemType.removeSuffix("_call"))
        }
    }

    private class ResponseStreamState {
        // function_call 账本按 item_id 保存至响应结束：done 只是关闭发射，
        // 不能删映射，否则同值重发的 done 会重复追加参数。
        // 兼容输入允许 item_id 缺失，此时账本只有 call_id（甚至仅 output_index
        // 先见的声明）身份：三张别名表都指向同一账本，任何两条线索指向不同
        // 账本都是协议错误。call_id 别名表是唯一的全量账本集合（账本 callId
        // 必然非空），finish 遍历它保证每个调用只收尾一次。
        private val toolLedgersByItemId = linkedMapOf<String, ToolCallLedger>()
        private val toolLedgersByCallId = linkedMapOf<String, ToolCallLedger>()
        private val toolLedgersByOutputIndex = mutableMapOf<Int, ToolCallLedger>()
        val reasoningMetadata = mutableMapOf<String, JsonObject>()
        val reasoningStartedAt = mutableMapOf<String, Instant>()
        private val openTextIds = linkedSetOf<String>()
        private val openReasoningIds = linkedSetOf<String>()
        private val openImageIds = linkedSetOf<String>()
        private val openServerToolIds = linkedSetOf<String>()
        private var hasServerTool = false
        private var hasServerToolOutput = false
        var finished = false
            private set

        fun abort() {
            finished = true
        }

        fun startText(id: String) = if (openTextIds.add(id)) listOf(StreamChunk.TextStart(id)) else emptyList()
        private val received = mutableMapOf<String, StringBuilder>()

        // A final snapshot can complete a matching prefix, but cannot replace divergent deltas.
        private fun suffix(id: String, full: String?): String? {
            if (full.isNullOrEmpty()) return null
            val prefix = received[id] ?: return full
            if (full.length <= prefix.length || !full.startsWith(prefix)) return null
            return full.drop(prefix.length)
        }

        fun textDelta(id: String, text: String): List<StreamChunk> {
            received.getOrPut(id) { StringBuilder() }.append(text)
            return startText(id) + StreamChunk.TextDelta(id, text)
        }

        fun completeText(id: String, full: String?): List<StreamChunk> =
            (suffix(id, full)?.let { textDelta(id, it) } ?: emptyList()) + endText(id)

        fun reasoningSnapshot(
            id: String,
            full: String?,
            metadata: JsonObject?,
            type: ReasoningType,
            startedAt: Instant? = null,
        ) = suffix(id, full)?.let { reasoningDelta(id, it, metadata, type, startedAt) }.orEmpty()

        fun endText(id: String) = if (openTextIds.remove(id)) listOf(StreamChunk.TextEnd(id)) else emptyList()
        fun startReasoning(
            id: String,
            metadata: JsonObject?,
            reasoningType: ReasoningType,
            startedAt: Instant? = null,
        ) =
            if (openReasoningIds.add(id)) {
                listOf(StreamChunk.ReasoningStart(id, metadata, reasoningType, startedAt))
            } else {
                emptyList()
            }
        fun reasoningDelta(
            id: String,
            text: String,
            metadata: JsonObject?,
            reasoningType: ReasoningType,
            startedAt: Instant? = null,
        ): List<StreamChunk> {
            received.getOrPut(id) { StringBuilder() }.append(text)
            return startReasoning(id, metadata, reasoningType, startedAt) + StreamChunk.ReasoningDelta(id, text, metadata, reasoningType)
        }
        fun endReasoning(id: String, metadata: JsonObject?) =
            if (openReasoningIds.remove(id)) listOf(StreamChunk.ReasoningEnd(id, metadata)) else emptyList()

        fun endReasoningItem(itemId: String, metadata: JsonObject?): List<StreamChunk> {
            reasoningMetadata.remove(itemId)
            val startedAt = reasoningStartedAt.remove(itemId)
            val ids = openReasoningIds.filter { it.startsWith("$itemId:reasoning:") }
            if (ids.isNotEmpty()) return ids.flatMap { endReasoning(it, metadata) }

            // encrypted_content 可以在 summary 为空时单独出现，仍需物化 metadata-only reasoning part。
            val id = "$itemId:reasoning:metadata:0"
            return startReasoning(id, metadata, ReasoningType.REASONING_TEXT, startedAt) + endReasoning(id, metadata)
        }

        fun imagesComplete(): Boolean = openImageIds.isEmpty()
        fun dropOpenImage(id: String) {
            openImageIds.remove(id)
        }
        fun startImage(id: String, metadata: JsonObject? = imageStageMetadata(IMAGE_STAGE_PENDING)) =
            if (openImageIds.add(id)) listOf(StreamChunk.ImageStart(id, metadata = metadata)) else emptyList()
        fun endImage(id: String) = if (openImageIds.remove(id)) listOf(StreamChunk.ImageEnd(id)) else emptyList()
        fun markToolCallExecuted(callId: String) {
            toolLedgersByCallId[callId]?.executed = true
        }
        fun hasExecutedToolCall(): Boolean = toolLedgersByCallId.values.any { it.executed }
        fun hasAnyToolCall(): Boolean = toolLedgersByCallId.isNotEmpty()
        fun hasAnyServerTool(): Boolean = hasServerTool
        fun hasServerToolOutput(): Boolean = hasServerToolOutput

        /**
         * output_item.added 的 function_call：登记 initial 快照但不发射
         * （首个非空 delta 会取代它）。item.id 规范上可选，缺失时以 call_id
         * 为账本身份；delta 先到的账本在这里补绑真实 item.id 与名字，
         * 不重发 Start、不回填已被 delta 接管的参数。
         */
        fun addFunctionCallItem(
            itemId: String?,
            wireCallId: String?,
            outputIndex: Int?,
            name: String,
            initialArguments: String,
        ): List<StreamChunk> = buildList {
            val ledger = resolveToolLedger(itemId, wireCallId, outputIndex, "output_item.added")
            if (ledger.name.isEmpty() && name.isNotEmpty()) {
                ledger.name = name
                if (ledger.started) add(StreamChunk.ToolCallDelta(ledger.callId, toolNameDelta = name))
            }
            if (!ledger.deltaSeen && ledger.initialArguments.isEmpty()) {
                ledger.initialArguments = initialArguments
            }
            addAll(ensureToolStarted(ledger))
        }

        /** output_item.done 的 function_call：带 final arguments/name 的 done。 */
        fun completeFunctionCallItem(
            itemId: String?,
            wireCallId: String?,
            outputIndex: Int?,
            finalName: String?,
            finalArguments: String?,
        ): List<StreamChunk> = completeToolCall(itemId, wireCallId, outputIndex, finalName, finalArguments)

        /**
         * function_call_arguments.delta：raw delta 原样发射（不去重）。
         * 空 delta 不发射也不创建账本，但输入形态按原契约校验：空白
         * item_id、负 index 是非法输入；item_id/call_id 全缺且 index 未登记
         * 时无合法归属，同样拒绝。合法身份的 call-only/已登记 index 空
         * delta 是纯 no-op。
         */
        fun toolArgumentsDelta(itemId: String?, wireCallId: String?, outputIndex: Int?, delta: String): List<StreamChunk> {
            if (delta.isEmpty()) {
                requireValidToolIdentityShape(itemId, outputIndex, "function_call_arguments.delta")
                if (itemId == null && wireCallId == null &&
                    (outputIndex == null || outputIndex !in toolLedgersByOutputIndex)
                ) {
                    throw ToolStreamProtocolException(
                        code = "missing_item_id",
                        message = "function_call_arguments.delta requires a locatable tool call " +
                            "identity (item_id, call_id or a registered output_index)",
                    )
                }
                return emptyList()
            }
            val ledger = resolveToolLedger(itemId, wireCallId, outputIndex, "function_call_arguments.delta")
            if (ledger.doneSeen) throw ToolStreamProtocolException(
                code = "arguments_after_done",
                message = "received non-empty arguments delta after done for call '${ledger.callId}'",
            )
            return buildList {
                addAll(ensureToolStarted(ledger))
                // 首个非空 delta 接管 initial 快照：added 里的 arguments 从此不再参与发射
                ledger.deltaSeen = true
                ledger.initialArguments = ""
                ledger.emittedInput.append(delta)
                add(StreamChunk.ToolCallDelta(ledger.callId, inputDelta = delta))
            }
        }

        /**
         * arguments.done / output_item.done 统一收口：两种 done 任意先后、同值重发幂等。
         * 未发任何 delta 时发射最终快照一次（优先非空 final arguments，否则 initial）；
         * 已发 delta 时 final arguments 按解析后 JSON 结构与已发射输入比较（非字符串比较），
         * 一致/缺失 no-op，冲突是协议错误。
         */
        fun completeToolCall(
            itemId: String?,
            wireCallId: String?,
            outputIndex: Int?,
            finalName: String?,
            finalArguments: String?,
        ): List<StreamChunk> {
            val ledger = resolveToolLedger(itemId, wireCallId, outputIndex, "function_call done")
            if (ledger.doneSeen) {
                if (finalArguments != null && !argumentsEquivalent(ledger.emittedInput.toString(), finalArguments)) {
                    throw ToolStreamProtocolException(
                        code = "conflicting_arguments",
                        message = "repeated done for call '${ledger.callId}' carries different arguments",
                    )
                }
                return emptyList()
            }
            ledger.doneSeen = true
            return buildList {
                if (ledger.name.isEmpty() && !finalName.isNullOrEmpty()) {
                    ledger.name = finalName
                }
                addAll(ensureToolStarted(ledger))
                val current = ledger.emittedInput.toString()
                if (ledger.deltaSeen) {
                    if (finalArguments != null && !argumentsEquivalent(current, finalArguments)) {
                        throw ToolStreamProtocolException(
                            code = "conflicting_arguments",
                            message = "done arguments for call '${ledger.callId}' conflict with " +
                                "already streamed deltas",
                        )
                    }
                } else {
                    // 无 delta：择非空 final 快照否则 initial，只发一次
                    val snapshot = finalArguments?.takeIf { it.isNotEmpty() }
                        ?: ledger.initialArguments.takeIf { it.isNotEmpty() }
                    if (snapshot != null) {
                        ledger.emittedInput.setLength(0)
                        ledger.emittedInput.append(snapshot)
                        add(StreamChunk.ToolCallDelta(ledger.callId, inputDelta = snapshot))
                    }
                }
                ledger.ended = true
                add(StreamChunk.ToolCallEnd(ledger.callId))
            }
        }

        /** 空白 item_id 与负 output_index 是非法输入，路由前直接拒绝。 */
        private fun requireValidToolIdentityShape(itemId: String?, outputIndex: Int?, event: String) {
            if (itemId != null && itemId.isBlank()) throw ToolStreamProtocolException(
                code = "missing_item_id",
                message = "$event requires a non-blank item id",
            )
            if (outputIndex != null && outputIndex < 0) throw ToolStreamProtocolException(
                code = "invalid_output_index",
                message = "$event carries negative output_index $outputIndex",
            )
        }

        /**
         * 三条身份线索（item_id / call_id / output_index）解析到同一账本：
         * - 空白 item_id 与负 output_index 是非法输入，直接拒绝；
         * - 任意两条已登记线索指向不同账本、或新线索与已解析账本的既有身份
         *   冲突（不同 call_id、不同真实 item_id、不同已绑 index），一律
         *   fail-closed——不同调用绝不能因线索碰撞被合并；
         * - 真实 item_id 仅在账本尚无（call-only 先建）时补绑；已登记的非空
         *   call_id 不可变更，旧规范的 fallback callId（=itemId）被迟到真
         *   call_id 顶替仍按冲突拒绝；
         * - 未登记的 output_index 只是归属声明：绑定到本次解析出的账本，
         *   但绝不能单凭它创建调用——item_id 与 call_id 全缺时拒绝；
         * - 新账本的 wire 身份（call_id，缺省回退 item_id）必须独占。
         *   已定位账本的事件省略 call_id 不代表重新声明 fallback：item 与
         *   call 是不同命名空间，保留已绑定的 wire id。
         */
        private fun resolveToolLedger(
            itemId: String?,
            wireCallId: String?,
            outputIndex: Int?,
            event: String,
        ): ToolCallLedger {
            requireValidToolIdentityShape(itemId, outputIndex, event)
            val byItem = itemId?.let { toolLedgersByItemId[it] }
            val byCall = wireCallId?.let { toolLedgersByCallId[it] }
            val byIndex = outputIndex?.let { toolLedgersByOutputIndex[it] }
            val resolved = byItem ?: byCall ?: byIndex
            if (resolved == null) {
                // 无已登记线索：只有 item_id 或 call_id 能创建账本；纯 index 身份
                // 不构成可定位的调用，缺身份事件不得瞎建工具。
                if (itemId == null && wireCallId == null) throw ToolStreamProtocolException(
                    code = "missing_item_id",
                    message = "$event requires a locatable tool call identity " +
                        "(item_id, call_id or a registered output_index)",
                )
                // 创建前的占用检查必须针对有效 callId（call_id，否则回退 item_id）：
                // 同一字符串被另一账本占用为真实 call_id 或 item fallback 时，
                // 两个不同调用会共享同一 wire 调用身份，保持原冲突拒绝。
                val callId = wireCallId ?: itemId!!
                toolLedgersByCallId[callId]?.let { other ->
                    throw ToolStreamProtocolException(
                        code = "conflicting_call_id",
                        message = "call_id '$callId' already bound to item '${other.itemId}', " +
                            "cannot merge item '${itemId ?: callId}'",
                    )
                }
                return ToolCallLedger(itemId = itemId, callId = callId, outputIndex = outputIndex).also {
                    if (itemId != null) toolLedgersByItemId[itemId] = it
                    toolLedgersByCallId[callId] = it
                    if (outputIndex != null) toolLedgersByOutputIndex[outputIndex] = it
                }
            }
            if ((byItem != null && byItem !== resolved) ||
                (byCall != null && byCall !== resolved) ||
                (byIndex != null && byIndex !== resolved)
            ) {
                throw ToolStreamProtocolException(
                    code = "conflicting_item_identity",
                    message = "$event identity clues point to different tool calls " +
                        "(item_id '$itemId', call_id '$wireCallId', output_index $outputIndex)",
                )
            }
            resolved.itemId?.let { boundItem ->
                // 两个不同真实 item 企图共享同一 call 身份：与创建期占用检查
                // 同语义，保持原 conflicting_call_id 分类。
                if (itemId != null && boundItem != itemId) throw ToolStreamProtocolException(
                    code = "conflicting_call_id",
                    message = "call '${resolved.callId}' already bound to item '$boundItem', " +
                        "cannot merge item '$itemId'",
                )
            }
            // 迟到的真实 call_id 与已登记身份不同（包括顶替掉 fallback 的 itemId）
            // 是身份冲突，明确拒绝而不是混合执行。
            if (wireCallId != null && wireCallId != resolved.callId) throw ToolStreamProtocolException(
                code = "conflicting_call_id",
                message = "tool call resolved to call_id '${resolved.callId}', " +
                    "but $event carries '$wireCallId'",
            )
            resolved.outputIndex?.let { boundIndex ->
                if (outputIndex != null && boundIndex != outputIndex) throw ToolStreamProtocolException(
                    code = "conflicting_output_index",
                    message = "call '${resolved.callId}' already bound to output_index $boundIndex, " +
                        "cannot be re-targeted by index $outputIndex",
                )
            }
            // 补绑：真实 item_id 只在账本还没有时登记；index 声明同理绑定到
            // 已解析账本（此时该 index 必然未登记给其他调用）。
            if (itemId != null && resolved.itemId == null) {
                resolved.itemId = itemId
                toolLedgersByItemId[itemId] = resolved
            }
            if (outputIndex != null && resolved.outputIndex == null) {
                resolved.outputIndex = outputIndex
                toolLedgersByOutputIndex[outputIndex] = resolved
            }
            return resolved
        }

        private fun ensureToolStarted(ledger: ToolCallLedger): List<StreamChunk> =
            if (!ledger.started) {
                ledger.started = true
                listOf(StreamChunk.ToolCallStart(ledger.callId, ledger.name))
            } else {
                emptyList()
            }

        fun startServerTool(tool: me.rerere.ai.ui.UIMessagePart.ServerTool): List<StreamChunk> =
            startServerTool(tool.toolCallId, tool.toolName, tool.input, tool.metadata)

        fun startServerTool(
            id: String,
            toolName: String,
            input: kotlinx.serialization.json.JsonElement? = null,
            metadata: JsonObject? = null,
        ): List<StreamChunk> {
            hasServerTool = true
            return if (openServerToolIds.add(id)) {
                listOf(StreamChunk.ServerToolStart(id, toolName, input, metadata))
            } else if (input != null || metadata != null) {
                listOf(StreamChunk.ServerToolStart(id, toolName, input, metadata))
            } else emptyList()
        }

        fun endServerTool(
            id: String,
            input: kotlinx.serialization.json.JsonElement? = null,
            output: kotlinx.serialization.json.JsonElement? = null,
            status: ServerToolStatus,
            metadata: JsonObject? = null,
        ): List<StreamChunk> {
            hasServerTool = true
            if (output != null) hasServerToolOutput = true
            openServerToolIds.remove(id)
            return listOf(StreamChunk.ServerToolEnd(id, input, output, status, metadata))
        }

        fun finish(
            finishReason: String? = null,
            responseId: String? = null,
            model: String? = null,
            conversationTitle: String? = null,
            flushUnconfirmedTools: Boolean = true,
        ): List<StreamChunk> {
            if (finished) return emptyList()
            finished = true
            return buildList {
                openTextIds.toList().forEach { addAll(endText(it)) }
                reasoningMetadata.toMap().forEach { (itemId, metadata) ->
                    addAll(endReasoningItem(itemId, metadata))
                }
                openReasoningIds.toList().forEach { addAll(endReasoning(it, null)) }
                openImageIds.toList().forEach { addAll(endImage(it)) }
                // 正常结束时收尾未 done 的调用：只有 initial 快照的调用一次性 flush 一次；
                // 异常/取消/生图部分失败路径不得把半成品调用冲刷为可执行工具。
                // 遍历 call_id 别名表（唯一全量账本集合）：call-only 账本没有
                // item_id 也必须收尾，且每个账本只发一次 End。
                if (flushUnconfirmedTools) {
                    toolLedgersByCallId.values.toList().forEach { ledger ->
                        if (!ledger.ended) {
                            addAll(ensureToolStarted(ledger))
                            if (!ledger.deltaSeen && ledger.initialArguments.isNotEmpty()) {
                                ledger.emittedInput.setLength(0)
                                ledger.emittedInput.append(ledger.initialArguments)
                                add(StreamChunk.ToolCallDelta(
                                    ledger.callId,
                                    inputDelta = ledger.initialArguments,
                                ))
                            }
                            ledger.ended = true
                            add(StreamChunk.ToolCallEnd(ledger.callId))
                        }
                    }
                }
                reasoningStartedAt.clear()
                openServerToolIds.clear()
                add(StreamChunk.Finish(finishReason, responseId, model, conversationTitle))
            }
        }

        private fun argumentsEquivalent(emitted: String, done: String): Boolean {
            if (emitted == done) return true
            val emittedJson = runCatching { json.parseToJsonElement(emitted) }.getOrNull()
            val doneJson = runCatching { json.parseToJsonElement(done) }.getOrNull()
            // 两边都能解析成 JSON 时按结构比较（忽略格式差异）；
            // 任一侧解析失败时退化为字符串比较，不臆造等价。
            return emittedJson != null && doneJson != null && emittedJson == doneJson
        }
    }

    /** 一个 function_call 的生命周期账本；身份和参数状态都保留到响应结束。 */
    private class ToolCallLedger(
        /** wire item_id；call-only 输入先建账本时为 null，真实 id 到达后补绑 */
        var itemId: String?,
        /** wire call_id 非空白时用之，否则回退到 itemId；登记后不可变 */
        val callId: String,
        /** wire output_index；仅作归属线索登记，不作创建依据 */
        var outputIndex: Int? = null,
        var name: String = "",
        var initialArguments: String = "",
        var started: Boolean = false,
        var deltaSeen: Boolean = false,
        var doneSeen: Boolean = false,
        var ended: Boolean = false,
        var executed: Boolean = false,
        val emittedInput: StringBuilder = StringBuilder(),
    )
}

private fun JsonObject.stringField(name: String) = (get(name) as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.imageMime(data: String): String {
    if (data.startsWith("data:image/", ignoreCase = true)) {
        return data.substringAfter("data:", data).substringBefore(';').lowercase()
    }
    return when (stringField("output_format")?.lowercase()) {
        "webp" -> "image/webp"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        else -> when {
            data.startsWith("UklGR") -> "image/webp"
            data.startsWith("/9j/") -> "image/jpeg"
            else -> "image/png"
        }
    }
}

internal fun JsonObject.extractValidatedImage(raw: String?): Pair<String, String>? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val explicitMime: String?
    val payload: String
    if (trimmed.startsWith("data:", ignoreCase = true)) {
        val markerIndex = trimmed.indexOf(";base64,", ignoreCase = true)
        if (markerIndex < 0) return null
        explicitMime = trimmed.substring("data:".length, markerIndex)
            .substringBefore(';')
            .trim()
            .lowercase()
            .takeIf { it.startsWith("image/") }
        payload = trimmed.substring(markerIndex + ";base64,".length)
    } else {
        explicitMime = null
        payload = trimmed
    }
    val compact = if (payload.any(Char::isWhitespace)) payload.filterNot(Char::isWhitespace) else payload
    if (compact.isEmpty()) return null
    val hasStandard = '+' in compact || '/' in compact
    val hasUrlSafe = '-' in compact || '_' in compact
    if (hasStandard && hasUrlSafe) return null
    val standard = if (hasUrlSafe) compact.replace('-', '+').replace('_', '/') else compact
    val normalized = if ('=' in standard) {
        standard
    } else {
        when (standard.length % 4) {
            0 -> standard
            1 -> return null
            2 -> "$standard=="
            3 -> "$standard="
            else -> return null
        }
    }
    val decoded = runCatching { Base64.getDecoder().decode(normalized) }.getOrNull() ?: return null
    if (decoded.isEmpty()) return null
    val mime = explicitMime ?: imageMime(normalized)
    return mime to normalized
}

internal fun JsonObject.responseImageOrNull(): Pair<String, String>? =
    extractValidatedImage(stringField("result"))

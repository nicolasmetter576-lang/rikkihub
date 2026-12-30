package me.rerere.rikkihub.data.siwc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.takeWhile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.GenerationTrace
import me.rerere.ai.provider.GenerationTrace.Companion.generationCalls
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import java.util.UUID
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.provider.providers.openai.ResponseApiStreamDecoder
import me.rerere.ai.provider.providers.openai.SIWC_REASONING_ACCOUNT_KEY
import me.rerere.ai.provider.providers.openai.SIWC_REASONING_MODEL_KEY
import me.rerere.ai.provider.stream.DecodeResult
import me.rerere.ai.ui.OpenAIReasoningMetadata
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.util.streamingJsonObjectBody
import me.rerere.common.http.SseEvent
import me.rerere.common.http.sseFlow
import me.rerere.rikkihub.data.ai.UsageAccountSlot
import me.rerere.rikkihub.data.datastore.DEFAULT_SIWC_PROVIDER_ID
import okhttp3.Request

internal val SiwcAccount.reasoningAccountKey: String
    get() {
        val raw = subject?.takeIf { it.isNotBlank() }?.let { "$clientId:$it" } ?: clientId
        return UUID.nameUUIDFromBytes("siwc-account:$raw".encodeToByteArray()).toString()
    }

internal class SiwcProvider(val accounts: SiwcAccounts) : Provider<ProviderSetting.Siwc> {
    private val generationCalls = accounts.protocol.client.generationCalls(GenerationTrace.newPool())

    // Remote settings and generic provider probes must never cause an account request.
    override suspend fun listModels(providerSetting: ProviderSetting.Siwc) = providerSetting.models

    override suspend fun generateText(
        providerSetting: ProviderSetting.Siwc,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        val handler = StreamChunkHandler(params.model)
        val base = listOf(UIMessage.user(""))
        var finish: StreamChunk.Finish? = null
        streamText(providerSetting, messages, params).collect {
            handler.ingest(base, it)
            if (it is StreamChunk.Finish) finish = it
        }
        val terminal = checkNotNull(finish)
        return TextGenerationResult(
            id = terminal.responseId.orEmpty(), model = terminal.model ?: params.model.modelId,
            message = handler.snapshot().last(), usage = handler.usage, hasCompleteUsage = handler.hasCompleteUsage,
            finishReason = terminal.finishReason,
        )
    }

    internal fun body(messages: List<UIMessage>, params: TextGenerationParams, account: SiwcAccount): JsonObject {
        val slug = params.model.modelId
        val accountKey = account.reasoningAccountKey
        if (BuiltInTools.Search in params.model.tools && slug in account.noSearch) throw SiwcFailure("search_unavailable")
        val history = messages.map { message ->
            val matchingEncryptedIds = message.parts
                .filterIsInstance<UIMessagePart.Reasoning>()
                .mapNotNull { part ->
                    if (!part.matchesSiwcProvenance(accountKey, slug)) return@mapNotNull null
                    val meta = part.metadataAs<OpenAIReasoningMetadata>()
                    meta?.reasoningId?.takeIf { !meta.encryptedContent.isNullOrBlank() }
                }
                .toSet()
            message.copy(parts = message.parts.filter { part ->
                when (part) {
                    is UIMessagePart.ServerTool -> false
                    is UIMessagePart.Reasoning -> {
                        if (!part.matchesSiwcProvenance(accountKey, slug)) {
                            false
                        } else {
                            val meta = part.metadataAs<OpenAIReasoningMetadata>()
                            !meta?.encryptedContent.isNullOrBlank() ||
                                (meta?.reasoningId != null && meta.reasoningId in matchingEncryptedIds)
                        }
                    }
                    else -> true
                }
            })
        }
        if (history.lastOrNull()?.parts?.any { it is UIMessagePart.Audio || it is UIMessagePart.Video } == true) {
            throw SiwcFailure("unsupported_input")
        }
        val safe = params.copy(
            model = params.model.copy(tools = params.model.tools.intersect(setOf(BuiltInTools.Search))),
            customBody = emptyList(), customHeaders = emptyList(), sensitiveContent = true,
            requestConversationTitle = false,
        )
        // Enforce workspace exclusions on the flat functions before grouping them for SIWC.
        val raw = ResponseAPI(
            client = accounts.protocol.client,
            siwcAccount = accountKey,
            siwcModel = slug,
        ).buildRequestBody(ProviderSetting.OpenAI(), history, safe, stream = true)
        val tools = (raw["tools"] as? JsonArray).orEmpty().map { it.jsonObject }
        val functions = tools.filter { it.field("type") == "function" }
        return buildJsonObject {
            put("model", params.model.modelId)
            put("stream", true)
            put("store", false)
            raw["instructions"]?.let { put("instructions", it) }
            put("input", JsonArray((raw["input"] as JsonArray).map {
                val item = it.jsonObject
                if (item.field("type") == "function_call") JsonObject(item + ("namespace" to JsonPrimitive("rikkihub")))
                else item
            }))
            val effort = params.reasoningLevel.effort.takeIf { it in account.efforts[slug].orEmpty() }
            val summary = slug in account.summaries && params.reasoningLevel != ReasoningLevel.OFF
            if (effort != null || summary) put("reasoning", buildJsonObject {
                if (effort != null) put("effort", effort)
                if (summary) put("summary", "auto")
            })
            put("include", buildJsonArray {
                add("reasoning.encrypted_content")
            })
            params.sessionId?.takeIf { it.isNotBlank() }?.let { put("prompt_cache_key", it) }
            if (tools.isNotEmpty()) put("tools", buildJsonArray {
                if (functions.isNotEmpty()) add(buildJsonObject {
                    put("type", "namespace")
                    put("name", "rikkihub")
                    put("description", "Tools available in RikkiHub")
                    put("tools", JsonArray(functions))
                })
                tools.filter { it.field("type") == "web_search" }.forEach { add(it) }
            })
        }
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.Siwc,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = flow {
        val permit = currentCoroutineContext()[UsageAccountSlot]?.siwcPermit ?: throw SiwcFailure("phone_chat_only")
        if (providerSetting.id != DEFAULT_SIWC_PROVIDER_ID || !providerSetting.enabled ||
            params.model.providerOverwrite != null || providerSetting.models.none {
                it.id == params.model.id && it.modelId == params.model.modelId
            }) throw SiwcFailure("selection_changed")
        accounts.authorized(permit, params.model) { account ->
            val access = account.tokens!!.access!!
            val payload = body(messages, params, account)
            val sessionId = params.sessionId?.takeIf { it.isNotBlank() }
            val request = Request.Builder().url("$SIWC_RESOURCE/responses")
                .header("Authorization", "Bearer $access").header("Accept", "text/event-stream")
                .apply {
                    if (sessionId != null) {
                        header("session-id", sessionId)
                        header("thread-id", sessionId)
                        header("x-client-request-id", sessionId)
                    }
                }
                .tag(GenerationTrace::class.java, currentCoroutineContext()[GenerationTrace])
                .post(Json.streamingJsonObjectBody(payload).once()).build()
            val decoder = SiwcEvents(account.reasoningAccountKey, params.model.modelId)
            var completed = false
            generationCalls.sseFlow(request, ::siwcHttpError).takeWhile { event ->
                when (event) {
                    SseEvent.Open -> true
                    SseEvent.Closed -> false
                    is SseEvent.Failure -> throw event.throwable ?: SiwcFailure("stream_failed")
                    is SseEvent.Event -> {
                        if (event.data.trim() == "[DONE]") throw SiwcFailure("stream_interrupted")
                        val data = Json.parseToJsonElement(event.data).jsonObject
                        val type = data.field("type") ?: event.type ?: throw SiwcFailure("invalid_event")
                        val result = decoder.accept(if ("type" in data) data else JsonObject(data + ("type" to JsonPrimitive(type))))
                        completed = result.completed
                        result.chunks.forEach { emit(it) }
                        !completed
                    }
                }
            }.collect {}
            if (!completed) throw SiwcFailure("stream_interrupted")
        }
    }.catch { error ->
        // A transport failure may have consumed usage. Never trigger the generic retry path.
        if (error is CancellationException || error is SiwcFailure) throw error
        throw SiwcFailure("request_interrupted")
    }.flowOn(Dispatchers.IO)
}

private fun UIMessagePart.Reasoning.matchesSiwcProvenance(accountKey: String, modelSlug: String): Boolean {
    val meta = metadata ?: return false
    return meta.field(SIWC_REASONING_ACCOUNT_KEY) == accountKey &&
        meta.field(SIWC_REASONING_MODEL_KEY) == modelSlug
}

private class SiwcEvents(
    private val accountKey: String,
    private val modelSlug: String,
) {
    private val decoder = ResponseApiStreamDecoder()
    private val citations = mutableSetOf<UIMessageAnnotation.UrlCitation>()
    private val functions = mutableSetOf<String>()

    private fun JsonObject?.withSiwcProvenance(): JsonObject = JsonObject(
        orEmpty() + mapOf(
            SIWC_REASONING_ACCOUNT_KEY to JsonPrimitive(accountKey),
            SIWC_REASONING_MODEL_KEY to JsonPrimitive(modelSlug),
        ),
    )

    fun accept(data: JsonObject): DecodeResult {
        val response = data["response"] as? JsonObject
        val type = data.field("type")
        val chunks = mutableListOf<StreamChunk>()
        fun cite(annotation: JsonObject?) {
            if (annotation?.field("type") != "url_citation") return
            val url = annotation.field("url") ?: return
            if (!url.startsWith("https://") && !url.startsWith("http://")) return
            val citation = UIMessageAnnotation.UrlCitation(annotation.field("title") ?: url, url)
            if (citations.add(citation)) chunks += StreamChunk.Annotations(listOf(citation))
        }
        fun inspect(item: JsonObject, index: Int? = null) {
            when (item.field("type")) {
                "function_call" -> {
                    val namespace = item.field("namespace")
                    if (namespace != null && namespace != "rikkihub") throw SiwcFailure("invalid_tool_namespace")
                    val callId = item.field("call_id") ?: throw SiwcFailure("invalid_tool_call")
                    if (type == "response.output_item.done") functions.add(callId)
                    if (index != null && functions.add(callId)) {
                        chunks += decoder.acceptPayload(buildJsonObject {
                            put("type", "response.output_item.done")
                            put("output_index", index)
                            put("item", item)
                        }).chunks
                    }
                }
                "message" -> (item["content"] as? JsonArray)?.filterIsInstance<JsonObject>()?.forEach { part ->
                    (part["annotations"] as? JsonArray)?.forEach { cite(it as? JsonObject) }
                }
            }
        }
        when (type) {
            "response.failed", "error" -> throw siwcError(response ?: data)
            "response.cancelled", "response.incomplete" -> throw SiwcFailure("stream_incomplete")
            "response.output_text.annotation.added" -> cite(data["annotation"] as? JsonObject)
            "response.output_item.added", "response.output_item.done" -> inspect(data.getValue("item").jsonObject)
            "response.completed" -> {
                if (response == null || response["error"] is JsonObject) throw siwcError(response ?: data)
                if (response.field("status") != "completed") throw SiwcFailure("stream_incomplete")
                (response["output"] as? JsonArray)?.forEachIndexed { index, item -> inspect(item.jsonObject, index) }
            }
        }
        val result = decoder.acceptPayload(data)
        if (result.completed != (type == "response.completed")) throw SiwcFailure("stream_incomplete")
        for (chunk in result.chunks) {
            chunks += when (chunk) {
                is StreamChunk.ServerToolStart -> chunk.copy(metadata = null)
                is StreamChunk.ServerToolEnd -> chunk.copy(metadata = null)
                is StreamChunk.ReasoningStart -> chunk.copy(metadata = chunk.metadata.withSiwcProvenance())
                is StreamChunk.ReasoningDelta -> chunk.copy(metadata = chunk.metadata.withSiwcProvenance())
                is StreamChunk.ReasoningEnd -> chunk.copy(metadata = chunk.metadata.withSiwcProvenance())
                else -> chunk
            }
        }
        return result.copy(chunks = chunks)
    }
}

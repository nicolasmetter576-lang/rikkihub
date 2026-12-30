package me.rerere.ai.provider.providers.openai

import me.rerere.ai.util.httpFailure
import org.slf4j.LoggerFactory
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.onFailure
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.accumulateUsage
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.GenerationTrace
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.rotationStrategyOrDefault
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.provider.providers.PartGroup
import me.rerere.ai.provider.providers.deepseek.DEEPSEEK_RESPONSES_PATHS
import me.rerere.ai.provider.providers.deepseek.applyDeepSeekNativeTitleIfEligible
import me.rerere.ai.provider.providers.deepseek.executeWithDeepSeekTitleFallback
import me.rerere.ai.provider.providers.deepseek.extractJsonTitleString
import me.rerere.ai.provider.providers.deepseek.streamWithDeepSeekTitleFallback
import me.rerere.ai.provider.providers.deepseek.stripAutoInjectedDeepSeekTitle
import me.rerere.ai.provider.providers.groupPartsByToolBoundary
import me.rerere.ai.provider.providers.splitSystemPrompt
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.OpenAIReasoningMetadata
import me.rerere.ai.ui.ReasoningType
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.classifyProviderFinishReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.CredentialLogTag
import me.rerere.ai.util.CredentialPool
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.apiKeyCandidates
import me.rerere.ai.util.configureReferHeaders
import me.rerere.ai.util.configureSessionHeaders
import me.rerere.ai.util.ImageLimits
import me.rerere.ai.util.encodeBase64
import me.rerere.ai.util.fitImages
import me.rerere.ai.util.codexDataUrl
import me.rerere.ai.util.json
import me.rerere.ai.util.mergeCustomBody
import me.rerere.ai.util.parseErrorDetail
import me.rerere.ai.util.releaseOnFirstChunk
import me.rerere.ai.util.streamingJsonObjectBody
import me.rerere.ai.provider.TextRequestCapture.Companion.captureTextRequest
import me.rerere.ai.util.tagSensitiveIf
import me.rerere.ai.util.StreamingJsonRequestBody
import me.rerere.ai.util.parseRetryAfterMillis
import me.rerere.ai.util.stringSafe
import me.rerere.ai.util.mergeCustomHeaders
import me.rerere.common.http.await
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import java.io.IOException
import java.util.UUID
import kotlin.time.Clock

/** OpenAI Responses API 的 `max_output_tokens` 最小值。 */
private const val RESPONSES_MIN_OUTPUT_TOKENS = 16

const val SIWC_REASONING_ACCOUNT_KEY = "siwc_account"
const val SIWC_REASONING_MODEL_KEY = "siwc_model"
private const val RESPONSES_REASONING_SOURCE_KEY = "responses_source"
private const val RESPONSES_REASONING_MODEL_KEY = "responses_model"

private val logger = LoggerFactory.getLogger("ResponseAPI")

class ResponseAPI(
    private val client: Call.Factory,
    private val credentialPool: CredentialPool = CredentialPool(),
    private val interruptedFinalAnswer: ((IOException) -> Exception)? = null,
    private val codexAccount: String? = null,
    private val siwcAccount: String? = null,
    private val siwcModel: String? = null,
) : OpenAIImpl {
    override suspend fun generateText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): TextGenerationResult = withContext(Dispatchers.IO) {
        val (body, autoTitleInjected) = buildRequestBodyWithMetadata(
            providerSetting = providerSetting,
            messages = messages,
            params = params,
            stream = false,
        )
        val codexHistory = messages.any { it.hasCodexData }
        executeWithDeepSeekTitleFallback(
            autoTitleInjected = autoTitleInjected,
            primary = { generateTextWithBody(providerSetting, params, body, codexHistory) },
            fallbackWithoutTitle = {
                generateTextWithBody(providerSetting, params, stripAutoInjectedDeepSeekTitle(body), codexHistory)
            },
        )
    }

    private suspend fun generateTextWithBody(
        providerSetting: ProviderSetting.OpenAI,
        params: TextGenerationParams,
        bodyJsonObject: JsonObject,
        codexHistory: Boolean,
    ): TextGenerationResult {
        val requestBody = json.streamingJsonObjectBody(bodyJsonObject)

        return credentialPool.executeWithFailover(
            providerId = providerSetting.id.toString(),
            modelId = params.model.modelId,
            candidates = providerSetting.apiKeyCandidates(),
            strategy = providerSetting.rotationStrategyOrDefault(),
        ) { cred ->
            val request = Request.Builder()
                .tag(Any::class.java, params.requestTag)
                .apply {
                    if (cred.displayLabel.isNotBlank()) {
                        tag(CredentialLogTag::class.java, CredentialLogTag(cred.displayLabel))
                    }
                }
                .observeResponses(params, requestBody, codexHistory)
                .tag(GenerationTrace::class.java, currentCoroutineContext()[GenerationTrace])
                .url("${providerSetting.baseUrl}${providerSetting.responsesPath}")
                .headers(providerSetting.mergeCustomHeaders(params.customHeaders))
                .post(requestBody)
                .addHeader("Authorization", "Bearer ${cred.value}")
                .configureReferHeaders(providerSetting.baseUrl)
                .configureSessionHeaders(providerSetting.baseUrl, params.resolvedSessionId(providerSetting))
                .build()

            // await() waits for the response headers; reading the body can still block.
            client.newCall(request).await().use { response ->
                if (!response.isSuccessful) {
                    throw HttpException(
                        "Failed to get response: ${response.code} ${response.body.string()}",
                        statusCode = response.code,
                        retryAfterMillis = parseRetryAfterMillis(response.header("Retry-After")),
                    )
                }

                val bodyStr = response.body.string()
                val bodyJson = json.parseToJsonElement(bodyStr).jsonObject
                val parsed = parseResponseOutput(bodyJson)
                val source = responsesReasoningSource(providerSetting)
                parsed.copy(
                    message = parsed.message.withResponsesReasoningProvenance(source, params.model.modelId),
                )
            }
        }
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): Flow<StreamChunk> {
        val (body, autoTitleInjected) = buildRequestBodyWithMetadata(
            providerSetting = providerSetting,
            messages = messages,
            params = params,
            stream = true,
        )
        val codexHistory = messages.any { it.hasCodexData }
        fun streamForBody(bodyJsonObject: JsonObject): Flow<StreamChunk> {
            val requestBody = json.streamingJsonObjectBody(bodyJsonObject)
            return credentialPool.streamWithFailover(
                providerId = providerSetting.id.toString(),
                modelId = params.model.modelId,
                candidates = providerSetting.apiKeyCandidates(),
                strategy = providerSetting.rotationStrategyOrDefault(),
            ) { cred ->
                streamSingleRequest(providerSetting, params, requestBody, cred.value, cred.displayLabel, codexHistory)
            }.releaseOnFirstChunk(requestBody)
        }
        return streamWithDeepSeekTitleFallback(
            autoTitleInjected = autoTitleInjected,
            primary = { streamForBody(body) },
            fallbackWithoutTitle = { streamForBody(stripAutoInjectedDeepSeekTitle(body)) },
        )
    }

    private fun Request.Builder.observeResponses(
        params: TextGenerationParams,
        body: StreamingJsonRequestBody<JsonObject>,
        codexHistory: Boolean,
    ): Request.Builder {
        tagSensitiveIf(params.sensitiveContent || codexHistory)
        val capture = params.requestCapture?.takeUnless { params.sensitiveContent } ?: return this
        if (!codexHistory) return captureTextRequest(capture, "Responses")
        return captureTextRequest(capture, "Responses") { capture.writeCodexProjection(checkNotNull(body.jsonPayload), it) }
    }

    private fun streamSingleRequest(
        providerSetting: ProviderSetting.OpenAI,
        params: TextGenerationParams,
        requestBody: StreamingJsonRequestBody<JsonObject>,
        apiKey: String,
        credentialLabel: String,
        codexHistory: Boolean,
    ): Flow<StreamChunk> = callbackFlow {
        val request = Request.Builder()
            .tag(Any::class.java, params.requestTag)
            .apply {
                if (credentialLabel.isNotBlank()) {
                    tag(CredentialLogTag::class.java, CredentialLogTag(credentialLabel))
                }
            }
            .observeResponses(params, requestBody, codexHistory)
            .tag(GenerationTrace::class.java, currentCoroutineContext()[GenerationTrace])
            .url("${providerSetting.baseUrl}${providerSetting.responsesPath}")
            .headers(providerSetting.mergeCustomHeaders(params.customHeaders))
            .post(requestBody)
            .addHeader("Authorization", "Bearer $apiKey")
            .configureReferHeaders(providerSetting.baseUrl)
            .configureSessionHeaders(providerSetting.baseUrl, params.resolvedSessionId(providerSetting))
            .build()

        val decoder = ResponseApiStreamDecoder(interruptedFinalAnswer)
        val reasoningSource = responsesReasoningSource(providerSetting)
        val reasoningModel = params.model.modelId

        fun sendChunks(chunks: Iterable<StreamChunk>) {
            // trySendBlocking 阻塞等待通道可收, 不会在缓冲满时丢弃 delta (#1295)
            chunks.forEach { rawChunk ->
                val chunk = when (rawChunk) {
                    is StreamChunk.ReasoningStart -> rawChunk.copy(
                        metadata = rawChunk.metadata.withResponsesProvenance(reasoningSource, reasoningModel),
                    )
                    is StreamChunk.ReasoningDelta -> rawChunk.copy(
                        metadata = rawChunk.metadata.withResponsesProvenance(reasoningSource, reasoningModel),
                    )
                    is StreamChunk.ReasoningEnd -> rawChunk.copy(
                        metadata = rawChunk.metadata.withResponsesProvenance(reasoningSource, reasoningModel),
                    )
                    else -> rawChunk
                }
                trySendBlocking(chunk).onFailure { e ->
                    if (params.sensitiveContent) {
                        logger.warn("onEvent: chunk dropped (${e?.javaClass?.simpleName})")
                    } else {
                        logger.warn("onEvent: chunk dropped (${e?.message})")
                    }
                }
            }
        }

        val listener = object : EventSourceListener() {
            override fun onEvent(
                eventSource: EventSource,
                id: String?,
                type: String?,
                data: String
            ) {
                if (!params.sensitiveContent) {
                    logger.debug("onEvent: $id/$type $data")
                }
                try {
                    val result = decoder.accept(SseEvent(id = id, event = type, data = data))
                    sendChunks(result.chunks)
                    if (result.completed) close()
                } catch (e: Throwable) {
                    close(e)
                    eventSource.cancel()
                }
            }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                if (isClosedForSend) return
                var exception = t

                if (params.sensitiveContent) {
                    logger.error("[onFailure] 发生错误: ${t?.javaClass?.name} / HTTP ${response?.code}")
                } else {
                    logger.error("[onFailure] 发生错误: ${t?.javaClass?.name} ${t?.message} / $response", t)
                }

                val bodyRaw = response?.body?.stringSafe()
                try {
                    if (!bodyRaw.isNullOrBlank()) {
                        val bodyElement = Json.parseToJsonElement(bodyRaw)
                        if (!params.sensitiveContent) {
                            logger.info("onFailure: $bodyElement")
                        }
                        exception = bodyElement.parseErrorDetail()
                        if (!params.sensitiveContent) {
                            logger.info("onFailure: $exception")
                        }
                    }
                } catch (e: Throwable) {
                    if (params.sensitiveContent) {
                        logger.warn("onFailure: failed to parse error response (${e.javaClass.simpleName})")
                    } else {
                        logger.warn("onFailure: failed to parse from $bodyRaw", e)
                    }
                } finally {
                    val error = httpFailure(exception, response, bodyRaw)
                    close(if (error is IOException && response?.isSuccessful != false) decoder.streamFailure(error) else error)
                }
            }

            override fun onClosed(eventSource: EventSource) {
                try {
                    sendChunks(decoder.onClosed())
                    close()
                } catch (e: Throwable) {
                    close(e)
                }
            }
        }

        val eventSource = EventSources.createFactory(client)
            .newEventSource(request, listener)

        awaitClose {
            logger.debug("[awaitClose] 关闭eventSource ")
            eventSource.cancel()
        }
        // trySendBlocking + 无界 buffer, 保证 SSE 回调线程不会被背压丢弃 delta (#1295)
    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)

    fun buildRequestBody(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        stream: Boolean
    ): JsonObject = buildRequestBodyWithMetadata(providerSetting, messages, params, stream).first

    private fun buildRequestBodyWithMetadata(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        stream: Boolean,
    ): Pair<JsonObject, Boolean> {
        val host = providerSetting.baseUrl.toHttpUrl().host
        val capabilities = resolveResponseProviderCapabilities(host)
        val reasoningSource = if (codexAccount == null && siwcAccount == null) {
            responsesReasoningSource(providerSetting)
        } else {
            null
        }
        val customPromptCacheKey = params.customBody.lastOrNull { it.key == "prompt_cache_key" }?.value
        val omitPromptCacheKey = customPromptCacheKey is JsonNull
        val merged = buildJsonObject {
            put("model", params.model.modelId)
            put("stream", stream)
            put("store", false)

            if (isModelAllowTemperature(params.model)) {
                if (params.temperature != null) put("temperature", params.temperature)
                if (params.topP != null) put("top_p", params.topP)
            }
            // Responses API 要求 max_output_tokens >= 16；更小的值（如缓存保活重放的 maxTokens=1）
            // 由适配器换算为协议下限，而不是让请求 400。
            if (params.maxTokens != null) {
                put("max_output_tokens", params.maxTokens.coerceAtLeast(RESPONSES_MIN_OUTPUT_TOKENS))
            }

            // system instructions
            val systemMessages = messages.splitSystemPrompt().system
            if (systemMessages.isNotEmpty()) {
                put(
                    "instructions",
                    systemMessages.flatMap { it.parts.filterIsInstance<UIMessagePart.Text>() }.joinToString("\n") { it.text })
            }

            // messages
            put(
                "input",
                buildMessages(
                    messages = messages,
                    sensitiveContent = params.sensitiveContent,
                    reasoningSource = reasoningSource,
                    reasoningModel = params.model.modelId,
                    allowEncryptedContent = capabilities.supportEncryptedContent,
                ),
            )

            // reasoning
            val reasoningModel = params.model.abilities.contains(ModelAbility.REASONING)
            if (reasoningModel) {
                val level = params.reasoningLevel
                put("reasoning", buildJsonObject {
                    if (capabilities.supportsReasoningSummary) {
                        put("summary", "auto")
                    }
                    if (level != ReasoningLevel.AUTO) {
                        put("effort", level.effort)
                    }
                })
            }
            if (capabilities.supportEncryptedContent && reasoningModel) {
                put("include", buildJsonArray {
                    add("reasoning.encrypted_content")
                })
            }

            if (capabilities.supportsPromptCacheKey && !omitPromptCacheKey) {
                params.resolvedSessionId(providerSetting)?.takeIf { it.isNotBlank() }?.let {
                    put("prompt_cache_key", it)
                }
            }

            // tools
            // Response API 的 tools 是扁平数组, 函数工具和内置工具可以共存, 必须写在同一个 key 下,
            // 否则后写入的会覆盖前者
            val useFunctionTools =
                params.model.abilities.contains(ModelAbility.TOOL) && params.tools.isNotEmpty()
            val hasSupportedBuiltInTools = params.model.tools.any {
                it == BuiltInTools.Search || it == BuiltInTools.ImageGeneration
            }
            if (useFunctionTools || hasSupportedBuiltInTools) {
                putJsonArray("tools") {
                    if (useFunctionTools) {
                        params.tools.forEach { tool ->
                            add(buildJsonObject {
                                put("type", "function")
                                put("name", tool.name)
                                put("description", tool.description)
                                put(
                                    "parameters",
                                    json.encodeToJsonElement(
                                        tool.parameters()
                                    )
                                )
                                // 不传 strict 时按严格模式处理：schema 里的可选字段全部变成必填，
                                // 模型只能给本应省略的字段硬填默认值，导致工具参数校验失败
                                put("strict", false)
                            })
                        }
                    }
                    // built-in tools
                    params.model.tools.forEach { builtInTool ->
                        when (builtInTool) {
                            BuiltInTools.Search -> {
                                add(buildJsonObject {
                                    put("type", "web_search")
                                })
                            }

                            BuiltInTools.UrlContext -> {} // not supported

                            BuiltInTools.ImageGeneration -> {
                                add(buildJsonObject {
                                    put("type", "image_generation")
                                    if (codexAccount == null) put("model", "gpt-image-2.5-sunburst")
                                })
                            }
                        }
                    }
                }
            }
        }.mergeCustomBody(params.customBody).let { obj ->
            if (omitPromptCacheKey && obj["prompt_cache_key"] is JsonNull) {
                JsonObject(obj - "prompt_cache_key")
            } else {
                obj
            }
        }
        val (body, autoTitleInjected) = applyDeepSeekNativeTitleIfEligible(
            requestUrl = "${providerSetting.baseUrl}${providerSetting.responsesPath}",
            allowedPaths = DEEPSEEK_RESPONSES_PATHS,
            body = merged,
            requestConversationTitle = params.requestConversationTitle,
        )
        // 工作区禁用工具的最终 wire 保护（Codex 经同一路径）：检查扁平
        // tools 数组与 tool_choice 的名字，命中禁用名即拒绝发送。
        params.workspaceToolPolicy?.enforceResponsesApiBody(body)
        return body to autoTitleInjected
    }

    internal fun buildMessages(
        messages: List<UIMessage>,
        sensitiveContent: Boolean = false,
        reasoningSource: String? = null,
        reasoningModel: String? = null,
        allowEncryptedContent: Boolean = true,
    ) = buildJsonArray {
        messages.splitSystemPrompt().conversation
            .filter { message ->
                message.isValidToUpload() || message.parts.any { part ->
                    part is UIMessagePart.Reasoning &&
                        allowEncryptedContent &&
                        part.isReasoningOriginAllowed() &&
                        !part.metadataAs<OpenAIReasoningMetadata>()?.encryptedContent.isNullOrBlank() &&
                        listOf(part).matchesEncryptedSource(reasoningSource, reasoningModel)
                }
            }
            .fitImages(ImageLimits.OPENAI)
            .forEach { message ->
                if (message.role == MessageRole.ASSISTANT) {
                    addAssistantItems(
                        message = message,
                        sensitiveContent = sensitiveContent,
                        reasoningSource = reasoningSource,
                        reasoningModel = reasoningModel,
                        allowEncryptedContent = allowEncryptedContent,
                    )
                } else {
                    addUserItems(message, sensitiveContent)
                }
            }
    }

    private fun UIMessagePart.Reasoning.isReasoningOriginAllowed(): Boolean {
        val partCodexAccount = metadata?.get("codex_account")?.jsonPrimitive?.contentOrNull
        val partSiwcAccount = metadata?.get(SIWC_REASONING_ACCOUNT_KEY)?.jsonPrimitive?.contentOrNull
        val partSiwcModel = metadata?.get(SIWC_REASONING_MODEL_KEY)?.jsonPrimitive?.contentOrNull
        val partResponsesSource = metadata?.get(RESPONSES_REASONING_SOURCE_KEY)?.jsonPrimitive?.contentOrNull
        return when {
            codexAccount != null ->
                partCodexAccount == codexAccount && partSiwcAccount == null && partResponsesSource == null
            siwcAccount != null ->
                partSiwcAccount == siwcAccount &&
                    partSiwcModel == siwcModel &&
                    partCodexAccount == null &&
                    partResponsesSource == null
            else ->
                partCodexAccount == null && partSiwcAccount == null
        }
    }

    private fun List<UIMessagePart.Reasoning>.matchesEncryptedSource(
        reasoningSource: String?,
        reasoningModel: String?,
    ): Boolean {
        if (codexAccount != null || siwcAccount != null) return true
        val partSource = firstNotNullOfOrNull {
            it.metadata?.get(RESPONSES_REASONING_SOURCE_KEY)?.jsonPrimitive?.contentOrNull
        }
        val partModel = firstNotNullOfOrNull {
            it.metadata?.get(RESPONSES_REASONING_MODEL_KEY)?.jsonPrimitive?.contentOrNull
        }
        if (partSource != null && reasoningSource != null && partSource != reasoningSource) return false
        if (partModel != null && reasoningModel != null && partModel != reasoningModel) return false
        return true
    }

    private fun JsonArrayBuilder.addAssistantItems(
        message: UIMessage,
        sensitiveContent: Boolean,
        reasoningSource: String?,
        reasoningModel: String?,
        allowEncryptedContent: Boolean,
    ) {
        val groups = groupPartsByToolBoundary(message.parts)
        val contentBuffer = mutableListOf<UIMessagePart>()

        for (group in groups) {
            when (group) {
                is PartGroup.Content -> {
                    val emittedReasoningIds = mutableSetOf<String>()
                    group.parts.forEach { part ->
                        when (part) {
                            is UIMessagePart.Reasoning -> {
                                if (!part.isReasoningOriginAllowed()) {
                                    return@forEach
                                }
                                val reasoningMetadata = part.metadataAs<OpenAIReasoningMetadata>()
                                val reasoningId = reasoningMetadata?.reasoningId
                                if (reasoningId != null && !emittedReasoningIds.add(reasoningId)) {
                                    return@forEach
                                }
                                val reasoningParts = if (reasoningId == null) {
                                    listOf(part)
                                } else {
                                    group.parts.filterIsInstance<UIMessagePart.Reasoning>().filter { candidate ->
                                        candidate.isReasoningOriginAllowed() &&
                                            candidate.metadataAs<OpenAIReasoningMetadata>()?.reasoningId == reasoningId
                                    }
                                }
                                val rawEncryptedContent = reasoningParts.firstNotNullOfOrNull { candidate ->
                                    candidate.metadataAs<OpenAIReasoningMetadata>()?.encryptedContent?.takeIf { it.isNotBlank() }
                                }
                                val encryptedContent = if (
                                    rawEncryptedContent != null &&
                                    allowEncryptedContent &&
                                    reasoningParts.matchesEncryptedSource(reasoningSource, reasoningModel)
                                ) {
                                    rawEncryptedContent
                                } else {
                                    null
                                }
                                if (siwcAccount != null && encryptedContent == null) {
                                    return@forEach
                                }
                                if (rawEncryptedContent != null && encryptedContent == null) {
                                    return@forEach
                                }
                                // 先输出累积的文本/图片内容
                                if (contentBuffer.isNotEmpty()) {
                                    addContentItem(MessageRole.ASSISTANT, contentBuffer, sensitiveContent)
                                    contentBuffer.clear()
                                }
                                // 输出 reasoning item
                                add(buildJsonObject {
                                    put("type", "reasoning")
                                    reasoningId?.let { put("id", it) }
                                    put("summary", buildJsonArray {
                                        reasoningParts
                                            .filter { it.reasoningType == ReasoningType.SUMMARY_TEXT }
                                            .filter { it.reasoning.isNotEmpty() }
                                            .forEach {
                                                add(buildJsonObject {
                                                    put("type", "summary_text")
                                                    put("text", it.reasoning)
                                                })
                                            }
                                    })
                                    val content = reasoningParts
                                        .filter { it.reasoningType == ReasoningType.REASONING_TEXT }
                                        .filter { it.reasoning.isNotEmpty() }
                                    if (encryptedContent == null && content.isNotEmpty()) {
                                        put("content", buildJsonArray {
                                            content.forEach {
                                                add(buildJsonObject {
                                                    put("type", "reasoning_text")
                                                    put("text", it.reasoning)
                                                })
                                            }
                                        })
                                    }
                                    encryptedContent?.let {
                                        put("encrypted_content", it)
                                    }
                                })
                            }

                            is UIMessagePart.Image -> {
                                if (contentBuffer.isNotEmpty()) {
                                    addContentItem(MessageRole.ASSISTANT, contentBuffer, sensitiveContent)
                                    contentBuffer.clear()
                                }
                                addContentItem(MessageRole.USER, listOf(part), sensitiveContent)
                            }

                            is UIMessagePart.Text -> {
                                if (codexAccount != null && contentBuffer.isNotEmpty() &&
                                    contentBuffer.last().metadata?.get("codex_item") != part.metadata?.get("codex_item")
                                ) {
                                    addContentItem(MessageRole.ASSISTANT, contentBuffer, sensitiveContent)
                                    contentBuffer.clear()
                                }
                                contentBuffer.add(part)
                            }

                            is UIMessagePart.ServerTool -> {
                                if (contentBuffer.isNotEmpty()) {
                                    addContentItem(MessageRole.ASSISTANT, contentBuffer, sensitiveContent)
                                    contentBuffer.clear()
                                }
                                if (codexAccount == null || part.metadata?.get("codex_account")?.jsonPrimitive?.contentOrNull == codexAccount) {
                                    addServerToolItem(part)
                                } else if (part.output != null) {
                                    addContentItem(MessageRole.ASSISTANT, listOf(UIMessagePart.Text(part.output.toString())), sensitiveContent)
                                } else if (message.parts.none { it is UIMessagePart.Text && it.text.isNotBlank() }) {
                                    error("Codex tool result unavailable for the selected account")
                                }
                            }

                            else -> {}
                        }
                    }
                }

                is PartGroup.Tools -> {
                    // 先输出累积的内容
                    if (contentBuffer.isNotEmpty()) {
                        addContentItem(MessageRole.ASSISTANT, contentBuffer, sensitiveContent)
                        contentBuffer.clear()
                    }

                    // 同一批并发工具调用需先输出全部 function_call，再输出对应结果。
                    group.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("type", "function_call")
                            put("call_id", tool.toolCallId)
                            put("name", tool.toolName)
                            // 使用 inputAsJson() 归一化，避免流式中断导致的残缺 JSON 被发送
                            put("arguments", tool.inputAsJson().toString())
                        })
                    }
                    group.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("type", "function_call_output")
                            put("call_id", tool.toolCallId)
                            val hasImage = tool.output.any { it is UIMessagePart.Image }
                            if (hasImage) {
                                putJsonArray("output") {
                                    tool.output.forEach { part ->
                                        when (part) {
                                            is UIMessagePart.Image -> add(buildJsonObject {
                                                part.encodeBase64().onSuccess { encoded ->
                                                    put("type", "input_image")
                                                    put("image_url", encoded.base64)
                                                }.onFailure {
                                                    if (codexAccount != null) {
                                                        throw CodexExplicitFailureException(
                                                            kind = CodexExplicitFailureKind.LOCAL_IMAGE_UNAVAILABLE,
                                                            message = "Unable to encode Codex image",
                                                            errorCode = "codex_image_unavailable",
                                                            cause = null,
                                                        )
                                                    }
                                        if (sensitiveContent || part.url.startsWith("data:")) {
                                                        logger.warn("encode tool result image failed (${it.javaClass.simpleName})")
                                                    } else {
                                                        logger.warn("encode tool result image failed: ${tool.toolCallId}", it)
                                                    }
                                                    put("type", "input_text")
                                                    put("text", "Error: Failed to encode image to base64")
                                                }
                                            })
                                            is UIMessagePart.Text -> add(buildJsonObject {
                                                put("type", "input_text")
                                                put("text", part.text)
                                            })
                                            else -> {}
                                        }
                                    }
                                }
                            } else {
                                put(
                                    "output",
                                    tool.output.filterIsInstance<UIMessagePart.Text>()
                                        .joinToString("\n") { it.text }
                                )
                            }
                        })
                    }
                }
            }
        }

        // 输出剩余内容
        if (contentBuffer.isNotEmpty()) {
            addContentItem(MessageRole.ASSISTANT, contentBuffer, sensitiveContent)
        }
    }

    private fun JsonArrayBuilder.addServerToolItem(tool: UIMessagePart.ServerTool) {
        val metadata = tool.metadataAs<ServerToolMetadata>()
        val protocol = metadata?.protocol
        if (protocol != null && protocol != ServerToolProtocol.OPENAI_RESPONSES) return

        val rawCall = metadata?.call.takeIf { protocol == ServerToolProtocol.OPENAI_RESPONSES }
        if (rawCall != null) {
            add(rawCall)
            return
        }

        add(buildJsonObject {
            put("type", "${tool.toolName.removeSuffix("_call")}_call")
            put("id", tool.toolCallId)
            put("status", tool.status.toOpenAIStatus())
            tool.input?.let { input ->
                if (tool.toolName.removeSuffix("_call") == "web_search") put("action", input)
                else if (input is JsonObject) input.forEach { (key, value) -> put(key, value) }
                else put("input", input)
            }
            tool.output?.let { put("output", it) }
        })
    }

    private fun JsonArrayBuilder.addUserItems(message: UIMessage, sensitiveContent: Boolean) {
        val contentParts = message.parts.filter {
            it is UIMessagePart.Text || it is UIMessagePart.Image || codexAccount != null && it is UIMessagePart.Audio
        }
        if (contentParts.isNotEmpty()) {
            addContentItem(message.role, contentParts, sensitiveContent)
        }
    }

    private fun JsonArrayBuilder.addContentItem(
        role: MessageRole,
        parts: List<UIMessagePart>,
        sensitiveContent: Boolean,
    ) {
        if (parts.isEmpty()) return

        add(buildJsonObject {
            put("role", JsonPrimitive(role.name.lowercase()))

            if (codexAccount != null && role == MessageRole.ASSISTANT) {
                val phase = (parts.first().metadata?.get("phase") as? JsonPrimitive)?.contentOrNull
                if (phase == "commentary" || phase == "final_answer") {
                    put("type", "message")
                    put("phase", phase)
                }
            }
            if (parts.isOnlyTextPart() && parts.none { it is UIMessagePart.Audio }) {
                put("content", (parts.first() as UIMessagePart.Text).text)
            } else {
                putJsonArray("content") {
                    parts.forEach { part ->
                        when (part) {
                            is UIMessagePart.Text -> {
                                add(buildJsonObject {
                                    put("type", if (role == MessageRole.USER) "input_text" else "output_text")
                                    put("text", part.text)
                                })
                            }

                            is UIMessagePart.Image -> {
                                add(buildJsonObject {
                                    val preserve = codexAccount != null && part.originalDetail
                                    part.encodeBase64(preserve = preserve).onSuccess { encodedImage ->
                                        put("type", "input_image")
                                        put("image_url", encodedImage.base64)
                                        if (preserve) put("detail", "original")
                                    }.onFailure {
                                        if (codexAccount != null) {
                                            throw CodexExplicitFailureException(
                                                kind = CodexExplicitFailureKind.LOCAL_IMAGE_UNAVAILABLE,
                                                message = "Unable to encode Codex image",
                                                errorCode = "codex_image_unavailable",
                                                cause = null,
                                            )
                                        }
                                        if (sensitiveContent || part.url.startsWith("data:")) {
                                            logger.warn("encode image failed (${it.javaClass.simpleName})")
                                        } else {
                                            logger.warn("encode image failed: ${part.url}", it)
                                        }
                                        put("type", "input_text")
                                        put("text", "Error: Failed to encode image to base64")
                                    }
                                })
                            }

                            is UIMessagePart.Audio -> add(buildJsonObject {
                                put("type", "input_audio")
                                put("audio_url", part.codexDataUrl())
                            })

                            else -> {}
                        }
                    }
                }
            }
        })
    }

    // A gateway may send the result before the call or reuse an id. The normal backwards lookup
    // alone cannot prove that recovering a null reasoning array will not dispatch a local tool.
    private fun validateRecoveredItems(outputs: JsonArray, status: String?, refused: Boolean, hasText: Boolean) {
        val completed = JsonPrimitive("completed")
        val hasCalls = outputs.any {
            val type = it.jsonObject["type"]?.jsonPrimitive?.content
            type == "function_call" || type == "function_call_output"
        }
        if (hasCalls) {
            check(status == "completed" && hasText && !refused) { "Responses output has an ambiguous tool result" }
        }
        val calls = mutableSetOf<String>()
        val results = mutableSetOf<String>()
        outputs.forEachIndexed { index, element ->
            val item = element.jsonObject
            val type = item["type"]?.jsonPrimitive?.content
            val itemStatus = item["status"]
            if (hasCalls || type == "message") {
                check(itemStatus == null || itemStatus == completed ||
                    (!hasCalls && itemStatus == JsonPrimitive("incomplete") &&
                        (status == "incomplete" || status?.startsWith("incomplete:") == true))) {
                    "Invalid Responses output[$index].status"
                }
            }
            check(!hasCalls || item["incomplete_details"].let { it == null || it is JsonNull }) {
                "Incomplete Responses output[$index]"
            }
            check(item["error"].let { it == null || it is JsonNull }) { "Responses output[$index] reported an error" }
            if (type != "function_call" && type != "function_call_output") return@forEachIndexed
            val id = (item["call_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            check(!id.isNullOrBlank()) { "Invalid Responses output[$index].call_id" }
            if (type == "function_call") {
                check(calls.add(id)) { "Duplicate Responses output[$index].call_id" }
                val name = item["name"] as? JsonPrimitive
                check(name != null && name.isString && name.content.isNotBlank()) { "Invalid Responses output[$index].name" }
                val args = item["arguments"] as? JsonPrimitive
                val valid = args != null && args.isString && try {
                    json.parseToJsonElement(args.content) is JsonObject
                } catch (_: IllegalArgumentException) {
                    false
                }
                check(valid) { "Invalid Responses output[$index].arguments" }
            } else {
                check(id in calls && results.add(id) && "output" in item) {
                    "Unmatched Responses output[$index].function_call_output"
                }
            }
        }
        check(calls == results) { "Responses output has an unresolved function call" }
    }

    internal fun parseResponseOutput(jsonObject: JsonObject): TextGenerationResult {
        check(jsonObject["output"] !is JsonNull) { "Responses output must be an array, received null" }
        val outputs = jsonObject["output"]?.jsonArray ?: error("output not found")
        val parts = arrayListOf<UIMessagePart>()
        var refused = false

        var recoveredPath: String? = null
        var hasText = false
        var invalidText = false
        var failedImageCount = 0
        outputs.forEachIndexed { index, outputItem ->
            val output = outputItem.jsonObject
            val type = output["type"]?.jsonPrimitive?.content ?: error("output type not found")
            when (type) {
                "reasoning" -> {
                    fun reasoningArray(field: String): JsonArray? {
                        val value = output[field]
                        if (value !is JsonNull) return value?.jsonArray
                        if (recoveredPath == null) recoveredPath = "output[$index].$field"
                        return null
                    }
                    val reasoningMetadata = OpenAIReasoningMetadata(
                        reasoningId = output["id"]?.jsonPrimitive?.contentOrNull,
                        encryptedContent = output["encrypted_content"]?.jsonPrimitive?.contentOrNull,
                    ).toMetadata()
                    val reasoningPartStart = parts.size
                    reasoningArray("summary").orEmpty().map { it.jsonObject }.forEach { part ->
                        val partType = part["type"]?.jsonPrimitive?.content ?: error("part type not found")
                        when (partType) {
                            "summary_text" -> {
                                val value = part["text"]?.jsonPrimitive ?: error("text not found")
                                if (!value.isString) invalidText = true
                                parts.add(
                                    UIMessagePart.Reasoning(
                                        reasoning = value.content,
                                        createdAt = Clock.System.now(),
                                        finishedAt = Clock.System.now(),
                                        metadata = reasoningMetadata,
                                        reasoningType = ReasoningType.SUMMARY_TEXT,
                                    )
                                )
                            }
                        }
                    }
                    reasoningArray("content").orEmpty().map { it.jsonObject }.forEach { part ->
                        if (part["type"]?.jsonPrimitive?.contentOrNull == "reasoning_text") {
                            val value = part["text"]?.jsonPrimitive ?: error("text not found")
                            if (!value.isString) invalidText = true
                            parts.add(
                                UIMessagePart.Reasoning(
                                    reasoning = value.content,
                                    createdAt = Clock.System.now(),
                                    finishedAt = Clock.System.now(),
                                    metadata = reasoningMetadata,
                                    reasoningType = ReasoningType.REASONING_TEXT,
                                )
                            )
                        }
                    }
                    if (parts.size == reasoningPartStart) {
                        parts.add(
                            UIMessagePart.Reasoning(
                                reasoning = "",
                                createdAt = Clock.System.now(),
                                finishedAt = Clock.System.now(),
                                metadata = reasoningMetadata,
                                reasoningType = ReasoningType.REASONING_TEXT,
                            )
                        )
                    }
                }

                "function_call" -> {
                    val callId = output["call_id"]?.jsonPrimitive?.content ?: error("call_id not found")
                    val name = output["name"]?.jsonPrimitive?.content ?: error("name not found")
                    val arguments =
                        output["arguments"]?.jsonPrimitive?.content ?: error("arguments not found")
                    parts.add(
                        UIMessagePart.Tool(
                            toolCallId = callId,
                            toolName = name,
                            input = arguments,
                            output = emptyList()
                        )
                    )
                }

                // 部分兼容网关会在服务端执行函数工具，并把结果作为 function_call_output 一起返回
                "function_call_output" -> {
                    val callId = output["call_id"]?.jsonPrimitive?.content ?: error("call_id not found")
                    val index = parts.indexOfLast { it is UIMessagePart.Tool && it.toolCallId == callId }
                    if (index >= 0) {
                        val tool = parts[index] as UIMessagePart.Tool
                        parts[index] = tool.copy(output = listOf(UIMessagePart.Text(output.functionCallOutputText())))
                    }
                }

                "image_generation_call" -> {
                    val callStatus = output["status"]?.jsonPrimitive?.contentOrNull
                    if (callStatus in FAILED_IMAGE_STATUSES) {
                        failedImageCount++
                    } else {
                        val image = output.responseImageOrNull()
                        if (image != null) {
                            parts.add(UIMessagePart.Image("data:${image.first};base64,${image.second}"))
                        } else {
                            failedImageCount++
                        }
                    }
                }

                "message" -> {
                    check(output["content"] !is JsonNull) { "Responses output[$index].content must be an array, received null" }
                    val content = output["content"]?.jsonArray ?: error("content not found")
                    content.map { it.jsonObject }.forEach { part ->
                        val partType = part["type"]?.jsonPrimitive?.content ?: error("part type not found")
                        when (partType) {
                            "output_text" -> {
                                val value = part["text"]?.jsonPrimitive ?: error("text not found")
                                if (!value.isString) invalidText = true
                                if (value.isString && value.content.isNotBlank()) hasText = true
                                parts.add(UIMessagePart.Text(text = value.content))
                            }

                            "refusal" -> {
                                refused = true
                                part["refusal"]?.jsonPrimitive?.contentOrNull?.let {
                                    parts.add(UIMessagePart.Text(text = it))
                                }
                            }

                            else -> error("Unknown Responses message part at output[$index].content")
                        }
                    }
                }

                else -> if (isOpenAIServerToolCall(type)) {
                    parts.add(output.toOpenAIServerTool())
                }
            }
        }

        if (failedImageCount > 0) {
            val hasValidOutput = parts.any { part ->
                when (part) {
                    is UIMessagePart.Image -> true
                    is UIMessagePart.Text -> part.text.isNotBlank()
                    is UIMessagePart.Tool, is UIMessagePart.ServerTool -> true
                    else -> false
                }
            }
            if (!hasValidOutput) {
                throw HttpException(
                    message = "Image generation failed",
                    cause = CodexExplicitFailureException(
                        kind = CodexExplicitFailureKind.IMAGE_GENERATION_FAILED,
                        message = "Image generation failed",
                        errorCode = "image_generation_failed",
                    ),
                )
            }
        }

        val usage = parseResponsesUsage(jsonObject["usage"] as? JsonObject).accumulateUsage()
        val status = jsonObject["status"]?.jsonPrimitive?.contentOrNull
        val finishReason = when {
            status == "incomplete" -> {
                val reason = (jsonObject["incomplete_details"] as? JsonObject)
                    ?.get("reason")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                reason?.let { "$status:$it" } ?: status
            }
            status?.startsWith("incomplete:") == true -> status
            refused -> "refusal"
            else -> status
        }
        recoveredPath?.let { path ->
            val incomplete = status == "incomplete" || status?.startsWith("incomplete:") == true
            check(jsonObject["error"].let { it == null || it is JsonNull } &&
                ("status" !in jsonObject || status == "completed" || incomplete) &&
                (incomplete || jsonObject["incomplete_details"].let { it == null || it is JsonNull })) {
                "Responses $path is null and the response did not complete successfully"
            }
            check(!invalidText && (hasText || classifyProviderFinishReason(finishReason) == MessageStopReason.CONTENT_FILTER)) {
                "Responses $path is null and the response has no usable output"
            }
            validateRecoveredItems(outputs, status, refused, hasText)
            check(parts.none { it is UIMessagePart.Tool && !it.isExecuted }) {
                "Responses $path is null with a pending tool call"
            }
        }
        return TextGenerationResult(
            id = jsonObject["id"]?.jsonPrimitive?.contentOrNull ?: "",
            model = jsonObject["model"]?.jsonPrimitive?.contentOrNull ?: "",
            message = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = parts,
            ),
            finishReason = finishReason,
            usage = usage.snapshot,
            hasCompleteUsage = usage.hasCompleteUsage,
            conversationTitle = extractJsonTitleString(jsonObject["title"]),
        )
    }
}

// function_call_output.output 可以是字符串，也可以是 input_text 等内容数组
internal fun JsonObject.functionCallOutputText(): String = when (val output = get("output")) {
    null, is JsonNull -> ""
    is JsonPrimitive -> output.content
    is JsonArray -> output.mapNotNull { item ->
        (item as? JsonObject)?.takeIf { it["type"]?.jsonPrimitive?.contentOrNull == "input_text" }
            ?.get("text")?.jsonPrimitive?.contentOrNull
    }.takeIf { it.isNotEmpty() }?.joinToString("\n") ?: output.toString()
    else -> output.toString()
}

internal fun isOpenAIServerToolCall(type: String): Boolean =
    type.endsWith("_call") && type !in setOf(
        "function_call",
        "custom_tool_call",
        "computer_call",
        "local_shell_call",
        "shell_call",
        "image_generation_call",
    )

internal fun JsonObject.toOpenAIServerTool(): UIMessagePart.ServerTool {
    val type = get("type")?.jsonPrimitive?.contentOrNull ?: "server_tool_call"
    val protocolFields = setOf("type", "id", "status", "result", "output")
    val input = get("action") ?: JsonObject(filterKeys { it !in protocolFields })
        .takeUnless { it.isEmpty() }
    return UIMessagePart.ServerTool(
        toolCallId = get("id")?.jsonPrimitive?.contentOrNull ?: "",
        toolName = type.removeSuffix("_call"),
        input = input,
        output = get("output") ?: get("result"),
        status = get("status")?.jsonPrimitive?.contentOrNull.toServerToolStatus(),
        metadata = ServerToolMetadata(
            protocol = ServerToolProtocol.OPENAI_RESPONSES,
            call = this,
        ).toMetadata(),
    )
}

internal fun String?.toServerToolStatus(): ServerToolStatus = when (this) {
    "completed" -> ServerToolStatus.COMPLETED
    "failed", "incomplete", "cancelled" -> ServerToolStatus.FAILED
    else -> ServerToolStatus.IN_PROGRESS
}

private fun ServerToolStatus.toOpenAIStatus(): String = when (this) {
    ServerToolStatus.IN_PROGRESS -> "in_progress"
    ServerToolStatus.COMPLETED -> "completed"
    ServerToolStatus.FAILED -> "failed"
}

private fun isModelAllowTemperature(model: Model): Boolean {
    return !ModelRegistry.OPENAI_O_MODELS.match(model.modelId) && !ModelRegistry.GPT_5.match(model.modelId)
}

private fun List<UIMessagePart>.isOnlyTextPart(): Boolean {
    val gonnaSend = filter { it is UIMessagePart.Text || it is UIMessagePart.Image }.size
    val texts = filter { it is UIMessagePart.Text }.size
    return gonnaSend == texts && texts == 1
}

internal data class ResponseProviderCapabilities(
    val supportsReasoningSummary: Boolean = true,
    val supportEncryptedContent: Boolean = true,
    val supportsPromptCacheKey: Boolean = true,
)

private fun isVolcengineArkHost(host: String): Boolean {
    val normalized = host.lowercase()
    return normalized == "ark.cn-beijing.volces.com" ||
        (normalized.startsWith("ark.") &&
            (normalized.endsWith(".volces.com") || normalized.endsWith(".bytepluses.com")))
}

internal fun resolveResponseProviderCapabilities(host: String): ResponseProviderCapabilities {
    return if (isVolcengineArkHost(host)) {
        ResponseProviderCapabilities(
            supportsReasoningSummary = false,
            supportEncryptedContent = false,
            supportsPromptCacheKey = false,
        )
    } else {
        ResponseProviderCapabilities()
    }
}

private fun responsesReasoningSource(providerSetting: ProviderSetting.OpenAI): String {
    val origin = providerSetting.baseUrl.trim().toHttpUrlOrNull()?.let {
        "${it.scheme}://${it.host}:${it.port}"
    } ?: providerSetting.baseUrl.trim()
    return UUID.nameUUIDFromBytes(
        "responses-source:${providerSetting.id}:$origin".encodeToByteArray()
    ).toString()
}

private fun JsonObject?.withResponsesProvenance(source: String, modelId: String): JsonObject =
    JsonObject(
        orEmpty() + mapOf(
            RESPONSES_REASONING_SOURCE_KEY to JsonPrimitive(source),
            RESPONSES_REASONING_MODEL_KEY to JsonPrimitive(modelId),
        ),
    )

private fun UIMessage.withResponsesReasoningProvenance(source: String, modelId: String): UIMessage {
    if (parts.none { it is UIMessagePart.Reasoning }) return this
    return copy(
        parts = parts.map { part ->
            if (part is UIMessagePart.Reasoning) {
                part.copy(metadata = part.metadata.withResponsesProvenance(source, modelId))
            } else {
                part
            }
        },
    )
}

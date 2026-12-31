package me.rerere.ai.provider.providers.claude

import me.rerere.ai.util.httpFailure
import me.rerere.ai.util.releaseOnFirstChunk
import me.rerere.ai.util.streamingJsonObjectBody
import me.rerere.ai.provider.GenerationTrace
import me.rerere.ai.provider.TextRequestCapture.Companion.captureTextRequest
import me.rerere.ai.util.tagSensitiveIf
import okhttp3.RequestBody
import org.slf4j.LoggerFactory
import java.io.File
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
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.ccdisguise.ClaudeCodeDisguise
import me.rerere.ai.ccdisguise.ClaudeCodeDisguiseConfig
import me.rerere.ai.ccdisguise.ClaudeCodeIdentity
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.UsageUpdate
import me.rerere.ai.provider.accumulateUsage
import me.rerere.ai.core.sum
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.ClaudePromptCacheTtl
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderQuota
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.runQuotaQuery
import me.rerere.ai.provider.supportsQuota
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.LEADING_USER_PLACEHOLDER
import me.rerere.ai.provider.providers.deepseek.DEEPSEEK_ANTHROPIC_MESSAGES_PATHS
import me.rerere.ai.provider.providers.deepseek.applyDeepSeekNativeTitleIfEligible
import me.rerere.ai.provider.providers.deepseek.executeWithDeepSeekTitleFallback
import me.rerere.ai.provider.providers.deepseek.extractJsonTitleString
import me.rerere.ai.provider.providers.deepseek.streamWithDeepSeekTitleFallback
import me.rerere.ai.provider.providers.deepseek.stripAutoInjectedDeepSeekTitle
import me.rerere.ai.provider.providers.splitSystemPrompt
import me.rerere.ai.provider.providers.PartGroup
import me.rerere.ai.provider.providers.groupPartsByToolBoundary
import me.rerere.ai.provider.rotationStrategyOrDefault
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.ClaudeReasoningMetadata
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.handleTextGenerationResult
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
import me.rerere.ai.util.json
import me.rerere.ai.util.mergeCustomBody
import me.rerere.ai.util.parseErrorDetail
import me.rerere.ai.util.parseRetryAfterMillis
import me.rerere.ai.util.stringSafe
import me.rerere.ai.util.mergeCustomHeaders
import me.rerere.common.http.await
import me.rerere.common.http.jsonPrimitiveOrNull
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import kotlin.time.Clock

private val logger = LoggerFactory.getLogger("ClaudeProvider")
private const val ANTHROPIC_VERSION = "2023-06-01"
private const val CLAUDE_PAUSE_TURN = "pause_turn"
private const val MAX_PAUSE_TURN_CONTINUATIONS = 5

internal suspend fun generateClaudeWithPauseTurn(
    messages: List<UIMessage>,
    model: Model,
    maxContinuations: Int = MAX_PAUSE_TURN_CONTINUATIONS,
    request: suspend (List<UIMessage>) -> TextGenerationResult,
): TextGenerationResult {
    require(maxContinuations >= 0) { "maxContinuations must be non-negative" }

    var requestMessages = messages
    var combinedMessage = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
    var combinedUsage: TokenUsage? = null
    var combinedHasCompleteUsage = true
    var nextServerToolBlockIndex = 0

    repeat(maxContinuations + 1) { continuationCount ->
        val rawResult = request(requestMessages)
        val result = rawResult.copy(
            message = rawResult.message.rebaseClaudeServerToolIndexes(nextServerToolBlockIndex),
        )
        result.message.maxClaudeServerToolIndex()?.let { maxIndex ->
            nextServerToolBlockIndex = maxOf(nextServerToolBlockIndex, maxIndex + 1)
        }
        combinedMessage = listOf(combinedMessage)
            .handleTextGenerationResult(result, model)
            .last()
        combinedUsage = combinedUsage.sum(result.usage)
        combinedHasCompleteUsage = combinedHasCompleteUsage && result.hasCompleteUsage == true

        if (result.finishReason != CLAUDE_PAUSE_TURN || continuationCount == maxContinuations) {
            return result.copy(
                message = combinedMessage.copy(usage = combinedUsage),
                usage = combinedUsage,
                hasCompleteUsage = combinedHasCompleteUsage,
                conversationTitle = if (result.finishReason == CLAUDE_PAUSE_TURN) null else result.conversationTitle,
            )
        }

        // pause_turn 要求原样回放当前 assistant 响应，不能额外插入 "Continue" user 消息。
        requestMessages = requestMessages.handleTextGenerationResult(result, model)
    }

    error("unreachable")
}

internal fun streamClaudeWithPauseTurn(
    messages: List<UIMessage>,
    model: Model,
    maxContinuations: Int = MAX_PAUSE_TURN_CONTINUATIONS,
    request: (List<UIMessage>) -> Flow<StreamChunk>,
): Flow<StreamChunk> = flow {
    require(maxContinuations >= 0) { "maxContinuations must be non-negative" }

    var requestMessages = messages
    var completedUsage: TokenUsage? = null
    var completedHasCompleteUsage = true
    var nextServerToolBlockIndex = 0

    repeat(maxContinuations + 1) { continuationCount ->
        val handler = StreamChunkHandler(model)
        var responseMessages = requestMessages
        var finish: StreamChunk.Finish? = null
        val responseIndexOffset = nextServerToolBlockIndex

        suspend fun emitUsageSnapshot() {
            val usage = completedUsage.sum(handler.usage)
            emit(StreamChunk.Usage(UsageUpdate(
                promptTokens = usage?.promptTokens,
                completionTokens = usage?.completionTokens,
                cachedTokens = usage?.reportedCacheRead,
                cacheWriteTokens = usage?.reportedCacheWrite,
                // Every Claude pass has a derived total; do not label p+c as upstream total.
                partial = !completedHasCompleteUsage || !handler.hasCompleteUsage,
            )))
        }

        request(requestMessages).collect { rawChunk ->
            val chunk = rawChunk.rebaseClaudeServerToolIndexes(responseIndexOffset)
            chunk.maxClaudeServerToolIndex()?.let { maxIndex ->
                nextServerToolBlockIndex = maxOf(nextServerToolBlockIndex, maxIndex + 1)
            }
            responseMessages = handler.handle(responseMessages, chunk)
            when (chunk) {
                is StreamChunk.Usage -> emitUsageSnapshot()

                is StreamChunk.Finish -> {
                    // Also publish a missing-usage pass: the previous pass cannot masquerade as complete.
                    emitUsageSnapshot()
                    finish = chunk
                    if (chunk.finishReason != CLAUDE_PAUSE_TURN ||
                        continuationCount == maxContinuations
                    ) {
                        emit(
                            if (chunk.finishReason == CLAUDE_PAUSE_TURN) {
                                chunk.copy(conversationTitle = null)
                            } else {
                                chunk
                            }
                        )
                    }
                }

                else -> emit(chunk)
            }
        }

        if (finish == null) emitUsageSnapshot()
        if (finish?.finishReason != CLAUDE_PAUSE_TURN || continuationCount == maxContinuations) {
            return@flow
        }

        completedUsage = completedUsage.sum(handler.usage)
        completedHasCompleteUsage = completedHasCompleteUsage && handler.hasCompleteUsage
        requestMessages = responseMessages
    }
}

/**
 * Claude content block index 只在单次响应内有效。pause_turn 会把多次响应合并为一个逻辑
 * assistant turn，因此在合并前将后续响应的 server tool index 偏移到同一序号空间。
 */
private fun UIMessage.rebaseClaudeServerToolIndexes(offset: Int): UIMessage = copy(
    parts = parts.map { part ->
        if (part !is UIMessagePart.ServerTool) return@map part
        part.copy(metadata = part.metadata.rebaseClaudeServerToolIndexes(offset))
    },
)

private fun StreamChunk.rebaseClaudeServerToolIndexes(offset: Int): StreamChunk = when (this) {
    is StreamChunk.ServerToolStart -> copy(metadata = metadata.rebaseClaudeServerToolIndexes(offset))
    is StreamChunk.ServerToolEnd -> copy(metadata = metadata.rebaseClaudeServerToolIndexes(offset))
    else -> this
}

private fun JsonObject?.rebaseClaudeServerToolIndexes(offset: Int): JsonObject? {
    if (this == null) return null
    val metadata = runCatching {
        json.decodeFromJsonElement<ServerToolMetadata>(this)
    }.getOrNull()?.takeIf { it.protocol == ServerToolProtocol.ANTHROPIC_MESSAGES }
        ?: return this
    if (metadata.callIndex == null && metadata.resultIndex == null) return this
    return JsonObject(this + metadata.rebaseIndexes(offset).toMetadata())
}

private fun ServerToolMetadata.rebaseIndexes(offset: Int): ServerToolMetadata = copy(
    callIndex = callIndex?.plus(offset),
    resultIndex = resultIndex?.plus(offset),
)

private fun UIMessage.maxClaudeServerToolIndex(): Int? = parts
    .filterIsInstance<UIMessagePart.ServerTool>()
    .mapNotNull { part ->
        part.metadataAs<ServerToolMetadata>()
            ?.takeIf { it.protocol == ServerToolProtocol.ANTHROPIC_MESSAGES }
            ?.maxIndex()
    }
    .maxOrNull()

private fun StreamChunk.maxClaudeServerToolIndex(): Int? {
    val metadata = when (this) {
        is StreamChunk.ServerToolStart -> metadata
        is StreamChunk.ServerToolEnd -> metadata
        else -> null
    } ?: return null
    return runCatching {
        json.decodeFromJsonElement<ServerToolMetadata>(metadata)
    }.getOrNull()?.takeIf { it.protocol == ServerToolProtocol.ANTHROPIC_MESSAGES }?.maxIndex()
}

private fun ServerToolMetadata.maxIndex(): Int? = listOfNotNull(callIndex, resultIndex).maxOrNull()

class ClaudeProvider(
    private val client: OkHttpClient,
    identityDir: File? = null,
    private val configProvider: () -> ClaudeCodeDisguiseConfig = { ClaudeCodeDisguiseConfig() },
    private val credentialPool: CredentialPool = CredentialPool(),
    private val generationCalls: Call.Factory = client,
) : Provider<ProviderSetting.Claude> {
    val identity = ClaudeCodeIdentity(identityDir)
    private val staleThinking = ClaudeStaleThinking()

    override suspend fun listModels(providerSetting: ProviderSetting.Claude): List<Model> =
        withContext(Dispatchers.IO) {
            credentialPool.executeWithFailover(
                providerId = providerSetting.id.toString(),
                modelId = null,
                candidates = providerSetting.apiKeyCandidates(),
                strategy = providerSetting.rotationStrategyOrDefault(),
            ) { cred ->
                val request = Request.Builder()
                    .url("${providerSetting.baseUrl}/models")
                    .headers(providerSetting.mergeCustomHeaders())
                    .addHeader("x-api-key", cred.value)
                    .addHeader("anthropic-version", ANTHROPIC_VERSION)
                    .apply {
                        if (cred.displayLabel.isNotBlank()) {
                            tag(CredentialLogTag::class.java, CredentialLogTag(cred.displayLabel))
                        }
                    }
                    .get()
                    .build()

                client.newCall(request).await().use { response ->
                    if (!response.isSuccessful) {
                        throw HttpException(
                            "Failed to get models: ${response.code} ${response.body?.string()}",
                            statusCode = response.code,
                            retryAfterMillis = parseRetryAfterMillis(response.header("Retry-After")),
                        )
                    }

                    val bodyStr = response.body?.string() ?: ""
                    val bodyJson = json.parseToJsonElement(bodyStr).jsonObject
                    check(bodyJson["data"] !is JsonNull) { "Claude models data must be an array, received null" }
                    val data = bodyJson["data"]?.jsonArray ?: return@use emptyList()

                    data.mapNotNull { modelJson ->
                        val modelObj = modelJson.jsonObject
                        val id = modelObj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                        val displayName = modelObj["display_name"]?.jsonPrimitive?.contentOrNull ?: id

                        Model(
                            modelId = id,
                            displayName = displayName,
                        )
                    }
                }
            }
        }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams
    ): Flow<ImageGenerationItem> {
        error("Claude provider does not support image generation")
    }

    override suspend fun getBalance(providerSetting: ProviderSetting.Claude): String =
        client.runQuotaQuery(
            setting = providerSetting,
            baseUrl = providerSetting.baseUrl,
        )

    override suspend fun getQuota(providerSetting: ProviderSetting.Claude): ProviderQuota? =
        if (providerSetting.supportsQuota) {
            ProviderQuota.Balance(getBalance(providerSetting))
        } else {
            null
        }

    override suspend fun generateText(
        providerSetting: ProviderSetting.Claude,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): TextGenerationResult = withContext(Dispatchers.IO) {
        generateClaudeWithPauseTurn(messages, params.model) { requestMessages ->
            generateTextOnce(providerSetting, requestMessages, params)
        }
    }

    private suspend fun generateTextOnce(
        providerSetting: ProviderSetting.Claude,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        val (body, autoTitleInjected) = buildMessageRequestWithMetadata(providerSetting, messages, params)
        // 两种补救可能先后发生，后一次请求沿用前一次已经去掉的字段。
        var withTitle = autoTitleInjected
        return staleThinking.execute(providerSetting.thinkingService(), body) { current ->
            executeWithDeepSeekTitleFallback(
                autoTitleInjected = withTitle,
                primary = {
                    generateTextOnceWithBody(
                        providerSetting, params,
                        if (autoTitleInjected && !withTitle) stripAutoInjectedDeepSeekTitle(current) else current,
                    )
                },
                fallbackWithoutTitle = {
                    withTitle = false
                    generateTextOnceWithBody(providerSetting, params, stripAutoInjectedDeepSeekTitle(current))
                },
            )
        }
    }

    private suspend fun generateTextOnceWithBody(
        providerSetting: ProviderSetting.Claude,
        params: TextGenerationParams,
        bodyJsonObject: JsonObject,
    ): TextGenerationResult {
        val requestBody = json.streamingJsonObjectBody(bodyJsonObject)

        return credentialPool.executeWithFailover(
            providerId = providerSetting.id.toString(),
            modelId = params.model.modelId,
            candidates = providerSetting.apiKeyCandidates(),
            strategy = providerSetting.rotationStrategyOrDefault(),
        ) { cred ->
            val request = Request.Builder()
                .url("${providerSetting.baseUrl}/messages")
                .headers(providerSetting.mergeCustomHeaders(params.customHeaders))
                .post(requestBody)
                .addHeader("x-api-key", cred.value)
                .addHeader("anthropic-version", ANTHROPIC_VERSION)
                .apply {
                    if (cred.displayLabel.isNotBlank()) {
                        tag(CredentialLogTag::class.java, CredentialLogTag(cred.displayLabel))
                    }
                }
                .tagSensitiveIf(params.sensitiveContent)
                .tag(GenerationTrace::class.java, currentCoroutineContext()[GenerationTrace])
                .captureTextRequest(params.requestCapture, "Claude Messages")
                .configureReferHeaders(providerSetting.baseUrl)
                .applyClaudeCodeDisguise(params)
                .configureSessionHeaders(providerSetting.baseUrl, params.resolvedSessionId(providerSetting))
                .build()

            generationCalls.newCall(request).await().use { response ->
                if (!response.isSuccessful) {
                    throw HttpException(
                        "Failed to get response: ${response.code} ${response.body?.string()}",
                        statusCode = response.code,
                        retryAfterMillis = parseRetryAfterMillis(response.header("Retry-After")),
                    )
                }

                val bodyStr = response.body?.string() ?: ""
                val bodyJson = json.parseToJsonElement(bodyStr).jsonObject

                // 从 JsonObject 中提取必要的信息
                val id = bodyJson["id"]?.jsonPrimitive?.contentOrNull ?: ""
                val model = bodyJson["model"]?.jsonPrimitive?.contentOrNull ?: ""
                check(bodyJson["content"] !is JsonNull) { "Claude content must be an array, received null" }
                val content = bodyJson["content"]?.jsonArray ?: JsonArray(emptyList())
                val stopReason = bodyJson["stop_reason"]?.jsonPrimitive?.contentOrNull ?: "unknown"
                val usage = ClaudeUsageNormalizer().update(bodyJson).accumulateUsage()

                TextGenerationResult(
                    id = id,
                    model = model,
                    message = parseMessage(content),
                    finishReason = stopReason,
                    usage = usage.snapshot,
                    hasCompleteUsage = usage.hasCompleteUsage,
                    conversationTitle = extractJsonTitleString(bodyJson["title"]),
                )
            }
        }
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.Claude,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): Flow<StreamChunk> = streamClaudeWithPauseTurn(messages, params.model) { requestMessages ->
        streamTextOnce(providerSetting, requestMessages, params)
    }

    private fun streamTextOnce(
        providerSetting: ProviderSetting.Claude,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> {
        val (body, autoTitleInjected) = buildMessageRequestWithMetadata(
            providerSetting,
            messages,
            params,
            stream = true,
        )
        fun streamForBody(bodyJsonObject: JsonObject): Flow<StreamChunk> {
            val requestBody = json.streamingJsonObjectBody(bodyJsonObject)
            return credentialPool.streamWithFailover(
                providerId = providerSetting.id.toString(),
                modelId = params.model.modelId,
                candidates = providerSetting.apiKeyCandidates(),
                strategy = providerSetting.rotationStrategyOrDefault(),
            ) { cred ->
                streamSinglePass(providerSetting, params, requestBody, cred.value, cred.displayLabel)
            }.releaseOnFirstChunk(requestBody)
        }
        var withTitle = autoTitleInjected
        return staleThinking.stream(providerSetting.thinkingService(), body) { current ->
            streamWithDeepSeekTitleFallback(
                autoTitleInjected = withTitle,
                primary = {
                    streamForBody(if (autoTitleInjected && !withTitle) stripAutoInjectedDeepSeekTitle(current) else current)
                },
                fallbackWithoutTitle = {
                    withTitle = false
                    streamForBody(stripAutoInjectedDeepSeekTitle(current))
                },
            )
        }
    }

    private fun ProviderSetting.Claude.thinkingService() = "$id $baseUrl"

    private fun streamSinglePass(
        providerSetting: ProviderSetting.Claude,
        params: TextGenerationParams,
        requestBody: RequestBody,
        apiKey: String,
        credentialLabel: String,
    ): Flow<StreamChunk> = callbackFlow {
        val request = Request.Builder()
            .url("${providerSetting.baseUrl}/messages")
            .headers(providerSetting.mergeCustomHeaders(params.customHeaders))
            .post(requestBody)
            .addHeader("x-api-key", apiKey)
            .addHeader("anthropic-version", ANTHROPIC_VERSION)
            .apply {
                if (credentialLabel.isNotBlank()) {
                    tag(CredentialLogTag::class.java, CredentialLogTag(credentialLabel))
                }
            }
            .tagSensitiveIf(params.sensitiveContent)
            .tag(GenerationTrace::class.java, currentCoroutineContext()[GenerationTrace])
            .captureTextRequest(params.requestCapture, "Claude Messages")
            .configureReferHeaders(providerSetting.baseUrl)
            .applyClaudeCodeDisguise(params)
            .configureSessionHeaders(providerSetting.baseUrl, params.resolvedSessionId(providerSetting))
            .build()

        val decoder = ClaudeStreamDecoder()

        fun sendChunks(chunks: Iterable<StreamChunk>) {
            // trySendBlocking 阻塞等待通道可收, 不会在缓冲满时丢弃 delta (#1295)
            chunks.forEach { chunk ->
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
                    logger.debug("onEvent: type=$type, data=$data")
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
                    logger.error("onFailure: ${t?.javaClass?.name} / HTTP ${response?.code}")
                } else {
                    logger.error("onFailure: ${t?.javaClass?.name} ${t?.message} / $response", t)
                }

                val bodyRaw = response?.body?.stringSafe()
                try {
                    if (!bodyRaw.isNullOrBlank()) {
                        val bodyElement = Json.parseToJsonElement(bodyRaw)
                        if (!params.sensitiveContent) {
                            logger.info("Error response: $bodyElement")
                        }
                        exception = bodyElement.parseErrorDetail()
                    }
                } catch (e: Throwable) {
                    if (params.sensitiveContent) {
                        logger.warn("onFailure: failed to parse error response (${e.javaClass.simpleName})")
                    } else {
                        logger.warn("onFailure: failed to parse from $bodyRaw", e)
                    }
                } finally {
                    close(httpFailure(exception, response, bodyRaw))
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

        val eventSource = EventSources.createFactory(generationCalls)
            .newEventSource(request, listener)

        awaitClose {
            logger.debug("Closing eventSource")
            eventSource.cancel()
        }
        // trySendBlocking + 无界 buffer, 保证 SSE 回调线程不会被背压丢弃 delta (#1295)
    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)

    private fun buildMessageRequest(
        providerSetting: ProviderSetting.Claude,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        stream: Boolean = false
    ): JsonObject = buildMessageRequestWithMetadata(providerSetting, messages, params, stream).first

    private fun buildMessageRequestWithMetadata(
        providerSetting: ProviderSetting.Claude,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        stream: Boolean = false
    ): Pair<JsonObject, Boolean> {
        val merged = buildJsonObject {
            put("model", params.model.modelId)
            put(
                "messages",
                buildMessages(
                    messages,
                    providerSetting.promptCaching,
                    providerSetting.promptCacheTtl,
                    sensitiveContent = params.sensitiveContent,
                )
            )
            put("max_tokens", params.maxTokens ?: 64_000)

            // 顶层 cache_control: 让 Anthropic 自动管理缓存断点
            if (providerSetting.promptCaching) {
                put("cache_control", cacheControlEphemeral(providerSetting.promptCacheTtl))
            }

            if (params.temperature != null && !params.reasoningLevel.isEnabled) put(
                "temperature",
                params.temperature
            )
            if (params.topP != null) put("top_p", params.topP)
            // 扩展思考与 top_k 不兼容，和 temperature 一样开着思考就不发
            if (params.topK != null && !params.reasoningLevel.isEnabled) put("top_k", params.topK)

            put("stream", stream)

            // system prompt
            val systemTextParts = messages.splitSystemPrompt().system.flatMap { it.parts.filterIsInstance<UIMessagePart.Text>() }
            if (systemTextParts.isNotEmpty()) {
                put("system", buildJsonArray {
                    systemTextParts.forEachIndexed { index, part ->
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", part.text)
                            if (providerSetting.promptCaching && index == systemTextParts.lastIndex) {
                                put("cache_control", cacheControlEphemeral(providerSetting.promptCacheTtl))
                            }
                        })
                    }
                })
            }

            // 处理 thinking
            // Anthropic 新 API: adaptive 模式 + output_config.effort 控制强度
            // 旧的 type=enabled + budget_tokens 在 Opus 4.7+ 上已不支持
            if (params.model.abilities.contains(ModelAbility.REASONING)) {
                when (params.reasoningLevel) {
                    ReasoningLevel.OFF -> {
                        put("thinking", buildJsonObject { put("type", "disabled") })
                    }

                    ReasoningLevel.AUTO -> {
                        put("thinking", buildJsonObject {
                            put("type", "adaptive")
                            put("display", "summarized")
                        })
                    }

                    else -> {
                        put("thinking", buildJsonObject {
                            put("type", "adaptive")
                            put("display", "summarized")
                        })
                        put("output_config", buildJsonObject {
                            put("effort", params.reasoningLevel.effort)
                        })
                    }
                }
            }

            // 处理工具
            val useFunctionTools =
                params.model.abilities.contains(ModelAbility.TOOL) && params.tools.isNotEmpty()
            val toolDefinitions = buildList {
                if (useFunctionTools) {
                    params.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("name", tool.name)
                            put("description", tool.description)
                            put("input_schema", json.encodeToJsonElement(tool.parameters()))
                        })
                    }
                }
                params.model.tools.forEach { builtInTool ->
                    when (builtInTool) {
                        BuiltInTools.Search -> add(buildJsonObject {
                            put("type", "web_search_20250305")
                            put("name", "web_search")
                        })
                        BuiltInTools.UrlContext,
                        BuiltInTools.ImageGeneration,
                            -> Unit
                    }
                }
            }
            if (toolDefinitions.isNotEmpty()) {
                putJsonArray("tools") {
                    toolDefinitions.forEachIndexed { index, definition ->
                        if (providerSetting.promptCaching && index == toolDefinitions.lastIndex) {
                            add(JsonObject(
                                definition + mapOf(
                                    "cache_control" to cacheControlEphemeral(providerSetting.promptCacheTtl)
                                )
                            ))
                        } else {
                            add(definition)
                        }
                    }
                }
            }
        }.mergeCustomBody(params.customBody).let { body ->
            if (params.model.ccDisguise) {
                ClaudeCodeDisguise.applyBody(body, resolveDisguiseConfig())
            } else {
                body
            }
        }
        val (body, autoTitleInjected) = applyDeepSeekNativeTitleIfEligible(
            requestUrl = "${providerSetting.baseUrl}/messages",
            allowedPaths = DEEPSEEK_ANTHROPIC_MESSAGES_PATHS,
            body = merged,
            requestConversationTitle = params.requestConversationTitle,
        )
        // 工作区禁用工具的最终 wire 保护：在 mergeCustomBody 与 CC 伪装
        // applyBody 之后检查 tools / tool_choice 的名字，命中禁用名即
        // 抛出 WorkspaceToolPolicyConflictException，不修改 body。
        params.workspaceToolPolicy?.enforceClaudeMessagesBody(body)
        return body to autoTitleInjected
    }

    private fun resolveDisguiseConfig(): ClaudeCodeDisguiseConfig {
        val config = configProvider()
        return (if (config.autoUserId.isBlank()) {
            config.copy(autoUserId = identity.userId())
        } else {
            config
        }).sanitized()
    }

    private fun Request.Builder.applyClaudeCodeDisguise(params: TextGenerationParams): Request.Builder {
        if (!params.model.ccDisguise) return this
        val existingBeta = build().header("anthropic-beta")
        return ClaudeCodeDisguise.applyHeaders(this, existingBeta, resolveDisguiseConfig())
    }

    private fun cacheControlEphemeral(promptCacheTtl: ClaudePromptCacheTtl) = buildJsonObject {
        put("type", "ephemeral")
        promptCacheTtl.apiValue?.let { put("ttl", it) }
    }

    internal fun buildMessages(
        messages: List<UIMessage>,
        promptCaching: Boolean,
        promptCacheTtl: ClaudePromptCacheTtl,
        sensitiveContent: Boolean = false,
    ): JsonArray {
        val sendable = messages.splitSystemPrompt().conversation.filter { it.isValidToUpload() }.fitImages(ImageLimits.CLAUDE)
        val built = mutableListOf<JsonObject>()
        if (sendable.firstOrNull()?.role == MessageRole.ASSISTANT) {
            built.addUserMessage(UIMessage.user(LEADING_USER_PLACEHOLDER), sensitiveContent)
        }
        sendable
            .forEach { message ->
                if (message.role == MessageRole.ASSISTANT) {
                    built.addAssistantMessage(message, sensitiveContent)
                } else {
                    built.addUserMessage(message, sensitiveContent)
                }
            }
        val messagesArray = JsonArray(built)
        if (!promptCaching) return messagesArray
        return insertMessagesCacheControl(messagesArray, promptCacheTtl)
    }

    /**
     * 在倒数第二条非 tool_result 的 user message 的最后一个 content block 上插入 cache_control
     */
    private fun insertMessagesCacheControl(
        messages: JsonArray,
        promptCacheTtl: ClaudePromptCacheTtl
    ): JsonArray {
        // 找出所有非 tool_result 的 user message 的索引
        val realUserIndices = messages.mapIndexedNotNull { index, msg ->
            val obj = msg.jsonObject
            if (obj["role"]?.jsonPrimitive?.contentOrNull == "user") {
                val content = obj["content"]?.jsonArray
                val isToolResult = content?.any {
                    it.jsonObject["type"]?.jsonPrimitive?.contentOrNull == "tool_result"
                } == true
                if (!isToolResult) index else null
            } else null
        }

        // 取倒数第二条
        val targetIndex = if (realUserIndices.size >= 2) {
            realUserIndices[realUserIndices.size - 2]
        } else return messages

        // 在目标 message 的最后一个 content block 上添加 cache_control
        return JsonArray(messages.mapIndexed { index, msg ->
            if (index == targetIndex) {
                val obj = msg.jsonObject
                val content = obj["content"]?.jsonArray ?: return@mapIndexed msg
                val newContent = JsonArray(content.mapIndexed { contentIndex, block ->
                    if (contentIndex == content.lastIndex) {
                        JsonObject(
                            block.jsonObject + mapOf("cache_control" to cacheControlEphemeral(promptCacheTtl))
                        )
                    } else block
                })
                JsonObject(obj + mapOf("content" to newContent))
            } else msg
        })
    }

    private fun MutableList<JsonObject>.addAssistantMessage(message: UIMessage, sensitiveContent: Boolean) {
        val groups = groupPartsByToolBoundary(message.parts)
        val contentBuffer = mutableListOf<JsonObject>()

        for (group in groups) {
            when (group) {
                is PartGroup.Content -> {
                    group.parts.toContentBlocks(sensitiveContent).forEach { contentBuffer.add(it) }
                }

                is PartGroup.Tools -> {
                    // 添加 tool_use 到内容缓冲
                    group.tools.forEach { contentBuffer.add(it.toToolUseBlock()) }

                    // 输出 assistant 消息
                    add(buildJsonObject {
                        put("role", "assistant")
                        putJsonArray("content") { contentBuffer.forEach { add(it) } }
                    })
                    contentBuffer.clear()

                    // 紧跟 tool_result
                    add(buildJsonObject {
                        put("role", "user")
                        putJsonArray("content") {
                            group.tools.forEach { add(it.toToolResultBlock(sensitiveContent)) }
                        }
                    })
                }
            }
        }

        // 输出剩余内容
        if (contentBuffer.isNotEmpty()) {
            add(buildJsonObject {
                put("role", "assistant")
                putJsonArray("content") { contentBuffer.forEach { add(it) } }
            })
        }
    }

    private fun MutableList<JsonObject>.addUserMessage(message: UIMessage, sensitiveContent: Boolean) {
        val role = message.role.name.lowercase()
        val blocks = message.parts.flatMap { it.toContentBlocks(sensitiveContent) }
        if (blocks.isEmpty()) return
        val last = lastOrNull()
        if (role == "user" && last?.get("role")?.jsonPrimitive?.contentOrNull == "user") {
            val prevContent = last["content"]?.jsonArray.orEmpty()
            this[lastIndex] = JsonObject(
                last + mapOf("content" to JsonArray(prevContent + blocks))
            )
            return
        }
        add(buildJsonObject {
            put("role", role)
            putJsonArray("content") {
                blocks.forEach { add(it) }
            }
        })
    }

    private fun UIMessagePart.toContentBlocks(sensitiveContent: Boolean): List<JsonObject> = when (this) {
        is UIMessagePart.ServerTool -> serverToolContentBlocks()
        else -> listOfNotNull(toContentBlock(sensitiveContent))
    }

    /**
     * 解析后 server tool 的 call/result 会合并到同一个 part。回放连续 server tool 时
     * 按原始 content block index 还原顺序；旧消息没有 index 时回退为先 calls、后 results。
     */
    private fun List<UIMessagePart>.toContentBlocks(sensitiveContent: Boolean): List<JsonObject> = buildList {
        val serverTools = mutableListOf<UIMessagePart.ServerTool>()

        fun flushServerTools() {
            val calls = mutableListOf<Pair<JsonObject, Int?>>()
            val results = mutableListOf<Pair<JsonObject, Int?>>()
            serverTools.forEach { tool ->
                val blocks = tool.serverToolContentBlocks()
                val metadata = tool.metadataAs<ServerToolMetadata>()
                blocks.firstOrNull()?.let { calls.add(it to metadata?.callIndex) }
                blocks.getOrNull(1)?.let { results.add(it to metadata?.resultIndex) }
            }
            val blocks = calls + results
            val orderedBlocks = if (blocks.all { it.second != null }) {
                blocks.sortedBy { it.second }
            } else {
                blocks
            }
            orderedBlocks.forEach { add(it.first) }
            serverTools.clear()
        }

        for (part in this@toContentBlocks) {
            if (part is UIMessagePart.ServerTool) {
                serverTools.add(part)
            } else {
                flushServerTools()
                addAll(part.toContentBlocks(sensitiveContent))
            }
        }
        flushServerTools()
    }

    private fun UIMessagePart.ServerTool.serverToolContentBlocks(): List<JsonObject> {
        val metadata = metadataAs<ServerToolMetadata>()
        val protocol = metadata?.protocol
        if (protocol != null && protocol != ServerToolProtocol.ANTHROPIC_MESSAGES) return emptyList()

        return buildList {
            val rawCall = metadata?.call.takeIf { protocol == ServerToolProtocol.ANTHROPIC_MESSAGES }
            add(rawCall?.let {
                if (input == null) it else JsonObject(it + mapOf("input" to input))
            } ?: buildJsonObject {
                    put("type", "server_tool_use")
                    put("id", toolCallId)
                    put("name", toolName)
                    input?.let { put("input", it) }
                })
            val rawResult = metadata?.result.takeIf { protocol == ServerToolProtocol.ANTHROPIC_MESSAGES }
            if (isFinished && (output != null || rawResult != null)) {
                add(rawResult ?: buildJsonObject {
                    put("type", "${toolName}_tool_result")
                    put("tool_use_id", toolCallId)
                    output?.let { put("content", it) }
                })
            }
        }
    }

    private fun UIMessagePart.toContentBlock(sensitiveContent: Boolean): JsonObject? = when (this) {
        is UIMessagePart.Text -> buildJsonObject {
            put("type", "text")
            put("text", text)
        }

        is UIMessagePart.Image -> buildJsonObject {
            encodeBase64(withPrefix = false).onSuccess { encoded ->
                put("type", "image")
                put("source", buildJsonObject {
                    put("type", "base64")
                    put("media_type", encoded.mimeType)
                    put("data", encoded.base64)
                })
            }.onFailure {
                if (sensitiveContent || url.startsWith("data:")) {
                    logger.warn("encode image failed (${it.javaClass.simpleName})")
                } else {
                    logger.warn("encode image failed: $url", it)
                }
                put("type", "text")
                put("text", "")
            }
        }

        is UIMessagePart.Reasoning -> buildJsonObject {
            val claudeMetadata = metadataAs<ClaudeReasoningMetadata>()
            val redactedData = claudeMetadata?.redactedData
            if (redactedData != null) {
                put("type", "redacted_thinking")
                put("data", redactedData)
            } else {
                put("type", "thinking")
                put("thinking", reasoning)
                claudeMetadata?.signature?.let { put("signature", it) }
            }
        }

        else -> null
    }

    private fun UIMessagePart.Tool.toToolUseBlock() = buildJsonObject {
        put("type", "tool_use")
        put("id", toolCallId)
        put("name", toolName)
        put("input", inputAsJson())
    }

    private fun UIMessagePart.Tool.toToolResultBlock(sensitiveContent: Boolean) = buildJsonObject {
        put("type", "tool_result")
        put("tool_use_id", toolCallId)
        putJsonArray("content") {
            output.mapNotNull { it.toContentBlock(sensitiveContent) }.forEach { add(it) }
        }
    }

    internal fun parseMessage(content: JsonArray): UIMessage {
        val parts = mutableListOf<UIMessagePart>()
        val serverToolIndexes = mutableMapOf<String, Int>()

        content.forEachIndexed { blockIndex, contentBlock ->
            val block = contentBlock.jsonObject
            val type = block["type"]?.jsonPrimitive?.contentOrNull

            when (type) {
                "text", "text_delta" -> {
                    val text = block["text"]?.jsonPrimitive?.contentOrNull ?: ""
                    if (text.isNotEmpty()) {
                        parts.add(UIMessagePart.Text(text))
                    }
                }

                "thinking", "thinking_delta", "signature_delta" -> {
                    val thinking = block["thinking"]?.jsonPrimitive?.contentOrNull ?: ""
                    val signature = block["signature"]?.jsonPrimitive?.contentOrNull
                    if (thinking.isNotEmpty() || signature != null) {
                        val reasoning = UIMessagePart.Reasoning(
                            reasoning = thinking,
                            createdAt = Clock.System.now(),
                            finishedAt = null
                        )
                        if (signature != null) {
                            reasoning.metadata = ClaudeReasoningMetadata(signature = signature).toMetadata()
                        }
                        parts.add(reasoning)
                    }
                }

                "redacted_thinking" -> {
                    block["data"]?.jsonPrimitiveOrNull?.contentOrNull?.let { data ->
                        parts.add(
                            UIMessagePart.Reasoning(
                                reasoning = "",
                                createdAt = Clock.System.now(),
                                finishedAt = null,
                                metadata = ClaudeReasoningMetadata(redactedData = data).toMetadata(),
                            )
                        )
                    }
                }

                "tool_use" -> {
                    val id = block["id"]?.jsonPrimitive?.contentOrNull ?: ""
                    val name = block["name"]?.jsonPrimitive?.contentOrNull ?: ""
                    val input = block["input"]?.jsonObject ?: JsonObject(emptyMap())
                    parts.add(
                        UIMessagePart.Tool(
                            toolCallId = id,
                            toolName = name,
                            input = if (input.isEmpty()) "" else json.encodeToString(input),
                            output = emptyList()
                        )
                    )
                }

                else -> if (type.isClaudeServerToolUseType()) {
                    val id = block["id"]?.jsonPrimitive?.contentOrNull ?: ""
                    serverToolIndexes[id] = parts.size
                    parts.add(
                        UIMessagePart.ServerTool(
                            toolCallId = id,
                            toolName = block["name"]?.jsonPrimitive?.contentOrNull ?: "",
                            input = block["input"],
                            status = ServerToolStatus.IN_PROGRESS,
                            metadata = ServerToolMetadata(
                                protocol = ServerToolProtocol.ANTHROPIC_MESSAGES,
                                call = block,
                                callIndex = blockIndex,
                            ).toMetadata(),
                        )
                    )
                } else if (type == "input_json_delta") {
                    val input = block["partial_json"]?.jsonPrimitive?.contentOrNull
                    parts.add(
                        UIMessagePart.Tool(
                            toolCallId = "",
                            toolName = "",
                            input = input ?: "",
                            output = emptyList()
                        )
                    )
                } else if (type.isClaudeServerToolResultType()) {
                    val id = block["tool_use_id"]?.jsonPrimitive?.contentOrNull ?: ""
                    val output = block["content"]
                    val status = if (output.isClaudeServerToolError()) {
                        ServerToolStatus.FAILED
                    } else {
                        ServerToolStatus.COMPLETED
                    }
                    val index = serverToolIndexes[id]
                    if (index == null || parts.getOrNull(index) !is UIMessagePart.ServerTool) {
                        parts.add(UIMessagePart.ServerTool(
                            toolCallId = id,
                            toolName = type?.removeSuffix("_tool_result") ?: "",
                            output = output,
                            status = status,
                            metadata = ServerToolMetadata(
                                protocol = ServerToolProtocol.ANTHROPIC_MESSAGES,
                                result = block,
                                resultIndex = blockIndex,
                            ).toMetadata(),
                        ))
                    } else {
                        val tool = parts[index] as UIMessagePart.ServerTool
                        parts[index] = tool.copy(
                            output = output,
                            status = status,
                            metadata = ServerToolMetadata(
                                protocol = ServerToolProtocol.ANTHROPIC_MESSAGES,
                                call = tool.metadataAs<ServerToolMetadata>()?.call,
                                callIndex = tool.metadataAs<ServerToolMetadata>()?.callIndex,
                                result = block,
                                resultIndex = blockIndex,
                            ).toMetadata(),
                        )
                    }
                }
            }
        }

        return UIMessage(
            role = MessageRole.ASSISTANT,
            parts = parts
        )
    }
}

internal fun String?.isClaudeServerToolResultType(): Boolean =
    this != null && this != "tool_result" && endsWith("_tool_result")

internal fun String?.isClaudeServerToolUseType(): Boolean =
    this == "server_tool_use" || (this != null && this != "tool_use" && endsWith("_tool_use"))

internal fun JsonElement?.isClaudeServerToolError(): Boolean {
    val content = this as? JsonObject ?: return false
    return content["type"]?.jsonPrimitive?.contentOrNull?.endsWith("_error") == true
}

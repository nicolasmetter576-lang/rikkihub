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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.accumulateUsage
import me.rerere.ai.provider.GenerationTrace
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.rotationStrategyOrDefault
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.provider.providers.PartGroup
import me.rerere.ai.provider.providers.groupPartsByToolBoundary
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.OpenRouterReasoningMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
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
import me.rerere.ai.util.json
import me.rerere.ai.util.mergeCustomBody
import me.rerere.ai.util.parseErrorDetail
import me.rerere.ai.util.parseRetryAfterMillis
import me.rerere.ai.util.stringSafe
import me.rerere.ai.provider.providers.deepseek.DEEPSEEK_CHAT_COMPLETIONS_PATHS
import me.rerere.ai.provider.providers.deepseek.applyDeepSeekNativeTitleIfEligible
import me.rerere.ai.provider.providers.deepseek.executeWithDeepSeekTitleFallback
import me.rerere.ai.provider.providers.deepseek.extractJsonTitleString
import me.rerere.ai.provider.providers.deepseek.streamWithDeepSeekTitleFallback
import me.rerere.ai.provider.providers.deepseek.stripAutoInjectedDeepSeekTitle
import me.rerere.ai.util.mergeCustomHeaders
import me.rerere.ai.util.releaseOnFirstChunk
import me.rerere.ai.util.streamingJsonObjectBody
import me.rerere.ai.provider.TextRequestCapture.Companion.captureTextRequest
import me.rerere.ai.util.tagSensitiveIf
import okhttp3.RequestBody
import me.rerere.common.http.await
import me.rerere.common.http.jsonArrayOrNull
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.jsonPrimitiveOrNull
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import kotlin.time.Clock

private val logger = LoggerFactory.getLogger("ChatCompletionsAPI")

class ChatCompletionsAPI(
    private val client: Call.Factory,
    private val credentialPool: CredentialPool = CredentialPool(),
) : OpenAIImpl {
    override suspend fun generateText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult = withContext(Dispatchers.IO) {
        val builtRequest = buildChatRequest(
            messages = messages,
            params = params,
            providerSetting = providerSetting,
        )
        executeWithDeepSeekTitleFallback(
            autoTitleInjected = builtRequest.autoTitleInjected,
            primary = { generateTextWithBody(providerSetting, params, builtRequest) },
            fallbackWithoutTitle = {
                generateTextWithBody(providerSetting, params, builtRequest.copy(body = stripAutoInjectedDeepSeekTitle(builtRequest.body)))
            },
        )
    }

    private suspend fun generateTextWithBody(
        providerSetting: ProviderSetting.OpenAI,
        params: TextGenerationParams,
        builtRequest: BuiltChatRequest,
    ): TextGenerationResult {
        val requestBody = json.streamingJsonObjectBody(builtRequest.body)

        return credentialPool.executeWithFailover(
            providerId = providerSetting.id.toString(),
            modelId = params.model.modelId,
            candidates = providerSetting.apiKeyCandidates(),
            strategy = providerSetting.rotationStrategyOrDefault(),
        ) { cred ->
            val request = Request.Builder()
                .url("${providerSetting.baseUrl}${providerSetting.chatCompletionsPath}")
                .headers(providerSetting.mergeCustomHeaders(params.customHeaders))
                .post(requestBody)
                .addHeader("Authorization", "Bearer ${cred.value}")
                .apply {
                    if (cred.displayLabel.isNotBlank()) {
                        tag(CredentialLogTag::class.java, CredentialLogTag(cred.displayLabel))
                    }
                }
                .tagSensitiveIf(params.sensitiveContent)
                .tag(GenerationTrace::class.java, currentCoroutineContext()[GenerationTrace])
                .captureTextRequest(params.requestCapture, "Chat Completions")
                .configureReferHeaders(providerSetting.baseUrl)
                .configureSessionHeaders(providerSetting.baseUrl, params.resolvedSessionId(providerSetting))
                .build()

            client.newCall(request).await().use { response ->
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
                val choices = bodyJson["choices"] as? JsonArray
                    ?: error("Chat Completions choices must be an array")
                check(choices.isNotEmpty()) { "Chat Completions choices is empty" }
                val choice = choices.first() as? JsonObject ?: error("Chat Completions choices[0] must be an object")
                val message = choice["message"] as? JsonObject
                    ?: error("Chat Completions choices[0].message must be an object")
                val finishReason = choice["finish_reason"]
                    ?.jsonPrimitive
                    ?.content
                    ?: "unknown"
                val usage = parseChatCompletionsUsage(bodyJson["usage"] as? JsonObject).accumulateUsage()
                val conversationTitle = extractJsonTitleString(message["title"])

                TextGenerationResult(
                    id = id,
                    model = model,
                    message = parseMessage(message),
                    finishReason = finishReason,
                    usage = usage.snapshot,
                    hasCompleteUsage = usage.hasCompleteUsage,
                    conversationTitle = conversationTitle,
                    preserveIndexedIds = builtRequest.preserveIndexedIds,
                )
            }
        }
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> {
        val builtRequest = buildChatRequest(
            messages = messages,
            params = params,
            providerSetting = providerSetting,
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
                streamSingleRequest(providerSetting, params, builtRequest, requestBody, cred.value, cred.displayLabel)
            }.releaseOnFirstChunk(requestBody)
        }
        return streamWithDeepSeekTitleFallback(
            autoTitleInjected = builtRequest.autoTitleInjected,
            primary = { streamForBody(builtRequest.body) },
            fallbackWithoutTitle = { streamForBody(stripAutoInjectedDeepSeekTitle(builtRequest.body)) },
        )
    }

    private fun streamSingleRequest(
        providerSetting: ProviderSetting.OpenAI,
        params: TextGenerationParams,
        builtRequest: BuiltChatRequest,
        requestBody: RequestBody,
        apiKey: String,
        credentialLabel: String,
    ): Flow<StreamChunk> = callbackFlow {
        val request = Request.Builder()
            .url("${providerSetting.baseUrl}${providerSetting.chatCompletionsPath}")
            .headers(providerSetting.mergeCustomHeaders(params.customHeaders))
            .post(requestBody)
            .addHeader("Authorization", "Bearer $apiKey")
            .apply {
                if (credentialLabel.isNotBlank()) {
                    tag(CredentialLogTag::class.java, CredentialLogTag(credentialLabel))
                }
            }
            .tagSensitiveIf(params.sensitiveContent)
            .tag(GenerationTrace::class.java, currentCoroutineContext()[GenerationTrace])
            .captureTextRequest(params.requestCapture, "Chat Completions")
            .configureReferHeaders(providerSetting.baseUrl)
            .configureSessionHeaders(providerSetting.baseUrl, params.resolvedSessionId(providerSetting))
            .build()

        // 把本轮最终 wire 上实际暴露的工具名交给解码器消解 name 字段的
        // “重发/累计快照 vs 真增量”歧义；customBody 删减/重排过的子集以
        // preflight 结果为准，不能只按 params.tools 直传。
        val decoder = ChatCompletionsStreamDecoder(
            knownToolNames = builtRequest.wireToolNames,
            preserveIndexedIds = builtRequest.preserveIndexedIds,
        )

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
                    logger.debug("onEvent: $data")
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
                    exception = e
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

        val eventSource = EventSources.createFactory(client).newEventSource(request, listener)

        awaitClose {
            logger.debug("[awaitClose] 关闭eventSource ")
            eventSource.cancel()
        }
        // trySendBlocking + 无界 buffer, 保证 SSE 回调线程不会被背压丢弃 delta (#1295)
    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)

    /**
     * 构建最终请求体（含 mergeCustomBody）并完成发送前工具表预检的结果。
     * [body] 为实际发送的 JSON；[wireToolNames] 为预检确认的最终 wire 工具名表。
     */
    private data class BuiltChatRequest(
        val body: JsonObject,
        val wireToolNames: Set<String>,
        val preserveIndexedIds: Boolean,
        val autoTitleInjected: Boolean = false,
    )

    // 保留签名不变：历史测试经反射取 JsonObject。preflight 在 buildChatRequest 内
    // 统一执行，反射调用方同样会先过校验。
    private fun buildChatCompletionRequest(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        providerSetting: ProviderSetting.OpenAI,
        stream: Boolean = false,
    ): JsonObject = buildChatRequest(messages, params, providerSetting, stream).body

    private fun buildChatRequest(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        providerSetting: ProviderSetting.OpenAI,
        stream: Boolean = false,
    ): BuiltChatRequest {
        val host = providerSetting.baseUrl.toHttpUrl().host
        val isOpenRouter = host == "openrouter.ai"

        // 工具声明在此处一次性物化：schema 序列化只发生这一次，随后写进请求、
        // 并作为 preflight 的比对基准（Tool.parameters() 可能动态生成，
        // 不允许二次执行后再比较）。即使模型未声明 TOOL 能力也物化：customBody
        // 注入 tools 时仍需以注册表为基准校验。
        val declaredTools = params.tools.map { tool ->
            tool.name to buildJsonObject {
                put("name", tool.name)
                put("description", tool.description)
                put(
                    "parameters",
                    json.encodeToJsonElement(
                        tool.parameters()
                            ?: InputSchema.Obj(properties = JsonObject(emptyMap()))
                    )
                )
            }
        }

        val mergedBody = buildJsonObject {
            put("model", params.model.modelId)
            put(
                "messages",
                buildMessages(
                    messages = messages,
                    includeHistoryReasoning = providerSetting.includeHistoryReasoning,
                    includeOpenRouterReasoningDetails = isOpenRouter,
                    supportInputModalities = params.model.inputModalities,
                    sensitiveContent = params.sensitiveContent,
                )
            )

            if (isModelAllowTemperature(params.model)) {
                if (params.temperature != null) put("temperature", params.temperature)
                if (params.topP != null) put("top_p", params.topP)
                if (params.topK != null) put("top_k", params.topK)
                if (params.frequencyPenalty != null) put("frequency_penalty", params.frequencyPenalty)
                if (params.presencePenalty != null) put("presence_penalty", params.presencePenalty)
                if (params.repetitionPenalty != null) put("repetition_penalty", params.repetitionPenalty)
                if (params.minP != null) put("min_p", params.minP)
                if (params.topA != null) put("top_a", params.topA)
                if (params.seed != null) put("seed", params.seed)
            }
            if (params.maxTokens != null) put("max_tokens", params.maxTokens)

            put("stream", stream)
            if (stream) {
                if (host != "api.mistral.ai") { // mistral 不支持 stream_options
                    put("stream_options", buildJsonObject {
                        put("include_usage", true)
                    })
                }
            }

            // open router适配
            if(isOpenRouter) {
                params.sessionId?.let { put("session_id", it) }
                if(params.model.outputModalities.contains(Modality.IMAGE)) {
                    put("modalities", buildJsonArray {
                        add("image")
                        add("text")
                    })
                }
            }

            if (params.model.abilities.contains(ModelAbility.REASONING)) {
                val level = params.reasoningLevel
                when (host) {
                    "openrouter.ai" -> {
                        // https://openrouter.ai/docs/use-cases/reasoning-tokens
                        put("reasoning", buildJsonObject {
                            when (level) {
                                ReasoningLevel.OFF -> put("effort", "none")
                                ReasoningLevel.AUTO -> put("enabled", true)
                                else -> put("effort", level.effort)
                            }
                        })
                    }

                    "dashscope.aliyuncs.com" -> {
                        // 阿里云百炼（上游窄修复：统一改发 reasoning_effort，
                        // AUTO 不发；不再使用 enable_thinking/thinking_budget）
                        // https://help.aliyun.com/zh/model-studio/qwen-api-via-openai-chat-completions
                        if (level != ReasoningLevel.AUTO) {
                            put("reasoning_effort", level.effort)
                        }
                    }

                    "ark.cn-beijing.volces.com" -> {
                        // 豆包 (火山)
                        put("thinking", buildJsonObject {
                            put("type", if (!level.isEnabled) "disabled" else "enabled")
                        })
                    }

                    "api.mistral.ai" -> {
                        // Mistral 不支持
                    }

                    "chat.intern-ai.org.cn" -> {
                        // 书生
                        // https://internlm.intern-ai.org.cn/api/document?lang=zh
                        put("thinking_mode", level.isEnabled)
                    }

                    "api.siliconflow.cn" -> {
                        // https://docs.siliconflow.cn/cn/userguide/capabilities/reasoning#3-1-api-%E5%8F%82%E6%95%B0
                        val modelId = params.model.modelId
                        val siliconflowThinkingModels = setOf(
                            "Pro/moonshotai/Kimi-K2.5",
                            "Pro/zai-org/GLM-5",
                            "Pro/zai-org/GLM-5.1",
                            "Pro/zai-org/GLM-4.7",
                            "deepseek-ai/DeepSeek-V3.2",
                            "Pro/deepseek-ai/DeepSeek-V3.2",
                            "Qwen/Qwen3.5-397B-A17B",
                            "Qwen/Qwen3.5-122B-A10B",
                            "Qwen/Qwen3.5-35B-A3B",
                            "Qwen/Qwen3.5-27B",
                            "Qwen/Qwen3.5-9B",
                            "Qwen/Qwen3.5-4B",
                            "zai-org/GLM-4.6",
                            "Qwen/Qwen3-8B",
                            "Qwen/Qwen3-14B",
                            "Qwen/Qwen3-32B",
                            "Qwen/Qwen3-30B-A3B",
                            "tencent/Hunyuan-A13B-Instruct",
                            "zai-org/GLM-4.5V",
                            "deepseek-ai/DeepSeek-V3.1-Terminus",
                            "Pro/deepseek-ai/DeepSeek-V3.1-Terminus",
                            "deepseek-ai/DeepSeek-V4-Flash",
                            "Pro/deepseek-ai/DeepSeek-V4-Flash",
                            "deepseek-ai/DeepSeek-V4-Pro",
                            "Pro/deepseek-ai/DeepSeek-V4-Pro",
                        )
                        if (modelId in siliconflowThinkingModels) {
                            put("enable_thinking", level.isEnabled)
                        }
                    }

                    "aiping.cn" -> {
                        put("enable_thinking", level.isEnabled)
                    }

                    "open.bigmodel.cn" -> {
                        put("thinking", buildJsonObject {
                            put("type", if (!level.isEnabled) "disabled" else "enabled")
                        })
                    }

                    "api.xiaomimimo.com", "token-plan-cn.xiaomimimo.com" -> {
                        // 小米 MiMo
                        // https://mimo.mi.com/docs/zh-CN/api/chat/openai-api
                        put("thinking", buildJsonObject {
                            put("type", if (!level.isEnabled) "disabled" else "enabled")
                        })
                    }

                    "api.moonshot.cn" -> {
                        put("thinking", buildJsonObject {
                            put("type", if (!level.isEnabled) "disabled" else "enabled")
                            // K2.6 的 thinking.keep 默认为 null（忽略历史思考），思考开启时
                            // 需显式传 "all" 才是保留式思考；文档推荐与 enabled 搭配（#1586）
                            if (level.isEnabled && ModelRegistry.KIMI_K2_6.match(params.model.modelId)) {
                                put("keep", "all")
                            }
                        })
                    }

                    "api.deepseek.com" -> {
                        put("thinking", buildJsonObject {
                            put("type", if (!level.isEnabled) "disabled" else "enabled")
                        })
                        if (level.isEnabled && level != ReasoningLevel.AUTO) {
                            val effort = when (level) {
                                ReasoningLevel.MEDIUM, ReasoningLevel.HIGH -> "high"
                                ReasoningLevel.MAX -> "max"
                                else -> level.effort
                            }
                            put("reasoning_effort", effort)
                        }
                    }

                    "integrate.api.nvidia.com" -> {
                        if ("deepseek-v4" in params.model.modelId.lowercase()) {
                            if (level != ReasoningLevel.AUTO) {
                                val effort = when (level) {
                                    ReasoningLevel.XHIGH, ReasoningLevel.MAX -> "max"
                                    ReasoningLevel.OFF -> "none"
                                    else -> "high"
                                }
                                put("reasoning_effort", effort)
                            }
                        } else {
                            if (level != ReasoningLevel.AUTO) {
                                put("reasoning_effort", if (level.effort == "none") "low" else level.effort)
                            }
                        }
                    }

                    "opencode.ai" -> {
                        if (level != ReasoningLevel.AUTO) {
                            put("reasoning_effort", level.effort)
                        }
                    }

                    else -> {
                        // OpenAI 官方（上游窄修复：OFF 直发 "none"，不再改写为 low）
                        if (level != ReasoningLevel.AUTO) {
                            put("reasoning_effort", level.effort)
                        }
                    }
                }
            }

            if (params.model.abilities.contains(ModelAbility.TOOL) && declaredTools.isNotEmpty()) {
                putJsonArray("tools") {
                    declaredTools.forEach { (_, function) ->
                        add(buildJsonObject {
                            put("type", "function")
                            put("function", function)
                        })
                    }
                }
            }
        }.mergeCustomBody(params.customBody)

        val requestUrl = "${providerSetting.baseUrl}${providerSetting.chatCompletionsPath}"
        val (body, autoTitleInjected) = applyDeepSeekNativeTitleIfEligible(
            requestUrl = requestUrl,
            allowedPaths = DEEPSEEK_CHAT_COMPLETIONS_PATHS,
            body = mergedBody,
            requestConversationTitle = params.requestConversationTitle,
        )

        // 工作区禁用工具的最终 wire 保护：先于通用 preflight 检查 tools/
        // tool_choice 与 legacy functions/function_call 的名字，保证禁用名
        // 被 customBody/choice 加回时抛出 WorkspaceToolPolicyConflictException
        // 而不是被 unknown_tool 先行吞掉。null policy 为 no-op。
        params.workspaceToolPolicy?.enforceChatCompletionsBody(body)

        // 发送前预检：校验 mergeCustomBody 之后的最终 wire 工具表
        // （删减/重排放行；未注册名、schema 冲突、非法 tool_choice、legacy
        // functions 覆盖、注册名冲突一律在发 HTTP 前拒绝）。流式/非流式共用
        // 同一个构造+检查出口，没有旁路。
        val wireToolNames = RequestToolPreflight.finalWireToolNames(body, declaredTools)
        return BuiltChatRequest(
            body = body,
            wireToolNames = wireToolNames,
            preserveIndexedIds = wireToolNames.any {
                it in params.coordinationToolNames || it == params.workspaceToolPolicy?.freehandCommandName
            },
            autoTitleInjected = autoTitleInjected,
        )
    }

    private fun isModelAllowTemperature(model: Model): Boolean {
        val isMoonshotRestricted = ModelRegistry.KIMI_K2_5.match(model.modelId) ||
                ModelRegistry.KIMI_K2_6.match(model.modelId) ||
                ModelRegistry.KIMI_K3.match(model.modelId) ||
                ModelRegistry.KIMI_K3_ALIAS.match(model.modelId)
        return !ModelRegistry.OPENAI_O_MODELS.match(model.modelId) &&
               !ModelRegistry.GPT_5.match(model.modelId) &&
               !isMoonshotRestricted
    }

    internal fun buildMessages(
        messages: List<UIMessage>,
        includeHistoryReasoning: Boolean = true,
        includeOpenRouterReasoningDetails: Boolean = false,
        supportInputModalities: List<Modality> = listOf(Modality.TEXT, Modality.IMAGE),
        sensitiveContent: Boolean = false,
    ) = buildJsonArray {
        val filteredMessages = messages.filter { it.isValidToUpload() }
            .let { if (Modality.IMAGE in supportInputModalities) it.fitImages(ImageLimits.OPENAI) else it }

        filteredMessages.forEach { message ->
            if (message.role == MessageRole.ASSISTANT) {
                addAssistantMessages(
                    message = message,
                    includeReasoning = includeHistoryReasoning,
                    includeOpenRouterReasoningDetails = includeOpenRouterReasoningDetails,
                    supportInputModalities = supportInputModalities,
                    sensitiveContent = sensitiveContent,
                )
            } else {
                addNonAssistantMessage(message, sensitiveContent)
            }
        }
    }

    private fun JsonArrayBuilder.addAssistantMessages(
        message: UIMessage,
        includeReasoning: Boolean,
        includeOpenRouterReasoningDetails: Boolean,
        supportInputModalities: List<Modality>,
        sensitiveContent: Boolean,
    ) {
        val groups = groupPartsByToolBoundary(message.parts)
        val contentBuffer = mutableListOf<UIMessagePart>()
        var reasoningPart: UIMessagePart.Reasoning? = null

        for (group in groups) {
            when (group) {
                is PartGroup.Content -> {
                    // 从当前 group 中提取 reasoning（保持顺序）
                    if (includeReasoning) {
                        group.parts.filterIsInstance<UIMessagePart.Reasoning>().firstOrNull()?.let {
                            reasoningPart = it
                        }
                    }
                    group.parts
                        .filter { it is UIMessagePart.Text || it is UIMessagePart.Image }
                        .forEach { contentBuffer.add(it) }
                }

                is PartGroup.Tools -> {
                    // 输出 assistant 消息（包含累积的内容 + tool_calls）
                    buildAssistantMessageJson(
                        contentParts = contentBuffer,
                        tools = group.tools,
                        reasoningPart = reasoningPart,
                        includeOpenRouterReasoningDetails = includeOpenRouterReasoningDetails,
                        sensitiveContent = sensitiveContent,
                    )?.let { assistantMessage ->
                        add(assistantMessage)
                    }
                    contentBuffer.clear()
                    reasoningPart = null // 清空，下一个 group 可能有新的 reasoning

                    // 紧跟 tool 结果消息
                    group.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("role", "tool")
                            // 上游窄修复：tool 结果不再携带冗余 name，
                            // 严格服务会拒绝未知字段；名字仍在 assistant tool_calls 里
                            put("tool_call_id", tool.toolCallId)
                            put("content", tool.toToolResultContent(supportInputModalities, sensitiveContent))
                        })
                    }
                }
            }
        }

        // 输出剩余内容
        if (contentBuffer.isNotEmpty() || reasoningPart != null) {
            buildAssistantMessageJson(
                contentParts = contentBuffer,
                tools = emptyList(),
                reasoningPart = reasoningPart,
                includeOpenRouterReasoningDetails = includeOpenRouterReasoningDetails,
                sensitiveContent = sensitiveContent,
            )?.let { assistantMessage ->
                add(assistantMessage)
            }
        }
    }

    private fun buildAssistantMessageJson(
        contentParts: List<UIMessagePart>,
        tools: List<UIMessagePart.Tool>,
        reasoningPart: UIMessagePart.Reasoning?,
        includeOpenRouterReasoningDetails: Boolean,
        sensitiveContent: Boolean,
    ): JsonObject? {
        val hasUsableContent = contentParts.any { part ->
            when (part) {
                is UIMessagePart.Text -> part.text.isNotBlank()
                is UIMessagePart.Image -> part.url.isNotBlank()
                else -> false
            }
        }
        val reasoningDetails = if (includeOpenRouterReasoningDetails) {
            reasoningPart?.metadataAs<OpenRouterReasoningMetadata>()?.reasoningDetails
        } else {
            null
        }
        val hasReasoning = !reasoningPart?.reasoning.isNullOrBlank() || !reasoningDetails.isNullOrEmpty()
        if (!hasUsableContent && !hasReasoning && tools.isEmpty()) {
            return null
        }

        return buildJsonObject {
            put("role", "assistant")

            // reasoning_content
            if (hasReasoning) {
                if (!reasoningDetails.isNullOrEmpty()) {
                    put("reasoning_details", reasoningDetails)
                } else {
                    put("reasoning_content", reasoningPart?.reasoning.orEmpty())
                }
            }

            // content
            if (contentParts.isEmpty()) {
                put("content", "")
            } else if (contentParts.size == 1 && contentParts[0] is UIMessagePart.Text) {
                put("content", (contentParts[0] as UIMessagePart.Text).text)
            } else {
                putJsonArray("content") {
                    contentParts.forEach { part ->
                        when (part) {
                            is UIMessagePart.Text -> {
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", part.text)
                                })
                            }

                            is UIMessagePart.Image -> {
                                add(buildJsonObject {
                                    part.encodeBase64().onSuccess { encodedImage ->
                                        put("type", "image_url")
                                        put("image_url", buildJsonObject {
                                            put("url", encodedImage.base64)
                                        })
                                    }.onFailure {
                                        if (sensitiveContent || part.url.startsWith("data:")) {
                                            logger.warn("encode image failed (${it.javaClass.simpleName})")
                                        } else {
                                            logger.warn("encode image failed: ${part.url}", it)
                                        }
                                        put("type", "text")
                                        put("text", "")
                                    }
                                })
                            }

                            else -> {}
                        }
                    }
                }
            }

            // tool_calls
            if (tools.isNotEmpty()) {
                put("tool_calls", buildJsonArray {
                    tools.forEach { tool ->
                        add(buildJsonObject {
                            put("id", tool.toolCallId)
                            put("type", "function")
                            put("function", buildJsonObject {
                                put("name", tool.toolName)
                                // 使用 inputAsJson() 归一化，避免流式中断导致的残缺 JSON 被发送
                                put("arguments", tool.inputAsJson().toString())
                            })
                        })
                    }
                })
            }
        }
    }

    private fun JsonArrayBuilder.addNonAssistantMessage(message: UIMessage, sensitiveContent: Boolean) {
        add(buildJsonObject {
            put("role", JsonPrimitive(message.role.name.lowercase()))

            if (message.parts.isOnlyTextPart()) {
                put("content", message.parts.filterIsInstance<UIMessagePart.Text>().first().text)
            } else {
                putJsonArray("content") {
                    message.parts.forEach { part ->
                        when (part) {
                            is UIMessagePart.Text -> {
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", part.text)
                                })
                            }

                            is UIMessagePart.Image -> {
                                add(buildJsonObject {
                                    part.encodeBase64().onSuccess { encodedImage ->
                                        put("type", "image_url")
                                        put("image_url", buildJsonObject {
                                            put("url", encodedImage.base64)
                                        })
                                    }.onFailure {
                                        if (sensitiveContent || part.url.startsWith("data:")) {
                                            logger.warn("encode image failed (${it.javaClass.simpleName})")
                                        } else {
                                            logger.warn("encode image failed: ${part.url}", it)
                                        }
                                        put("type", "text")
                                        put("text", "")
                                    }
                                })
                            }

                            else -> {}
                        }
                    }
                }
            }
        })
    }

    private fun UIMessagePart.Tool.toToolResultContent(
        supportInputModalities: List<Modality>,
        sensitiveContent: Boolean,
    ): JsonElement {
        // 只考虑文字和图片;只有模型支持图片输入时,图片才作为多模态内容回传,否则以文本占位,避免发给不支持的模型报错
        val supportsImageInput = Modality.IMAGE in supportInputModalities
        val hasImageToSend = output.any { it is UIMessagePart.Image && supportsImageInput }
        return if (!hasImageToSend) {
            JsonPrimitive(output.mapNotNull { part ->
                when (part) {
                    is UIMessagePart.Text -> part.text
                    is UIMessagePart.Image -> "[Image output omitted: current model does not support image input]"
                    else -> null
                }
            }.joinToString("\n"))
        } else {
            buildJsonArray {
                output.forEach { part ->
                    when (part) {
                        is UIMessagePart.Text -> {
                            if (part.text.isNotBlank()) {
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", part.text)
                                })
                            }
                        }

                        is UIMessagePart.Image -> {
                            add(buildJsonObject {
                                part.encodeBase64().onSuccess { encodedImage ->
                                    put("type", "image_url")
                                    put("image_url", buildJsonObject {
                                        put("url", encodedImage.base64)
                                    })
                                }.onFailure {
                                    if (sensitiveContent || part.url.startsWith("data:")) {
                                        logger.warn("encode tool result image failed (${it.javaClass.simpleName})")
                                    } else {
                                        logger.warn("encode tool result image failed: ${part.url}", it)
                                    }
                                    put("type", "text")
                                    put("text", "Error: Failed to encode image to base64")
                                }
                            })
                        }

                        else -> {}
                    }
                }
            }
        }
    }

    private fun parseMessage(jsonObject: JsonObject): UIMessage {
        val role = MessageRole.valueOf(
            jsonObject["role"]?.jsonPrimitive?.contentOrNull?.uppercase() ?: "ASSISTANT"
        )

        // 也许支持其他模态的输出content?
        val content = jsonObject["content"]?.jsonPrimitiveOrNull?.contentOrNull ?: ""
        val reasoning = jsonObject["reasoning_content"]?.jsonPrimitiveOrNull?.contentOrNull
            ?: jsonObject["reasoning"]?.jsonPrimitiveOrNull?.contentOrNull
            ?: jsonObject["content"]?.takeIf { it is JsonArray }?.let { arr ->
                // Mistral接口
                // {"id":"","object":"chat.completion.chunk","created":1772351733,"model":"magistral-medium-2509","choices":[{"index":0,"delta":{"content":[{"type":"thinking","thinking":[{"type":"text","text":"好的"}]}]},"finish_reason":null}]}
                arr.jsonArrayOrNull?.getOrNull(0)?.jsonObject?.get("thinking")?.jsonArrayOrNull?.getOrNull(0)?.jsonObjectOrNull?.get(
                    "text"
                )?.jsonPrimitiveOrNull?.contentOrNull
            }
        val reasoningMetadata = jsonObject["reasoning_details"]?.jsonArrayOrNull
            ?.filter { it is JsonObject }?.takeIf { it.isNotEmpty() }?.let {
                OpenRouterReasoningMetadata(reasoningDetails = JsonArray(it)).toMetadata()
            }
        val toolCalls = jsonObject["tool_calls"] as? JsonArray ?: JsonArray(emptyList())
        val images = jsonObject["images"] as? JsonArray ?: JsonArray(emptyList())

        return UIMessage(
            role = role,
            parts = buildList {
                if (!reasoning.isNullOrEmpty() || reasoningMetadata != null) {
                    add(
                        UIMessagePart.Reasoning(
                            reasoning = reasoning.orEmpty(),
                            createdAt = Clock.System.now(),
                            finishedAt = null,
                            metadata = reasoningMetadata,
                        )
                    )
                }
                // 兼容中转可能在数组里夹带 null 元素，跳过
                toolCalls.mapNotNull { it.jsonObjectOrNull }.forEach { toolCall ->
                    val type = toolCall["type"]?.jsonPrimitive?.contentOrNull
                    if (!type.isNullOrEmpty() && type != "function") error("tool call type not supported: $type")
                    val toolCallId = toolCall["id"]?.jsonPrimitive?.contentOrNull
                    val toolName =
                        toolCall["function"]?.jsonObjectOrNull?.get("name")?.jsonPrimitive?.contentOrNull
                    val arguments =
                        toolCall["function"]?.jsonObjectOrNull?.get("arguments")?.jsonPrimitive?.contentOrNull
                    add(
                        UIMessagePart.Tool(
                            toolCallId = toolCallId ?: "",
                            toolName = toolName ?: "",
                            input = arguments ?: "",
                            output = emptyList()
                        )
                    )
                }
                if (content.isNotEmpty()) add(UIMessagePart.Text(content))
                images.forEach { image ->
                    val imageObject = image.jsonObjectOrNull ?: return@forEach
                    val type = imageObject["type"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                    if (type != "image_url") return@forEach
                    val url = imageObject["image_url"]?.jsonObjectOrNull?.get("url")?.jsonPrimitive?.contentOrNull ?: return@forEach
                    require(url.startsWith("data:image")) { "Only data uri is supported" }
                    add(UIMessagePart.Image(url))
                }
            },
            annotations = parseAnnotations(
                jsonArray = jsonObject["annotations"]?.jsonArrayOrNull ?: JsonArray(
                    emptyList()
                )
            ),
        )
    }

    private fun parseAnnotations(jsonArray: JsonArray): List<UIMessageAnnotation> {
        return jsonArray.mapNotNull { element ->
            val annotation = element.jsonObjectOrNull ?: return@mapNotNull null
            val type =
                annotation["type"]?.jsonPrimitive?.contentOrNull ?: error("type is null")
            when (type) {
                // A citation without its url_citation body carries nothing to show
                "url_citation" -> annotation["url_citation"]?.jsonObjectOrNull?.let { citation ->
                    UIMessageAnnotation.UrlCitation(
                        title = citation["title"]?.jsonPrimitive?.contentOrNull ?: "",
                        url = citation["url"]?.jsonPrimitive?.contentOrNull ?: "",
                    )
                }

                else -> error("unknown annotation type: $type")
            }
        }
    }

    private fun List<UIMessagePart>.isOnlyTextPart(): Boolean {
        val gonnaSend = filter { it is UIMessagePart.Text || it is UIMessagePart.Image }.size
        val texts = filter { it is UIMessagePart.Text }.size
        return gonnaSend == texts && texts == 1
    }
}

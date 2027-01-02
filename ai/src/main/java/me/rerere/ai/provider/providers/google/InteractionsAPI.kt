package me.rerere.ai.provider.providers.google

import me.rerere.ai.util.httpFailure
import org.slf4j.LoggerFactory
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.UsageUpdate
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.GenerationTrace
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.VertexServiceAccount
import me.rerere.ai.provider.isVertexInteractionsLocation
import me.rerere.ai.provider.resolvedLocation
import me.rerere.ai.provider.rotationStrategyOrDefault
import me.rerere.ai.provider.providers.PartGroup
import me.rerere.ai.provider.providers.groupPartsByToolBoundary
import me.rerere.ai.provider.providers.splitSystemPrompt
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.GoogleInteractionsMetadata
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.CredentialLogTag
import me.rerere.ai.util.CredentialPool
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.PooledCredential
import me.rerere.ai.util.ServiceAccountAuthException
import me.rerere.ai.util.apiKeyCandidates
import me.rerere.ai.util.vertexServiceAccountCandidates
import me.rerere.ai.util.configureReferHeaders
import me.rerere.ai.util.configureSessionHeaders
import me.rerere.ai.util.ImageLimits
import me.rerere.ai.util.encodeBase64
import me.rerere.ai.util.fitImages
import me.rerere.ai.util.json
import me.rerere.ai.util.mergeCustomBody
import me.rerere.ai.util.mergeCustomHeaders
import me.rerere.ai.util.parseErrorDetail
import me.rerere.ai.util.parseRetryAfterMillis
import me.rerere.ai.util.stringSafe
import me.rerere.ai.util.streamingJsonObjectBody
import me.rerere.ai.provider.TextRequestCapture.Companion.captureTextRequest
import me.rerere.ai.util.tagSensitiveIf
import me.rerere.common.http.await
import okhttp3.RequestBody
import me.rerere.common.http.jsonArrayOrNull
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.jsonPrimitiveOrNull
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources

private val logger = LoggerFactory.getLogger("InteractionsAPI")

private fun isValidVertexProjectId(projectId: String): Boolean {
    if (projectId.isEmpty() || projectId == "." || projectId == "..") return false
    return projectId.none { ch ->
        ch.isWhitespace() || ch == '/' || ch == '\\' || ch == '?' || ch == '#' || ch == '@' || ch == '%' ||
            ch.code < 0x20 || ch.code == 0x7F
    }
}

/**
 * Vertex Interactions URL：global 走 `aiplatform.googleapis.com`，us/eu 多区域走对应 `rep` 域名；
 * 非支持区域或无效 projectId 显性抛错，避免静默拼出无效路径或主机。
 */
internal fun vertexInteractionsUrl(projectId: String, location: String): String {
    val normalizedLocation = location.trim().lowercase()
    require(isVertexInteractionsLocation(normalizedLocation)) {
        "Vertex AI Interactions API only supports global, us, and eu locations (got: $location)"
    }
    val normalizedProjectId = projectId.trim()
    require(isValidVertexProjectId(normalizedProjectId)) {
        "Vertex AI Interactions API requires a valid projectId"
    }
    val host = if (normalizedLocation == "global") {
        "aiplatform.googleapis.com"
    } else {
        "aiplatform.$normalizedLocation.rep.googleapis.com"
    }
    return "https://$host/v1/projects/$normalizedProjectId/locations/$normalizedLocation/interactions"
}

/**
 * Gemini Interactions API (`POST /v1beta/interactions`)，也用于 Vertex AI 服务账号。
 *
 * 对话历史由客户端管理（分支、编辑、重新生成），因此始终使用无状态模式：`store=false`，
 * 每次请求在 `input` 中回传完整的 step 列表，而不是依赖 `previous_interaction_id`。
 */
internal class InteractionsAPI(
    private val client: Call.Factory,
    private val credentialPool: CredentialPool = CredentialPool(),
    private val fetchServiceAccountToken: suspend (VertexServiceAccount) -> String = {
        error("Vertex service account token provider is not configured")
    },
) {
    private val stickyThinkingLevelFallbacks: MutableMap<String, String> = ConcurrentHashMap()

    private sealed interface InteractionsCredential {
        data class ApiKey(val key: String) : InteractionsCredential
        data class ServiceAccount(val account: VertexServiceAccount) : InteractionsCredential
    }

    private fun credentialCandidates(
        providerSetting: ProviderSetting.Google,
    ): List<PooledCredential<InteractionsCredential>> =
        if (providerSetting.vertexAI && providerSetting.useServiceAccount) {
            val supported = providerSetting.vertexServiceAccountCandidates().filter { cred ->
                isVertexInteractionsLocation(cred.value.resolvedLocation(providerSetting.location))
            }
            require(supported.isNotEmpty()) {
                "Vertex AI Interactions API requires at least one enabled service account in global, us, or eu"
            }
            supported.map { cred ->
                PooledCredential(
                    id = cred.id,
                    displayLabel = cred.displayLabel,
                    value = InteractionsCredential.ServiceAccount(cred.value),
                )
            }
        } else {
            providerSetting.apiKeyCandidates().map { cred ->
                PooledCredential(
                    id = cred.id,
                    displayLabel = cred.displayLabel,
                    value = InteractionsCredential.ApiKey(cred.value),
                )
            }
        }

    suspend fun generateText(
        providerSetting: ProviderSetting.Google,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult = withContext(Dispatchers.IO) {
        val builtJson = buildRequestBody(messages, params, stream = false)
        val knownToolNames = interactionsClientToolNames(builtJson)
        val initialThinkingLevel = currentInteractionsThinkingLevel(builtJson)
        val thinkingFallbackKey = initialThinkingLevel?.let {
            val routeScope = if (providerSetting.vertexAI) {
                "vertex:${providerSetting.location.trim().lowercase()}"
            } else {
                "google:${providerSetting.baseUrl.trim()}"
            }
            "${providerSetting.id}/$routeScope/${params.model.modelId}/$it"
        }
        val cachedThinking = thinkingFallbackKey?.let { stickyThinkingLevelFallbacks[it] }
        val initialBody = if (cachedThinking != null) {
            withInteractionsThinkingLevel(builtJson, cachedThinking.takeIf { it.isNotEmpty() })
        } else {
            builtJson
        }
        val candidates = credentialCandidates(providerSetting)

        credentialPool.executeWithFailover(
            providerId = providerSetting.id.toString(),
            modelId = params.model.modelId,
            candidates = candidates,
            strategy = providerSetting.rotationStrategyOrDefault(),
        ) { cred ->
            var currentBody = initialBody
            var thinkingFallbacks = 0
            var triedOpaqueXhighFallback = false
            var pendingThinkingSticky: String? = null
            var finalResult: TextGenerationResult? = null

            while (finalResult == null) {
                val requestBody = json.streamingJsonObjectBody(currentBody)
                val request = buildRequest(providerSetting, params, requestBody, cred)

                var nextRetryBody: JsonObject? = null
                // await() waits for the response headers; reading the body can still block.
                val result: TextGenerationResult? = client.newCall(request).await().use { response ->
                    if (!response.isSuccessful) {
                        val classification = classifyGoogleHttpError(response)
                        if (response.code == 400) {
                            val nextLevel = nextThinkingLevelFallbackForError(
                                currentLevel = currentInteractionsThinkingLevel(currentBody),
                                kind = classification.kind,
                                thinkingFallbacks = thinkingFallbacks,
                                triedOpaqueXhighFallback = triedOpaqueXhighFallback,
                            )
                            if (nextLevel != null) {
                                val downgraded = withInteractionsThinkingLevel(currentBody, nextLevel.takeIf { it.isNotEmpty() })
                                if (downgraded != currentBody) {
                                    if (classification.kind == GoogleHttpErrorKind.UNKNOWN) {
                                        triedOpaqueXhighFallback = true
                                    }
                                    thinkingFallbacks++
                                    pendingThinkingSticky = nextLevel
                                    nextRetryBody = downgraded
                                    logger.warn(
                                        "Interactions HTTP 400 ({}), retrying with thinking_level={}",
                                        classification.kind,
                                        nextLevel.ifEmpty { "omitted" },
                                    )
                                    return@use null
                                }
                            }
                        }
                        if (providerSetting.vertexAI) {
                            throw googleHttpException(response, classification, defaultPrefix = "Vertex Interactions")
                        }
                        throw HttpException(
                            "Failed to get response: ${response.code} ${response.body.string()}",
                            statusCode = response.code,
                            retryAfterMillis = parseRetryAfterMillis(response.header("Retry-After")),
                        )
                    }
                    if (pendingThinkingSticky != null && thinkingFallbackKey != null) {
                        stickyThinkingLevelFallbacks[thinkingFallbackKey] = pendingThinkingSticky
                    }
                    val bodyJson = json.parseToJsonElement(response.body.string()).jsonObject
                    parseInteraction(bodyJson, fallbackModel = params.model.modelId, knownToolNames = knownToolNames)
                }
                if (result != null) {
                    finalResult = result
                } else {
                    currentBody = checkNotNull(nextRetryBody)
                }
            }
            checkNotNull(finalResult)
        }
    }

    fun streamText(
        providerSetting: ProviderSetting.Google,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> {
        val builtJson = buildRequestBody(messages, params, stream = true)
        val knownToolNames = interactionsClientToolNames(builtJson)
        val initialThinkingLevel = currentInteractionsThinkingLevel(builtJson)
        val thinkingFallbackKey = initialThinkingLevel?.let {
            val routeScope = if (providerSetting.vertexAI) {
                "vertex:${providerSetting.location.trim().lowercase()}"
            } else {
                "google:${providerSetting.baseUrl.trim()}"
            }
            "${providerSetting.id}/$routeScope/${params.model.modelId}/$it"
        }
        val cachedThinking = thinkingFallbackKey?.let { stickyThinkingLevelFallbacks[it] }
        var initialBodyHolder: JsonObject? = if (cachedThinking != null) {
            withInteractionsThinkingLevel(builtJson, cachedThinking.takeIf { it.isNotEmpty() })
        } else {
            builtJson
        }
        val candidates = credentialCandidates(providerSetting)
        return credentialPool.streamWithFailover(
            providerId = providerSetting.id.toString(),
            modelId = params.model.modelId,
            candidates = candidates,
            strategy = providerSetting.rotationStrategyOrDefault(),
        ) { cred ->
            flow {
                var currentBody: JsonObject? = checkNotNull(initialBodyHolder) {
                    "Interactions streamText flow cannot be re-collected after first chunk"
                }
                var thinkingFallbacks = 0
                var triedOpaqueXhighFallback = false
                var pendingThinkingSticky: String? = null

                while (true) {
                    val bodyForAttempt = checkNotNull(currentBody)
                    val requestBody = json.streamingJsonObjectBody(bodyForAttempt)
                    val request = buildRequest(providerSetting, params, requestBody, cred)
                    val commitThinking = pendingThinkingSticky
                    try {
                        streamSingleRequest(
                            params = params,
                            request = request,
                            knownToolNames = knownToolNames,
                            vertexAI = providerSetting.vertexAI,
                            onAccepted = {
                                if (commitThinking != null && thinkingFallbackKey != null) {
                                    stickyThinkingLevelFallbacks[thinkingFallbackKey] = commitThinking
                                }
                            },
                        ).collect { chunk ->
                            initialBodyHolder = null
                            currentBody = null
                            requestBody.releasePayload()
                            emit(chunk)
                        }
                        return@flow
                    } catch (error: PreFirstEventHttp400) {
                        requestBody.releasePayload()
                        val nextLevel = nextThinkingLevelFallbackForError(
                            currentLevel = currentInteractionsThinkingLevel(bodyForAttempt),
                            kind = error.kind,
                            thinkingFallbacks = thinkingFallbacks,
                            triedOpaqueXhighFallback = triedOpaqueXhighFallback,
                        )
                        if (nextLevel != null) {
                            val downgraded = withInteractionsThinkingLevel(bodyForAttempt, nextLevel.takeIf { it.isNotEmpty() })
                            if (downgraded != bodyForAttempt) {
                                if (error.kind == GoogleHttpErrorKind.UNKNOWN) {
                                    triedOpaqueXhighFallback = true
                                }
                                thinkingFallbacks++
                                pendingThinkingSticky = nextLevel
                                currentBody = downgraded
                                logger.warn(
                                    "Interactions stream HTTP 400 ({}), retrying with thinking_level={}",
                                    error.kind,
                                    nextLevel.ifEmpty { "omitted" },
                                )
                                continue
                            }
                        }
                        throw error.httpException
                    }
                }
            }
        }
    }

    private fun streamSingleRequest(
        params: TextGenerationParams,
        request: Request,
        knownToolNames: Set<String>,
        vertexAI: Boolean,
        onAccepted: () -> Unit = {},
    ): Flow<StreamChunk> = callbackFlow {
        var receivedEvents = false
        var accepted = false
        val decoder = InteractionsStreamDecoder(fallbackModel = params.model.modelId, knownToolNames = knownToolNames)

        fun sendChunks(chunks: Iterable<StreamChunk>) {
            chunks.forEach { chunk ->
                val sent = trySendBlocking(chunk)
                if (sent.isFailure) {
                    throw sent.exceptionOrNull() ?: kotlinx.coroutines.CancellationException("Interactions consumer closed")
                }
            }
        }

        fun buildStreamFailure(t: Throwable?, response: Response?): Throwable {
            var exception = t
            var bodyRaw: String? = null
            try {
                bodyRaw = if (vertexAI) null else response?.body?.stringSafe()
                if (!bodyRaw.isNullOrBlank()) {
                    exception = json.parseToJsonElement(bodyRaw).parseErrorDetail()
                } else if (t == null && response != null) {
                    exception = Exception("Unknown error: ${response.code}")
                }
            } catch (e: Throwable) {
                if (params.sensitiveContent) {
                    logger.warn("onFailure: failed to parse error response (${e.javaClass.simpleName})")
                } else {
                    logger.warn("onFailure: failed to parse from $bodyRaw")
                }
            }
            return httpFailure(exception, response, bodyRaw) ?: Exception("Stream failed")
        }

        val listener = object : EventSourceListener() {
            override fun onEvent(
                eventSource: EventSource,
                id: String?,
                type: String?,
                data: String
            ) {
                receivedEvents = true
                if (!params.sensitiveContent) {
                    logger.debug("onEvent: $id/$type $data")
                }
                try {
                    val result = decoder.accept(SseEvent(id = id, event = type, data = data))
                    if (!accepted) {
                        accepted = true
                        onAccepted()
                    }
                    sendChunks(result.chunks)
                    if (result.completed) close()
                } catch (e: Throwable) {
                    if (params.sensitiveContent) {
                        logger.error("Failed to parse stream event (${e.javaClass.simpleName})")
                    } else {
                        logger.error("Failed to parse stream event: $data", e)
                    }
                    decoder.abort()
                    close(e)
                    eventSource.cancel()
                }
            }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                decoder.abort()
                if (!receivedEvents && t == null && response?.code == 400) {
                    val classification = classifyGoogleHttpError(response)
                    val httpException = if (vertexAI) {
                        googleHttpException(response, classification, defaultPrefix = "Vertex Interactions")
                    } else {
                        buildStreamFailure(null, response) as? HttpException
                            ?: googleHttpException(response, classification, defaultPrefix = null)
                    }
                    close(PreFirstEventHttp400(classification.kind, httpException))
                    return
                }
                if (vertexAI && t == null && response != null && !response.isSuccessful) {
                    close(googleHttpException(response, classifyGoogleHttpError(response), defaultPrefix = "Vertex Interactions"))
                    return
                }
                close(buildStreamFailure(t, response))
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
            eventSource.cancel()
        }
        // Bounded backpressure: the SSE callback waits for the collector rather
        // than dropping fragments or growing an unbounded transport queue.
    }.buffer(Channel.BUFFERED).flowOn(Dispatchers.IO)

    private suspend fun buildRequest(
        providerSetting: ProviderSetting.Google,
        params: TextGenerationParams,
        requestBody: RequestBody,
        credential: PooledCredential<InteractionsCredential>,
    ): Request {
        val url = when (val cred = credential.value) {
            is InteractionsCredential.ServiceAccount -> try {
                vertexInteractionsUrl(
                    projectId = cred.account.projectId,
                    location = cred.account.resolvedLocation(providerSetting.location),
                )
            } catch (e: IllegalArgumentException) {
                throw ServiceAccountAuthException(
                    e.message ?: "Invalid Vertex service account configuration",
                    cause = e,
                )
            }
            is InteractionsCredential.ApiKey -> "${providerSetting.baseUrl}/interactions"
        }
        val builder = Request.Builder()
            .url(url)
            .headers(providerSetting.mergeCustomHeaders(params.customHeaders))
            .configureSessionHeaders(url, params.resolvedSessionId(providerSetting))
            .post(requestBody)
            .apply {
                if (credential.displayLabel.isNotBlank()) {
                    tag(CredentialLogTag::class.java, CredentialLogTag(credential.displayLabel))
                }
            }
            .tagSensitiveIf(params.sensitiveContent)
            .tag(GenerationTrace::class.java, currentCoroutineContext()[GenerationTrace])
            .captureTextRequest(
                params.requestCapture,
                if (providerSetting.vertexAI) "Vertex Interactions" else "Gemini Interactions",
            )
            .configureReferHeaders(providerSetting.baseUrl)
        return when (val cred = credential.value) {
            is InteractionsCredential.ServiceAccount -> {
                val accessToken = fetchServiceAccountToken(cred.account)
                builder.addHeader("Authorization", "Bearer $accessToken").build()
            }
            is InteractionsCredential.ApiKey -> {
                builder.addHeader("x-goog-api-key", cred.key).build()
            }
        }
    }

    internal fun buildRequestBody(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        stream: Boolean,
    ): JsonObject = buildJsonObject {
        put("model", params.model.modelId)
        put("stream", stream)
        put("store", false)

        val outputsImage = params.model.outputModalities.contains(Modality.IMAGE)

        val systemMessages = messages.splitSystemPrompt().system
        if (systemMessages.isNotEmpty() && !outputsImage) {
            put(
                "system_instruction",
                systemMessages.flatMap { it.parts.filterIsInstance<UIMessagePart.Text>() }.joinToString("\n") { it.text }
            )
        }

        put("input", buildInput(messages))

        val generationConfig = buildJsonObject {
            if (params.temperature != null) put("temperature", params.temperature)
            if (params.topP != null) put("top_p", params.topP)
            if (params.maxTokens != null) put("max_output_tokens", params.maxTokens)
            if (params.model.abilities.contains(ModelAbility.REASONING)) {
                put("thinking_summaries", "auto")
                thinkingLevel(params)?.let { put("thinking_level", it) }
            }
        }
        if (generationConfig.isNotEmpty()) put("generation_config", generationConfig)

        if (outputsImage) {
            putJsonArray("response_format") {
                add(buildJsonObject { put("type", "text") })
                add(buildJsonObject { put("type", "image") })
            }
        }

        // Interactions API 的 tools 是扁平数组，函数工具和内置工具写在同一个 key 下
        val useFunctionTools =
            params.tools.isNotEmpty() && params.model.abilities.contains(ModelAbility.TOOL)
        val builtInTools = params.model.tools.mapNotNull { builtInTool ->
            when (builtInTool) {
                BuiltInTools.Search -> "google_search"
                BuiltInTools.UrlContext -> "url_context"
                else -> null
            }
        }
        if (useFunctionTools || builtInTools.isNotEmpty()) {
            putJsonArray("tools") {
                if (useFunctionTools) {
                    params.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("type", "function")
                            put("name", tool.name)
                            put("description", tool.description)
                            put("parameters", json.encodeToJsonElement(tool.parameters()))
                        })
                    }
                }
                builtInTools.forEach { type ->
                    add(buildJsonObject { put("type", type) })
                }
            }
        }

        // safety_settings 只在 Vertex 上可用，Gemini API 的 Interactions 会直接拒绝该参数
    }.let { base ->
        base.mergeCustomBody(params.customBody).also { body ->
            require(body["store"] == kotlinx.serialization.json.JsonPrimitive(false) && "previous_interaction_id" !in body &&
                body["input"] == base["input"]) {
                "Interactions requires stateless current-branch input and store=false without previous_interaction_id"
            }
            params.workspaceToolPolicy?.enforceGoogleInteractionsBody(body)
        }
    }

    // Interactions API 只接受 thinking_level，没有 thinkingBudget
    private fun thinkingLevel(params: TextGenerationParams): String? = when (params.reasoningLevel) {
        ReasoningLevel.AUTO -> null
        ReasoningLevel.OFF -> {
            val supportsMinimal = ModelRegistry.GEMINI_3_SERIES.match(modelId = params.model.modelId) ||
                ModelRegistry.GEMINI_4.match(modelId = params.model.modelId)
            if (supportsMinimal) "minimal" else "low"
        }
        ReasoningLevel.LOW -> "low"
        ReasoningLevel.MEDIUM -> "medium"
        ReasoningLevel.HIGH -> "high"
        ReasoningLevel.XHIGH, ReasoningLevel.MAX -> "xhigh"
    }

    internal fun buildInput(messages: List<UIMessage>): JsonArray = buildJsonArray {
        messages.splitSystemPrompt().conversation
            .filter { it.isValidToUpload() ||
                (it.role == MessageRole.ASSISTANT && it.parts.any { part ->
                    part is UIMessagePart.Reasoning && !part.metadataAs<GoogleInteractionsMetadata>()?.signature.isNullOrEmpty()
                }) }
            .fitImages(ImageLimits.GOOGLE)
            .forEach { message ->
                if (message.role == MessageRole.ASSISTANT) {
                    val indexed = indexedModelSteps(message)
                    if (indexed != null) indexed.forEach { add(it) } else addModelSteps(message)
                } else {
                    addUserStep(message)
                }
            }
    }

    private fun JsonArrayBuilder.addUserStep(message: UIMessage) {
        val content = message.parts.mapNotNull { it.toInteractionsContent() }
        if (content.isEmpty()) return
        add(buildJsonObject {
            put("type", "user_input")
            putJsonArray("content") { content.forEach { add(it) } }
        })
    }

    /** Indexed responses preserve server call/result positions even when a ServerTool
     * occupies only one UI part. If any replayable part lacks an index (legacy or
     * newly inserted edit), use UI order + adjacent paired-server fallback below;
     * old missing positions cannot be recovered perfectly. Never replay raw text. */
    private fun indexedModelSteps(message: UIMessage): List<JsonObject>? {
        // GenerationLoop may merge multiple responses into ONE assistant message.
        // Indices restart in each response: partition by persisted exchange provenance
        // in visible chronology, never globally sort by the numeric step index.
        val groups = mutableListOf<MutableList<UIMessagePart>>()
        val seen = mutableSetOf<String>()
        var previous: String? = null
        for (part in message.parts) {
            val replayable = when (part) {
                is UIMessagePart.Tool -> part.isExecuted
                is UIMessagePart.ServerTool -> part.toInteractionsServerToolSteps().isNotEmpty()
                is UIMessagePart.Reasoning -> !part.metadataAs<GoogleInteractionsMetadata>()?.signature.isNullOrEmpty()
                is UIMessagePart.Text, is UIMessagePart.Image -> true
                else -> false
            }
            if (!replayable) continue
            val key = part.metadataAs<GoogleInteractionsMetadata>()?.exchangeKey?.takeIf { it.isNotBlank() } ?: return null
            if (previous != key) {
                if (!seen.add(key)) return null // noncontiguous/malformed provenance
                groups += mutableListOf<UIMessagePart>()
                previous = key
            }
            groups.last().add(part)
        }
        val result = mutableListOf<JsonObject>()
        for (group in groups) result += indexedExchangeSteps(message.copy(parts = group)) ?: return null
        return result
    }

    private fun indexedExchangeSteps(message: UIMessage): List<JsonObject>? {
        val positioned = mutableListOf<Pair<Int, JsonObject>>()
        val content = linkedMapOf<Int, MutableList<Pair<Int, JsonObject>>>()
        for (part in message.parts) {
            when (part) {
                is UIMessagePart.ServerTool -> {
                    val steps = part.toInteractionsServerToolSteps()
                    if (steps.isEmpty()) continue
                    val meta = part.metadataAs<ServerToolMetadata>()!!
                    val callIndex = meta.callIndex ?: return null
                    val resultIndex = meta.resultIndex ?: return null
                    positioned += callIndex to steps[0]
                    positioned += resultIndex to steps[1]
                }
                is UIMessagePart.Tool -> {
                    if (!part.isExecuted) continue
                    val meta = part.metadataAs<GoogleInteractionsMetadata>()
                    positioned += (meta?.stepIndex ?: return null) to clientCall(part)
                }
                is UIMessagePart.Reasoning -> {
                    val meta = part.metadataAs<GoogleInteractionsMetadata>()
                    if (meta?.signature.isNullOrEmpty()) continue
                    positioned += (meta?.stepIndex ?: return null) to thoughtStep(part)
                }
                is UIMessagePart.Text, is UIMessagePart.Image -> {
                    val value = part.toInteractionsContent() ?: continue
                    val meta = part.metadataAs<GoogleInteractionsMetadata>()
                    val index = meta?.stepIndex ?: return null
                    content.getOrPut(index) { mutableListOf() } += (meta.contentIndex ?: return null) to value
                }
                else -> Unit
            }
        }
        content.forEach { (index, items) ->
            positioned += index to buildJsonObject {
                put("type", "model_output")
                put("content", JsonArray(items.sortedBy { it.first }.map { it.second }))
            }
        }
        // Colliding positions are not reliable ordering metadata: conservatively
        // replay visible order, rather than overwriting one step with another.
        if (positioned.map { it.first }.distinct().size != positioned.size) return null
        return positioned.sortedBy { it.first }.map { it.second } +
            groupPartsByToolBoundary(message.parts).filterIsInstance<PartGroup.Tools>()
                .flatMap { group -> group.tools.map(::clientResult) }
    }

    private fun thoughtStep(part: UIMessagePart.Reasoning): JsonObject = buildJsonObject {
        put("type", "thought")
        put("signature", part.metadataAs<GoogleInteractionsMetadata>()!!.signature)
        if (part.reasoning.isNotEmpty()) put("summary", buildJsonArray {
            add(buildJsonObject { put("type", "text"); put("text", part.reasoning) })
        })
    }

    private fun clientCall(tool: UIMessagePart.Tool): JsonObject = buildJsonObject {
        put("type", "function_call"); put("id", tool.toolCallId); put("name", tool.toolName)
        put("arguments", tool.inputAsJson())
        tool.metadataAs<GoogleInteractionsMetadata>()?.signature?.let { put("signature", it) }
    }

    private fun clientResult(tool: UIMessagePart.Tool): JsonObject = buildJsonObject {
        put("type", "function_result"); put("call_id", tool.toolCallId); put("name", tool.toolName)
        put("result", buildJsonArray {
            val parts = tool.output.mapNotNull { it.toInteractionsContent() }
            if (parts.isEmpty()) add(buildJsonObject { put("type", "text"); put("text", " ") })
            else parts.forEach { add(it) }
        })
    }

    private fun JsonArrayBuilder.addModelSteps(message: UIMessage) {
        val contentBuffer = mutableListOf<JsonObject>()

        fun flushContent() {
            if (contentBuffer.isEmpty()) return
            val content = contentBuffer.toList()
            contentBuffer.clear()
            add(buildJsonObject {
                put("type", "model_output")
                putJsonArray("content") { content.forEach { add(it) } }
            })
        }

        for (group in groupPartsByToolBoundary(message.parts)) {
            when (group) {
                is PartGroup.Content -> group.parts.forEach { part ->
                    when (part) {
                        is UIMessagePart.Reasoning -> {
                            // 没有 Interactions 签名的思考来自其他协议，无法作为 thought step 回传
                            if (part.metadataAs<GoogleInteractionsMetadata>()?.signature.isNullOrEmpty()) return@forEach
                            flushContent()
                            add(thoughtStep(part))
                        }

                        is UIMessagePart.ServerTool -> {
                            val steps = part.toInteractionsServerToolSteps()
                            if (steps.isNotEmpty()) {
                                flushContent()
                                steps.forEach { add(it) }
                            }
                        }

                        is UIMessagePart.Text, is UIMessagePart.Image ->
                            part.toInteractionsContent()?.let { contentBuffer.add(it) }

                        else -> {}
                    }
                }

                is PartGroup.Tools -> {
                    flushContent()
                    // 同一批并发工具调用需先输出全部 function_call，再输出对应结果
                    group.tools.forEach { add(clientCall(it)) }
                    group.tools.forEach { add(clientResult(it)) }
                }
            }
        }

        flushContent()
    }

    private fun UIMessagePart.toInteractionsContent(): JsonObject? = when (this) {
        is UIMessagePart.Text -> if (text.isEmpty()) null else buildJsonObject {
            put("type", "text")
            put("text", text)
        }

        is UIMessagePart.Image -> encodeBase64(false).getOrNull()?.let { encoded ->
            buildJsonObject {
                put("type", "image")
                if (encoded.base64.startsWith("http")) {
                    put("uri", encoded.base64)
                } else {
                    put("mime_type", encoded.mimeType)
                    // data URL 会原样返回，这里只取 base64 数据部分
                    put("data", encoded.base64.substringAfter(";base64,"))
                }
            }
        }

        is UIMessagePart.Video -> encodeBase64(false).getOrNull()?.let { base64Data ->
            buildJsonObject {
                put("type", "video")
                put("mime_type", "video/mp4")
                put("data", base64Data)
            }
        }

        is UIMessagePart.Audio -> encodeBase64(false).getOrNull()?.let { base64Data ->
            buildJsonObject {
                put("type", "audio")
                put("mime_type", "audio/mp3")
                put("data", base64Data)
            }
        }

        else -> null
    }

    private fun UIMessagePart.ServerTool.toInteractionsServerToolSteps(): List<JsonObject> {
        val metadata = metadataAs<ServerToolMetadata>() ?: return emptyList()
        if (metadata.protocol != ServerToolProtocol.GOOGLE_INTERACTIONS) return emptyList()
        // call 与 result 必须成对回传，流被中断导致缺少结果时整体丢弃
        val call = metadata.call ?: return emptyList()
        val result = metadata.result ?: return emptyList()
        val id = call.stringOrNull("id")?.takeIf { it.isNotBlank() } ?: return emptyList()
        val type = call.stringOrNull("type") ?: return emptyList()
        if (!isInteractionsServerToolCall(type) || result.stringOrNull("type") != type.removeSuffix("_call") + "_result" ||
            result.stringOrNull("call_id") != id) return emptyList()
        // Preserve opaque signatures/fields, but visible user edits win.
        return listOf(
            JsonObject(call.filterKeys { it != "arguments" } + listOfNotNull(input?.let { "arguments" to it }).toMap()),
            JsonObject(result.filterKeys { it != "result" } + listOfNotNull(output?.let { "result" to it }).toMap()),
        )
    }

    internal fun parseInteraction(
        interaction: JsonObject,
        fallbackModel: String? = null,
        knownToolNames: Set<String> = emptySet(),
    ): TextGenerationResult {
        val decoder = InteractionsStreamDecoder(fallbackModel, knownToolNames)
        val handler = me.rerere.ai.ui.StreamChunkHandler()
        var messages = listOf(UIMessage.user(""))
        fun consume(chunks: List<StreamChunk>) {
            chunks.forEach { messages = handler.handle(messages, it) }
        }
        interaction["steps"]?.jsonArrayOrNull.orEmpty().forEachIndexed { index, element ->
            val step = element.jsonObjectOrNull ?: error("Invalid interaction step at $index")
            consume(decoder.accept(SseEvent(event = "step.start", data = buildJsonObject {
                put("index", index); put("step", step)
            }.toString())).chunks)
            consume(decoder.accept(SseEvent(event = "step.stop", data = buildJsonObject {
                put("index", index)
            }.toString())).chunks)
        }
        consume(decoder.accept(SseEvent(event = "interaction.completed", data = buildJsonObject {
            put("interaction", interaction)
        }.toString())).chunks)
        return TextGenerationResult(
            id = interaction.stringOrNull("id").orEmpty(),
            model = interaction.stringOrNull("model") ?: fallbackModel.orEmpty(),
            message = messages.last(),
            finishReason = interaction.stringOrNull("status"),
            usage = handler.usage,
            hasCompleteUsage = handler.hasCompleteUsage,
        )
    }

}

internal fun JsonObject.stringOrNull(key: String): String? =
    this[key]?.jsonPrimitiveOrNull?.contentOrNull

internal fun interactionsSignatureMetadata(signature: String?, stepIndex: Int? = null, contentIndex: Int? = null, exchangeKey: String? = null): JsonObject =
    GoogleInteractionsMetadata(signature?.takeIf { it.isNotEmpty() }, stepIndex, contentIndex, exchangeKey).toMetadata()

/** Freeze the final merged wire table, not params.tools or schema/history name literals. */
internal fun interactionsClientToolNames(body: JsonObject): Set<String> =
    body["tools"]?.jsonArrayOrNull.orEmpty().mapNotNull { entry ->
        val tool = entry.jsonObjectOrNull ?: return@mapNotNull null
        tool.stringOrNull("name")?.takeIf { tool.stringOrNull("type") == "function" }
    }.toSet()

// function_call / function_result 由客户端执行，其余 *_call / *_result 都是服务端工具
internal fun isInteractionsServerToolCall(type: String): Boolean =
    type.endsWith("_call") && type != "function_call"

internal fun isInteractionsServerToolResult(type: String): Boolean =
    type.endsWith("_result") && type != "function_result"

internal fun JsonObject.interactionsServerToolResultStatus(): ServerToolStatus =
    if (this["is_error"]?.jsonPrimitiveOrNull?.booleanOrNull == true) {
        ServerToolStatus.FAILED
    } else {
        ServerToolStatus.COMPLETED
    }

internal fun JsonElement?.toInteractionsAnnotations(): List<UIMessageAnnotation> =
    this?.jsonArrayOrNull.orEmpty().mapNotNull { element ->
        val annotation = element.jsonObjectOrNull ?: return@mapNotNull null
        if (annotation.stringOrNull("type") != "url_citation") return@mapNotNull null
        val url = annotation.stringOrNull("url") ?: return@mapNotNull null
        UIMessageAnnotation.UrlCitation(title = annotation.stringOrNull("title") ?: url, url = url)
    }

internal fun parseInteractionsUsage(usage: JsonObject?): UsageUpdate? =
    GoogleUsageNormalizer().updateInteractions(usage)

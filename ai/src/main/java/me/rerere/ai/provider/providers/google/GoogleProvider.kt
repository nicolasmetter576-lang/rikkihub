package me.rerere.ai.provider.providers.google

import me.rerere.ai.util.HttpException
import me.rerere.ai.util.httpFailure
import me.rerere.ai.util.parseRetryAfterMillis
import me.rerere.ai.util.streamingJsonObjectBody
import me.rerere.ai.provider.GenerationTrace
import me.rerere.ai.provider.TextRequestCapture.Companion.captureTextRequest
import me.rerere.ai.util.tagSensitiveIf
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
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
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
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderQuota
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.runQuotaQuery
import me.rerere.ai.provider.supportsQuota
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.VertexServiceAccount
import me.rerere.ai.provider.providers.LEADING_USER_PLACEHOLDER
import me.rerere.ai.provider.providers.splitSystemPrompt
import me.rerere.ai.provider.providers.PartGroup
import me.rerere.ai.provider.providers.google.vertex.ServiceAccountTokenProvider
import me.rerere.ai.provider.providers.groupPartsByToolBoundary
import me.rerere.ai.provider.resolvedLocation
import me.rerere.ai.provider.rotationStrategyOrDefault
import me.rerere.ai.provider.usesInteractionsApi
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.provider.stream.ToolStreamProtocolException
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.GoogleThoughtMetadata
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.classifyProviderFinishReason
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
import me.rerere.ai.util.PooledCredential
import me.rerere.ai.util.apiKeyCandidates
import me.rerere.ai.util.configureReferHeaders
import me.rerere.ai.util.configureSessionHeaders
import me.rerere.ai.util.ImageLimits
import me.rerere.ai.util.encodeBase64
import me.rerere.ai.util.fitImages
import me.rerere.ai.util.json
import me.rerere.ai.util.mergeCustomBody
import me.rerere.ai.util.removeElements
import me.rerere.ai.util.mergeCustomHeaders
import me.rerere.ai.util.vertexServiceAccountCandidates
import me.rerere.common.http.await
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.jsonPrimitiveOrNull
import java.util.concurrent.ConcurrentHashMap
import java.io.IOException
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import org.apache.commons.text.StringEscapeUtils
import kotlin.time.Clock
import kotlin.uuid.Uuid

private val logger = LoggerFactory.getLogger("GoogleProvider")
private val GEMINI_PRO_REGEX = Regex("2\\.5.*pro", RegexOption.IGNORE_CASE)
private val SWITCHABLE_LIST_MODEL_CODES = setOf(401, 403, 429, 503)

// Gemini/Vertex 工具 schema 兼容。`propertyNames` 是 JSON Schema 2020-12
// 的校验 keyword，generateContent 拒绝该字段会返回 400。但它只在「schema 节点」
// 上是 keyword；`properties`/`patternProperties`/`$defs`/`definitions`/
// `dependentSchemas`/`dependentRequired` 这类键是名映射而非 schema，映射里名为
// "propertyNames" 的字段是合法字段名，必须保留并把值继续当 schema 处理。
// `enum`/`const`/`default`/`examples`/`title`/`description` 的值是 literal data，
// 不能当 schema 递归，避免误删其中的 "propertyNames" 键。
// 注意 upstream 曾用通用 removeElements() 加 "propertyNames" 一并删，它会按任意
// 键名递归删除，正好踩中上面两类误删，这里改为上下文感知遍历。
private val SCHEMA_NAME_MAP_KEYWORDS = setOf(
    "properties",
    "patternProperties",
    "\$defs",
    "definitions",
    "dependencies",
    "dependentSchemas",
    "dependentRequired",
)

private val SCHEMA_LITERAL_KEYWORDS = setOf(
    "enum",
    "const",
    "default",
    "examples",
    "title",
    "description",
)

/** 递归移除 JSON Schema 节点上的 `propertyNames` keyword，其余键与结构保持原样。 */
private fun JsonElement.withoutPropertyNamesKeyword(): JsonElement = when (this) {
    is JsonObject -> JsonObject(buildMap {
        for ((key, value) in this@withoutPropertyNamesKeyword) {
            when {
                key == "propertyNames" -> Unit // schema keyword，删除
                key in SCHEMA_LITERAL_KEYWORDS -> put(key, value) // literal data，不递归
                key in SCHEMA_NAME_MAP_KEYWORDS && value is JsonObject -> put(
                    key,
                    // 名映射：键（含 "propertyNames" 字段名）原样保留，值按 schema 递归
                    JsonObject(value.mapValues { (_, v) -> v.withoutPropertyNamesKeyword() })
                )
                else -> put(key, value.withoutPropertyNamesKeyword())
            }
        }
    })

    is JsonArray -> JsonArray(map { it.withoutPropertyNamesKeyword() })
    else -> this
}

class GoogleProvider(
    private val client: OkHttpClient,
    private val credentialPool: CredentialPool = CredentialPool(),
    private val generationCalls: Call.Factory = client,
) : Provider<ProviderSetting.Google> {
    private val serviceAccountTokenProvider by lazy {
        ServiceAccountTokenProvider(client)
    }
    private val interactionsApi by lazy {
        InteractionsAPI(generationCalls, credentialPool, ::verifyServiceAccountToken)
    }

    private val stickyStreamedArgumentsSkips: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val stickyThinkingLevelFallbacks: MutableMap<String, String> = ConcurrentHashMap()

    private fun buildUrl(
        providerSetting: ProviderSetting.Google,
        path: String,
        projectId: String = providerSetting.projectId,
        location: String = providerSetting.location,
    ): HttpUrl {
        return if (!providerSetting.vertexAI) {
            "${providerSetting.baseUrl}/$path".toHttpUrl()
        } else if (providerSetting.useServiceAccount) {
            "https://aiplatform.googleapis.com/v1/projects/$projectId/locations/$location/$path".toHttpUrl()
        } else {
            "https://aiplatform.googleapis.com/v1/$path".toHttpUrl()
        }
    }

    private sealed interface GoogleCredential {
        val label: String

        data class ServiceAccount(
            override val label: String,
            val account: VertexServiceAccount,
        ) : GoogleCredential

        data class ApiKey(
            override val label: String,
            val key: String,
        ) : GoogleCredential
    }

    private fun credentialCandidates(providerSetting: ProviderSetting.Google): List<PooledCredential<GoogleCredential>> =
        if (providerSetting.vertexAI && providerSetting.useServiceAccount) {
            providerSetting.vertexServiceAccountCandidates().map { cred ->
                PooledCredential(
                    id = cred.id,
                    displayLabel = cred.displayLabel,
                    value = GoogleCredential.ServiceAccount(cred.displayLabel, cred.value),
                )
            }
        } else {
            providerSetting.apiKeyCandidates().map { cred ->
                PooledCredential(
                    id = cred.id,
                    displayLabel = cred.displayLabel,
                    value = GoogleCredential.ApiKey(cred.displayLabel, cred.value),
                )
            }
        }

    private suspend fun buildSignedRequest(
        providerSetting: ProviderSetting.Google,
        credential: GoogleCredential,
        path: String,
        configureUrl: (HttpUrl.Builder) -> Unit = {},
        builderBlock: Request.Builder.(HttpUrl) -> Unit,
    ): Request {
        val baseUrl = when (credential) {
            is GoogleCredential.ServiceAccount -> buildUrl(
                providerSetting = providerSetting,
                path = path,
                projectId = credential.account.projectId.trim(),
                location = credential.account.resolvedLocation(providerSetting.location),
            )
            is GoogleCredential.ApiKey -> buildUrl(providerSetting = providerSetting, path = path)
        }
        val finalUrl = baseUrl.newBuilder().apply(configureUrl).build()
        val requestBuilder = Request.Builder().url(finalUrl)
        requestBuilder.builderBlock(finalUrl)
        if (credential.label.isNotBlank()) {
            requestBuilder.tag(CredentialLogTag::class.java, CredentialLogTag(credential.label))
        }
        return when (credential) {
            is GoogleCredential.ServiceAccount -> {
                val accessToken = serviceAccountTokenProvider.fetchAccessToken(
                    serviceAccountEmail = credential.account.serviceAccountEmail.trim(),
                    privateKeyPem = StringEscapeUtils.unescapeJson(credential.account.privateKey.trim()),
                )
                requestBuilder
                    .addHeader("Authorization", "Bearer $accessToken")
                    .build()
            }

            is GoogleCredential.ApiKey -> {
                if (providerSetting.vertexAI) {
                    requestBuilder
                        .url(finalUrl.newBuilder().addQueryParameter("key", credential.key).build())
                        .build()
                } else {
                    requestBuilder
                        .addHeader("x-goog-api-key", credential.key)
                        .build()
                }
            }
        }
    }

    suspend fun verifyServiceAccountToken(account: VertexServiceAccount): String =
        serviceAccountTokenProvider.fetchAccessToken(
            serviceAccountEmail = account.serviceAccountEmail.trim(),
            privateKeyPem = StringEscapeUtils.unescapeJson(account.privateKey.trim()),
        )

    override suspend fun listModels(providerSetting: ProviderSetting.Google): List<Model> =
        withContext(Dispatchers.IO) {
            val candidates = credentialCandidates(providerSetting)
            credentialPool.executeWithFailover(
                providerId = providerSetting.id.toString(),
                modelId = null,
                candidates = candidates,
                strategy = providerSetting.rotationStrategyOrDefault(),
            ) { cred ->
                val request = buildSignedRequest(
                    providerSetting = providerSetting,
                    credential = cred.value,
                    path = "models?pageSize=100",
                ) {
                    headers(providerSetting.mergeCustomHeaders())
                    get()
                }
                client.newCall(request).await().use { response ->
                    if (!response.isSuccessful) {
                        if (response.code in SWITCHABLE_LIST_MODEL_CODES) {
                            throw HttpException(
                                "Google listModels HTTP ${response.code}",
                                statusCode = response.code,
                                retryAfterMillis = parseRetryAfterMillis(response.header("Retry-After")),
                            )
                        }
                        return@use emptyList()
                    }
                    val body = response.body?.string() ?: error("empty body")
                    val bodyObject = json.parseToJsonElement(body).jsonObject
                    check(bodyObject["models"] !is JsonNull) { "Google models must be an array, received null" }
                    val models = bodyObject["models"]?.jsonArray ?: return@use emptyList()

                    val hasAnySupportedMethods = models.any {
                        it.jsonObjectOrNull?.containsKey("supportedGenerationMethods") == true
                    }

                    models.mapIndexedNotNull { index, model ->
                        val modelObject = model.jsonObjectOrNull ?: return@mapIndexedNotNull null
                        val rawSupportedMethods = modelObject["supportedGenerationMethods"]
                        check(rawSupportedMethods !is JsonNull) {
                            "Google models[$index].supportedGenerationMethods must be an array, received null"
                        }

                        // 忽略非chat/embedding模型；官方接口部分模型省略 supportedGenerationMethods 时直接跳过；
                        // 若整页均未返回该字段（极简第三方中转），按 CHAT 兼容列出避免列表全空。
                        val type = if (rawSupportedMethods != null) {
                            val supportedGenerationMethods = (rawSupportedMethods as? JsonArray)
                                ?.mapNotNull { method -> method.jsonPrimitiveOrNull?.contentOrNull }
                                ?: return@mapIndexedNotNull null
                            if ("generateContent" !in supportedGenerationMethods && "embedContent" !in supportedGenerationMethods) {
                                return@mapIndexedNotNull null
                            }
                            if ("generateContent" in supportedGenerationMethods) ModelType.CHAT else ModelType.EMBEDDING
                        } else if (hasAnySupportedMethods) {
                            return@mapIndexedNotNull null
                        } else {
                            ModelType.CHAT
                        }

                        val modelId = modelObject["name"]?.jsonPrimitiveOrNull?.contentOrNull
                            ?.substringAfter("/")
                            ?.takeIf { it.isNotBlank() }
                            ?: return@mapIndexedNotNull null
                        val displayName = modelObject["displayName"]?.jsonPrimitiveOrNull?.contentOrNull
                            ?.takeIf { it.isNotBlank() }
                            ?: modelId

                        Model(
                            modelId = modelId,
                            displayName = displayName,
                            type = type,
                        )
                    }
                }
            }
        }

    override suspend fun getBalance(providerSetting: ProviderSetting.Google): String =
        client.runQuotaQuery(
            setting = providerSetting,
            baseUrl = providerSetting.baseUrl,
        )

    override suspend fun getQuota(providerSetting: ProviderSetting.Google): ProviderQuota? =
        if (providerSetting.supportsQuota) {
            ProviderQuota.Balance(getBalance(providerSetting))
        } else {
            null
        }

    override suspend fun generateText(
        providerSetting: ProviderSetting.Google,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult = withContext(Dispatchers.IO) {
        if (providerSetting.usesInteractionsApi()) {
            return@withContext interactionsApi.generateText(providerSetting, messages, params)
        }
        val builtJson = buildCompletionRequestBody(messages, params)
        val initialThinkingLevel = currentGoogleThinkingLevel(builtJson)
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
            withGoogleThinkingLevel(builtJson, cachedThinking.takeIf { it.isNotEmpty() })
        } else {
            builtJson
        }
        val path = if (providerSetting.vertexAI) {
            "publishers/google/models/${params.model.modelId}:generateContent"
        } else {
            "models/${params.model.modelId}:generateContent"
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
                val trace = currentCoroutineContext()[GenerationTrace]
                val request = buildSignedRequest(
                    providerSetting = providerSetting,
                    credential = cred.value,
                    path = path,
                ) { url ->
                    headers(providerSetting.mergeCustomHeaders(params.customHeaders))
                    configureSessionHeaders(url.toString(), params.resolvedSessionId(providerSetting))
                    tagSensitiveIf(params.sensitiveContent)
                    tag(GenerationTrace::class.java, trace)
                    captureTextRequest(params.requestCapture, "Gemini generateContent")
                    post(requestBody)
                    configureReferHeaders(providerSetting.baseUrl)
                }

                var nextRetryBody: JsonObject? = null
                val result: TextGenerationResult? = generationCalls.newCall(request).await().use { response ->
                    if (!response.isSuccessful) {
                        val classification = classifyGoogleHttpError(response)
                        if (response.code == 400) {
                            val nextLevel = nextThinkingLevelFallbackForError(
                                currentLevel = currentGoogleThinkingLevel(currentBody),
                                kind = classification.kind,
                                thinkingFallbacks = thinkingFallbacks,
                                triedOpaqueXhighFallback = triedOpaqueXhighFallback,
                            )
                            if (nextLevel != null) {
                                val downgraded = withGoogleThinkingLevel(currentBody, nextLevel.takeIf { it.isNotEmpty() })
                                if (downgraded != currentBody) {
                                    if (classification.kind == GoogleHttpErrorKind.UNKNOWN) {
                                        triedOpaqueXhighFallback = true
                                    }
                                    thinkingFallbacks++
                                    pendingThinkingSticky = nextLevel
                                    nextRetryBody = downgraded
                                    logger.warn(
                                        "Google generateContent HTTP 400 ({}), retrying with thinkingLevel={}",
                                        classification.kind,
                                        nextLevel.ifEmpty { "omitted" },
                                    )
                                    return@use null
                                }
                            }
                        }
                        throw googleHttpException(response, classification, defaultPrefix = "Google generateContent")
                    }

                    if (pendingThinkingSticky != null && thinkingFallbackKey != null) {
                        stickyThinkingLevelFallbacks[thinkingFallbackKey] = pendingThinkingSticky
                    }

                    val bodyStr = response.body?.string() ?: ""
                    val bodyJson = json.parseToJsonElement(bodyStr).jsonObject

                    val candidates = bodyJson["candidates"]
                    val candidate = candidates?.takeUnless { it is JsonNull }?.jsonArray?.firstOrNull()?.jsonObject
                    val block = (bodyJson["promptFeedback"] as? JsonObject)?.get("blockReason")
                    val (message, reason) = if (candidate == null) {
                        val blockReason = (block as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                        if (candidates is JsonNull) {
                            check(bodyJson["error"].let { it == null || it is JsonNull } &&
                                classifyProviderFinishReason(blockReason) == MessageStopReason.CONTENT_FILTER) {
                                "Google candidates is null without a valid content block"
                            }
                        }
                        UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()) to
                            (blockReason ?: error("No candidates in response"))
                    } else {
                        parseMessage(candidate, block, bodyJson["error"])
                    }
                    val usage = GoogleUsageNormalizer().update(bodyJson["usageMetadata"] as? JsonObject).accumulateUsage()
                    TextGenerationResult(
                        id = Uuid.random().toString(),
                        model = params.model.modelId,
                        message = message,
                        finishReason = reason,
                        usage = usage.snapshot,
                        hasCompleteUsage = usage.hasCompleteUsage,
                    )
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

    override suspend fun streamText(
        providerSetting: ProviderSetting.Google,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> {
        if (providerSetting.usesInteractionsApi()) {
            return interactionsApi.streamText(providerSetting, messages, params)
        }
        val streamedArgumentsKey = "${providerSetting.id}/${params.model.modelId}"
        val forceDisableStreamedArguments = !params.allowStreamedToolArguments ||
            streamedArgumentsKey in stickyStreamedArgumentsSkips
        val streamArguments = providerSetting.vertexAI && providerSetting.streamFunctionCallArguments &&
            !forceDisableStreamedArguments && supportsStreamedFunctionCallArguments(params)
        val builtJson = buildCompletionRequestBody(
            messages,
            params,
            streamFunctionCallArguments = streamArguments,
            stripStreamedToolArguments = providerSetting.vertexAI && forceDisableStreamedArguments,
        )
        val initialThinkingLevel = currentGoogleThinkingLevel(builtJson)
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
            withGoogleThinkingLevel(builtJson, cachedThinking.takeIf { it.isNotEmpty() })
        } else {
            builtJson
        }
        val path = if (providerSetting.vertexAI) {
            "publishers/google/models/${params.model.modelId}:streamGenerateContent"
        } else {
            "models/${params.model.modelId}:streamGenerateContent"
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
                    "Google streamText flow cannot be re-collected after first chunk"
                }
                var thinkingFallbacks = 0
                var triedOpaqueXhighFallback = false
                var triedStreamedArgsFallback = false
                var pendingThinkingSticky: String? = null
                var pendingStreamedArgsSticky = false

                while (true) {
                    val bodyForAttempt = checkNotNull(currentBody)
                    val effectiveStreamArguments = hasStreamFunctionCallArgumentsEnabled(bodyForAttempt)
                    val requestBody = json.streamingJsonObjectBody(bodyForAttempt)
                    val trace = currentCoroutineContext()[GenerationTrace]
                    val request = buildSignedRequest(
                        providerSetting = providerSetting,
                        credential = cred.value,
                        path = path,
                        configureUrl = { it.addQueryParameter("alt", "sse") },
                    ) { url ->
                        headers(providerSetting.mergeCustomHeaders(params.customHeaders))
                        configureSessionHeaders(url.toString(), params.resolvedSessionId(providerSetting))
                        tagSensitiveIf(params.sensitiveContent)
                        tag(GenerationTrace::class.java, trace)
                        captureTextRequest(params.requestCapture, "Gemini generateContent")
                        post(requestBody)
                        configureReferHeaders(providerSetting.baseUrl)
                    }

                    val commitThinking = pendingThinkingSticky
                    val commitStreamedArgs = pendingStreamedArgsSticky
                    try {
                        streamSingleRequest(
                            providerSetting = providerSetting,
                            params = params,
                            request = request,
                            effectiveStreamArguments = effectiveStreamArguments,
                            onAccepted = {
                                if (commitThinking != null && thinkingFallbackKey != null) {
                                    stickyThinkingLevelFallbacks[thinkingFallbackKey] = commitThinking
                                }
                                if (commitStreamedArgs) {
                                    stickyStreamedArgumentsSkips.add(streamedArgumentsKey)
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
                            currentLevel = currentGoogleThinkingLevel(bodyForAttempt),
                            kind = error.kind,
                            thinkingFallbacks = thinkingFallbacks,
                            triedOpaqueXhighFallback = triedOpaqueXhighFallback,
                        )
                        if (nextLevel != null) {
                            val downgraded = withGoogleThinkingLevel(bodyForAttempt, nextLevel.takeIf { it.isNotEmpty() })
                            if (downgraded != bodyForAttempt) {
                                if (error.kind == GoogleHttpErrorKind.UNKNOWN) {
                                    triedOpaqueXhighFallback = true
                                }
                                thinkingFallbacks++
                                pendingThinkingSticky = nextLevel
                                currentBody = downgraded
                                logger.warn(
                                    "Google streamGenerateContent HTTP 400 ({}), retrying with thinkingLevel={}",
                                    error.kind,
                                    nextLevel.ifEmpty { "omitted" },
                                )
                                continue
                            }
                        }

                        val canFallbackStreamedArgs = providerSetting.vertexAI &&
                            effectiveStreamArguments &&
                            !triedStreamedArgsFallback &&
                            (error.kind == GoogleHttpErrorKind.STREAMED_TOOL_ARGUMENTS_UNSUPPORTED ||
                                error.kind == GoogleHttpErrorKind.UNKNOWN)
                        if (canFallbackStreamedArgs) {
                            val stripped = withoutStreamFunctionCallArguments(bodyForAttempt)
                            if (stripped != bodyForAttempt) {
                                triedStreamedArgsFallback = true
                                pendingStreamedArgsSticky = true
                                currentBody = stripped
                                logger.warn(
                                    "Vertex streamGenerateContent HTTP 400 ({}), retrying without streamFunctionCallArguments",
                                    error.kind,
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
        providerSetting: ProviderSetting.Google,
        params: TextGenerationParams,
        request: Request,
        effectiveStreamArguments: Boolean,
        onAccepted: () -> Unit = {},
    ): Flow<StreamChunk> = callbackFlow {
        var receivedEvents = false
        var accepted = false
        val usesVertexStreamedArguments = providerSetting.vertexAI && effectiveStreamArguments
        val responseId = Uuid.random().toString()
        val decoder = GoogleStreamDecoder(responseId, params.model.modelId, vertexAI = providerSetting.vertexAI)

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
                receivedEvents = true
                try {
                    val result = decoder.accept(SseEvent(id = id, event = type, data = data))
                    if (!accepted) {
                        accepted = true
                        onAccepted()
                    }
                    sendChunks(result.chunks)
                    if (result.completed) close()
                } catch (e: Throwable) {
                    logger.error(
                        "Stream event failed: " + ((e as? ToolStreamProtocolException)?.code ?: "decode_error"),
                    )
                    val code = (e as? ToolStreamProtocolException)?.code
                    if (usesVertexStreamedArguments && (decoder.toolCallRejected || code in STREAMED_ARGUMENTS_SHAPE_CODES)) {
                        close(StreamedArgumentsFallbackException("${e.message} ($code)", code = code))
                    } else {
                        close(e)
                    }
                    eventSource.cancel()
                }
            }

            override fun onFailure(
                eventSource: EventSource,
                t: Throwable?,
                response: Response?
            ) {
                if (isClosedForSend) return
                if (!receivedEvents && t == null && response?.code == 400) {
                    val classification = classifyGoogleHttpError(response)
                    val httpException = googleHttpException(response, classification, defaultPrefix = null)
                    close(PreFirstEventHttp400(classification.kind, httpException))
                    return
                }
                // Read at most 4 KiB to classify into controlled summaries; never echo raw upstream bodies.
                val exception = if (t == null && response != null && !response.isSuccessful) {
                    googleHttpException(response, classifyGoogleHttpError(response), defaultPrefix = null)
                } else if (t == null && response != null) {
                    httpFailure(null, response) ?: Exception("Google stream failed: HTTP ${response.code}")
                } else {
                    httpFailure(t, response) ?: Exception("Google stream failed")
                }
                close(exception)
            }

            override fun onClosed(eventSource: EventSource) {
                logger.debug("[onClosed] 连接已关闭")
                try {
                    sendChunks(decoder.onClosed())
                    close()
                } catch (e: Throwable) {
                    val code = (e as? ToolStreamProtocolException)?.code
                    if (usesVertexStreamedArguments && code in STREAMED_ARGUMENTS_SHAPE_CODES) {
                        close(StreamedArgumentsFallbackException("${e.message} ($code)", code = code))
                    } else {
                        close(e)
                    }
                }
            }
        }

        val eventSource = EventSources.createFactory(generationCalls)
                .newEventSource(request, listener)

        awaitClose {
            logger.debug("[awaitClose] 关闭eventSource")
            eventSource.cancel()
        }
        // trySendBlocking + 无界 buffer, 保证 SSE 回调线程不会被背压丢弃 delta (#1295)
    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)

    /** Gemini generateContent 请求体；Antigravity（同模块）在此基础上包装改写。 */
    internal fun buildGenerateContentBody(messages: List<UIMessage>, params: TextGenerationParams): JsonObject =
        buildCompletionRequestBody(messages, params)

    @JvmOverloads
    private fun buildCompletionRequestBody(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        streamFunctionCallArguments: Boolean = false,
        stripStreamedToolArguments: Boolean = false,
    ): JsonObject = buildJsonObject {
        // System message if available
        val systemMessages = messages.splitSystemPrompt().system
        if (systemMessages.isNotEmpty() && !params.model.outputModalities.contains(Modality.IMAGE)) {
            put("systemInstruction", buildJsonObject {
                putJsonArray("parts") {
                    systemMessages.forEach { systemMessage ->
                        add(buildJsonObject {
                            put(
                                "text",
                                systemMessage.parts.filterIsInstance<UIMessagePart.Text>()
                                    .joinToString { it.text })
                        })
                    }
                }
            })
        }

        // Generation config
        put("generationConfig", buildJsonObject {
            if (params.temperature != null) put("temperature", params.temperature)
            if (params.topP != null) put("topP", params.topP)
            if (params.topK != null) put("topK", params.topK)
            if (params.frequencyPenalty != null) put("frequencyPenalty", params.frequencyPenalty)
            if (params.presencePenalty != null) put("presencePenalty", params.presencePenalty)
            if (params.seed != null) put("seed", params.seed)
            if (params.maxTokens != null) put("maxOutputTokens", params.maxTokens)
            if (params.model.outputModalities.contains(Modality.IMAGE)) {
                put("responseModalities", buildJsonArray {
                    add(JsonPrimitive("TEXT"))
                    add(JsonPrimitive("IMAGE"))
                })
            }
            if (params.model.abilities.contains(ModelAbility.REASONING)) {
                put("thinkingConfig", buildJsonObject {
                    put("includeThoughts", true)

                    val isGeminiPro =
                        params.model.modelId.contains(GEMINI_PRO_REGEX)
                    val useThinkingLevel =
                        ModelRegistry.GEMINI_3_SERIES.match(params.model.modelId) ||
                            ModelRegistry.GEMINI_4.match(params.model.modelId)

                    if (useThinkingLevel) {
                        when (params.reasoningLevel) {
                            ReasoningLevel.AUTO -> {} // 自动模式，不设置参数
                            ReasoningLevel.OFF -> put("thinkingLevel", "minimal")
                            ReasoningLevel.LOW -> put("thinkingLevel", "low")
                            ReasoningLevel.MEDIUM -> put("thinkingLevel", "medium")
                            ReasoningLevel.HIGH -> put("thinkingLevel", "high")
                            ReasoningLevel.XHIGH, ReasoningLevel.MAX -> put("thinkingLevel", "xhigh")
                        }
                    } else {
                        when (params.reasoningLevel) {
                            ReasoningLevel.AUTO -> {} // 自动模式，不设置参数
                            ReasoningLevel.OFF -> {
                                if (!isGeminiPro) {
                                    put("thinkingBudget", 0)
                                    put("includeThoughts", false)
                                }
                            }
                            else -> put("thinkingBudget", params.reasoningLevel.budgetTokens)
                        }
                    }
                })
            }
        })

        // Contents (user messages)
        put(
            "contents",
            buildContents(messages)
        )

        // Client function tools and model built-in tools share the same array.
        val useFunctionTools =
            params.tools.isNotEmpty() && params.model.abilities.contains(ModelAbility.TOOL)
        val useBuiltInTools = params.model.tools.any {
            it == BuiltInTools.Search || it == BuiltInTools.UrlContext
        }
        if (useFunctionTools || useBuiltInTools) {
            putJsonArray("tools") {
                if (useFunctionTools) {
                    add(buildJsonObject {
                        putJsonArray("functionDeclarations") {
                            params.tools.forEach { tool ->
                                add(buildJsonObject {
                                    put("name", JsonPrimitive(tool.name))
                                    put("description", JsonPrimitive(tool.description))
                                    put(
                                        key = "parameters",
                                        element = json.encodeToJsonElement(tool.parameters())
                                            .removeElements(
                                                listOf(
                                                    "const",
                                                    "exclusiveMaximum",
                                                    "exclusiveMinimum",
                                                    "format",
                                                    "additionalProperties",
                                                    "enum",
                                                )
                                            )
                                            .withoutPropertyNamesKeyword()
                                    )
                                })
                            }
                        }
                    })
                }
                params.model.tools.forEach { builtInTool ->
                    when (builtInTool) {
                        BuiltInTools.Search -> {
                            add(buildJsonObject {
                                put("googleSearch", buildJsonObject {})
                            })
                        }

                        BuiltInTools.UrlContext -> {
                            add(buildJsonObject {
                                put("urlContext", buildJsonObject {})
                            })
                        }

                        else -> {}
                    }
                }
            }
        }
        val streamArguments = streamFunctionCallArguments && useFunctionTools
        if ((useFunctionTools && useBuiltInTools) || streamArguments) {
            put("toolConfig", buildJsonObject {
                if (useFunctionTools && useBuiltInTools) put("includeServerSideToolInvocations", true)
                if (streamArguments) {
                    put("functionCallingConfig", buildJsonObject { put("streamFunctionCallArguments", true) })
                }
            })
        }

        // Safety Settings
        putJsonArray("safetySettings") {
            add(buildJsonObject {
                put("category", "HARM_CATEGORY_HARASSMENT")
                put("threshold", "OFF")
            })
            add(buildJsonObject {
                put("category", "HARM_CATEGORY_HATE_SPEECH")
                put("threshold", "OFF")
            })
            add(buildJsonObject {
                put("category", "HARM_CATEGORY_SEXUALLY_EXPLICIT")
                put("threshold", "OFF")
            })
            add(buildJsonObject {
                put("category", "HARM_CATEGORY_DANGEROUS_CONTENT")
                put("threshold", "OFF")
            })
            add(buildJsonObject {
                put("category", "HARM_CATEGORY_CIVIC_INTEGRITY")
                put("threshold", "OFF")
            })
        }
    }.mergeCustomBody(params.customBody).let { body ->
        if (stripStreamedToolArguments) withoutStreamFunctionCallArguments(body) else body
    }.also { body ->
        // 工作区禁用工具的最终 wire 保护：检查 tools[].functionDeclarations
        // 与 toolConfig.functionCallingConfig.allowedFunctionNames 的名字，
        // 命中禁用名即抛出 WorkspaceToolPolicyConflictException，不修改 body。
        params.workspaceToolPolicy?.enforceGoogleGenerateContentBody(body)
    }

    private fun hasStreamFunctionCallArgumentsEnabled(body: JsonObject): Boolean {
        val toolConfig = body["toolConfig"] as? JsonObject
        val functionConfig = toolConfig?.get("functionCallingConfig") as? JsonObject
        return functionConfig?.get("streamFunctionCallArguments") == JsonPrimitive(true)
    }

    private fun withoutStreamFunctionCallArguments(body: JsonObject): JsonObject {
        val toolConfig = body["toolConfig"] as? JsonObject ?: return body
        val functionConfig = toolConfig["functionCallingConfig"] as? JsonObject ?: return body
        if ("streamFunctionCallArguments" !in functionConfig) return body

        val remainingFunctionConfig = functionConfig - "streamFunctionCallArguments"
        val remainingToolConfig = if (remainingFunctionConfig.isEmpty()) {
            toolConfig - "functionCallingConfig"
        } else {
            toolConfig + ("functionCallingConfig" to JsonObject(remainingFunctionConfig))
        }
        return JsonObject(
            if (remainingToolConfig.isEmpty()) body - "toolConfig"
            else body + ("toolConfig" to JsonObject(remainingToolConfig))
        )
    }

    private fun commonRoleToGoogleRole(role: MessageRole): String {
        return when (role) {
            MessageRole.USER -> "user"
            MessageRole.SYSTEM -> "system"
            MessageRole.ASSISTANT -> "model"
            MessageRole.TOOL -> "user" // google api中, tool结果是用户role发送的
        }
    }

    private fun googleRoleToCommonRole(role: String?): MessageRole {
        return when (role?.trim()?.lowercase()) {
            "user" -> MessageRole.USER
            "system" -> MessageRole.SYSTEM
            "model", "assistant" -> MessageRole.ASSISTANT
            else -> MessageRole.ASSISTANT
        }
    }

    private fun parseMessage(
        message: JsonObject,
        block: JsonElement?,
        upstreamError: JsonElement?,
    ): Pair<UIMessage, String?> {
        val role = googleRoleToCommonRole(message["role"]?.jsonPrimitiveOrNull?.contentOrNull)
        val content = message["content"]?.jsonObject ?: error("No content")
        val grounding = message["groundingMetadata"]?.jsonObject
        var reason = message["finishReason"]?.jsonPrimitive?.contentOrNull
        val parts = if (content["parts"] is JsonNull || grounding?.get("groundingChunks") is JsonNull) {
            check(upstreamError == null || upstreamError is JsonNull) { "Google reported a generation error" }
            val recovery = GoogleArrayRecovery()
            val recovered = recovery.readParts(content, grounding)
            reason?.takeIf { it.isNotBlank() }?.let(recovery::observeFinish)
            if (block != null && block !is JsonNull) {
                check(block is JsonPrimitive && block.isString &&
                    classifyProviderFinishReason(block.content) == MessageStopReason.CONTENT_FILTER) {
                    "Invalid Google promptFeedback.blockReason"
                }
                recovery.observeFinish(block.content)
            }
            reason = recovery.finish(reason)
            if (classifyProviderFinishReason(reason) == MessageStopReason.CONTENT_FILTER) {
                return UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()) to reason
            }
            recovered.orEmpty().forEachIndexed { index, item ->
                val part = item.jsonObject
                val value = part["text"] ?: (part["inlineData"] as? JsonObject)?.get("data")
                check(value == null || value is JsonPrimitive && value.isString) {
                    "Invalid Google candidates[0].content.parts[$index] payload"
                }
            }
            recovered
        } else {
            content["parts"]?.jsonArray
        }
        return UIMessage(
            role = role,
            parts = parseMessageParts(parts),
            annotations = parseSearchGroundingMetadata(grounding),
        ) to reason
    }

    private fun parseSearchGroundingMetadata(jsonObject: JsonObject?): List<UIMessageAnnotation> {
        val groundingChunks = jsonObject?.get("groundingChunks")?.takeUnless { it is JsonNull }?.jsonArray ?: return emptyList()
        return groundingChunks.mapNotNull { chunk ->
            val web = chunk.jsonObject["web"]?.jsonObject ?: return@mapNotNull null
            val uri = web["uri"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val title = web["title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            UIMessageAnnotation.UrlCitation(
                title = title,
                url = uri
            )
        }
    }

    private fun parseMessageParts(parts: JsonArray?): List<UIMessagePart> = buildList {
        parts.orEmpty().forEachIndexed { index, element ->
            val part = parseMessagePart(element.jsonObject, index)
            if (part !is UIMessagePart.ServerTool) {
                add(part)
                return@forEachIndexed
            }

            val existingIndex = indexOfFirst {
                it is UIMessagePart.ServerTool && it.toolCallId == part.toolCallId
            }
            if (existingIndex < 0) {
                add(part)
            } else {
                val existing = get(existingIndex) as UIMessagePart.ServerTool
                set(
                    existingIndex, existing.copy(
                        toolName = part.toolName.ifBlank { existing.toolName },
                        input = part.input ?: existing.input,
                        output = part.output ?: existing.output,
                        status = if (part.isFinished) part.status else existing.status,
                        metadata = mergeGoogleMetadata(existing.metadata, part.metadata),
                    )
                )
            }
        }
    }

    private fun parseMessagePart(jsonObject: JsonObject, index: Int): UIMessagePart {
        return when {
            jsonObject.containsKey("text") -> {
                val thought = jsonObject["thought"]?.jsonPrimitive?.booleanOrNull ?: false
                val text = jsonObject["text"]?.jsonPrimitive?.content ?: ""
                if (thought) UIMessagePart.Reasoning(
                    reasoning = text,
                    createdAt = Clock.System.now(),
                    finishedAt = null,
                    metadata = jsonObject.toGoogleThoughtMetadata(),
                ) else UIMessagePart.Text(
                    text = text,
                    metadata = jsonObject.toGoogleThoughtMetadata(),
                )
            }

            // Signature-only part (Gemini 4 built-in search state), see GoogleStreamDecoder.parsePart.
            jsonObject.keys == setOf("thoughtSignature") -> UIMessagePart.Reasoning(
                reasoning = "",
                createdAt = Clock.System.now(),
                finishedAt = null,
                metadata = jsonObject.toGoogleThoughtMetadata(),
            )

            jsonObject.containsKey("functionCall") -> {
                val functionCall = jsonObject["functionCall"]!!.jsonObject
                val toolCallId = functionCall["id"]?.jsonPrimitive?.contentOrNull
                    ?: Uuid.random().toString()
                UIMessagePart.Tool(
                    toolCallId = toolCallId,
                    toolName = functionCall["name"]!!.jsonPrimitive.content,
                    input = json.encodeToString(functionCall["args"]),
                    output = emptyList(),
                    metadata = GoogleThoughtMetadata(
                        thoughtSignature = jsonObject["thoughtSignature"]?.jsonPrimitive?.contentOrNull,
                    ).toMetadata()
                )
            }

            jsonObject.containsKey("toolCall") -> {
                val toolCall = jsonObject["toolCall"]!!.jsonObject
                UIMessagePart.ServerTool(
                    toolCallId = toolCall["id"]?.jsonPrimitive?.contentOrNull
                        ?: Uuid.random().toString(),
                    toolName = toolCall["toolType"]?.jsonPrimitive?.contentOrNull ?: "",
                    input = toolCall["args"],
                    status = ServerToolStatus.IN_PROGRESS,
                    metadata = ServerToolMetadata(
                        protocol = ServerToolProtocol.GOOGLE_GENERATE_CONTENT,
                        call = jsonObject,
                        callIndex = index,
                    ).toMetadata(),
                )
            }

            jsonObject.containsKey("toolResponse") -> {
                val toolResponse = jsonObject["toolResponse"]!!.jsonObject
                UIMessagePart.ServerTool(
                    toolCallId = toolResponse["id"]?.jsonPrimitive?.contentOrNull
                        ?: Uuid.random().toString(),
                    toolName = toolResponse["toolType"]?.jsonPrimitive?.contentOrNull ?: "",
                    output = toolResponse["response"],
                    status = ServerToolStatus.COMPLETED,
                    metadata = ServerToolMetadata(
                        protocol = ServerToolProtocol.GOOGLE_GENERATE_CONTENT,
                        result = jsonObject,
                        resultIndex = index,
                    ).toMetadata(),
                )
            }

            jsonObject.containsKey("inlineData") -> {
                val inlineData = jsonObject["inlineData"]!!.jsonObject
                val mime = inlineData["mimeType"]?.jsonPrimitive?.content ?: "image/png"
                val data = inlineData["data"]?.jsonPrimitive?.content ?: ""
                val thought = jsonObject["thought"]?.jsonPrimitive?.booleanOrNull ?: false
                val thoughtSignature = jsonObject["thoughtSignature"]?.jsonPrimitive?.contentOrNull
                require(mime.startsWith("image/")) {
                    "Only image mime type is supported"
                }
                // 如果是思考过程中的草稿图，直接忽略
                if (thought) {
                    return UIMessagePart.Reasoning(
                        reasoning = "[Draft Image]\n",
                        createdAt = Clock.System.now(),
                        finishedAt = null
                    )
                }
                UIMessagePart.Image(
                    url = "data:$mime;base64,$data",
                    metadata = GoogleThoughtMetadata(thoughtSignature = thoughtSignature)
                        .takeIf { thoughtSignature != null }
                        ?.toMetadata()
                )
            }

            else -> error("Unknown Google message part type")
        }
    }

    private fun buildContents(messages: List<UIMessage>): JsonArray {
        val sendable = messages.splitSystemPrompt().conversation.filter { it.isValidToUpload() }.fitImages(ImageLimits.GOOGLE)
        val built = mutableListOf<JsonObject>()
        if (sendable.firstOrNull()?.role == MessageRole.ASSISTANT) {
            built.addUserMessage(UIMessage.user(LEADING_USER_PLACEHOLDER))
        }
        sendable
            .forEach { message ->
                if (message.role == MessageRole.ASSISTANT) {
                    built.addModelMessage(message)
                } else {
                    built.addUserMessage(message)
                }
            }
        return JsonArray(built)
    }

    private fun MutableList<JsonObject>.addModelMessage(message: UIMessage) {
        val groups = groupPartsByToolBoundary(message.parts)
        val partsBuffer = mutableListOf<JsonObject>()

        for (group in groups) {
            when (group) {
                is PartGroup.Content -> {
                    group.parts.flatMap { it.toGoogleParts() }.forEach { partsBuffer.add(it) }
                }

                is PartGroup.Tools -> {
                    // 添加 functionCall 到 parts 缓冲
                    group.tools.forEach { partsBuffer.add(it.toFunctionCallPart()) }

                    // 输出 model 消息
                    add(buildJsonObject {
                        put("role", "model")
                        putJsonArray("parts") { partsBuffer.forEach { add(it) } }
                    })
                    partsBuffer.clear()

                    // 紧跟 functionResponse
                    add(buildJsonObject {
                        put("role", "user")
                        putJsonArray("parts") {
                            group.tools.forEach { add(it.toFunctionResponsePart()) }
                        }
                    })
                }
            }
        }

        // 输出剩余内容
        if (partsBuffer.isNotEmpty()) {
            add(buildJsonObject {
                put("role", "model")
                putJsonArray("parts") { partsBuffer.forEach { add(it) } }
            })
        }
    }

    private fun MutableList<JsonObject>.addUserMessage(message: UIMessage) {
        val role = commonRoleToGoogleRole(message.role)
        val parts = message.parts.flatMap { it.toGoogleParts() }
        if (parts.isEmpty()) return
        val last = lastOrNull()
        if (role == "user" && last?.get("role")?.jsonPrimitive?.contentOrNull == "user") {
            val prevParts = last["parts"]?.jsonArray.orEmpty()
            this[lastIndex] = JsonObject(
                last + mapOf("parts" to JsonArray(prevParts + parts))
            )
            return
        }
        add(buildJsonObject {
            put("role", role)
            putJsonArray("parts") {
                parts.forEach { add(it) }
            }
        })
    }

    private fun UIMessagePart.toGoogleParts(): List<JsonObject> = when (this) {
        is UIMessagePart.ServerTool -> toGoogleServerToolParts()
        else -> listOfNotNull(toGooglePart())
    }

    private fun UIMessagePart.toGooglePart(): JsonObject? = when (this) {
        is UIMessagePart.Text -> {
            val thoughtSignature = metadataAs<GoogleThoughtMetadata>()?.thoughtSignature
            buildJsonObject {
                put("text", text)
                thoughtSignature?.let { put("thoughtSignature", it) }
            }
        }

        is UIMessagePart.Reasoning -> {
            val thoughtSignature = metadataAs<GoogleThoughtMetadata>()?.thoughtSignature
            buildJsonObject {
                put("text", reasoning)
                put("thought", true)
                thoughtSignature?.let { put("thoughtSignature", it) }
            }
        }

        is UIMessagePart.Image -> {
            encodeBase64(false).getOrNull()?.let { encoded ->
                buildJsonObject {
                    put("inlineData", buildJsonObject {
                        put("mimeType", encoded.mimeType)
                        put("data", encoded.base64)
                    })
                    metadataAs<GoogleThoughtMetadata>()?.thoughtSignature?.let {
                        put("thoughtSignature", it)
                    }
                }
            }
        }

        is UIMessagePart.Video -> {
            encodeBase64(false).getOrNull()?.let { base64Data ->
                buildJsonObject {
                    put("inlineData", buildJsonObject {
                        put("mimeType", "video/mp4")
                        put("data", base64Data)
                    })
                }
            }
        }

        is UIMessagePart.Audio -> {
            encodeBase64(false).getOrNull()?.let { base64Data ->
                buildJsonObject {
                    put("inlineData", buildJsonObject {
                        put("mimeType", "audio/mp3")
                        put("data", base64Data)
                    })
                }
            }
        }

        else -> null
    }

    private fun UIMessagePart.Tool.toFunctionCallPart() = buildJsonObject {
        put("functionCall", buildJsonObject {
            put("name", toolName)
            put("args", inputAsJson())
            put("id", toolCallId)
        })
        metadataAs<GoogleThoughtMetadata>()?.thoughtSignature?.let {
            put("thoughtSignature", it)
        }
    }

    private fun UIMessagePart.Tool.toFunctionResponsePart() = buildJsonObject {
            put("functionResponse", buildJsonObject {
                put("name", toolName)
                put("id", toolCallId)

                // 1. 拆分出纯文本部分
                val textParts = output.filterIsInstance<UIMessagePart.Text>()
                
                // 2. 提取所有的多模态(图片/视频/音频)，并直接转为 Google 要求的格式
                // 过滤出最终包含 inlineData 的数据块
                val mediaGoogleParts = output
                    .filter { it !is UIMessagePart.Text }
                    .mapNotNull { it.toGooglePart() }
                    .filter { it.containsKey("inlineData") } 

                // 3. 构建给模型看的结构化 response 节点
                put("response", buildJsonObject {
                    // 处理文本结果
                    if (textParts.isNotEmpty()) {
                        put(
                            "result", 
                            textParts.joinToString("\n") { it.text }
                        )
                    } else if (mediaGoogleParts.isEmpty()) {
                        // 如果工具啥都没返回，给个兜底成功状态
                        put("result", " ")
                    }

                    // 处理媒体数据（图片、音频、视频），打上 $ref 标签
                    mediaGoogleParts.forEachIndexed { index, _ ->
                        val refName = "media_ref_$index"
                        put(refName, buildJsonObject {
                            put("\$ref", refName)
                        })
                    }
                })

                // 4. 将真实的 Base64 多媒体数据挂载到 parts 中，并建立指针绑定
                if (mediaGoogleParts.isNotEmpty()) {
                    putJsonArray("parts") {
                        mediaGoogleParts.forEachIndexed { index, googlePart ->
                            val refName = "media_ref_$index"
                            val inlineData = googlePart["inlineData"]!!.jsonObject

                            add(buildJsonObject {
                                // 重新组装 inlineData，并在内部注入 displayName
                                put("inlineData", buildJsonObject {
                                    // 复制原有的 mimeType 和 data
                                    inlineData.forEach { (k, v) -> put(k, v) }
                                    // 添加能够让 $ref 认出它的唯一名称
                                    put("displayName", refName)
                                })
                                
                                // 保留可能存在的其他字段
                                googlePart.forEach { (k, v) ->
                                    if (k != "inlineData") put(k, v)
                                }
                            })
                        }
                    }
                }
            })
        }

    private fun UIMessagePart.ServerTool.toGoogleServerToolParts(): List<JsonObject> {
        val metadata = metadataAs<ServerToolMetadata>()
        val protocol = metadata?.protocol
        if (protocol != null && protocol != ServerToolProtocol.GOOGLE_GENERATE_CONTENT) {
            return emptyList()
        }

        return buildList {
            metadata?.call?.let(::add)
            metadata?.result?.let(::add)
        }
    }

    private fun JsonObject.toGoogleThoughtMetadata() =
        this["thoughtSignature"]?.jsonPrimitive?.contentOrNull?.let {
            GoogleThoughtMetadata(thoughtSignature = it).toMetadata()
        }

    private fun mergeGoogleMetadata(first: JsonObject?, second: JsonObject?): JsonObject? = when {
        first == null -> second
        second == null -> first
        else -> JsonObject(first + second)
    }
}

/** Vertex streams function-call arguments for Gemini 3 and later, except the Flash-Lite models. */
// Vertex rejects the field next to built-in tools: "Streaming function call arguments is not
// supported with Built-in tools." (HTTP 400, gemini-4-argon, 2026-11-12).
private fun supportsStreamedFunctionCallArguments(params: TextGenerationParams): Boolean {
    val modelId = params.model.modelId
    return params.tools.isNotEmpty() && params.model.abilities.contains(ModelAbility.TOOL) &&
        (ModelRegistry.GEMINI_3_SERIES.match(modelId) || ModelRegistry.GEMINI_4.match(modelId)) &&
        !modelId.contains("lite", ignoreCase = true) &&
        params.model.tools.none { it == BuiltInTools.Search || it == BuiltInTools.UrlContext }
}

/**
 * Streamed-argument shape anomalies, plus a server-rejected tool call (decoder.toolCallRejected), are
 * retried without streamed arguments. Output-limit stops (MAX_TOKENS) and disconnects are not: a classic
 * retry would hit the same limit.
 */
private val STREAMED_ARGUMENTS_SHAPE_CODES = setOf(
    "google_unsupported_partial_args",
    "google_orphan_partial_args",
    "google_interleaved_tool_call",
    "google_duplicate_partial_args",
    // STOP arrived without the closing functionCall:{} (seen in the field, not reproduced)
    UNTERMINATED_STREAMED_ARGS_CODE,
)

/** An IOException so the generation loop's network retry restarts the attempt without streamed arguments. */
class StreamedArgumentsFallbackException(
    message: String,
    val code: String? = null,
) : IOException("Vertex streamed tool arguments failed, retrying without them: $message")

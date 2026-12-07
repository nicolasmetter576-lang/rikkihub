package me.rerere.ai.provider.providers.deepseek

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.CredentialRotationStrategy
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.accumulateUsage
import me.rerere.ai.provider.displayLabel
import me.rerere.ai.provider.effectiveApiKeyEntries
import me.rerere.ai.provider.legacyApiKeyId
import me.rerere.ai.provider.providers.openai.parseChatCompletionsUsage
import me.rerere.ai.provider.rotationStrategyOrDefault
import me.rerere.ai.provider.splitLegacyApiKeys
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.util.CredentialLogTag
import me.rerere.ai.util.CredentialPool
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.PooledCredential
import me.rerere.ai.util.json
import me.rerere.ai.util.parseRetryAfterMillis
import me.rerere.ai.util.tagSensitiveIf
import me.rerere.common.http.await
import me.rerere.common.http.jsonArrayOrNull
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.jsonPrimitiveOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

const val DEEPSEEK_OFFICIAL_HOST = "api.deepseek.com"
const val DEEPSEEK_TITLE_DEFAULT_MODEL = "deepseek-flash"
const val DEEPSEEK_TITLE_BUILTIN_PROVIDER_ID = "builtin:deepseek-title"
const val DEEPSEEK_BETA_CHAT_COMPLETIONS_URL = "https://api.deepseek.com/beta/chat/completions"
const val DEEPSEEK_OFFICIAL_CHAT_COMPLETIONS_URL = "https://api.deepseek.com/chat/completions"

val DEEPSEEK_NATIVE_TITLE_MODELS: Set<String> = setOf(
    "deepseek-flash",
    "deepseek-v4-flash",
    "deepseek-v4-flash-vision-exp",
)

internal val DEEPSEEK_CHAT_COMPLETIONS_PATHS: Set<String> = setOf(
    "/chat/completions",
    "/v1/chat/completions",
)

internal val DEEPSEEK_RESPONSES_PATHS: Set<String> = setOf(
    "/responses",
    "/v1/responses",
)

internal val DEEPSEEK_ANTHROPIC_MESSAGES_PATHS: Set<String> = setOf(
    "/anthropic/v1/messages",
)

private val TITLE_REJECTION_PHRASES = listOf(
    "unavailable",
    "unsupported",
    "not supported",
    "unknown",
    "unrecognized",
    "invalid",
    "unexpected",
    "not allowed",
    "extra",
    "deepseek-flash",
)

/** 严格判断是否为官方 DeepSeek HTTPS 域名（不接受第三方中转或非 443 端口）。 */
fun isDeepSeekOfficialHost(baseUrl: String): Boolean {
    val parsed = baseUrl.toHttpUrlOrNull() ?: return false
    return parsed.scheme.equals("https", ignoreCase = true) &&
        parsed.host.equals(DEEPSEEK_OFFICIAL_HOST, ignoreCase = true) &&
        parsed.port == 443
}

/** 严格校验最终请求 URL 是否指向官方 DeepSeek 且路径落在允许的协议端点上。 */
fun isDeepSeekOfficialEndpoint(requestUrl: String, allowedPaths: Set<String>): Boolean {
    val parsed = requestUrl.toHttpUrlOrNull() ?: return false
    return parsed.scheme.equals("https", ignoreCase = true) &&
        parsed.host.equals(DEEPSEEK_OFFICIAL_HOST, ignoreCase = true) &&
        parsed.port == 443 &&
        parsed.encodedPath in allowedPaths
}

/** 精确匹配支持会话标题的 DeepSeek 模型 ID（不 trim、不忽略大小写、严格排除 deepseek-v4-pro）。 */
fun isDeepSeekNativeTitleModelId(modelId: String?): Boolean =
    modelId != null && modelId in DEEPSEEK_NATIVE_TITLE_MODELS

/**
 * 供上层判定本次请求在最终落线时是否会由适配器自动注入 `"title": {"enabled": true}`。
 * 与三个协议适配器内部的最终 JSON 判定保持同源语义：按实际 URL、最终模型名（含 customBody 覆盖）
 * 以及用户是否已手写 `title` 字段共同决定。
 */
fun willInjectDeepSeekNativeTitle(
    providerSetting: ProviderSetting,
    params: TextGenerationParams,
): Boolean {
    if (!params.requestConversationTitle) return false
    val (requestUrl, allowedPaths) = when (providerSetting) {
        is ProviderSetting.OpenAI -> if (providerSetting.useResponseApi) {
            "${providerSetting.baseUrl}${providerSetting.responsesPath}" to DEEPSEEK_RESPONSES_PATHS
        } else {
            "${providerSetting.baseUrl}${providerSetting.chatCompletionsPath}" to DEEPSEEK_CHAT_COMPLETIONS_PATHS
        }
        is ProviderSetting.Claude -> "${providerSetting.baseUrl}/messages" to DEEPSEEK_ANTHROPIC_MESSAGES_PATHS
        else -> return false
    }
    if (!isDeepSeekOfficialEndpoint(requestUrl, allowedPaths)) return false
    if (params.customBody.any { it.key == "title" }) return false
    val overriddenModel = params.customBody.lastOrNull { it.key == "model" }?.value
    val effectiveModelId = if (overriddenModel != null) {
        (overriddenModel as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    } else {
        params.model.modelId
    }
    return isDeepSeekNativeTitleModelId(effectiveModelId)
}

/**
 * 在 mergeCustomBody 之后的最终请求体上按需补入 `"title": {"enabled": true}`。
 * 用户已通过 customBody 写入任何 `title` 值（含 false / null / 对象）时一律原样保留。
 */
internal fun applyDeepSeekNativeTitleIfEligible(
    requestUrl: String,
    allowedPaths: Set<String>,
    body: JsonObject,
    requestConversationTitle: Boolean,
): Pair<JsonObject, Boolean> {
    if (!requestConversationTitle) return body to false
    if (!isDeepSeekOfficialEndpoint(requestUrl, allowedPaths)) return body to false
    if ("title" in body) return body to false
    val modelId = body["model"]?.jsonPrimitiveOrNull?.takeIf { it.isString }?.contentOrNull
    if (!isDeepSeekNativeTitleModelId(modelId)) return body to false
    val updated = JsonObject(
        body + ("title" to buildJsonObject { put("enabled", true) })
    )
    return updated to true
}

internal fun stripAutoInjectedDeepSeekTitle(body: JsonObject): JsonObject =
    JsonObject(body.filterKeys { it != "title" })

/** 只接受非空 JSON 字符串作为标题，忽略其他类型以防网关扩展字段污染。 */
internal fun extractJsonTitleString(element: JsonElement?): String? =
    (element as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

/** 仅当服务端以 400 明确拒绝自动注入的 `title` 参数时返回 true，普通 400 不触发重发。 */
internal fun isRejectedAutoInjectedTitleError(error: Throwable): Boolean {
    val chain = generateSequence(error) { it.cause }.take(8).toList()
    val http400 = chain.any { it is HttpException && it.statusCode == 400 }
    if (!http400) return false
    return chain.any { cause ->
        val text = cause.message?.lowercase() ?: return@any false
        "title" in text && TITLE_REJECTION_PHRASES.any { it in text }
    }
}

internal suspend fun <T> executeWithDeepSeekTitleFallback(
    autoTitleInjected: Boolean,
    primary: suspend () -> T,
    fallbackWithoutTitle: suspend () -> T,
): T {
    if (!autoTitleInjected) return primary()
    return try {
        primary()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Throwable) {
        if (isRejectedAutoInjectedTitleError(error)) {
            fallbackWithoutTitle()
        } else {
            throw error
        }
    }
}

internal fun streamWithDeepSeekTitleFallback(
    autoTitleInjected: Boolean,
    primary: () -> Flow<StreamChunk>,
    fallbackWithoutTitle: () -> Flow<StreamChunk>,
): Flow<StreamChunk> {
    if (!autoTitleInjected) return primary()
    return flow {
        var emittedAny = false
        emitAll(
            primary()
                .onEach { emittedAny = true }
                .catch { error ->
                    if (error is CancellationException) throw error
                    if (!emittedAny && isRejectedAutoInjectedTitleError(error)) {
                        emitAll(fallbackWithoutTitle())
                    } else {
                        throw error
                    }
                }
        )
    }
}

data class DeepSeekTitleMessage(
    val role: MessageRole,
    val text: String,
)

data class DeepSeekTitleUsageRecord(
    val usage: TokenUsage,
    val credentialId: String?,
    val displayLabel: String?,
)

data class DeepSeekTitleOutcome(
    val title: String?,
    val usages: List<DeepSeekTitleUsageRecord>,
    val failure: Throwable? = null,
    val isCredentialOrBillingFailure: Boolean = false,
)

sealed interface DeepSeekTitleCredentialSource {
    data class DedicatedKey(val rawApiKey: String) : DeepSeekTitleCredentialSource
    data class BorrowedProvider(val provider: ProviderSetting) : DeepSeekTitleCredentialSource
}

/**
 * 方案一专用传输客户端：复用应用主 [OkHttpClient]（代理、TLS、日志脱敏）与 [CredentialPool]，
 * 优先走官方 `/beta/chat/completions`（带助手回复前缀续写），失败或无标题时降级到正式
 * `/chat/completions`（纯用户消息），每次可计费调用前允许上层执行消费上限守卫。
 */
class DeepSeekTitleClient(
    client: OkHttpClient,
    private val credentialPool: CredentialPool,
    private val betaUrl: String = DEEPSEEK_BETA_CHAT_COMPLETIONS_URL,
    private val officialUrl: String = DEEPSEEK_OFFICIAL_CHAT_COMPLETIONS_URL,
) {
    private val titleClient: OkHttpClient = client.newBuilder()
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    suspend fun generateTitle(
        messages: List<DeepSeekTitleMessage>,
        credentialSource: DeepSeekTitleCredentialSource,
        beforeBillableCall: () -> Unit = {},
    ): DeepSeekTitleOutcome = withContext(Dispatchers.IO) {
        val normalized = normalizeConversationMessages(messages)
        if (normalized.isEmpty()) {
            return@withContext DeepSeekTitleOutcome(title = null, usages = emptyList())
        }

        val resolvedCreds = resolveCredentials(credentialSource)
            ?: return@withContext DeepSeekTitleOutcome(
                title = null,
                usages = emptyList(),
                failure = IllegalStateException("No enabled DeepSeek API key configured"),
                isCredentialOrBillingFailure = true,
            )

        val usages = mutableListOf<DeepSeekTitleUsageRecord>()
        var lastError: Throwable? = null

        val useBetaPrefix = normalized.last().role == MessageRole.ASSISTANT
        if (useBetaPrefix) {
            val betaBody = buildBetaPrefixRequestBody(normalized)
            try {
                val (title, usage) = executeCall(
                    url = betaUrl,
                    body = betaBody,
                    creds = resolvedCreds,
                    beforeBillableCall = beforeBillableCall,
                )
                if (usage != null) usages.add(usage)
                if (title != null) {
                    return@withContext DeepSeekTitleOutcome(title = title, usages = usages)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                lastError = error
                if (isTerminalCredentialOrBillingError(error)) {
                    return@withContext DeepSeekTitleOutcome(
                        title = null,
                        usages = usages,
                        failure = error,
                        isCredentialOrBillingFailure = true,
                    )
                }
            }
        }

        val mergedUserText = normalized
            .filter { it.role == MessageRole.USER }
            .joinToString("\n\n") { it.text }
            .trim()
        if (mergedUserText.isEmpty()) {
            return@withContext DeepSeekTitleOutcome(
                title = null,
                usages = usages,
                failure = lastError,
            )
        }

        val officialBody = buildOfficialUserOnlyRequestBody(mergedUserText)
        try {
            val (title, usage) = executeCall(
                url = officialUrl,
                body = officialBody,
                creds = resolvedCreds,
                beforeBillableCall = beforeBillableCall,
            )
            if (usage != null) usages.add(usage)
            DeepSeekTitleOutcome(
                title = title,
                usages = usages,
                failure = if (title == null) lastError else null,
            )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            DeepSeekTitleOutcome(
                title = null,
                usages = usages,
                failure = error,
                isCredentialOrBillingFailure = isTerminalCredentialOrBillingError(error),
            )
        }
    }

    private suspend fun executeCall(
        url: String,
        body: JsonObject,
        creds: ResolvedCredentials,
        beforeBillableCall: () -> Unit,
    ): Pair<String?, DeepSeekTitleUsageRecord?> {
        beforeBillableCall()
        val requestBodyBytes = json.encodeToString(JsonObject.serializer(), body)
            .toRequestBody(JSON_MEDIA_TYPE)
        return credentialPool.executeWithFailover(
            providerId = creds.poolProviderId,
            modelId = DEEPSEEK_TITLE_DEFAULT_MODEL,
            candidates = creds.candidates,
            strategy = creds.strategy,
        ) { cred ->
            val request = Request.Builder()
                .url(url)
                .post(requestBodyBytes)
                .addHeader("Authorization", "Bearer ${cred.value}")
                .apply {
                    if (cred.displayLabel.isNotBlank()) {
                        tag(CredentialLogTag::class.java, CredentialLogTag(cred.displayLabel))
                    }
                }
                .tagSensitiveIf(true)
                .build()

            titleClient.newCall(request).await().use { response ->
                val rawBody = response.body.string()
                if (!response.isSuccessful) {
                    throw HttpException(
                        "DeepSeek title request failed: HTTP ${response.code} ${rawBody.take(300)}",
                        statusCode = response.code,
                        retryAfterMillis = parseRetryAfterMillis(response.header("Retry-After")),
                    )
                }
                val parsed = json.parseToJsonElement(rawBody).jsonObject
                val usage = parseChatCompletionsUsage(parsed["usage"] as? JsonObject)
                    .accumulateUsage()
                    .snapshot
                    ?.let {
                        DeepSeekTitleUsageRecord(
                            usage = it,
                            credentialId = cred.id,
                            displayLabel = cred.displayLabel.ifBlank { null },
                        )
                    }
                val title = extractJsonTitleString(
                    parsed["choices"]?.jsonArrayOrNull?.firstOrNull()?.jsonObjectOrNull
                        ?.get("message")?.jsonObjectOrNull?.get("title")
                )
                title to usage
            }
        }
    }

    private data class ResolvedCredentials(
        val poolProviderId: String,
        val candidates: List<PooledCredential<String>>,
        val strategy: CredentialRotationStrategy,
    )

    private fun resolveCredentials(source: DeepSeekTitleCredentialSource): ResolvedCredentials? =
        when (source) {
            is DeepSeekTitleCredentialSource.DedicatedKey -> {
                val keys = splitLegacyApiKeys(source.rawApiKey)
                if (keys.isEmpty()) {
                    null
                } else {
                    ResolvedCredentials(
                        poolProviderId = DEEPSEEK_TITLE_BUILTIN_PROVIDER_ID,
                        candidates = keys.mapIndexed { index, key ->
                            val entryId = legacyApiKeyId(key)
                            PooledCredential(
                                id = entryId,
                                displayLabel = me.rerere.ai.provider.ApiKeyEntry(id = entryId, key = key)
                                    .displayLabel(index),
                                value = key,
                            )
                        },
                        strategy = CredentialRotationStrategy.ROUND_ROBIN,
                    )
                }
            }

            is DeepSeekTitleCredentialSource.BorrowedProvider -> {
                val candidates = source.provider.effectiveApiKeyEntries().mapIndexedNotNull { index, entry ->
                    if (!entry.enabled || entry.key.isBlank()) return@mapIndexedNotNull null
                    PooledCredential(
                        id = entry.id,
                        displayLabel = entry.displayLabel(index),
                        value = entry.key,
                    )
                }
                if (candidates.isEmpty()) {
                    null
                } else {
                    ResolvedCredentials(
                        poolProviderId = source.provider.id.toString(),
                        candidates = candidates,
                        strategy = source.provider.rotationStrategyOrDefault(),
                    )
                }
            }
        }

    companion object {
        private const val CALL_TIMEOUT_SECONDS = 20L
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()

        /**
         * 归一化消息序列：只保留非空 USER/ASSISTANT，丢弃开头无前文的 ASSISTANT（如酒馆开场白），
         * 合并相邻同角色消息，确保严格交替且以 USER 开头。
         */
        fun normalizeConversationMessages(
            messages: List<DeepSeekTitleMessage>,
        ): List<DeepSeekTitleMessage> {
            val cleaned = messages.mapNotNull { msg ->
                if (msg.role != MessageRole.USER && msg.role != MessageRole.ASSISTANT) return@mapNotNull null
                val text = msg.text.trim()
                if (text.isEmpty()) null else DeepSeekTitleMessage(msg.role, text)
            }.dropWhile { it.role != MessageRole.USER }

            if (cleaned.isEmpty()) return emptyList()
            val merged = ArrayList<DeepSeekTitleMessage>(cleaned.size)
            for (msg in cleaned) {
                val prev = merged.lastOrNull()
                if (prev != null && prev.role == msg.role) {
                    merged[merged.lastIndex] = prev.copy(text = "${prev.text}\n\n${msg.text}")
                } else {
                    merged.add(msg)
                }
            }
            return merged
        }

        internal fun buildBetaPrefixRequestBody(messages: List<DeepSeekTitleMessage>): JsonObject =
            buildJsonObject {
                put("model", DEEPSEEK_TITLE_DEFAULT_MODEL)
                put("thinking", buildJsonObject { put("type", "disabled") })
                put("max_tokens", 1)
                put("title", buildJsonObject { put("enabled", true) })
                put("messages", buildJsonArray {
                    messages.forEachIndexed { index, msg ->
                        add(buildJsonObject {
                            put("role", if (msg.role == MessageRole.USER) "user" else "assistant")
                            put("content", msg.text)
                            if (index == messages.lastIndex && msg.role == MessageRole.ASSISTANT) {
                                put("prefix", true)
                            }
                        })
                    }
                })
            }

        internal fun buildOfficialUserOnlyRequestBody(userText: String): JsonObject =
            buildJsonObject {
                put("model", DEEPSEEK_TITLE_DEFAULT_MODEL)
                put("thinking", buildJsonObject { put("type", "disabled") })
                put("max_tokens", 1)
                put("title", buildJsonObject { put("enabled", true) })
                put("messages", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("content", userText)
                    })
                })
            }

        internal fun isTerminalCredentialOrBillingError(error: Throwable): Boolean {
            val chain = generateSequence(error) { it.cause }.take(8).toList()
            if (chain.any { it is IOException }) return false
            val http = chain.firstNotNullOfOrNull { it as? HttpException }
            if (http != null) {
                return http.statusCode in setOf(401, 402, 403, 429, 503)
            }
            // 非 HTTP / 非网络错误（如消费上限拦截 ProviderSpendLimitException、无可用 Key 等）直接终止，不再二次请求
            return true
        }
    }
}

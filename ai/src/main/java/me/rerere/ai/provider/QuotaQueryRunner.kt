package me.rerere.ai.provider

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.util.CredentialLogTag
import me.rerere.ai.util.CredentialPool
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.PooledCredential
import me.rerere.ai.util.apiKeyCandidates
import me.rerere.ai.util.json
import me.rerere.ai.util.mergeCustomHeaders
import me.rerere.ai.util.parseRetryAfterMillis
import me.rerere.ai.util.tagSensitiveIf
import me.rerere.common.http.await
import me.rerere.common.http.getByKey
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.logging.HttpLoggingInterceptor
import java.util.Locale

private val TEMPLATE_VARIABLE = Regex("""\{\{\s*(\w+)\s*\}\}""")

/** 替换模板里的 `{{name}}`，引用了不存在的变量时报错。 */
fun renderQuotaTemplate(template: String, variable: (String) -> String?): String =
    TEMPLATE_VARIABLE.replace(template) { match ->
        val name = match.groupValues[1]
        variable(name) ?: throw IllegalArgumentException("Unknown variable {{$name}}")
    }

internal fun QuotaQuery.referencesVariable(name: String): Boolean {
    val templates = buildList {
        add(url)
        headers.filter { it.name.isNotBlank() }.forEach { add(it.value) }
        if (method == QuotaQueryMethod.POST) add(body)
    }
    return templates.any { template ->
        TEMPLATE_VARIABLE.findAll(template).any { it.groupValues[1] == name }
    }
}

/** 区域无关的余额数值格式化，避免德/法/俄等系统地区把小数点格式化成逗号。 */
internal fun formatQuotaBalanceValue(raw: String): String {
    val number = raw.trim().toDoubleOrNull() ?: return raw
    if (!number.isFinite()) return raw
    return String.format(Locale.US, "%.2f", number)
}

/** 派生不含 `HttpLoggingInterceptor` 的客户端，避免自定义请求头或 URL 凭据落入 logcat。 */
private fun OkHttpClient.withoutHttpLogging(): OkHttpClient {
    if (
        interceptors.none { it is HttpLoggingInterceptor } &&
        networkInterceptors.none { it is HttpLoggingInterceptor }
    ) {
        return this
    }
    return newBuilder()
        .apply {
            interceptors().removeAll { it is HttpLoggingInterceptor }
            networkInterceptors().removeAll { it is HttpLoggingInterceptor }
        }
        .build()
}

/**
 * 执行 API Key 类提供商的自定义余额查询。
 *
 * - 与主聊天 [CredentialPool] 状态完全隔离：仅使用独立按主 Key 优先的故障转移，
 *   避免余额查询失败污染聊天凭证冷却或推进主对话轮询游标。
 * - 查询未引用 `{{apiKey}}` 时允许无启用 API Key 执行（如独立余额令牌）。
 * - 仅在与 [baseUrl] 同源时附加提供商级自定义请求头；跨域查询只发送查询自身声明的请求头。
 * - 剥离 `HttpLoggingInterceptor` 并附加敏感日志标记，且异常中绝不包含响应正文或凭据。
 */
internal suspend fun OkHttpClient.runQuotaQuery(
    setting: ProviderSetting,
    baseUrl: String,
    query: QuotaQuery = setting.effectiveQuotaQuery(),
): String = withContext(Dispatchers.IO) {
    check(setting.supportsCustomQuotaQuery) {
        "Custom quota query is not supported"
    }
    val normalizedBaseUrl = baseUrl.trimEnd('/')
    val quotaClient = withoutHttpLogging()
    val needsApiKey = query.referencesVariable(QuotaQuery.VARIABLE_API_KEY)
    val candidates = if (needsApiKey) {
        setting.apiKeyCandidates()
    } else {
        listOf(PooledCredential(id = "none", displayLabel = "", value = ""))
    }
    CredentialPool().executeWithFailover(
        providerId = setting.id.toString(),
        modelId = null,
        candidates = candidates,
        strategy = CredentialRotationStrategy.FAILOVER,
    ) { cred ->
        val render: (String) -> String = { template ->
            renderQuotaTemplate(template) { name ->
                when (name) {
                    QuotaQuery.VARIABLE_BASE_URL -> normalizedBaseUrl
                    QuotaQuery.VARIABLE_API_KEY -> cred.value
                    else -> null
                }
            }
        }
        val renderedUrl = render(query.url.trim())
        val httpUrl = renderedUrl.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid quota query URL")
        val sameOriginAsBase = isSameOriginUrl(baseUrl, renderedUrl)
        val request = Request.Builder()
            .url(httpUrl)
            .apply {
                if (sameOriginAsBase) {
                    headers(setting.mergeCustomHeaders())
                }
                query.headers
                    .filter { it.name.isNotBlank() }
                    .forEach {
                        val headerName = it.name.trim()
                        val headerValue = render(it.value)
                        try {
                            header(headerName, headerValue)
                        } catch (_: IllegalArgumentException) {
                            throw IllegalArgumentException("Invalid quota query header: $headerName")
                        }
                    }
                if (cred.displayLabel.isNotBlank()) {
                    tag(CredentialLogTag::class.java, CredentialLogTag(cred.displayLabel))
                }
            }
            .tagSensitiveIf(true)
            .apply {
                when (query.method) {
                    QuotaQueryMethod.GET -> get()
                    QuotaQueryMethod.POST -> post(
                        render(query.body).toRequestBody("application/json".toMediaType())
                    )
                }
            }
            .build()
        quotaClient.newCall(request).await().use { response ->
            if (!response.isSuccessful) {
                throw HttpException(
                    "HTTP ${response.code}",
                    statusCode = response.code,
                    retryAfterMillis = parseRetryAfterMillis(response.header("Retry-After")),
                )
            }
            val bodyStr = response.body.string()
            val bodyJson = try {
                json.parseToJsonElement(bodyStr) as? JsonObject
            } catch (_: Exception) {
                null
            } ?: throw IllegalStateException("Response is not a JSON object")
            val value = try {
                bodyJson.getByKey(query.resultPath)
            } catch (_: Exception) {
                throw IllegalArgumentException("Invalid result path")
            }
            formatQuotaBalanceValue(value)
        }
    }
}

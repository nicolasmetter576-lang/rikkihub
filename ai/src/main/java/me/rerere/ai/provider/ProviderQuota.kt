package me.rerere.ai.provider

import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 提供商额度查询结果，由 [Provider.getQuota] 返回。
 */
sealed interface ProviderQuota {
    data class Balance(val value: String) : ProviderQuota
}

@Serializable
enum class QuotaQueryMethod {
    GET,
    POST,
}

/**
 * 用户自定义的余额查询配置，仅限 API Key 类提供商（OpenAI / Google / Claude）使用。
 * OAuth / 账号类提供商不支持自定义查询地址，避免账号凭据被发往第三方地址。
 *
 * [url]、[headers] 的值和 [body] 可引用 [VARIABLES] 中的变量，如 `{{baseUrl}}`、`{{apiKey}}`。
 * [body] 仅在 [method] 为 [QuotaQueryMethod.POST] 时按 JSON 发送。
 */
@Serializable
data class QuotaQuery(
    val enabled: Boolean = false,
    val method: QuotaQueryMethod = QuotaQueryMethod.GET,
    val url: String = "{{baseUrl}}/credits",
    val headers: List<CustomHeader> = listOf(CustomHeader("Authorization", "Bearer {{apiKey}}")),
    val body: String = "",
    val resultPath: String = "data.total_usage",
) {
    companion object {
        const val VARIABLE_BASE_URL = "baseUrl"
        const val VARIABLE_API_KEY = "apiKey"

        val VARIABLES = listOf(VARIABLE_BASE_URL, VARIABLE_API_KEY)

        fun defaultFor(provider: ProviderSetting): QuotaQuery = when (provider) {
            is ProviderSetting.Google -> QuotaQuery(
                headers = listOf(CustomHeader("x-goog-api-key", "{{apiKey}}")),
            )

            is ProviderSetting.Claude -> QuotaQuery(
                headers = listOf(CustomHeader("x-api-key", "{{apiKey}}")),
            )

            else -> QuotaQuery()
        }
    }
}

/** 是否允许配置自定义余额查询（仅 API Key 类提供商；Vertex 服务账号模式不适用）。 */
val ProviderSetting.supportsCustomQuotaQuery: Boolean
    get() = when (this) {
        is ProviderSetting.OpenAI -> true
        is ProviderSetting.Claude -> true
        is ProviderSetting.Google -> !(vertexAI && useServiceAccount)
        is ProviderSetting.Codex,
        is ProviderSetting.Siwc,
        is ProviderSetting.Devin,
        is ProviderSetting.Antigravity,
        is ProviderSetting.AntigravityCli -> false
    }

/** 将旧版 [BalanceOption.apiPath] 规范化为模板 URL，兼容有无前导 `/`、查询参数、片段或完整地址。 */
fun legacyBalanceUrl(legacy: BalanceOption): String {
    val trimmedPath = legacy.apiPath.trim()
    return when {
        trimmedPath.startsWith("http://", ignoreCase = true) ||
            trimmedPath.startsWith("https://", ignoreCase = true) -> trimmedPath
        trimmedPath.isEmpty() -> "{{baseUrl}}"
        trimmedPath.startsWith("/") || trimmedPath.startsWith("?") || trimmedPath.startsWith("#") ->
            "{{baseUrl}}$trimmedPath"
        else -> "{{baseUrl}}/$trimmedPath"
    }
}

/** 判断两个 HTTP(S) URL 是否同源（协议、主机、端口一致）。 */
fun isSameOriginUrl(baseUrl: String, targetUrl: String): Boolean {
    val base = baseUrl.trim().toHttpUrlOrNull() ?: return false
    val target = targetUrl.trim().toHttpUrlOrNull() ?: return false
    return base.scheme == target.scheme && base.host == target.host && base.port == target.port
}

/**
 * 返回生效的余额查询配置：优先使用新版 [QuotaQuery]，否则无损承接旧版 [BalanceOption]。
 */
fun ProviderSetting.effectiveQuotaQuery(): QuotaQuery {
    val configured = when (this) {
        is ProviderSetting.OpenAI -> quotaQuery
        is ProviderSetting.Google -> quotaQuery
        is ProviderSetting.Claude -> quotaQuery
        else -> return QuotaQuery(enabled = false)
    }
    if (configured != null) return configured

    val legacy = balanceOption
    return QuotaQuery.defaultFor(this).copy(
        enabled = legacy.enabled,
        url = legacyBalanceUrl(legacy),
        resultPath = legacy.resultPath,
    )
}

val ProviderSetting.supportsQuota: Boolean
    get() = supportsCustomQuotaQuery && effectiveQuotaQuery().enabled

fun ProviderSetting.withQuotaQuery(query: QuotaQuery): ProviderSetting = when (this) {
    is ProviderSetting.OpenAI -> copy(quotaQuery = query)
    is ProviderSetting.Google -> copy(quotaQuery = query)
    is ProviderSetting.Claude -> copy(quotaQuery = query)
    else -> this
}

package me.rerere.rikkihub.data.datastore

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import me.rerere.ai.provider.BalanceOption
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.QuotaQuery
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.components.richtext.MarkdownBlock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlin.reflect.KClass
import kotlin.uuid.Uuid

val DEFAULT_AUTO_MODEL_ID = Uuid.parse("b7055fb4-39f9-4042-a88a-0d80ed76cf08")
val DEFAULT_SIWC_PROVIDER_ID = Uuid.parse("1bb82342-e351-4b1d-8b14-ff36b5a5db54")
val DEFAULT_CODEX_PROVIDER_ID = Uuid.parse("7ce7e322-b995-4b0c-9d48-42e08dcfcdda")
val DEFAULT_DEVIN_PROVIDER_ID = Uuid.parse("19cdb024-3cd6-49d5-bcaf-c48dc48431b4")
val DEFAULT_ANTIGRAVITY_PROVIDER_ID = Uuid.parse("3f9b2c71-6d4e-4a8b-9c15-7e2d0a6b8f43")

val DEFAULT_ANTIGRAVITY_CLI_PROVIDER_ID = ProviderSetting.AntigravityCli.ID

private val SILICON_FLOW_PROVIDER_ID = Uuid.parse("56a94d29-c88b-41c5-8e09-38a7612d6cf8")
private val TOKEN_PONY_PROVIDER_ID = Uuid.parse("da020a90-f7b3-4c29-b90e-c511a0630630")
private val AI_302_PROVIDER_ID = Uuid.parse("da93779f-3956-48cc-82ef-67bb482eaaf7")

@Composable
fun ProviderSetting.BuiltInDescription() {
    when (id) {
        SILICON_FLOW_PROVIDER_ID -> MarkdownBlock(
            content = """
                ${stringResource(R.string.silicon_flow_description)}
                ${stringResource(R.string.silicon_flow_website)}
            """.trimIndent()
        )
        TOKEN_PONY_PROVIDER_ID -> MarkdownBlock(
            content = """
                小马算力是一家提供国产模型的API网关服务，使用统一接口接入多种模型
                官网: [tokenpony.cn](https://www.tokenpony.cn/79clb)
            """.trimIndent()
        )
        AI_302_PROVIDER_ID -> Text(
            text = buildAnnotatedString {
                append("企业级AI服务, 官网：")
                withLink(LinkAnnotation.Url("https://302.ai/")) {
                    withStyle(SpanStyle(MaterialTheme.colorScheme.primary)) {
                        append("https://302.ai/")
                    }
                }
            }
        )
    }
}

@Composable
fun ProviderSetting.BuiltInShortDescription() = Unit

val DEFAULT_PROVIDERS = listOf(
    ProviderSetting.OpenAI(
        id = Uuid.parse("1eeea727-9ee5-4cae-93e6-6fb01a4d051e"),
        name = "OpenAI",
        baseUrl = "https://api.openai.com/v1",
        apiKey = "",
        builtIn = true
    ),
    ProviderSetting.Codex(
        id = DEFAULT_CODEX_PROVIDER_ID,
        name = "Codex",
        enabled = false,
        builtIn = true,
    ),
    ProviderSetting.Siwc(id = DEFAULT_SIWC_PROVIDER_ID),
    ProviderSetting.Devin(
        id = DEFAULT_DEVIN_PROVIDER_ID,
        name = "Devin",
        enabled = false,
        builtIn = true,
    ),
    ProviderSetting.Antigravity(
        id = DEFAULT_ANTIGRAVITY_PROVIDER_ID,
        name = "Antigravity",
        enabled = false,
        builtIn = true,
    ),
    ProviderSetting.AntigravityCli(),
    ProviderSetting.Google(
        id = Uuid.parse("6ab18148-c138-4394-a46f-1cd8c8ceaa6d"),
        name = "Gemini",
        apiKey = "",
        enabled = true,
        builtIn = true
    ),
    ProviderSetting.OpenAI(
        id = SILICON_FLOW_PROVIDER_ID,
        name = "硅基流动",
        baseUrl = "https://api.siliconflow.cn/v1",
        apiKey = "",
        builtIn = true,
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("f099ad5b-ef03-446d-8e78-7e36787f780b"),
        name = "DeepSeek",
        baseUrl = "https://api.deepseek.com/v1",
        apiKey = "",
        builtIn = true,
        balanceOption = BalanceOption(
            enabled = true,
            apiPath = "/user/balance",
            resultPath = "balance_infos[0].total_balance"
        ),
        quotaQuery = QuotaQuery(
            enabled = true,
            url = "{{baseUrl}}/user/balance",
            resultPath = "balance_infos[0].total_balance",
        ),
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("d6c4d8c6-3f62-4ca9-a6f3-7ade6b15ecc3"),
        name = "月之暗面",
        baseUrl = "https://api.moonshot.cn/v1",
        apiKey = "",
        enabled = true,
        builtIn = true,
        balanceOption = BalanceOption(
            enabled = true,
            apiPath = "/users/me/balance",
            resultPath = "data.available_balance"
        ),
        quotaQuery = QuotaQuery(
            enabled = true,
            url = "{{baseUrl}}/users/me/balance",
            resultPath = "data.available_balance",
        ),
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("d5734028-d39b-4d41-9841-fd648d65440e"),
        name = "OpenRouter",
        baseUrl = "https://openrouter.ai/api/v1",
        apiKey = "",
        builtIn = true,
        balanceOption = BalanceOption(
            enabled = true,
            apiPath = "/credits",
            resultPath = "data.total_credits - data.total_usage",
        ),
        quotaQuery = QuotaQuery(
            enabled = true,
            url = "{{baseUrl}}/credits",
            resultPath = "data.total_credits - data.total_usage",
        ),
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("386e0f29-8228-4512-affe-8fd8add82d88"),
        name = "Vercel AI Gateway",
        baseUrl = "https://ai-gateway.vercel.sh/v1",
        apiKey = "",
        enabled = false,
        builtIn = true,
        balanceOption = BalanceOption(
            enabled = true,
            apiPath = "/credits",
            resultPath = "balance",
        ),
        quotaQuery = QuotaQuery(
            enabled = true,
            url = "{{baseUrl}}/credits",
            resultPath = "balance",
        ),
    ),
    ProviderSetting.OpenAI(
        id = TOKEN_PONY_PROVIDER_ID,
        name = "小马算力",
        baseUrl = "https://api.tokenpony.cn/v1",
        apiKey = "",
        enabled = false,
        builtIn = true,
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("f76cae46-069a-4334-ab8e-224e4979e58c"),
        name = "阿里云百炼",
        baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
        apiKey = "",
        enabled = false,
        builtIn = true
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("3dfd6f9b-f9d9-417f-80c1-ff8d77184191"),
        name = "火山引擎",
        baseUrl = "https://ark.cn-beijing.volces.com/api/v3",
        apiKey = "",
        enabled = false,
        builtIn = true
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("3bc40dc1-b11a-46fa-863b-6306971223be"),
        name = "智谱AI开放平台",
        baseUrl = "https://open.bigmodel.cn/api/paas/v4",
        apiKey = "",
        enabled = false,
        builtIn = true
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("f4f8870e-82d3-495b-9b64-d58e508b3b2c"),
        name = "阶跃星辰",
        baseUrl = "https://api.stepfun.com/v1",
        apiKey = "",
        enabled = false,
        builtIn = true
    ),
    ProviderSetting.OpenAI(
        id = AI_302_PROVIDER_ID,
        name = "302.AI",
        baseUrl = "https://api.302.ai/v1",
        apiKey = "",
        enabled = false,
        builtIn = true,
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("ef5d149b-8e34-404b-818c-6ec242e5c3c5"),
        name = "腾讯Hunyuan",
        baseUrl = "https://tokenhub.tencentmaas.com/v1",
        apiKey = "",
        enabled = false,
        builtIn = true
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("ff3cde7e-0f65-43d7-8fb2-6475c99f5990"),
        name = "xAI",
        baseUrl = "https://api.x.ai/v1",
        apiKey = "",
        enabled = false,
        builtIn = true,
        useResponseApi = true,
    ),
    ProviderSetting.Claude(
        id = Uuid.parse("b4deabea-20fb-4101-a74c-65679c7e4754"),
        name = "MiniMax",
        baseUrl = "https://api.minimaxi.com/anthropic/v1",
        apiKey = "",
        enabled = false,
        builtIn = true,
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("a2bafe83-eaf8-47bf-a8c7-3dd82d89f637"),
        name = "MIMO",
        baseUrl = "https://api.xiaomimimo.com/v1",
        apiKey = "",
        enabled = false,
        builtIn = true,
        quotaQuery = QuotaQuery(
            enabled = true,
            url = "{{baseUrl}}/platform/balance",
            resultPath = "balance_infos[0].total_available",
        ),
    ),
)

internal fun ProviderSetting.convertTo(type: KClass<out ProviderSetting>): ProviderSetting {
    if (this::class == type) return this

    val apiKey = when (this) {
        is ProviderSetting.OpenAI -> this.apiKey
        is ProviderSetting.Google -> this.apiKey
        is ProviderSetting.Claude -> this.apiKey
        is ProviderSetting.Siwc, is ProviderSetting.Codex -> "" // OAuth, no API key
        is ProviderSetting.Devin -> "" // OAuth, no API key
        is ProviderSetting.AntigravityCli, is ProviderSetting.Antigravity -> "" // OAuth, no API key
    }
    val apiKeys = when (this) {
        is ProviderSetting.OpenAI -> this.apiKeys
        is ProviderSetting.Google -> this.apiKeys
        is ProviderSetting.Claude -> this.apiKeys
        else -> emptyList()
    }
    val rotationStrategy = when (this) {
        is ProviderSetting.OpenAI -> this.rotationStrategy
        is ProviderSetting.Google -> this.rotationStrategy
        is ProviderSetting.Claude -> this.rotationStrategy
        else -> me.rerere.ai.provider.CredentialRotationStrategy.ROUND_ROBIN
    }
    val sourceBaseUrl = when (this) {
        is ProviderSetting.OpenAI -> this.baseUrl
        is ProviderSetting.Google -> this.baseUrl
        is ProviderSetting.Claude -> this.baseUrl
        is ProviderSetting.Siwc, is ProviderSetting.Codex -> "" // OAuth, no base URL
        is ProviderSetting.Devin -> "" // OAuth, no base URL
        is ProviderSetting.AntigravityCli, is ProviderSetting.Antigravity -> "" // OAuth, no base URL
    }
    val targetDefaultBaseUrl = when (type) {
        ProviderSetting.OpenAI::class -> ProviderSetting.OpenAI().baseUrl
        ProviderSetting.Google::class -> ProviderSetting.Google().baseUrl
        ProviderSetting.Claude::class -> ProviderSetting.Claude().baseUrl
        else -> error("Unsupported provider type: $type")
    }
    val convertedBaseUrl = sourceBaseUrl.convertToTargetBaseUrl(targetDefaultBaseUrl)
    val quotaQuery = when (this) {
        is ProviderSetting.OpenAI -> this.quotaQuery
        is ProviderSetting.Google -> this.quotaQuery
        is ProviderSetting.Claude -> this.quotaQuery
        else -> null
    }

    return when (type) {
        ProviderSetting.OpenAI::class -> ProviderSetting.OpenAI(
            id = this.id, enabled = this.enabled, name = this.name, models = this.models,
            balanceOption = this.balanceOption, quotaQuery = quotaQuery, builtIn = this.builtIn, customHeaders = this.customHeaders,
            apiKey = apiKey, apiKeys = apiKeys, rotationStrategy = rotationStrategy, baseUrl = convertedBaseUrl,
            avatar = this.avatar,
        )
        ProviderSetting.Google::class -> ProviderSetting.Google(
            id = this.id, enabled = this.enabled, name = this.name, models = this.models,
            balanceOption = this.balanceOption, quotaQuery = quotaQuery, builtIn = this.builtIn, customHeaders = this.customHeaders,
            apiKey = apiKey, apiKeys = apiKeys, rotationStrategy = rotationStrategy, baseUrl = convertedBaseUrl,
            avatar = this.avatar,
        )
        ProviderSetting.Claude::class -> ProviderSetting.Claude(
            id = this.id, enabled = this.enabled, name = this.name, models = this.models,
            balanceOption = this.balanceOption, quotaQuery = quotaQuery, builtIn = this.builtIn, customHeaders = this.customHeaders,
            apiKey = apiKey, apiKeys = apiKeys, rotationStrategy = rotationStrategy, baseUrl = convertedBaseUrl,
            avatar = this.avatar,
        )
        else -> error("Unsupported provider type: $type")
    }
}

private fun String.convertToTargetBaseUrl(targetDefaultBaseUrl: String): String {
    val sourceUrl = this.toHttpUrlOrNull() ?: return this
    val sourceHost = sourceUrl.host.lowercase()
    if (sourceHost in OFFICIAL_PROVIDER_HOSTS) return targetDefaultBaseUrl
    val targetUrl = targetDefaultBaseUrl.toHttpUrlOrNull() ?: return this
    val convertedPath = sourceUrl.encodedPath.convertToTargetPath(targetUrl.encodedPath)
    return sourceUrl.newBuilder().encodedPath(convertedPath).build().toString()
}

private fun String.convertToTargetPath(targetPath: String): String {
    val source = this.normalizePath()
    val target = targetPath.normalizePath()
    val replaced = when {
        source.lowercase().endsWith(V1_BETA_SUFFIX) -> source.dropLast(V1_BETA_SUFFIX.length) + target
        source.lowercase().endsWith(V1_SUFFIX) -> source.dropLast(V1_SUFFIX.length) + target
        source.isBlank() -> target
        else -> source + target
    }
    return replaced.normalizePath()
}

private fun String.normalizePath(): String {
    val value = this.trim()
    if (value.isEmpty() || value == "/") return ""
    val path = if (value.startsWith("/")) value else "/$value"
    return path.trimEnd('/')
}

private const val OPENAI_OFFICIAL_HOST = "api.openai.com"
private const val GOOGLE_OFFICIAL_HOST = "generativelanguage.googleapis.com"
private const val CLAUDE_OFFICIAL_HOST = "api.anthropic.com"
private const val V1_SUFFIX = "/v1"
private const val V1_BETA_SUFFIX = "/v1beta"
private val OFFICIAL_PROVIDER_HOSTS = setOf(
    OPENAI_OFFICIAL_HOST,
    GOOGLE_OFFICIAL_HOST,
    CLAUDE_OFFICIAL_HOST
)

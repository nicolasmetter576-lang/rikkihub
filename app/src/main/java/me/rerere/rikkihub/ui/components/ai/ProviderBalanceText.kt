package me.rerere.rikkihub.ui.components.ai

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderQuota
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.QuotaQuery
import me.rerere.ai.provider.effectiveApiKeyEntries
import me.rerere.ai.provider.effectiveQuotaQuery
import me.rerere.ai.provider.supportsQuota
import me.rerere.ai.util.HttpException
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.MoneyBag02
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.utils.SimpleCache
import me.rerere.rikkihub.utils.toDp
import org.koin.compose.koinInject
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

private val cache = SimpleCache.builder<String, String>()
    .expireAfterWrite(2, TimeUnit.MINUTES)
    .build()

private sealed interface QuotaUiState {
    data object Loading : QuotaUiState
    data class Success(val balance: String) : QuotaUiState
    data class Error(val detail: QuotaUiError) : QuotaUiState
}

private sealed interface QuotaUiError {
    data class Auth(val statusCode: Int?) : QuotaUiError
    data class RateLimited(val statusCode: Int) : QuotaUiError
    data class Http(val statusCode: Int?) : QuotaUiError
    data class Config(val reason: String) : QuotaUiError
    data object InvalidResponse : QuotaUiError
    data class Network(val errorType: String) : QuotaUiError
    data class Unknown(val errorType: String) : QuotaUiError
}

private fun classifyQuotaError(error: Throwable): QuotaUiError = when (error) {
    is HttpException -> when (val statusCode = error.statusCode) {
        401, 403 -> QuotaUiError.Auth(statusCode)
        429, 503 -> QuotaUiError.RateLimited(statusCode)
        else -> QuotaUiError.Http(statusCode)
    }

    is IllegalStateException -> when (error.message) {
        "No enabled API key configured" -> QuotaUiError.Auth(null)
        "Response is not a JSON object" -> QuotaUiError.InvalidResponse
        else -> QuotaUiError.Unknown(error.javaClass.simpleName)
    }

    is IllegalArgumentException -> {
        val safeReason = error.message?.takeIf { msg ->
            msg.startsWith("Unknown variable ") ||
                msg == "Invalid quota query URL" ||
                msg.startsWith("Invalid quota query header: ") ||
                msg == "Invalid result path"
        } ?: error.javaClass.simpleName
        QuotaUiError.Config(safeReason)
    }

    is IOException -> QuotaUiError.Network(error.javaClass.simpleName)
    else -> QuotaUiError.Unknown(error.javaClass.simpleName)
}

/** 将查询配置、baseUrl、自定义请求头及当前启用凭据压缩为单向哈希键，避免缓存失步或内存中留存明文密钥。 */
private fun quotaCacheKey(providerSetting: ProviderSetting, query: QuotaQuery): String {
    val baseUrl = when (providerSetting) {
        is ProviderSetting.OpenAI -> providerSetting.baseUrl
        is ProviderSetting.Google -> providerSetting.baseUrl
        is ProviderSetting.Claude -> providerSetting.baseUrl
        else -> ""
    }
    val digest = MessageDigest.getInstance("SHA-256")
    fun feed(value: String) {
        digest.update(value.toByteArray(Charsets.UTF_8))
        digest.update(0)
    }
    feed(providerSetting.id.toString())
    feed(baseUrl)
    feed(query.method.name)
    feed(query.url)
    feed(query.body)
    feed(query.resultPath)
    query.headers.forEach {
        feed("qh:${it.name}")
        feed(it.value)
    }
    providerSetting.customHeaders.forEach {
        feed("ch:${it.name}")
        feed(it.value)
    }
    providerSetting.effectiveApiKeyEntries()
        .filter { it.enabled }
        .forEach {
            feed("k:${it.id}")
            feed(it.key)
        }
    val hex = digest.digest().joinToString("") { "%02x".format(it) }
    return "${providerSetting.id}:$hex"
}

@Composable
fun ProviderBalanceText(
    providerSetting: ProviderSetting,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified,
) {
    if (!providerSetting.supportsQuota) {
        return
    }

    val providerManager = koinInject<ProviderManager>()
    val query = providerSetting.effectiveQuotaQuery()
    val cacheKey = remember(providerSetting, query) { quotaCacheKey(providerSetting, query) }
    var reloadAttempt by remember(cacheKey) { mutableIntStateOf(0) }
    var showErrorDialog by remember(cacheKey) { mutableStateOf(false) }

    val state by produceState<QuotaUiState>(
        initialValue = QuotaUiState.Loading,
        key1 = cacheKey,
        key2 = reloadAttempt,
    ) {
        val cachedBalance = if (reloadAttempt == 0) cache.getIfPresent(cacheKey) else null
        if (cachedBalance != null) {
            value = QuotaUiState.Success(cachedBalance)
        } else {
            value = QuotaUiState.Loading
            runCatching {
                val quota = providerManager.getProviderByType(providerSetting).getQuota(providerSetting)
                val balance = (quota as? ProviderQuota.Balance)?.value
                if (balance != null) {
                    cache.put(cacheKey, balance)
                    value = QuotaUiState.Success(balance)
                }
            }.onFailure {
                cache.invalidate(cacheKey)
                value = QuotaUiState.Error(classifyQuotaError(it))
            }
        }
    }

    val errorState = state as? QuotaUiState.Error
    val errorLabel = errorState?.detail?.let { quotaErrorLabel(it) }
    val displayText = when (val current = state) {
        QuotaUiState.Loading -> "~"
        is QuotaUiState.Success -> current.balance
        is QuotaUiState.Error -> errorLabel ?: stringResource(R.string.setting_provider_page_quota_error_unknown)
    }
    val effectiveColor = if (errorState != null) {
        MaterialTheme.colorScheme.error
    } else {
        color
    }

    Row(
        modifier = modifier.then(
            if (errorState != null) {
                Modifier.clickable { showErrorDialog = true }
            } else {
                Modifier
            }
        ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = HugeIcons.MoneyBag02,
            contentDescription = null,
            modifier = Modifier.size(style.fontSize.toDp()),
            tint = effectiveColor.takeOrElse { LocalContentColor.current },
        )
        Text(
            text = displayText,
            style = style,
            maxLines = 1,
            color = effectiveColor,
        )
    }

    if (showErrorDialog && errorState != null) {
        AlertDialog(
            onDismissRequest = { showErrorDialog = false },
            title = {
                Text(text = quotaErrorLabel(errorState.detail))
            },
            text = {
                Text(text = quotaErrorDescription(errorState.detail))
            },
            dismissButton = {
                TextButton(onClick = { showErrorDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showErrorDialog = false
                        cache.invalidate(cacheKey)
                        reloadAttempt++
                    },
                ) {
                    Text(stringResource(R.string.share_handler_retry))
                }
            },
        )
    }
}

@Composable
private fun quotaErrorLabel(error: QuotaUiError): String = when (error) {
    is QuotaUiError.Auth -> error.statusCode?.let { "HTTP $it" }
        ?: stringResource(R.string.setting_provider_page_quota_error_auth)
    is QuotaUiError.RateLimited -> "HTTP ${error.statusCode}"
    is QuotaUiError.Http -> error.statusCode?.let { "HTTP $it" }
        ?: stringResource(R.string.setting_provider_page_quota_error_unknown)
    is QuotaUiError.Config -> stringResource(R.string.setting_provider_page_quota_error_config)
    QuotaUiError.InvalidResponse -> stringResource(R.string.setting_provider_page_quota_error_response)
    is QuotaUiError.Network -> stringResource(R.string.setting_provider_page_quota_error_network)
    is QuotaUiError.Unknown -> stringResource(R.string.setting_provider_page_quota_error_unknown)
}

@Composable
private fun quotaErrorDescription(error: QuotaUiError): String = when (error) {
    is QuotaUiError.Auth -> stringResource(R.string.setting_provider_page_quota_error_auth_desc)
    is QuotaUiError.RateLimited -> stringResource(R.string.setting_provider_page_quota_error_rate_limit_desc)
    is QuotaUiError.Http -> stringResource(R.string.setting_provider_page_quota_error_http_desc)
    is QuotaUiError.Config -> stringResource(R.string.setting_provider_page_quota_error_config_desc, error.reason)
    QuotaUiError.InvalidResponse -> stringResource(R.string.setting_provider_page_quota_error_response_desc)
    is QuotaUiError.Network -> stringResource(R.string.setting_provider_page_quota_error_network_desc, error.errorType)
    is QuotaUiError.Unknown -> stringResource(R.string.setting_provider_page_quota_error_unknown_desc, error.errorType)
}

package me.rerere.rikkihub.ui.components.ui

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.QuotaQuery
import me.rerere.ai.provider.isSameOriginUrl
import me.rerere.ai.provider.legacyBalanceUrl
import me.rerere.ai.provider.renderQuotaTemplate
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Share03
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import me.rerere.rikkihub.utils.JsonInstant
import kotlin.io.encoding.Base64

@Composable
fun ShareSheet(
    state: ShareSheetState,
) {
    val context = LocalContext.current
    if (state.isShow) {
        ModalBottomSheet(
            onDismissRequest = {
                state.dismiss()
            },
            sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                val encoded = remember(state.currentProvider) { state.currentProvider?.encodeForShare() ?: "" }
                val tooLargeForQr = remember(encoded) { encoded.toByteArray(Charsets.UTF_8).size > 2200 }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(stringResource(R.string.share_sheet_title), style = MaterialTheme.typography.compactSheetTitle)

                    IconButton(
                        onClick = {
                            val intent = Intent(Intent.ACTION_SEND)
                            intent.type = "text/plain"
                            intent.putExtra(Intent.EXTRA_TEXT, encoded)
                            try {
                                context.startActivity(Intent.createChooser(intent, null))
                            } catch (e: Exception) {
                                e.printStackTrace()
                            }
                        }
                    ) {
                        Icon(HugeIcons.Share03, null)
                    }
                }

                if (tooLargeForQr) {
                    androidx.compose.material3.Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = stringResource(R.string.share_sheet_qr_too_large),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                } else {
                    QRCode(
                        value = encoded,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .fillMaxWidth()
                            .aspectRatio(1f)
                    )
                }
            }
        }
    }
}

fun ProviderSetting.encodeForShare(): String {
    return buildString {
        append("ai-provider:")
        append("v1:")

        val value = JsonInstant.encodeToString(
            this@encodeForShare.copyProvider(
                models = emptyList(),
                avatar = this@encodeForShare.avatar?.sanitizedForShare(),
            )
        )
        append(Base64.encode(value.encodeToByteArray()))
    }
}

fun decodeProviderSetting(value: String): ProviderSetting {
    require(value.startsWith("ai-provider:v1:")) { "Invalid provider setting string" }

    // 去掉前缀
    val base64Str = value.removePrefix("ai-provider:v1:")

    // Base64解码
    val jsonBytes = Base64.decode(base64Str)
    val jsonStr = jsonBytes.decodeToString()

    val decoded = JsonInstant.decodeFromString<ProviderSetting>(jsonStr)
    return decoded.copyProvider(
        avatar = decoded.avatar?.sanitizedForShare(),
        models = decoded.models.map { model ->
            model.copy(
                avatar = model.avatar?.sanitizedForShare(),
                providerOverwrite = model.providerOverwrite
                    ?.copyProvider(avatar = null)
                    ?.sanitizeImportedQuotaQuery(),
            )
        },
    ).sanitizeImportedQuotaQuery()
}

/**
 * 分享导入时阻止外部配置的自定义余额查询在后台静默向第三方发送后续填入的本机 API Key：
 * - 新版 `quotaQuery` 保留完整字段供用户核对，但默认置为未启用，须用户手动检查后开启；
 * - 旧版 `balanceOption` 仅在解析结果与 `baseUrl` 不同源时关闭，兼容同源旧分享链接与本地备份。
 */
private fun ProviderSetting.sanitizeImportedQuotaQuery(): ProviderSetting {
    val sanitizedBalanceOption = if (balanceOption.enabled && !isSameOriginLegacyBalance(this)) {
        balanceOption.copy(enabled = false)
    } else {
        balanceOption
    }
    return when (this) {
        is ProviderSetting.OpenAI -> copy(
            balanceOption = sanitizedBalanceOption,
            quotaQuery = quotaQuery?.copy(enabled = false),
        )
        is ProviderSetting.Google -> copy(
            balanceOption = sanitizedBalanceOption,
            quotaQuery = quotaQuery?.copy(enabled = false),
        )
        is ProviderSetting.Claude -> copy(
            balanceOption = sanitizedBalanceOption,
            quotaQuery = quotaQuery?.copy(enabled = false),
        )
        else -> this
    }
}

private fun isSameOriginLegacyBalance(setting: ProviderSetting): Boolean {
    val baseUrl = when (setting) {
        is ProviderSetting.OpenAI -> setting.baseUrl
        is ProviderSetting.Google -> setting.baseUrl
        is ProviderSetting.Claude -> setting.baseUrl
        else -> return false
    }.trim()
    val rendered = runCatching {
        renderQuotaTemplate(legacyBalanceUrl(setting.balanceOption)) { name ->
            when (name) {
                QuotaQuery.VARIABLE_BASE_URL -> baseUrl.trimEnd('/')
                QuotaQuery.VARIABLE_API_KEY -> "placeholder"
                else -> null
            }
        }
    }.getOrNull() ?: return false
    return isSameOriginUrl(baseUrl, rendered)
}

class ShareSheetState {
    private var show by mutableStateOf(false)
    val isShow get() = show

    private var provider by mutableStateOf<ProviderSetting?>(null)
    val currentProvider get() = provider

    fun show(provider: ProviderSetting) {
        this.show = true
        this.provider = provider
    }

    fun dismiss() {
        this.show = false
    }
}

@Composable
fun rememberShareSheetState(): ShareSheetState {
    return remember { ShareSheetState() }
}

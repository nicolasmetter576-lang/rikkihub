package me.rerere.rikkihub.ui.pages.setting

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.ai.util.ImageCompression
import me.rerere.ai.util.ImageSendFormat
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.datastore.ImageOverLimit
import me.rerere.rikkihub.data.datastore.ImagePlan
import me.rerere.rikkihub.data.datastore.ImageSendSetting
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.RadioButton
import me.rerere.rikkihub.ui.components.ui.rememberSettingSearchListState
import me.rerere.rikkihub.ui.components.ui.switchItem
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.utils.plus
import org.koin.androidx.compose.koinViewModel

// 0 表示不限
private val MEGABYTES = listOf(2, 3, 5, 8, 10, 20, 0)
private val MEGAPIXELS = listOf(8, 12, 16, 24, 48, 0)
private val EDGES = listOf(4096, 6000, 8000, 12000, 0)
private val COMPRESSED_EDGES = listOf(1024, 1568, 2048, 2560, 3072, 4096, 0)
private val COMPRESSED_KILOBYTES = listOf(512, 1024, 2048, 4096, 0)

/** 图片发给模型前怎么处理：提示线、照片信息和压缩方案。 */
@Composable
fun SettingImageSendPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val display = settings.displaySetting
    val setting = display.imageSend
    fun update(next: ImageSendSetting) = vm.updateDisplaySettings(display, display.copy(imageSend = next))

    Scaffold(
        topBar = {
            AppTopBar(
                title = { Text(stringResource(R.string.image_send_title)) },
                navigationIcon = { BackButton() },
            )
        },
        containerColor = LocalFinishes.current.linen,
    ) { contentPadding ->
        LazyColumn(
            state = rememberSettingSearchListState(Screen.SettingImageSend),
            modifier = Modifier.fillMaxSize(),
            contentPadding = contentPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item("original") {
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    title = { Text(stringResource(R.string.image_send_original_group)) },
                ) {
                    formItem(
                        headlineContent = { Text(stringResource(R.string.image_send_limit_size)) },
                        supportingContent = { Text(stringResource(R.string.image_send_limit_desc)) },
                        searchKey = R.string.image_send_limit_size,
                    ) {
                        Choices(MEGABYTES, setting.maxMegabytes, { update(setting.copy(maxMegabytes = it)) }) {
                            if (it == 0) stringResource(R.string.image_send_unlimited) else "$it MB"
                        }
                    }
                    formItem(
                        headlineContent = { Text(stringResource(R.string.image_send_limit_pixels)) },
                        searchKey = R.string.image_send_limit_pixels,
                    ) {
                        Choices(MEGAPIXELS, setting.maxMegapixels, { update(setting.copy(maxMegapixels = it)) }) {
                            if (it == 0) stringResource(R.string.image_send_unlimited)
                            else stringResource(R.string.image_send_megapixels, it)
                        }
                    }
                    formItem(
                        headlineContent = { Text(stringResource(R.string.image_send_limit_edge)) },
                        searchKey = R.string.image_send_limit_edge,
                    ) {
                        Choices(EDGES, setting.maxEdge, { update(setting.copy(maxEdge = it)) }) {
                            if (it == 0) stringResource(R.string.image_send_unlimited) else "$it px"
                        }
                    }
                    formItem(
                        headlineContent = { Text(stringResource(R.string.image_send_over)) },
                        supportingContent = { Text(stringResource(R.string.image_send_over_desc)) },
                        searchKey = R.string.image_send_over,
                    ) {
                        Choices(ImageOverLimit.entries, setting.overLimit, { update(setting.copy(overLimit = it)) }) {
                            stringResource(
                                when (it) {
                                    ImageOverLimit.ASK -> R.string.image_send_over_ask
                                    ImageOverLimit.COMPRESS -> R.string.image_send_compress
                                    ImageOverLimit.ORIGINAL -> R.string.image_send_original
                                }
                            )
                        }
                    }
                    switchItem(
                        checked = setting.stripMetadata,
                        onCheckedChange = { update(setting.copy(stripMetadata = it)) },
                        supportingContent = { Text(stringResource(R.string.image_send_strip_desc)) },
                        searchKey = R.string.image_send_strip,
                    ) { Text(stringResource(R.string.image_send_strip)) }
                }
            }
            item("plan") {
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    title = { Text(stringResource(R.string.image_send_plan_group)) },
                ) {
                    ImagePlan.entries.forEach { plan ->
                        val selected = plan == setting.plan
                        item(
                            modifier = Modifier.selectable(selected, role = Role.RadioButton) {
                                // 第一次自定义时从当前方案改起
                                val custom = if (plan == ImagePlan.CUSTOM && setting.custom == ImageCompression()) {
                                    setting.compressed.compression ?: setting.custom
                                } else setting.custom
                                update(setting.copy(plan = plan, custom = custom))
                            },
                            headlineContent = { Text(stringResource(plan.title())) },
                            supportingContent = {
                                Column {
                                    Text(stringResource(plan.description()))
                                    plan.compression?.let { Text(it.summary()) }
                                }
                            },
                            trailingContent = { RadioButton(selected = selected, onClick = null) },
                            searchKey = plan.title(),
                        )
                    }
                }
            }
            if (setting.plan == ImagePlan.CUSTOM) item("custom") {
                CustomPlan(setting.custom) { update(setting.copy(custom = it)) }
            }
        }
    }
}

@Composable
private fun CustomPlan(custom: ImageCompression, onChange: (ImageCompression) -> Unit) {
    CardGroup(
        modifier = Modifier.padding(horizontal = AppSpacing.xxs),
        title = { Text(stringResource(R.string.image_send_plan_custom)) },
    ) {
        formItem(headlineContent = { Text(stringResource(R.string.image_send_custom_edge)) }) {
            Choices(COMPRESSED_EDGES, custom.maxEdge, { onChange(custom.copy(maxEdge = it)) }) {
                if (it == 0) stringResource(R.string.image_send_custom_keep_size) else "$it px"
            }
        }
        if (custom.maxEdge > 0) switchItem(
            checked = custom.keepLongImageWidth,
            onCheckedChange = { onChange(custom.copy(keepLongImageWidth = it)) },
            supportingContent = { Text(stringResource(R.string.image_send_custom_long_desc)) },
        ) { Text(stringResource(R.string.image_send_custom_long)) }
        formItem(
            headlineContent = { Text(stringResource(R.string.image_send_custom_format)) },
            supportingContent = { Text(stringResource(R.string.image_send_custom_format_desc)) },
        ) {
            Choices(ImageSendFormat.entries, custom.format, { onChange(custom.copy(format = it)) }) { it.label() }
        }
        if (custom.format != ImageSendFormat.PNG) formItem(
            headlineContent = { Text(stringResource(R.string.image_send_custom_quality)) },
        ) {
            SettingIntSlider(
                value = custom.quality,
                range = 50..100,
                label = { "$it" },
                onValueChange = { onChange(custom.copy(quality = it)) },
                testTag = "image-send-quality",
            )
        }
        formItem(
            headlineContent = { Text(stringResource(R.string.image_send_custom_max_size)) },
            supportingContent = { Text(stringResource(R.string.image_send_custom_max_size_desc)) },
        ) {
            Choices(COMPRESSED_KILOBYTES, custom.maxKilobytes, { onChange(custom.copy(maxKilobytes = it)) }) {
                if (it == 0) stringResource(R.string.image_send_unlimited) else kilobytes(it)
            }
        }
    }
}

@Composable
private fun <T> Choices(options: List<T>, selected: T, onSelect: (T) -> Unit, label: @Composable (T) -> String) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        options.forEach { option ->
            CliChoiceChip(label = label(option), selected = option == selected, onClick = { onSelect(option) })
        }
    }
}

@Composable
private fun ImageCompression.summary(): String = buildList {
    if (maxEdge > 0) add(stringResource(R.string.image_send_spec_edge, maxEdge))
    add(format.label())
    if (format != ImageSendFormat.PNG) add(stringResource(R.string.image_send_spec_quality, quality))
    if (maxKilobytes > 0) add(stringResource(R.string.image_send_spec_max, kilobytes(maxKilobytes)))
}.joinToString(" · ")

@Composable
private fun ImageSendFormat.label(): String = when (this) {
    ImageSendFormat.AUTO -> stringResource(R.string.image_send_custom_format_auto)
    ImageSendFormat.JPEG -> "JPEG"
    ImageSendFormat.PNG -> "PNG"
    ImageSendFormat.WEBP -> "WebP"
}

private fun kilobytes(value: Int) = if (value % 1024 == 0) "${value / 1024} MB" else "$value KB"

@StringRes
private fun ImagePlan.title(): Int = when (this) {
    ImagePlan.BALANCED -> R.string.image_send_plan_balanced
    ImagePlan.SHARP -> R.string.image_send_plan_sharp
    ImagePlan.TEXT -> R.string.image_send_plan_text
    ImagePlan.SAVER -> R.string.image_send_plan_saver
    ImagePlan.CUSTOM -> R.string.image_send_plan_custom
}

@StringRes
private fun ImagePlan.description(): Int = when (this) {
    ImagePlan.BALANCED -> R.string.image_send_plan_balanced_desc
    ImagePlan.SHARP -> R.string.image_send_plan_sharp_desc
    ImagePlan.TEXT -> R.string.image_send_plan_text_desc
    ImagePlan.SAVER -> R.string.image_send_plan_saver_desc
    ImagePlan.CUSTOM -> R.string.image_send_plan_custom_desc
}

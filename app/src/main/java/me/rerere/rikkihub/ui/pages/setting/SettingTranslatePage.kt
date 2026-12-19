package me.rerere.rikkihub.ui.pages.setting

import me.rerere.rikkihub.data.ai.supportsScreenshotVision
import me.rerere.rikkihub.data.datastore.acceptsSavedSelection
import me.rerere.rikkihub.ui.theme.LocalFinishes
import android.content.Intent
import android.os.Build
import android.provider.Settings as AndroidSettings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Download01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.datastore.ScreenshotOcrMode
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.ocr.OfflineOcrErrorReason
import me.rerere.rikkihub.data.ocr.OfflineOcrModelState
import me.rerere.rikkihub.data.ocr.PaddleOcrRuntime
import me.rerere.rikkihub.service.accessibility.RikkihubAccessibilityService
import me.rerere.rikkihub.ui.components.ai.ModelSelector
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.rememberSettingSearchListState
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.utils.plus
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import java.util.Locale

internal fun isScreenshotVisionModelSelectable(
    model: Model,
    owningProvider: ProviderSetting,
    allProviders: List<ProviderSetting>,
): Boolean {
    if (model.type != ModelType.CHAT) return false
    val resolvedProvider = model.findProvider(allProviders) ?: owningProvider
    return model.supportsScreenshotVision(resolvedProvider) &&
        (!owningProvider.enabled || resolvedProvider.acceptsSavedSelection)
}

@Composable
fun SettingTranslatePage(vm: SettingVM = koinViewModel()) {
    val nav = LocalNavController.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val ocrRuntime: PaddleOcrRuntime = koinInject()
    val ocrState by ocrRuntime.modelState.collectAsStateWithLifecycle()
    val a11yStatus by RikkihubAccessibilityService.status.collectAsStateWithLifecycle()

    val visionModelFilter = remember(settings.providers) {
        { model: Model, provider: ProviderSetting ->
            isScreenshotVisionModelSelectable(model, provider, settings.providers)
        }
    }

    Scaffold(
        topBar = {
            AppTopBar(
                title = { Text(stringResource(R.string.setting_page_translate)) },
                navigationIcon = { BackButton() },
            )
        },
        containerColor = LocalFinishes.current.linen,
    ) { padding ->
        LazyColumn(
            state = rememberSettingSearchListState(Screen.SettingTranslate),
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.sm),
        ) {
            // 1. Recognition method
            item {
                CardGroup(title = { Text(stringResource(R.string.screenshot_translate_ocr_mode)) }) {
                    item(
                        onClick = {
                            vm.updateSettings { it.copy(screenshotOcrMode = ScreenshotOcrMode.VISION_MODEL) }
                        },
                        leadingContent = {
                            RadioButton(
                                selected = settings.screenshotOcrMode == ScreenshotOcrMode.VISION_MODEL,
                                onClick = {
                                    vm.updateSettings { it.copy(screenshotOcrMode = ScreenshotOcrMode.VISION_MODEL) }
                                },
                            )
                        },
                        supportingContent = { Text(stringResource(R.string.screenshot_translate_ocr_mode_vision_desc)) },
                        searchKey = R.string.screenshot_translate_ocr_mode,
                        modifier = Modifier.testTag("setting_translate_mode_vision"),
                    ) {
                        Text(stringResource(R.string.screenshot_translate_ocr_mode_vision))
                    }
                    item(
                        onClick = {
                            vm.updateSettings { it.copy(screenshotOcrMode = ScreenshotOcrMode.OFFLINE_PADDLE) }
                        },
                        leadingContent = {
                            RadioButton(
                                selected = settings.screenshotOcrMode == ScreenshotOcrMode.OFFLINE_PADDLE,
                                onClick = {
                                    vm.updateSettings { it.copy(screenshotOcrMode = ScreenshotOcrMode.OFFLINE_PADDLE) }
                                },
                            )
                        },
                        supportingContent = { Text(stringResource(R.string.screenshot_translate_ocr_mode_offline_desc)) },
                        modifier = Modifier.testTag("setting_translate_mode_offline"),
                    ) {
                        Text(stringResource(R.string.screenshot_translate_ocr_mode_offline))
                    }
                }
            }

            // 2. Vision model selector (nullable = follow default translation model)
            item {
                val explicitId = settings.translateVisionModelId
                val explicitModel = explicitId?.let { settings.providers.findModelById(it) }
                val supportingText = when {
                    explicitId == null -> stringResource(R.string.screenshot_translate_vision_model_follow)
                    explicitModel == null -> stringResource(R.string.screenshot_translate_vision_model_invalid)
                    else -> stringResource(R.string.screenshot_translate_vision_model_desc)
                }
                CardGroup(title = { Text(stringResource(R.string.screenshot_translate_vision_model)) }) {
                    item(
                        supportingContent = { Text(supportingText) },
                        trailingContent = {
                            ModelSelector(
                                modelId = explicitId,
                                providers = settings.providers,
                                type = ModelType.CHAT,
                                allowClear = true,
                                onClear = {
                                    vm.updateSettings { it.copy(translateVisionModelId = null, translateVisionCliEffort = null) }
                                },
                                modelFilter = visionModelFilter,
                                currentCliEffort = settings.translateVisionCliEffort,
                                onSelectWithEffort = { selected, effort ->
                                    vm.updateSettings { it.copy(translateVisionModelId = selected.id, translateVisionCliEffort = effort) }
                                },
                            )
                        },
                        searchKey = R.string.screenshot_translate_vision_model,
                    ) {
                        Text(stringResource(R.string.screenshot_translate_vision_model))
                    }
                }
            }

            // 3. Offline OCR (PaddleOCR) model management
            item {
                OfflineOcrCard(
                    state = ocrState,
                    onDownload = { ocrRuntime.startDownload() },
                    onCancel = { ocrRuntime.cancelDownload() },
                    onDelete = { scope.launch { ocrRuntime.deleteModel() } },
                )
            }

            // 4. Screen capture channel status & shortcuts
            item {
                val captureStatusText = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && a11yStatus.canTakeScreenshot) {
                    stringResource(R.string.screenshot_translate_capture_a11y_ready)
                } else {
                    stringResource(R.string.screenshot_translate_capture_projection)
                }
                val autoWatchReady = a11yStatus.canObserveWindows() &&
                    (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || a11yStatus.canTakeScreenshot)
                val autoWatchStatusText = when {
                    autoWatchReady && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                        stringResource(R.string.auto_translate_status_window_ready)
                    autoWatchReady ->
                        stringResource(R.string.auto_translate_status_legacy_ready)
                    else ->
                        stringResource(R.string.auto_translate_status_a11y_needed)
                }
                CardGroup(title = { Text(stringResource(R.string.screenshot_translate_capture_status_title)) }) {
                    item(
                        supportingContent = { Text(captureStatusText) },
                        searchKey = R.string.screenshot_translate_capture_status_title,
                    ) {
                        Text(stringResource(R.string.screenshot_translate_capture_status_title))
                    }
                    item(
                        supportingContent = { Text(autoWatchStatusText) },
                        searchKey = R.string.assistive_auto_screen_translate,
                    ) {
                        Text(stringResource(R.string.assistive_auto_screen_translate))
                    }
                    if (!autoWatchReady || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !a11yStatus.canTakeScreenshot)) {
                        item(
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS)
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                            },
                            trailingContent = { Icon(HugeIcons.ArrowRight01, null, Modifier.size(18.dp)) },
                        ) {
                            Text(stringResource(R.string.screenshot_translate_capture_open_a11y))
                        }
                    }
                    item(
                        onClick = { nav.navigate(Screen.SettingModels) },
                        trailingContent = { Icon(HugeIcons.ArrowRight01, null, Modifier.size(18.dp)) },
                    ) {
                        Text(stringResource(R.string.screenshot_translate_open_default_models))
                    }
                }
            }
        }
    }
}

@Composable
private fun OfflineOcrCard(
    state: OfflineOcrModelState,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
) {
    val statusText = when (state) {
        OfflineOcrModelState.NotInstalled -> stringResource(R.string.screenshot_translate_offline_not_installed)
        is OfflineOcrModelState.Downloading -> stringResource(
            R.string.screenshot_translate_offline_downloading,
            state.currentFileIndex,
            state.totalFiles,
            (state.progress * 100f).toInt().coerceIn(0, 100),
        )
        OfflineOcrModelState.Verifying -> stringResource(R.string.screenshot_translate_offline_verifying)
        is OfflineOcrModelState.Ready -> stringResource(
            R.string.screenshot_translate_offline_ready,
            formatMegabytes(state.sizeBytes),
        )
        is OfflineOcrModelState.Error -> when (state.reason) {
            OfflineOcrErrorReason.NETWORK -> stringResource(R.string.screenshot_translate_offline_error_network)
            OfflineOcrErrorReason.CHECKSUM_MISMATCH -> stringResource(R.string.screenshot_translate_offline_error_checksum)
            OfflineOcrErrorReason.STORAGE -> stringResource(R.string.screenshot_translate_offline_error_storage)
            OfflineOcrErrorReason.CANCELLED -> stringResource(R.string.screenshot_translate_offline_not_installed)
        }
    }

    CardGroup(title = { Text(stringResource(R.string.screenshot_translate_offline_title)) }) {
        item(
            supportingContent = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(stringResource(R.string.screenshot_translate_offline_langs))
                    Text(
                        text = statusText,
                        color = if (state is OfflineOcrModelState.Error && state.reason != OfflineOcrErrorReason.CANCELLED) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.testTag("setting_translate_offline_status"),
                    )
                    if (state is OfflineOcrModelState.Downloading) {
                        LinearProgressIndicator(
                            progress = { state.progress.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else if (state is OfflineOcrModelState.Verifying) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        when (state) {
                            OfflineOcrModelState.NotInstalled, is OfflineOcrModelState.Error -> {
                                Button(
                                    onClick = onDownload,
                                    modifier = Modifier.testTag("setting_translate_offline_download"),
                                ) {
                                    Icon(HugeIcons.Download01, null, Modifier.size(16.dp))
                                    Text(
                                        text = stringResource(R.string.screenshot_translate_offline_download),
                                        modifier = Modifier.padding(start = 6.dp),
                                    )
                                }
                            }
                            is OfflineOcrModelState.Downloading -> {
                                OutlinedButton(
                                    onClick = onCancel,
                                    modifier = Modifier.testTag("setting_translate_offline_cancel"),
                                ) {
                                    Icon(HugeIcons.Cancel01, null, Modifier.size(16.dp))
                                    Text(
                                        text = stringResource(R.string.cancel),
                                        modifier = Modifier.padding(start = 6.dp),
                                    )
                                }
                            }
                            OfflineOcrModelState.Verifying -> Unit
                            is OfflineOcrModelState.Ready -> {
                                FilledTonalButton(
                                    onClick = onDownload,
                                    modifier = Modifier.testTag("setting_translate_offline_redownload"),
                                ) {
                                    Icon(HugeIcons.Download01, null, Modifier.size(16.dp))
                                    Text(
                                        text = stringResource(R.string.screenshot_translate_offline_redownload),
                                        modifier = Modifier.padding(start = 6.dp),
                                    )
                                }
                                OutlinedButton(
                                    onClick = onDelete,
                                    modifier = Modifier.testTag("setting_translate_offline_delete"),
                                ) {
                                    Icon(HugeIcons.Delete01, null, Modifier.size(16.dp))
                                    Text(
                                        text = stringResource(R.string.screenshot_translate_offline_delete),
                                        modifier = Modifier.padding(start = 6.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            },
            searchKey = R.string.screenshot_translate_offline_title,
        ) {
            Text(stringResource(R.string.screenshot_translate_offline_title))
        }
    }
}

private fun formatMegabytes(bytes: Long): String =
    String.format(Locale.ROOT, "%.1f MB", bytes.toDouble() / (1024.0 * 1024.0))

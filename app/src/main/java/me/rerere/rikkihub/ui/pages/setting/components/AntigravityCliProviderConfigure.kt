package me.rerere.rikkihub.ui.pages.setting.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.ai.provider.ProviderSetting.AntigravityCli
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.DragDropHorizontal
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.service.autotranslate.AutoScreenTranslateController
import me.rerere.rikkihub.ui.components.ai.*
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.Switch
import me.rerere.rikkihub.ui.components.ui.Tag
import me.rerere.rikkihub.ui.components.ui.TagType
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon
import org.koin.compose.koinInject
import sh.calvin.reorderable.ReorderableColumn
import kotlin.uuid.Uuid

internal fun Settings.cliReferenceCount(provider: AntigravityCli): Int {
    val ids = provider.models.mapTo(hashSetOf()) { it.id }
    return listOf(chatModelId, fastModelId, titleModelId, translateModeId, translateVisionModelId, ocrModelId,
        compression.modelId, memoryDream.modelId, promptPolish.modelId, qubagu.refineModelId,
        zaizao.modelId, tuiqiao.defaultModelId).count { it in ids } +
        tuiqiao.roles.count { it.modelId in ids } +
        assistiveBall.quickInstructions.count { it.modelId?.let(Uuid::parseOrNull) in ids } +
        assistants.sumOf { assistant ->
            listOf(assistant.chatModelId, assistant.collaboration?.stewardModelId?.let(Uuid::parseOrNull),
                assistant.subagents.genericDefaults?.modelId?.let(Uuid::parseOrNull)).count { it in ids }
        }
}

@Composable
internal fun AntigravityCliProviderConfigure(
    settings: Settings,
    provider: AntigravityCli,
    modifier: Modifier,
    onEditProviderAvatar: () -> Unit = {},
    onPickImage: ((android.net.Uri) -> Unit) -> Unit = {},
    onCommitModelAvatar: suspend (me.rerere.ai.provider.Model, me.rerere.ai.provider.AIAvatar?) -> Boolean = { _, _ -> false },
    update: ((AntigravityCli) -> AntigravityCli) -> Unit,
) {
    var avatarEditingModel by remember { mutableStateOf<me.rerere.ai.provider.Model?>(null) }
    avatarEditingModel?.let { target ->
        val liveModel = provider.models.find { it.id == target.id } ?: target
        me.rerere.rikkihub.ui.components.ui.AIAvatarPickerSheet(
            name = liveModel.modelId.ifBlank { liveModel.displayName },
            currentAvatar = liveModel.avatar,
            providerAvatar = provider.avatar,
            onPickImage = onPickImage,
            onDismiss = { avatarEditingModel = null },
            onCommit = { nextAvatar -> onCommitModelAvatar(liveModel, nextAvatar) },
        )
    }
    val controls = cliCatalogControls(settings, provider)
    val nav = LocalNavController.current
    val usesKey = settings.builtInCliEnvOverrides.firstOrNull { it.id == CliAgent.AGY }
        ?.envVars?.any { it.name == "GEMINI_API_KEY" && it.value.isNotBlank() } == true
    val latestUpdate by rememberUpdatedState(update)
    val current by rememberUpdatedState(provider)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val small = MaterialTheme.typography.bodySmall
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            me.rerere.rikkihub.ui.components.ui.AIAvatarEditorRow(
                name = provider.name,
                avatar = provider.avatar,
                onClick = onEditProviderAvatar,
                modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
            )
            Row(Modifier.fillMaxWidth().heightIn(min = 42.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.agy_show), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(checked = provider.enabled, modifier = Modifier.scale(0.86f),
                    onCheckedChange = { enabled -> update { it.copy(enabled = enabled) } },
                    contentDescription = stringResource(R.string.agy_show))
            }
            if (!provider.enabled) {
                val references = remember(settings) { settings.cliReferenceCount(provider) }
                if (references > 0) {
                    val auto = koinInject<AutoScreenTranslateController>()
                    val watch by auto.uiState.collectAsStateWithLifecycle()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.agy_references, references), Modifier.weight(1f), style = small, color = muted)
                        if (watch.isActive && provider.models.any {
                            it.id == settings.translateModeId || it.id == settings.translateVisionModelId
                        }) CliChoiceChip(stringResource(R.string.agy_stop_auto), false, auto::stopAsync)
                    }
                }
            }
            CliHostPicker(controls, inline = true)
            if (usesKey) {
                Text(stringResource(R.string.agy_key), style = small, color = MaterialTheme.colorScheme.primary)
                CliChoiceChip(stringResource(R.string.agy_cli_settings), false, { nav.navigate(Screen.SettingCli) })
            } else {
                Text(stringResource(if (controls.current?.hasLogin == true) R.string.agy_account else R.string.agy_unverified),
                    style = small, color = muted)
            }
            if (provider.refreshError != null || provider.models.isEmpty() || provider.needsBinding) {
                CliCatalogStatus(provider, controls)
            } else {
                Row(Modifier.heightIn(min = 42.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CliChoiceChip(stringResource(R.string.agy_configure), false, controls.configure)
                    CliChoiceChip(stringResource(if (controls.refreshing) R.string.agy_loading else R.string.cli_agy_refresh),
                        false, { controls.refresh(provider.hostId) }, enabled = !controls.refreshing)
                }
            }
            Text(stringResource(R.string.agy_notice), style = MaterialTheme.typography.labelSmall, color = muted)
            ReorderableColumn(
                list = provider.models,
                onSettle = { from, to ->
                    val order = current.models.toMutableList().apply { add(to, removeAt(from)) }.map { it.id }
                    latestUpdate { latest ->
                        latest.copy(models = latest.models.sortedBy { order.indexOf(it.id).takeIf { i -> i >= 0 } ?: Int.MAX_VALUE })
                    }
                },
            ) { _, model, _ ->
                key(model.id) {
                    ReorderableItem {
                        val info = provider.catalog[model.modelId]
                        var editing by remember { mutableStateOf(false) }
                        var name by remember(model.displayName) { mutableStateOf(model.displayName) }
                        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            Row(Modifier.heightIn(min = 42.dp), verticalAlignment = Alignment.CenterVertically) {
                                AppIcon(HugeIcons.DragDropHorizontal, null, Modifier.size(36.dp).draggableHandle().padding(7.dp))
                                me.rerere.rikkihub.ui.components.ui.AutoAIIcon(
                                    model = model,
                                    providerAvatar = provider.avatar,
                                    modifier = Modifier
                                        .padding(end = 8.dp)
                                        .size(28.dp)
                                        .clickable { avatarEditingModel = model },
                                )
                                if (editing) {
                                    OutlinedTextField(name, { name = it }, Modifier.weight(1f), singleLine = true,
                                        label = { Text(stringResource(R.string.setting_provider_page_model_display_name)) })
                                    CliChoiceChip(stringResource(R.string.common_save), false, {
                                        update { it.editModel(model.copy(displayName = name.trim().ifEmpty { model.modelId })) }
                                        editing = false
                                    })
                                } else {
                                    Column(Modifier.weight(1f).clickable { editing = true }) {
                                        Text(model.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                            style = MaterialTheme.typography.bodyMedium)
                                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                            provider.issue(model.modelId, null)?.let { Text(stringResource(it), style = small) }
                                                ?: info?.let {
                                                    Tag(type = TagType.INFO) { Text(stringResource(it.visionLabel())) }
                                                    if (it.toolHandoff) Tag(type = TagType.SUCCESS) { Text(stringResource(R.string.setting_provider_page_tool)) }
                                                }
                                        }
                                    }
                                    CliChoiceChip(stringResource(R.string.common_rename), false, { editing = true })
                                }
                            }
                            if (!info?.efforts.isNullOrEmpty()) {
                                Row(Modifier.padding(start = 36.dp).horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    info.efforts.forEach {
                                        Tag(type = if (it.id == info.defaultEffortId) TagType.SUCCESS else TagType.INFO) { Text(it.label) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

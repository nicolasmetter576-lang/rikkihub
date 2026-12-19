package me.rerere.rikkihub.ui.pages.setting

import me.rerere.rikkihub.ui.components.ai.CliParameters
import me.rerere.rikkihub.ui.components.ai.cliFor
import me.rerere.rikkihub.data.datastore.chatEffort
import me.rerere.rikkihub.data.datastore.getCurrentChatModel
import me.rerere.rikkihub.ui.theme.LocalFinishes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import me.rerere.ai.provider.ModelType
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.ai.book.BookConfig
import me.rerere.rikkihub.data.book.BookStore
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.ui.components.ai.ModelSelector
import me.rerere.rikkihub.ui.components.ai.ReasoningButton
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.CommitOnDoneTextField
import me.rerere.rikkihub.ui.components.ui.rememberSettingSearchListState
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.utils.plus
import me.rerere.workspace.WorkspaceStorageArea
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

/** 作品设置：作品功能（找别称、反向大纲、节拍）用的模型、生成参数与使用说明。 */
@Composable
fun SettingBookPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val config = settings.book
    val navController = LocalNavController.current
    val repository = koinInject<WorkspaceRepository>()
    val store = koinInject<BookStore>()
    val books by remember(repository, store) {
        repository.listFlow().map { workspaces ->
            workspaces.filter { it.bookMode && !it.remoteEnabled }
        }.distinctUntilChanged().map { workspaces ->
            workspaces.map { workspace ->
                val chapter = try {
                    store.resumeChapter(workspace.id)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                workspace to chapter
            }.sortedByDescending { it.second?.modifiedAt }
        }
    }.collectAsStateWithLifecycle(initialValue = emptyList(), minActiveState = Lifecycle.State.RESUMED)
    Scaffold(
        topBar = {
            AppTopBar(
                title = { Text(stringResource(R.string.book_settings_title)) },
                navigationIcon = { BackButton() },
            )
        },
        containerColor = LocalFinishes.current.linen,
    ) { contentPadding ->
        LazyColumn(
            state = rememberSettingSearchListState(Screen.SettingBook),
            modifier = Modifier.fillMaxSize(),
            contentPadding = contentPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (books.isNotEmpty()) item("continue") {
                CardGroup(modifier = Modifier.padding(horizontal = AppSpacing.xxs)) {
                    books.forEach { (workspace, chapter) ->
                        item(
                            onClick = {
                                navController.navigate(
                                    if (chapter == null) Screen.WorkspaceDetail(workspace.id)
                                    else Screen.WorkspaceFileEditor(workspace.id, WorkspaceStorageArea.FILES.name, chapter.path),
                                )
                            },
                            trailingContent = { SettingNavArrow() },
                        ) {
                            Text(
                                if (chapter == null) workspace.name
                                else stringResource(R.string.book_settings_continue, chapter.title, chapter.number),
                            )
                        }
                    }
                }
            }
            item {
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    title = { Text(stringResource(R.string.zaizao_config_section_model)) },
                ) {
                    val activeId = config.modelId ?: settings.getCurrentChatModel()?.id
                    val cli = settings.providers.cliFor(activeId)
                    item(
                        headlineContent = {
                            ModelSelector(
                                modelId = if (cli == null) config.modelId else activeId,
                                providers = settings.providers,
                                type = ModelType.CHAT,
                                allowClear = config.modelId != null,
                                currentCliEffort = if (config.modelId == null) settings.chatEffort() else config.cliEffort,
                                onSelectWithEffort = { model, effort ->
                                    val id = model.takeIf { it.modelId.isNotBlank() }?.id
                                    vm.updateBook { it.copy(modelId = id, cliEffort = effort) }
                                },
                                modifier = Modifier.testTag("book-model"),
                            )
                        },
                        supportingContent = {
                            val missing = config.modelId != null && settings.findModelById(config.modelId) == null
                            Text(
                                stringResource(if (missing) R.string.zaizao_model_missing else R.string.zaizao_model_hint),
                                color = if (missing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                    )
                    if (cli != null) {
                        item(headlineContent = {
                            CliParameters(cli, activeId, if (config.modelId == null) settings.chatEffort() else config.cliEffort) { effort ->
                                vm.updateBook { it.copy(modelId = activeId, cliEffort = effort) }
                            }
                        })
                    } else {
                        item(
                            headlineContent = { Text(stringResource(R.string.zaizao_reasoning)) },
                            trailingContent = {
                                ReasoningButton(
                                    reasoningLevel = config.reasoningLevel,
                                    onUpdateReasoningLevel = { level -> vm.updateBook { it.copy(reasoningLevel = level) } },
                                )
                            },
                            searchKey = R.string.zaizao_reasoning,
                        )
                        item(
                            headlineContent = {
                                CommitOnDoneTextField(
                                    value = config.temperature?.toString().orEmpty(),
                                    onCommit = { text ->
                                        val value = text.trim().toFloatOrNull()
                                        if (text.isBlank()) vm.updateBook { it.copy(temperature = null) }
                                        else if (value != null && value in BookConfig.MIN_TEMPERATURE..BookConfig.MAX_TEMPERATURE) {
                                            vm.updateBook { it.copy(temperature = value) }
                                        }
                                    },
                                    label = { Text(stringResource(R.string.zaizao_temperature)) },
                                    singleLine = true,
                                    isError = { text ->
                                        text.isNotBlank() && text.trim().toFloatOrNull()?.let { it in BookConfig.MIN_TEMPERATURE..BookConfig.MAX_TEMPERATURE } != true
                                    },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                    modifier = Modifier.fillMaxWidth().testTag("book-temperature"),
                                )
                            },
                        )
                    }
                }
            }
            item("guide") {
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    title = { Text(stringResource(R.string.book_settings_guide_title)) },
                ) {
                    item(
                        onClick = { navController.navigate(Screen.Workspaces) },
                        supportingContent = { Text(stringResource(R.string.book_settings_guide_open_desc)) },
                        trailingContent = { SettingNavArrow() },
                    ) { Text(stringResource(R.string.book_settings_guide_open_title)) }
                    item(
                        supportingContent = { Text(stringResource(R.string.book_settings_guide_model_desc)) },
                    ) { Text(stringResource(R.string.book_settings_guide_model_title)) }
                    item(
                        supportingContent = { Text(stringResource(R.string.book_settings_guide_features_desc)) },
                    ) { Text(stringResource(R.string.book_settings_guide_features_title)) }
                    item(
                        supportingContent = { Text(stringResource(R.string.book_settings_guide_backup_desc)) },
                    ) { Text(stringResource(R.string.book_settings_guide_backup_title)) }
                }
            }
        }
    }
}

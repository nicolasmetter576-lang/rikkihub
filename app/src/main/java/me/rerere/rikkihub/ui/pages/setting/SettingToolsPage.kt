package me.rerere.rikkihub.ui.pages.setting

import me.rerere.rikkihub.ui.components.ui.switchItem
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.components.ui.rememberSettingSearchListState
import me.rerere.rikkihub.ui.theme.AppSpacing
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.material3.Scaffold
import me.rerere.rikkihub.ui.components.ui.Slider
import me.rerere.rikkihub.ui.components.ui.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import me.rerere.rikkihub.data.projects.ProjectStore
import me.rerere.rikkihub.ui.context.LocalToaster
import org.koin.compose.koinInject
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.ai.tools.BuiltinToolCatalog
import me.rerere.rikkihub.data.ai.tools.BuiltinToolCategory
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.BuiltinToolSpec
import me.rerere.rikkihub.data.ai.tools.MAX_PARALLEL_TOOL_CALLS
import me.rerere.rikkihub.data.ai.tools.ToolConcurrencyDefaults
import me.rerere.rikkihub.data.ai.tools.ToolExecutionConfig
import me.rerere.rikkihub.data.ai.tools.isBuiltinParallel
import me.rerere.rikkihub.data.ai.tools.ToolOverride
import me.rerere.rikkihub.data.ai.prompts.promptTexts
import me.rerere.rikkihub.data.ai.tools.resolvedDescription
import me.rerere.rikkihub.data.ai.tools.resolvedSystemPrompt
import me.rerere.rikkihub.data.ai.tools.resolvedName
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.utils.plus
import org.koin.androidx.compose.koinViewModel

@Composable
fun SettingToolsPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val projects = koinInject<ProjectStore>()
    val projectState by projects.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val failed = stringResource(R.string.wp_unavailable)
    val navController = LocalNavController.current
    val texts = remember(settings) { settings.promptTexts() }

    Scaffold(
        topBar = {
            AppTopBar(
                title = { Text(stringResource(R.string.setting_page_tools)) },
                navigationIcon = { BackButton() },
            )
        },
        containerColor = LocalFinishes.current.linen,
    ) { contentPadding ->
        LazyColumn(
            state = rememberSettingSearchListState(Screen.SettingTools),
            modifier = Modifier.fillMaxSize(),
            contentPadding = contentPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item("tool_execution") {
                val execution = settings.toolExecution
                // 在最新的配置上只改这一个开关/数值
                fun save(transform: (ToolExecutionConfig) -> ToolExecutionConfig) =
                    vm.updateSettings { latest -> latest.copy(toolExecution = transform(latest.toolExecution)) }
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    title = { Text(stringResource(R.string.setting_page_tools_execution_title)) },
                ) {
                    switchItem(
                        headlineContent = { Text(stringResource(R.string.setting_page_tools_parallel)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_tools_parallel_desc)) },
                        checked = execution.parallel,
                        onCheckedChange = { checked -> save { it.copy(parallel = checked) } },
                        searchKey = R.string.setting_page_tools_parallel,
                    )
                    if (execution.parallel) {
                        item(
                            headlineContent = {
                                Text(
                                    stringResource(
                                        R.string.setting_page_tools_max_parallel,
                                        execution.effectiveLimit(),
                                    )
                                )
                            },
                            supportingContent = {
                                Slider(
                                    value = execution.effectiveLimit().toFloat(),
                                    onValueChange = { value ->
                                        val next = value.toInt().coerceIn(1, MAX_PARALLEL_TOOL_CALLS)
                                        if (next != execution.maxParallel) save { it.copy(maxParallel = next) }
                                    },
                                    valueRange = 1f..MAX_PARALLEL_TOOL_CALLS.toFloat(),
                                    steps = MAX_PARALLEL_TOOL_CALLS - 2,
                                )
                            },
                        )
                    }
                }
            }
            item("project_auto") {
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    title = { Text(stringResource(R.string.work_access)) },
                ) {
                    switchItem(
                        headlineContent = { Text(stringResource(R.string.wp_global_auto)) },
                        supportingContent = { Text(stringResource(R.string.wp_rules_help)) },
                        checked = projectState.defaultAuto,
                        onCheckedChange = { checked ->
                            scope.launch {
                                try {
                                    projects.change { it.copy(defaultAuto = checked) }
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (ex: Exception) {
                                    toaster.show(ex.message ?: failed)
                                }
                            }
                        },
                        searchKey = R.string.wp_global_auto,
                    )
                }
            }
            BuiltinToolCatalog.grouped().forEach { (category, specs) ->
                item(category.name) {
                    CardGroup(
                        modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                        title = { Text(categoryTitle(category)) },
                    ) {
                        specs.forEach { spec ->
                            item(
                                onClick = { navController.navigate(Screen.SettingToolDetail(spec.id)) },
                                searchKey = collaborationLabel(spec.id),
                                headlineContent = {
                                    Text(
                                        toolTitle(spec, settings.toolOverrides)
                                    )
                                },
                                supportingContent = {
                                    Text(
                                        text = if (category == BuiltinToolCategory.COLLABORATION && !spec.isTool) {
                                            spec.resolvedSystemPrompt(settings.toolOverrides, texts)
                                        } else spec.resolvedDescription(settings.toolOverrides, texts),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SettingToolDetailPage(id: String, vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val spec = BuiltinToolCatalog[id]

    Scaffold(
        topBar = {
            AppTopBar(
                title = {
                    Text(
                        spec?.let {
                            toolTitle(it, settings.toolOverrides)
                        } ?: id
                    )
                },
                navigationIcon = { BackButton() },
            )
        },
        containerColor = LocalFinishes.current.linen,
    ) { contentPadding ->
        if (spec == null) {
            Text(
                text = stringResource(R.string.setting_page_tools_not_found),
                modifier = Modifier.padding(contentPadding).padding(AppSpacing.sm),
            )
            return@Scaffold
        }

        val override = settings.toolOverrides[spec.id]
        val name = override?.name ?: spec.defaultName
        val texts = remember(settings) { settings.promptTexts() }
        val description = override?.description ?: spec.resolvedDescription(emptyMap(), texts)
        val systemPrompt = override?.systemPrompt ?: spec.resolvedSystemPrompt(emptyMap(), texts)

        fun save(next: ToolOverride?) {
            // 在最新的覆盖表上只改这一个工具
            vm.updateSettings { latest ->
                val updated = latest.toolOverrides.toMutableMap()
                if (next == null || next.isBlank()) {
                    updated.remove(spec.id)
                } else {
                    updated[spec.id] = next
                }
                latest.copy(toolOverrides = updated)
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(contentPadding)
                .padding(horizontal = AppSpacing.sm)
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = stringResource(R.string.setting_page_tools_stable_id, spec.id),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (spec.isTool && spec.id !in ToolConcurrencyDefaults.exclusiveIds) {
                ToolParallelSwitch(
                    id = spec.id,
                    execution = settings.toolExecution,
                    onChange = { transform ->
                        vm.updateSettings { latest -> latest.copy(toolExecution = transform(latest.toolExecution)) }
                    },
                )
            }
            if (spec.isTool && spec.renamable) {
                val resolvedName = spec.resolvedName(settings.toolOverrides)
                val reserved = name.isNotBlank() && name.trim() != resolvedName
                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        save(
                            (override ?: ToolOverride()).copy(
                                name = it,
                                description = override?.description,
                                systemPrompt = override?.systemPrompt,
                            )
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.setting_page_tools_name)) },
                    isError = reserved,
                    singleLine = true,
                )
                if (reserved) {
                    Text(
                        stringResource(R.string.setting_page_tools_reserved_name, resolvedName),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            if (spec.category == BuiltinToolCategory.COLLABORATION && !spec.isTool) {
                Text(
                    stringResource(if (spec.id == BuiltinToolIds.FUSION_ASSISTANT_SYSTEM)
                        R.string.setting_page_tools_fusion_assistant_help else R.string.setting_page_tools_trine_steward_help),
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else {
                OutlinedTextField(
                    value = description,
                    onValueChange = { save((override ?: ToolOverride()).copy(description = it)) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.setting_page_tools_definition)) },
                    minLines = 4,
                    maxLines = 12,
                )
            }
            if (spec.id == BuiltinToolIds.INVOKE_SPECIALIST || spec.id == BuiltinToolIds.DISPATCH_SPECIALIST) {
                Text(
                    text = stringResource(R.string.setting_page_tools_specialist_directory_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (spec.id == BuiltinToolIds.COORDINATE) {
                Text(
                    stringResource(R.string.setting_page_tools_coordinate_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (spec.defaultSystemPrompt != null) {
                OutlinedTextField(
                    value = systemPrompt,
                    onValueChange = {
                        save(
                            (override ?: ToolOverride()).copy(
                                name = override?.name,
                                description = override?.description,
                                systemPrompt = it,
                            )
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.setting_page_tools_system_prompt)) },
                    minLines = 6,
                    maxLines = 16,
                )
            }
            if (spec.placeholders.isNotEmpty()) {
                Text(
                    text = stringResource(
                        R.string.setting_page_tools_placeholders,
                        spec.placeholders.joinToString(", ") { "{{$it}}" },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = { save(null) }) {
                Text(stringResource(R.string.setting_model_page_reset_to_default))
            }
        }
    }
}

/**
 * 单个内置工具的「可并行执行」开关。和默认值相同时不存覆盖（以后默认分类调整能跟上）。
 */
@Composable
private fun ToolParallelSwitch(
    id: String,
    execution: ToolExecutionConfig,
    onChange: ((ToolExecutionConfig) -> ToolExecutionConfig) -> Unit,
) {
    val default = id in ToolConcurrencyDefaults.PARALLEL_BY_DEFAULT
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(stringResource(R.string.setting_page_tools_tool_parallel), style = MaterialTheme.typography.titleSmall)
            Text(
                text = stringResource(
                    if (default) R.string.setting_page_tools_tool_parallel_default_on
                    else R.string.setting_page_tools_tool_parallel_default_off
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (ToolConcurrencyDefaults.argumentFilter(id) != null) {
                Text(
                    text = stringResource(R.string.setting_page_tools_tool_parallel_view_only),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!execution.parallel) {
                Text(
                    text = stringResource(R.string.setting_page_tools_tool_parallel_off_globally),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        Switch(
            checked = execution.isBuiltinParallel(id),
            onCheckedChange = { checked ->
                onChange { latest ->
                    val overrides = latest.parallelOverrides.toMutableMap()
                    if (checked == default) overrides.remove(id) else overrides[id] = checked
                    latest.copy(parallelOverrides = overrides)
                }
            },
        )
    }
}

private fun collaborationLabel(id: String): Int? = when (id) {
    BuiltinToolIds.COMPANION_REQUEST -> R.string.setting_page_tools_companion_request
    BuiltinToolIds.COORDINATE -> R.string.setting_page_tools_coordinate
    BuiltinToolIds.INVOKE_SPECIALIST -> R.string.setting_page_tools_invoke_specialist
    BuiltinToolIds.DISPATCH_SPECIALIST -> R.string.setting_page_tools_dispatch_specialist
    BuiltinToolIds.PUBLISH_REPORT -> R.string.setting_page_tools_publish_report
    BuiltinToolIds.FUSION_ASSISTANT_SYSTEM -> R.string.setting_page_tools_fusion_assistant_system
    BuiltinToolIds.TRINE_STEWARD_SYSTEM -> R.string.setting_page_tools_trine_steward_system
    else -> null
}

/** 作品模式的说明变体显示它所属工具的名字；系统提示没有名字，按条目显示。 */
@Composable
private fun toolTitle(spec: BuiltinToolSpec, overrides: Map<String, ToolOverride>): String {
    collaborationLabel(spec.id)?.let { return stringResource(it) }
    val tool = if (spec.isTool) spec else spec.variantOf?.let { BuiltinToolCatalog[it] }?.takeIf { it.isTool }
    return tool?.resolvedName(overrides) ?: when (spec.id) {
        BuiltinToolIds.BOARD_STEWARD_SYSTEM -> stringResource(R.string.setting_page_tools_board_steward_system)
        BuiltinToolIds.BOARD_WORKER_SYSTEM -> stringResource(R.string.setting_page_tools_board_worker_system)
        else -> stringResource(R.string.setting_page_tools_workspace_reminder)
    }
}

@Composable
private fun categoryTitle(category: BuiltinToolCategory): String = when (category) {
    BuiltinToolCategory.LOCAL -> stringResource(R.string.setting_page_tools_category_local)
    BuiltinToolCategory.WORKSPACE -> stringResource(R.string.setting_page_tools_category_workspace)
    BuiltinToolCategory.BOOK_ZH -> stringResource(R.string.setting_page_tools_category_book_zh)
    BuiltinToolCategory.BOOK_EN -> stringResource(R.string.setting_page_tools_category_book_en)
    BuiltinToolCategory.SEARCH -> stringResource(R.string.setting_page_tools_category_search)
    BuiltinToolCategory.MEMORY -> stringResource(R.string.setting_page_tools_category_memory)
    BuiltinToolCategory.CONVERSATION -> stringResource(R.string.setting_page_tools_category_conversation)
    BuiltinToolCategory.SKILLS -> stringResource(R.string.setting_page_tools_category_skills)
    BuiltinToolCategory.CREATOR -> stringResource(R.string.creator_skill_title)
    BuiltinToolCategory.BOARD -> stringResource(R.string.setting_page_tools_category_board)
    BuiltinToolCategory.COLLABORATION -> stringResource(R.string.setting_page_tools_category_collaboration)
}

package me.rerere.rikkihub.ui.pages.setting

import me.rerere.ai.provider.ProviderSetting
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import me.rerere.rikkihub.ui.components.ui.directorySelection
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Regex
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.isNotConfigured
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.SettingSearchTarget
import me.rerere.rikkihub.ui.components.ui.switchItem
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalDetail
import me.rerere.rikkihub.ui.context.LocalDirectory
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.theme.AccentMark
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.Glyph
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.TitleGlyph
import me.rerere.rikkihub.ui.theme.finish
import me.rerere.rikkihub.ui.theme.titleColors
import me.rerere.rikkihub.ui.theme.titleSurface
import me.rerere.rikkihub.ui.theme.AppCompactTopBarHeight
import me.rerere.rikkihub.web.WebServerManager
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

@Composable
fun SettingPage(vm: SettingVM = koinViewModel()) {
    val navController = LocalNavController.current
    val settings = LocalSettings.current
    var query by rememberSaveable { mutableStateOf("") }
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val candidates = remember(configuration) { settingSearchCandidates(context) }
    val results = remember(candidates, query) { matchSettingSearch(candidates, query) }

    var searching by rememberSaveable { mutableStateOf(false) }
    val face = LocalFinishes.current
    val directory = LocalDirectory.current
    var searchFocused by remember { mutableStateOf(false) }
    var requestSearchFocus by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val groupsState = rememberLazyListState()
    val resultsState = rememberLazyListState()
    val cancelSearch = { query = ""; searching = false }
    BackHandler(enabled = searching && (!directory || searchFocused), onBack = cancelSearch)
    Scaffold(
        topBar = {
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides AppCompactTopBarHeight) {
                CenterAlignedTopAppBar(
                    modifier = Modifier.titleSurface(),
                    title = {
                        if (searching) {
                            SettingSearchField(
                                query, {
                                    query = it
                                    resultsState.requestScrollToItem(0)
                                },
                                stringResource(R.string.setting_page_search_placeholder),
                                autoFocus = requestSearchFocus,
                                onFocus = {
                                    searchFocused = it
                                    if (it) requestSearchFocus = false
                                },
                            )
                        } else Text(stringResource(R.string.settings), style = MaterialTheme.typography.titleMediumEmphasized)
                    },
                    navigationIcon = { BackButton(onClick = if (searching) cancelSearch else null) },
                    actions = {
                        IconButton(onClick = {
                            when {
                                !searching -> {
                                    requestSearchFocus = true
                                    searching = true
                                }
                                query.isNotEmpty() -> query = ""
                                else -> cancelSearch()
                            }
                        }) {
                            if (searching) Icon(HugeIcons.Cancel01, stringResource(R.string.setting_page_search_clear))
                            else TitleGlyph(Glyphs.Find)
                        }
                    },
                    colors = titleColors(),
                    expandedHeight = AppCompactTopBarHeight,
                )
            }
        },
        containerColor = face.linen,
    ) { innerPadding ->
        LazyColumn(
            state = if (query.isBlank()) groupsState else resultsState,
            modifier = Modifier.fillMaxSize().padding(innerPadding).consumeWindowInsets(innerPadding)
                .finish(SolidColor(face.linen), grain = face.grain * 2),
            contentPadding = PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (query.isNotBlank()) {
                item("results") {
                    if (results.isEmpty()) {
                        Text(
                            text = stringResource(R.string.setting_page_search_no_result),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
                        )
                    } else {
                        SettingSearchResults(
                            results = results,
                            settings = settings,
                            onToggle = { toggle, value -> vm.updateSettings { toggle.set(it, value) } },
                            onOpen = { result ->
                                if (searchFocused) focus.clearFocus()
                                navController.navigate(result.screen) {
                                    launchSingleTop = true
                                    settingSearch = result.searchKey?.let { SettingSearchTarget(result.screen, it) }
                                }
                            },
                        )
                    }
                }
            } else {
                if (!settings.init && settings.isNotConfigured()) {
                    item {
                        ModelSetupEntry { navController.navigate(Screen.SettingProvider) }
                    }
                }

                items(settingBlocks, key = { it.title }) { block ->
                    SettingGrid(
                        block = block,
                        onOpen = { navController.navigate(it) },
                        modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    )
                }
            }
        }
    }
}

@Composable
internal fun SettingSearchField(
    query: String,
    onChange: (String) -> Unit,
    hint: String,
    autoFocus: Boolean = true,
    onFocus: (Boolean) -> Unit = {},
) {
    val focus = remember { FocusRequester() }
    val ink = LocalContentColor.current
    BasicTextField(
        value = query,
        onValueChange = onChange,
        modifier = Modifier.fillMaxWidth().focusRequester(focus).onFocusChanged { onFocus(it.isFocused) },
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = ink),
        cursorBrush = SolidColor(ink),
        singleLine = true,
        decorationBox = { field ->
            Box {
                if (query.isEmpty()) Text(hint, color = ink.copy(alpha = .72f), style = MaterialTheme.typography.bodyLarge)
                field()
            }
        },
    )
    if (autoFocus) LaunchedEffect(Unit) { focus.requestFocus() }
}

// 设置首页入口
internal class SettingEntry(
    val icon: Glyph,
    val screen: Screen,
    // 长按另开的页面（请求日志长按进调试页）
    val longPressScreen: Screen? = null,
) {
    val title get() = icon.label
}

internal class SettingBlock(@StringRes val title: Int, val entries: List<SettingEntry>)

internal val settingBlocks = listOf(
    SettingBlock(
        R.string.setting_page_group_appearance, listOf(
            SettingEntry(Glyph("settings/setting_page_preferences_theme", R.string.setting_page_preferences_theme, R.drawable.rk_object_sun, R.drawable.rk_line_sun), Screen.SettingPreferencesTheme),
            SettingEntry(Glyph("settings/setting_page_message_display_settings", R.string.setting_page_message_display_settings, R.drawable.rk_object_messages_square, R.drawable.rk_line_messages_square), Screen.SettingMessageDisplay),
            SettingEntry(Glyph("settings/setting_page_preferences_general", R.string.setting_page_preferences_general, R.drawable.rk_object_settings_2, R.drawable.rk_line_settings_2), Screen.SettingPreferencesGeneral),
            SettingEntry(Glyph("settings/setting_page_assistive_ball", R.string.setting_page_assistive_ball, R.drawable.rk_object_picture_in_picture_2, R.drawable.rk_line_picture_in_picture_2), Screen.SettingAssistiveBall),
            SettingEntry(Glyph("settings/setting_page_root_privilege", R.string.setting_page_root_privilege, R.drawable.rk_object_shield_check, R.drawable.rk_line_shield_check), Screen.SettingRootPrivilege),
            SettingEntry(Glyph("settings/setting_page_preferences_workspace", R.string.setting_page_preferences_workspace, R.drawable.rk_object_type, R.drawable.rk_line_type), Screen.SettingPreferencesWorkspace),
        )
    ),
    SettingBlock(
        R.string.setting_page_model_and_services, listOf(
            SettingEntry(Glyph("settings/setting_page_default_model", R.string.setting_page_default_model, R.drawable.rk_object_cpu, R.drawable.rk_line_cpu), Screen.SettingModels),
            SettingEntry(Glyph("settings/setting_page_translate", R.string.setting_page_translate, R.drawable.rk_object_languages, R.drawable.rk_line_languages), Screen.SettingTranslate),
            SettingEntry(Glyph("settings/setting_page_providers", R.string.setting_page_providers, R.drawable.rk_object_server, R.drawable.rk_line_server), Screen.SettingProvider),
            SettingEntry(Glyph("settings/setting_page_search_service", R.string.setting_page_search_service, R.drawable.rk_object_globe, R.drawable.rk_line_globe), Screen.SettingSearch),
            SettingEntry(Glyph("settings/setting_page_tts_service", R.string.setting_page_tts_service, R.drawable.rk_object_audio_lines, R.drawable.rk_line_audio_lines), Screen.SettingSpeech),
            SettingEntry(Glyph("settings/setting_page_media", R.string.setting_page_media, R.drawable.rk_object_gallery_horizontal_end, R.drawable.rk_line_gallery_horizontal_end), Screen.SettingMedia),
            SettingEntry(Glyph("settings/setting_page_preferences_network", R.string.setting_page_preferences_network, R.drawable.rk_object_network, R.drawable.rk_line_network), Screen.SettingPreferencesNetwork),
            SettingEntry(Glyph("settings/setting_page_mcp", R.string.setting_page_mcp, R.drawable.rk_object_plug, R.drawable.rk_line_plug), Screen.SettingMcp),
            SettingEntry(Glyph("settings/setting_page_cc_disguise", R.string.setting_page_cc_disguise, R.drawable.rk_object_terminal, R.drawable.rk_line_terminal), Screen.SettingCCDisguise),
            SettingEntry(Glyph("settings/setting_page_cache_keep_alive", R.string.setting_page_cache_keep_alive, R.drawable.rk_object_zap, R.drawable.rk_line_zap), Screen.SettingCacheKeepAlive),
            SettingEntry(Glyph("settings/cli_title", R.string.cli_title, R.drawable.rk_object_square_terminal, R.drawable.rk_line_square_terminal), Screen.SettingCli),
        )
    ),
    SettingBlock(
        R.string.setting_page_group_conversation, listOf(
            SettingEntry(Glyph("settings/setting_page_assistant", R.string.setting_page_assistant, R.drawable.rk_object_bot, R.drawable.rk_line_bot), Screen.Assistant),
            SettingEntry(Glyph("settings/subagent_library_page_title", R.string.subagent_library_page_title, R.drawable.rk_object_users_round, R.drawable.rk_line_users_round), Screen.SettingSubagentPresets()),
            SettingEntry(Glyph("settings/assistant_page_quick_messages", R.string.assistant_page_quick_messages, R.drawable.rk_object_message_circle_more, R.drawable.rk_line_message_circle_more), Screen.QuickMessages),
            SettingEntry(Glyph("settings/prompt_page_mode_injection_tab", R.string.prompt_page_mode_injection_tab, R.drawable.rk_object_scroll_text, R.drawable.rk_line_scroll_text), Screen.Prompts(tab = 0)),
            SettingEntry(Glyph("settings/prompt_page_lorebook_tab", R.string.prompt_page_lorebook_tab, R.drawable.rk_object_book_open, R.drawable.rk_line_book_open), Screen.Prompts(tab = 1)),
            SettingEntry(Glyph("settings/prompt_page_dice_tab", R.string.prompt_page_dice_tab, R.drawable.rk_object_box, R.drawable.rk_line_box), Screen.Prompts(tab = 2)),
            SettingEntry(Glyph("settings/board_library_title", R.string.board_library_title, R.drawable.rk_object_layout_dashboard, R.drawable.rk_line_layout_dashboard), Screen.BoardLibrary()),
            SettingEntry(Glyph("settings/prompt_polish_title", R.string.prompt_polish_title, R.drawable.rk_object_feather, R.drawable.rk_line_feather), Screen.SettingPromptPolish),
            SettingEntry(Glyph("settings/global_memory_title", R.string.global_memory_title, R.drawable.rk_object_brain, R.drawable.rk_line_brain), Screen.GlobalMemory),
            SettingEntry(Glyph("settings/setting_memory_dream_title", R.string.setting_memory_dream_title, R.drawable.rk_object_moon, R.drawable.rk_line_moon), Screen.SettingMemoryDream),
            SettingEntry(Glyph("settings/setting_compression_title", R.string.setting_compression_title, R.drawable.rk_object_layers, R.drawable.rk_line_layers), Screen.SettingCompression),
            SettingEntry(Glyph("settings/image_send_title", R.string.image_send_title, R.drawable.rk_object_image, R.drawable.rk_line_image), Screen.SettingImageSend),
        )
    ),
    SettingBlock(
        R.string.extensions_page_workspace, listOf(
            SettingEntry(Glyph("settings/extensions_page_workspace", R.string.extensions_page_workspace, R.drawable.rk_object_folder, R.drawable.rk_line_folder), Screen.Workspaces),
            SettingEntry(Glyph("settings/file_manager_title", R.string.file_manager_title, R.drawable.rk_object_files, R.drawable.rk_line_files), Screen.FileManager()),
            SettingEntry(Glyph("settings/extensions_page_agent_skills", R.string.extensions_page_agent_skills, R.drawable.rk_object_puzzle, R.drawable.rk_line_puzzle), Screen.Skills),
            SettingEntry(Glyph("settings/setting_page_tools", R.string.setting_page_tools, R.drawable.rk_object_wrench, R.drawable.rk_line_wrench), Screen.SettingTools),
            SettingEntry(Glyph("settings/prompt_tpl_title", R.string.prompt_tpl_title, R.drawable.rk_object_notebook_text, R.drawable.rk_line_notebook_text), Screen.SettingPromptTemplates),
        )
    ),
    SettingBlock(
        R.string.setting_page_writing, listOf(
            SettingEntry(Glyph("settings/tuiqiao_title", R.string.tuiqiao_title, R.drawable.rk_object_pen_line, R.drawable.rk_line_pen_line), Screen.SettingTuiqiao),
            SettingEntry(Glyph("settings/zaizao_title", R.string.zaizao_title, R.drawable.rk_object_rotate_ccw, R.drawable.rk_line_rotate_ccw), Screen.SettingZaizao),
            SettingEntry(Glyph("settings/qubagu_title", R.string.qubagu_title, R.drawable.rk_object_highlighter, R.drawable.rk_line_highlighter), Screen.SettingQubagu),
            SettingEntry(Glyph("settings/distill_title", R.string.forge_shell_title, R.drawable.rk_object_book_text, R.drawable.rk_line_book_text), Screen.SettingDistill),
        )
    ),
    SettingBlock(
        R.string.setting_page_tavern, listOf(
            SettingEntry(Glyph("settings/character_page_title", R.string.character_page_title, R.drawable.rk_object_user_round, R.drawable.rk_line_user_round), Screen.Characters),
            SettingEntry(Glyph("settings/persona_page_title", R.string.persona_page_title, R.drawable.rk_object_tags, R.drawable.rk_line_tags), Screen.Persona),
            SettingEntry(Glyph("settings/tavern_global_scripts", R.string.tavern_global_scripts, R.drawable.rk_object_puzzle, R.drawable.rk_line_puzzle), Screen.GlobalTavernScripts),
            SettingEntry(Glyph("settings/regex_global_title", R.string.regex_global_title, R.drawable.rk_object_code_xml, R.drawable.rk_line_code_xml), Screen.SettingRegex),
        )
    ),
    SettingBlock(
        R.string.setting_page_data_settings, listOf(
            SettingEntry(Glyph("settings/setting_page_data_backup", R.string.setting_page_data_backup, R.drawable.rk_object_cloud_upload, R.drawable.rk_line_cloud_upload), Screen.Backup),
            SettingEntry(Glyph("settings/setting_page_chat_storage", R.string.setting_page_chat_storage, R.drawable.rk_object_paperclip, R.drawable.rk_line_paperclip), Screen.SettingFiles),
            SettingEntry(Glyph("settings/lan_sync_title", R.string.lan_sync_title, R.drawable.rk_object_network, R.drawable.rk_line_network), Screen.SettingLanSync),
            SettingEntry(Glyph("settings/setting_page_request_logs", R.string.setting_page_request_logs, R.drawable.rk_object_history, R.drawable.rk_line_history), Screen.Log, longPressScreen = Screen.Debug),
            SettingEntry(Glyph("settings/setting_page_web_server", R.string.setting_page_web_server, R.drawable.rk_object_server, R.drawable.rk_line_server), Screen.SettingWeb),
            SettingEntry(Glyph("settings/setting_page_about", R.string.setting_page_about, R.drawable.rk_object_circle_question_mark, R.drawable.rk_line_circle_question_mark), Screen.SettingAbout),
        )
    ),
)

/** 设置搜索的一条候选：页面入口（searchKey 为空）或页里的一项；path 是它所在的分块或页面 */
internal class SettingSearchCandidate(
    val title: String,
    val path: String,
    val screen: Screen,
    @StringRes val searchKey: Int? = null,
    val toggle: SettingToggle? = null,
    val aliases: String = "",
)

private fun settingSearchCandidates(context: Context): List<SettingSearchCandidate> =
    settingSearchCandidates(context::getString)

internal fun settingSearchCandidates(getString: (Int) -> String): List<SettingSearchCandidate> {
    val pages = settingBlocks.flatMap { block ->
        block.entries.map { entry ->
            SettingSearchCandidate(
                title = getString(entry.title),
                path = getString(block.title),
                screen = entry.screen,
                aliases = settingSearchAliases[entry.title].orEmpty(),
            )
        }
    }
    val pageTitles = settingBlocks.flatMap { it.entries }.associate { it.screen to getString(it.title) }
    val items = settingSearchItems.map { item ->
        SettingSearchCandidate(
            title = getString(item.title),
            path = pageTitles.getValue(item.screen),
            screen = item.screen,
            searchKey = item.title,
            toggle = item.toggle,
            aliases = settingSearchAliases[item.title].orEmpty(),
        )
    }
    val cli = SettingSearchCandidate(
        title = getString(R.string.agy_provider),
        path = pageTitles.getValue(Screen.SettingProvider),
        screen = Screen.SettingProviderDetail(ProviderSetting.AntigravityCli.ID.toString()),
        aliases = settingSearchAliases[R.string.agy_provider].orEmpty(),
    )
    val codex = SettingSearchCandidate(
        title = getString(R.string.codex_provider),
        path = pageTitles.getValue(Screen.SettingProvider),
        screen = Screen.SettingProvider,
        searchKey = R.string.codex_provider,
        aliases = settingSearchAliases.getValue(R.string.codex_provider),
    )
    return pages + cli + codex + items
}

/**
 * 空格分开的每个词都要命中标题、路径或别名。标题开头优先，其次标题包含，最后路径或别名。
 */
internal fun matchSettingSearch(candidates: List<SettingSearchCandidate>, query: String): List<SettingSearchCandidate> {
    val words = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (words.isEmpty()) return emptyList()
    return candidates
        .filter { c ->
            words.all {
                c.title.contains(it, ignoreCase = true) ||
                    c.path.contains(it, ignoreCase = true) ||
                    c.aliases.contains(it, ignoreCase = true)
            }
        }
        .sortedBy { c ->
            when {
                c.title.startsWith(words.first(), ignoreCase = true) -> 0
                words.any { c.title.contains(it, ignoreCase = true) } -> 1
                else -> 2
            }
        }
}

@Composable
private fun SettingSearchResults(
    results: List<SettingSearchCandidate>,
    settings: Settings,
    onToggle: (SettingToggle, Boolean) -> Unit,
    onOpen: (SettingSearchCandidate) -> Unit,
) {
    val webState = if (results.any { it.screen == Screen.SettingWeb && it.toggle != null }) {
        koinInject<WebServerManager>().state.collectAsStateWithLifecycle().value
    } else null
    CardGroup(modifier = Modifier.padding(horizontal = AppSpacing.xxs)) {
        results.forEach { result ->
            if (settings.titleModelId != null && result.searchKey == R.string.setting_model_page_enable_deepseek_title) return@forEach
            val toggle = result.toggle
            if (toggle != null) {
                switchItem(
                    checked = toggle.get(settings),
                    enabled = webState == null || settings.webControlEnabled(result.searchKey, webState),
                    onCheckedChange = { onToggle(toggle, it) },
                    supportingContent = { Text(result.path) },
                ) { Text(result.title) }
            } else {
                item(
                    onClick = { onOpen(result) },
                    supportingContent = { Text(result.path) },
                    trailingContent = { SettingNavArrow() },
                ) { Text(result.title) }
            }
        }
    }
}

@Composable
private fun SettingGrid(block: SettingBlock, onOpen: (Screen) -> Unit, modifier: Modifier = Modifier) {
    val face = LocalFinishes.current
    val columns = if (LocalDirectory.current) 1 else 2
    Column(modifier = modifier) {
        Row(
            Modifier.heightIn(min = 27.dp).padding(start = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            if (face.rim == Color.Transparent) AccentMark()
            Text(
                text = stringResource(block.title),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.titleSmallEmphasized.copy(fontSize = 12.sp, lineHeight = 17.sp),
            )
        }
        Column(Modifier.finish(face.group, MaterialTheme.shapes.medium, rim = face.rim, light = face.light)) {
            block.entries.chunked(columns).forEachIndexed { index, row ->
                Row(Modifier.height(IntrinsicSize.Min)) {
                    row.forEach { entry ->
                        SettingGridCell(entry, onOpen, Modifier.weight(1f).fillMaxHeight().drawBehind {
                            if (index > 0 && face.rim.alpha > 0f) {
                                drawLine(face.rim.copy(alpha = face.rim.alpha * .55f),
                                    Offset(44.dp.toPx(), 0f), Offset(size.width - 6.dp.toPx(), 0f), .75.dp.toPx())
                            }
                        })
                    }
                    if (row.size < columns) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun SettingGridCell(entry: SettingEntry, onOpen: (Screen) -> Unit, modifier: Modifier = Modifier) {
    val detail = when (val screen = LocalDetail.current) {
        Screen.SettingTheme -> Screen.SettingPreferencesTheme
        Screen.SettingPreferencesUI -> Screen.SettingMessageDisplay
        Screen.SettingPreferencesNotification -> Screen.SettingPreferencesGeneral
        else -> screen
    }
    val active = LocalDirectory.current && detail == entry.screen
    val accent = MaterialTheme.colorScheme.primary
    Row(
        modifier = modifier
            .directorySelection(active)
            .combinedClickable(
                onClick = { onOpen(entry.screen) },
                onLongClick = entry.longPressScreen?.let { screen -> { onOpen(screen) } },
            )
            .heightIn(min = 44.dp)
            .padding(horizontal = 9.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        GlyphIcon(entry.icon, null, size = 27.dp, tint = if (active) accent else MaterialTheme.colorScheme.onSurfaceVariant)
        val label = stringResource(entry.title)
        Text(
            text = label,
            color = if (active) accent else Color.Unspecified,
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 19.sp),
            autoSize = TextAutoSize.StepBased(12.5.sp, 14.sp, .5.sp),
            maxLines = if (label.length <= 7) 1 else Int.MAX_VALUE,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun SettingNavArrow() {
    GlyphIcon(
        icon = Glyphs.Forward,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun ModelSetupEntry(onClick: () -> Unit) {
    CardGroup(modifier = Modifier.padding(horizontal = AppSpacing.xxs)) {
        item(
            onClick = onClick,
            headlineContent = { Text(stringResource(R.string.setting_page_config_api_title)) },
            trailingContent = {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.setting_page_config),
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.labelLarge,
                    )
                    SettingNavArrow()
                }
            },
        )
    }
}

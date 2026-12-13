package me.rerere.rikkihub.ui.pages.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.DisplaySetting
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.rememberSettingSearchListState
import me.rerere.rikkihub.ui.components.ui.switchItem
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.AppTopBarHeight
import me.rerere.rikkihub.ui.theme.CustomColors
import me.rerere.rikkihub.utils.plus
import org.koin.androidx.compose.koinViewModel

@Composable
fun SettingPreferencesUIPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    var displaySetting by remember(settings) { mutableStateOf(settings.displaySetting) }

    fun updateDisplaySetting(setting: DisplaySetting) {
        val previous = displaySetting
        displaySetting = setting
        vm.updateDisplaySettings(previous, setting)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(stringResource(R.string.setting_page_preferences_ui))
                },
                navigationIcon = {
                    BackButton()
                },
                colors = CustomColors.topBarColors,
                expandedHeight = AppTopBarHeight,
            )
        },
        containerColor = CustomColors.topBarColors.containerColor
    ) { contentPadding ->
        LazyColumn(
            state = rememberSettingSearchListState(),
            modifier = Modifier.fillMaxSize(),
            contentPadding = contentPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    title = { Text(stringResource(R.string.setting_page_preferences_workspace)) },
                ) {
                    switchItem(
                        checked = displaySetting.workspaceMarkdownHeadingSizes,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(workspaceMarkdownHeadingSizes = it)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_workspace_markdown_sizes_desc)) },
                        searchKey = R.string.setting_display_page_workspace_markdown_sizes_title,
                    ) { Text(stringResource(R.string.setting_display_page_workspace_markdown_sizes_title)) }
                }
            }

            item {
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    title = { Text(stringResource(R.string.setting_page_code_display_settings)) },
                ) {
                    switchItem(
                        checked = displaySetting.codeBlockAutoWrap,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(codeBlockAutoWrap = it)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_code_block_auto_wrap_desc)) },
                        searchKey = R.string.setting_display_page_code_block_auto_wrap_title,
                    ) { Text(stringResource(R.string.setting_display_page_code_block_auto_wrap_title)) }
                    switchItem(
                        checked = displaySetting.codeBlockAutoCollapse,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(codeBlockAutoCollapse = it)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_code_block_auto_collapse_desc)) },
                        searchKey = R.string.setting_display_page_code_block_auto_collapse_title,
                    ) { Text(stringResource(R.string.setting_display_page_code_block_auto_collapse_title)) }
                    switchItem(
                        checked = displaySetting.showLineNumbers,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(showLineNumbers = it)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_show_line_numbers_desc)) },
                        searchKey = R.string.setting_display_page_show_line_numbers_title,
                    ) { Text(stringResource(R.string.setting_display_page_show_line_numbers_title)) }
                }
            }
        }
    }
}

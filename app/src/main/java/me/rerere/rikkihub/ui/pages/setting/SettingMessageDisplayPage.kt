package me.rerere.rikkihub.ui.pages.setting

import me.rerere.rikkihub.ui.theme.LocalFinishes
import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import me.rerere.rikkihub.ui.components.ui.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Delete02
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.datastore.ChainOfThoughtStyle
import me.rerere.rikkihub.data.datastore.ChatFontFamily
import me.rerere.rikkihub.data.datastore.DisplaySetting
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.files.FileUtils
import me.rerere.rikkihub.data.fonts.FontDownloadService
import me.rerere.rikkihub.data.fonts.downloadableFont
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.richtext.ChatMessageBody
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.CardGroupScope
import me.rerere.rikkihub.ui.components.ui.SegmentedButton
import me.rerere.rikkihub.ui.components.ui.Select
import me.rerere.rikkihub.ui.components.ui.SingleChoiceSegmentedButtonRow
import me.rerere.rikkihub.ui.components.ui.rememberSettingSearchListState
import me.rerere.rikkihub.ui.components.ui.segmentShape
import me.rerere.rikkihub.ui.components.ui.switchItem
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.pages.extensions.workspace.DownloadableFontStatus
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.rememberChatFontFamily
import me.rerere.rikkihub.ui.theme.rememberDownloadedFontFile
import me.rerere.rikkihub.ui.theme.rememberFileFontFamily
import me.rerere.rikkihub.utils.plus
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

@Composable
fun SettingMessageDisplayPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    var displaySetting by remember(settings) { mutableStateOf(settings.displaySetting) }
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val chatFontFamily = rememberChatFontFamily(displaySetting)
    val fontDownloads = koinInject<FontDownloadService>()

    fun updateDisplaySetting(setting: DisplaySetting) {
        val previous = displaySetting
        displaySetting = setting
        vm.updateDisplaySettings(previous, setting)
    }

    val importSuccessMsg = stringResource(R.string.setting_display_page_custom_font_import_success)
    val importFailedMsg = stringResource(R.string.setting_display_page_custom_font_import_failed)
    val fontPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    importCustomChatFontInternal(context, uri)
                }
            }.onSuccess { importedFont ->
                updateDisplaySetting(
                    displaySetting.copy(
                        chatFontFamily = ChatFontFamily.CUSTOM,
                        chatCustomFontPath = importedFont.relativePath,
                        chatCustomFontName = importedFont.displayName,
                    )
                )
                toaster.show(importSuccessMsg, type = ToastType.Success)
            }.onFailure { error ->
                toaster.show(importFailedMsg.format(error.message.orEmpty()), type = ToastType.Error)
            }
        }
    }

    Scaffold(
        topBar = {
            AppTopBar(
                title = {
                    Text(stringResource(R.string.setting_page_message_display_settings))
                },
                navigationIcon = {
                    BackButton()
                },
            )
        },
        containerColor = LocalFinishes.current.linen
    ) { contentPadding ->
        LazyColumn(
            state = rememberSettingSearchListState(Screen.SettingMessageDisplay),
            modifier = Modifier.fillMaxSize(),
            contentPadding = contentPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                var preview by remember(displaySetting) { mutableStateOf(displaySetting) }
                CardGroup(modifier = Modifier.padding(horizontal = AppSpacing.xxs)) {
                    formItem(
                        headlineContent = { Text(stringResource(R.string.setting_theme_page_preview)) },
                        trailingContent = {
                            TextButton(onClick = {
                                val defaults = DisplaySetting()
                                preview = displaySetting.copy(
                                    chatFontFamily = defaults.chatFontFamily,
                                    fontSizeRatio = defaults.fontSizeRatio,
                                    chatFontWeight = defaults.chatFontWeight,
                                    chatLineHeightRatio = defaults.chatLineHeightRatio,
                                    chatParagraphSpacingRatio = defaults.chatParagraphSpacingRatio,
                                    chatLetterSpacingSp = defaults.chatLetterSpacingSp,
                                )
                                updateDisplaySetting(preview)
                            }) {
                                Text(stringResource(R.string.editor_typography_reset))
                            }
                        },
                    ) {
                        val base = MaterialTheme.typography.bodyLarge
                        CompositionLocalProvider(LocalSettings provides settings.copy(displaySetting = preview)) {
                            ChatMessageBody(
                                content = stringResource(R.string.setting_display_page_font_size_preview),
                                modifier = Modifier.fillMaxWidth().heightIn(max = 210.dp).verticalScroll(rememberScrollState()),
                                style = base.copy(
                                    fontFamily = chatFontFamily,
                                    fontSize = base.fontSize * preview.fontSizeRatio,
                                    lineHeight = base.lineHeight * preview.fontSizeRatio,
                                ),
                            )
                        }
                    }
                    displaySlider(
                        title = R.string.setting_display_page_font_size_title,
                        value = preview.fontSizeRatio,
                        range = 0.5f..2f,
                        steps = 29,
                        onChange = { preview = preview.copy(fontSizeRatio = it) },
                        onFinish = { updateDisplaySetting(displaySetting.copy(fontSizeRatio = preview.fontSizeRatio)) },
                    )
                    displaySlider(
                        title = R.string.setting_display_page_chat_font_weight,
                        value = preview.chatFontWeight.toFloat(),
                        range = 100f..900f,
                        steps = 7,
                        label = preview.chatFontWeight.toString(),
                        onChange = { preview = preview.copy(chatFontWeight = it.roundToInt()) },
                        onFinish = { updateDisplaySetting(displaySetting.copy(chatFontWeight = preview.chatFontWeight)) },
                    )
                    displaySlider(
                        title = R.string.editor_typography_line_height,
                        value = preview.chatLineHeightRatio,
                        range = 0.75f..2f,
                        steps = 24,
                        onChange = { preview = preview.copy(chatLineHeightRatio = it) },
                        onFinish = { updateDisplaySetting(displaySetting.copy(chatLineHeightRatio = preview.chatLineHeightRatio)) },
                    )
                    displaySlider(
                        title = R.string.setting_display_page_chat_paragraph_spacing,
                        value = preview.chatParagraphSpacingRatio,
                        range = 0f..2f,
                        steps = 19,
                        enabled = preview.renderChatMarkdown,
                        onChange = { preview = preview.copy(chatParagraphSpacingRatio = it) },
                        onFinish = { updateDisplaySetting(displaySetting.copy(chatParagraphSpacingRatio = preview.chatParagraphSpacingRatio)) },
                    )
                    displaySlider(
                        title = R.string.editor_typography_letter_spacing,
                        value = preview.chatLetterSpacingSp,
                        range = -1f..3f,
                        steps = 39,
                        label = "%+.1f sp".format(preview.chatLetterSpacingSp),
                        onChange = { preview = preview.copy(chatLetterSpacingSp = it) },
                        onFinish = { updateDisplaySetting(displaySetting.copy(chatLetterSpacingSp = preview.chatLetterSpacingSp)) },
                    )
                }
            }

            item {
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    title = { Text(stringResource(R.string.setting_display_page_chat_typography)) },
                ) {
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_chat_font_family_title)) },
                        trailingContent = {
                            Column(modifier = Modifier.widthIn(max = 196.dp)) {
                                Select(
                                    options = ChatFontFamily.entries,
                                    selectedOption = displaySetting.chatFontFamily,
                                    onOptionSelected = { family ->
                                        if (family == ChatFontFamily.CUSTOM && displaySetting.chatCustomFontPath.isBlank()) {
                                            fontPickerLauncher.launch(CustomFontMimeTypesUI)
                                        } else {
                                            updateDisplaySetting(displaySetting.copy(chatFontFamily = family))
                                            // Picking a font that is not there yet starts its download.
                                            family.downloadableFont?.let { font ->
                                                if (fontDownloads.fileOf(font.id) == null && fontDownloads.states.value[font.id]?.downloading != true) {
                                                    runCatching { fontDownloads.start(font.id) }
                                                }
                                            }
                                        }
                                    },
                                    optionToString = { it.labelUI() },
                                    optionLeading = { family ->
                                        Text(
                                            text = "Aa",
                                            fontFamily = family.toFontFamilyUI(chatFontFamily),
                                        )
                                    }
                                )
                                displaySetting.chatFontFamily.downloadableFont?.let { font ->
                                    DownloadableFontStatus(font, Modifier.padding(top = 4.dp))
                                }
                            }
                        },
                        searchKey = R.string.setting_display_page_chat_font_family_title,
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_custom_font_title)) },
                        supportingContent = {
                            Text(
                                if (displaySetting.chatCustomFontName.isNotBlank()) {
                                    displaySetting.chatCustomFontName
                                } else {
                                    stringResource(R.string.setting_display_page_custom_font_not_imported)
                                }
                            )
                        },
                        trailingContent = {
                            Row {
                                IconButton(
                                    onClick = { fontPickerLauncher.launch(CustomFontMimeTypesUI) }
                                ) {
                                    Icon(
                                        HugeIcons.FileImport,
                                        contentDescription = stringResource(
                                            R.string.setting_display_page_custom_font_import
                                        )
                                    )
                                }
                                if (displaySetting.chatCustomFontPath.isNotBlank()) {
                                    IconButton(
                                        onClick = {
                                            deleteCustomChatFontInternal(context, displaySetting.chatCustomFontPath)
                                            updateDisplaySetting(
                                                displaySetting.copy(
                                                    chatFontFamily = ChatFontFamily.DEFAULT,
                                                    chatCustomFontPath = "",
                                                    chatCustomFontName = "",
                                                )
                                            )
                                        }
                                    ) {
                                        Icon(
                                            HugeIcons.Delete02,
                                            contentDescription = stringResource(
                                                R.string.setting_display_page_custom_font_remove
                                            )
                                        )
                                    }
                                }
                            }
                        },
                        searchKey = R.string.setting_display_page_custom_font_title,
                    )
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

            item {
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    title = { Text(stringResource(R.string.setting_display_page_chat_rendering)) },
                ) {
                    switchItem(
                        checked = displaySetting.renderChatMarkdown,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(renderChatMarkdown = it)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_chat_markdown_desc)) },
                        searchKey = R.string.setting_display_page_chat_markdown,
                    ) { Text(stringResource(R.string.setting_display_page_chat_markdown)) }
                    switchItem(
                        checked = displaySetting.enableLatexRendering,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(enableLatexRendering = it)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_enable_latex_rendering_desc)) },
                        searchKey = R.string.setting_display_page_enable_latex_rendering_title,
                    ) { Text(stringResource(R.string.setting_display_page_enable_latex_rendering_title)) }
                    switchItem(
                        checked = displaySetting.enableQuoteHighlight,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(enableQuoteHighlight = it)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_enable_quote_highlight_desc)) },
                        searchKey = R.string.setting_display_page_enable_quote_highlight_title,
                    ) { Text(stringResource(R.string.setting_display_page_enable_quote_highlight_title)) }
                }
            }

            item {
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    title = { Text(stringResource(R.string.setting_display_page_chat_details)) },
                ) {
                    switchItem(
                        checked = displaySetting.showUserAvatar,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(showUserAvatar = it)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_show_user_avatar_desc)) },
                        searchKey = R.string.setting_display_page_show_user_avatar_title,
                    ) { Text(stringResource(R.string.setting_display_page_show_user_avatar_title)) }
                    switchItem(
                        checked = displaySetting.showAssistantBubble,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(showAssistantBubble = it)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_show_assistant_bubble_desc)) },
                        searchKey = R.string.setting_display_page_show_assistant_bubble_title,
                    ) { Text(stringResource(R.string.setting_display_page_show_assistant_bubble_title)) }
                    displaySlider(
                        title = R.string.setting_display_page_bubble_opacity_title,
                        value = displaySetting.bubbleOpacity,
                        range = 0.1f..1f,
                        steps = 8,
                        onChange = { updateDisplaySetting(displaySetting.copy(bubbleOpacity = it)) },
                    )
                    switchItem(
                        checked = displaySetting.showModelIcon,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(showModelIcon = it)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_chat_list_model_icon_desc)) },
                        searchKey = R.string.setting_display_page_chat_list_model_icon_title,
                    ) { Text(stringResource(R.string.setting_display_page_chat_list_model_icon_title)) }
                    switchItem(
                        checked = displaySetting.showModelName,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(showModelName = it)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_show_model_name_desc)) },
                        searchKey = R.string.setting_display_page_show_model_name_title,
                    ) { Text(stringResource(R.string.setting_display_page_show_model_name_title)) }
                    switchItem(
                        checked = displaySetting.showDateTimeInMessage,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(showDateTimeInMessage = it)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_show_datetime_in_message_desc)) },
                        searchKey = R.string.setting_display_page_show_datetime_in_message_title,
                    ) { Text(stringResource(R.string.setting_display_page_show_datetime_in_message_title)) }
                    switchItem(
                        checked = displaySetting.showTokenUsage,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(showTokenUsage = it)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_show_token_usage_desc)) },
                        searchKey = R.string.setting_display_page_show_token_usage_title,
                    ) { Text(stringResource(R.string.setting_display_page_show_token_usage_title)) }
                    switchItem(
                        checked = displaySetting.showThinkingContent,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(showThinkingContent = it)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_show_thinking_content_desc)) },
                        searchKey = R.string.setting_display_page_show_thinking_content_title,
                    ) { Text(stringResource(R.string.setting_display_page_show_thinking_content_title)) }
                    switchItem(
                        checked = displaySetting.autoCloseThinking,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(autoCloseThinking = it)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_auto_collapse_thinking_desc)) },
                        searchKey = R.string.setting_display_page_auto_collapse_thinking_title,
                    ) { Text(stringResource(R.string.setting_display_page_auto_collapse_thinking_title)) }
                    formItem(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_chain_of_thought_style_title)) },
                        searchKey = R.string.setting_display_page_chain_of_thought_style_title,
                    ) {
                        val styles = ChainOfThoughtStyle.entries
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            styles.forEachIndexed { index, style ->
                                SegmentedButton(
                                    shape = segmentShape(index = index, count = styles.size),
                                    selected = displaySetting.chainOfThoughtStyle == style,
                                    onClick = {
                                        updateDisplaySetting(displaySetting.copy(chainOfThoughtStyle = style))
                                    },
                                ) {
                                    Text(
                                        when (style) {
                                            ChainOfThoughtStyle.CARD -> stringResource(
                                                R.string.setting_display_page_chain_of_thought_style_card
                                            )
                                            ChainOfThoughtStyle.TEXT -> stringResource(
                                                R.string.setting_display_page_chain_of_thought_style_text
                                            )
                                        }
                                    )
                                }
                            }
                        }
                    }
                    switchItem(
                        checked = displaySetting.collapseLongUserMessages,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(collapseLongUserMessages = it)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_collapse_long_user_message_desc)) },
                        searchKey = R.string.setting_display_page_collapse_long_user_message_title,
                    ) { Text(stringResource(R.string.setting_display_page_collapse_long_user_message_title)) }
                    if (displaySetting.collapseLongUserMessages) {
                        displaySlider(
                            title = R.string.setting_display_page_collapse_long_user_message_chars_title,
                            value = displaySetting.collapseLongUserMessageChars.toFloat(),
                            range = 50f..5000f,
                            label = displaySetting.collapseLongUserMessageChars.toString(),
                            onChange = { updateDisplaySetting(displaySetting.copy(collapseLongUserMessageChars = it.toInt())) },
                        )
                    }
                }
            }
        }
    }
}

private fun CardGroupScope.displaySlider(
    @StringRes title: Int,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int = 0,
    label: String = "${(value * 100).roundToInt()}%",
    enabled: Boolean = true,
    onChange: (Float) -> Unit,
    onFinish: (() -> Unit)? = null,
) {
    formItem(searchKey = title) {
        val name = stringResource(title)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs),
        ) {
            Text(name, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Slider(
                value = value,
                onValueChange = onChange,
                onValueChangeFinished = onFinish,
                enabled = enabled,
                valueRange = range,
                steps = steps,
                modifier = Modifier.weight(1.8f).height(26.dp).semantics {
                    contentDescription = name
                    stateDescription = label
                },
            )
            Text(
                text = label,
                modifier = Modifier.widthIn(min = 54.dp),
                textAlign = TextAlign.End,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private val CustomFontMimeTypesUI = arrayOf(
    "font/*",
    "application/x-font-ttf",
    "application/x-font-otf",
    "application/vnd.ms-opentype",
    "application/octet-stream",
    "*/*",
)

private val CustomFontExtensionsUI = setOf("ttf", "otf", "ttc")

private data class ImportedChatFontUI(
    val relativePath: String,
    val displayName: String,
)

@Composable
private fun ChatFontFamily.labelUI(): String = when (this) {
    ChatFontFamily.DEFAULT -> stringResource(R.string.setting_display_page_chat_font_family_default)
    ChatFontFamily.SERIF -> stringResource(R.string.setting_display_page_chat_font_family_serif)
    ChatFontFamily.MONOSPACE -> stringResource(R.string.setting_display_page_chat_font_family_monospace)
    ChatFontFamily.HARMONYOS_SANS_SC -> stringResource(R.string.setting_display_page_chat_font_family_harmonyos)
    ChatFontFamily.LXGW_WENKAI_SCREEN -> stringResource(R.string.setting_display_page_chat_font_family_wenkai)
    ChatFontFamily.CUSTOM -> stringResource(R.string.setting_display_page_chat_font_family_custom)
}

@Composable
private fun ChatFontFamily.toFontFamilyUI(customFontFamily: FontFamily): FontFamily {
    val downloadable = downloadableFont
    return when {
        downloadable != null -> rememberFileFontFamily(rememberDownloadedFontFile(downloadable.id))
        this == ChatFontFamily.SERIF -> FontFamily.Serif
        this == ChatFontFamily.MONOSPACE -> FontFamily.Monospace
        this == ChatFontFamily.CUSTOM -> customFontFamily
        else -> FontFamily.Default
    }
}

private fun importCustomChatFontInternal(context: Context, uri: Uri): ImportedChatFontUI {
    val displayName = FileUtils.getFileNameFromUri(context, uri)?.takeIf { it.isNotBlank() } ?: "custom_font"
    val extension = displayName.substringAfterLast('.', "")
        .lowercase()
        .takeIf { it in CustomFontExtensionsUI }
        ?: "ttf"
    val fontDir = File(context.filesDir, FileFolders.FONTS).apply { mkdirs() }
    val targetFile = File(fontDir, "chat_font.${System.currentTimeMillis()}.$extension")
    val tempFile = File(fontDir, "chat_font_import.tmp")

    try {
        tempFile.delete()
        context.contentResolver.openInputStream(uri)?.use { input ->
            tempFile.outputStream().use { output ->
                input.copyTo(output)
            }
        } ?: error("Unable to open selected font")

        runCatching {
            Typeface.createFromFile(tempFile)
        }.onFailure { error ->
            throw IllegalArgumentException(error.message ?: "Invalid font file", error)
        }

        replaceCustomChatFontInternal(fontDir, tempFile, targetFile)
    } catch (error: Throwable) {
        tempFile.delete()
        throw error
    }

    val relativePath = FileUtils.getRelativePathInFilesDir(context.filesDir, targetFile)
        ?: "${FileFolders.FONTS}/${targetFile.name}"
    return ImportedChatFontUI(relativePath = relativePath, displayName = displayName)
}

private fun replaceCustomChatFontInternal(fontDir: File, tempFile: File, targetFile: File) {
    val existingFiles = fontDir.listFiles { file ->
        file.isFile && file.name.startsWith("chat_font.") && file != tempFile
    }?.toList().orEmpty()
    val backups = existingFiles.map { file ->
        file to File(fontDir, "previous_${file.name}").also { it.delete() }
    }

    try {
        backups.forEach { (file, backup) ->
            check(file.renameTo(backup)) { "Unable to prepare existing font for replacement" }
        }
        check(tempFile.renameTo(targetFile)) { "Unable to save selected font" }
        backups.forEach { (_, backup) -> backup.delete() }
    } catch (error: Throwable) {
        tempFile.delete()
        backups.forEach { (file, backup) ->
            if (!file.exists() && backup.exists()) {
                backup.renameTo(file)
            }
        }
        throw error
    }
}

private fun deleteCustomChatFontInternal(context: Context, relativePath: String) {
    val filesDir = runCatching { context.filesDir.canonicalFile }.getOrNull() ?: return
    val fontFile = runCatching { File(filesDir, relativePath).canonicalFile }.getOrNull() ?: return
    if (fontFile.path.startsWith("${filesDir.path}${File.separator}")) {
        fontFile.delete()
    }
}

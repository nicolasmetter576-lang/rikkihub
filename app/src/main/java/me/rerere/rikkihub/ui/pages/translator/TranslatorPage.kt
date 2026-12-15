package me.rerere.rikkihub.ui.pages.translator

import me.rerere.rikkihub.ui.components.ui.inputSurface
import me.rerere.rikkihub.ui.theme.composerSurface
import me.rerere.rikkihub.ui.theme.TitleGlyph
import me.rerere.rikkihub.ui.components.ui.keySurface
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.graphics.SolidColor
import me.rerere.rikkihub.data.ai.supportsTextTranslation
import me.rerere.ai.provider.Model
import androidx.compose.ui.text.style.TextOverflow
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import me.rerere.rikkihub.data.ai.translationModel
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.components.ai.rememberModelListState
import me.rerere.rikkihub.ui.components.ai.ModelListSheet
import me.rerere.rikkihub.ui.components.ui.AutoAIIcon
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.heightIn
import me.rerere.rikkihub.ui.components.ui.Button
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.height
import me.rerere.rikkihub.ui.theme.AppSpacing
import android.content.ClipData
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDataTransferVertical
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Clipboard
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import androidx.compose.material3.IconButton
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.components.ui.LoadingTrack
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import kotlinx.coroutines.launch
import me.rerere.ai.provider.ModelType
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.components.nav.BackButton
import androidx.compose.ui.platform.LocalContext
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.utils.getText
import org.koin.androidx.compose.koinViewModel
import java.util.Locale
import me.rerere.rikkihub.ui.components.ai.translationLanguageName
import me.rerere.rikkihub.ui.components.ai.TranslationLanguages
import androidx.paging.compose.itemKey
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.layout.PaddingValues

@Composable
fun TranslatorPage(vm: TranslatorVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val inputText by vm.inputText.collectAsStateWithLifecycle()
    val translatedText by vm.translatedText.collectAsStateWithLifecycle()
    val targetLanguage by vm.targetLanguage.collectAsStateWithLifecycle()
    val translating by vm.translating.collectAsStateWithLifecycle()
    val model = remember(settings.providers, settings.translateModeId) { settings.translationModel() }
    val picker = rememberModelListState(settings.translateModeId, settings.providers, ModelType.CHAT, Model::supportsTextTranslation)
    val emptyResult by vm.emptyResult.collectAsStateWithLifecycle()
    ModelListSheet(state = picker, onSelect = { selected ->
        vm.updateSettings { latest -> latest.copy(translateModeId = selected.id) }
    })
    val history = vm.history.collectAsLazyPagingItems()
    val clipboard = LocalClipboard.current
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // 处理错误
    LaunchedEffect(Unit) {
        vm.errorFlow.collect { error ->
            toaster.show(error.message ?: context.getString(R.string.error_unknown), type = ToastType.Error)
        }
    }

    val face = LocalFinishes.current
    val bodyStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp, lineHeight = 25.sp)
    Scaffold(
        containerColor = face.paper,
        topBar = {
            AppTopBar(
                title = {
                    Text(stringResource(R.string.translator_page_title))
                },
                navigationIcon = {
                    BackButton()
                },
                actions = {
                    IconButton(onClick = picker::open) {
                        if (model == null) TitleGlyph(Glyphs.Translate, stringResource(R.string.model_list_select_model))
                        else AutoAIIcon(model.modelId, Modifier.size(28.dp), color = Color.Transparent)
                    }
                },
            )
        },
        bottomBar = {
            Row(
                Modifier.fillMaxWidth().imePadding()
                    .composerSurface()
                    .navigationBarsPadding().padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f)) { LanguageSelector(targetLanguage, vm::updateTargetLanguage) }
                Button(
                    enabled = translating || model == null || inputText.isNotBlank(),
                    onClick = {
                        when {
                            translating -> vm.cancelTranslation()
                            model == null -> picker.open()
                            else -> vm.translate()
                        }
                    },
                    shape = MaterialTheme.shapes.small,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(stringResource(when {
                        translating -> R.string.translator_page_cancel
                        model == null -> R.string.model_list_select_model
                        else -> R.string.translator_page_translate
                    }))
                }
            }
        }
    ) { paddingValues ->
        LazyColumn(
            modifier = Modifier
                .padding(paddingValues)
                .fillMaxSize(),
            contentPadding = PaddingValues(AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // 输入区域
            item(key = "input") {
                Column {
                    BasicTextField(
                        value = inputText,
                        onValueChange = vm::updateInputText,
                        modifier = Modifier.fillMaxWidth().then(if (face.control == null) Modifier else Modifier.inputSurface()),
                        maxLines = 10,
                        textStyle = bodyStyle.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        decorationBox = { input ->
                            Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = if (face.control == null) 4.dp else 10.dp, vertical = 10.dp)) {
                                if (inputText.isEmpty()) Text(
                                    stringResource(R.string.translator_page_input_placeholder),
                                    style = bodyStyle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                input()
                            }
                        },
                    )

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        FilledTonalButton(
                            modifier = Modifier.height(36.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp),
                            onClick = {
                                scope.launch {
                                    clipboard.getClipEntry()?.clipData?.getText()?.let {
                                        vm.updateInputText(it)
                                    }
                                }
                            }
                        ) {
                            Icon(HugeIcons.Clipboard, null, Modifier.size(18.dp))
                            Text(stringResource(R.string.translator_page_paste), modifier = Modifier.padding(start = 4.dp))
                        }
                        AnimatedVisibility(inputText.isNotEmpty()) {
                            IconButton(modifier = Modifier.size(36.dp), onClick = { vm.updateInputText("") }) {
                                Icon(HugeIcons.Cancel01, contentDescription = stringResource(R.string.translator_page_clear_input))
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        Text(
                            text = stringResource(
                                R.string.translator_page_char_count,
                                inputText.codePointCount(0, inputText.length),
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            if (translating) item(key = "progress") {
                LoadingTrack(Modifier.padding(8.dp).fillMaxWidth())
            }
            if (emptyResult) item(key = "empty") {
                Text(stringResource(R.string.floating_translate_empty_result), Modifier.padding(8.dp))
            }
            if (translatedText.isNotBlank()) item(key = "result") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SelectionContainer {
                        Text(
                            text = translatedText,
                            style = bodyStyle,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp, vertical = 8.dp)
                        )
                    }

                    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            onClick = {
                                scope.launch {
                                    clipboard.setClipEntry(
                                        ClipEntry(
                                            ClipData.newPlainText(
                                                null, translatedText
                                            )
                                        )
                                    )
                                }
                            }
                        ) {
                            GlyphIcon(Glyphs.Copy, null, size = 18.dp)
                            Text(stringResource(R.string.copy), modifier = Modifier.padding(start = 4.dp))
                        }
                        OutlinedButton(onClick = vm::useResultAsInput, shape = MaterialTheme.shapes.medium) {
                            Icon(HugeIcons.ArrowDataTransferVertical, null)
                            Text(
                                stringResource(R.string.translator_page_use_as_input),
                                modifier = Modifier.padding(start = 4.dp)
                            )
                        }
                    }
                }
            }

            // 翻译历史（App 与网页端共用，最近 100 条）
            if (history.itemCount > 0) {
                item(key = "history_header") {
                    TranslationHistoryHeader(onClear = vm::clearHistory)
                }
            }
            items(
                count = history.itemCount,
                key = history.itemKey { it.id },
            ) { index ->
                val entry = history[index] ?: return@items
                TranslationHistoryItem(
                    entry = entry,
                    onClick = { vm.restoreHistory(entry) },
                    onDelete = { vm.deleteHistory(entry) },
                    modifier = Modifier.animateItem(),
                )
            }
        }
    }
}

@Composable
private fun LanguageSelector(
    targetLanguage: Locale,
    onLanguageSelected: (Locale) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier.padding(end = 8.dp)
    ) {
        ExposedDropdownMenuBox(
            expanded = expanded,
            onExpandedChange = { expanded = it }
        ) {
            Row(
                Modifier.menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                    .fillMaxWidth().heightIn(min = 40.dp)
                    .keySurface(
                        MaterialTheme.colorScheme.surfaceContainerHigh,
                        MaterialTheme.shapes.small,
                        pressed = expanded,
                        surface = LocalFinishes.current.control,
                    )
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    translationLanguageName(targetLanguage),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                GlyphIcon(if (expanded) Glyphs.Collapse else Glyphs.Expand, size = 16.dp)
            }

            ExposedDropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false }
            ) {
                TranslationLanguages.forEach { language ->
                    DropdownMenuItem(
                        text = { Text(translationLanguageName(language)) },
                        onClick = {
                            onLanguageSelected(language)
                            expanded = false
                        }
                    )
                }
            }
        }
    }
}

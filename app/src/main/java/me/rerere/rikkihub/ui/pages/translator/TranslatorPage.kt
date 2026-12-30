package me.rerere.rikkihub.ui.pages.translator

import me.rerere.rikkihub.ui.components.ai.LongTextActions
import me.rerere.rikkihub.ui.components.ai.LongTextDeliveryNotice
import me.rerere.rikkihub.ui.components.ai.PendingLongText
import me.rerere.rikkihub.ui.components.ai.cliFor
import me.rerere.rikkihub.ui.components.ai.translationOwner
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.TextButton
import me.rerere.rikkihub.ui.components.ai.selectionLabel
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
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.data.ai.translationModel
import me.rerere.rikkihub.data.datastore.findProvider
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
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.VerticalDivider
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import me.rerere.rikkihub.ui.components.ui.AppBarAction
import me.rerere.rikkihub.ui.theme.amoledOutline
import me.rerere.rikkihub.ui.theme.finish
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
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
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
    val undoBanner by vm.undoBanner.collectAsStateWithLifecycle()
    val pendingReplacement by vm.pendingReplacement.collectAsStateWithLifecycle()
    val longText = vm.longText
    val owner = remember(inputText, settings.translateModeId, settings.translateCliEffort, settings.translatePrompt,
        settings.translateTargetLanguage, settings.providers) {
        if (inputText.isBlank() || settings.providers.cliFor(settings.translateModeId) == null) null
        else settings.translationOwner("translator", inputText, settings.translateTargetLanguage)
    }
    ModelListSheet(state = picker, currentCliEffort = settings.translateCliEffort, onSelectWithEffort = { selected, effort ->
        vm.updateSettings { latest -> latest.copy(translateModeId = selected.id, translateCliEffort = effort) }
    })
    val history = vm.history.collectAsLazyPagingItems()
    val clipboard = LocalClipboard.current
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    DisposableEffect(lifecycleOwner, vm) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                vm.flushDraft()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            vm.flushDraft()
        }
    }

    // 处理错误
    LaunchedEffect(Unit) {
        vm.errorFlow.collect { error ->
            toaster.show(error.message ?: context.getString(R.string.error_unknown), type = ToastType.Error)
        }
    }

    val face = LocalFinishes.current
    val bodyStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp, lineHeight = 25.sp)
    val sourceList = rememberLazyListState()
    val resultList = rememberLazyListState()
    val previousResult = translatedText.isNotBlank() && vm.isPreviousResult(inputText, settings)
    fun paste() {
        val original = vm.inputText.value
        scope.launch {
            val text = clipboard.getClipEntry()?.clipData?.getText() ?: return@launch
            if (vm.inputText.value == original && vm.pendingReplacement.value == null) {
                vm.requestPaste(text, history.itemSnapshotList.items)
            }
        }
    }
    fun copy(text: String) {
        scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(null, text))) }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 840.dp && maxHeight >= 440.dp

        pendingReplacement?.let { action ->
            AlertDialog(
                onDismissRequest = vm::dismissPendingReplacement,
                title = {
                    Text(
                        stringResource(
                            if (action.isClear) R.string.translator_page_clear_input_confirm
                            else R.string.translator_page_replace_input_confirm,
                        ),
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val applied = vm.confirmPendingReplacement()
                            if (wide && applied is PendingReplaceAction.History) {
                                sourceList.requestScrollToItem(0)
                                resultList.requestScrollToItem(0)
                            }
                        },
                    ) { Text(stringResource(R.string.confirm)) }
                },
                dismissButton = {
                    TextButton(onClick = vm::dismissPendingReplacement) {
                        Text(stringResource(R.string.cancel))
                    }
                },
            )
        }

        fun LazyListScope.result() {
            if (longText == null && owner != null) item(key = "checkpoint") {
                PendingLongText(owner) { vm.translate(it.taskId) }
            }
            longText?.progress?.let { progress ->
                item(key = "cli-progress") {
                    LongTextActions(progress, if (!translating && owner == longText.owner) {
                        { vm.translate(progress.taskId) }
                    } else null)
                }
            }
            if (translating) item(key = "progress") {
                LoadingTrack(Modifier.padding(8.dp).fillMaxWidth())
            }
            if (emptyResult) item(key = "empty") {
                Text(stringResource(R.string.floating_translate_empty_result), Modifier.padding(8.dp))
            }
            if (longText == null && vm.lastInputDelivery != null) item(key = "cli-delivery") {
                LongTextDeliveryNotice(vm.lastInputDelivery, Modifier.padding(horizontal = 4.dp))
            }
            if (translatedText.isNotBlank()) item(key = "result") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (previousResult && !wide) {
                        Text(
                            stringResource(R.string.translator_page_previous_result),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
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
                        if (!wide) FilledTonalButton(onClick = { copy(translatedText) }) {
                            GlyphIcon(Glyphs.Copy, null, size = 18.dp)
                            Text(stringResource(R.string.copy), modifier = Modifier.padding(start = 4.dp))
                        }
                        OutlinedButton(
                            enabled = !translating && longText == null,
                            onClick = {
                                vm.requestUseResultAsInput(translatedText, history.itemSnapshotList.items)
                            },
                            shape = MaterialTheme.shapes.medium,
                        ) {
                            Icon(HugeIcons.ArrowDataTransferVertical, null)
                            Text(
                                stringResource(R.string.translator_page_use_as_input),
                                modifier = Modifier.padding(start = 4.dp)
                            )
                        }
                    }
                }
            }
        }

        Scaffold(
            containerColor = face.paper,
            topBar = {
                Row(Modifier.fillMaxWidth()) {
                    AppTopBar(
                        modifier = Modifier.weight(1f),
                        title = {
                            Text(stringResource(if (wide) R.string.tuiqiao_original else R.string.translator_page_title))
                        },
                        navigationIcon = { BackButton() },
                        actions = {
                            if (wide) {
                                if (inputText.isNotEmpty()) IconButton(onClick = { copy(inputText) }) {
                                    TitleGlyph(Glyphs.Copy, stringResource(R.string.copy))
                                }
                                AppBarAction(onClick = ::paste) {
                                    Text(stringResource(R.string.translator_page_paste))
                                }
                            } else {
                                if (model == null) IconButton(onClick = picker::open) {
                                    TitleGlyph(Glyphs.Translate, stringResource(R.string.model_list_select_model))
                                } else {
                                    val name = model.selectionLabel(settings.providers, settings.translateCliEffort)
                                    val description = stringResource(R.string.translator_page_switch_model, name)
                                    TextButton(
                                        onClick = picker::open,
                                        modifier = Modifier.widthIn(max = 176.dp).semantics { contentDescription = description },
                                        contentPadding = PaddingValues(horizontal = 8.dp),
                                    ) {
                                        val modelProviderAvatar = remember(model, settings.providers) {
                                            model.findProvider(settings.providers, checkOverwrite = false)?.avatar
                                        }
                                        AutoAIIcon(
                                            model = model,
                                            providerAvatar = modelProviderAvatar,
                                            modifier = Modifier.padding(end = 6.dp).size(22.dp).clearAndSetSemantics {},
                                            color = Color.Transparent,
                                        )
                                        Text(
                                            text = name,
                                            modifier = Modifier.clearAndSetSemantics {},
                                            maxLines = 1,
                                            overflow = if (settings.providers.cliFor(model.id) != null) TextOverflow.MiddleEllipsis
                                                else TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        },
                    )
                    if (wide) {
                        AppTopBar(
                            modifier = Modifier.weight(1f),
                            title = { Text(stringResource(if (previousResult) R.string.translator_page_previous_result else R.string.translation_text)) },
                            actions = {
                                if (translatedText.isNotBlank()) AppBarAction(onClick = { copy(translatedText) }) {
                                    GlyphIcon(Glyphs.Copy, null)
                                    Text(stringResource(R.string.copy), Modifier.padding(start = 6.dp))
                                }
                            },
                        )
                    }
                }
            },
            bottomBar = {
                Row(
                    Modifier.fillMaxWidth().imePadding()
                        .composerSurface()
                        .navigationBarsPadding().padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (wide) {
                        Row(
                            Modifier.weight(1f).padding(end = 12.dp).keySurface(
                                MaterialTheme.colorScheme.surfaceContainerHigh,
                                MaterialTheme.shapes.small,
                                pressed = false,
                                surface = face.control,
                            ).clickable(onClick = picker::open).heightIn(min = 44.dp).padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (model == null) GlyphIcon(Glyphs.Translate, null)
                            else AutoAIIcon(
                                model = model,
                                providerAvatar = model.findProvider(settings.providers, checkOverwrite = false)?.avatar,
                                modifier = Modifier.size(24.dp).clearAndSetSemantics {},
                                color = Color.Transparent,
                            )
                            Text(
                                text = model?.selectionLabel(settings.providers, settings.translateCliEffort)
                                    ?: stringResource(R.string.model_list_select_model),
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            GlyphIcon(Glyphs.Expand, null, size = 16.dp)
                        }
                    }
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) { TranslationLanguageSelector(targetLanguage, onLanguageSelected = vm::updateTargetLanguage) }
                        Button(
                            enabled = translating || model == null || inputText.isNotBlank(),
                            onClick = {
                                when {
                                    translating -> vm.cancelTranslation()
                                    model == null -> picker.open()
                                    else -> {
                                        resultList.requestScrollToItem(0)
                                        vm.translate()
                                    }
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
            },
        ) { paddingValues ->
            val padding = if (wide) PaddingValues(horizontal = 24.dp, vertical = 12.dp) else PaddingValues(AppSpacing.sm)
            Row(Modifier.padding(paddingValues).fillMaxSize()) {
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxSize().testTag("translator_source"),
                    state = sourceList,
                    contentPadding = padding,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // 输入区域
                    item(key = "input") {
                        Column {
                            BasicTextField(
                                value = inputText,
                                onValueChange = vm::updateInputText,
                                modifier = Modifier.fillMaxWidth().then(if (face.control == null) Modifier else Modifier.inputSurface()),
                                maxLines = if (wide) Int.MAX_VALUE else 10,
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
                                if (!wide) FilledTonalButton(
                                    modifier = Modifier.height(36.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp),
                                    onClick = ::paste,
                                ) {
                                    Icon(HugeIcons.Clipboard, null, Modifier.size(18.dp))
                                    Text(stringResource(R.string.translator_page_paste), modifier = Modifier.padding(start = 4.dp))
                                }
                                AnimatedVisibility(inputText.isNotEmpty()) {
                                    IconButton(
                                        modifier = Modifier.size(36.dp),
                                        onClick = { vm.requestClearInput(history.itemSnapshotList.items) },
                                    ) {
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

                            undoBanner?.let { banner ->
                                val shape = MaterialTheme.shapes.small
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 6.dp)
                                        .testTag("translator_undo_bar")
                                        .background(
                                            if (face.control == null) MaterialTheme.colorScheme.surfaceContainerLow else Color.Transparent,
                                            shape,
                                        )
                                        .finish(face.group, shape, rim = face.rim, light = face.light)
                                        .amoledOutline(shape)
                                        .semantics { liveRegion = LiveRegionMode.Polite }
                                        .padding(start = 10.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = stringResource(
                                            if (banner.kind == ReplaceUndoKind.CLEARED) R.string.translator_page_input_cleared
                                            else R.string.translator_page_input_replaced,
                                        ),
                                        modifier = Modifier.weight(1f),
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    TextButton(
                                        onClick = vm::undoReplacement,
                                        modifier = Modifier.testTag("translator_undo_button"),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                    ) {
                                        Text(stringResource(R.string.history_page_undo))
                                    }
                                }
                            }
                        }
                    }

                    if (!wide) result()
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
                            onClick = {
                                val applied = vm.requestRestoreHistory(entry, history.itemSnapshotList.items)
                                if (wide && applied) {
                                    sourceList.requestScrollToItem(0)
                                    resultList.requestScrollToItem(0)
                                }
                            },
                            onDelete = { vm.deleteHistory(entry) },
                            modifier = Modifier.animateItem(),
                        )
                    }
                }
                if (wide) {
                    VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    LazyColumn(
                        modifier = Modifier.weight(1f).fillMaxSize().testTag("translator_result"),
                        state = resultList,
                        contentPadding = padding,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) { result() }
                }
            }
        }
    }
}

@Composable
internal fun TranslationLanguageSelector(
    targetLanguage: Locale,
    enabled: Boolean = true,
    onOtherLanguage: (() -> Unit)? = null,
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
                Modifier.menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable, enabled = enabled)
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
                    if (onOtherLanguage != null && targetLanguage !in TranslationLanguages) {
                        targetLanguage.getDisplayName(LocalConfiguration.current.locales[0]) + " · " + targetLanguage.toLanguageTag()
                    } else translationLanguageName(targetLanguage),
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
                if (onOtherLanguage != null) DropdownMenuItem(
                    text = { Text(stringResource(R.string.workspace_translate_other)) },
                    leadingIcon = { GlyphIcon(Glyphs.Search, null, size = 18.dp) },
                    onClick = {
                        expanded = false
                        onOtherLanguage()
                    },
                )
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

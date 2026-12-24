package me.rerere.rikkihub.ui.pages.extensions.workspace

import me.rerere.rikkihub.ui.components.ai.LongTextRun
import me.rerere.rikkihub.ui.components.ai.LongTextActions
import me.rerere.rikkihub.ui.components.ai.LongTextDeliveryNotice
import me.rerere.rikkihub.ui.components.ai.PendingLongText
import me.rerere.rikkihub.ui.components.ai.cliRuntime
import me.rerere.rikkihub.ui.components.ai.cliFor
import me.rerere.rikkihub.ui.components.ai.translationOwner
import me.rerere.rikkihub.ui.components.ai.selectionLabel
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.ai.LongTextProgress
import me.rerere.rikkihub.data.ai.longTextKey
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.TranslationHandler
import me.rerere.rikkihub.data.ai.supportsTextTranslation
import me.rerere.rikkihub.data.ai.prompts.MARKDOWN_TRANSLATION_RULE
import me.rerere.rikkihub.data.ai.translationModel
import me.rerere.rikkihub.data.ai.tuiqiao.Tuiqiao
import me.rerere.rikkihub.ui.components.ai.ModelListSheet
import me.rerere.rikkihub.ui.components.ai.rememberModelListState
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.LoadingTrack
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.SegmentedButton
import me.rerere.rikkihub.ui.components.ui.SingleChoiceSegmentedButtonRow
import me.rerere.rikkihub.ui.components.ui.segmentShape
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.pages.translator.TranslationLanguageSelector
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.utils.writeClipboardText
import org.koin.compose.koinInject
import java.util.Locale

internal class WorkspaceTranslation(val before: String, val range: TextRange, val fileKey: String = "") {
    var collapsed by mutableStateOf(false)
    var progress by mutableStateOf<LongTextProgress?>(null)
    val original = before.substring(range.min, range.max)
    private val newline = when {
        "\r\n" in before -> "\r\n"
        '\r' in before -> "\r"
        else -> "\n"
    }
    private val leading = original.takeWhile { it.isWhitespace() || it == '\uFEFF' }
    private val trailing = original.takeLastWhile(Char::isWhitespace)
    private val indent = leading.substringAfterLast('\n').substringAfterLast('\r').removePrefix("\uFEFF")
    private val source = original.dropLast(trailing.length) + trailing.takeWhile { it != '\r' && it != '\n' }

    fun replacement(translated: String, bilingual: Boolean): String {
        val text = translated.trim().lines().joinToString(newline)
        return if (bilingual) source + newline + newline + indent + text + trailing else leading + text + trailing
    }
}

private class TranslationRun(val work: LongTextRun) {
    var stopped by mutableStateOf(false)
    var text by mutableStateOf("")
    var running by mutableStateOf(true)
    var error by mutableStateOf<Int?>(null)
}

@Composable
internal fun WorkspaceTranslationSheet(
    session: WorkspaceTranslation,
    markdown: Boolean,
    blocked: String?,
    onApply: suspend (String) -> Boolean,
    onDismiss: () -> Unit,
) {
    val settings = LocalSettings.current
    val context = LocalContext.current
    val handler = koinInject<TranslationHandler>()
    val scope = rememberCoroutineScope()
    val sheet = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    var language by remember(session) { mutableStateOf(Locale.forLanguageTag(settings.translateTargetLanguage)) }
    var otherLanguage by remember(session) { mutableStateOf(false) }
    var modelId by remember(session) { mutableStateOf(settings.translateModeId) }
    var effort by remember(session) { mutableStateOf(settings.translateCliEffort) }
    val selected = remember(settings, modelId, effort) { settings.copy(translateModeId = modelId, translateCliEffort = effort) }
    val runtime = cliRuntime()
    val appScope = koinInject<AppScope>()
    val owner = remember(session, modelId, effort, language, settings.translatePrompt, settings.providers) {
        selected.translationOwner(longTextKey(session.fileKey, session.before, session.range), session.original, language.toLanguageTag())
    }
    val model = remember(selected) { selected.translationModel() }
    val picker = rememberModelListState(modelId, settings.providers, ModelType.CHAT, Model::supportsTextTranslation)
    var bilingual by remember(session) { mutableStateOf(true) }
    var applying by remember(session) { mutableStateOf(false) }
    var closing by remember(session) { mutableStateOf(false) }
    var failedApply by remember(session, language, modelId, effort) { mutableStateOf(false) }
    var request by remember(session, language, modelId, effort) { mutableStateOf<TranslationRun?>(null) }
    fun start(resume: String? = null) {
        failedApply = false
        session.progress = null
        request = TranslationRun(LongTextRun(owner, resume))
    }
    val run = request
    val progress = run?.work?.progress
    LaunchedEffect(session, progress) { session.progress = progress }
    val loading = run?.running == true
    val enabled = !applying && !closing
    val error = run?.error
    val result = run?.takeIf { !loading && !it.stopped && error == null }?.text
    val preview = remember(result, bilingual) { result?.let { session.replacement(it, bilingual) } }
    val markupChanged = remember(result, markdown) {
        markdown && result != null && !Tuiqiao.keepsMarkup(session.original, result)
    }
    val message = when {
        !enabled -> null
        blocked != null -> blocked
        error != null -> stringResource(error)
        failedApply -> stringResource(R.string.workspace_translate_apply_failed)
        markupChanged -> stringResource(R.string.workspace_translate_markup)
        else -> null
    }

    // Each attempt owns its snapshots. Replacing it cancels collection without letting late chunks
    // reach a different language, model or selection.
    if (run != null && loading && !closing) LaunchedEffect(run) {
        try {
            handler.translateText(
                settings = if (markdown) {
                    selected.copy(translatePrompt = MARKDOWN_TRANSLATION_RULE + selected.translatePrompt)
                } else selected,
                sourceText = session.original,
                targetLanguage = language,
                sensitiveContent = selected.providers.cliFor(modelId) == null,
                task = run.work.task,
                requireComplete = true,
                allowGlobalArchive = true,
            ).conflate().collect { run.text = it }
            if (run.text.isBlank()) run.error = R.string.floating_translate_empty_result
        } catch (_: Exception) {
            ensureActive()
            run.error = R.string.workspace_translate_failed
        }
        run.running = false
    }

    if (session.collapsed) return
    fun close() {
        closing = true
        scope.launch {
            sheet.hide()
            if (run != null && !run.running) appScope.launch {
                runtime.discardLongText(run.work.task.taskId, run.work.owner)
            }
            onDismiss()
        }
    }

    val motion = MaterialTheme.motionScheme
    val enter = fadeIn(motion.fastEffectsSpec()) + expandVertically(motion.fastSpatialSpec(), Alignment.Top)
    val exit = fadeOut(motion.fastEffectsSpec()) + shrinkVertically(motion.fastSpatialSpec(), Alignment.Top)
    ModalBottomSheet(onDismissRequest = {
        if (run != null) session.collapsed = true else onDismiss()
    }, sheetState = sheet, sheetGesturesEnabled = enabled) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                GlyphIcon(Glyphs.Translate, null)
                Text(stringResource(R.string.translate), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = picker::open, enabled = enabled, modifier = Modifier.weight(1f)) {
                    Text(
                        model?.selectionLabel(settings.providers, effort) ?: stringResource(R.string.model_list_select_model),
                        Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    GlyphIcon(Glyphs.Expand, null, size = 16.dp)
                }
                IconButton(onClick = { if (loading) session.collapsed = true else close() }, enabled = enabled) {
                    Icon(HugeIcons.Cancel01, stringResource(R.string.cancel), Modifier.size(20.dp))
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    TranslationLanguageSelector(language, enabled = enabled, onOtherLanguage = { otherLanguage = true }) {
                        language = it
                    }
                }
                Button(
                    enabled = enabled && (loading || blocked == null),
                    onClick = {
                        failedApply = false
                        when {
                            loading -> {
                                run.stopped = true
                                run.running = false
                            }
                            model == null -> picker.open()
                            else -> start()
                        }
                    },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(stringResource(when {
                        loading -> R.string.stop
                        model == null -> R.string.model_list_select_model
                        run != null -> R.string.workspace_editor_retry
                        else -> R.string.translate
                    }))
                }
            }
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SegmentedButton(bilingual, { bilingual = true }, segmentShape(0, 2), enabled = enabled, icon = {}) {
                    Text(stringResource(R.string.workspace_translate_bilingual))
                }
                SegmentedButton(!bilingual, { bilingual = false }, segmentShape(1, 2), enabled = enabled, icon = {}) {
                    Text(stringResource(R.string.workspace_translate_only))
                }
            }
            Box(Modifier.fillMaxWidth().height(4.dp)) {
                androidx.compose.animation.AnimatedVisibility(
                    loading || applying, enter = fadeIn(motion.fastEffectsSpec()), exit = fadeOut(motion.fastEffectsSpec()),
                ) {
                    LoadingTrack(Modifier.fillMaxWidth())
                }
            }
            WorkspaceDraftColumn(
                Modifier.weight(1f, fill = false).fillMaxWidth().heightIn(min = 104.dp, max = 360.dp),
                rememberScrollState(),
            ) {
                if (message != null) Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                val hasText = run?.text?.isNotBlank() == true
                AnimatedVisibility(bilingual || !hasText, enter = enter, exit = exit) {
                    Column {
                        Text(stringResource(R.string.tuiqiao_original), style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        WorkspaceDraftText(session.original)
                    }
                }
                AnimatedVisibility(hasText, enter = enter, exit = exit) {
                    Column {
                        Text(stringResource(R.string.translation_text), style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary)
                        SelectionContainer { WorkspaceDraftText(run?.text.orEmpty()) }
                    }
                }
            }
            if (run == null && blocked == null && selected.providers.cliFor(modelId) != null) {
                PendingLongText(owner) { start(it.taskId) }
            }
            if (progress != null && preview == null) {
                LongTextActions(progress, if (!loading && blocked == null && run.work.owner == owner) {
                    { start(progress.taskId) }
                } else null)
            } else if (progress?.inputDelivery != null) {
                LongTextDeliveryNotice(progress.inputDelivery)
            }
            AnimatedVisibility(preview != null, enter = enter, exit = exit) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { preview?.let { context.writeClipboardText(it) } }, enabled = enabled && preview != null) {
                        GlyphIcon(Glyphs.Copy, null, size = 16.dp)
                        Text(stringResource(R.string.copy), Modifier.padding(start = 6.dp))
                    }
                    Button(
                        enabled = enabled && blocked == null && preview != null && preview != session.original,
                        onClick = {
                            if (preview != null && request === run && !applying && !closing) {
                                applying = true
                                scope.launch {
                                    failedApply = !onApply(preview)
                                    if (failedApply) applying = false else close()
                                }
                            }
                        },
                    ) { Text(stringResource(if (applying) R.string.workspace_editor_saving else R.string.qubagu_mark_apply)) }
                }
            }
        }
    }
    ModelListSheet(state = picker, currentCliEffort = effort, onSelectWithEffort = { model, level ->
        modelId = model.id
        effort = level
    })
    if (otherLanguage) OtherLanguageSheet(
        onSelect = { language = it },
        onDismiss = { otherLanguage = false },
    )
}

@Composable
private fun OtherLanguageSheet(onSelect: (Locale) -> Unit, onDismiss: () -> Unit) {
    val display = LocalConfiguration.current.locales[0]
    val sheet = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    val languages by produceState<Map<Locale, String>>(emptyMap(), display) {
        value = withContext(Dispatchers.Default) {
            val frequent = listOf("ru", "pt", "ar", "th", "vi", "id")
            (frequent + Locale.getISOLanguages()).map { Locale.forLanguageTag(it) }.associateWith {
                listOf(it.language, it.getDisplayLanguage(display), it.getDisplayLanguage(it), it.getDisplayLanguage(Locale.ENGLISH))
                    .joinToString(" ")
            }
        }
    }
    val choices = remember(query, languages) {
        val search = query.trim()
        val matches = languages.filterValues { it.contains(search, ignoreCase = true) }.keys
        val exact = if (search.length in 2..64) {
            runCatching { Locale.Builder().setLanguageTag(search).build() }.getOrNull()?.takeIf { it.language.isNotBlank() }
        } else null
        // Many ordinary names (such as "Russian") also parse as syntactically valid language tags.
        if (exact != null && (matches.isEmpty() || exact in languages)) listOf(exact) + (matches - exact)
        else matches.toList()
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
            OutlinedTextField(
                value = query, onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(), singleLine = true,
                placeholder = { Text(stringResource(R.string.workspace_translate_search)) },
                leadingIcon = { GlyphIcon(Glyphs.Search, null) },
            )
            LazyColumn(Modifier.fillMaxWidth().height(320.dp)) {
                if (languages.isEmpty()) item { LoadingTrack(Modifier.fillMaxWidth()) }
                else if (choices.isEmpty()) item {
                    Text(stringResource(R.string.workspace_translate_no_language), Modifier.padding(vertical = 12.dp))
                }
                items(choices, key = { it.toLanguageTag() }) { locale ->
                    Row(
                        Modifier.fillMaxWidth().clickable {
                            onSelect(locale)
                            scope.launch {
                                sheet.hide()
                                onDismiss()
                            }
                        }.heightIn(min = 44.dp).padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(locale.getDisplayName(display), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        Text(locale.toLanguageTag(), style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

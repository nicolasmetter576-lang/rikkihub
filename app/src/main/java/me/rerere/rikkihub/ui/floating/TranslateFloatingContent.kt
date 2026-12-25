package me.rerere.rikkihub.ui.floating

import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.components.ui.inputSurface
import me.rerere.rikkihub.ui.theme.composerSurface
import androidx.compose.material3.LocalContentColor
import androidx.compose.ui.graphics.lerp
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert01
import me.rerere.hugeicons.stroke.Camera01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Clipboard
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Lock
import me.rerere.hugeicons.stroke.LockOpen
import me.rerere.hugeicons.stroke.Stop
import me.rerere.hugeicons.stroke.Translate
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.LongTextInputDelivery
import me.rerere.rikkihub.data.ai.LongTextTask
import me.rerere.rikkihub.data.ai.ScreenshotVisionOutcome
import me.rerere.rikkihub.data.ai.ScreenshotVisionProtocolException
import me.rerere.rikkihub.data.ai.ScreenshotVisionTruncatedException
import me.rerere.rikkihub.data.ai.TranslationRunner
import me.rerere.rikkihub.data.ai.VisionModelUnsupportedException
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.ui.components.ai.LongTextDeliveryNotice
import me.rerere.rikkihub.ui.components.ai.translationLanguageName
import me.rerere.rikkihub.ui.components.ui.RabbitLoadingIndicator
import me.rerere.rikkihub.utils.writeClipboardText
import java.util.Locale
import kotlin.uuid.Uuid

enum class TranslateOrigin {
    SELECTION,
    SCREENSHOT,
    MANUAL,
}

internal enum class ScreenshotGuidance {
    OFFLINE_MODEL_MISSING,
    VISION_MODEL_UNSUPPORTED,
}

/**
 * Per-overlay translation state that survives picker round-trips, rotation, and host rebuilds.
 * Keeps no Android View/Window references; all state mutations run on the main thread.
 */
internal class FloatingTranslateSession(
    val origin: TranslateOrigin,
    initialSource: String,
    private val scope: CoroutineScope,
    private val runner: Lazy<TranslationRunner>,
    private val settings: () -> Settings,
    private val fallbackErrorMessage: String,
    private val onHistorySaveFailure: (Throwable) -> Unit = {},
    private val onCancelExternal: () -> Unit = {},
) {
    var sourceField by mutableStateOf(TextFieldValue(initialSource, TextRange(initialSource.length)))
        private set
    var translatedText by mutableStateOf("")
        private set
    var recognizing by mutableStateOf(false)
        private set
    var translating by mutableStateOf(false)
        private set
    var errorMessage by mutableStateOf<String?>(null)
        private set
    var emptyResult by mutableStateOf(false)
        private set
    var inputDelivery by mutableStateOf<LongTextInputDelivery?>(null)
        private set
    var screenshotGuidance by mutableStateOf<ScreenshotGuidance?>(null)
        private set
    var editRevision: Long = 0L
        private set

    val isBusy: Boolean get() = recognizing || translating
    val isSensitive: Boolean get() = origin == TranslateOrigin.SCREENSHOT

    private var currentJob: Job? = null

    private data class ResultOrigin(val source: String, val language: Locale, val modelId: Uuid, val effort: String?)
    private var resultOrigin by mutableStateOf<ResultOrigin?>(null)

    private fun originOf(source: String, language: Locale? = null): ResultOrigin {
        val current = settings()
        return ResultOrigin(
            source, language ?: Locale.forLanguageTag(current.translateTargetLanguage),
            current.translateModeId, current.translateCliEffort,
        )
    }

    fun isPreviousResult(current: Settings): Boolean {
        val origin = resultOrigin ?: return false
        return translatedText.isNotBlank() && (origin.source != sourceField.text ||
            origin.language != Locale.forLanguageTag(current.translateTargetLanguage) ||
            origin.modelId != current.translateModeId ||
            origin.effort != current.translateCliEffort)
    }

    fun updateSourceField(value: TextFieldValue) {
        if (value.text != sourceField.text) editRevision++
        sourceField = value
    }

    fun replaceSourceText(text: String) {
        editRevision++
        sourceField = TextFieldValue(text, TextRange(text.length))
        errorMessage = null
        emptyResult = false
        screenshotGuidance = null
    }

    fun beginRecognizing() {
        val previous = currentJob
        currentJob = null
        previous?.cancel()
        translating = false
        recognizing = true
        translatedText = ""
        errorMessage = null
        emptyResult = false
        screenshotGuidance = null
    }

    fun markRecognizeFailed(message: String) {
        recognizing = false
        translating = false
        errorMessage = message
        emptyResult = false
        screenshotGuidance = null
    }

    fun markGuidance(guidance: ScreenshotGuidance, message: String) {
        recognizing = false
        translating = false
        errorMessage = message
        emptyResult = false
        screenshotGuidance = guidance
    }

    fun applyOcrSource(expectedRevision: Long, text: String): Boolean {
        recognizing = false
        if (editRevision != expectedRevision) return false
        replaceSourceText(text)
        return true
    }

    fun runScreenshotVision(
        imageDataUri: String,
        expectedRevision: Long,
        emptyScreenMessage: String,
        visionUnsupportedMessage: String,
        truncatedMessage: String,
        incompleteMessage: String,
        protocolErrorMessage: String,
        localCli: Boolean = false,
    ) {
        errorMessage = null
        emptyResult = false
        screenshotGuidance = null
        translatedText = ""
        val origin = originOf(sourceField.text)
        resultOrigin = origin
        recognizing = true
        translating = true

        val job = scope.launch(start = CoroutineStart.LAZY) {
            val activeJob = coroutineContext[Job]
            try {
                val outcome = runner.value.translateScreenshotImage(
                    imageDataUri = imageDataUri,
                    onStreamUpdate = { progress ->
                        if (currentJob === activeJob) {
                            recognizing = false
                            if (progress.sourceText.isNotEmpty()) {
                                resultOrigin = origin.copy(source = progress.sourceText)
                                if (editRevision == expectedRevision) {
                                    sourceField = TextFieldValue(progress.sourceText, TextRange(progress.sourceText.length))
                                }
                            }
                            if (progress.translatedText.isNotEmpty()) {
                                translatedText = progress.translatedText
                            }
                        }
                    },
                    beforeCommit = { finalOutcome ->
                        if (currentJob === activeJob) {
                            recognizing = false
                            translating = false
                            currentJob = null
                            when (finalOutcome) {
                                ScreenshotVisionOutcome.EmptyScreen -> {
                                    errorMessage = emptyScreenMessage
                                    emptyResult = false
                                }
                                is ScreenshotVisionOutcome.Translated -> {
                                    if (finalOutcome.sourceText.isNotBlank()) {
                                        resultOrigin = origin.copy(source = finalOutcome.sourceText)
                                        if (editRevision == expectedRevision) {
                                            sourceField = TextFieldValue(
                                                finalOutcome.sourceText,
                                                TextRange(finalOutcome.sourceText.length),
                                            )
                                        }
                                    }
                                    translatedText = finalOutcome.translatedText
                                    if (finalOutcome.incomplete) errorMessage = incompleteMessage
                                    emptyResult = finalOutcome.translatedText.isBlank()
                                }
                            }
                            true
                        } else {
                            false
                        }
                    },
                )
                (outcome as? ScreenshotVisionOutcome.Translated)?.historySaveError?.let(onHistorySaveFailure)
            } catch (e: CancellationException) {
                throw e
            } catch (_: VisionModelUnsupportedException) {
                if (currentJob === activeJob) {
                    screenshotGuidance = ScreenshotGuidance.VISION_MODEL_UNSUPPORTED
                    errorMessage = visionUnsupportedMessage
                }
            } catch (_: ScreenshotVisionTruncatedException) {
                if (currentJob === activeJob) {
                    errorMessage = truncatedMessage
                }
            } catch (_: ScreenshotVisionProtocolException) {
                if (currentJob === activeJob) {
                    if (localCli) screenshotGuidance = ScreenshotGuidance.VISION_MODEL_UNSUPPORTED
                    errorMessage = protocolErrorMessage
                }
            } catch (e: Exception) {
                if (currentJob === activeJob) {
                    if (localCli) screenshotGuidance = ScreenshotGuidance.VISION_MODEL_UNSUPPORTED
                    errorMessage = e.message?.takeIf { it.isNotBlank() } ?: fallbackErrorMessage
                }
            } finally {
                if (currentJob === activeJob) {
                    currentJob = null
                    recognizing = false
                    translating = false
                }
            }
        }
        val previous = currentJob
        currentJob = job
        previous?.cancel()
        job.start()
    }

    fun clearComposition() {
        if (sourceField.composition != null) {
            sourceField = sourceField.copy(composition = null)
        }
    }

    fun selectedSourceText(): String? {
        val text = sourceField.text
        val selection = sourceField.selection
        if (selection.collapsed) return null
        val start = selection.min.coerceIn(0, text.length)
        val end = selection.max.coerceIn(start, text.length)
        return text.substring(start, end).takeIf { it.isNotBlank() }
    }

    fun clearSource() {
        cancel()
        editRevision++
        sourceField = TextFieldValue("")
        translatedText = ""
        errorMessage = null
        emptyResult = false
        inputDelivery = null
        screenshotGuidance = null
    }

    fun translate(overrideText: String? = null, targetLanguage: Locale? = null) {
        val textToTranslate = overrideText ?: sourceField.text
        if (textToTranslate.isBlank()) return

        errorMessage = null
        emptyResult = false
        inputDelivery = null
        screenshotGuidance = null
        recognizing = false
        translatedText = ""
        // 只译选段时也记整段原文，否则刚译完就会被当成上次的译文
        resultOrigin = originOf(sourceField.text, targetLanguage)
        translating = true

        val job = scope.launch(start = CoroutineStart.LAZY) {
            val activeJob = coroutineContext[Job]
            val progressTask = LongTextTask(onProgress = { progress ->
                if (progress.inputDelivery != null) {
                    withContext(Dispatchers.Main.immediate) {
                        if (currentJob === activeJob) inputDelivery = progress.inputDelivery
                    }
                }
            })
            try {
                val result = runner.value.translate(
                    sourceText = textToTranslate,
                    targetLanguage = targetLanguage,
                    sensitiveContent = isSensitive,
                    task = progressTask,
                    onStreamUpdate = { snapshot ->
                        if (currentJob === activeJob) translatedText = snapshot
                    },
                    beforeCommit = { finalText ->
                        if (currentJob === activeJob) {
                            translatedText = finalText
                            emptyResult = finalText.isBlank()
                            translating = false
                            currentJob = null
                            true
                        } else {
                            false
                        }
                    },
                )
                result?.historySaveError?.let(onHistorySaveFailure)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (currentJob === activeJob) {
                    errorMessage = e.message?.takeIf { it.isNotBlank() } ?: fallbackErrorMessage
                }
            } finally {
                if (currentJob === activeJob) {
                    currentJob = null
                    translating = false
                }
            }
        }
        val previous = currentJob
        currentJob = job
        previous?.cancel()
        job.start()
    }

    fun cancel() {
        val previous = currentJob
        currentJob = null
        recognizing = false
        translating = false
        previous?.cancel()
        onCancelExternal()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TranslateFloatingPanel(
    session: FloatingTranslateSession,
    panelHeight: Dp,
    opacity: Float,
    locked: Boolean,
    targetLanguage: Locale,
    modelName: String,
    hasModel: Boolean,
    previousResult: Boolean,
    onToggleLock: () -> Unit,
    onPickLanguage: () -> Unit,
    onPickModel: () -> Unit,
    onPaste: () -> Unit,
    onDismiss: () -> Unit,
    onScreenshotTranslate: (() -> Unit)? = null,
    onOpenTranslateSettings: (() -> Unit)? = null,
    onSwitchToVisionMode: (() -> Unit)? = null,
    onSwitchToOfflineMode: (() -> Unit)? = null,
    onPickVision: (() -> Unit)? = null,
    inputGate: FloatingInputGate? = null,
) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val textMenu = remember { InlineTextContextMenu() }
    val sourceScroll = rememberScrollState()
    val resultScroll = rememberScrollState()
    val bodyStyle = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp)

    if (inputGate != null) {
        LaunchedEffect(inputGate.focusNow) {
            if (inputGate.focusNow) {
                focusRequester.requestFocus()
                keyboard?.show()
            }
        }
        val imeVisible = WindowInsets.isImeVisible
        var imeShown by remember { mutableStateOf(false) }
        var editingStartedAtMs by remember { mutableStateOf(0L) }
        LaunchedEffect(inputGate.editable) {
            imeShown = false
            if (inputGate.editable) editingStartedAtMs = SystemClock.uptimeMillis()
        }
        LaunchedEffect(imeVisible, inputGate.editable) {
            if (!inputGate.editable) {
                imeShown = false
                return@LaunchedEffect
            }
            if (imeVisible) {
                val remaining = 350L - (SystemClock.uptimeMillis() - editingStartedAtMs)
                if (remaining > 0L) delay(remaining)
                imeShown = true
            } else if (imeShown) {
                delay(180L)
                imeShown = false
                inputGate.onEnd()
            }
        }
    }

    var stickResultToBottom by remember(session) { mutableStateOf(true) }
    LaunchedEffect(resultScroll) {
        snapshotFlow { resultScroll.isScrollInProgress to resultScroll.canScrollForward }
            .collect { (scrolling, canForward) ->
                if (scrolling) stickResultToBottom = !canForward
            }
    }
    LaunchedEffect(session.translatedText.length, session.translating) {
        if (session.translating && stickResultToBottom && resultScroll.maxValue > 0) {
            resultScroll.scrollTo(resultScroll.maxValue)
        }
    }

    val selectedSource = session.selectedSourceText()
    val effectiveSource = selectedSource ?: session.sourceField.text

    fun triggerTranslate() {
        val target = session.selectedSourceText() ?: session.sourceField.text
        if (target.isBlank()) return
        focusManager.clearFocus()
        keyboard?.hide()
        inputGate?.onEnd?.invoke()
        session.translate(overrideText = target)
    }

    HalfScreenPanel(
        height = panelHeight,
        opacity = opacity,
        modifier = Modifier.testTag("floating_translate_panel"),
        header = {
            TranslatePanelHeader(
                recognizing = session.recognizing,
                translating = session.translating,
                hasResult = session.translatedText.isNotBlank() && !previousResult,
                emptyResult = session.emptyResult,
                errorMessage = session.errorMessage,
                locked = locked,
                onToggleLock = onToggleLock,
                onDismiss = onDismiss,
            )
        },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(28.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            PanelPickerButton(
                label = translationLanguageName(targetLanguage),
                description = stringResource(R.string.floating_translate_pick_language),
                onClick = onPickLanguage,
                modifier = Modifier
                    .weight(1f)
                    .testTag("floating_translate_pick_language"),
            )
            PanelPickerButton(
                label = modelName,
                description = stringResource(R.string.floating_chat_pick_model),
                onClick = onPickModel,
                modifier = Modifier
                    .weight(1f)
                    .testTag("floating_translate_pick_model"),
            )
        }

        textMenu.Bar()

        CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides textMenu) {
            BoxWithConstraints(
                modifier = Modifier
                    .weight(0.42f)
                    .fillMaxWidth()
                    .inputSurface(),
            ) {
                val minFieldHeight = (maxHeight - 16.dp).coerceAtLeast(0.dp)
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(sourceScroll)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = minFieldHeight),
                    ) {
                        BasicTextField(
                            value = session.sourceField,
                            onValueChange = session::updateSourceField,
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(focusRequester)
                                .testTag("floating_translate_source"),
                            readOnly = inputGate?.editable == false,
                            textStyle = bodyStyle.copy(color = colors.onSurface),
                            cursorBrush = SolidColor(colors.primary),
                            decorationBox = { innerTextField ->
                                Box(Modifier.fillMaxWidth()) {
                                    if (session.sourceField.text.isEmpty()) {
                                        Text(
                                            text = stringResource(R.string.translator_page_input_placeholder),
                                            style = bodyStyle,
                                            color = colors.onSurfaceVariant,
                                        )
                                    }
                                    innerTextField()
                                }
                            },
                        )
                        if (inputGate?.editable == false) {
                            Box(
                                modifier = Modifier
                                    .matchParentSize()
                                    .clickable(
                                        interactionSource = null,
                                        indication = null,
                                        onClick = inputGate.onRequest,
                                    ),
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .composerSurface(MaterialTheme.shapes.medium)
                    .padding(3.dp)
                    .height(34.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                FilledTonalButton(
                    onClick = onPaste,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    modifier = Modifier
                        .height(34.dp)
                        .testTag("floating_translate_paste"),
                ) {
                    Icon(HugeIcons.Clipboard, contentDescription = null, modifier = Modifier.size(14.dp))
                    Text(
                        text = stringResource(R.string.translator_page_paste),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                }
                if (onScreenshotTranslate != null) {
                    CompactHeaderAction(
                        icon = HugeIcons.Camera01,
                        contentDescription = stringResource(R.string.assistive_screenshot_translate),
                        onClick = {
                            focusManager.clearFocus()
                            keyboard?.hide()
                            inputGate?.onEnd?.invoke()
                            onScreenshotTranslate()
                        },
                        modifier = Modifier
                            .size(30.dp)
                            .testTag("floating_translate_screenshot"),
                    )
                }
                if (session.sourceField.text.isNotEmpty()) {
                    CompactHeaderAction(
                        icon = HugeIcons.Cancel01,
                        contentDescription = stringResource(R.string.translator_page_clear_input),
                        onClick = {
                            focusManager.clearFocus()
                            keyboard?.hide()
                            inputGate?.onEnd?.invoke()
                            session.clearSource()
                        },
                        modifier = Modifier
                            .size(30.dp)
                            .testTag("floating_translate_clear"),
                    )
                }
                Spacer(Modifier.weight(1f))
                CompactHeaderAction(
                    icon = HugeIcons.Copy01,
                    contentDescription = stringResource(R.string.copy),
                    enabled = session.translatedText.isNotBlank(),
                    onClick = {
                        val text = session.translatedText
                        if (text.isNotBlank()) {
                            context.writeClipboardText(text)
                            Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier
                        .size(30.dp)
                        .testTag("floating_translate_copy"),
                )
                if (session.isBusy) {
                    FilledTonalButton(
                        onClick = session::cancel,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier
                            .height(34.dp)
                            .testTag("floating_translate_cancel"),
                    ) {
                        Icon(HugeIcons.Stop, contentDescription = null, modifier = Modifier.size(14.dp))
                        Text(
                            text = stringResource(R.string.translator_page_cancel),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                } else {
                    Button(
                        onClick = if (hasModel) ::triggerTranslate else onPickModel,
                        enabled = !hasModel || effectiveSource.isNotBlank(),
                        shape = MaterialTheme.shapes.small,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier
                            .height(34.dp)
                            .testTag("floating_translate_run"),
                    ) {
                        GlyphIcon(Glyphs.Translate, null, size = 14.dp)
                        Text(
                            text = stringResource(
                                if (!hasModel) R.string.model_list_select_model
                                else if (selectedSource != null) R.string.floating_translate_selection
                                else R.string.translator_page_translate,
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                }
            }

            Column(
                modifier = Modifier
                    .weight(0.58f)
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.small)
                    .background(colors.surfaceContainerLowest.copy(alpha = 0.7f)),
            ) {
                // 放在滚动区外，长译文滚到底时也看得到
                if (previousResult) {
                    Text(
                        text = stringResource(R.string.translator_page_previous_result),
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.primary,
                        modifier = Modifier
                            .padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 4.dp)
                            .testTag("floating_translate_previous"),
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(resultScroll)
                        .padding(start = 10.dp, end = 10.dp, top = if (previousResult) 0.dp else 8.dp, bottom = 8.dp),
                ) {
                    when {
                        session.screenshotGuidance != null && !session.isBusy -> {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = session.errorMessage.orEmpty(),
                                    style = bodyStyle,
                                    color = colors.onSurfaceVariant,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("floating_translate_guidance"),
                                )
                                androidx.compose.foundation.layout.FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    when (session.screenshotGuidance) {
                                        ScreenshotGuidance.OFFLINE_MODEL_MISSING -> {
                                            if (onOpenTranslateSettings != null) {
                                                Button(
                                                    onClick = onOpenTranslateSettings,
                                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                                    modifier = Modifier
                                                        .height(34.dp)
                                                        .testTag("floating_translate_go_download"),
                                                ) {
                                                    Text(
                                                        text = stringResource(R.string.screenshot_translate_go_download),
                                                        style = MaterialTheme.typography.labelMedium,
                                                    )
                                                }
                                            }
                                            if (onSwitchToVisionMode != null) {
                                                OutlinedButton(
                                                    onClick = onSwitchToVisionMode,
                                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                                    modifier = Modifier
                                                        .height(34.dp)
                                                        .testTag("floating_translate_switch_vision"),
                                                ) {
                                                    Text(
                                                        text = stringResource(R.string.screenshot_translate_switch_vision),
                                                        style = MaterialTheme.typography.labelMedium,
                                                    )
                                                }
                                            }
                                        }
                                        ScreenshotGuidance.VISION_MODEL_UNSUPPORTED -> {
                                            if (onPickVision != null) {
                                                CliChoiceChip(stringResource(R.string.agy_vision_change), false, onPickVision)
                                            } else if (onOpenTranslateSettings != null) {
                                                Button(
                                                    onClick = onOpenTranslateSettings,
                                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                                    modifier = Modifier
                                                        .height(34.dp)
                                                        .testTag("floating_translate_open_settings"),
                                                ) {
                                                    Text(
                                                        text = stringResource(R.string.screenshot_translate_open_settings),
                                                        style = MaterialTheme.typography.labelMedium,
                                                    )
                                                }
                                            }
                                            if (onSwitchToOfflineMode != null) {
                                                OutlinedButton(
                                                    onClick = onSwitchToOfflineMode,
                                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                                    modifier = Modifier
                                                        .height(34.dp)
                                                        .testTag("floating_translate_switch_offline"),
                                                ) {
                                                    Text(
                                                        text = stringResource(if (onPickVision == null) R.string.screenshot_translate_switch_offline else R.string.agy_offline_translate),
                                                        style = MaterialTheme.typography.labelMedium,
                                                    )
                                                }
                                            }
                                        }
                                        null -> Unit
                                    }
                                }
                            }
                        }
                        session.errorMessage != null && session.translatedText.isEmpty() && !session.isBusy -> {
                            SelectionContainer {
                                Text(
                                    text = session.errorMessage.orEmpty(),
                                    style = bodyStyle,
                                    color = colors.error,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("floating_translate_error"),
                                )
                            }
                        }
                        session.translatedText.isNotEmpty() -> {
                            val resultBody: @Composable () -> Unit = {
                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    if (session.errorMessage != null && !session.isBusy) {
                                        Text(
                                            text = session.errorMessage.orEmpty(),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.error,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .testTag("floating_translate_error"),
                                        )
                                    }
                                    if (session.inputDelivery != null) {
                                        LongTextDeliveryNotice(session.inputDelivery)
                                    }
                                    Text(
                                        text = session.translatedText,
                                        style = bodyStyle,
                                        color = colors.onSurface,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("floating_translate_result"),
                                    )
                                }
                            }
                            // Skip SelectionContainer while streaming to avoid ConcurrentModificationException.
                            if (!session.isBusy) SelectionContainer { resultBody() } else resultBody()
                        }
                        session.emptyResult && !session.isBusy -> {
                            Text(
                                text = stringResource(R.string.floating_translate_empty_result),
                                style = bodyStyle,
                                color = colors.onSurfaceVariant,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        else -> {
                            Text(
                                text = stringResource(
                                    when {
                                        session.recognizing -> R.string.screenshot_translate_recognizing
                                        session.translating -> R.string.translating
                                        else -> R.string.translator_page_result_placeholder
                                    },
                                ),
                                style = bodyStyle,
                                color = colors.onSurfaceVariant,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TranslatePanelHeader(
    recognizing: Boolean,
    translating: Boolean,
    hasResult: Boolean,
    emptyResult: Boolean,
    errorMessage: String?,
    locked: Boolean,
    onToggleLock: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ink = LocalContentColor.current
    val faded = ink.copy(alpha = .78f)
    val error = lerp(ink, MaterialTheme.colorScheme.error, .45f)
    val busy = recognizing || translating
    val failed = !busy && errorMessage != null
    val statusText = when {
        recognizing -> stringResource(R.string.screenshot_translate_recognizing)
        translating -> stringResource(R.string.translating)
        failed -> null
        hasResult -> stringResource(R.string.floating_chat_status_done)
        emptyResult -> null
        else -> stringResource(R.string.floating_chat_status_idle)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 32.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (busy) {
            RabbitLoadingIndicator(modifier = Modifier.size(20.dp))
        } else if (failed) {
            Icon(HugeIcons.Alert01, null, Modifier.size(18.dp), error)
        } else {
            GlyphIcon(Glyphs.Translate, null, size = 18.dp)
        }
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text(
                text = stringResource(R.string.translator_page_title),
                style = MaterialTheme.typography.labelLarge,
                color = ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (statusText != null) {
                Text(
                    text = "·",
                    style = MaterialTheme.typography.labelSmall,
                    color = faded,
                )
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = faded,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("floating_translate_status"),
                )
            }
        }
        CompactHeaderAction(
            icon = if (locked) HugeIcons.Lock else HugeIcons.LockOpen,
            contentDescription = stringResource(if (locked) R.string.floating_chat_unlock else R.string.floating_chat_lock),
            onClick = onToggleLock,
            modifier = Modifier.testTag("floating_translate_lock"),
        )
        CompactHeaderAction(
            icon = HugeIcons.Cancel01,
            contentDescription = stringResource(R.string.floating_chat_close),
            onClick = onDismiss,
            modifier = Modifier.testTag("floating_translate_close"),
        )
    }
}

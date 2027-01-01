package me.rerere.rikkihub.data.ai

import android.graphics.Bitmap
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.classifyProviderFinishReason
import me.rerere.rikkihub.data.cli.AgyDraftSlice
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.service.autotranslate.AutoTranslateBatchProtocol
import me.rerere.rikkihub.service.autotranslate.AutoTranslateVisionParser
import me.rerere.rikkihub.service.autotranslate.AutoVisionParsed
import me.rerere.rikkihub.service.autotranslate.BatchParseResult
import me.rerere.rikkihub.utils.applyPlaceholders
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.uuid.Uuid

internal fun Model.supportsTextTranslation(owner: ProviderSetting): Boolean =
    type == ModelType.CHAT && owner !is ProviderSetting.Siwc && providerOverwrite !is ProviderSetting.Siwc

internal fun Settings.translationModel(): Model? {
    val model = providers.findModelById(translateModeId) ?: return null
    // 停用只隐藏选择器中的提供商，不影响之前选定的模型和自定义网关。
    val owner = model.findProvider(providers, checkOverwrite = false) ?: return null
    return model.takeIf { it.supportsTextTranslation(owner) }
}

fun Model.supportsScreenshotVision(provider: ProviderSetting): Boolean =
    type == ModelType.CHAT && Modality.TEXT in outputModalities && when (provider) {
        is ProviderSetting.AntigravityCli -> true
        else -> Modality.IMAGE in inputModalities && !ModelRegistry.QWEN_MT.match(modelId)
    }

class VisionModelUnsupportedException(
    message: String = "Model does not support screenshot vision",
) : IllegalStateException(message)

class ScreenshotVisionTruncatedException(
    message: String = "Screenshot vision output was truncated",
) : IllegalStateException(message)

class ScreenshotVisionProtocolException(
    message: String = "Invalid screenshot vision response",
) : IllegalStateException(message)

sealed interface ScreenshotVisionStreamEvent {
    data class Partial(val progress: ScreenshotVisionProgress) : ScreenshotVisionStreamEvent
    data class Completed(val parsed: ScreenshotVisionParsed, val modelId: Uuid) : ScreenshotVisionStreamEvent
}

class TranslationHandler(
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder? = null,
) {
    fun translateText(
        settings: Settings,
        sourceText: String,
        targetLanguage: Locale,
        sensitiveContent: Boolean = false,
        requireComplete: Boolean = false,
        task: LongTextTask? = null,
        conversationId: Uuid? = null,
        allowGlobalArchive: Boolean = false,
        onStreamUpdate: ((String) -> Unit)? = null,
    ): Flow<String> = flow {
        fun checkFinish(reason: String?) {
            check(!requireComplete || classifyProviderFinishReason(reason) == null) {
                "Translation stopped before completion"
            }
        }
        val model = settings.providers.findModelById(settings.translateModeId)
            ?: error("Translation model not found")
        val provider = model.findProvider(settings.providers)
            ?: error("Translation provider not found")

        val providerHandler = usageRecorder.wrapOrSelf(
            providerManager.getProviderByType(provider), UsageTag(UsageSource.TRANSLATION),
        )

        if (provider is ProviderSetting.AntigravityCli) {
            val cli = CliLongText.create(providerManager, usageRecorder, UsageTag(UsageSource.TRANSLATION), provider,
                TextGenerationParams(model = model, cliEffort = settings.translateCliEffort, sensitiveContent = sensitiveContent),
                task, 120_000, conversationId = conversationId, allowGlobalArchive = allowGlobalArchive)
            val template = settings.translatePrompt
            var last = ""
            suspend fun show(value: String) {
                if (value != last && value.isNotBlank()) {
                    last = value
                    onStreamUpdate?.invoke(value)
                    emit(value)
                }
            }
            val terms = linkedSetOf<String>()
            val result = cli.run(sourceText, longTextKey(template, targetLanguage.toLanguageTag()), "翻译", notes = terms,
                prompt = { part, done ->
                    val prompt = template.applyPlaceholders("target_lang" to targetLanguage.toString(), "source_text" to part.input)
                    if (part.original.length == sourceText.length) listOf(UIMessage.user(prompt))
                    else {
                        val before = sourceText.substring(maxOf(0, part.start - 300), part.start).dropWhile { it.isLowSurrogate() }
                        val after = sourceText.substring(part.end, minOf(sourceText.length, part.end + 200)).dropLastWhile { it.isHighSurrogate() }
                        listOf(UIMessage.system("""
                            只翻译当前第 ${part.number} 段，保留行、空白、代码围栏和占位符。不要翻译参考材料。
                            上段末尾原文：$before
                            上段末尾译文：${done.takeLast(400).dropWhile { it.isLowSurrogate() }}
                            后文开头：$after
                            已定术语：${terms.joinToString("、").take(1000)}
                            只输出 <translation-${part.number}>本段译文</translation-${part.number}>，其后可另附 <terms>原文=译名（每行一条）</terms>。
                        """.trimIndent()), UIMessage.user(prompt))
                    }
                }, decode = { part, raw ->
                    val open = "<translation-${part.number}>"
                    val close = "</translation-${part.number}>"
                    if (part.original.length == sourceText.length || open !in raw) raw else {
                        if (close !in raw) throw CliTruncated()
                        val tail = raw.substringAfter(close)
                        if ("<terms>" in tail) {
                            terms += tail.substringAfter("<terms>").substringBefore("</terms>").lines().filter { '=' in it && it.length <= 100 }
                        }
                        raw.substringAfter(open).substringBefore(close)
                    }
                }, display = { raw ->
                    if (raw.startsWith("<translation-")) raw.substringAfter(">", "").substringBefore("</translation-")
                    else raw
                }, preview = ::show, originalSlice = { part, messages ->
                    val rendered = template.replace("{target_lang}", targetLanguage.toString())
                    val start = rendered.indexOf("{source_text}")
                    if (start >= 0 && part.original.isNotEmpty()) {
                        AgyDraftSlice(messages.last().id, start + part.prefix.length, part.original)
                    } else null
                })
            show(result)
            if (!requireComplete) cli.discard()
        } else if (!ModelRegistry.QWEN_MT.match(model.modelId)) {
            // Use regular translation with prompt
            val prompt = settings.translatePrompt.applyPlaceholders(
                "target_lang" to targetLanguage.toString(),
                "source_text" to sourceText,
            )

            var messages = listOf(UIMessage.user(prompt))
            val streamChunkHandler = StreamChunkHandler(model)
            var dirty = false
            var hasSnapped = false
            var lastSnapshotNanos = 0L
            var lastEmittedText = ""

            suspend fun emitPreview() {
                messages = streamChunkHandler.snapshot()
                dirty = false
                hasSnapped = true
                lastSnapshotNanos = System.nanoTime()
                val translatedText = messages.lastOrNull()?.toText().orEmpty()
                if (translatedText.isNotBlank() && translatedText != lastEmittedText) {
                    lastEmittedText = translatedText
                    onStreamUpdate?.invoke(translatedText)
                    emit(translatedText)
                }
            }

            providerHandler.streamText(
                providerSetting = provider,
                messages = messages,
                params = TextGenerationParams(
                    model = model,
                    cliEffort = settings.translateCliEffort,
                    reasoningLevel = ReasoningLevel.fromBudgetTokens(settings.translateThinkingBudget),
                    sensitiveContent = sensitiveContent,
                ),
            ).collect { chunk ->
                if (chunk is StreamChunk.Finish) checkFinish(chunk.finishReason)
                streamChunkHandler.ingest(messages, chunk)
                dirty = true
                val isVisibleDelta = chunk is StreamChunk.TextDelta && chunk.text.isNotEmpty()
                val now = System.nanoTime()
                if (
                    (!hasSnapped && isVisibleDelta) ||
                    (hasSnapped && now - lastSnapshotNanos >= STREAM_PREVIEW_THROTTLE_NANOS)
                ) {
                    emitPreview()
                }
            }
            if (dirty) {
                emitPreview()
            }
        } else {
            // Use Qwen MT model with special translation options
            val messages = listOf(UIMessage.user(sourceText))
            val result = providerHandler.generateText(
                providerSetting = provider,
                messages = messages,
                params = TextGenerationParams(
                    model = model,
                    cliEffort = settings.translateCliEffort,
                    temperature = 0.3f,
                    topP = 0.95f,
                    customBody = listOf(
                        CustomBody(
                            key = "translation_options",
                            value = buildJsonObject {
                                put("source_lang", JsonPrimitive("auto"))
                                put(
                                    "target_lang",
                                    JsonPrimitive(targetLanguage.getDisplayLanguage(Locale.ENGLISH)),
                                )
                            },
                        )
                    ),
                    sensitiveContent = sensitiveContent,
                ),
            )
            checkFinish(result.finishReason)
            val translatedText = result.message.toText()

            if (translatedText.isNotBlank()) {
                onStreamUpdate?.invoke(translatedText)
                emit(translatedText)
            }
        }
    }.flowOn(Dispatchers.IO)

    fun translateScreenshotImage(
        settings: Settings,
        imageDataUri: String,
        targetLanguage: Locale,
    ): Flow<ScreenshotVisionStreamEvent> = flow {
        val (model, provider) = resolveScreenshotVisionModel(settings)
        val providerHandler = usageRecorder.wrapOrSelf(
            providerManager.getProviderByType(provider),
            UsageTag(UsageSource.TRANSLATION),
        )

        val prompt = ScreenshotVisionParser.buildPrompt(targetLanguage)
        var messages = listOf(
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(
                    UIMessagePart.Text(prompt),
                    UIMessagePart.Image(imageDataUri),
                ),
            )
        )
        val streamChunkHandler = StreamChunkHandler(model)
        var lastFinishReason: String? = null
        var lastEmittedProgress: ScreenshotVisionProgress? = null
        var dirty = false
        var hasSnapped = false
        var lastSnapshotNanos = 0L

        suspend fun emitPreview() {
            messages = streamChunkHandler.snapshot()
            dirty = false
            hasSnapped = true
            lastSnapshotNanos = System.nanoTime()
            val raw = messages.lastOrNull { it.role == MessageRole.ASSISTANT }?.toRawText().orEmpty()
            if (raw.isNotEmpty()) {
                val progress = ScreenshotVisionParser.parseStreaming(raw)
                if (progress != null && progress != lastEmittedProgress) {
                    lastEmittedProgress = progress
                    emit(ScreenshotVisionStreamEvent.Partial(progress))
                }
            }
        }

        providerHandler.streamText(
            providerSetting = provider,
            messages = messages,
            params = TextGenerationParams(
                model = model,
                cliEffort = if (settings.translateVisionModelId == null) settings.translateCliEffort else settings.translateVisionCliEffort,
                reasoningLevel = ReasoningLevel.fromBudgetTokens(settings.translateThinkingBudget),
                sensitiveContent = true,
            ),
        ).collect { chunk ->
            if (chunk is StreamChunk.Finish && chunk.finishReason != null) {
                lastFinishReason = chunk.finishReason
            }
            streamChunkHandler.ingest(messages, chunk)
            dirty = true
            val isVisibleDelta = chunk is StreamChunk.TextDelta && chunk.text.isNotEmpty()
            val now = System.nanoTime()
            if (
                (!hasSnapped && isVisibleDelta) ||
                (hasSnapped && now - lastSnapshotNanos >= STREAM_PREVIEW_THROTTLE_NANOS)
            ) {
                emitPreview()
            }
        }
        if (dirty) {
            emitPreview()
        }

        val finalRaw = messages.lastOrNull { it.role == MessageRole.ASSISTANT }?.toRawText().orEmpty()
        val parsed = ScreenshotVisionParser.parseFinal(finalRaw, lastFinishReason)
        emit(ScreenshotVisionStreamEvent.Completed(parsed = parsed, modelId = model.id))
    }.flowOn(Dispatchers.IO)

    /**
     * Batch-translates uncached OCR blocks for Auto Screen Translate in a single request (or sequential
     * Qwen-MT calls), enforcing `sensitiveContent = true` and `UsageSource.TRANSLATION` without
     * polluting manual translation history.
     */
    internal suspend fun translateAutoWatchBatch(
        settings: Settings,
        items: List<Pair<Int, String>>,
        targetLanguage: Locale,
    ): BatchParseResult = kotlinx.coroutines.withContext(Dispatchers.IO) {
        if (items.isEmpty()) {
            return@withContext BatchParseResult(emptyMap(), abnormalStop = false, complete = true)
        }
        val model = settings.providers.findModelById(settings.translateModeId)
            ?: error("Translation model not found")
        val provider = model.findProvider(settings.providers)
            ?: error("Translation provider not found")
        val providerHandler = usageRecorder.wrapOrSelf(
            providerManager.getProviderByType(provider),
            UsageTag(UsageSource.TRANSLATION),
        )

        if (provider !is ProviderSetting.AntigravityCli && ModelRegistry.QWEN_MT.match(model.modelId)) {
            val out = LinkedHashMap<Int, String>(items.size)
            var anyFailed = false
            for ((id, text) in items) {
                val translated = runCatching {
                    val result = providerHandler.generateText(
                        providerSetting = provider,
                        messages = listOf(UIMessage.user(text)),
                        params = TextGenerationParams(
                            model = model,
                            cliEffort = settings.translateCliEffort,
                            cliBackground = true,
                            temperature = 0.3f,
                            topP = 0.95f,
                            customBody = listOf(
                                CustomBody(
                                    key = "translation_options",
                                    value = buildJsonObject {
                                        put("source_lang", JsonPrimitive("auto"))
                                        put(
                                            "target_lang",
                                            JsonPrimitive(targetLanguage.getDisplayLanguage(Locale.ENGLISH)),
                                        )
                                    },
                                ),
                            ),
                            sensitiveContent = true,
                        ),
                    )
                    result.message.toText().trim()
                }.getOrNull()
                if (!translated.isNullOrEmpty()) {
                    out[id] = translated
                } else {
                    anyFailed = true
                }
            }
            return@withContext BatchParseResult(
                translations = out,
                abnormalStop = false,
                complete = !anyFailed && out.size == items.size,
            )
        }

        val prompt = AutoTranslateBatchProtocol.buildPrompt(items, targetLanguage)
        if (provider is ProviderSetting.AntigravityCli && !CliLongText.fits(listOf(UIMessage.user(prompt)), prompt)) {
            if (items.size == 1) {
                val (id, text) = items.single()
                var result = ""
                translateText(settings, text, targetLanguage, sensitiveContent = true, requireComplete = true).collect { result = it }
                return@withContext BatchParseResult(mapOf(id to result), false, result.isNotBlank())
            }
            val first = translateAutoWatchBatch(settings, items.take(items.size / 2), targetLanguage)
            val second = translateAutoWatchBatch(settings, items.drop(items.size / 2), targetLanguage)
            return@withContext BatchParseResult(first.translations + second.translations,
                first.abnormalStop || second.abnormalStop, first.complete && second.complete)
        }
        val baseMessages = listOf(UIMessage.user(prompt))
        val streamChunkHandler = StreamChunkHandler(model)
        var hasIngested = false
        var lastFinishReason: String? = null

        providerHandler.streamText(
            providerSetting = provider,
            messages = baseMessages,
            params = TextGenerationParams(
                model = model,
                cliEffort = settings.translateCliEffort,
                cliBackground = true,
                reasoningLevel = ReasoningLevel.fromBudgetTokens(settings.translateThinkingBudget),
                sensitiveContent = true,
            ),
        ).collect { chunk ->
            if (chunk is StreamChunk.Finish && chunk.finishReason != null) {
                lastFinishReason = chunk.finishReason
            }
            streamChunkHandler.ingest(baseMessages, chunk)
            hasIngested = true
        }

        val messages = if (hasIngested) streamChunkHandler.snapshot() else baseMessages
        val finalRaw = messages.lastOrNull { it.role == MessageRole.ASSISTANT }?.toRawText().orEmpty()
        AutoTranslateBatchProtocol.parseResponse(
            raw = finalRaw,
            finishReason = lastFinishReason,
            expectedIds = items.mapTo(HashSet()) { it.first },
        )
    }

    /**
     * Single-call multimodal OCR + translation for Auto Screen Translate vision mode, enforcing
     * `sensitiveContent = true` and `UsageSource.TRANSLATION` without polluting manual history.
     */
    internal suspend fun translateAutoWatchVision(
        settings: Settings,
        imageDataUri: String,
        targetLanguage: Locale,
    ): AutoVisionParsed = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val (model, provider) = resolveScreenshotVisionModel(settings)
        val providerHandler = usageRecorder.wrapOrSelf(
            providerManager.getProviderByType(provider),
            UsageTag(UsageSource.TRANSLATION),
        )
        val prompt = AutoTranslateVisionParser.buildPrompt(targetLanguage)
        val baseMessages = listOf(
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(
                    UIMessagePart.Text(prompt),
                    UIMessagePart.Image(imageDataUri),
                ),
            ),
        )
        val streamChunkHandler = StreamChunkHandler(model)
        var hasIngested = false
        var lastFinishReason: String? = null

        providerHandler.streamText(
            providerSetting = provider,
            messages = baseMessages,
            params = TextGenerationParams(
                model = model,
                cliEffort = if (settings.translateVisionModelId == null) settings.translateCliEffort else settings.translateVisionCliEffort,
                cliBackground = true,
                reasoningLevel = ReasoningLevel.fromBudgetTokens(settings.translateThinkingBudget),
                sensitiveContent = true,
            ),
        ).collect { chunk ->
            if (chunk is StreamChunk.Finish && chunk.finishReason != null) {
                lastFinishReason = chunk.finishReason
            }
            streamChunkHandler.ingest(baseMessages, chunk)
            hasIngested = true
        }

        val messages = if (hasIngested) streamChunkHandler.snapshot() else baseMessages
        val finalRaw = messages.lastOrNull { it.role == MessageRole.ASSISTANT }?.toRawText().orEmpty()
        AutoTranslateVisionParser.parseFinal(finalRaw, lastFinishReason)
    }

    companion object {
        private const val STREAM_PREVIEW_THROTTLE_NANOS = 40_000_000L

        fun resolveScreenshotVisionModel(settings: Settings): Pair<Model, ProviderSetting> {
            val modelId = settings.translateVisionModelId ?: settings.translateModeId
            val owningProvider = settings.providers.firstOrNull { provider ->
                provider.models.any { it.id == modelId }
            } ?: throw VisionModelUnsupportedException()

            val model = owningProvider.models.first { it.id == modelId }
            val resolvedProvider = model.findProvider(settings.providers)
                ?: throw VisionModelUnsupportedException()
            if (!model.supportsScreenshotVision(resolvedProvider)) {
                throw VisionModelUnsupportedException()
            }
            return model to resolvedProvider
        }

        fun encodeBitmapToVisionDataUri(
            bitmap: Bitmap,
            maxSide: Int = 1600,
            jpegQuality: Int = 88,
        ): String {
            require(bitmap.width > 0 && bitmap.height > 0) { "Bitmap dimensions must be positive" }
            val longestSide = maxOf(bitmap.width, bitmap.height)
            val scaled = if (longestSide > maxSide) {
                val scale = maxSide.toFloat() / longestSide.toFloat()
                val targetWidth = (bitmap.width * scale).toInt().coerceAtLeast(1)
                val targetHeight = (bitmap.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(bitmap, targetWidth, targetHeight, true)
            } else {
                bitmap
            }
            val jpegBytes = try {
                val output = ByteArrayOutputStream()
                check(scaled.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(1, 100), output)) {
                    "Failed to compress screenshot bitmap"
                }
                output.toByteArray()
            } finally {
                if (scaled !== bitmap) {
                    scaled.recycle()
                }
            }
            val base64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
            return "data:image/jpeg;base64,$base64"
        }
    }
}

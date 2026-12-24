package me.rerere.rikkihub.data.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.data.ai.prompts.translationContextRule
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.repository.TranslationHistoryRepository
import java.util.Locale
import kotlin.uuid.Uuid

data class TranslationResult(
    val sourceText: String,
    val translatedText: String,
    val targetLanguage: Locale,
    val modelId: Uuid,
    val historySaveError: Throwable? = null,
)

sealed interface ScreenshotVisionOutcome {
    data object EmptyScreen : ScreenshotVisionOutcome
    data class Translated(
        val sourceText: String,
        val translatedText: String,
        val modelId: Uuid,
        val targetLanguage: Locale,
        val historySaveError: Throwable? = null,
        val incomplete: Boolean = false,
    ) : ScreenshotVisionOutcome
}

/**
 * Shared stateless translation executor for the translator page and floating translate panel.
 * Callers own their coroutine job and streaming UI state so concurrent sessions stay isolated.
 */
class TranslationRunner internal constructor(
    private val readSettings: suspend () -> Settings,
    private val streamTranslationWithPrivacy: (Settings, String, Locale, Boolean, LongTextTask?) -> Flow<String>,
    private val recordHistory: suspend (sourceText: String, translatedText: String, targetLanguage: String, modelId: Uuid) -> Unit,
    private val streamVisionTranslation: (Settings, String, Locale) -> Flow<ScreenshotVisionStreamEvent> = { _, _, _ ->
        error("Vision translation is not configured")
    },
) {
    internal constructor(
        readSettings: suspend () -> Settings,
        streamTranslation: (Settings, String, Locale) -> Flow<String>,
        recordHistory: suspend (sourceText: String, translatedText: String, targetLanguage: String, modelId: Uuid) -> Unit,
        streamVisionTranslation: (Settings, String, Locale) -> Flow<ScreenshotVisionStreamEvent> = { _, _, _ ->
            error("Vision translation is not configured")
        },
    ) : this(
        readSettings = readSettings,
        streamTranslationWithPrivacy = { settings, sourceText, targetLanguage, _, _ ->
            streamTranslation(settings, sourceText, targetLanguage)
        },
        recordHistory = recordHistory,
        streamVisionTranslation = streamVisionTranslation,
    )

    constructor(
        settingsStore: SettingsStore,
        translationHandler: TranslationHandler,
        historyRepository: TranslationHistoryRepository,
    ) : this(
        readSettings = { settingsStore.settingsFlow.first { !it.init } },
        streamTranslationWithPrivacy = { settings, sourceText, targetLanguage, sensitiveContent, task ->
            translationHandler.translateText(
                settings = settings,
                sourceText = sourceText,
                targetLanguage = targetLanguage,
                sensitiveContent = sensitiveContent,
                task = task,
                allowGlobalArchive = true,
            )
        },
        recordHistory = { sourceText, translatedText, targetLanguage, modelId ->
            historyRepository.add(
                sourceText = sourceText,
                translatedText = translatedText,
                targetLanguage = targetLanguage,
                modelId = modelId,
            )
        },
        streamVisionTranslation = { settings, imageDataUri, targetLanguage ->
            translationHandler.translateScreenshotImage(
                settings = settings,
                imageDataUri = imageDataUri,
                targetLanguage = targetLanguage,
            )
        },
    )

    /**
     * Runs one translation request using a snapshot of settings taken at start.
     *
     * [beforeCommit] runs on the caller's dispatcher once the stream finishes and the coroutine is still active.
     * Returning false aborts before writing history (for example when superseded on the caller's thread).
     */
    suspend fun translate(
        sourceText: String,
        targetLanguage: Locale? = null,
        onStreamUpdate: (String) -> Unit,
        beforeCommit: (finalText: String) -> Boolean = { true },
        sensitiveContent: Boolean = false,
        task: LongTextTask? = null,
        /** 选中的字所在的句子，只用来判断词义。 */
        sentence: String? = null,
    ): TranslationResult? {
        if (sourceText.isBlank()) return null

        val settings = readSettings().let {
            if (sentence == null) it else it.copy(translatePrompt = translationContextRule(sentence) + it.translatePrompt)
        }
        val resolvedLanguage = targetLanguage ?: Locale.forLanguageTag(settings.translateTargetLanguage)
        val modelId = settings.translateModeId
        var finalText = ""

        streamTranslationWithPrivacy(settings, sourceText, resolvedLanguage, sensitiveContent, task).collect { snapshot ->
            currentCoroutineContext().ensureActive()
            finalText = snapshot
            onStreamUpdate(snapshot)
        }
        currentCoroutineContext().ensureActive()
        if (!beforeCommit(finalText)) return null

        val historyError = if (finalText.isNotBlank()) {
            try {
                withContext(NonCancellable) {
                    recordHistory(sourceText, finalText, resolvedLanguage.toLanguageTag(), modelId)
                }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                e
            }
        } else null

        return TranslationResult(
            sourceText = sourceText,
            translatedText = finalText,
            targetLanguage = resolvedLanguage,
            modelId = modelId,
            historySaveError = historyError,
        )
    }

    /**
     * Runs one screenshot vision translation request using a snapshot of settings taken at start.
     *
     * [beforeCommit] runs on the caller's dispatcher once the stream finishes and the coroutine is still active.
     * Returning false aborts before writing history.
     */
    suspend fun translateScreenshotImage(
        imageDataUri: String,
        targetLanguage: Locale? = null,
        onStreamUpdate: (ScreenshotVisionProgress) -> Unit,
        beforeCommit: (ScreenshotVisionOutcome) -> Boolean = { true },
    ): ScreenshotVisionOutcome? {
        val settings = readSettings()
        val resolvedLanguage = targetLanguage ?: Locale.forLanguageTag(settings.translateTargetLanguage)
        var completed: ScreenshotVisionStreamEvent.Completed? = null

        streamVisionTranslation(settings, imageDataUri, resolvedLanguage).collect { event ->
            currentCoroutineContext().ensureActive()
            when (event) {
                is ScreenshotVisionStreamEvent.Partial -> onStreamUpdate(event.progress)
                is ScreenshotVisionStreamEvent.Completed -> completed = event
            }
        }
        currentCoroutineContext().ensureActive()

        val finalEvent = completed ?: throw ScreenshotVisionProtocolException()
        val outcome: ScreenshotVisionOutcome = when (val parsed = finalEvent.parsed) {
            ScreenshotVisionParsed.EmptyScreen -> ScreenshotVisionOutcome.EmptyScreen
            is ScreenshotVisionParsed.Truncated -> {
                if (parsed.partialTranslation.isBlank()) throw ScreenshotVisionTruncatedException()
                ScreenshotVisionOutcome.Translated(
                    sourceText = parsed.partialSource,
                    translatedText = parsed.partialTranslation,
                    modelId = finalEvent.modelId,
                    targetLanguage = resolvedLanguage,
                    incomplete = true,
                )
            }
            is ScreenshotVisionParsed.ProtocolError -> throw ScreenshotVisionProtocolException()
            is ScreenshotVisionParsed.Complete -> ScreenshotVisionOutcome.Translated(
                sourceText = parsed.sourceText,
                translatedText = parsed.translatedText,
                modelId = finalEvent.modelId,
                targetLanguage = resolvedLanguage,
            )
        }

        if (!beforeCommit(outcome)) return null

        if (outcome is ScreenshotVisionOutcome.Translated && !outcome.incomplete &&
            outcome.sourceText.isNotBlank() &&
            outcome.translatedText.isNotBlank()
        ) {
            val historyError = try {
                withContext(NonCancellable) {
                    recordHistory(
                        outcome.sourceText,
                        outcome.translatedText,
                        resolvedLanguage.toLanguageTag(),
                        outcome.modelId,
                    )
                }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                e
            }
            return outcome.copy(historySaveError = historyError)
        }

        return outcome
    }
}

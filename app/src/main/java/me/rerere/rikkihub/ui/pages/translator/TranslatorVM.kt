package me.rerere.rikkihub.ui.pages.translator

import me.rerere.rikkihub.ui.components.ai.LongTextRun
import me.rerere.rikkihub.ui.components.ai.translationOwner
import me.rerere.rikkihub.ui.components.ai.cliFor
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkihub.data.ai.LongTextInputDelivery
import me.rerere.rikkihub.data.ai.TranslationRunner
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.entity.TranslationHistoryEntity
import me.rerere.rikkihub.data.repository.TranslationHistoryRepository
import java.util.Locale

private const val TAG = "TranslatorVM"

class TranslatorVM(
    private val settingsStore: SettingsStore,
    private val translationRunner: TranslationRunner,
    private val historyRepository: TranslationHistoryRepository,
) : ViewModel() {
    val settings: StateFlow<Settings> = settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Lazily, Settings.dummy())

    // 翻译状态
    private val _translating = MutableStateFlow(false)
    val translating: StateFlow<Boolean> = _translating

    // 输入文本
    private val _inputText = MutableStateFlow("")
    val inputText: StateFlow<String> = _inputText

    // 翻译结果
    private val _emptyResult = MutableStateFlow(false)
    val emptyResult: StateFlow<Boolean> = _emptyResult
    private val _translatedText = MutableStateFlow("")
    val translatedText: StateFlow<String> = _translatedText
    private class ResultOrigin(
        val source: String,
        val language: Locale,
        val modelId: String,
        val effort: String?,
        val fromHistory: Boolean = false,
    )
    private var resultOrigin by mutableStateOf<ResultOrigin?>(null)

    internal fun isPreviousResult(input: String, current: Settings): Boolean {
        val origin = resultOrigin ?: return false
        return origin.source != input ||
            origin.language != Locale.forLanguageTag(current.translateTargetLanguage) ||
            origin.modelId != current.translateModeId.toString() ||
            (!origin.fromHistory && origin.effort != current.translateCliEffort)
    }

    internal fun wouldReplaceDraft(next: String, availableHistory: List<TranslationHistoryEntity>): Boolean {
        val source = _inputText.value
        return source.isNotBlank() && source != next && availableHistory.none { it.sourceText == source }
    }

    // 翻译目标语言，保存在设置里
    val targetLanguage: StateFlow<Locale> = settings
        .map { Locale.forLanguageTag(it.translateTargetLanguage) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, Locale.SIMPLIFIED_CHINESE)

    // 翻译历史，按时间倒序分页加载
    val history: Flow<PagingData<TranslationHistoryEntity>> = Pager(
        config = PagingConfig(pageSize = 20, enablePlaceholders = false),
        pagingSourceFactory = { historyRepository.pagingAll() },
    ).flow.cachedIn(viewModelScope)

    // 错误流
    val errorFlow = MutableSharedFlow<Throwable>()

    // 当前任务
    private var currentJob: Job? = null

    /** 在最新的设置上修改，不整份写回界面手里的快照 */
    fun updateSettings(transform: (Settings) -> Settings) {
        viewModelScope.launch {
            settingsStore.tryUpdate(transform)
        }
    }

    fun updateInputText(text: String) {
        _emptyResult.value = false
        lastInputDelivery = null
        _inputText.value = text
    }

    /** 把译文放进输入框接着翻（例如回译核对），清掉旧译文 */
    fun useResultAsInput() {
        cancelTranslation()
        longText = null
        lastInputDelivery = null
        resultOrigin = null
        _inputText.value = _translatedText.value
        _translatedText.value = ""
    }

    fun updateTargetLanguage(language: Locale) {
        updateSettings { it.copy(translateTargetLanguage = language.toLanguageTag()) }
    }

    fun restoreHistory(entry: TranslationHistoryEntity) {
        cancelTranslation()
        longText = null
        lastInputDelivery = null
        _emptyResult.value = false
        resultOrigin = ResultOrigin(
            entry.sourceText, Locale.forLanguageTag(entry.targetLanguage), entry.modelId, effort = null, fromHistory = true,
        )
        _inputText.value = entry.sourceText
        _translatedText.value = entry.translatedText
        updateSettings { it.copy(translateTargetLanguage = entry.targetLanguage) }
    }

    fun deleteHistory(entry: TranslationHistoryEntity) {
        viewModelScope.launch { historyRepository.deleteById(entry.id) }
    }

    fun clearHistory() {
        viewModelScope.launch { historyRepository.deleteAll() }
    }

    internal var longText by mutableStateOf<LongTextRun?>(null)
        private set
    internal var lastInputDelivery by mutableStateOf<LongTextInputDelivery?>(null)
        private set

    fun translate(resume: String? = null) {
        val inputText = _inputText.value
        if (inputText.isBlank()) return

        val current = settings.value
        val origin = ResultOrigin(
            inputText, Locale.forLanguageTag(current.translateTargetLanguage), current.translateModeId.toString(),
            current.translateCliEffort,
        )
        resultOrigin = origin
        val work = if (current.providers.cliFor(current.translateModeId) == null) null
            else LongTextRun(current.translationOwner("translator", inputText, current.translateTargetLanguage), resume)
        longText = work
        lastInputDelivery = null
        // 设置翻译中状态
        _emptyResult.value = false
        _translating.value = true
        _translatedText.value = ""

        // 先替换 currentJob 再取消旧任务，确保旧任务的回调/finally 不会污染新任务
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val activeJob = coroutineContext[Job]
            try {
                val result = translationRunner.translate(
                    sourceText = inputText,
                    task = work?.task,
                    onStreamUpdate = { translatedText ->
                        if (currentJob === activeJob) _translatedText.value = translatedText
                    },
                    beforeCommit = { finalText ->
                        if (currentJob === activeJob) {
                            _emptyResult.value = finalText.isBlank()
                            _translatedText.value = finalText
                            lastInputDelivery = work?.progress?.inputDelivery
                            longText = null
                            _translating.value = false
                            currentJob = null
                            true
                        } else {
                            false
                        }
                    },
                )
                if (result != null && resultOrigin === origin &&
                    (result.targetLanguage != origin.language || result.modelId.toString() != origin.modelId)
                ) {
                    resultOrigin = ResultOrigin(result.sourceText, result.targetLanguage, result.modelId.toString(), origin.effort)
                }
                result?.historySaveError?.let { errorFlow.emit(it) }
            } catch (e: CancellationException) {
                // 被新的翻译替换或用户取消，不是错误
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
                if (currentJob === activeJob) {
                    _translatedText.value = work?.progress?.completedText.orEmpty()
                    errorFlow.emit(e)
                }
            } finally {
                // 被新任务替换时不能把新任务的「翻译中」状态改掉
                if (currentJob === activeJob) {
                    currentJob = null
                    _translating.value = false
                }
            }
        }
        val previous = currentJob
        currentJob = job
        previous?.cancel()
        job.start()
    }

    fun cancelTranslation() {
        val previous = currentJob
        currentJob = null
        _translating.value = false
        previous?.cancel()
    }
}

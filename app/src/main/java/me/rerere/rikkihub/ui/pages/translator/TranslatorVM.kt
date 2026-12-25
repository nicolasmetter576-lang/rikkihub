package me.rerere.rikkihub.ui.pages.translator

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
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
import me.rerere.rikkihub.ui.components.ai.LongTextRun
import me.rerere.rikkihub.ui.components.ai.cliFor
import me.rerere.rikkihub.ui.components.ai.translationOwner
import java.util.Locale

private const val TAG = "TranslatorVM"
private const val DRAFT_DEBOUNCE_MS = 300L

internal enum class ReplaceUndoKind {
    REPLACED,
    CLEARED,
}

internal data class ReplaceUndoBanner(
    val kind: ReplaceUndoKind,
)

internal sealed interface PendingReplaceAction {
    val expectedInput: String
    val isClear: Boolean get() = this is Clear

    data class History(
        val entry: TranslationHistoryEntity,
        override val expectedInput: String,
    ) : PendingReplaceAction

    data class UseResult(
        val resultText: String,
        override val expectedInput: String,
    ) : PendingReplaceAction

    data class Paste(
        val text: String,
        override val expectedInput: String,
    ) : PendingReplaceAction

    data class Clear(
        override val expectedInput: String,
    ) : PendingReplaceAction
}

class TranslatorVM(
    private val settingsStore: SettingsStore,
    private val translationRunner: TranslationRunner,
    private val historyRepository: TranslationHistoryRepository,
    private val draftStore: TranslatorDraftStore? = null,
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

    private data class ReplaceUndoSnapshot(
        val kind: ReplaceUndoKind,
        val inputText: String,
        val translatedText: String,
        val emptyResult: Boolean,
        val resultOrigin: ResultOrigin?,
        val longText: LongTextRun?,
        val lastInputDelivery: LongTextInputDelivery?,
        val previousTargetLanguageTag: String?,
    )

    private val _undoBanner = MutableStateFlow<ReplaceUndoBanner?>(null)
    internal val undoBanner: StateFlow<ReplaceUndoBanner?> = _undoBanner
    private var undoSnapshot: ReplaceUndoSnapshot? = null

    private val _pendingReplacement = MutableStateFlow<PendingReplaceAction?>(null)
    internal val pendingReplacement: StateFlow<PendingReplaceAction?> = _pendingReplacement

    private var draftRevision = 0L
    private var persistSeq = 0L
    private var lastConfirmedSeq = 0L
    private var hasDirtyDraft = false
    private var lastPersistedText: String? = null
    private var lastConfirmedText: String? = null
    private var draftSaveJob: Job? = null

    private var pendingTargetLanguageTag: String? = null
    private var languageSyncJob: Job? = null
    private var targetLanguageEditedSinceUndo = false

    init {
        if (draftStore != null) {
            val loadRev = draftRevision
            viewModelScope.launch {
                val restored = draftStore.load()
                if (draftRevision == loadRev && _inputText.value.isEmpty() && !restored.isNullOrBlank()) {
                    _inputText.value = restored
                    lastPersistedText = restored
                    lastConfirmedText = restored
                    hasDirtyDraft = false
                }
            }
        }
    }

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

    private fun currentTargetLanguageTag(): String? =
        pendingTargetLanguageTag
            ?: settingsStore.settingsFlow.value.takeUnless { it.init }?.translateTargetLanguage

    private fun syncTargetLanguage(tag: String) {
        val previous = languageSyncJob
        pendingTargetLanguageTag = tag
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val activeJob = coroutineContext[Job]
            try {
                previous?.cancelAndJoin()
                settingsStore.tryUpdate { it.copy(translateTargetLanguage = tag) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed to sync translateTargetLanguage", e)
            } finally {
                if (languageSyncJob === activeJob) {
                    languageSyncJob = null
                    pendingTargetLanguageTag = null
                }
            }
        }
        languageSyncJob = job
        job.start()
    }

    private fun clearUndo() {
        undoSnapshot = null
        _undoBanner.value = null
        targetLanguageEditedSinceUndo = false
    }

    private fun captureUndoSnapshot(
        kind: ReplaceUndoKind,
        nextInput: String,
        previousTargetLanguageTag: String? = null,
    ) {
        val currentInput = _inputText.value
        if (currentInput.isBlank()) {
            clearUndo()
            return
        }
        if (currentInput == nextInput) {
            return
        }
        targetLanguageEditedSinceUndo = false
        undoSnapshot = ReplaceUndoSnapshot(
            kind = kind,
            inputText = currentInput,
            translatedText = _translatedText.value,
            emptyResult = _emptyResult.value,
            resultOrigin = resultOrigin,
            longText = if (_translating.value) null else longText?.takeIf { it.progress != null },
            lastInputDelivery = lastInputDelivery,
            previousTargetLanguageTag = previousTargetLanguageTag,
        )
        _undoBanner.value = ReplaceUndoBanner(kind)
    }

    private fun scheduleDraftPersist(text: String, immediate: Boolean = false) {
        if (draftStore == null) return
        draftSaveJob?.cancel()
        draftSaveJob = null
        hasDirtyDraft = true
        if (immediate) {
            persistDraftNow(text)
            return
        }
        draftSaveJob = viewModelScope.launch {
            delay(DRAFT_DEBOUNCE_MS)
            draftSaveJob = null
            persistDraftNow(_inputText.value)
        }
    }

    private fun persistDraftNow(text: String) {
        val store = draftStore ?: return
        if (!hasDirtyDraft) return
        val normalized = if (text.isBlank()) "" else text
        if (normalized == lastPersistedText) {
            hasDirtyDraft = false
            return
        }
        val seq = ++persistSeq
        lastPersistedText = normalized
        hasDirtyDraft = false
        store.saveAsync(normalized) { ok ->
            viewModelScope.launch(Dispatchers.Main.immediate) {
                if (ok) {
                    if (seq > lastConfirmedSeq) {
                        lastConfirmedSeq = seq
                        lastConfirmedText = normalized
                    }
                } else if (persistSeq == seq) {
                    lastPersistedText = lastConfirmedText
                    hasDirtyDraft = true
                }
            }
        }
    }

    internal fun flushDraft() {
        draftSaveJob?.cancel()
        draftSaveJob = null
        persistDraftNow(_inputText.value)
    }

    override fun onCleared() {
        flushDraft()
        super.onCleared()
    }

    /** 在最新的设置上修改，不整份写回界面手里的快照 */
    fun updateSettings(transform: (Settings) -> Settings) {
        viewModelScope.launch {
            try {
                settingsStore.tryUpdate(transform)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed to persist translator setting", e)
            }
        }
    }

    fun updateInputText(text: String) {
        if (text == _inputText.value) return
        draftRevision++
        clearUndo()
        if (_pendingReplacement.value?.expectedInput != text) {
            _pendingReplacement.value = null
        }
        _emptyResult.value = false
        lastInputDelivery = null
        _inputText.value = text
        scheduleDraftPersist(text, immediate = false)
    }

    internal fun requestRestoreHistory(
        entry: TranslationHistoryEntity,
        availableHistory: List<TranslationHistoryEntity>,
    ): Boolean {
        if (wouldReplaceDraft(entry.sourceText, availableHistory)) {
            _pendingReplacement.value = PendingReplaceAction.History(entry, _inputText.value)
            return false
        }
        _pendingReplacement.value = null
        restoreHistory(entry)
        return true
    }

    internal fun requestUseResultAsInput(
        expectedResult: String,
        availableHistory: List<TranslationHistoryEntity>,
    ) {
        if (_translating.value || longText != null || _translatedText.value != expectedResult) return
        if (wouldReplaceDraft(expectedResult, availableHistory)) {
            _pendingReplacement.value = PendingReplaceAction.UseResult(expectedResult, _inputText.value)
        } else {
            _pendingReplacement.value = null
            if (!_translating.value && longText == null && _translatedText.value == expectedResult) {
                useResultAsInput()
            }
        }
    }

    internal fun requestPaste(
        text: String,
        availableHistory: List<TranslationHistoryEntity>,
    ) {
        if (text.isEmpty()) return
        if (wouldReplaceDraft(text, availableHistory)) {
            _pendingReplacement.value = PendingReplaceAction.Paste(text, _inputText.value)
        } else {
            _pendingReplacement.value = null
            replaceInputByPaste(text)
        }
    }

    internal fun requestClearInput(availableHistory: List<TranslationHistoryEntity>) {
        if (wouldReplaceDraft("", availableHistory)) {
            _pendingReplacement.value = PendingReplaceAction.Clear(_inputText.value)
        } else {
            _pendingReplacement.value = null
            clearInput()
        }
    }

    internal fun confirmPendingReplacement(): PendingReplaceAction? {
        val action = _pendingReplacement.value ?: return null
        _pendingReplacement.value = null
        if (_inputText.value != action.expectedInput) return null
        when (action) {
            is PendingReplaceAction.History -> restoreHistory(action.entry)
            is PendingReplaceAction.UseResult -> {
                if (_translating.value || longText != null || _translatedText.value != action.resultText) {
                    return null
                }
                useResultAsInput()
            }
            is PendingReplaceAction.Paste -> replaceInputByPaste(action.text)
            is PendingReplaceAction.Clear -> clearInput()
        }
        return action
    }

    internal fun dismissPendingReplacement() {
        _pendingReplacement.value = null
    }

    /** 把译文放进输入框接着翻（例如回译核对），清掉旧译文 */
    fun useResultAsInput() {
        val next = _translatedText.value
        captureUndoSnapshot(ReplaceUndoKind.REPLACED, next)
        cancelTranslation()
        longText = null
        lastInputDelivery = null
        resultOrigin = null
        _emptyResult.value = false
        _inputText.value = next
        _translatedText.value = ""
        draftRevision++
        scheduleDraftPersist(next, immediate = true)
    }

    fun replaceInputByPaste(text: String) {
        if (text.isEmpty()) return
        captureUndoSnapshot(ReplaceUndoKind.REPLACED, text)
        val wasTranslating = _translating.value
        cancelTranslation()
        if (wasTranslating || longText != null) {
            longText = null
        }
        _emptyResult.value = false
        lastInputDelivery = null
        _inputText.value = text
        draftRevision++
        scheduleDraftPersist(text, immediate = true)
    }

    fun clearInput() {
        captureUndoSnapshot(ReplaceUndoKind.CLEARED, "")
        cancelTranslation()
        longText = null
        _emptyResult.value = false
        lastInputDelivery = null
        _inputText.value = ""
        draftRevision++
        scheduleDraftPersist("", immediate = true)
    }

    fun updateTargetLanguage(language: Locale) {
        targetLanguageEditedSinceUndo = true
        syncTargetLanguage(language.toLanguageTag())
    }

    fun restoreHistory(entry: TranslationHistoryEntity) {
        val currentTag = currentTargetLanguageTag()
        val previousLanguageTag = currentTag?.takeIf { it != entry.targetLanguage }
        captureUndoSnapshot(ReplaceUndoKind.REPLACED, entry.sourceText, previousLanguageTag)
        cancelTranslation()
        longText = null
        lastInputDelivery = null
        _emptyResult.value = false
        resultOrigin = ResultOrigin(
            entry.sourceText, Locale.forLanguageTag(entry.targetLanguage), entry.modelId, effort = null, fromHistory = true,
        )
        _inputText.value = entry.sourceText
        _translatedText.value = entry.translatedText
        draftRevision++
        scheduleDraftPersist(entry.sourceText, immediate = true)
        if (currentTag != entry.targetLanguage) {
            syncTargetLanguage(entry.targetLanguage)
        }
    }

    fun undoReplacement() {
        val snapshot = undoSnapshot ?: return
        val previousLanguageTag = snapshot.previousTargetLanguageTag.takeUnless { targetLanguageEditedSinceUndo }
        clearUndo()
        _pendingReplacement.value = null
        cancelTranslation()
        _inputText.value = snapshot.inputText
        _translatedText.value = snapshot.translatedText
        _emptyResult.value = snapshot.emptyResult
        resultOrigin = snapshot.resultOrigin
        longText = snapshot.longText
        lastInputDelivery = snapshot.lastInputDelivery
        draftRevision++
        scheduleDraftPersist(snapshot.inputText, immediate = true)
        if (previousLanguageTag != null) {
            syncTargetLanguage(previousLanguageTag)
        }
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
        clearUndo()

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

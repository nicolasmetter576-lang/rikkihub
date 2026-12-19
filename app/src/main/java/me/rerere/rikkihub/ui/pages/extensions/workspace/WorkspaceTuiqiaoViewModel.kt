package me.rerere.rikkihub.ui.pages.extensions.workspace

import me.rerere.rikkihub.ui.components.ai.LongTextRun
import me.rerere.rikkihub.ui.components.ai.cliFor
import kotlin.uuid.Uuid
import me.rerere.rikkihub.data.ai.tuiqiao.TuiqiaoHandler
import me.rerere.rikkihub.data.cli.AntigravityCliRuntime
import me.rerere.ai.provider.Model
import me.rerere.rikkihub.data.ai.longTextKey
import me.rerere.rikkihub.data.datastore.chatEffort
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import me.rerere.rikkihub.data.ai.tuiqiao.Tuiqiao
import me.rerere.rikkihub.data.ai.tuiqiao.TuiqiaoCandidate
import me.rerere.rikkihub.data.ai.tuiqiao.TuiqiaoConfig
import me.rerere.rikkihub.data.ai.tuiqiao.TuiqiaoException
import me.rerere.rikkihub.data.ai.tuiqiao.TuiqiaoFormat
import me.rerere.rikkihub.data.ai.tuiqiao.TuiqiaoMode
import me.rerere.rikkihub.data.ai.tuiqiao.TuiqiaoPreparer
import me.rerere.rikkihub.data.ai.tuiqiao.TuiqiaoRequest
import me.rerere.rikkihub.data.datastore.SettingsStore

/** One candidate slot of the session: a role (one card, labelled with its name) or the regular prompt. */
internal data class WorkspaceTuiqiaoSlotInfo(val key: String, val roleName: String?, val count: Int)

/** The selection being refined: source offsets of the text the sheet will replace. */
internal data class WorkspaceTuiqiaoSession(
    val fileName: String,
    val start: Int,
    val end: Int,
    val original: String,
    val mode: TuiqiaoMode,
    val format: TuiqiaoFormat,
    val slots: List<WorkspaceTuiqiaoSlotInfo>,
)

internal sealed interface WorkspaceTuiqiaoStatus {
    data object Loading : WorkspaceTuiqiaoStatus
    data object Done : WorkspaceTuiqiaoStatus
    data class Failed(val reason: TuiqiaoException.Reason?, val message: String?) : WorkspaceTuiqiaoStatus
}

internal data class WorkspaceTuiqiaoItem(val slot: String, val candidate: TuiqiaoCandidate)

/**
 * 推敲 sheet of one file: which cached entry it shows and whether the sheet is up. Results live in
 * [WorkspaceTuiqiaoCache]: hiding the sheet keeps them (still-running requests finish), and selecting
 * the same text again shows them without a new request until 换一批.
 */
internal class WorkspaceTuiqiaoViewModel(
    private val cache: WorkspaceTuiqiaoCache,
    private val settingsStore: SettingsStore,
    private val fileKey: String,
    private val handler: TuiqiaoHandler,
    private val runtime: AntigravityCliRuntime,
) : ViewModel() {
    var entry: WorkspaceTuiqiaoEntry? by mutableStateOf(null)
        private set
    var visible by mutableStateOf(false)
        private set

    /** The shown session; null while the sheet is hidden. */
    val session: WorkspaceTuiqiaoSession? get() = entry?.takeIf { visible }?.session
    val status: WorkspaceTuiqiaoStatus get() = entry?.status ?: WorkspaceTuiqiaoStatus.Done
    val slotStatus: Map<String, WorkspaceTuiqiaoStatus> get() = entry?.slotStatus ?: emptyMap()
    val items: List<WorkspaceTuiqiaoItem> get() = entry?.items ?: emptyList()

    /**
     * Shows 推敲 for `source[start, end)`: the kept result when this text was refined before (and no
     * explicit [mode] is asked for), else a new request. Returns the rejection when the selection is unusable.
     */
    fun open(
        fileName: String, source: String, start: Int, end: Int, mode: TuiqiaoMode? = null,
        fresh: Boolean = false, modelId: Uuid? = null, effort: String? = null,
    ): TuiqiaoException.Reason? {
        if (!fresh && mode == null) {
            cache.lookup(fileKey, source, start, end)?.let { kept ->
                show(kept)
                return null
            }
        }
        val request = TuiqiaoRequest(fileName, source, start, end, mode)
        val settings = settingsStore.settingsFlow.value
        val next = try {
            TuiqiaoPreparer.prepare(settings, request, modelId = modelId, cliEffort = effort)
        } catch (e: TuiqiaoException) {
            return e.reason
        }
        val routes = next.slots.map { slot ->
            val id = TuiqiaoHandler.resolveModel(settings, slot.role, modelId)?.id
            listOf(id, slot.role?.cliEffort, settings.providers.cliFor(id)?.sourceRevision)
        }
        val owner = longTextKey("tuiqiao", fileKey, source, next.start, next.end, next.mode, routes, effort,
            settings.tuiqiao.defaultCliEffort, settings.chatEffort(), next.slots.map { it.prompt })
        val generator = handler
        show(cache.start(fileKey, fileName, next, LongTextRun(owner), runtime.takeUnless { fresh }) { target, task ->
            generator.events(settings, target, task)
        })
        return null
    }

    private fun show(next: WorkspaceTuiqiaoEntry) {
        entry = next
        visible = true
    }

    /** Re-runs one failed (or finished) slot of the shown entry. */
    fun retrySlot(key: String) {
        entry?.let { cache.retrySlot(it, key) }
    }

    fun retryWithCli(key: String, model: Model) {
        entry?.let { cache.retrySlot(it, key, model) }
    }

    fun resume() { entry?.let(cache::resume) }
    fun expandSheet() { visible = true }

    fun select(source: String, model: Model, effort: String?): TuiqiaoException.Reason? {
        val current = session ?: return null
        return open(current.fileName, source, current.start, current.end, current.mode, true, model.id, effort)
    }

    /** 换一批 / another level: always a new request for the shown range. */
    fun regenerate(source: String, mode: TuiqiaoMode? = null) {
        val current = session ?: return
        open(current.fileName, source, current.start, current.end, mode ?: current.mode, fresh = true,
            modelId = entry?.prepared?.modelId, effort = entry?.prepared?.cliEffort)
    }

    fun expandToSentence(source: String) = expand(source) { s, e, format -> Tuiqiao.expandToSentence(source, s, e, format) }

    fun expandToParagraph(source: String) = expand(source) { s, e, format -> Tuiqiao.expandToParagraph(source, s, e, format) }

    /** Grows the range and refines it anew (replacing a kept result for that larger text, as on the Web). */
    private fun expand(source: String, grow: (Int, Int, TuiqiaoFormat) -> IntRange) {
        val current = session ?: return
        if (current.end > source.length || source.substring(current.start, current.end) != current.original) return
        val range = grow(current.start, current.end, current.format)
        open(current.fileName, source, range.first, range.last + 1, fresh = true, modelId = entry?.prepared?.modelId, effort = entry?.prepared?.cliEffort)
    }

    fun updateConfig(transform: (TuiqiaoConfig) -> TuiqiaoConfig) {
        viewModelScope.launch { settingsStore.update { it.copy(tuiqiao = transform(it.tuiqiao)) } }
    }

    /** The shown text was replaced: its result no longer applies anywhere. */
    fun consumed() {
        entry?.work?.let { work -> viewModelScope.launch { runtime.discardLongText(work.task.taskId, work.owner) } }
        entry?.let(cache::remove)
        entry = null
        visible = false
    }

    /** Hides the sheet; the result stays in the cache. */
    fun close() {
        visible = false
    }
}

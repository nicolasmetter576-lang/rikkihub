package me.rerere.rikkihub.ui.pages.extensions.workspace.book

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.book.history.BookBranchActions
import me.rerere.rikkihub.data.book.history.BookHistory
import me.rerere.rikkihub.data.book.history.BranchBlockKind
import me.rerere.rikkihub.data.book.history.BranchMergeBlockDto
import me.rerere.rikkihub.data.book.history.BranchMergeChoice
import me.rerere.rikkihub.data.book.history.BranchMergeDto
import me.rerere.rikkihub.data.book.history.BranchMergeRequest
import me.rerere.rikkihub.data.book.history.BranchReplacePreviewDto
import me.rerere.rikkihub.data.book.history.BranchWriteOutcome
import me.rerere.rikkihub.data.book.history.BranchWriteResult
import me.rerere.rikkihub.data.book.history.PendingReplaceDto

internal data class BranchPendingPreview(val step: PendingReplaceDto, val revision: String)

internal data class BookBranchMergeState(
    val loading: Boolean = true,
    val busy: Boolean = false,
    val merge: BranchMergeDto? = null,
    val choices: Map<Int, BranchMergeChoice> = emptyMap(),
    val error: Int? = null,
    val replacePreview: BranchReplacePreviewDto? = null,
    val pendingPreview: BranchPendingPreview? = null,
) {
    fun choice(block: BranchMergeBlockDto): BranchMergeChoice? = choices[block.index] ?: block.defaultChoice

    val unresolved: List<BranchMergeBlockDto>
        get() = merge?.blocks.orEmpty().filter { it.kind == BranchBlockKind.CONFLICT && choice(it) == null }

    val dirty: Boolean get() = merge?.blocks.orEmpty().any { choice(it) != it.defaultChoice }

    val removesLockedPassage: Boolean
        get() = merge?.blocks.orEmpty().any { it.locked && choice(it) == BranchMergeChoice.NEITHER }

    val canMerge: Boolean
        get() = !busy && merge?.let {
            !it.chapterLocked && !it.wholeOnly && !it.baseMissing && !it.noChange && !it.alreadySame && !it.layoutOnly &&
                it.blocks.isNotEmpty() && unresolved.isEmpty()
        } == true
}

internal sealed interface BranchMergeNotice {
    data class Done(val result: BranchWriteResult, val message: Int) : BranchMergeNotice
    data class Failed(val message: Int) : BranchMergeNotice
}

internal class BookBranchMergeVM(
    private val workspaceId: String,
    private val branchId: String,
    private val actions: BookBranchActions,
    private val history: BookHistory,
) : ViewModel() {
    private val _state = MutableStateFlow(BookBranchMergeState())
    val state = _state.asStateFlow()
    private val _notices = Channel<BranchMergeNotice>(Channel.BUFFERED)
    val notices = _notices.receiveAsFlow()

    fun reload() = work { updateMerge(actions.loadMerge(workspaceId, branchId)) }

    fun retryBranches() = work {
        history.reloadBranches(workspaceId)
        updateMerge(actions.loadMerge(workspaceId, branchId))
    }

    fun select(block: BranchMergeBlockDto, choice: BranchMergeChoice) {
        _state.update { state ->
            val indices = if (block.moveGroupId == null) listOf(block.index)
            else state.merge!!.blocks.filter { it.moveGroupId == block.moveGroupId }.map { it.index }
            state.copy(choices = state.choices + indices.associateWith { choice })
        }
    }

    fun previewPendingReplace() = work {
        val merge = actions.loadMerge(workspaceId, branchId)
        updateMerge(merge)
        val step = merge.pendingReplaces.firstOrNull { !it.pairsMissing }
        if (step != null) _state.update { it.copy(pendingPreview = BranchPendingPreview(step, merge.branchRevision)) }
    }

    fun closePendingPreview() = _state.update { it.copy(pendingPreview = null) }

    fun applyPendingReplace(preview: BranchPendingPreview, starts: Set<Int>) = work {
        closePendingPreview()
        updateMerge(actions.applyPendingReplace(workspaceId, branchId, preview.step.id, starts, preview.revision))
    }

    fun applyAllPendingReplaces(merge: BranchMergeDto) = work {
        updateMerge(actions.applyAllPendingReplaces(workspaceId, branchId, merge.branchRevision))
    }

    fun dismissReplaces(merge: BranchMergeDto) = work {
        val ids = merge.pendingReplaces.mapTo(HashSet()) { it.id }
        updateMerge(actions.dismissReplaces(workspaceId, branchId, ids))
    }

    fun previewReplace() = work {
        val preview = actions.previewReplace(workspaceId, branchId)
        if (preview.chapterLocked) {
            _notices.send(BranchMergeNotice.Failed(R.string.book_branch_chapter_locked))
            updateMerge(actions.loadMerge(workspaceId, branchId))
        } else {
            _state.update { it.copy(replacePreview = preview) }
        }
    }

    fun closeReplacePreview() = _state.update { it.copy(replacePreview = null) }

    fun replaceMain(preview: BranchReplacePreviewDto) = work {
        closeReplacePreview()
        val result = actions.replaceMain(workspaceId, branchId, preview.chapterRevision, preview.branchRevision)
        finishWrite(result, R.string.book_branch_replaced)
    }

    fun applyMerge() {
        val state = _state.value
        if (!state.canMerge) return
        val merge = checkNotNull(state.merge)
        val request = BranchMergeRequest(merge.chapterRevision, merge.branchRevision, merge.baseSha, state.choices)
        work {
            val result = actions.applyMerge(workspaceId, branchId, request)
            finishWrite(result, if (result.applied == 0) R.string.book_branch_merge_unchanged else R.string.book_branch_merged)
        }
    }

    private suspend fun finishWrite(result: BranchWriteResult, message: Int) {
        when (result.outcome) {
            BranchWriteOutcome.OK -> _notices.send(BranchMergeNotice.Done(result, message))
            BranchWriteOutcome.CONFLICT -> refreshAfterConflict()
            BranchWriteOutcome.LOCKED -> {
                _notices.send(BranchMergeNotice.Failed(R.string.book_branch_chapter_locked))
                updateMerge(actions.loadMerge(workspaceId, branchId))
            }
            BranchWriteOutcome.FAILED -> _notices.send(BranchMergeNotice.Failed(R.string.book_branch_failed))
            BranchWriteOutcome.MISSING -> showError(R.string.book_branch_missing)
        }
    }

    private suspend fun refreshAfterConflict() {
        _notices.send(BranchMergeNotice.Failed(R.string.book_branch_conflict))
        _state.update { it.copy(choices = emptyMap(), replacePreview = null, pendingPreview = null) }
        try {
            updateMerge(actions.loadMerge(workspaceId, branchId))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            showError(branchFailureResource(error))
        }
    }

    private fun updateMerge(merge: BranchMergeDto) {
        _state.update { state ->
            val previous = state.merge
            val sameBlocks = previous != null && previous.chapterRevision == merge.chapterRevision &&
                previous.branchRevision == merge.branchRevision && previous.baseSha == merge.baseSha && previous.blocks == merge.blocks
            state.copy(merge = merge, choices = if (sameBlocks) state.choices else emptyMap(), error = null)
        }
    }

    private fun showError(message: Int) = _state.update {
        it.copy(merge = null, choices = emptyMap(), error = message, replacePreview = null, pendingPreview = null)
    }

    private fun work(block: suspend () -> Unit) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                when (val message = branchFailureResource(error)) {
                    R.string.book_branch_conflict -> refreshAfterConflict()
                    R.string.book_branch_broken, R.string.book_branch_missing -> showError(message)
                    else -> if (_state.value.merge == null) showError(message) else _notices.send(BranchMergeNotice.Failed(message))
                }
            } finally {
                _state.update { it.copy(loading = false, busy = false) }
            }
        }
    }
}

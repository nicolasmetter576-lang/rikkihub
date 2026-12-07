package me.rerere.rikkihub.data.book.history

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.book.Book
import me.rerere.rikkihub.data.book.BookReplace
import me.rerere.rikkihub.data.book.BookReplacer
import me.rerere.rikkihub.data.book.BookStore
import me.rerere.rikkihub.data.book.BookUndoEntry
import me.rerere.rikkihub.data.book.ReplaceHit
import me.rerere.rikkihub.data.book.bookWordCount
import me.rerere.workspace.WorkspaceFileAlreadyExistsException
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import me.rerere.workspace.WorkspaceFileOperationException
import me.rerere.workspace.WorkspaceFileRevisionConflictException
import me.rerere.workspace.WorkspaceLockedException
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class BranchSummaryDto(
    val id: String,
    val chapterKey: String,
    val path: String,
    val name: String,
    val chapterPath: String,
    val chapterTitle: String,
    val baseMissing: Boolean,
    val baseAt: Long,
    val forkedFromHistoryAt: Long?,
    val createdAt: Long,
    val words: Int,
    val modifiedAt: Long,
    val orphaned: Boolean,
)

@Serializable
data class BranchListDto(
    val branches: List<BranchSummaryDto>,
    val orphaned: List<BranchSummaryDto>,
    val broken: Boolean,
)

@Serializable
data class BranchReplacePreviewDto(
    val branchId: String,
    val chapterPath: String,
    val chapterRevision: String,
    val branchRevision: String,
    val chapterLocked: Boolean,
    val passageLockCount: Int,
    val baseMissing: Boolean,
    val chapterChangesSinceFork: Int?,
)

@Serializable
enum class BranchWriteOutcome {
    @SerialName("ok") OK,
    @SerialName("conflict") CONFLICT,
    @SerialName("locked") LOCKED,
    @SerialName("failed") FAILED,
    @SerialName("missing") MISSING,
}

@Serializable
data class BranchWriteResult(
    val outcome: BranchWriteOutcome,
    val beforeSha: String? = null,
    val writtenRevision: String? = null,
    val applied: Int = 0,
)

@Serializable
data class PendingReplaceDto(
    val id: String,
    val time: Long,
    val summary: String,
    val partial: Boolean,
    val pairsMissing: Boolean,
    /** 当前最早可套用的一步的命中，其余步骤在前一步处理完后再预览。 */
    val hits: List<ReplaceHit>,
)

@Serializable
enum class BranchBlockKind {
    @SerialName("only_theirs") ONLY_THEIRS,
    @SerialName("conflict") CONFLICT,
}

@Serializable
enum class BranchMergeChoice {
    @SerialName("ours") OURS,
    @SerialName("theirs") THEIRS,
    @SerialName("both_ours_first") BOTH_OURS_FIRST,
    @SerialName("both_theirs_first") BOTH_THEIRS_FIRST,
    @SerialName("neither") NEITHER,
    @SerialName("move_merged") MOVE_MERGED,
}

@Serializable
data class BranchMergeBlockDto(
    val index: Int,
    val kind: BranchBlockKind,
    val base: List<String>,
    val ours: List<String>,
    val theirs: List<String>,
    val spans: List<List<ChapterDiff.Span>>? = null,
    val oursSpans: List<List<ChapterDiff.Span>>? = null,
    val theirsSpans: List<List<ChapterDiff.Span>>? = null,
    val locked: Boolean,
    val nearOursEdit: Boolean,
    val nearOursPreview: String?,
    val moveGroupId: Int?,
    val sameTextLink: Boolean,
    val allowNeither: Boolean,
    val allowMoveMerged: Boolean,
    val defaultChoice: BranchMergeChoice?,
)

@Serializable
data class BranchMergeDto(
    val branchId: String,
    val branchName: String,
    val branchPath: String,
    val chapterPath: String,
    val chapterTitle: String,
    val chapterRevision: String,
    val branchRevision: String,
    val baseSha: String?,
    val chapterLocked: Boolean,
    val baseMissing: Boolean,
    val noChange: Boolean,
    val alreadySame: Boolean,
    val layoutOnly: Boolean,
    val layoutDiff: Boolean,
    val wholeOnly: Boolean,
    val blocks: List<BranchMergeBlockDto>,
    val pendingReplaces: List<PendingReplaceDto>,
    val canApplyAllReplaces: Boolean,
    val replaceHistoryTruncated: Boolean,
)

@Serializable
data class BranchMergeRequest(
    val chapterRevision: String,
    val branchRevision: String,
    val baseSha: String? = null,
    val choices: Map<Int, BranchMergeChoice>,
)

class BookBranchActions(
    private val store: BookStore,
    private val history: BookHistory,
    private val replacer: BookReplacer,
    private val runtimeGate: WorkspaceRuntimeGate? = null,
) {
    private val structureLocks = ConcurrentHashMap<String, Mutex>()

    suspend fun list(workspaceId: String, chapterPath: String? = null): BranchListDto {
        val key = if (chapterPath == null) null else history.keyOf(workspaceId, chapterPath)
        val records = if (chapterPath != null && key == null) emptyList() else history.activeBranches(workspaceId, key)
        val broken = withContext(Dispatchers.IO) { history.branchesBroken(workspaceId) }
        if (records.isEmpty()) return BranchListDto(emptyList(), emptyList(), broken)
        val (orphaned, active) = summaries(workspaceId, records).partition { it.orphaned }
        return BranchListDto(active, orphaned, broken)
    }

    suspend fun createFromCurrent(workspaceId: String, chapterPath: String, name: String): BranchSummaryDto =
        structureLocks.getOrPut(workspaceId) { Mutex() }.withLock {
            val snapshot = store.read(workspaceId, chapterPath)
            val baseUndoIds = replacer.history(workspaceId).map { it.id }.toSet()
            val branch = withContext(NonCancellable) {
                val reserved = store.withRevision(workspaceId, chapterPath, snapshot.revision) { bytes ->
                    history.pinAndReserveBranch(workspaceId, chapterPath, bytes, name, baseUndoIds)
                }
                createReserved(workspaceId, reserved, snapshot.content)
            }
            summaries(workspaceId, listOf(branch)).single()
        }

    suspend fun createFromVersion(workspaceId: String, chapterPath: String, versionSha: String, name: String): BranchSummaryDto =
        structureLocks.getOrPut(workspaceId) { Mutex() }.withLock {
            val branch = withContext(NonCancellable) {
                val (reserved, bytes) = history.reserveBranchFromVersion(workspaceId, chapterPath, versionSha, name)
                createReserved(workspaceId, reserved, BookLocks.normalize(bytes.decodeToString()))
            }
            summaries(workspaceId, listOf(branch)).single()
        }

    private suspend fun createReserved(workspaceId: String, branch: BranchRecord, text: String): BranchRecord {
        val bytes = text.toByteArray()
        val expectedSha = BookHistoryStore.sha256(bytes)
        return try {
            withContext(BookHistory.branchCreatingElement()) { store.createFile(workspaceId, branch.path, text) }
            history.commitBranch(workspaceId, branch.id, bytes)
        } catch (error: Exception) {
            if (error is WorkspaceFileAlreadyExistsException) {
                runCatching { history.abortBranch(workspaceId, branch.id, deleteFile = false) }
                    .onFailure { error.addSuppressed(it) }
            } else {
                try {
                    store.withRoot(workspaceId) { root ->
                        val file = File(root, branch.path)
                        val filePath = file.toPath()
                        if (Files.isRegularFile(filePath, LinkOption.NOFOLLOW_LINKS) &&
                            BookHistoryStore.sha256(file.readBytes()) == expectedSha
                        ) {
                            if (!file.delete() && file.exists()) {
                                throw IOException("Could not remove unfinished branch file: ${branch.path}")
                            }
                            val parent = file.parentFile
                            if (parent != null && parent.isDirectory && parent.list().isNullOrEmpty()) {
                                parent.delete()
                            }
                        }
                    }
                } catch (cleanup: Exception) {
                    error.addSuppressed(cleanup)
                } finally {
                    runCatching { history.abortBranch(workspaceId, branch.id, deleteFile = false) }
                        .onFailure { error.addSuppressed(it) }
                }
            }
            throw error
        }
    }

    suspend fun rename(workspaceId: String, branchId: String, newName: String): BranchSummaryDto =
        structureLocks.getOrPut(workspaceId) { Mutex() }.withLock {
            val (branch, target) = history.validateBranchRename(workspaceId, branchId, newName)
            if (target != branch.path) store.moveFile(workspaceId, branch.path, target)
            summaries(workspaceId, listOf(activeBranch(workspaceId, branchId))).single()
        }

    suspend fun delete(workspaceId: String, branchId: String) =
        structureLocks.getOrPut(workspaceId) { Mutex() }.withLock {
            store.deleteFile(workspaceId, activeBranch(workspaceId, branchId).path)
        }

    suspend fun promoteOrphan(workspaceId: String, branchId: String, targetName: String? = null): String =
        structureLocks.getOrPut(workspaceId) { Mutex() }.withLock {
            val branch = activeBranch(workspaceId, branchId)
            val chapterPath = history.pathOf(workspaceId, branch.chapterKey)
            require(chapterPath == null || !store.withRoot(workspaceId) { File(it, chapterPath).isFile }) {
                "The original chapter still exists"
            }
            val text = store.read(workspaceId, branch.path).content
            val extension = branch.path.substringAfterLast('.')
            val name = targetName?.let {
                normalizeBranchName(it, extension) ?: throw BranchRefusedException(BranchRefusedException.Reason.INVALID_NAME)
            } ?: branch.name
            var path = "$name.$extension"
            var index = 1
            while (true) {
                try {
                    store.createFile(workspaceId, path, text)
                    break
                } catch (_: WorkspaceFileAlreadyExistsException) {
                    path = "$name (${index++}).$extension"
                }
            }
            path
        }

    suspend fun previewReplace(workspaceId: String, branchId: String): BranchReplacePreviewDto {
        val branch = activeBranch(workspaceId, branchId)
        val path = chapterPath(workspaceId, branch)
        val chapter = store.read(workspaceId, path)
        val draft = store.read(workspaceId, branch.path)
        val locks = history.locksOf(workspaceId, path)
        val base = branch.baseSha?.let { history.read(workspaceId, it) }
        val changes = base?.let { withContext(Dispatchers.Default) { BookBranchMerge.changesBetween(it, chapter.content) } }
        return BranchReplacePreviewDto(
            branchId, path, chapter.revision, draft.revision, locks?.chapter != null,
            locks?.passages.orEmpty().count { it.dormantSince == null }, base == null, changes,
        )
    }

    suspend fun replaceMain(
        workspaceId: String,
        branchId: String,
        expectedChapterRev: String,
        expectedBranchRev: String,
    ): BranchWriteResult = mainWrite {
        val branch = activeBranch(workspaceId, branchId)
        val path = chapterPath(workspaceId, branch)
        if (history.locksOf(workspaceId, path)?.chapter != null) return@mainWrite BranchWriteResult(BranchWriteOutcome.LOCKED)
        val before = store.withRevision(workspaceId, path, expectedChapterRev) { it }
        val draft = store.read(workspaceId, branch.path)
        if (draft.revision != expectedBranchRev) return@mainWrite BranchWriteResult(BranchWriteOutcome.CONFLICT)
        keepAndWrite(workspaceId, path, before, expectedChapterRev, draft.content, 1)
    }

    suspend fun loadMerge(workspaceId: String, branchId: String): BranchMergeDto {
        val branch = activeBranch(workspaceId, branchId)
        val path = chapterPath(workspaceId, branch)
        val chapter = store.read(workspaceId, path)
        val draft = store.read(workspaceId, branch.path)
        val locks = history.locksOf(workspaceId, path)
        val base = branch.baseSha?.let { history.read(workspaceId, it) }
        val book = store.open(workspaceId)
        val pending = pendingReplaces(workspaceId, branch, path, draft.content)
        val (analysis, blocks) = withContext(Dispatchers.Default) {
            val computed = if (base == null) BookBranchMerge.Analysis(wholeOnly = true) else BookBranchMerge.analyze(
                base, chapter.content, draft.content, locks?.passages.orEmpty().filter { it.dormantSince == null }, isMarkdown(path),
            )
            computed to mergeBlocks(computed.blocks)
        }
        return BranchMergeDto(
            branchId = branch.id,
            branchName = branch.name,
            branchPath = branch.path,
            chapterPath = path,
            chapterTitle = title(book, path),
            chapterRevision = chapter.revision,
            branchRevision = draft.revision,
            baseSha = branch.baseSha,
            chapterLocked = locks?.chapter != null,
            baseMissing = base == null,
            noChange = analysis.noChange,
            alreadySame = analysis.alreadySame,
            layoutOnly = analysis.layoutOnly,
            layoutDiff = analysis.layoutDiff,
            wholeOnly = analysis.wholeOnly,
            blocks = blocks,
            pendingReplaces = pending.steps.map { it.dto },
            canApplyAllReplaces = pending.canApplyAll,
            replaceHistoryTruncated = pending.truncated,
        )
    }

    suspend fun applyPendingReplace(
        workspaceId: String,
        branchId: String,
        replaceId: String,
        starts: Set<Int>?,
        expectedBranchRev: String,
    ): BranchMergeDto {
        val branch = activeBranch(workspaceId, branchId)
        val path = chapterPath(workspaceId, branch)
        val draft = store.read(workspaceId, branch.path)
        if (draft.revision != expectedBranchRev) throw WorkspaceFileRevisionConflictException()
        val pending = pendingReplaces(workspaceId, branch, path, draft.content)
        val step = pending.steps.firstOrNull { !it.dto.pairsMissing }
        if (step?.entry?.id != replaceId) throw WorkspaceFileRevisionConflictException()
        val hits = step.dto.hits
        if (starts != null && !hits.mapTo(HashSet()) { it.start }.containsAll(starts)) {
            throw WorkspaceFileRevisionConflictException()
        }
        val text = withContext(Dispatchers.Default) { BookReplace.replace(draft.content, step.entry.pairs, hits, starts).first }
        return writeReplaces(workspaceId, branch, text, expectedBranchRev, setOf(replaceId))
    }

    suspend fun applyAllPendingReplaces(workspaceId: String, branchId: String, expectedBranchRev: String): BranchMergeDto {
        val branch = activeBranch(workspaceId, branchId)
        val path = chapterPath(workspaceId, branch)
        val draft = store.read(workspaceId, branch.path)
        if (draft.revision != expectedBranchRev) throw WorkspaceFileRevisionConflictException()
        val pending = pendingReplaces(workspaceId, branch, path, draft.content)
        if (!pending.canApplyAll) throw WorkspaceFileRevisionConflictException()
        return writeReplaces(workspaceId, branch, pending.text, expectedBranchRev, pending.steps.mapTo(HashSet()) { it.entry.id })
    }

    suspend fun dismissReplaces(workspaceId: String, branchId: String, replaceIds: Set<String>): BranchMergeDto {
        activeBranch(workspaceId, branchId)
        history.markReplacesApplied(workspaceId, branchId, replaceIds)
        return loadMerge(workspaceId, branchId)
    }

    suspend fun applyMerge(workspaceId: String, branchId: String, request: BranchMergeRequest): BranchWriteResult = mainWrite {
        val branch = activeBranch(workspaceId, branchId)
        val path = chapterPath(workspaceId, branch)
        val locks = history.locksOf(workspaceId, path)
        if (locks?.chapter != null) return@mainWrite BranchWriteResult(BranchWriteOutcome.LOCKED)
        if (branch.baseSha != request.baseSha) return@mainWrite BranchWriteResult(BranchWriteOutcome.CONFLICT)
        val before = store.withRevision(workspaceId, path, request.chapterRevision) { it }
        val draft = store.read(workspaceId, branch.path)
        if (draft.revision != request.branchRevision) return@mainWrite BranchWriteResult(BranchWriteOutcome.CONFLICT)
        val base = branch.baseSha?.let { history.read(workspaceId, it) } ?: return@mainWrite BranchWriteResult(BranchWriteOutcome.MISSING)
        val result = withContext(Dispatchers.Default) {
            BookBranchMerge.apply(
                base, before.decodeToString(), draft.content,
                request.choices.mapValues { BookBranchMerge.Choice.valueOf(it.value.name) },
                locks?.passages.orEmpty().filter { it.dormantSince == null }, isMarkdown(path),
            )
        }
        val text = result.text ?: return@mainWrite BranchWriteResult(BranchWriteOutcome.FAILED)
        if (result.appliedCount == 0) return@mainWrite BranchWriteResult(BranchWriteOutcome.OK)
        store.withRevision(workspaceId, branch.path, request.branchRevision) {}
        keepAndWrite(workspaceId, path, before, request.chapterRevision, text, result.appliedCount)
    }

    suspend fun undoMainWrite(workspaceId: String, branchId: String, beforeSha: String, writtenRevision: String): BranchWriteResult = mainWrite {
        val branch = history.branchById(workspaceId, branchId) ?: return@mainWrite BranchWriteResult(BranchWriteOutcome.MISSING)
        val path = chapterPath(workspaceId, branch)
        if (history.locksOf(workspaceId, path)?.chapter != null) return@mainWrite BranchWriteResult(BranchWriteOutcome.LOCKED)
        val before = history.read(workspaceId, beforeSha) ?: return@mainWrite BranchWriteResult(BranchWriteOutcome.MISSING)
        val written = writeRestored(workspaceId, path, BookLocks.normalize(before), writtenRevision)
        BranchWriteResult(BranchWriteOutcome.OK, writtenRevision = written, applied = 1)
    }

    private suspend fun activeBranch(workspaceId: String, branchId: String): BranchRecord =
        history.branchById(workspaceId, branchId)?.takeIf { it.active } ?: withContext(Dispatchers.IO) {
            if (history.branchesBroken(workspaceId)) throw BranchTableBrokenException()
            throw BranchRefusedException(BranchRefusedException.Reason.NOT_FOUND)
        }

    private suspend fun chapterPath(workspaceId: String, branch: BranchRecord): String {
        val path = history.pathOf(workspaceId, branch.chapterKey)
        if (path == null || !store.withRoot(workspaceId) { File(it, path).isFile }) {
            throw BranchRefusedException(BranchRefusedException.Reason.NOT_FOUND)
        }
        return path
    }

    private suspend fun summaries(workspaceId: String, records: List<BranchRecord>): List<BranchSummaryDto> {
        val book = store.open(workspaceId)
        val chapterPaths = records.map { it.chapterKey }.distinct().associateWith { history.pathOf(workspaceId, it) }
        val baseMissing = records.mapNotNull { it.baseSha }.distinct().associateWith { history.read(workspaceId, it) == null }
        return store.withRoot(workspaceId) { root ->
            records.map { branch ->
                val currentPath = chapterPaths[branch.chapterKey]
                val path = currentPath ?: branch.chapterPathHint
                val file = File(root, branch.path)
                BranchSummaryDto(
                    branch.id, branch.chapterKey, branch.path, branch.name, path, title(book, path),
                    baseMissing[branch.baseSha] ?: true, branch.baseAt, branch.forkedFromHistoryAt, branch.createdAt,
                    words = if (file.isFile && file.length() <= BookStore.MAX_TEXT_BYTES) bookWordCount(file.readText()) else 0,
                    modifiedAt = file.lastModified(),
                    orphaned = currentPath == null || !File(root, currentPath).isFile,
                )
            }
        }
    }

    private fun title(book: Book, path: String): String =
        book.entryByPath(path)?.title ?: path.substringAfterLast('/').substringBeforeLast('.')

    private fun isMarkdown(path: String): Boolean = !path.endsWith(".txt", ignoreCase = true)

    private suspend fun keepAndWrite(
        workspaceId: String,
        path: String,
        before: ByteArray,
        revision: String,
        text: String,
        applied: Int,
    ): BranchWriteResult {
        val kept = history.keepForReview(workspaceId, path, before) ?: return BranchWriteResult(BranchWriteOutcome.FAILED)
        val written = writeRestored(workspaceId, path, text, revision)
        return BranchWriteResult(BranchWriteOutcome.OK, kept, written, applied)
    }

    private suspend fun writeRestored(workspaceId: String, path: String, text: String, revision: String): String =
        withContext(BookHistory.sourceElement(HistorySource.Restore)) {
            if (runtimeGate != null) {
                runtimeGate.tryWithWorkspaceWriteAdmission(workspaceId) {
                    store.write(workspaceId, path, text, revision)
                } ?: throw WorkspaceLockedException("AI 正在编辑当前作品，请稍候再试")
            } else {
                store.write(workspaceId, path, text, revision)
            }
        }

    private inline fun mainWrite(block: () -> BranchWriteResult): BranchWriteResult = try {
        block()
    } catch (_: WorkspaceFileRevisionConflictException) {
        BranchWriteResult(BranchWriteOutcome.CONFLICT)
    } catch (_: WorkspaceLockedException) {
        BranchWriteResult(BranchWriteOutcome.LOCKED)
    } catch (error: BranchRefusedException) {
        if (error.reason != BranchRefusedException.Reason.NOT_FOUND) throw error
        BranchWriteResult(BranchWriteOutcome.MISSING)
    } catch (error: WorkspaceFileOperationException) {
        val outcome = when (error.code) {
            WorkspaceFileOperationException.FILE_NOT_FOUND, WorkspaceFileOperationException.FILE_NOT_FILE -> BranchWriteOutcome.MISSING
            WorkspaceFileOperationException.INVALID_REVISION -> BranchWriteOutcome.CONFLICT
            else -> BranchWriteOutcome.FAILED
        }
        BranchWriteResult(outcome)
    } catch (error: IOException) {
        if (error is BranchTableBrokenException) throw error
        BranchWriteResult(BranchWriteOutcome.FAILED)
    }

    private suspend fun writeReplaces(
        workspaceId: String,
        branch: BranchRecord,
        text: String,
        revision: String,
        applied: Set<String>,
    ): BranchMergeDto {
        withContext(BookHistory.sourceElement(HistorySource.Replace)) { store.write(workspaceId, branch.path, text, revision) }
        history.markReplacesApplied(workspaceId, branch.id, applied)
        return loadMerge(workspaceId, branch.id)
    }

    private data class PendingStep(val entry: BookUndoEntry, val dto: PendingReplaceDto)

    private data class PendingReplaces(val steps: List<PendingStep>, val text: String, val truncated: Boolean) {
        val canApplyAll: Boolean get() = steps.size >= 2 && steps.none { it.dto.partial || it.dto.pairsMissing }
    }

    private suspend fun pendingReplaces(workspaceId: String, branch: BranchRecord, chapterPath: String, branchText: String): PendingReplaces {
        val entries = replacer.history(workspaceId)
        val truncated = replacer.isHistoryTruncatedSince(workspaceId, branch.baseAt, entries)
        return withContext(Dispatchers.Default) {
            var text = branchText
            var previewed = false
            val steps = buildList {
                for (entry in entries.asReversed()) {
                    val afterFork = branch.baseUndoIds?.let { entry.id !in it } ?: (entry.time >= branch.baseAt)
                    if (!afterFork || entry.id in branch.appliedReplaces) continue
                    val file = entry.files.firstOrNull {
                        it.key == branch.chapterKey || (it.key == null && it.path == chapterPath)
                    } ?: continue
                    val pairsMissing = entry.pairs.isEmpty()
                    val hits = if (pairsMissing) emptyList() else {
                        val matches = runCatching { BookReplace.find(text, entry.pairs, entry.ignoreCase) }.getOrNull() ?: continue
                        val next = BookReplace.replace(text, entry.pairs, matches, null).first
                        if (next == text) continue
                        text = next
                        matches.takeUnless { previewed }.orEmpty().also { previewed = true }
                    }
                    add(PendingStep(entry, PendingReplaceDto(entry.id, entry.time, entry.summary, file.partial, pairsMissing, hits)))
                }
            }
            PendingReplaces(if (text == branchText) steps.filter { it.dto.pairsMissing } else steps, text, truncated)
        }
    }

    private fun mergeBlocks(blocks: List<BookBranchMerge.Block>): List<BranchMergeBlockDto> {
        var budget = 200_000
        fun spans(old: List<String>, new: List<String>): List<List<ChapterDiff.Span>>? {
            if (old.isEmpty() || old.size != new.size) return null
            if (old.any { it.length > ChapterDiff.MAX_WORD_DIFF_CHARS } ||
                new.any { it.length > ChapterDiff.MAX_WORD_DIFF_CHARS }
            ) return null
            val cost = old.sumOf { it.length } + new.sumOf { it.length }
            if (cost > budget) return null
            budget -= cost
            return old.zip(new, ChapterDiff::words)
        }

        return blocks.mapIndexed { index, block ->
            val onlyTheirs = block.kind == BookBranchMerge.Kind.ONLY_THEIRS
            val highlight = index < 200
            BranchMergeBlockDto(
                index = block.index,
                kind = BranchBlockKind.valueOf(block.kind.name),
                base = block.base,
                ours = block.ours,
                theirs = block.theirs,
                spans = if (highlight && onlyTheirs) spans(block.ours, block.theirs) else null,
                oursSpans = if (highlight && !onlyTheirs) spans(block.base, block.ours) else null,
                theirsSpans = if (highlight && !onlyTheirs) spans(block.base, block.theirs) else null,
                locked = block.locked,
                nearOursEdit = block.nearOursEdit,
                nearOursPreview = block.nearOursPreview,
                moveGroupId = block.moveGroupId,
                sameTextLink = block.sameTextLink,
                allowNeither = block.allowNeither,
                allowMoveMerged = block.allowMoveMerged,
                defaultChoice = block.defaultChoice?.let { BranchMergeChoice.valueOf(it.name) },
            )
        }
    }
}

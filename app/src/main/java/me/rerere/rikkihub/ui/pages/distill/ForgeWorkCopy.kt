package me.rerere.rikkihub.ui.pages.distill

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.distill.ForgeDraft
import me.rerere.rikkihub.data.distill.ForgeFreshness
import me.rerere.rikkihub.data.distill.ForgeProjection
import me.rerere.rikkihub.data.distill.ForgeSource
import me.rerere.rikkihub.data.distill.ForgeStyle
import me.rerere.rikkihub.utils.JsonInstant
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

@Serializable
internal data class ForgeAnchor(
    val sectionId: String = "input",
    val blockId: String? = null,
    val offset: Int = 0,
)

@Serializable
internal data class WorkCopy(
    val editsByBlock: Map<String, String> = emptyMap(),
    val editBases: Map<String, String> = emptyMap(),
    val saveName: String? = null,
    val selectedIds: Set<String>? = null,
    val originalFormat: Boolean = false,
    val approvedIds: Set<String> = emptySet(),
    val retestTaskIds: Set<String>? = null,
    val transferIds: Set<String> = emptySet(),
    val pendingComment: String = "",
    val selectedStepId: String? = null,
    val activeTab: Int = 0,
    val anchor: ForgeAnchor = ForgeAnchor(),
    val emptySourceIndexes: Set<Int> = emptySet(),
    val editSeq: Long = 0,
    val savedStyleId: String? = null,
    val savedDigest: String? = null,
    val conflictBlockIds: Set<String> = emptySet(),
    val transferPrimary: ForgeSource? = null,
)

@Serializable
internal data class ForgeRecordCopy(
    val restoreGeneration: String,
    val method: String,
    val draftUuid: String,
    val sessionId: String? = null,
    val baseRevision: Long = 0,
    val baseDraft: ForgeDraft? = null,
    val pendingDraft: ForgeDraft? = null,
    val byStep: Map<String, WorkCopy> = emptyMap(),
    val activeStepId: String? = null,
    val anchor: ForgeAnchor = ForgeAnchor(),
    val segment: String = "",
    val editSeq: Long = 0,
    val pendingOperationId: String? = null,
)

@Serializable
internal data class ForgeReturnPoint(
    val route: String,
    val draftId: String? = null,
    val tab: String? = null,
    val blockId: String? = null,
    val start: Int? = null,
    val end: Int? = null,
    val anchor: ForgeAnchor = ForgeAnchor(),
)

internal data class ForgeWorkUi(
    val work: WorkCopy,
    val workFor: (String?) -> WorkCopy,
    val updateWork: (String?, (WorkCopy) -> WorkCopy) -> Unit,
    val projection: ForgeProjection?,
    val projecting: Boolean,
    val requestProjection: (String) -> Unit,
    val missingTarget: ForgeMissingTarget?,
    val consumeTarget: () -> Unit,
    val onAnchor: (ForgeAnchor) -> Unit,
    val freshness: ForgeFreshness?,
    val inspectStep: (String) -> Unit,
)

internal fun newForgeDraftUuid(): String = Uuid.random().toString()

internal fun ForgeRecordCopy.recordId(): String = sessionId ?: draftUuid

internal fun ForgeRecordCopy.recordKey(): String =
    buildForgeRecordKey(restoreGeneration, method, recordId())

internal fun buildForgeRecordKey(
    restoreGeneration: String,
    method: String,
    recordId: String,
): String = "$restoreGeneration|$method|$recordId"

internal fun ForgeRecordCopy.workFor(stepId: String?): WorkCopy =
    byStep[stepId.orEmpty()] ?: WorkCopy()

internal fun WorkCopy.withBlockEdit(
    blockId: String,
    baseText: String,
    nextText: String,
): WorkCopy {
    val effectiveBase = editBases[blockId] ?: baseText
    if (nextText == effectiveBase) {
        return copy(
            editsByBlock = editsByBlock - blockId,
            editBases = editBases - blockId,
            conflictBlockIds = conflictBlockIds - blockId,
            savedStyleId = null,
            savedDigest = null,
        )
    }
    return copy(
        editsByBlock = editsByBlock + (blockId to nextText),
        editBases = editBases + (blockId to effectiveBase),
        conflictBlockIds = conflictBlockIds - blockId,
        savedStyleId = null,
        savedDigest = null,
    )
}

internal fun WorkCopy.hasMeaningfulData(): Boolean =
    editsByBlock.isNotEmpty() ||
        editBases.isNotEmpty() ||
        !saveName.isNullOrBlank() ||
        selectedIds != null ||
        originalFormat ||
        approvedIds.isNotEmpty() ||
        retestTaskIds != null ||
        transferIds.isNotEmpty() ||
        pendingComment.isNotEmpty() ||
        selectedStepId != null ||
        activeTab != 0 ||
        anchor != ForgeAnchor() ||
        emptySourceIndexes.isNotEmpty() ||
        savedStyleId != null ||
        conflictBlockIds.isNotEmpty() ||
        transferPrimary != null

internal fun ForgeRecordCopy.hasPersistableState(): Boolean =
    pendingDraft != null ||
        segment.isNotEmpty() ||
        activeStepId != null ||
        anchor != ForgeAnchor() ||
        pendingOperationId != null ||
        byStep.values.any { it.hasMeaningfulData() }

private const val MAX_INLINE_BOOK_TEXT = 4_096

private data class TextSpanDelta(
    val start: Int,
    val end: Int,
    val replacement: String,
)

private fun computeMinimalDelta(base: String, modified: String): TextSpanDelta {
    var prefix = 0
    val minLen = minOf(base.length, modified.length)
    while (prefix < minLen && base[prefix] == modified[prefix]) {
        prefix++
    }
    var baseEnd = base.length
    var modEnd = modified.length
    while (baseEnd > prefix && modEnd > prefix && base[baseEnd - 1] == modified[modEnd - 1]) {
        baseEnd--
        modEnd--
    }
    return TextSpanDelta(
        start = prefix,
        end = baseEnd,
        replacement = modified.substring(prefix, modEnd),
    )
}

/**
 * Reconciles pending manual block edits against a freshly computed server projection.
 * Different blocks merge cleanly; disjoint edits within the same block shift cleanly;
 * overlapping edits stay visible in [WorkCopy.editsByBlock] and are flagged in [WorkCopy.conflictBlockIds].
 */
internal fun reconcileEditsAgainstProjection(
    work: WorkCopy,
    projection: ForgeStyle,
): WorkCopy {
    if (work.editsByBlock.isEmpty()) {
        return if (work.conflictBlockIds.isEmpty()) work else work.copy(conflictBlockIds = emptySet())
    }
    val nextEdits = LinkedHashMap<String, String>(work.editsByBlock.size)
    val nextBases = LinkedHashMap<String, String>(work.editBases.size)
    val conflicts = LinkedHashSet<String>()
    val projById = projection.blocks.associateBy { it.id }

    for ((blockId, editedText) in work.editsByBlock) {
        val projBlock = projById[blockId]
        val baseText = work.editBases[blockId]
        if (projBlock == null) {
            nextEdits[blockId] = editedText
            if (baseText != null) nextBases[blockId] = baseText
            conflicts.add(blockId)
            continue
        }
        val projText = projBlock.content
        if (editedText == projText) {
            continue
        }
        if (baseText == null) {
            nextEdits[blockId] = editedText
            conflicts.add(blockId)
            continue
        }
        if (projText == baseText) {
            nextEdits[blockId] = editedText
            nextBases[blockId] = baseText
            continue
        }
        val userDelta = computeMinimalDelta(baseText, editedText)
        val projDelta = computeMinimalDelta(baseText, projText)
        val disjoint = (userDelta.end <= projDelta.start && !(userDelta.start == userDelta.end && projDelta.start == projDelta.end && userDelta.start == projDelta.start)) ||
            (projDelta.end <= userDelta.start && !(userDelta.start == userDelta.end && projDelta.start == projDelta.end && userDelta.start == projDelta.start))
        if (disjoint) {
            val merged = if (userDelta.end <= projDelta.start) {
                buildString {
                    append(baseText, 0, userDelta.start)
                    append(userDelta.replacement)
                    append(baseText, userDelta.end, projDelta.start)
                    append(projDelta.replacement)
                    append(baseText, projDelta.end, baseText.length)
                }
            } else {
                buildString {
                    append(baseText, 0, projDelta.start)
                    append(projDelta.replacement)
                    append(baseText, projDelta.end, userDelta.start)
                    append(userDelta.replacement)
                    append(baseText, userDelta.end, baseText.length)
                }
            }
            if (merged != projText) {
                nextEdits[blockId] = merged
                nextBases[blockId] = projText
            }
        } else {
            nextEdits[blockId] = editedText
            nextBases[blockId] = baseText
            conflicts.add(blockId)
        }
    }

    return work.copy(
        editsByBlock = nextEdits,
        editBases = nextBases,
        conflictBlockIds = conflicts,
    )
}

internal data class ForgeDraftMergeResult(
    val merged: ForgeDraft,
    val conflictedFields: Set<String>,
)

/**
 * Three-way draft merge against [base] for revision conflict resolution.
 * Never unions conflicting choices, marks, or sources automatically.
 */
internal fun mergeForgeDraftThreeWay(
    base: ForgeDraft?,
    local: ForgeDraft,
    remote: ForgeDraft,
): ForgeDraftMergeResult {
    if (local == remote) return ForgeDraftMergeResult(merged = remote, conflictedFields = emptySet())
    val conflicts = LinkedHashSet<String>()

    fun <T> pick(field: String, b: T?, l: T, r: T): T = when {
        l == r -> l
        b != null && l == b -> r
        b != null && r == b -> l
        else -> {
            conflicts.add(field)
            l
        }
    }

    val merged = remote.copy(
        title = pick("title", base?.title, local.title, remote.title),
        intent = pick("intent", base?.intent, local.intent, remote.intent),
        direction = pick("direction", base?.direction, local.direction, remote.direction),
        keep = pick("keep", base?.keep, local.keep, remote.keep),
        feedback = pick("feedback", base?.feedback, local.feedback, remote.feedback),
        sources = pick("sources", base?.sources, local.sources, remote.sources),
        choices = pick("choices", base?.choices, local.choices, remote.choices),
        marks = pick("marks", base?.marks, local.marks, remote.marks),
        tasks = pick("tasks", base?.tasks, local.tasks, remote.tasks),
        model = pick("model", base?.model, local.model, remote.model),
        writer = pick("writer", base?.writer, local.writer, remote.writer),
        reviewer = pick("reviewer", base?.reviewer, local.reviewer, remote.reviewer),
        identity = pick("identity", base?.identity, local.identity, remote.identity),
        assistantId = pick("assistantId", base?.assistantId, local.assistantId, remote.assistantId),
        templateId = pick("templateId", base?.templateId, local.templateId, remote.templateId),
        resultId = pick("resultId", base?.resultId, local.resultId, remote.resultId),
        analysisId = pick("analysisId", base?.analysisId, local.analysisId, remote.analysisId),
    )
    return ForgeDraftMergeResult(merged = merged, conflictedFields = conflicts)
}

private fun ForgeSource.isReloadableBookText(): Boolean =
    !materialId.isNullOrBlank() && text.length > MAX_INLINE_BOOK_TEXT

/**
 * Puts back book text that was left out of the local file because the saved session already holds it.
 * Returns null when a stripped source can no longer be found there.
 */
internal fun ForgeDraft.withBookTextFrom(saved: ForgeDraft): ForgeDraft? {
    if (sources.none { it.text.isEmpty() && !it.materialId.isNullOrBlank() }) return this
    val full = saved.sources.filter { it.isReloadableBookText() }.associateBy { it.copy(text = "") }
    return copy(
        sources = sources.map { src ->
            if (src.text.isNotEmpty() || src.materialId.isNullOrBlank() || src.kind == "style") src
            else full[src] ?: saved.sources.firstOrNull { it == src } ?: return null
        },
    )
}

@Serializable
private data class ForgeWorkCopyEnvelope(
    val version: Int = 1,
    val savedAt: Long = 0,
    val copy: ForgeRecordCopy,
)

@Serializable
private data class ForgeUnsavedIndex(
    val version: Int = 1,
    val entries: Map<String, String> = emptyMap(),
)

/**
 * Per-record AtomicFile store under `noBackupFilesDir/forge-work-copies`.
 * Serializes writes per record key, coalesces rapid edits by [ForgeRecordCopy.editSeq],
 * migrates `draftUuid -> sessionId` by writing the new key before deleting the old key,
 * isolates discarded sessions into `trash/`, and surfaces older restore generations for manual recovery only.
 */
internal class ForgeWorkCopyStore(
    context: Context,
    private val ioScope: CoroutineScope,
) {
    private val rootDir = File(context.applicationContext.noBackupFilesDir, DIR_NAME)
    private val trashDir = File(rootDir, TRASH_DIR_NAME)
    private val indexFile = File(rootDir, INDEX_FILE_NAME)

    private val stateLock = Any()
    private val keyMutexes = ConcurrentHashMap<String, Mutex>()
    private val indexMutex = Mutex()
    private val pendingByKey = HashMap<String, ForgeRecordCopy>()
    private val writtenSeqByKey = HashMap<String, Long>()
    private val activeWriters = HashSet<String>()

    fun enqueueSave(
        copy: ForgeRecordCopy,
        onError: ((Throwable) -> Unit)? = null,
    ) {
        val sanitized = sanitizeForDisk(copy)
        val key = sanitized.recordKey()
        val shouldLaunch: Boolean
        synchronized(stateLock) {
            val prev = pendingByKey[key]
            if (prev == null || sanitized.editSeq >= prev.editSeq) {
                pendingByKey[key] = sanitized
            }
            shouldLaunch = activeWriters.add(key)
        }
        if (shouldLaunch) {
            ioScope.launch(Dispatchers.IO) {
                drainKey(key, onError)
            }
        }
    }

    suspend fun flushRecord(copy: ForgeRecordCopy): Result<Unit> {
        val sanitized = sanitizeForDisk(copy)
        val key = sanitized.recordKey()
        synchronized(stateLock) {
            val prev = pendingByKey[key]
            if (prev == null || sanitized.editSeq >= prev.editSeq) {
                pendingByKey[key] = sanitized
            }
        }
        return withContext(Dispatchers.IO) {
            val mutex = mutexFor(key)
            mutex.withLock {
                val target = synchronized(stateLock) { pendingByKey[key] ?: sanitized }
                val result = writeCopyInternal(target)
                if (result.isSuccess) {
                    synchronized(stateLock) {
                        writtenSeqByKey[key] = maxOf(writtenSeqByKey[key] ?: -1L, target.editSeq)
                        if (pendingByKey[key]?.editSeq == target.editSeq) {
                            pendingByKey.remove(key)
                        }
                    }
                    updateUnsavedIndexForCopy(target)
                }
                result
            }
        }
    }

    suspend fun flushAllPending() {
        val snapshot: List<ForgeRecordCopy> = synchronized(stateLock) {
            pendingByKey.values.toList()
        }
        for (copy in snapshot) {
            runCatching { flushRecord(copy) }
        }
    }

    /**
     * Writes the new session-keyed copy first, then removes the temporary draftUuid file only after
     * the new write succeeds.
     */
    suspend fun migrateKey(
        oldCopy: ForgeRecordCopy,
        newCopy: ForgeRecordCopy,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val writeRes = flushRecord(newCopy)
        if (writeRes.isFailure) return@withContext writeRes
        val oldKey = oldCopy.recordKey()
        val newKey = newCopy.recordKey()
        if (oldKey != newKey) {
            val oldMutex = mutexFor(oldKey)
            oldMutex.withLock {
                synchronized(stateLock) {
                    pendingByKey.remove(oldKey)
                    writtenSeqByKey.remove(oldKey)
                }
                deleteFileQuietly(recordFile(oldKey))
            }
            if (oldCopy.sessionId == null) {
                clearUnsavedIndexIfMatches(oldCopy.restoreGeneration, oldCopy.method, oldCopy.draftUuid)
            }
        }
        Result.success(Unit)
    }

    suspend fun loadBySession(
        restoreGeneration: String,
        method: String,
        sessionId: String,
    ): ForgeRecordCopy? = withContext(Dispatchers.IO) {
        val key = buildForgeRecordKey(restoreGeneration, method, sessionId)
        mutexFor(key).withLock {
            synchronized(stateLock) { pendingByKey[key] }?.let { return@withLock it }
            readCopyInternal(recordFile(key))?.takeIf {
                it.restoreGeneration == restoreGeneration &&
                    it.method == method &&
                    it.sessionId == sessionId
            }
        }
    }

    suspend fun loadLatestUnsaved(
        restoreGeneration: String,
        method: String,
    ): ForgeRecordCopy? = withContext(Dispatchers.IO) {
        val idxKey = unsavedIndexKey(restoreGeneration, method)
        val draftUuid = indexMutex.withLock { readUnsavedIndex().entries[idxKey] } ?: return@withContext null
        val key = buildForgeRecordKey(restoreGeneration, method, draftUuid)
        mutexFor(key).withLock {
            synchronized(stateLock) { pendingByKey[key] }?.let { return@withLock it }
            readCopyInternal(recordFile(key))?.takeIf {
                it.restoreGeneration == restoreGeneration &&
                    it.method == method &&
                    it.sessionId == null &&
                    it.draftUuid == draftUuid
            }
        }
    }

    /**
     * Returns copies belonging to older restore generations so users can inspect or manually copy
     * text into a new draft without ever auto-submitting them.
     */
    suspend fun listIsolatedCopies(currentGeneration: String): List<ForgeRecordCopy> =
        withContext(Dispatchers.IO) {
            if (!rootDir.isDirectory) return@withContext emptyList()
            val files = rootDir.listFiles { f ->
                f.isFile && f.name.endsWith(".json") && f.name != INDEX_FILE_NAME
            }.orEmpty()
            val result = ArrayList<ForgeRecordCopy>()
            for (file in files) {
                val copy = readCopyInternal(file) ?: continue
                if (copy.restoreGeneration != currentGeneration && copy.hasPersistableState()) {
                    result.add(copy)
                }
            }
            result.sortedByDescending { it.editSeq }
        }

    suspend fun isolateToTrash(
        restoreGeneration: String,
        method: String,
        sessionId: String,
    ) = withContext(Dispatchers.IO) {
        val key = buildForgeRecordKey(restoreGeneration, method, sessionId)
        mutexFor(key).withLock {
            val active = synchronized(stateLock) { pendingByKey.remove(key) }
                ?: readCopyInternal(recordFile(key))
            if (active != null && active.hasPersistableState()) {
                writeEnvelopeToFile(trashFile(key), active)
            }
            deleteFileQuietly(recordFile(key))
            synchronized(stateLock) { writtenSeqByKey.remove(key) }
        }
    }

    suspend fun restoreFromTrash(
        restoreGeneration: String,
        method: String,
        sessionId: String,
    ): ForgeRecordCopy? = withContext(Dispatchers.IO) {
        val key = buildForgeRecordKey(restoreGeneration, method, sessionId)
        mutexFor(key).withLock {
            val trashed = readCopyInternal(trashFile(key)) ?: return@withLock null
            if (trashed.restoreGeneration != restoreGeneration) {
                deleteFileQuietly(trashFile(key))
                return@withLock null
            }
            if (writeEnvelopeToFile(recordFile(key), trashed).isSuccess) {
                deleteFileQuietly(trashFile(key))
            }
            trashed
        }
    }

    suspend fun deleteCopy(
        restoreGeneration: String,
        method: String,
        recordId: String,
    ) = withContext(Dispatchers.IO) {
        val key = buildForgeRecordKey(restoreGeneration, method, recordId)
        mutexFor(key).withLock {
            synchronized(stateLock) {
                pendingByKey.remove(key)
                writtenSeqByKey.remove(key)
            }
            deleteFileQuietly(recordFile(key))
            deleteFileQuietly(trashFile(key))
        }
        clearUnsavedIndexIfMatches(restoreGeneration, method, recordId)
    }

    suspend fun deleteIsolatedCopy(copy: ForgeRecordCopy) {
        deleteCopy(copy.restoreGeneration, copy.method, copy.recordId())
    }

    private suspend fun drainKey(key: String, onError: ((Throwable) -> Unit)?) {
        while (true) {
            val next: ForgeRecordCopy? = synchronized(stateLock) {
                val pending = pendingByKey[key]
                val written = writtenSeqByKey[key] ?: -1L
                if (pending == null || pending.editSeq < written) {
                    pendingByKey.remove(key)
                    activeWriters.remove(key)
                    null
                } else {
                    pending
                }
            }
            if (next == null) return

            val res = mutexFor(key).withLock {
                val latest = synchronized(stateLock) { pendingByKey[key] ?: next }
                val writeRes = writeCopyInternal(latest)
                if (writeRes.isSuccess) {
                    synchronized(stateLock) {
                        writtenSeqByKey[key] = maxOf(writtenSeqByKey[key] ?: -1L, latest.editSeq)
                        if (pendingByKey[key]?.editSeq == latest.editSeq) {
                            pendingByKey.remove(key)
                        }
                    }
                    updateUnsavedIndexForCopy(latest)
                }
                writeRes
            }

            if (res.isFailure) {
                synchronized(stateLock) { activeWriters.remove(key) }
                onError?.invoke(res.exceptionOrNull() ?: IllegalStateException("work_copy_write_failed"))
                return
            }
        }
    }

    private fun writeCopyInternal(copy: ForgeRecordCopy): Result<Unit> {
        val key = copy.recordKey()
        val file = recordFile(key)
        if (!copy.hasPersistableState()) {
            deleteFileQuietly(file)
            return Result.success(Unit)
        }
        return writeEnvelopeToFile(file, copy)
    }

    private fun writeEnvelopeToFile(file: File, copy: ForgeRecordCopy): Result<Unit> {
        return try {
            val parent = file.parentFile ?: return Result.failure(IllegalStateException("no_parent"))
            if (!parent.isDirectory && !parent.mkdirs()) {
                return Result.failure(IllegalStateException("mkdir_failed"))
            }
            val envelope = ForgeWorkCopyEnvelope(
                version = 1,
                savedAt = System.currentTimeMillis(),
                copy = copy,
            )
            val bytes = JsonInstant.encodeToString(ForgeWorkCopyEnvelope.serializer(), envelope).encodeToByteArray()
            val atomic = AtomicFile(file)
            val out = atomic.startWrite()
            try {
                out.write(bytes)
                atomic.finishWrite(out)
            } catch (e: Throwable) {
                atomic.failWrite(out)
                throw e
            }
            Result.success(Unit)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to persist forge work copy: ${e.javaClass.simpleName}")
            Result.failure(e)
        }
    }

    private fun readCopyInternal(file: File): ForgeRecordCopy? {
        if (!file.exists()) return null
        return try {
            val raw = AtomicFile(file).readFully().decodeToString()
            val envelope = JsonInstant.decodeFromString(ForgeWorkCopyEnvelope.serializer(), raw)
            if (envelope.version == 1) envelope.copy else null
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Throwable) {
            Log.w(TAG, "Discarding unreadable forge work copy: ${e.javaClass.simpleName}")
            null
        }
    }

    private suspend fun updateUnsavedIndexForCopy(copy: ForgeRecordCopy) {
        val idxKey = unsavedIndexKey(copy.restoreGeneration, copy.method)
        indexMutex.withLock {
            val current = readUnsavedIndex()
            val nextEntries = LinkedHashMap(current.entries)
            if (copy.sessionId == null && copy.hasPersistableState()) {
                nextEntries[idxKey] = copy.draftUuid
            } else if (nextEntries[idxKey] == copy.draftUuid) {
                nextEntries.remove(idxKey)
            }
            if (nextEntries != current.entries) {
                writeUnsavedIndex(ForgeUnsavedIndex(version = 1, entries = nextEntries))
            }
        }
    }

    private suspend fun clearUnsavedIndexIfMatches(
        restoreGeneration: String,
        method: String,
        draftUuid: String,
    ) {
        val idxKey = unsavedIndexKey(restoreGeneration, method)
        indexMutex.withLock {
            val current = readUnsavedIndex()
            if (current.entries[idxKey] == draftUuid) {
                writeUnsavedIndex(ForgeUnsavedIndex(version = 1, entries = current.entries - idxKey))
            }
        }
    }

    private fun readUnsavedIndex(): ForgeUnsavedIndex {
        if (!indexFile.exists()) return ForgeUnsavedIndex()
        return runCatching {
            val raw = AtomicFile(indexFile).readFully().decodeToString()
            JsonInstant.decodeFromString(ForgeUnsavedIndex.serializer(), raw)
        }.getOrDefault(ForgeUnsavedIndex())
    }

    private fun writeUnsavedIndex(index: ForgeUnsavedIndex) {
        runCatching {
            if (!rootDir.isDirectory && !rootDir.mkdirs()) return
            val bytes = JsonInstant.encodeToString(ForgeUnsavedIndex.serializer(), index).encodeToByteArray()
            val atomic = AtomicFile(indexFile)
            val out = atomic.startWrite()
            try {
                out.write(bytes)
                atomic.finishWrite(out)
            } catch (e: Throwable) {
                atomic.failWrite(out)
                throw e
            }
        }
    }

    /**
     * Leaves out book text the saved session already holds. Text that differs from the saved draft
     * exists nowhere else yet, so it is always written.
     */
    private fun sanitizeForDisk(copy: ForgeRecordCopy): ForgeRecordCopy {
        val saved = copy.baseDraft?.takeIf { copy.sessionId != null } ?: return copy
        val stored = saved.sources.filterTo(HashSet()) { it.isReloadableBookText() }
        if (stored.isEmpty()) return copy
        fun clean(draft: ForgeDraft): ForgeDraft = draft.copy(
            sources = draft.sources.map { if (it in stored) it.copy(text = "") else it },
        )
        return copy.copy(
            baseDraft = clean(saved),
            pendingDraft = copy.pendingDraft?.let(::clean),
        )
    }

    private fun mutexFor(key: String): Mutex = keyMutexes.computeIfAbsent(key) { Mutex() }

    private fun recordFile(key: String): File = File(rootDir, "${sha256Hex(key)}.json")

    private fun trashFile(key: String): File = File(trashDir, "${sha256Hex(key)}.json")

    private fun unsavedIndexKey(restoreGeneration: String, method: String): String =
        "$restoreGeneration|$method"

    private fun deleteFileQuietly(file: File) {
        runCatching { AtomicFile(file).delete() }
    }

    private fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        val digits = "0123456789abcdef"
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = digits[v ushr 4]
            out[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(out)
    }

    private companion object {
        const val TAG = "ForgeWorkCopyStore"
        const val DIR_NAME = "forge-work-copies"
        const val TRASH_DIR_NAME = "trash"
        const val INDEX_FILE_NAME = "unsaved-index.json"
    }
}

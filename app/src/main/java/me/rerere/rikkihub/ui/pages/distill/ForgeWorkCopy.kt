package me.rerere.rikkihub.ui.pages.distill

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
    val hydrationStates: Map<String, HydrationState> = emptyMap(),
    val hydrationGate: ForgeHydrationGateStatus = ForgeHydrationGateStatus(),
    val onRetryHydration: () -> Unit = {},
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
 *
 * - Coalesces rapid keystrokes per record key with a 150ms trailing debounce and 500ms max wait
 *   from the first queued edit, performing sanitization and JSON encoding strictly on IO.
 * - First substantive unsaved draft registration persists immediately; explicit flushes
 *   ([flushRecord] / [flushThrough]) bypass the coalescing window.
 * - Enforces lock order: controller `writeMutex` -> single `keyMutex` -> `indexMutex`
 *   (`stateLock` is strictly short-lived in-memory synchronization).
 * - Never silently swallows unsaved-index write failures: pending state stays dirty and
 *   surfaces errors to callers (`workCopySaveError`).
 * - Retires migrated/deleted keys so late writers cannot resurrect obsolete copies.
 */
internal class ForgeWorkCopyStore internal constructor(
    private val rootDir: File,
    private val ioScope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val debounceMs: Long = WORK_COPY_DEBOUNCE_MS,
    private val maxWaitMs: Long = WORK_COPY_MAX_WAIT_MS,
    private val atomicWriter: (File, ByteArray) -> Unit = ::defaultWriteAtomicFile,
    private val atomicReader: (File) -> ByteArray = ::defaultReadAtomicFile,
    private val atomicDeleter: (File) -> Unit = ::defaultDeleteAtomicFile,
) {
    constructor(context: Context, ioScope: CoroutineScope) : this(
        rootDir = File(context.applicationContext.noBackupFilesDir, DIR_NAME),
        ioScope = ioScope,
    )

    private val trashDir = File(rootDir, TRASH_DIR_NAME)
    private val indexFile = File(rootDir, INDEX_FILE_NAME)

    private data class PendingEntry(
        val copy: ForgeRecordCopy,
        val firstQueuedAtMs: Long,
        val lastUpdatedAtMs: Long,
        val immediate: Boolean,
        val onError: ((Throwable) -> Unit)?,
    )

    private val stateLock = Any()
    private val keyMutexes = ConcurrentHashMap<String, Mutex>()
    private val indexMutex = Mutex()
    private val pendingByKey = HashMap<String, PendingEntry>()
    private val writtenSeqByKey = HashMap<String, Long>()
    private val activeWriters = HashSet<String>()
    private val retiredKeys = HashSet<String>()

    fun enqueueSave(
        copy: ForgeRecordCopy,
        immediate: Boolean = false,
        onError: ((Throwable) -> Unit)? = null,
    ) {
        val key = copy.recordKey()
        val now = clock()
        val shouldLaunch: Boolean
        synchronized(stateLock) {
            if (key in retiredKeys) return
            val prev = pendingByKey[key]
            if (prev != null && copy.editSeq < prev.copy.editSeq) {
                return
            }
            val firstUnsaved = copy.sessionId == null && copy.hasPersistableState() && key !in writtenSeqByKey
            val effectiveImmediate = immediate || firstUnsaved || (prev?.immediate == true)
            pendingByKey[key] = PendingEntry(
                copy = copy,
                firstQueuedAtMs = prev?.firstQueuedAtMs ?: now,
                lastUpdatedAtMs = now,
                immediate = effectiveImmediate,
                onError = onError ?: prev?.onError,
            )
            shouldLaunch = activeWriters.add(key)
        }
        if (shouldLaunch) {
            ioScope.launch(Dispatchers.IO) {
                drainKey(key)
            }
        }
    }

    /**
     * Bypasses coalescing delay and durably persists [copy] (or any newer pending snapshot for the
     * same key) through [ForgeRecordCopy.editSeq].
     */
    suspend fun flushRecord(copy: ForgeRecordCopy): Result<Unit> {
        val key = copy.recordKey()
        val now = clock()
        synchronized(stateLock) {
            if (key in retiredKeys) return Result.success(Unit)
            val prev = pendingByKey[key]
            if (prev == null || copy.editSeq > prev.copy.editSeq) {
                pendingByKey[key] = PendingEntry(
                    copy = copy,
                    firstQueuedAtMs = prev?.firstQueuedAtMs ?: now,
                    lastUpdatedAtMs = now,
                    immediate = true,
                    onError = prev?.onError,
                )
            } else if (!prev.immediate) {
                pendingByKey[key] = prev.copy(immediate = true)
            }
        }
        return flushThrough(key, copy.editSeq, fallbackCopy = copy)
    }

    /**
     * Ensures all edits for [key] up to at least [minSeq] are durably written to disk and indexed.
     */
    suspend fun flushThrough(
        key: String,
        minSeq: Long,
        fallbackCopy: ForgeRecordCopy? = null,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        mutexFor(key).withLock {
            val target: ForgeRecordCopy? = synchronized(stateLock) {
                if (key in retiredKeys) {
                    pendingByKey.remove(key)
                    return@synchronized null
                }
                val currentWritten = writtenSeqByKey[key] ?: -1L
                val pending = pendingByKey[key]?.copy
                when {
                    pending != null && pending.editSeq > currentWritten -> pending
                    pending != null && pending.editSeq <= currentWritten -> {
                        pendingByKey.remove(key)
                        null
                    }
                    fallbackCopy != null && fallbackCopy.editSeq > currentWritten && fallbackCopy.editSeq >= minSeq ->
                        fallbackCopy
                    else -> null
                }
            }
            if (target == null) return@withLock Result.success(Unit)
            persistLocked(key, target)
        }
    }

    suspend fun flushAllPending() {
        val snapshot: List<ForgeRecordCopy> = synchronized(stateLock) {
            pendingByKey.values.map { it.copy }
        }
        for (copy in snapshot) {
            runCatching { flushRecord(copy) }
        }
    }

    /**
     * Writes the new session-keyed copy first, then retires and removes the temporary draftUuid
     * key only after the new write succeeds (never holding two key mutexes simultaneously).
     */
    suspend fun migrateKey(
        oldCopy: ForgeRecordCopy,
        newCopy: ForgeRecordCopy,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val newKey = newCopy.recordKey()
        synchronized(stateLock) {
            retiredKeys.remove(newKey)
        }
        val writeRes = flushRecord(newCopy)
        if (writeRes.isFailure) return@withContext writeRes
        val oldKey = oldCopy.recordKey()
        if (oldKey != newKey) {
            mutexFor(oldKey).withLock {
                synchronized(stateLock) {
                    retiredKeys.add(oldKey)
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
            synchronized(stateLock) { pendingByKey[key]?.copy }?.let { return@withLock it }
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
        val indexedUuid = indexMutex.withLock { readUnsavedIndex().entries[idxKey] }
        if (indexedUuid != null) {
            val key = buildForgeRecordKey(restoreGeneration, method, indexedUuid)
            val found = mutexFor(key).withLock {
                synchronized(stateLock) { pendingByKey[key]?.copy }?.let { return@withLock it }
                readCopyInternal(recordFile(key))?.takeIf {
                    it.restoreGeneration == restoreGeneration &&
                        it.method == method &&
                        it.sessionId == null &&
                        it.draftUuid == indexedUuid
                }
            }
            if (found != null) return@withContext found
        }

        // Index is non-authoritative: fall back to scanning valid unmigrated envelopes on disk.
        val pendingCandidate = synchronized(stateLock) {
            pendingByKey.values
                .map { it.copy }
                .filter {
                    it.restoreGeneration == restoreGeneration &&
                        it.method == method &&
                        it.sessionId == null &&
                        it.hasPersistableState()
                }
                .maxByOrNull { it.editSeq }
        }
        if (pendingCandidate != null) return@withContext pendingCandidate

        if (!rootDir.isDirectory) return@withContext null
        val files = rootDir.listFiles { f ->
            f.isFile && f.name.endsWith(".json") && f.name != INDEX_FILE_NAME
        }.orEmpty()
        var best: ForgeRecordCopy? = null
        for (file in files) {
            val copy = readCopyInternal(file) ?: continue
            if (copy.restoreGeneration == restoreGeneration &&
                copy.method == method &&
                copy.sessionId == null &&
                copy.hasPersistableState()
            ) {
                if (best == null || copy.editSeq > best.editSeq) {
                    best = copy
                }
            }
        }
        if (best != null) {
            runCatching { updateUnsavedIndexForCopy(best) }
        }
        best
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
            val active = synchronized(stateLock) {
                retiredKeys.add(key)
                pendingByKey.remove(key)?.copy
            } ?: readCopyInternal(recordFile(key))
            if (active != null && active.hasPersistableState()) {
                writeEnvelopeToFile(trashFile(key), sanitizeForDisk(active))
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
            synchronized(stateLock) { retiredKeys.remove(key) }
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
                retiredKeys.add(key)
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

    private suspend fun drainKey(key: String) {
        while (true) {
            val sleepMs: Long
            var onError: ((Throwable) -> Unit)? = null
            val hasWork: Boolean = synchronized(stateLock) {
                if (key in retiredKeys) {
                    pendingByKey.remove(key)
                    activeWriters.remove(key)
                    sleepMs = 0L
                    return@synchronized false
                }
                val entry = pendingByKey[key]
                val written = writtenSeqByKey[key] ?: -1L
                if (entry == null || entry.copy.editSeq <= written) {
                    pendingByKey.remove(key)
                    activeWriters.remove(key)
                    sleepMs = 0L
                    return@synchronized false
                }
                onError = entry.onError
                if (entry.immediate || debounceMs <= 0L) {
                    sleepMs = 0L
                } else {
                    val now = clock()
                    val trailingRemaining = debounceMs - (now - entry.lastUpdatedAtMs)
                    val maxWaitRemaining = maxWaitMs - (now - entry.firstQueuedAtMs)
                    sleepMs = minOf(trailingRemaining, maxWaitRemaining).coerceAtLeast(0L)
                }
                true
            }
            if (!hasWork) return
            if (sleepMs > 0L) {
                delay(sleepMs)
                continue
            }

            val res: Result<Unit>? = mutexFor(key).withLock {
                val target: ForgeRecordCopy? = synchronized(stateLock) {
                    if (key in retiredKeys) {
                        pendingByKey.remove(key)
                        return@synchronized null
                    }
                    val entry = pendingByKey[key] ?: return@synchronized null
                    val written = writtenSeqByKey[key] ?: -1L
                    if (entry.copy.editSeq <= written) {
                        pendingByKey.remove(key)
                        return@synchronized null
                    }
                    onError = entry.onError ?: onError
                    entry.copy
                }
                if (target == null) null else persistLocked(key, target)
            }

            if (res != null && res.isFailure) {
                synchronized(stateLock) { activeWriters.remove(key) }
                onError?.invoke(res.exceptionOrNull() ?: IllegalStateException("work_copy_write_failed"))
                return
            }
        }
    }

    /** Caller must already hold `mutexFor(key)`. Lock order: `keyMutex -> indexMutex`. */
    private suspend fun persistLocked(key: String, target: ForgeRecordCopy): Result<Unit> {
        val sanitized = sanitizeForDisk(target)
        val writeRes = writeCopyInternal(sanitized)
        if (writeRes.isFailure) return writeRes

        val indexRes = updateUnsavedIndexForCopy(sanitized)
        if (indexRes.isFailure) return indexRes

        synchronized(stateLock) {
            writtenSeqByKey[key] = maxOf(writtenSeqByKey[key] ?: -1L, target.editSeq)
            val currentPending = pendingByKey[key]
            if (currentPending != null && currentPending.copy.editSeq <= target.editSeq) {
                pendingByKey.remove(key)
            }
        }
        return Result.success(Unit)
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
                savedAt = clock(),
                copy = copy,
            )
            val bytes = JsonInstant.encodeToString(ForgeWorkCopyEnvelope.serializer(), envelope).encodeToByteArray()
            atomicWriter(file, bytes)
            Result.success(Unit)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Throwable) {
            runCatching { Log.w(TAG, "Failed to persist forge work copy: ${e.javaClass.simpleName}") }
            Result.failure(e)
        }
    }

    private fun readCopyInternal(file: File): ForgeRecordCopy? {
        if (!file.exists()) return null
        return try {
            val raw = atomicReader(file).decodeToString()
            val envelope = JsonInstant.decodeFromString(ForgeWorkCopyEnvelope.serializer(), raw)
            if (envelope.version == 1) envelope.copy else null
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Throwable) {
            runCatching { Log.w(TAG, "Discarding unreadable forge work copy: ${e.javaClass.simpleName}") }
            null
        }
    }

    private suspend fun updateUnsavedIndexForCopy(copy: ForgeRecordCopy): Result<Unit> {
        val idxKey = unsavedIndexKey(copy.restoreGeneration, copy.method)
        return indexMutex.withLock {
            val current = readUnsavedIndex()
            val nextEntries = LinkedHashMap(current.entries)
            if (copy.sessionId == null && copy.hasPersistableState()) {
                nextEntries[idxKey] = copy.draftUuid
            } else if (nextEntries[idxKey] == copy.draftUuid) {
                nextEntries.remove(idxKey)
            }
            if (nextEntries != current.entries) {
                writeUnsavedIndex(ForgeUnsavedIndex(version = 1, entries = nextEntries))
            } else {
                Result.success(Unit)
            }
        }
    }

    private suspend fun clearUnsavedIndexIfMatches(
        restoreGeneration: String,
        method: String,
        draftUuid: String,
    ): Result<Unit> {
        val idxKey = unsavedIndexKey(restoreGeneration, method)
        return indexMutex.withLock {
            val current = readUnsavedIndex()
            if (current.entries[idxKey] == draftUuid) {
                writeUnsavedIndex(ForgeUnsavedIndex(version = 1, entries = current.entries - idxKey))
            } else {
                Result.success(Unit)
            }
        }
    }

    private fun readUnsavedIndex(): ForgeUnsavedIndex {
        if (!indexFile.exists()) return ForgeUnsavedIndex()
        return runCatching {
            val raw = atomicReader(indexFile).decodeToString()
            JsonInstant.decodeFromString(ForgeUnsavedIndex.serializer(), raw)
        }.getOrDefault(ForgeUnsavedIndex())
    }

    private fun writeUnsavedIndex(index: ForgeUnsavedIndex): Result<Unit> = try {
        if (!rootDir.isDirectory && !rootDir.mkdirs()) {
            Result.failure(IllegalStateException("mkdir_failed"))
        } else {
            val bytes = JsonInstant.encodeToString(ForgeUnsavedIndex.serializer(), index).encodeToByteArray()
            atomicWriter(indexFile, bytes)
            Result.success(Unit)
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (e: Throwable) {
        runCatching { Log.w(TAG, "Failed to persist forge unsaved index: ${e.javaClass.simpleName}") }
        Result.failure(e)
    }

    /**
     * Leaves out book text the saved session already holds. Text that differs from the saved draft
     * exists nowhere else yet, so it is always written.
     */
    internal fun sanitizeForDisk(copy: ForgeRecordCopy): ForgeRecordCopy {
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
        runCatching { atomicDeleter(file) }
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

    companion object {
        private const val TAG = "ForgeWorkCopyStore"
        private const val DIR_NAME = "forge-work-copies"
        private const val TRASH_DIR_NAME = "trash"
        private const val INDEX_FILE_NAME = "unsaved-index.json"
        internal const val WORK_COPY_DEBOUNCE_MS = 150L
        internal const val WORK_COPY_MAX_WAIT_MS = 500L

        private fun defaultWriteAtomicFile(file: File, bytes: ByteArray) {
            val atomic = AtomicFile(file)
            val out = atomic.startWrite()
            try {
                out.write(bytes)
                atomic.finishWrite(out)
            } catch (e: Throwable) {
                atomic.failWrite(out)
                throw e
            }
        }

        private fun defaultReadAtomicFile(file: File): ByteArray = AtomicFile(file).readFully()

        private fun defaultDeleteAtomicFile(file: File) {
            AtomicFile(file).delete()
        }
    }
}

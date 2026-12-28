package me.rerere.rikkihub.ui.pages.distill

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.text.AnnotatedString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillEditing
import me.rerere.rikkihub.data.distill.DistillErrorCodes
import me.rerere.rikkihub.data.distill.DistillMergeDefaults
import me.rerere.rikkihub.data.distill.DistillModelSelection
import me.rerere.rikkihub.data.distill.DistillTrialGroup
import me.rerere.rikkihub.data.distill.DistillTrialNote
import me.rerere.rikkihub.data.distill.DistillTrialPiece
import me.rerere.rikkihub.data.distill.DistillTrialRound
import me.rerere.rikkihub.data.distill.DistillTrialTask
import me.rerere.rikkihub.ui.components.richtext.anchoredSpan
import me.rerere.rikkihub.utils.JsonInstant
import org.koin.core.context.GlobalContext
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

internal enum class DistillTrialSection(val key: String) {
    TRIALS("trials"),
    TASKS("tasks"),
    SAMPLES("samples"),
    ;

    companion object {
        fun fromKey(raw: String?): DistillTrialSection =
            entries.firstOrNull { it.key == raw } ?: TRIALS
    }
}

internal enum class DistillTrialTaskMode(val wireValue: String) {
    FREE("free"),
    REWRITE("rewrite"),
    CONTINUE("continue"),
    ;

    companion object {
        fun fromWire(raw: String?): DistillTrialTaskMode =
            entries.firstOrNull { it.wireValue == raw } ?: FREE
    }
}

internal sealed interface DistillTrialSourceChoice {
    data object Current : DistillTrialSourceChoice
    data class Candidate(val candidateId: String) : DistillTrialSourceChoice
    data class Version(val versionId: String) : DistillTrialSourceChoice
}

/**
 * Compact launch request for the trial writing overlay.
 * Only holds IDs and section tags so SavedState / rememberSaveable never retains prose.
 */
internal data class DistillTrialLaunchRequest(
    val styleId: String,
    val initialSection: DistillTrialSection = DistillTrialSection.TRIALS,
    val candidateId: String? = null,
    val versionId: String? = null,
    val initialGroupId: String? = null,
)

internal val DistillTrialLaunchRequestSaver: Saver<DistillTrialLaunchRequest?, Any> = listSaver(
    save = { req ->
        if (req == null) emptyList()
        else listOf(
            req.styleId,
            req.initialSection.key,
            req.candidateId.orEmpty(),
            req.versionId.orEmpty(),
            req.initialGroupId.orEmpty(),
        )
    },
    restore = { list ->
        if (list.size < 5) null
        else DistillTrialLaunchRequest(
            styleId = list[0],
            initialSection = DistillTrialSection.fromKey(list[1]),
            candidateId = list[2].takeIf { it.isNotEmpty() },
            versionId = list[3].takeIf { it.isNotEmpty() },
            initialGroupId = list[4].takeIf { it.isNotEmpty() },
        )
    },
)

/** Per-mode draft text retained independently when switching between free / rewrite / continue. */
internal data class ModeTaskDraft(
    val prompt: String = "",
    val material: String = "",
)

/** Selected question entry inside the current trial setup checklist. */
internal data class SelectedTrialQuestion(
    val task: DistillTrialTask,
    val customizedForRun: Boolean = false,
)

/** Per-style setup state kept across tab/filter switches and screen rotations without touching editor recovery. */
internal data class TrialSetupDraft(
    val selectedQuestions: List<SelectedTrialQuestion> = emptyList(),
    val generatedDrafts: List<DistillTrialTask> = emptyList(),
    val useAssistant: Boolean = false,
    val assistantId: String? = null,
    val identity: String = DistillMergeDefaults.DEFAULT_PARTNER_IDENTITY,
    val writingModel: DistillModelSelection? = null,
    val tuningModel: DistillModelSelection? = null,
    val generatorModel: DistillModelSelection? = null,
    val modeDrafts: Map<DistillTrialTaskMode, ModeTaskDraft> = emptyMap(),
)

/**
 * Sidecar origin config persisted per trial group so "另开新组" restores writing identity,
 * assistant choice, and style source snapshot even across app restarts.
 */
@Serializable
internal data class TrialGroupOriginConfig(
    val version: Int = 1,
    val groupId: String,
    val useAssistant: Boolean = false,
    val assistantId: String? = null,
    val identity: String = DistillMergeDefaults.DEFAULT_PARTNER_IDENTITY,
    val candidateId: String? = null,
    val versionId: String? = null,
)

private const val MAX_SAVEABLE_DRAFTS_BYTES = 64 * 1024

internal val TrialGeneratedDraftsSaver: Saver<List<DistillTrialTask>, String> = Saver(
    save = { drafts ->
        if (drafts.isEmpty()) ""
        else runCatching {
            val encoded = JsonInstant.encodeToString(ListSerializer(DistillTrialTask.serializer()), drafts)
            if (encoded.toByteArray(Charsets.UTF_8).size <= MAX_SAVEABLE_DRAFTS_BYTES) encoded else ""
        }.getOrDefault("")
    },
    restore = { raw ->
        if (raw.isBlank()) emptyList()
        else runCatching {
            JsonInstant.decodeFromString(ListSerializer(DistillTrialTask.serializer()), raw)
        }.getOrDefault(emptyList())
    },
)

internal data class TrialGroupSessionDraft(
    val selectedRoundId: String? = null,
    val selectedQuestionId: String? = null,
)

/** Local overall-review draft keyed by piece + reviewRevision so leaving never sends or loses text. */
internal data class PieceLocalDraft(
    val reviewRevision: Long,
    val overallDraft: String,
    val dirty: Boolean,
)

private data class PieceOverallDraftKey(
    val pieceId: String,
    val reviewRevision: Long,
)

@Serializable
private data class PersistedTrialOverallDraft(
    val version: Int = 1,
    val pieceId: String,
    val reviewRevision: Long,
    val overallDraft: String,
)

/**
 * Local session store isolated from [EditorSessionRegistry] and Room `DistillDraftRecovery`.
 * Keeps selected tasks, mode-specific task inputs, reading scroll offsets, and font scale in memory,
 * and persists per-piece overall-review drafts under `noBackupFilesDir/distill-trial-overall-drafts`
 * isolated by `(pieceId, reviewRevision)` so drafts survive cold start without entering default backups.
 */
internal object DistillTrialSessionStore {
    private const val TAG = "DistillTrialDrafts"
    private const val OVERALL_DRAFTS_DIR = "distill-trial-overall-drafts"
    private const val GROUP_ORIGINS_DIR = "distill-trial-group-configs"
    private val draftDisk = Dispatchers.IO.limitedParallelism(1)
    private val fallbackScope = CoroutineScope(SupervisorJob() + draftDisk)
    private val revFilePattern = Regex("""^r(\d+)\.json$""")

    private val setups = ConcurrentHashMap<String, TrialSetupDraft>()
    private val groupDrafts = ConcurrentHashMap<String, TrialGroupSessionDraft>()
    private val groupOrigins = ConcurrentHashMap<String, TrialGroupOriginConfig>()
    private val pieceOverallDrafts = ConcurrentHashMap<PieceOverallDraftKey, PieceLocalDraft>()
    private val loadedOverallDraftKeys = ConcurrentHashMap.newKeySet<PieceOverallDraftKey>()
    private val pieceScrollOffsets = ConcurrentHashMap<String, Int>()

    fun setup(styleId: String): TrialSetupDraft =
        setups.getOrPut(styleId) { TrialSetupDraft() }

    fun updateSetup(styleId: String, transform: (TrialSetupDraft) -> TrialSetupDraft): TrialSetupDraft =
        setups.compute(styleId) { _, prev -> transform(prev ?: TrialSetupDraft()) }!!

    fun groupSession(groupId: String): TrialGroupSessionDraft =
        groupDrafts.getOrPut(groupId) { TrialGroupSessionDraft() }

    fun updateGroupSession(groupId: String, transform: (TrialGroupSessionDraft) -> TrialGroupSessionDraft): TrialGroupSessionDraft =
        groupDrafts.compute(groupId) { _, prev -> transform(prev ?: TrialGroupSessionDraft()) }!!

    fun peekOverallDraft(pieceId: String, serverRevision: Long, serverOverall: String): PieceLocalDraft {
        val existing = pieceOverallDrafts[PieceOverallDraftKey(pieceId, serverRevision)]
        return if (existing != null && existing.dirty && existing.overallDraft != serverOverall) {
            existing
        } else {
            PieceLocalDraft(serverRevision, serverOverall, dirty = false)
        }
    }

    suspend fun loadOverallDraft(
        context: Context,
        pieceId: String,
        serverRevision: Long,
        serverOverall: String,
    ): PieceLocalDraft {
        val key = PieceOverallDraftKey(pieceId, serverRevision)
        pieceOverallDrafts[key]?.let { existing ->
            loadedOverallDraftKeys.add(key)
            return if (existing.dirty && existing.overallDraft != serverOverall) {
                existing
            } else {
                PieceLocalDraft(serverRevision, serverOverall, dirty = false)
            }
        }
        if (key in loadedOverallDraftKeys) {
            return PieceLocalDraft(serverRevision, serverOverall, dirty = false)
        }
        val appContext = context.applicationContext
        return withContext(draftDisk) {
            pieceOverallDrafts[key]?.let { existing ->
                loadedOverallDraftKeys.add(key)
                return@withContext if (existing.dirty && existing.overallDraft != serverOverall) {
                    existing
                } else {
                    PieceLocalDraft(serverRevision, serverOverall, dirty = false)
                }
            }
            val file = overallDraftFile(appContext, pieceId, serverRevision)
            val hasDraft = file.isFile || File("${file.path}.bak").isFile
            val decoded = if (hasDraft) readPersistedDraft(file, pieceId, serverRevision) else null
            loadedOverallDraftKeys.add(key)
            if (decoded == null) {
                PieceLocalDraft(serverRevision, serverOverall, dirty = false)
            } else if (decoded.overallDraft == serverOverall) {
                deleteDraftFileQuietly(file)
                PieceLocalDraft(serverRevision, serverOverall, dirty = false)
            } else {
                val restored = PieceLocalDraft(serverRevision, decoded.overallDraft, dirty = true)
                pieceOverallDrafts.putIfAbsent(key, restored) ?: restored
            }
        }
    }

    fun setOverallDraft(
        context: Context,
        pieceId: String,
        reviewRevision: Long,
        text: String,
        serverOverall: String,
    ) {
        val key = PieceOverallDraftKey(pieceId, reviewRevision)
        loadedOverallDraftKeys.add(key)
        val dirty = text != serverOverall
        if (dirty) {
            pieceOverallDrafts[key] = PieceLocalDraft(reviewRevision, text, dirty = true)
        } else {
            pieceOverallDrafts.remove(key)
        }
        val appContext = context.applicationContext
        draftScope().launch(draftDisk) {
            syncDraftFileOnDisk(appContext, key)
        }
    }

    fun clearOverallDraft(context: Context, pieceId: String, newRevision: Long) {
        pieceOverallDrafts.keys.removeAll { it.pieceId == pieceId }
        loadedOverallDraftKeys.removeAll { it.pieceId == pieceId }
        loadedOverallDraftKeys.add(PieceOverallDraftKey(pieceId, newRevision))
        val appContext = context.applicationContext
        draftScope().launch(draftDisk) {
            val dir = pieceDraftDir(appContext, pieceId)
            if (!dir.isDirectory) return@launch
            dir.listFiles().orEmpty().forEach { entry ->
                val match = revFilePattern.matchEntire(entry.name)
                val rev = match?.groupValues?.getOrNull(1)?.toLongOrNull()
                val keepCurrent = rev != null && pieceOverallDrafts[PieceOverallDraftKey(pieceId, rev)]?.dirty == true
                if (!keepCurrent) {
                    if (entry.name.endsWith(".json")) {
                        runCatching { AtomicFile(entry).delete() }
                    } else if (entry.name.endsWith(".bak")) {
                        val baseName = entry.name.removeSuffix(".bak")
                        val baseRev = revFilePattern.matchEntire(baseName)?.groupValues?.getOrNull(1)?.toLongOrNull()
                        val keepBase = baseRev != null && pieceOverallDrafts[PieceOverallDraftKey(pieceId, baseRev)]?.dirty == true
                        if (!keepBase) runCatching { entry.delete() }
                    } else {
                        runCatching { entry.delete() }
                    }
                }
            }
            pruneEmptyDir(dir)
        }
    }

    fun rebaseOverallDraft(
        context: Context,
        pieceId: String,
        oldRevision: Long,
        newRevision: Long,
        serverOverall: String,
    ) {
        if (oldRevision == newRevision) return
        val oldKey = PieceOverallDraftKey(pieceId, oldRevision)
        val prev = pieceOverallDrafts.remove(oldKey)
        loadedOverallDraftKeys.remove(oldKey)
        val newKey = PieceOverallDraftKey(pieceId, newRevision)
        if (prev != null && prev.dirty && prev.overallDraft != serverOverall) {
            pieceOverallDrafts[newKey] = PieceLocalDraft(newRevision, prev.overallDraft, dirty = true)
            loadedOverallDraftKeys.add(newKey)
        }
        val appContext = context.applicationContext
        draftScope().launch(draftDisk) {
            syncDraftFileOnDisk(appContext, newKey)
            syncDraftFileOnDisk(appContext, oldKey)
        }
    }

    private fun draftScope(): CoroutineScope =
        GlobalContext.getOrNull()?.getOrNull<AppScope>() ?: fallbackScope

    private fun pieceDraftDir(appContext: Context, pieceId: String): File =
        File(File(appContext.noBackupFilesDir, OVERALL_DRAFTS_DIR), sha256Hex(pieceId))

    private fun overallDraftFile(appContext: Context, pieceId: String, reviewRevision: Long): File =
        File(pieceDraftDir(appContext, pieceId), "r$reviewRevision.json")

    private fun syncDraftFileOnDisk(appContext: Context, key: PieceOverallDraftKey) {
        val file = overallDraftFile(appContext, key.pieceId, key.reviewRevision)
        val latest = pieceOverallDrafts[key]
        if (latest == null || !latest.dirty) {
            deleteDraftFileQuietly(file)
            return
        }
        try {
            val parent = file.parentFile ?: return
            if (!parent.isDirectory && !parent.mkdirs()) return
            val payload = PersistedTrialOverallDraft(
                version = 1,
                pieceId = key.pieceId,
                reviewRevision = key.reviewRevision,
                overallDraft = latest.overallDraft,
            )
            val bytes = JsonInstant.encodeToString(PersistedTrialOverallDraft.serializer(), payload).encodeToByteArray()
            val atomic = AtomicFile(file)
            val out = atomic.startWrite()
            try {
                out.write(bytes)
                atomic.finishWrite(out)
            } catch (e: Exception) {
                atomic.failWrite(out)
                throw e
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to persist trial overall draft: ${e.javaClass.simpleName}")
        }
    }

    private fun readPersistedDraft(
        file: File,
        expectedPieceId: String,
        expectedRevision: Long,
    ): PersistedTrialOverallDraft? {
        return try {
            val raw = AtomicFile(file).readFully().decodeToString()
            val parsed = JsonInstant.decodeFromString(PersistedTrialOverallDraft.serializer(), raw)
            if (parsed.version == 1 && parsed.pieceId == expectedPieceId && parsed.reviewRevision == expectedRevision) {
                parsed
            } else {
                deleteDraftFileQuietly(file)
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Discarding unreadable trial overall draft: ${e.javaClass.simpleName}")
            deleteDraftFileQuietly(file)
            null
        }
    }

    private fun deleteDraftFileQuietly(file: File) {
        runCatching { AtomicFile(file).delete() }
        file.parentFile?.let(::pruneEmptyDir)
    }

    private fun pruneEmptyDir(dir: File) {
        runCatching {
            if (dir.isDirectory && dir.list()?.isEmpty() == true) {
                dir.delete()
            }
        }
    }

    private fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        val digits = "0123456789abcdef"
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val b = digest[i].toInt()
            out[i * 2] = digits[(b ushr 4) and 0xF]
            out[i * 2 + 1] = digits[b and 0xF]
        }
        return String(out)
    }

    fun saveGroupOrigin(context: Context, config: TrialGroupOriginConfig) {
        groupOrigins[config.groupId] = config
        val appContext = context.applicationContext
        draftScope().launch(draftDisk) {
            try {
                val file = groupOriginFile(appContext, config.groupId)
                val parent = file.parentFile ?: return@launch
                if (!parent.isDirectory && !parent.mkdirs()) return@launch
                val bytes = JsonInstant.encodeToString(TrialGroupOriginConfig.serializer(), config).encodeToByteArray()
                val atomic = AtomicFile(file)
                val out = atomic.startWrite()
                try {
                    out.write(bytes)
                    atomic.finishWrite(out)
                } catch (e: Exception) {
                    atomic.failWrite(out)
                    throw e
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed to persist trial group origin: ${e.javaClass.simpleName}")
            }
        }
    }

    suspend fun loadGroupOrigin(context: Context, groupId: String): TrialGroupOriginConfig? {
        groupOrigins[groupId]?.let { return it }
        val appContext = context.applicationContext
        return withContext(draftDisk) {
            groupOrigins[groupId]?.let { return@withContext it }
            val file = groupOriginFile(appContext, groupId)
            if (!file.isFile && !File("${file.path}.bak").isFile) return@withContext null
            val parsed = try {
                val raw = AtomicFile(file).readFully().decodeToString()
                JsonInstant.decodeFromString(TrialGroupOriginConfig.serializer(), raw)
                    .takeIf { it.version == 1 && it.groupId == groupId }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Discarding unreadable trial group origin: ${e.javaClass.simpleName}")
                runCatching { AtomicFile(file).delete() }
                null
            }
            if (parsed != null) groupOrigins[groupId] = parsed
            parsed
        }
    }

    private fun groupOriginFile(appContext: Context, groupId: String): File =
        File(File(appContext.noBackupFilesDir, GROUP_ORIGINS_DIR), "${sha256Hex(groupId)}.json")

    fun scrollOffset(pieceId: String): Int = pieceScrollOffsets[pieceId] ?: 0
    fun saveScrollOffset(pieceId: String, offsetPx: Int) {
        pieceScrollOffsets[pieceId] = offsetPx.coerceAtLeast(0)
    }
}

@StringRes
internal fun distillTrialModeLabelRes(mode: String): Int = when (mode) {
    "rewrite" -> R.string.distill_trial_mode_rewrite
    "continue" -> R.string.distill_trial_mode_continue
    else -> R.string.distill_trial_mode_free
}

@StringRes
internal fun distillTrialGroupStatusLabelRes(status: String): Int = when (status) {
    "running" -> R.string.distill_trial_status_running
    "ready" -> R.string.distill_trial_status_ready
    "review" -> R.string.distill_trial_status_review
    "failed" -> R.string.distill_trial_status_failed
    "stopped" -> R.string.distill_trial_status_stopped
    "unconfirmed" -> R.string.distill_trial_status_unconfirmed
    else -> R.string.distill_trial_status_ready
}

@StringRes
internal fun distillTrialPieceStatusLabelRes(status: String): Int = when (status) {
    "queued" -> R.string.distill_trial_piece_queued
    "running" -> R.string.distill_trial_piece_running
    "completed" -> R.string.distill_trial_piece_completed
    "failed" -> R.string.distill_trial_status_failed
    "stopped" -> R.string.distill_trial_status_stopped
    "unconfirmed" -> R.string.distill_trial_status_unconfirmed
    else -> R.string.distill_trial_piece_completed
}

@StringRes
internal fun distillTrialErrorLabelRes(errorCode: String?): Int = when (errorCode) {
    "trial_not_found" -> R.string.distill_trial_err_not_found
    "trial_revision_conflict" -> R.string.distill_trial_err_revision_conflict
    "trial_invalid_question", "trial_invalid_questions", "trial_invalid_mode" -> R.string.distill_trial_err_invalid_question
    "trial_builtin_global" -> R.string.distill_trial_err_builtin_global
    "trial_empty_sample" -> R.string.distill_trial_err_empty_sample
    "trial_no_changes" -> R.string.distill_trial_no_changes
    "trial_busy" -> R.string.distill_trial_err_busy
    "trial_note_mismatch" -> R.string.distill_trial_err_note_mismatch
    "trial_candidate_missing" -> R.string.distill_trial_err_candidate_missing
    "trial_candidate_mismatch" -> R.string.distill_trial_err_candidate_mismatch
    "trial_block_missing" -> R.string.distill_trial_err_block_missing
    "trial_version_missing" -> R.string.distill_trial_err_version_missing
    "trial_assistant_missing" -> R.string.distill_trial_err_assistant_missing
    "trial_preview_expired", "trial_model_changed" -> R.string.distill_trial_err_preview_expired
    "trial_piece_mismatch" -> R.string.distill_trial_err_piece_mismatch
    "trial_round_missing" -> R.string.distill_trial_err_round_missing
    "trial_invalid_candidate" -> R.string.distill_trial_err_candidate_missing
    "trial_empty_feedback" -> R.string.distill_trial_err_empty_feedback
    "trial_sample_order_invalid" -> R.string.distill_trial_err_sample_order
    DistillErrorCodes.STYLE_NOT_FOUND -> R.string.distill_trial_err_style_not_found
    DistillErrorCodes.UNCONFIRMED_RESULT -> R.string.distill_trial_err_unconfirmed
    null, "" -> R.string.distill_trial_err_generic
    else -> distillJobErrorLabelRes(errorCode)
}

internal fun extractTrialErrorCode(t: Throwable): String? =
    t.message?.trim()?.takeIf { it.isNotEmpty() }

internal fun DistillTrialTask.displayTitle(fallbackPrefix: String, index: Int): String =
    title.trim().ifEmpty { prompt.trim().lineSequence().firstOrNull()?.take(24).orEmpty() }
        .ifEmpty { "$fallbackPrefix ${index + 1}" }

internal fun DistillTrialRound.pieceForQuestion(questionId: String): DistillTrialPiece? =
    pieces.firstOrNull { it.questionId == questionId }

/**
 * Returns the originating round's ordinal when [piece] was carried forward from an earlier round,
 * or null if [piece] was newly generated in [currentRound].
 */
internal fun inheritedRoundOrdinal(
    group: DistillTrialGroup,
    currentRound: DistillTrialRound,
    piece: DistillTrialPiece,
): Int? {
    if (piece.roundId == currentRound.id) return null
    return group.rounds.firstOrNull { it.id == piece.roundId }?.ordinal
}

internal data class ResolvedTrialNoteSpan(
    val start: Int,
    val end: Int,
    val quote: String,
)

internal fun isValidTrialNoteSpan(rawText: String, start: Int, end: Int, quote: String): Boolean =
    quote.isNotEmpty() &&
        start in 0 until end &&
        end <= rawText.length &&
        DistillEditing.snapSurrogateOffset(rawText, start) == start &&
        DistillEditing.snapSurrogateOffset(rawText, end) == end &&
        rawText.substring(start, end) == quote

/**
 * Resolves an exact UTF-16 `[start, end)` span in [rawText] for a selected [quote].
 * Never degrades to `(0, 0)` and never guesses among duplicate occurrences when [hintOffset] is absent or unverified.
 */
internal fun resolveExactNoteSpan(
    rawText: String,
    quote: String,
    hintOffset: Int? = null,
): Pair<Int, Int>? {
    if (quote.isEmpty()) return null
    val candidates = mutableListOf<Int>()
    var idx = rawText.indexOf(quote, 0)
    while (idx >= 0) {
        candidates.add(idx)
        idx = rawText.indexOf(quote, idx + 1)
    }
    if (candidates.isEmpty()) return null
    val start = when {
        hintOffset != null && hintOffset in candidates -> hintOffset
        candidates.size == 1 -> candidates.single()
        else -> return null
    }
    val end = start + quote.length
    return if (isValidTrialNoteSpan(rawText, start, end, quote)) start to end else null
}

/**
 * Resolves the exact UTF-16 span of [selectedTexts] inside [rawText] using character anchors.
 * Handles cross-paragraph selections and repeated text; returns `null` if exact backtracking fails
 * so callers never silently degrade to a whole-piece note or expand the user's range.
 */
internal fun resolveSelectionNoteSpan(
    rawText: String,
    selectedTexts: List<AnnotatedString>,
): ResolvedTrialNoteSpan? {
    val nonEmpty = selectedTexts.filter { it.text.isNotEmpty() }
    if (nonEmpty.isEmpty()) return null

    val anchored = nonEmpty.map { it.anchoredSpan() }
    val allAnchoredValid = anchored.all { span ->
        span != null &&
            span.block == listOf(0) &&
            span.start >= 0 &&
            span.end <= rawText.length &&
            rawText.substring(span.start, span.end) == span.text
    }
    if (allAnchoredValid) {
        val sorted = anchored.filterNotNull().sortedBy { it.start }
        val gapsOnlyWhitespace = sorted.zipWithNext().all { (a, b) ->
            a.end <= b.start && rawText.substring(a.end, b.start).isBlank()
        }
        if (gapsOnlyWhitespace) {
            val rawStart = sorted.first().start
            val rawEnd = sorted.last().end
            if (rawStart in 0 until rawEnd && rawEnd <= rawText.length) {
                val rawSlice = rawText.substring(rawStart, rawEnd)
                val trimmed = rawSlice.trim()
                if (trimmed.isNotEmpty()) {
                    val lead = rawSlice.indexOf(trimmed)
                    val start = rawStart + lead
                    val end = start + trimmed.length
                    if (isValidTrialNoteSpan(rawText, start, end, trimmed)) {
                        return ResolvedTrialNoteSpan(start, end, trimmed)
                    }
                }
            }
        }
    }

    if (nonEmpty.size == 1) {
        val trimmed = nonEmpty.single().text.trim()
        val exact = resolveExactNoteSpan(rawText, trimmed, hintOffset = null) ?: return null
        return ResolvedTrialNoteSpan(exact.first, exact.second, trimmed)
    }

    // Multi-fragment unanchored fallback: only accept a single unambiguous exact match.
    val joinedSingle = nonEmpty.joinToString("\n") { it.text }.trim()
    val joinedDouble = nonEmpty.joinToString("\n\n") { it.text }.trim()
    val singleMatch = resolveExactNoteSpan(rawText, joinedSingle, hintOffset = null)
    val doubleMatch = if (joinedDouble != joinedSingle) {
        resolveExactNoteSpan(rawText, joinedDouble, hintOffset = null)
    } else null
    return when {
        singleMatch != null && doubleMatch == null -> ResolvedTrialNoteSpan(singleMatch.first, singleMatch.second, joinedSingle)
        doubleMatch != null && singleMatch == null -> ResolvedTrialNoteSpan(doubleMatch.first, doubleMatch.second, joinedDouble)
        else -> null
    }
}

internal fun DistillTrialNote.isValidIn(rawText: String): Boolean =
    start in 0..end &&
        end <= rawText.length &&
        rawText.substring(start, end) == quote

internal fun DistillTrialNote.isAnchoredHighlight(rawText: String): Boolean =
    quote.isNotEmpty() && start < end && isValidIn(rawText)

internal fun newTrialOperationId(): String = Uuid.random().toString()

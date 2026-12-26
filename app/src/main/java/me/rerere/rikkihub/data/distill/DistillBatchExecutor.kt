package me.rerere.rikkihub.data.distill

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.ai.provider.GenerationTrace
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.tavern.token.TokenCounter
import kotlin.uuid.Uuid

@Serializable
enum class DistillBatchStatus {
    @SerialName("pending")
    PENDING,

    @SerialName("running")
    RUNNING,

    @SerialName("done")
    DONE,

    @SerialName("failed")
    FAILED,

    /** Sent, but nobody knows whether the service finished it. Never sent again without asking. */
    @SerialName("unconfirmed")
    UNCONFIRMED,
}

/** One request of a book that is read in parts: level 0 reads text, higher levels condense earlier notes. */
@Entity(
    tableName = "distill_batch",
    foreignKeys = [
        ForeignKey(
            entity = DistillJobEntity::class,
            parentColumns = ["id"],
            childColumns = ["job_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["job_id", "level", "order_index"]), Index("output_blob_id")],
)
data class DistillBatchEntity(
    @PrimaryKey
    @ColumnInfo("id")
    val id: String,
    @ColumnInfo("job_id")
    val jobId: String,
    @ColumnInfo("level")
    val level: Int,
    @ColumnInfo("order_index")
    val orderIndex: Int,
    @ColumnInfo("text_file")
    val textFile: String? = null,
    /** Identifies the reading instructions and model, so only comparable results are reused. */
    @ColumnInfo("prompt_key", defaultValue = "''")
    val promptKey: String = "",
    @ColumnInfo("ranges_json", defaultValue = "'[]'")
    val rangesJson: String = "[]",
    @ColumnInfo("input_ids_json", defaultValue = "'[]'")
    val inputIdsJson: String = "[]",
    @ColumnInfo("first_title")
    val firstTitle: String,
    @ColumnInfo("last_title")
    val lastTitle: String,
    @ColumnInfo("char_length")
    val charLength: Int,
    @ColumnInfo("tokens")
    val tokens: Int,
    @ColumnInfo("status")
    val status: String = DistillBatchStatus.PENDING.name,
    @ColumnInfo("output_blob_id")
    val outputBlobId: String? = null,
    @ColumnInfo("output_tokens", defaultValue = "0")
    val outputTokens: Int = 0,
    @ColumnInfo("usage_json", defaultValue = "'{}'")
    val usageJson: String = "{}",
    @ColumnInfo("error_code")
    val errorCode: String? = null,
    @ColumnInfo("error_http_status")
    val errorHttpStatus: Int? = null,
    @ColumnInfo("updated_at")
    val updatedAt: Long,
)

internal fun DistillBatchPlan.toEntity(
    jobId: String,
    orderIndex: Int,
    textFile: String,
    promptKey: String,
    now: Long,
) = DistillBatchEntity(
    id = Uuid.random().toString(),
    jobId = jobId,
    level = 0,
    orderIndex = orderIndex,
    textFile = textFile,
    promptKey = promptKey,
    rangesJson = JsonInstant.encodeToString(ranges),
    firstTitle = firstTitle,
    lastTitle = lastTitle,
    charLength = charLength,
    tokens = tokens,
    updatedAt = now,
)

internal fun DistillBatchEntity.toPlan() = DistillBatchPlan(
    ranges = JsonInstant.decodeFromString(rangesJson),
    firstTitle = firstTitle,
    lastTitle = lastTitle,
    tokens = tokens,
)

internal val DistillBatchEntity.batchStatus: DistillBatchStatus get() = DistillBatchStatus.valueOf(status)

sealed interface DistillBatchResult {
    /** Everything is read; [notes] is what the final request works from. */
    data class Ready(val notes: String, val complete: Boolean) : DistillBatchResult

    data object Paused : DistillBatchResult

    data class Failed(
        val status: DistillJobStatus,
        val errorCode: String?,
        val errorHttpStatus: Int?,
    ) : DistillBatchResult
}

/** Sends the batches of one job in order and saves each result before the next request leaves. */
class DistillBatchExecutor(
    private val database: AppDatabase,
    private val store: DistillMaterialStore,
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder?,
    private val clock: () -> Long,
) {
    private val dao: DistillDao get() = database.distillDao()

    /**
     * @param noteTokens room for notes in one request; null when the model's window is unknown
     * @param useFinishedOnly goes straight to the final request with whatever is done
     * @param mayContinue false once the user paused; checked before every request
     * @param isCurrent false once a restore replaced the database this job belongs to
     */
    suspend fun run(
        jobId: String,
        target: DistillResolvedTarget,
        slots: List<DistillPromptSlot>,
        generalPrompt: String,
        supplement: String,
        noteTokens: Int?,
        useFinishedOnly: Boolean,
        mayContinue: () -> Boolean,
        isCurrent: () -> Boolean,
        onProgress: suspend () -> Unit,
    ): DistillBatchResult {
        val observe = DistillBatching.observationPrompt(slots, generalPrompt, supplement)
        if (!useFinishedOnly) {
            while (true) {
                val batches = dao.listBatches(jobId).filter { it.level == 0 }
                batches.firstOrNull { it.batchStatus == DistillBatchStatus.UNCONFIRMED }?.let { return it.failure() }
                val next = batches.firstOrNull { it.batchStatus != DistillBatchStatus.DONE } ?: break
                if (!mayContinue()) return DistillBatchResult.Paused
                val texts = store.readText(checkNotNull(next.textFile), next.toPlan().ranges)
                    ?: return DistillBatchResult.Failed(DistillJobStatus.FAILED, DistillErrorCodes.SOURCE_UNAVAILABLE, null)
                val finished = send(next, observe, texts.joinToString("\n\n") { it.trim('\n') }, target, isCurrent, onProgress)
                if (finished.batchStatus == DistillBatchStatus.DONE) continue
                if (!isCurrent()) return finished.failure()
                if (finished.errorCode !in TOO_LARGE || !splitBatch(finished)) return finished.failure()
                onProgress()
            }
        }
        val batches = dao.listBatches(jobId)
        val read = batches.filter { it.level == 0 && it.batchStatus == DistillBatchStatus.DONE }
        if (read.isEmpty()) {
            return DistillBatchResult.Failed(DistillJobStatus.FAILED, DistillErrorCodes.EMPTY_OUTPUT, null)
        }
        return condense(jobId, read, slots, target, noteTokens, mayContinue, isCurrent, onProgress)
            .let { if (it is DistillBatchResult.Ready) it.copy(complete = read.size == batches.count { row -> row.level == 0 }) else it }
    }

    private suspend fun condense(
        jobId: String,
        read: List<DistillBatchEntity>,
        slots: List<DistillPromptSlot>,
        target: DistillResolvedTarget,
        noteTokens: Int?,
        mayContinue: () -> Boolean,
        isCurrent: () -> Boolean,
        onProgress: suspend () -> Unit,
    ): DistillBatchResult {
        var notes = read
        var level = 1
        while (true) {
            val groups = DistillBatching.groupNotes(notes.map { it.outputTokens }, noteTokens) ?: break
            if (groups.size >= notes.size) break
            val condensed = ArrayList<DistillBatchEntity>()
            for ((index, group) in groups.withIndex()) {
                val inputs = notes.slice(group)
                val inputIds = JsonInstant.encodeToString(inputs.map { it.id })
                // A finished group from an earlier attempt is still valid when its inputs are the same.
                val known = dao.listBatches(jobId).firstOrNull { it.level == level && it.inputIdsJson == inputIds }
                if (known?.batchStatus == DistillBatchStatus.DONE) {
                    condensed.add(known)
                    continue
                }
                if (known?.batchStatus == DistillBatchStatus.UNCONFIRMED) return known.failure()
                if (!mayContinue()) return DistillBatchResult.Paused
                val row = known ?: DistillBatchEntity(
                    id = Uuid.random().toString(),
                    jobId = jobId,
                    level = level,
                    orderIndex = index,
                    inputIdsJson = inputIds,
                    firstTitle = inputs.first().firstTitle,
                    lastTitle = inputs.last().lastTitle,
                    charLength = inputs.sumOf { it.charLength },
                    tokens = inputs.sumOf { it.outputTokens },
                    updatedAt = clock(),
                ).also { dao.insertBatches(listOf(it)) }
                val finished = send(row, DistillBatching.condensePrompt(slots), join(inputs), target, isCurrent, onProgress)
                if (finished.batchStatus != DistillBatchStatus.DONE) return finished.failure()
                condensed.add(finished)
            }
            notes = condensed
            level++
        }
        return DistillBatchResult.Ready(join(notes), complete = true)
    }

    /** The row is marked as sent before the request leaves, so a killed process never repeats it silently. */
    private suspend fun send(
        batch: DistillBatchEntity,
        systemPrompt: String,
        input: String,
        target: DistillResolvedTarget,
        isCurrent: () -> Boolean,
        onProgress: suspend () -> Unit,
    ): DistillBatchEntity {
        val running = batch.copy(status = DistillBatchStatus.RUNNING.name, errorCode = null, errorHttpStatus = null, updatedAt = clock())
        dao.updateBatch(running)
        onProgress()
        val capture = DistillAttemptCapture()
        val trace = GenerationTrace(withoutPings = true, sendOnce = true)
        val result = try {
            val outcome = withContext(trace) {
                DistillGeneration.executeSingleAttempt(
                    target = target,
                    assembled = request(systemPrompt, input),
                    providerManager = providerManager,
                    usageRecorder = usageRecorder,
                    capture = capture,
                )
            }
            val complete = outcome.status == DistillJobStatus.COMPLETED && !outcome.receipt.isVerifiedIncomplete &&
                outcome.visibleText.isNotBlank()
            val answerLost = capture.error?.let { answerLost(it, outcome.errorCode, trace.exchange) } == true
            running.copy(
                status = when {
                    complete -> DistillBatchStatus.DONE
                    answerLost || outcome.status == DistillJobStatus.NEEDS_VERIFICATION -> DistillBatchStatus.UNCONFIRMED
                    else -> DistillBatchStatus.FAILED
                }.name,
                usageJson = JsonInstant.encodeToString(outcome.usage),
                errorCode = when {
                    complete -> null
                    outcome.receipt.status == DistillReceiptStatus.PARTIAL -> DistillErrorCodes.INPUT_PARTIAL
                    answerLost && trace.exchange.let { it != null && it.status == null } -> DistillErrorCodes.NETWORK_ERROR
                    else -> outcome.errorCode ?: DistillErrorCodes.OUTPUT_INCOMPLETE
                },
                errorHttpStatus = outcome.errorHttpStatus,
            ) to outcome.visibleText
        } catch (cancel: CancellationException) {
            // The user stopped it: what the service did with the request is unknown.
            withContext(NonCancellable) {
                if (isCurrent()) {
                    save(running.copy(status = DistillBatchStatus.UNCONFIRMED.name, usageJson = JsonInstant.encodeToString(capture.usage)), "")
                }
            }
            throw cancel
        } catch (error: Exception) {
            val classified = DistillGeneration.classifyError(
                error = error,
                transport = target.transport,
                notices = capture.notices,
                hasPartialText = capture.visibleText.isNotBlank(),
            )
            running.copy(
                status = (if (classified.isUnconfirmed) DistillBatchStatus.UNCONFIRMED else DistillBatchStatus.FAILED).name,
                usageJson = JsonInstant.encodeToString(capture.usage),
                errorCode = classified.errorCode,
                errorHttpStatus = classified.httpStatus,
            ) to ""
        }
        if (!isCurrent()) return result.first
        return save(result.first, result.second).also { onProgress() }
    }

    /** The request was delivered but its answer got lost, so the service may have done and charged the work. */
    private fun answerLost(error: Throwable, errorCode: String?, exchange: GenerationTrace.Exchange?): Boolean {
        if (generateSequence(error) { it.cause }.take(16).any { it is GenerationTrace.IncompleteStream }) return true
        if (exchange == null || !exchange.sent || exchange.failure == null) return false
        return when (exchange.status) {
            null -> true
            // An error the service reported inside its answer also ends the call, but that one is a real answer.
            in 200..299 -> errorCode == DistillErrorCodes.NETWORK_ERROR || errorCode == DistillErrorCodes.NETWORK_TIMEOUT
            else -> false
        }
    }

    private suspend fun save(batch: DistillBatchEntity, text: String): DistillBatchEntity = database.withTransaction {
        val saved = if (batch.batchStatus == DistillBatchStatus.DONE) {
            batch.copy(
                outputBlobId = DistillChunkCodec.writeBlob(dao, text),
                outputTokens = TokenCounter.count(text),
                updatedAt = clock(),
            )
        } else {
            batch.copy(updatedAt = clock())
        }
        dao.updateBatch(saved)
        saved
    }

    private suspend fun splitBatch(batch: DistillBatchEntity): Boolean {
        val textFile = checkNotNull(batch.textFile)
        val halves = DistillBatching.split(batch.toPlan(), dao.listSectionsOfText(textFile).map { it.section }) { range ->
            store.readText(textFile, listOf(range))?.single().orEmpty()
        } ?: return false
        database.withTransaction {
            val rows = dao.listBatches(batch.jobId).filter { it.level == 0 }
            val next = rows.flatMap { row ->
                if (row.id == batch.id) halves.map { it.toEntity(batch.jobId, 0, textFile, batch.promptKey, clock()) } else listOf(row)
            }
            dao.deleteBatch(batch.id)
            next.forEachIndexed { index, row ->
                val placed = row.copy(orderIndex = index)
                if (rows.any { it.id == row.id }) dao.updateBatch(placed) else dao.insertBatches(listOf(placed))
            }
        }
        return true
    }

    private suspend fun join(batches: List<DistillBatchEntity>): String = DistillBatching.joinNotes(
        batches.map { DistillBatching.rangeLabel(it.firstTitle, it.lastTitle) to DistillChunkCodec.readBlob(dao, it.outputBlobId) },
    )

    private fun request(systemPrompt: String, input: String): DistillAssembledPrompt {
        val user = UIMessage.user(input)
        return DistillAssembledPrompt(
            messages = listOf(UIMessage.system(systemPrompt), user),
            slots = emptyList(),
            sourceMessageId = user.id,
            sourcePartIndex = 0,
            sourceTextStart = 0,
            sourceText = input,
            systemPrompt = systemPrompt,
            userPrompt = input,
            isSampleSource = false,
            isPartialExtraction = false,
            isSelectionScope = true,
            templateId = "",
            templateName = "",
            tier = DistillTier.BRIEF,
        )
    }

    private fun DistillBatchEntity.failure() = DistillBatchResult.Failed(
        status = if (batchStatus == DistillBatchStatus.UNCONFIRMED) DistillJobStatus.NEEDS_VERIFICATION else DistillJobStatus.FAILED,
        errorCode = errorCode ?: DistillErrorCodes.UNCONFIRMED_RESULT,
        errorHttpStatus = errorHttpStatus,
    )

    companion object {
        /** Refusals that a smaller batch can cure. */
        val TOO_LARGE = setOf(
            DistillErrorCodes.INPUT_TOO_LARGE,
            DistillErrorCodes.CONTEXT_BUDGET_EXCEEDED,
            DistillErrorCodes.INPUT_PARTIAL,
        )
    }
}

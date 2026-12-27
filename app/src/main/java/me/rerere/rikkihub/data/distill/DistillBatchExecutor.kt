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

internal data class DistillBatchSourceMeta(
    val materialId: String,
    val title: String,
    val textFile: String,
    val sections: List<DistillMaterialSection>,
    val isSampled: Boolean = false,
)

internal data class DistillSynthesisBatchOutcome(
    val batch: DistillBatchEntity,
    val outcome: DistillGenerationOutcome? = null,
    val text: String = "",
    val canRetryNonStream: Boolean = false,
)

sealed interface DistillBatchResult {
    /** Everything is read; [notes] is what the final request works from. */
    data class Ready(val notes: String, val complete: Boolean) : DistillBatchResult

    data object Paused : DistillBatchResult

    data class Failed(
        val status: DistillJobStatus,
        val errorCode: String?,
        val errorHttpStatus: Int?,
        val canRetryNonStream: Boolean = false,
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
    ): DistillBatchResult = runGroup(
        jobId = jobId,
        groupId = DistillBatchPromptKey.DEFAULT_GROUP_ID,
        target = target,
        slots = slots,
        generalPrompt = generalPrompt,
        supplement = supplement,
        sourcesByMaterialId = emptyMap(),
        isMultiBook = false,
        noteTokens = noteTokens,
        useFinishedOnly = useFinishedOnly,
        mayContinue = mayContinue,
        isCurrent = isCurrent,
        onProgress = onProgress,
    )

    /**
     * Executes level-0 observations and higher-level note condensations strictly isolated to one
     * purpose group ([groupId]), reading each book's slices on demand and splitting oversized
     * batches using frozen `distill_job_source` sections instead of live shared-file lookups.
     */
    internal suspend fun runGroup(
        jobId: String,
        groupId: String,
        target: DistillResolvedTarget,
        slots: List<DistillPromptSlot>,
        generalPrompt: String,
        supplement: String,
        sourcesByMaterialId: Map<String, DistillBatchSourceMeta>,
        isMultiBook: Boolean,
        noteTokens: Int?,
        useFinishedOnly: Boolean,
        mayContinue: () -> Boolean,
        isCurrent: () -> Boolean,
        onProgress: suspend () -> Unit,
    ): DistillBatchResult {
        val frozenSectionsCache = HashMap<String, List<DistillMaterialSection>>()
        if (!useFinishedOnly) {
            while (true) {
                val batches = dao.listBatches(jobId).filter { it.level == 0 && batchGroupId(it) == groupId }
                batches.firstOrNull { it.batchStatus == DistillBatchStatus.UNCONFIRMED }?.let {
                    return it.failure(canRetryNonStream = target.transport == DistillTransportMode.API_STREAM)
                }
                val next = batches.firstOrNull { it.batchStatus != DistillBatchStatus.DONE } ?: break
                if (!mayContinue()) return DistillBatchResult.Paused
                val plan = next.toPlan()
                val textFile = checkNotNull(next.textFile)
                val texts = store.readText(textFile, plan.ranges)
                    ?: return DistillBatchResult.Failed(DistillJobStatus.FAILED, DistillErrorCodes.SOURCE_UNAVAILABLE, null)
                val matId = batchMaterialId(next)
                val meta = matId?.let { sourcesByMaterialId[it] }
                val sections = loadFrozenSections(jobId, matId, textFile, meta, frozenSectionsCache)
                val observePrompt = DistillBatching.observationPrompt(
                    slots = slots,
                    generalPrompt = generalPrompt,
                    supplement = supplement,
                    bookTitle = meta?.title,
                    isMultiBook = isMultiBook,
                    isSampled = meta?.isSampled == true,
                )
                val formattedInput = DistillBatching.formatBatchInput(
                    bookTitle = meta?.title.orEmpty(),
                    isMultiBook = isMultiBook,
                    isSampled = meta?.isSampled == true,
                    sections = sections,
                    segments = plan.ranges.zip(texts),
                )
                val sent = send(next, observePrompt, formattedInput, target, isCurrent, onProgress)
                if (sent.batch.batchStatus == DistillBatchStatus.DONE) continue
                if (!isCurrent()) return sent.batch.failure(sent.canRetryNonStream)
                if (sent.batch.errorCode !in TOO_LARGE || !splitBatch(sent.batch, sections, meta, isMultiBook)) {
                    return sent.batch.failure(sent.canRetryNonStream)
                }
                onProgress()
            }
        }
        val batches = dao.listBatches(jobId).filter { it.level == 0 && batchGroupId(it) == groupId }
        val read = batches.filter { it.batchStatus == DistillBatchStatus.DONE }
        if (read.isEmpty()) {
            return DistillBatchResult.Failed(DistillJobStatus.FAILED, DistillErrorCodes.EMPTY_OUTPUT, null)
        }
        return condense(jobId, groupId, read, slots, isMultiBook, target, noteTokens, mayContinue, isCurrent, onProgress)
            .let { if (it is DistillBatchResult.Ready) it.copy(complete = read.size == batches.size) else it }
    }

    /**
     * Executes and persists one isolated per-group synthesis request (`level == SYNTHESIS_LEVEL`)
     * so completed purpose groups survive retries without being re-sent.
     */
    internal suspend fun runSynthesisBatch(
        row: DistillBatchEntity,
        assembled: DistillAssembledPrompt,
        target: DistillResolvedTarget,
        isCurrent: () -> Boolean,
        onProgress: suspend () -> Unit,
    ): DistillSynthesisBatchOutcome = sendAssembled(row, assembled, target, isCurrent, onProgress)

    internal suspend fun consolidate(
        jobId: String,
        draft: String,
        count: Int,
        target: DistillResolvedTarget,
        isCurrent: () -> Boolean,
        onProgress: suspend () -> Unit,
    ): DistillSynthesisBatchOutcome {
        val prompt = """
            下面是同一部小说的文风提示词，${count}个类块由不同的研究者分别写成，彼此没有看过对方的结果。请将它们整理成一份前后一致的成品。

            同一种习惯在多处出现时，只保留在最合适的类块里，保留说得最准确的一处。两处说法互相矛盾时，以负责该项的类块为准。讲述者、视角与内心呈现归「叙述」，用词、句子与修辞归「行文」，对人与物的选取和落笔归「描写」，人物话语的呈现归「对白」，符号与分行归「格式」。

            除删去重复与矛盾之外，保留各类块原有的文字，不要补充新的特点，不要改写成统一的腔调，也不要添加使用场合与用量的说明。沿用原有的标题与顺序，直接输出整理后的全文。
        """.trimIndent()
        val row = DistillBatchEntity(
            id = Uuid.random().toString(),
            jobId = jobId,
            level = CONSOLIDATION_LEVEL,
            orderIndex = 0,
            promptKey = DistillBatchPromptKey.forSynthesis(
                DistillEntityCodec.sha256Hex(prompt),
                DistillBatchPromptKey.modelKey(target.model.id.toString(), target.selectionSnapshot.thinkingEffort),
                "consolidate",
            ).encode(),
            firstTitle = "统稿",
            lastTitle = "统稿",
            charLength = draft.length,
            tokens = TokenCounter.count(draft),
            updatedAt = clock(),
        )
        dao.insertBatches(listOf(row))
        return send(row, prompt, draft, target, isCurrent, onProgress)
    }

    private suspend fun condense(
        jobId: String,
        groupId: String,
        read: List<DistillBatchEntity>,
        slots: List<DistillPromptSlot>,
        isMultiBook: Boolean,
        target: DistillResolvedTarget,
        noteTokens: Int?,
        mayContinue: () -> Boolean,
        isCurrent: () -> Boolean,
        onProgress: suspend () -> Unit,
    ): DistillBatchResult {
        val condensePrompt = DistillBatching.condensePrompt(slots, isMultiBook = isMultiBook)
        val condensePromptKey = DistillBatchPromptKey.forCondense(
            instructionHash = DistillEntityCodec.sha256Hex("condense|${slots.joinToString(",") { it.blockId }}|$condensePrompt"),
            modelKey = DistillBatchPromptKey.modelKey(target.model.id.toString(), target.selectionSnapshot.thinkingEffort),
            groupId = groupId,
        ).encode()

        var notes = read
        var level = 1
        while (level < SYNTHESIS_LEVEL) {
            val groups = DistillBatching.groupNotes(notes.map { it.outputTokens }, noteTokens) ?: break
            if (groups.size >= notes.size) break
            val condensed = ArrayList<DistillBatchEntity>()
            val existingAtLevel = dao.listBatches(jobId).filter { it.level == level && batchGroupId(it) == groupId }
            for ((index, group) in groups.withIndex()) {
                val inputs = notes.slice(group)
                val inputIds = JsonInstant.encodeToString(inputs.map { it.id })
                // A finished group from an earlier attempt is still valid when its inputs are the same.
                val known = existingAtLevel.firstOrNull { it.inputIdsJson == inputIds }
                if (known?.batchStatus == DistillBatchStatus.DONE) {
                    condensed.add(known)
                    continue
                }
                if (known?.batchStatus == DistillBatchStatus.UNCONFIRMED) {
                    return known.failure(canRetryNonStream = target.transport == DistillTransportMode.API_STREAM)
                }
                if (!mayContinue()) return DistillBatchResult.Paused
                val row = known ?: DistillBatchEntity(
                    id = Uuid.random().toString(),
                    jobId = jobId,
                    level = level,
                    orderIndex = index,
                    promptKey = condensePromptKey,
                    inputIdsJson = inputIds,
                    firstTitle = inputs.first().firstTitle,
                    lastTitle = inputs.last().lastTitle,
                    charLength = inputs.sumOf { it.charLength },
                    tokens = inputs.sumOf { it.outputTokens },
                    updatedAt = clock(),
                ).also { dao.insertBatches(listOf(it)) }
                val sent = send(row, condensePrompt, join(inputs), target, isCurrent, onProgress)
                if (sent.batch.batchStatus != DistillBatchStatus.DONE) return sent.batch.failure(sent.canRetryNonStream)
                condensed.add(sent.batch)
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
    ): DistillSynthesisBatchOutcome = sendAssembled(batch, request(systemPrompt, input), target, isCurrent, onProgress)

    private suspend fun sendAssembled(
        batch: DistillBatchEntity,
        assembled: DistillAssembledPrompt,
        target: DistillResolvedTarget,
        isCurrent: () -> Boolean,
        onProgress: suspend () -> Unit,
    ): DistillSynthesisBatchOutcome {
        val running = batch.copy(status = DistillBatchStatus.RUNNING.name, errorCode = null, errorHttpStatus = null, updatedAt = clock())
        dao.updateBatch(running)
        onProgress()
        val capture = DistillAttemptCapture()
        val trace = GenerationTrace(withoutPings = true, sendOnce = true)
        var outcomeRef: DistillGenerationOutcome? = null
        var canRetryNonStream = false
        val result: Pair<DistillBatchEntity, String> = try {
            val outcome = withContext(trace) {
                DistillGeneration.executeSingleAttempt(
                    target = target,
                    assembled = assembled,
                    providerManager = providerManager,
                    usageRecorder = usageRecorder,
                    capture = capture,
                )
            }
            outcomeRef = outcome
            canRetryNonStream = outcome.canRetryNonStream
            val complete = outcome.status == DistillJobStatus.COMPLETED && !outcome.receipt.isVerifiedIncomplete &&
                outcome.visibleText.isNotBlank()
            val answerLost = capture.error?.let { DistillGeneration.isAnswerLost(it, outcome.errorCode, trace.exchange) } == true
            val isUnconfirmed = !complete && (answerLost || outcome.status == DistillJobStatus.NEEDS_VERIFICATION)
            if (isUnconfirmed && target.transport == DistillTransportMode.API_STREAM) {
                canRetryNonStream = true
            }
            running.copy(
                status = when {
                    complete -> DistillBatchStatus.DONE
                    isUnconfirmed -> DistillBatchStatus.UNCONFIRMED
                    else -> DistillBatchStatus.FAILED
                }.name,
                usageJson = JsonInstant.encodeToString(outcome.usage),
                errorCode = when {
                    complete -> null
                    outcome.receipt.status == DistillReceiptStatus.PARTIAL -> DistillErrorCodes.INPUT_PARTIAL
                    answerLost && trace.exchange.let { it != null && it.status == null } ->
                        outcome.errorCode ?: DistillErrorCodes.NETWORK_ERROR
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
                exchange = trace.exchange,
            )
            val lostAfterSend = DistillGeneration.isAnswerLost(error, classified.errorCode, trace.exchange)
            val isUnconfirmed = classified.isUnconfirmed || lostAfterSend
            canRetryNonStream = classified.canRetryNonStream || (isUnconfirmed && target.transport == DistillTransportMode.API_STREAM)
            running.copy(
                status = (if (isUnconfirmed) DistillBatchStatus.UNCONFIRMED else DistillBatchStatus.FAILED).name,
                usageJson = JsonInstant.encodeToString(capture.usage),
                errorCode = classified.errorCode,
                errorHttpStatus = classified.httpStatus,
            ) to ""
        }
        if (!isCurrent()) {
            return DistillSynthesisBatchOutcome(
                batch = result.first,
                outcome = outcomeRef,
                text = result.second,
                canRetryNonStream = canRetryNonStream,
            )
        }
        val saved = save(result.first, result.second).also { onProgress() }
        return DistillSynthesisBatchOutcome(
            batch = saved,
            outcome = outcomeRef,
            text = result.second,
            canRetryNonStream = canRetryNonStream,
        )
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

    private suspend fun splitBatch(
        batch: DistillBatchEntity,
        frozenSections: List<DistillMaterialSection>,
        meta: DistillBatchSourceMeta?,
        isMultiBook: Boolean,
    ): Boolean {
        val textFile = checkNotNull(batch.textFile)
        val halves = DistillBatching.split(batch.toPlan(), frozenSections) { range ->
            store.readText(textFile, listOf(range))?.single().orEmpty()
        } ?: return false
        val bookTitle = meta?.title.orEmpty()
        database.withTransaction {
            val rows = dao.listBatches(batch.jobId).filter { it.level == 0 && batchGroupId(it) == batchGroupId(batch) }
            val next = rows.flatMap { row ->
                if (row.id == batch.id) {
                    halves.map { half ->
                        half.copy(
                            firstTitle = DistillBatching.batchDisplayTitle(bookTitle, half.firstTitle, isMultiBook),
                            lastTitle = DistillBatching.batchDisplayTitle(bookTitle, half.lastTitle, isMultiBook),
                        ).toEntity(batch.jobId, 0, textFile, batch.promptKey, clock())
                    }
                } else {
                    listOf(row)
                }
            }
            dao.deleteBatch(batch.id)
            next.forEachIndexed { index, row ->
                val placed = row.copy(orderIndex = index)
                if (rows.any { it.id == row.id }) dao.updateBatch(placed) else dao.insertBatches(listOf(placed))
            }
        }
        return true
    }

    /**
     * Resolves chapter sections strictly from the job's frozen `distill_job_source` snapshot,
     * falling back to `listSectionsOfText` only for legacy DB65 jobs that predate `distill_job_source`.
     */
    private suspend fun loadFrozenSections(
        jobId: String,
        materialId: String?,
        textFile: String,
        meta: DistillBatchSourceMeta?,
        cache: MutableMap<String, List<DistillMaterialSection>>,
    ): List<DistillMaterialSection> {
        if (meta != null && meta.sections.isNotEmpty()) return meta.sections
        val cacheKey = materialId ?: textFile
        cache[cacheKey]?.let { return it }
        val frozenSource = when {
            materialId != null -> dao.getJobSource(jobId, materialId)
            else -> dao.listJobSources(jobId).firstOrNull { it.textFile == textFile }
        }
        val sections = if (frozenSource != null) {
            DistillEntityCodec.decodeMaterialSections(DistillChunkCodec.readBlob(dao, frozenSource.sectionsBlobId))
        } else {
            // Legacy DB65 jobs had no distill_job_source rows.
            dao.listSectionsOfText(textFile).map { it.section }
        }
        cache[cacheKey] = sections
        return sections
    }

    private fun batchGroupId(batch: DistillBatchEntity): String =
        DistillBatchPromptKey.parse(batch.promptKey).groupId

    private fun batchMaterialId(batch: DistillBatchEntity): String? =
        DistillBatchPromptKey.parse(batch.promptKey).materialId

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

    private fun DistillBatchEntity.failure(canRetryNonStream: Boolean = false) = DistillBatchResult.Failed(
        status = if (batchStatus == DistillBatchStatus.UNCONFIRMED) DistillJobStatus.NEEDS_VERIFICATION else DistillJobStatus.FAILED,
        errorCode = errorCode ?: DistillErrorCodes.UNCONFIRMED_RESULT,
        errorHttpStatus = errorHttpStatus,
        canRetryNonStream = canRetryNonStream || errorCode == DistillErrorCodes.STREAM_INCOMPATIBLE,
    )

    companion object {
        /** Dedicated batch level for isolated per-purpose-group synthesis outputs. */
        const val SYNTHESIS_LEVEL = 1_000
        const val CONSOLIDATION_LEVEL = SYNTHESIS_LEVEL + 1

        /** Refusals that a smaller batch can cure. Timeout/disconnect are never treated as TOO_LARGE. */
        val TOO_LARGE = setOf(
            DistillErrorCodes.INPUT_TOO_LARGE,
            DistillErrorCodes.CONTEXT_BUDGET_EXCEEDED,
            DistillErrorCodes.INPUT_PARTIAL,
        )
    }
}

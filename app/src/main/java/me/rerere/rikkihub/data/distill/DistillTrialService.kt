package me.rerere.rikkihub.data.distill

import android.content.Context
import androidx.room.withTransaction
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.serializer
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.ai.tavern.TavernRuntime
import me.rerere.rikkihub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.service.DistillForegroundService
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.utils.encodeBuffered
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

class DistillTrialService(
    private val context: Context,
    private val appScope: CoroutineScope,
    private val database: AppDatabase,
    private val repository: DistillRepository,
    private val settingsStore: SettingsStore,
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder?,
    runtime: TavernRuntime,
    templates: TemplateTransformer,
    engine: PebbleEngine,
) {
    private val requests = DistillTrialInputs(context, runtime, templates, engine)
    private val dao = database.distillDao()
    private val token = Uuid.random().toString()
    private val jobs = ConcurrentHashMap<String, Job>()

    @Serializable
    private data class Style(
        val revision: Long,
        val blocks: List<DistillBlock>,
        val format: DistillOutputFormat,
    ) {
        fun render() = DistillFormatRenderer.renderAssistantPreview(blocks.map { it.toFormatInput() }, format)
    }

    @Serializable
    private data class Plan(
        val style: Style,
        val pieces: Map<String, String>,
        val locked: List<String> = emptyList(),
        val adoptionBase: Style? = null,
    )

    @Serializable
    private data class Receipt(
        val fingerprint: String,
        val groupId: String = "",
        val generated: List<DistillTrialTask> = emptyList(),
        val reviewPlan: DistillTrialReviewPlan? = null,
    )

    private data class Prepared(
        val style: Style,
        val conditions: TrialConditions,
        val questions: List<TrialQuestion>,
        val candidateRevision: Long?,
        val adoptionBase: Style?,
        val temporarilyEnabled: List<String>,
    ) {
        fun preview(): DistillTrialPreview {
            val rendered = style.render()
            val inputs = questions.map { it.preview(rendered) }
            val hash = DistillEntityCodec.sha256Hex(JsonInstant.encodeToString(conditions) + JsonInstant.encodeToString(inputs))
            return DistillTrialPreview(conditions.model, inputs, hash, temporarilyEnabled)
        }
    }

    private data class Run(
        val group: DistillTrialGroupEntity,
        val generation: String,
        val adjustment: Adjustment? = null,
    )

    private data class Adjustment(
        val request: DistillTrialNext,
        val style: Style,
        val feedback: String,
        val editable: List<DistillBlock>,
        val target: DistillResolvedTarget,
    )

    private suspend inline fun <reified T> save(value: T): String =
        DistillChunkCodec.writeBlob(dao, JsonInstant.encodeBuffered(serializer<T>(), value))

    private suspend inline fun <reified T> read(id: String): T =
        JsonInstant.decodeFromString<T>(DistillChunkCodec.readBlob(dao, id))

    private inline fun <reified T> fingerprint(value: T): String =
        DistillEntityCodec.sha256Hex(JsonInstant.encodeBuffered(serializer<T>(), value))

    private suspend fun requireStyle(id: String): DistillStyleEntity =
        dao.getStyle(id)?.takeIf { it.deletedAt == null } ?: throw TrialFailure(DistillErrorCodes.STYLE_NOT_FOUND)

    private suspend fun requireGroup(id: String): DistillTrialGroupEntity {
        val group = dao.group(id) ?: throw TrialFailure("trial_not_found")
        requireStyle(group.styleId)
        return group
    }

    private suspend fun requirePiece(id: String): DistillTrialPieceEntity {
        val piece = dao.piece(id) ?: throw TrialFailure("trial_not_found")
        val round = dao.round(piece.roundId) ?: throw TrialFailure("trial_not_found")
        requireGroup(round.groupId)
        return piece
    }

    private fun checkRevision(expected: Long, current: Long) {
        if (expected != current) throw TrialFailure("trial_revision_conflict")
    }

    private val originals = listOf(
        "日常叙述" to "临打烊时，店主看见早晨来退过货的客人又站在门口。写到两个人第一次开口为止。",
        "人物形貌" to "车站的接站人第一次见到托他照顾的远房亲戚。写两人相认的经过。",
        "环境器物" to "一间多年无人居住的房子今天重新开门。有人进去找一件东西。",
        "心理活动" to "一个人收到了等了很久的录用通知，迟迟没有回复。",
        "连续动作" to "雨刚停，一个孩子的风筝挂在树上了。写他怎样取回风筝。",
        "双人交谈" to "两个多年未见的老同学在电梯里相遇，其中一个记错了对方的名字。",
        "多人交谈" to "三位合租者商量怎样处理客厅里多出来的一架钢琴。",
        "综合片段" to "摆渡人准备收工时，对岸亮起了约定的信号。写到这次渡河结束。",
    ).mapIndexed { index, (title, prompt) ->
        DistillTrialTask(id = "builtin-trial-${index + 1}", title = title, prompt = prompt, builtIn = true)
    }.associateBy { it.id }

    suspend fun library(styleId: String): DistillTrialLibrary = database.withTransaction {
        requireStyle(styleId)
        val tasks = originals.toMutableMap()
        dao.tasks(styleId).forEach { row -> tasks[row.id] = read<DistillTrialTask>(row.bodyBlobId) }
        DistillTrialLibrary(
            tasks = tasks.values.toList(),
            groups = dao.groups(styleId).map { it.summary() },
            samples = dao.samples(styleId).map { row ->
                read<DistillReadingSample>(row.bodyBlobId).copy(isDefault = row.isDefault, revision = row.revision)
            },
        )
    }

    suspend fun publicTasks(): List<DistillTrialTask> = database.withTransaction {
        val tasks = originals.toMutableMap()
        dao.tasks("").forEach { row ->
            if (row.styleId == null) tasks[row.id] = read<DistillTrialTask>(row.bodyBlobId)
        }
        tasks.values.toList()
    }

    private fun validateTask(task: DistillTrialTask) {
        if (task.id.isBlank() || task.prompt.isBlank() || task.mode !in setOf("free", "rewrite", "continue") ||
            (task.mode != "free" && task.material.isBlank())
        ) throw TrialFailure("trial_invalid_question")
    }

    suspend fun saveTask(task: DistillTrialTask): DistillTrialTask = database.withTransaction {
        validateTask(task)
        val existing = dao.task(task.id)
        checkRevision(task.revision, existing?.revision ?: 0)
        task.styleId?.let { requireStyle(it) }
        existing?.styleId?.let { requireStyle(it) }
        val builtIn = task.id in originals
        if (builtIn && task.styleId != null) throw TrialFailure("trial_builtin_global")
        val updated = task.copy(revision = task.revision + 1, builtIn = builtIn)
        dao.putTask(DistillTrialTaskEntity(task.id, task.styleId, save(updated), updated.revision, task.deleted))
        existing?.let { dao.deleteBlob(it.bodyBlobId) }
        updated
    }

    suspend fun resetTask(id: String, revision: Long): DistillTrialTask =
        saveTask((originals[id] ?: throw TrialFailure("trial_not_found")).copy(revision = revision))

    suspend fun saveSample(sample: DistillReadingSample): DistillReadingSample = database.withTransaction {
        requireStyle(sample.styleId)
        if (sample.id.isBlank() || sample.text.isBlank()) throw TrialFailure("trial_empty_sample")
        val existing = dao.sample(sample.id)
        if (existing != null && existing.styleId != sample.styleId) throw TrialFailure("trial_not_found")
        checkRevision(sample.revision, existing?.revision ?: 0)
        val others = dao.samples(sample.styleId).filter { it.id != sample.id && !it.deleted }
        val makeDefault = !sample.deleted && (sample.isDefault || others.none { it.isDefault })
        if (makeDefault) {
            others.filter { it.isDefault }.forEach { dao.putSample(it.copy(isDefault = false, revision = it.revision + 1)) }
        } else if (existing?.isDefault == true) {
            others.firstOrNull()?.let { dao.putSample(it.copy(isDefault = true, revision = it.revision + 1)) }
        }
        val updated = sample.copy(revision = sample.revision + 1, isDefault = makeDefault)
        dao.putSample(DistillReadingSampleEntity(
            sample.id, sample.styleId, save(updated), sample.orderIndex, makeDefault, updated.revision, sample.deleted,
        ))
        existing?.let { dao.deleteBlob(it.bodyBlobId) }
        updated
    }

    suspend fun swapSamples(request: DistillReadingSampleSwap): List<DistillReadingSample> = database.withTransaction {
        requireStyle(request.styleId)
        if (request.firstId.isBlank() || request.secondId.isBlank() || request.firstId == request.secondId) {
            throw TrialFailure("trial_sample_order_invalid")
        }
        val active = dao.samples(request.styleId).filterNot { it.deleted }
        val firstIndex = active.indexOfFirst { it.id == request.firstId }
        val secondIndex = active.indexOfFirst { it.id == request.secondId }
        if (firstIndex < 0 || secondIndex < 0) throw TrialFailure("trial_not_found")
        val first = active[firstIndex]
        val second = active[secondIndex]
        checkRevision(request.firstRevision, first.revision)
        checkRevision(request.secondRevision, second.revision)
        if (first.orderIndex > second.orderIndex) throw TrialFailure("trial_revision_conflict")
        if (first.orderIndex < second.orderIndex && secondIndex != firstIndex + 1) {
            throw TrialFailure("trial_revision_conflict")
        }
        suspend fun writeOrder(row: DistillReadingSampleEntity, nextOrder: Int) {
            val updated = read<DistillReadingSample>(row.bodyBlobId).copy(
                orderIndex = nextOrder,
                isDefault = row.isDefault,
                revision = row.revision + 1,
            )
            dao.putSample(row.copy(bodyBlobId = save(updated), orderIndex = nextOrder, revision = updated.revision))
            dao.deleteBlob(row.bodyBlobId)
        }
        if (first.orderIndex < second.orderIndex) {
            writeOrder(first, second.orderIndex)
            writeOrder(second, first.orderIndex)
        } else {
            val reordered = active.filterNot { it.id == first.id || it.id == second.id }.toMutableList()
            val insertAt = minOf(firstIndex, secondIndex)
            reordered.add(insertAt, second)
            reordered.add(insertAt + 1, first)
            reordered.forEachIndexed { index, row ->
                if (row.id == first.id || row.id == second.id || row.orderIndex != index) {
                    writeOrder(row, index)
                }
            }
        }
        dao.samples(request.styleId).map { row ->
            read<DistillReadingSample>(row.bodyBlobId).copy(
                orderIndex = row.orderIndex,
                isDefault = row.isDefault,
                revision = row.revision,
            )
        }
    }

    private suspend fun review(piece: DistillTrialPieceEntity): DistillTrialNotes {
        var overall = ""
        val notes = dao.notes(piece.id).mapNotNull { row ->
            if (row.noteId == "") {
                overall = DistillChunkCodec.readBlob(dao, row.payloadBlobId)
                null
            } else read<DistillTrialNote>(row.payloadBlobId)
        }
        return DistillTrialNotes(piece.id, piece.reviewRevision, notes, overall)
    }

    suspend fun saveNotes(review: DistillTrialNotes): DistillTrialNotes = database.withTransaction {
        val piece = requirePiece(review.pieceId)
        checkRevision(review.reviewRevision, piece.reviewRevision)
        if (piece.status == "running" || piece.status == "queued") throw TrialFailure("trial_busy")
        val text = DistillChunkCodec.readBlob(dao, piece.outputBlobId)
        val ids = hashSetOf<String>()
        for (note in review.notes) {
            if (note.id.isBlank() || !ids.add(note.id) || note.start !in 0..note.end || note.end > text.length ||
                DistillEditing.snapSurrogateOffset(text, note.start) != note.start ||
                DistillEditing.snapSurrogateOffset(text, note.end) != note.end ||
                text.substring(note.start, note.end) != note.quote
            ) throw TrialFailure("trial_note_mismatch")
        }
        val old = dao.notes(piece.id)
        dao.clearNotes(piece.id)
        old.forEach { dao.deleteBlob(it.payloadBlobId) }
        if (review.overall.isNotBlank()) {
            dao.addNote(DistillTrialNoteEntity(piece.id, "", DistillChunkCodec.writeBlob(dao, review.overall), -1))
        }
        review.notes.forEachIndexed { index, note ->
            dao.addNote(DistillTrialNoteEntity(piece.id, note.id, save(note), index))
        }
        val revision = piece.reviewRevision + 1
        dao.putPiece(piece.copy(reviewRevision = revision))
        review.copy(reviewRevision = revision)
    }

    private fun DistillTrialPieceEntity.toPiece() = DistillTrialPiece(
        id, questionId, roundId, status, errorCode, reviewRevision,
        JsonInstant.decodeFromString<DistillJobUsage>(usageJson),
        JsonInstant.decodeFromString<DistillInputReceipt>(receiptJson),
    )

    suspend fun piece(id: String): DistillTrialResult = database.withTransaction {
        val row = requirePiece(id)
        DistillTrialResult(row.toPiece(), DistillChunkCodec.readBlob(dao, row.outputBlobId), review(row))
    }

    suspend fun group(id: String): DistillTrialGroup = database.withTransaction {
        val group = requireGroup(id)
        val pieces = dao.pieces(id).associateBy { it.id }
        DistillTrialGroup(
            summary = group.summary(),
            model = read<TrialConditions>(group.conditionBlobId).model,
            questions = dao.questions(id).map { read<TrialQuestion>(it.inputBlobId).task },
            rounds = dao.rounds(id).map { round ->
                val plan = read<Plan>(round.planBlobId)
                DistillTrialRound(
                    round.id, round.ordinal, round.parentRoundId, plan.style.blocks, plan.locked,
                    plan.pieces.values.map { pieces.getValue(it).toPiece() }, round.candidateId,
                )
            },
            pendingCandidateId = group.candidateId,
            unconfirmedAdjustment = group.status == "unconfirmed" && dao.getWork(group.workId)?.kind == "trial_adjust",
            pendingReview = if (group.status == "review") {
                read<Receipt>(dao.getWork(group.workId)!!.payloadBlobId).reviewPlan
            } else null,
            adjustmentText = DistillChunkCodec.readBlob(dao, group.adjustmentBlobId),
        )
    }

    suspend fun snapshotCandidate(groupId: String, roundId: String): DistillCandidate = database.withTransaction {
        val group = requireGroup(groupId)
        val rounds = dao.rounds(groupId)
        val round = rounds.firstOrNull { it.id == roundId } ?: throw TrialFailure("trial_round_missing")
        val initial = read<Plan>(rounds.first().planBlobId)
        val plan = if (round.ordinal == 1) initial else read<Plan>(round.planBlobId)
        val initialBase = initial.adoptionBase ?: initial.style
        val originalText = initialBase.blocks.associate { it.id to it.content }
        val base = if (plan.style.blocks.all { it.content == originalText[it.id] }) {
            val current = repository.getStyleDetail(group.styleId, includeSourceText = false)
                ?: throw TrialFailure(DistillErrorCodes.STYLE_NOT_FOUND)
            Style(current.revision, current.blocks, current.outputFormat ?: initialBase.format)
        } else initialBase
        val original = base.blocks.associateBy { it.id }
        val items = plan.style.blocks.mapNotNull { block ->
            val before = original[block.id]
            if (before?.content == block.content) return@mapNotNull null
            DistillCandidateBlockItem(
                targetBlockId = before?.id, key = block.key, heading = block.title, content = block.content,
                baseContent = before?.content, baseBlockRevision = before?.revision,
            )
        }
        if (items.isEmpty()) throw TrialFailure("trial_no_changes")
        // The editable candidate may already have been discarded or changed since the trial.
        fun matches(candidate: DistillCandidate) = candidate.styleId == group.styleId &&
            candidate.status == DistillCandidateStatus.PENDING && candidate.baseBlocks == base.blocks &&
            candidate.items.size == items.size && candidate.items.zip(items).all { (saved, requested) ->
                !saved.discarded && saved.targetBlockId == requested.targetBlockId && saved.content == requested.content
            }
        round.candidateId?.let { repository.getCandidate(it) }?.takeIf(::matches)?.let { return@withTransaction it }
        var nextId = round.id
        while (true) {
            val previous = repository.getCandidate(nextId) ?: break
            if (matches(previous)) {
                return@withTransaction previous
            }
            nextId = Uuid.parseHex(DistillEntityCodec.sha256Hex("trial:$nextId").take(32)).toString()
        }
        repository.saveCandidate(DistillCandidate(
            id = nextId, styleId = group.styleId, baseStyleRevision = base.revision,
            baseBlocks = base.blocks, baseOutputFormat = base.format, items = items,
            rawText = plan.style.render().combinedText,
        ))
    }

    private suspend fun candidate(id: String, styleId: String) =
        repository.getCandidate(id)?.takeIf { it.styleId == styleId && it.status != DistillCandidateStatus.DISCARDED }
            ?: throw TrialFailure("trial_candidate_missing")

    private fun Style.overlay(candidate: DistillCandidate, locked: List<String> = emptyList()): Style {
        val changes = candidate.items.filter { !it.discarded && it.targetBlockId != null && it.targetBlockId !in locked }
            .groupBy { it.targetBlockId }
        if (changes.values.any { it.size > 1 } || changes.keys.any { id -> blocks.none { it.id == id } }) {
            throw TrialFailure("trial_block_missing")
        }
        return copy(blocks = blocks.map { block ->
            changes[block.id]?.single()?.let { block.copy(content = it.content) } ?: block
        })
    }

    private suspend fun prepare(request: DistillTrialStart): Prepared {
        if (request.operationId.isBlank() || request.questions.isEmpty() ||
            request.questions.distinctBy { it.id }.size != request.questions.size ||
            (request.candidateId != null && request.versionId != null)
        ) throw TrialFailure("trial_invalid_question")
        request.questions.forEach(::validateTask)
        val (style, candidateRevision, adoptionBase) = database.withTransaction {
            val current = repository.getStyleDetail(request.styleId, includeSourceText = false)
                ?: throw TrialFailure(DistillErrorCodes.STYLE_NOT_FOUND)
            checkRevision(request.styleRevision, current.revision)
            val format = current.outputFormat ?: current.templateSnapshot?.outputFormat ?: repository.getConfig().defaultOutputFormat
            when {
                request.versionId != null -> {
                    val version = repository.getVersionDetail(request.versionId)?.takeIf { it.summary.styleId == current.id }
                        ?: throw TrialFailure("trial_version_missing")
                    val snapshot = version.snapshot
                    Triple(
                        Style(current.revision, snapshot.blocks, snapshot.outputFormat ?: snapshot.templateSnapshot?.outputFormat ?: format),
                        null, Style(current.revision, current.blocks, format),
                    )
                }
                request.candidateId != null -> {
                    val candidate = candidate(request.candidateId, current.id)
                    val baseline = Style(
                        candidate.baseStyleRevision, candidate.baseBlocks.ifEmpty { current.blocks }, candidate.baseOutputFormat ?: format,
                    )
                    Triple(baseline.overlay(candidate), candidate.revision, baseline)
                }
                else -> Triple(Style(current.revision, current.blocks, format), null, null)
            }
        }
        val rendered = style.render()
        if (rendered.entries.isEmpty()) throw TrialFailure(DistillErrorCodes.NO_TARGET_BLOCKS)
        val settings = settingsStore.settingsFlow.value
        val assistant = request.assistantId?.let { id ->
            settings.assistants.firstOrNull { it.id.toString() == id } ?: throw TrialFailure("trial_assistant_missing")
        }
        val target = requests.target(
            settings, request.model, assistant,
            configDefault = if (assistant == null) repository.getConfig().defaultModel else null,
        )
        val questions = request.questions.map { task ->
            requests.question(settings, target, assistant, request, task, rendered)
        }
        val temporarilyEnabled = assistant?.promptPreset?.layout()?.entries.orEmpty().mapNotNull { entry ->
            val source = assistant?.distillEntrySources?.get(entry.identifier)
            if (entry.enabled != true && source?.styleId == request.styleId &&
                rendered.entries.any { it.blockId == source.blockId }
            ) entry.name ?: entry.identifier else null
        }
        return Prepared(style, requests.freeze(target, assistant), questions, candidateRevision, adoptionBase, temporarilyEnabled)
    }

    // A preview captures evaluated dates, random macros and the exact template output for this operation.
    private data class PreviewEntry(val fingerprint: String, val prepared: Prepared, val generation: String)
    private val previews = LinkedHashMap<String, PreviewEntry>()

    suspend fun preview(request: DistillTrialStart): DistillTrialPreview = withContext(Dispatchers.Default) {
        val generation = repository.currentRestoreGeneration()
        val prepared = prepare(request)
        val result = prepared.preview()
        val entry = PreviewEntry(fingerprint(request.copy(previewHash = null)), prepared, generation)
        synchronized(previews) {
            previews[request.operationId] = entry
            if (previews.size > 4) previews.remove(previews.keys.first())
        }
        result
    }

    private suspend fun replay(id: String, fingerprint: String, generation: String): Receipt? {
        val work = dao.getWork(id) ?: return null
        if (work.restoreGeneration != generation) throw TrialFailure(DistillErrorCodes.RESTORE_GENERATION_CHANGED)
        val receipt = read<Receipt>(work.payloadBlobId)
        if (receipt.fingerprint != fingerprint) throw TrialFailure(DistillErrorCodes.OPERATION_CONFLICT)
        return receipt
    }

    private suspend fun reserve(
        workId: String,
        styleId: String,
        kind: String,
        generation: String,
        receipt: Receipt,
    ) {
        if (generation != repository.currentRestoreGeneration()) throw TrialFailure(DistillErrorCodes.RESTORE_GENERATION_CHANGED)
        dao.upsertWork(DistillWorkEntity(
            id = workId, styleId = styleId, kind = kind, status = "running",
            payloadBlobId = save(receipt), updatedAt = System.currentTimeMillis(),
            processToken = token, restoreGeneration = generation,
        ))
    }

    suspend fun start(request: DistillTrialStart): DistillTrialSummary = withContext(Dispatchers.Default) {
        val generation = repository.currentRestoreGeneration()
        val workId = "trial:${request.operationId}"
        val fingerprint = fingerprint(request.copy(previewHash = null))
        database.withTransaction {
            replay(workId, fingerprint, generation)?.let { requireGroup(it.groupId).summary() }
        }?.let { return@withContext it }
        val prepared = if (request.previewHash == null) {
            prepare(request).also {
                if (it.temporarilyEnabled.isNotEmpty()) throw TrialFailure("trial_preview_expired")
            }
        } else {
            val preview = synchronized(previews) { previews[request.operationId] }
            if (preview == null || preview.generation != generation || preview.fingerprint != fingerprint ||
                preview.prepared.preview().previewHash != request.previewHash
            ) throw TrialFailure("trial_preview_expired")
            requests.resolve(settingsStore.settingsFlow.value, preview.prepared.conditions)
            preview.prepared
        }
        var run: Run? = null
        val summary = database.withTransaction {
            replay(workId, fingerprint, generation)?.let { return@withTransaction requireGroup(it.groupId).summary() }
            checkRevision(request.styleRevision, requireStyle(request.styleId).revision)
            request.candidateId?.let { checkRevision(prepared.candidateRevision!!, candidate(it, request.styleId).revision) }
            val first = request.questions.first()
            val group = DistillTrialGroupEntity(
                id = Uuid.random().toString(), styleId = request.styleId, title = first.title.ifBlank { first.prompt }.take(120),
                conditionBlobId = save(prepared.conditions), revision = 1, status = "running",
                workId = workId, updatedAt = System.currentTimeMillis(),
            )
            reserve(workId, request.styleId, "trial", generation, Receipt(fingerprint, group.id))
            dao.putGroup(group)
            prepared.questions.forEachIndexed { index, question ->
                dao.addQuestion(DistillTrialQuestionEntity(group.id, question.task.id, index, save(question)))
            }
            addRound(group.id, prepared.style, request.questions.map { it.id }, request.candidateId, adoptionBase = prepared.adoptionBase)
            run = Run(group, generation)
            group.summary()
        }
        synchronized(previews) { previews.remove(request.operationId) }
        run?.let(::launch)
        summary
    }

    private suspend fun addRound(
        groupId: String,
        style: Style,
        rewrite: List<String>,
        candidateId: String?,
        locked: List<String> = emptyList(),
        parent: DistillTrialRoundEntity? = null,
        adoptionBase: Style? = null,
    ) {
        val roundId = Uuid.random().toString()
        val ordinal = (dao.rounds(groupId).lastOrNull()?.ordinal ?: 0) + 1
        val pieceIds = parent?.let { read<Plan>(it.planBlobId).pieces.toMutableMap() } ?: linkedMapOf()
        rewrite.forEach { pieceIds[it] = Uuid.random().toString() }
        val plan = Plan(style, pieceIds, locked, adoptionBase)
        dao.addRound(DistillTrialRoundEntity(roundId, groupId, ordinal, parent?.id, save(plan), candidateId))
        for (questionId in rewrite) {
            dao.putPiece(DistillTrialPieceEntity(pieceIds.getValue(questionId), roundId, questionId, "queued"))
        }
    }

    private suspend fun feedback(request: DistillTrialNext, plan: Plan): String = buildString {
        val selected = mutableSetOf<String>()
        for (item in request.feedback) {
            if (!selected.add(item.pieceId) || item.pieceId !in plan.pieces.values) throw TrialFailure("trial_piece_mismatch")
            val piece = requirePiece(item.pieceId)
            checkRevision(item.reviewRevision, piece.reviewRevision)
            val review = review(piece)
            if (review.overall.isBlank() && review.notes.isEmpty()) continue
            val text = DistillChunkCodec.readBlob(dao, piece.outputBlobId)
            appendLine("第 ${selected.size} 篇的评价")
            if (review.overall.isNotBlank()) {
                appendLine("总评：${review.overall}")
                appendLine("试写正文：")
                appendLine(text)
            }
            for (note in review.notes) {
                val start = DistillEditing.snapSurrogateOffset(text, (note.start - 100).coerceAtLeast(0))
                val end = DistillEditing.snapSurrogateOffset(text, (note.end + 100).coerceAtMost(text.length), biasForward = true)
                appendLine("上下文：${text.substring(start, end)}")
                appendLine("选中文字：${note.quote}")
                if (note.keep) appendLine("作者希望保留这一处的写法。")
                appendLine("意见：${note.comment}")
            }
        }
    }

    suspend fun next(request: DistillTrialNext): DistillTrialSummary = withContext(Dispatchers.IO) {
        val generation = repository.currentRestoreGeneration()
        val workId = "trial:${request.operationId}"
        val fingerprint = fingerprint(request)
        var run: Run? = null
        val summary = database.withTransaction {
            replay(workId, fingerprint, generation)?.let { return@withTransaction requireGroup(it.groupId).summary() }
            val group = requireGroup(request.groupId)
            checkRevision(request.expectedGroupRevision, group.revision)
            if (group.status == "running") throw TrialFailure("trial_busy")
            val parent = dao.round(request.baseRoundId)?.takeIf { it.groupId == group.id }
                ?: throw TrialFailure("trial_round_missing")
            val plan = read<Plan>(parent.planBlobId)
            val rewrite = request.rewriteQuestionIds
            if (request.operationId.isBlank() || rewrite.isEmpty() || rewrite.distinct().size != rewrite.size ||
                rewrite.any { it !in plan.pieces } || request.lockedBlockIds.any { id -> plan.style.blocks.none { it.id == id } }
            ) throw TrialFailure("trial_invalid_question")
            if (request.candidateId != null && request.candidateId == group.candidateId) {
                val pending = read<Receipt>(dao.getWork(group.workId)!!.payloadBlobId).reviewPlan
                if (pending != null && pending != DistillTrialReviewPlan(parent.id, rewrite, request.lockedBlockIds)) {
                    throw TrialFailure("trial_candidate_mismatch")
                }
            }
            val uncertainAdjustment = request.adjust && group.status == "unconfirmed" && dao.getWork(group.workId)?.kind == "trial_adjust"
            if (!request.confirmResend && (uncertainAdjustment || rewrite.any { dao.piece(plan.pieces.getValue(it))?.status == "unconfirmed" })) {
                throw TrialFailure(DistillErrorCodes.UNCONFIRMED_RESULT)
            }
            val settings = settingsStore.settingsFlow.value
            val conditions = read<TrialConditions>(group.conditionBlobId)
            requests.resolve(settings, conditions)
            val adjustment = if (request.adjust) {
                if (request.candidateId != null) throw TrialFailure("trial_invalid_candidate")
                val editable = plan.style.blocks.filter { it.enabled && it.id !in request.lockedBlockIds && it.content.isNotBlank() }
                if (editable.isEmpty()) throw TrialFailure(DistillErrorCodes.NO_TARGET_BLOCKS)
                val feedback = feedback(request, plan)
                if (feedback.isBlank() && request.instruction.isBlank()) throw TrialFailure("trial_empty_feedback")
                Adjustment(request, plan.style, feedback, editable, requests.target(settings, request.model, configDefault = conditions.model))
            } else {
                val style = request.candidateId?.let {
                    val candidate = candidate(it, group.styleId)
                    if (candidate.baseBlocks.isNotEmpty() && candidate.baseBlocks != plan.style.blocks) {
                        throw TrialFailure("trial_candidate_mismatch")
                    }
                    plan.style.overlay(candidate, request.lockedBlockIds)
                } ?: plan.style
                addRound(group.id, style, rewrite, request.candidateId ?: parent.candidateId, request.lockedBlockIds, parent)
                null
            }
            val planForReview = if (request.adjust) {
                DistillTrialReviewPlan(parent.id, rewrite, request.lockedBlockIds)
            } else null
            reserve(
                workId, group.styleId, if (request.adjust) "trial_adjust" else "trial", generation,
                Receipt(fingerprint, group.id, reviewPlan = planForReview),
            )
            val next = group.copy(
                revision = group.revision + 1, status = "running", workId = workId, updatedAt = System.currentTimeMillis(),
                errorCode = null, candidateId = null, adjustmentBlobId = null,
            )
            dao.putGroup(next)
            group.adjustmentBlobId?.let { dao.deleteBlob(it) }
            run = Run(next, generation, adjustment)
            next.summary()
        }
        run?.let(::launch)
        summary
    }

    private fun launch(run: Run) {
        val id = run.group.workId
        val job = appScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            DistillForegroundService.acquire(context, id)
            try {
                if (run.adjustment == null || adjust(run, run.adjustment)) writePieces(run)
            } catch (cancel: CancellationException) {
                withContext(NonCancellable) { interrupt(run, DistillErrorCodes.PROCESS_INTERRUPTED) }
                throw cancel
            } catch (failure: Exception) {
                interrupt(run, (failure as? TrialFailure)?.code ?: DistillErrorCodes.UNKNOWN_ERROR)
            } finally {
                DistillForegroundService.release(context, id)
            }
        }
        jobs[id] = job
        job.invokeOnCompletion { jobs.remove(id, job) }
        job.start()
    }

    private suspend fun current(run: Run): DistillTrialGroupEntity? {
        if (repository.readRestoreGenerationOrNull() != run.generation) return null
        return dao.group(run.group.id)?.takeIf { it.status == "running" && it.workId == run.group.workId }
    }

    private suspend fun finish(group: DistillTrialGroupEntity, status: String, code: String? = null): DistillTrialSummary {
        val now = System.currentTimeMillis()
        val updated = group.copy(
            status = status, revision = group.revision + 1, updatedAt = now, errorCode = code,
        )
        dao.putGroup(updated)
        val work = dao.getWork(group.workId)!!
        dao.upsertWork(work.copy(status = status, processToken = "", updatedAt = now, seq = work.seq + 1))
        return updated.summary()
    }

    private suspend fun interrupt(run: Run, code: String) = database.withTransaction {
        val group = current(run) ?: return@withTransaction
        val uncertain = interruptPieces(dao, group.id, code) || dao.getWork(group.workId)?.kind == "trial_adjust"
        finish(group, if (uncertain) "unconfirmed" else "failed", code)
    }

    suspend fun stop(id: String): DistillTrialSummary {
        var workId: String? = null
        val summary = database.withTransaction {
            val group = requireGroup(id)
            if (group.status != "running") return@withTransaction group.summary()
            workId = group.workId
            val uncertain = interruptPieces(dao, id, DistillErrorCodes.STOPPED_BY_USER) ||
                dao.getWork(group.workId)?.kind == "trial_adjust"
            finish(group, if (uncertain) "unconfirmed" else "stopped", DistillErrorCodes.STOPPED_BY_USER)
        }
        workId?.let { jobs[it]?.cancel() }
        return summary
    }

    suspend fun reconcile() = database.withTransaction {
        freezeInterrupted(database, token)
    }

    private fun DistillGenerationOutcome.trialStatus() = when {
        canAutoApplyFirstExtract -> "completed"
        status == DistillJobStatus.NEEDS_VERIFICATION || errorCode == DistillErrorCodes.UNCONFIRMED_RESULT -> "unconfirmed"
        else -> "failed"
    }

    private suspend fun writePieces(run: Run) {
        val (plan, conditions, questions) = database.withTransaction {
            val group = current(run) ?: return@withTransaction null
            val round = dao.rounds(group.id).last()
            Triple(
                read<Plan>(round.planBlobId),
                read<TrialConditions>(group.conditionBlobId),
                dao.questions(group.id),
            )
        } ?: return
        val style = plan.style.render()
        for (question in questions) {
            val id = plan.pieces.getValue(question.questionId)
            val input = database.withTransaction {
                current(run) ?: return@withTransaction null
                requireStyle(run.group.styleId)
                val row = dao.piece(id)!!
                if (row.status != "queued") return@withTransaction null
                read<TrialQuestion>(question.inputBlobId)
            } ?: continue
            val target = requests.resolve(settingsStore.settingsFlow.value, conditions)
            val messages = input.input(style)
            val acquired = database.withTransaction {
                current(run) ?: return@withTransaction false
                val piece = dao.piece(id)!!
                if (piece.status != "queued") return@withTransaction false
                dao.putPiece(piece.copy(status = "running"))
                true
            }
            if (!acquired) return
            val result = DistillGeneration.executeMessages(target, messages, providerManager, usageRecorder)
            database.withTransaction {
                val group = current(run) ?: return@withTransaction
                val row = dao.piece(id)!!
                dao.putPiece(row.copy(
                    status = result.trialStatus(), errorCode = result.errorCode,
                    outputBlobId = DistillChunkCodec.writeBlob(dao, result.visibleText),
                    usageJson = JsonInstant.encodeToString(result.usage),
                    receiptJson = JsonInstant.encodeToString(result.receipt),
                ))
                dao.putGroup(group.copy(revision = group.revision + 1, updatedAt = System.currentTimeMillis()))
            }
        }
        database.withTransaction {
            val group = current(run) ?: return@withTransaction
            val pieces = plan.pieces.values.map { dao.piece(it)!! }
            val failed = pieces.firstOrNull { it.status == "unconfirmed" } ?: pieces.firstOrNull { it.status != "completed" }
            val status = when (failed?.status) {
                null -> "ready"
                "unconfirmed" -> "unconfirmed"
                else -> "failed"
            }
            finish(group, status, failed?.errorCode)
        }
    }

    private fun prompt(system: String, user: String): DistillGeneration.MessageInput {
        val message = UIMessage.user(user)
        return DistillGeneration.MessageInput(listOf(UIMessage.system(system), message), message.id, user)
    }

    private fun responseArray(text: String, key: String): List<JsonObject> {
        val result = DistillAdjustmentEngine.extractStructuredJson(text)
        val items = if (result is JsonObject) result[key] else result
        return (items as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
    }

    private fun JsonObject.text(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private suspend fun adjust(run: Run, adjustment: Adjustment): Boolean {
        val request = adjustment.request
        val system = """
            请依据作者的意见微调文风。仅改动有明确依据的笔法，保留原有的自然表述。
            原样保留锁定类块。不要把某一道题的情节、人物、私下评价或使用时机写进文风。
            只输出 JSON 对象 {"edits":[{"part":1,"text":"修改后的完整类块正文"}]}。编号采用下文的可改编号。没有变化的类块无需列出。
        """.trimIndent()
        val user = buildString {
            appendLine("可改类块")
            adjustment.editable.forEachIndexed { index, block -> appendLine("## ${index + 1}. ${block.title}\n${block.content}") }
            val locked = adjustment.style.blocks.filter { it.id in request.lockedBlockIds }
            if (locked.isNotEmpty()) {
                appendLine("锁定类块，仅供参考")
                locked.forEach { appendLine("## ${it.title}\n${it.content}") }
            }
            appendLine(adjustment.feedback)
            appendLine(request.instruction)
        }
        if (database.withTransaction { current(run) == null }) return false
        val result = DistillGeneration.executeMessages(adjustment.target, prompt(system, user), providerManager, usageRecorder)
        return database.withTransaction {
            val group = current(run) ?: return@withTransaction false
            val raw = DistillChunkCodec.writeBlob(dao, result.visibleText)
            val reviewed = group.copy(adjustmentBlobId = raw)
            if (!result.canAutoApplyFirstExtract) {
                finish(reviewed, result.trialStatus(), result.errorCode)
                return@withTransaction false
            }
            val edits = responseArray(result.visibleText, "edits")
            val byPart = edits.groupBy { (it["part"] as? JsonPrimitive)?.intOrNull }
            val items = adjustment.editable.mapIndexedNotNull { index, block ->
                val proposed = byPart[index + 1]?.singleOrNull()?.text("text") ?: return@mapIndexedNotNull null
                if (proposed.isBlank() || proposed == block.content) return@mapIndexedNotNull null
                DistillCandidateBlockItem(
                    targetBlockId = block.id, key = block.key, heading = block.title,
                    baseContent = block.content, baseBlockRevision = block.revision, content = proposed,
                )
            }
            if (items.isEmpty()) {
                finish(reviewed, "failed", "trial_no_changes")
                return@withTransaction false
            }
            val candidate = repository.saveCandidate(DistillCandidate(
                styleId = group.styleId, baseStyleRevision = adjustment.style.revision,
                baseBlocks = adjustment.style.blocks, baseOutputFormat = adjustment.style.format,
                items = items, rawText = result.visibleText,
                adjustmentMeta = DistillCandidateAdjustmentMeta(
                    workId = group.workId, instruction = request.instruction, lockedBlockIds = request.lockedBlockIds,
                    modelSelection = adjustment.target.selectionSnapshot, parsePartial = items.size != edits.size,
                ),
            ))
            val changedReviews = request.feedback.any { dao.piece(it.pieceId)?.reviewRevision != it.reviewRevision }
            if (request.reviewBeforeRewrite || changedReviews || items.size != edits.size) {
                finish(reviewed.copy(candidateId = candidate.id), "review")
                return@withTransaction false
            }
            val parent = dao.round(request.baseRoundId)!!
            val changed = adjustment.style.overlay(candidate, request.lockedBlockIds)
            addRound(group.id, changed, request.rewriteQuestionIds, candidate.id, request.lockedBlockIds, parent)
            val work = dao.getWork(group.workId)!!
            dao.upsertWork(work.copy(kind = "trial", seq = work.seq + 1, updatedAt = System.currentTimeMillis()))
            dao.putGroup(reviewed.copy(revision = group.revision + 1, updatedAt = System.currentTimeMillis()))
            true
        }
    }

    suspend fun generate(request: DistillTrialGenerate): List<DistillTrialTask> = withContext(Dispatchers.IO) {
        if (request.operationId.isBlank() || request.count < 1 || request.mode !in setOf("free", "rewrite", "continue")) {
            throw TrialFailure("trial_invalid_question")
        }
        val generation = repository.currentRestoreGeneration()
        val id = "trial-questions:${request.operationId}"
        val hash = fingerprint(request)
        val target = requests.target(settingsStore.settingsFlow.value, request.model, configDefault = repository.getConfig().defaultModel)
        val style = database.withTransaction {
            replay(id, hash, generation)?.let {
                if (it.generated.isEmpty()) throw TrialFailure(DistillErrorCodes.UNCONFIRMED_RESULT)
                return@withTransaction null
            }
            val current = repository.getStyleDetail(request.styleId, includeSourceText = false)
                ?: throw TrialFailure(DistillErrorCodes.STYLE_NOT_FOUND)
            val rendered = Style(current.revision, current.blocks, current.outputFormat ?: repository.getConfig().defaultOutputFormat)
            reserve(id, request.styleId, "trial_questions", generation, Receipt(hash))
            rendered.render().combinedText
        } ?: return@withContext database.withTransaction { replay(id, hash, generation)!!.generated }
        val form = when (request.mode) {
            "rewrite" -> "改写，另拟一份供改写的底稿放在 material 中"
            "continue" -> "续写，另拟一份前文放在 material 中"
            else -> "自由创作，material 留空"
        }
        val system = """
            请出 ${request.count} 道小说试写题，题型为$form。题干面向写作者，观察重点单独留给阅读者。
            只输出 JSON 对象 {"questions":[{"title":"题名","prompt":"题干","material":"底稿或前文","focus":"观察重点"}]}。
        """.trimIndent()
        DistillForegroundService.acquire(context, id)
        try {
            val result = DistillGeneration.executeMessages(
                target, prompt(system, "出题要求\n${request.instruction}\n\n参考文风\n$style"), providerManager, usageRecorder,
            )
            val tasks = if (result.canAutoApplyFirstExtract) responseArray(result.visibleText, "questions").mapNotNull { row ->
                val text = row.text("prompt")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val material = row.text("material").orEmpty()
                if (request.mode != "free" && material.isBlank()) return@mapNotNull null
                DistillTrialTask(
                    title = row.text("title").orEmpty(), prompt = text, mode = request.mode,
                    material = material, focus = row.text("focus").orEmpty(),
                )
            }.take(request.count) else emptyList()
            database.withTransaction {
                if (generation != repository.currentRestoreGeneration()) throw TrialFailure(DistillErrorCodes.RESTORE_GENERATION_CHANGED)
                val work = dao.getWork(id) ?: throw TrialFailure("trial_not_found")
                dao.upsertWork(work.copy(
                    payloadBlobId = save(Receipt(hash, generated = tasks)), processToken = "", seq = work.seq + 1,
                    updatedAt = System.currentTimeMillis(), status = if (tasks.isEmpty()) "failed" else "completed",
                ))
                dao.deleteBlob(work.payloadBlobId)
            }
            if (tasks.isEmpty()) throw TrialFailure(result.errorCode ?: "trial_invalid_questions")
            tasks
        } catch (failure: Exception) {
            withContext(NonCancellable) {
                database.withTransaction {
                    val work = dao.getWork(id) ?: return@withTransaction
                    if (work.processToken == token && work.status == "running" && work.restoreGeneration == generation) {
                        dao.upsertWork(work.copy(
                            status = "unconfirmed", processToken = "", seq = work.seq + 1,
                            updatedAt = System.currentTimeMillis(),
                        ))
                    }
                }
            }
            throw failure
        } finally {
            DistillForegroundService.release(context, id)
        }
    }

    companion object {
        private suspend fun interruptPieces(dao: DistillDao, id: String, code: String): Boolean {
            var uncertain = false
            for (piece in dao.pieces(id)) {
                val status = when (piece.status) {
                    "queued" -> "stopped"
                    "running" -> {
                        uncertain = true
                        "unconfirmed"
                    }
                    else -> continue
                }
                dao.putPiece(piece.copy(status = status, errorCode = code))
            }
            return uncertain
        }

        internal suspend fun freezeInterrupted(database: AppDatabase, keepToken: String? = null) {
            val dao = database.distillDao()
            val now = System.currentTimeMillis()
            for (group in dao.runningGroups()) {
                val work = dao.getWork(group.workId)
                if (keepToken != null && work?.processToken == keepToken) continue
                val code = DistillErrorCodes.PROCESS_INTERRUPTED
                val uncertain = interruptPieces(dao, group.id, code) || work?.kind == "trial_adjust"
                val status = if (uncertain) "unconfirmed" else "stopped"
                dao.putGroup(group.copy(status = status, revision = group.revision + 1, updatedAt = now, errorCode = code))
                if (work != null) dao.upsertWork(work.copy(status = status, seq = work.seq + 1, updatedAt = now, processToken = ""))
            }
            for (work in dao.listAllWorkByKind("trial_questions")) {
                if (work.status == "running" && work.processToken != keepToken) {
                    dao.upsertWork(work.copy(status = "unconfirmed", seq = work.seq + 1, updatedAt = now, processToken = ""))
                }
            }
        }
    }
}

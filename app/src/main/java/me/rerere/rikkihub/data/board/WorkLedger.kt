package me.rerere.rikkihub.data.board

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.rikkihub.data.model.PendingToolRef
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.entity.BoardStewardInboxEntity
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.ContextPolicy
import me.rerere.rikkihub.service.StepSlotMap
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.utils.JsonInstant
import java.io.OutputStream
import java.security.MessageDigest
import kotlin.uuid.Uuid

/** All transitions run under the Room writer. No callback to a model, file tool or network
 * request runs inside a transaction. A lease is valid for one execution segment only. */
class WorkLedger(private val db: AppDatabase) {
    private val dao = db.workDao()
    private val archive = WorkArchive(db)

    data class Spec(
        val conversationId: String,
        val anchor: String,
        val role: String,
        val input: String,
        val backend: String = "",
        val contextKey: String = "",
        val autoWake: Boolean = true,
        val independent: Boolean = false,
        val id: String = Uuid.random().toString(),
        val label: String = role,
        val payload: String = "",
    )

    fun observeChanges(): Flow<Unit> = db.invalidationTracker
        .createFlow("work_task", "work_delivery", "work_version", "work_operation", "work_attempt")
        .map { }

    fun observeActive() = dao.observeActive().distinctUntilChanged()
    fun observeOverview() = dao.observeOverview().distinctUntilChanged()
    suspend fun active() = dao.active()
    fun hasWork() = dao.hasWork().distinctUntilChanged()
    suspend fun get(id: String) = dao.get(id)
    suspend fun list(conversationId: String) = dao.list(conversationId)
    fun observe(conversationId: String) = dao.observe(conversationId).distinctUntilChanged()
    fun observeReady() = dao.observeReady().distinctUntilChanged()
    fun observeRecovery() = dao.observeRecovery().distinctUntilChanged()
    suspend fun pendingRecovery() = dao.recovery()

    @Serializable
    internal data class DeliveryEvidence(
        val eventId: String?,
        val versionId: String,
        val attempt: Int,
        val kind: String,
        val coverage: WorkCoverage,
        val retainedBytes: Long?,
        val totalBytes: Long,
        val sha256: String,
        val step: Int? = null,
        val source: String = "submission",
        private val intervals: List<Pair<Long, Long>> = emptyList(),
    ) {
        val ranges: List<LongRange> get() = intervals.map { (start, end) -> start until end }

        internal fun validCoverage(): Boolean = totalBytes >= 0L && when (coverage) {
            WorkCoverage.UNKNOWN -> retainedBytes == null
            WorkCoverage.FULL -> retainedBytes == totalBytes
            WorkCoverage.REFERENCE -> retainedBytes == 0L
            WorkCoverage.PARTIAL -> retainedBytes != null &&
                (retainedBytes in 0L until totalBytes || totalBytes == 0L && retainedBytes == 0L)
            WorkCoverage.UNAVAILABLE -> retainedBytes == null || retainedBytes == 0L
        }
    }

    @Serializable
    internal data class AgyDelivery(
        val request: String,
        val session: String,
        val connection: String,
        val events: Map<String, String?>,
        val items: List<DeliveryEvidence>,
        val settled: Boolean = false,
        val format: Int = 1,
    )

    private fun WorkOperation.deliveryProof(): AgyDelivery? {
        if (!internalRecord || name != "AGY_DELIVERY") return null
        return runCatching { JsonInstant.decodeFromString<AgyDelivery>(scope) }.getOrNull()
            ?.takeIf { it.format == 1 && it.items.all { item -> item.attempt == attempt && item.validCoverage() } }
    }

    internal data class OwnedDeliveryEvidence(
        val ownerTaskId: String,
        val evidence: DeliveryEvidence,
    )

    internal suspend fun deliveryEvidence(task: WorkTask): List<OwnedDeliveryEvidence> = db.withTransaction {
        val sent = dao.deliveries(task.id).filter { it.senderId == task.id }.groupBy { it.targetId }
        buildList {
            for (id in sent.keys + task.id) {
                for (record in dao.operations(id)) {
                    val delivery = record.deliveryProof() ?: continue
                    for (item in delivery.items) {
                        if (id == task.id || sent[id].orEmpty().any { event ->
                                event.id == item.eventId && (event.attempt == null || event.attempt == item.attempt)
                            }
                        ) add(OwnedDeliveryEvidence(id, item))
                    }
                }
            }
        }
    }

    @Serializable
    internal data class ExternalAction(
        val assistant: Uuid,
        val server: Uuid,
        val action: String,
        val grant: String,
    )

    @Serializable
    internal data class ToolEvidence(
        val stableId: String?,
        val action: String? = null,
        val target: String? = null,
        val question: String? = null,
        val preview: String? = null,
        val receipt: String? = null,
        val requestVersion: String? = null,
        val external: ExternalAction? = null,
        val repeatOf: String? = null,
    ) {
        val repeatable: Boolean get() = external != null || stableId in setOf(
            BuiltinToolIds.WORKSPACE_SHELL, BuiltinToolIds.BASH, BuiltinToolIds.WORKSPACE_EDIT_FILE,
            BuiltinToolIds.WORKSPACE_WRITE_FILE, "run_command", "edit_file", "write_file",
        )
    }

    @Serializable
    internal data class Concern(
        val id: String,
        val attempt: Int,
        val name: String,
        val code: String?,
        val at: Long,
        val contact: Boolean,
        val target: String?,
        val preview: String?,
        val canRepeat: Boolean,
        val kind: WorkKind? = null,
        val received: Boolean = false,
        val stableId: String? = null,
        val missingRequest: Boolean = false,
        @kotlinx.serialization.Transient val external: ExternalAction? = null,
    )

    @Serializable
    internal enum class RecoveryReason { CHAT, BRANCH, ROLE, DIRECTORY, MODEL, GRANT, HISTORY, LEGACY }

    @Serializable
    internal data class Review(
        val key: String,
        val issues: List<Concern>,
        val saved: List<WorkVersion>,
        val newTask: Boolean = false,
        val recipients: Map<String, String> = emptyMap(),
        val recordOnly: Boolean = false,
        val requireVersion: Boolean = false,
        val reason: RecoveryReason? = null,
        val request: String? = null,
        val excerpts: Map<String, String> = emptyMap(),
        val draftBytes: Long? = null,
    ) {
        fun canResume(task: WorkTask): Boolean =
            task.status == WorkStatus.INTERRUPTED && !recordOnly && !newTask && !requireVersion &&
                task.resumeStatus != WorkStatus.STOPPING
    }

    @Serializable
    internal enum class Resolution { HOLD, SKIP, ALREADY_DONE, REPEAT }

    @Serializable
    internal data class Decision(
        val operationId: String,
        val key: String,
        val choices: Map<String, Resolution>,
        val version: String? = null,
        val newTask: Boolean = false,
        val recipient: String? = null,
        val originalTask: String? = null,
        val receivedAt: Long? = null,
    )

    suspend fun excerpt(id: String, assignment: Boolean = false): String? {
        val version = dao.version(id) ?: return null
        val block = dao.block(version.sha256, 0)?.decodeToString() ?: return null
        val text = if (assignment && block.startsWith("{")) {
            val fields = runCatching { JsonInstant.parseToJsonElement(block) as? JsonObject }.getOrNull() ?: return null
            listOf("request", "prompt", "task", "description").firstNotNullOfOrNull { field ->
                (fields[field] as? JsonPrimitive)?.takeIf { it.isString }?.content
            } ?: return null
        } else block
        return text.take(240).dropLastWhile { it.isHighSurrogate() }
    }

    internal suspend fun repeatArguments(operation: WorkOperation): JsonObject? = db.withTransaction {
        val info = operation.evidence()?.takeIf { it.repeatable } ?: return@withTransaction null
        try {
            val id = info.requestVersion
            if (id != null) {
                val version = dao.version(id) ?: return@withTransaction null
                if (version.taskId != operation.taskId || version.kind != "TOOL_REQUEST" ||
                    version.sha256 != operation.parametersHash) return@withTransaction null
                return@withTransaction JsonInstant.parseToJsonElement(archive.text(id)) as? JsonObject
            }
            // Older versions may only retain the original tool batch. A preview, a matching
            // name, or a provider id alone cannot establish which action the user reviewed.
            val position = operation.operationId.callPosition(operation.attempt)
            val history = dao.history(operation.taskId, Int.MAX_VALUE)?.historyId
            if (history != null) {
                val messages = JsonInstant.decodeFromString<List<UIMessage>>(archive.text(history))
                for (message in messages) for ((index, part) in message.parts.withIndex()) {
                    if (part !is UIMessagePart.Tool || part.toolName != operation.name ||
                        "${message.id}:$index:${part.toolCallId}" != position) continue
                    val args = JsonInstant.parseToJsonElement(part.input) as? JsonObject
                    if (args != null && CliPrompts.hash(args.toString()) == operation.parametersHash) return@withTransaction args
                }
            }
            for (entry in dao.operations(operation.taskId)) {
                if (entry.attempt != operation.attempt || !entry.operationId.startsWith("decision/")) continue
                val version = dao.version(entry.scope) ?: continue
                if (version.taskId != operation.taskId || version.kind != "TOOL_APPROVAL" ||
                    entry.parametersHash != key(operation.operationId, version.sha256)) continue
                val approval = JsonInstant.parseToJsonElement(archive.text(version.id)) as? JsonObject ?: continue
                val after = (approval["after"] as? JsonPrimitive)?.content ?: continue
                val args = JsonInstant.parseToJsonElement(after) as? JsonObject ?: continue
                if (CliPrompts.hash(args.toString()) == operation.parametersHash) return@withTransaction args
            }
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Missing or corrupt evidence disallows only this particular replay.
            null
        }
    }

    private suspend fun reviewOf(task: WorkTask): Review {
        val records = dao.operations(task.id)
        val recordOnly = task.status !in setOf(WorkStatus.INTERRUPTED, WorkStatus.UNKNOWN)
        val decisions = records.filter { it.isReview }.map { JsonInstant.decodeFromString<Decision>(it.scope) }
        val held = decisions.flatMap { it.choices.entries }.associate { it.key to it.value }
            .filterValues { it == Resolution.HOLD }.keys
        val original = decisions.firstNotNullOfOrNull { it.originalTask }
        val unresolved = if (recordOnly) emptyList() else task.unresolvedOperations(records)
        val actions = if (original == null) records else records + dao.operations(original)
        val pending = actions.filter { it.operationId in held && it.stage == WorkStage.UNKNOWN }
        val events = dao.deliveries(task.id) + original?.let { dao.deliveries(it) }.orEmpty()
        val members = dao.list(task.conversationId)
        fun recipient(id: String?) = members.firstOrNull { it.id == id }?.label
        val issues = (unresolved + pending).distinctBy { it.operationId }.map { record ->
            val info = record.evidence()
            val question = info?.question?.let { dao.delivery(it) }?.takeIf { it.targetId == task.id }
            val contact = info?.stableId == "coordinate"
            val target = if (contact) recipient(question?.senderId ?: info.target ?: task.parentId) else info?.target
            val candidate = !recordOnly && info?.repeatable == true
            val available = candidate && repeatArguments(record) != null
            Concern(record.operationId, record.attempt, info?.action ?: record.name, record.error.workErrorCode(),
                record.updatedAt, contact, target, question?.versionId?.let { excerpt(it) } ?: info?.preview,
                available, stableId = info?.stableId, missingRequest = !recordOnly && !contact && !available,
                external = info?.external)
        } + events.filter {
            it.stage == WorkStage.UNKNOWN &&
                (it.id in held || !recordOnly && it.targetId == task.id && it.attempt == task.attempt)
        }.map {
            Concern(it.id, it.attempt ?: task.attempt, it.kind.name, it.error.workErrorCode(), it.updatedAt, true,
                recipient(it.senderId), it.versionId?.let { id -> excerpt(id) }, false, it.kind, it.receivedAt != null)
        }
        if (recordOnly) return Review(key(task.id, JsonInstant.encodeToString(issues)), issues, emptyList(), recordOnly = true)
        val related = members.filter { it.parentId == task.id || it.id in task.waitIds }
        val saved = related.mapNotNull { it.resultId?.let { id -> dao.version(id) } }
        val evidence = key(
            task.id, task.attempt.toString(), task.status.name, task.draftId, task.questionId, task.error,
            JsonInstant.encodeToString(issues), JsonInstant.encodeToString(saved.map { it.id }),
            JsonInstant.encodeToString(events.map { listOf(it.id, it.versionId, it.stage.name) }),
        )
        return Review(evidence, issues, saved)
    }

    internal suspend fun review(task: WorkTask): Review = db.withTransaction { reviewOf(task) }

    suspend fun deferred(): Set<String> = db.withTransaction {
        dao.deferrals().mapNotNullTo(mutableSetOf()) { record ->
            val task = dao.get(record.taskId) ?: return@mapNotNullTo null
            task.id.takeIf { record.parametersHash == reviewOf(task).key }
        }
    }
    fun observeDeferred(): Flow<Set<String>> = observeChanges().map { deferred() }.distinctUntilChanged()

    suspend fun defer(task: WorkTask, expected: String? = null): Boolean = db.withTransaction {
        val current = dao.get(task.id) ?: return@withTransaction false
        if (current.status !in setOf(WorkStatus.INTERRUPTED, WorkStatus.UNKNOWN) ||
            task.attempt != current.attempt || task.revision != current.revision) return@withTransaction false
        val evidence = reviewOf(current).key
        if (expected != null && expected != evidence) return@withTransaction false
        val note = WorkOperation(current.id, "defer", current.attempt, "DEFER", evidence, "",
            WorkStage.PROCESSED, System.currentTimeMillis())
        if (dao.operation(current.id, note.operationId) == null) dao.insert(note) else dao.update(note)
        true
    }

    internal suspend fun reviewed(task: WorkTask): Decision? =
        dao.operations(task.id).lastOrNull { it.isReview && it.name == "REVIEW" && it.attempt <= task.attempt }
            ?.let { JsonInstant.decodeFromString<Decision>(it.scope) }?.takeIf { it.receivedAt == null }

    internal suspend fun withheld(task: WorkTask, previous: String?): Set<String> {
        val own = dao.operations(task.id)
        val reviews = own.filter { it.isReview }
        if (reviews.isEmpty()) return emptySet()
        val actions = own.associateBy { it.operationId }
        val forwarded = previous?.let { dao.operations(it).associateBy { record -> record.operationId } }
        val held = mutableSetOf<String>()
        for (review in reviews) {
            val decision = JsonInstant.decodeFromString<Decision>(review.scope)
            val source = if (decision.newTask) forwarded.orEmpty() else actions
            for ((id, resolution) in decision.choices) {
                val original = source[id] ?: continue
                val position = original.operationId.callPosition(original.attempt)
                // A review belongs to this invocation. A second call with identical arguments
                // can have a different decision, even with an empty or reused provider call id.
                if (resolution == Resolution.REPEAT && review.attempt == task.attempt &&
                    original.stage == WorkStage.UNKNOWN && repeatArguments(original) != null) held.remove(position)
                else held.add(position)
            }
        }
        return held
    }

    internal suspend fun resolutionAccepted(task: WorkTask, decision: Decision): Boolean {
        val record = dao.operation(task.id, "review/${decision.operationId}") ?: return false
        return record.parametersHash == key(JsonInstant.encodeToString(decision), task.attempt.toString(), task.revision.toString())
    }

    internal suspend fun resolve(task: WorkTask, decision: Decision, replacement: Spec? = null): Boolean = db.withTransaction {
        val id = "review/${decision.operationId}"
        val digest = key(JsonInstant.encodeToString(decision), task.attempt.toString(), task.revision.toString())
        dao.operation(task.id, id)?.let { return@withTransaction it.parametersHash == digest }
        if (decision.originalTask != null || decision.receivedAt != null) return@withTransaction false
        val current = dao.get(task.id) ?: return@withTransaction false
        if (current.status !in setOf(WorkStatus.UNKNOWN, WorkStatus.INTERRUPTED)) {
            val remaining = reviewOf(current)
            if (decision.key != remaining.key || replacement != null || decision.newTask ||
                decision.version != null || decision.recipient != null || decision.choices.isEmpty() ||
                decision.choices.any { (op, resolution) ->
                    resolution == Resolution.REPEAT || remaining.issues.none { it.id == op }
                }
            ) return@withTransaction false
            dao.insert(WorkOperation(current.id, id, current.attempt, "REVIEW_NOTE", digest,
                JsonInstant.encodeToString(decision), WorkStage.PROCESSED, System.currentTimeMillis()))
            return@withTransaction true
        }
        if (current.attempt != task.attempt || current.revision != task.revision ||
            current.resumeStatus == WorkStatus.STOPPING || current.resumeStatus == WorkStatus.PAUSED ||
            current.questionId != null || (replacement != null) != decision.newTask
        ) return@withTransaction false
        val review = reviewOf(current)
        if (review.key != decision.key || decision.choices.any { (id, action) ->
                review.issues.none { it.id == id && (action != Resolution.REPEAT || it.canRepeat) }
            } ||
            decision.version != null && review.saved.none { it.id == decision.version }
        ) return@withTransaction false
        val now = System.currentTimeMillis()
        val owner = if (replacement != null) {
            val next = accept(replacement, decision.operationId, null, wait = false, start = false)
                ?: return@withTransaction false
            current.draftId?.let { draft ->
                val version = checkNotNull(dao.version(draft))
                val copyId = Uuid.random().toString()
                val retained = version.copy(id = copyId, documentId = copyId, taskId = next.id)
                dao.insert(retained)
                change(next.copy(draftId = retained.id))
            }
            change(current.copy(status = WorkStatus.STOPPED, resumeStatus = null, error = "CONTINUED_ELSEWHERE",
                waitIds = emptyList(), waitAny = false, lease = null, pauseRequested = false))
            dao.insert(WorkOperation(current.id, id, current.attempt, "REVIEW_TRANSFER", digest, next.id, WorkStage.PROCESSED, now))
            notifyWaiters(current)
            next
        } else {
            val selected = decision.version
            if (selected != null) for (event in dao.pending(current.id)) {
                if (event.kind != WorkKind.RESULT) continue
                if (event.versionId != selected) {
                    dao.update(event.copy(wake = false, error = "RESULT_NOT_SELECTED", updatedAt = now))
                } else if (event.error == "RESULT_NOT_SELECTED") {
                    dao.update(event.copy(error = null, updatedAt = now))
                }
            }
            for (event in inbox(current)) {
                if (event.stage == WorkStage.FAILED && event.sentAt == null && event.receivedAt == null &&
                    (selected == null || selected == event.versionId)) {
                    dao.update(event.copy(stage = WorkStage.PENDING, attempt = null, updatedAt = now,
                        coverage = WorkCoverage.UNKNOWN, error = null))
                }
            }
            change(current.copy(status = WorkStatus.QUEUED, lease = null, error = null, resumeStatus = null,
                waitIds = emptyList(), waitAny = false, pauseRequested = false))
        }
        val recorded = decision.copy(
            choices = review.issues.associate { it.id to (decision.choices[it.id] ?: Resolution.HOLD) },
            originalTask = current.id.takeIf { replacement != null },
        )
        dao.insert(WorkOperation(owner.id, id, owner.attempt + 1, "REVIEW", digest,
            JsonInstant.encodeToString(recorded), WorkStage.PROCESSED, now))
        true
    }

    suspend fun attempts(id: String) = dao.attempts(id)
    suspend fun operations(id: String) = dao.operations(id)
    internal suspend fun receipt(id: String, position: String) = dao.receipt(id, position)
    suspend fun deliveries(id: String) = dao.deliveries(id)
    suspend fun openQuestions(id: String) = dao.openQuestions(id)
    suspend fun delivery(id: String) = dao.delivery(id)
    suspend fun inbox(task: WorkTask) = dao.inbox(task.id, task.attempt)
    suspend fun input(task: WorkTask) = archive.text(task.inputId)
    internal suspend fun materialText(row: BoardStewardInboxEntity): String {
        val id = CompanionRoute.materialInput(row) ?: return row.text
        val task = checkNotNull(dao.get(row.id))
        val input = checkNotNull(dao.version(id))
        check(task.role == "companion" && task.conversationId == row.conversationId && task.inputId == id &&
            input.kind == "INPUT" && input.taskId == row.id && input.conversationId == row.conversationId)
        return archive.text(id)
    }
    suspend fun result(task: WorkTask) = task.resultId?.let { archive.text(it) }
    suspend fun text(versionId: String) = archive.text(versionId)
    suspend fun copyTo(versionId: String, output: OutputStream) = archive.copyTo(versionId, output)
    suspend fun version(versionId: String) = dao.version(versionId)
    internal fun observeDocument(id: String) = dao.observeDocument(id).distinctUntilChanged()
    suspend fun versions(conversationId: String? = null) = dao.documents(conversationId)
    internal suspend fun canContinue(conversationId: String, version: WorkVersion) =
        conversationId == version.conversationId || dao.accessible(conversationId, version.id)

    suspend fun files(taskId: String) = dao.files(taskId)
    fun observeVersions(conversationId: String? = null): Flow<List<WorkVersion>> =
        dao.observeDocuments(conversationId).distinctUntilChanged()

    /** Lookup material belongs to the sender. It never appears in documents or in a general-purpose inbox. */
    internal suspend fun saveLookup(owner: WorkTask, text: String): WorkVersion? {
        val staged = archive.stage(owner.conversationId, owner.id, "工作区查找结果", text)
        return db.withTransaction {
            if (running(owner) == null) {
                archive.discard(staged)
                null
            } else archive.publish(staged, "WORKSPACE_LOOKUP")
        }
    }

    suspend fun save(
        conversationId: String,
        label: String,
        text: String,
        previousId: String? = null,
        taskId: String? = null,
        owner: WorkTask? = null,
        requireCurrent: Boolean = false,
        libraryOnly: Boolean = false,
    ): WorkVersion {
        val staged = archive.stage(conversationId, owner?.id ?: taskId, label, text)
        val published = db.withTransaction {
            if (owner != null) {
                val active = dao.get(owner.id)
                if (active == null || active.conversationId != conversationId ||
                    active.status !in listOf(WorkStatus.RUNNING, WorkStatus.STOPPING) ||
                    active.attempt != owner.attempt || active.lease != owner.lease
                ) {
                    archive.discard(staged)
                    return@withTransaction null
                }
            }
            if (requireCurrent && previousId != null) {
                val previous = dao.version(previousId)
                if (previous == null || previous.version != dao.latest(previous.documentId)) {
                    archive.discard(staged)
                    return@withTransaction null
                }
            }
            archive.publish(staged, if (libraryOnly) "VAULT" else "DOCUMENT", previousId)
        }
        return checkNotNull(published) { "任务已结束或被替换，未关联文件版本。" }
    }

    internal suspend fun snapshot(
        entryId: String, versionId: String, digest: String, name: String, text: String,
    ): WorkVersion {
        val id = java.util.UUID.nameUUIDFromBytes("vault/$entryId/$versionId/$digest".toByteArray()).toString()
        val fingerprint = WorkArchive.fingerprint(text)
        check(fingerprint.first == digest)
        return db.withTransaction {
            val existing = dao.version(id)
            if (existing != null) {
                check(existing.kind in setOf("DOCUMENT", "VAULT") && existing.sha256 == digest && existing.bytes == fingerprint.second)
                existing
            } else {
                val staged = archive.stage("", null, name, text, fingerprint, id)
                archive.publish(staged, "VAULT")
            }
        }
    }

    internal suspend fun referencedVersions() = dao.referencedVersions().toSet()

    internal suspend fun pruneSnapshots(live: Map<String, Pair<String, Long>>) = db.withTransaction {
        for (version in dao.librarySnapshots()) {
            if (live[version.id] != (version.sha256 to version.bytes)) archive.discard(version)
        }
    }

    internal suspend fun discardSnapshot(work: WorkVersion) = db.withTransaction {
        if (dao.version(work.id) == work && work.kind == "VAULT") archive.discard(work)
    }

    @Serializable
    internal data class Recipient(val assistantId: String, val generation: Long, val revision: Long) {
        constructor(chat: Conversation) : this(chat.assistantId.toString(), chat.generation, chat.revision)
    }

    internal suspend fun reference(
        conversationId: String,
        versionId: String,
        recipient: Recipient,
        dispatch: Spec? = null,
        operationId: String? = null,
    ): Boolean = db.withTransaction {
        val chat = db.conversationDao().getLightConversationsByIds(listOf(conversationId)).singleOrNull()
            ?: return@withTransaction false
        if (recipient != Recipient(chat.assistantId, chat.generation, chat.revision)) return@withTransaction false
        val version = dao.version(versionId) ?: return@withTransaction false
        if (version.kind != "DOCUMENT" && version.kind != "VAULT") return@withTransaction false
        if (dispatch != null && accept(dispatch, checkNotNull(operationId), parent = null, wait = false, start = false) == null) {
            return@withTransaction false
        }
        // A private library snapshot only becomes a chat document when the reference actually commits.
        if (version.kind == "VAULT") check(dao.update(version.copy(kind = "DOCUMENT")) == 1)
        if (version.conversationId != conversationId) dao.insert(WorkReference(conversationId, versionId))
        true
    }

    internal suspend fun redirect(
        task: WorkTask, recipient: Recipient, dispatch: Spec, operation: String,
    ): Boolean = db.withTransaction {
        val current = dao.get(task.id) ?: return@withTransaction false
        val redirectKey = key("redirect", operation)
        val destination = key(dispatch.conversationId, dispatch.role, dispatch.anchor, task.attempt.toString(), task.revision.toString())
        dao.operation(task.id, redirectKey)?.let { return@withTransaction it.parametersHash == destination }
        if (task.revision != current.revision || current.attempt != task.attempt) return@withTransaction false
        val batch = inbox(current)
        if (current.diagnose(batch + dao.pending(task.id), dao.operations(task.id))?.next != WorkDiagnosis.Next.REDIRECT) return@withTransaction false
        val chat = db.conversationDao().getLightConversationsByIds(listOf(dispatch.conversationId)).singleOrNull()
            ?: return@withTransaction false
        if (recipient != Recipient(chat.assistantId, chat.generation, chat.revision)) return@withTransaction false
        val receiver = accept(dispatch, operation, parent = null, wait = false, start = false)
            ?: return@withTransaction false
        current.draftId?.let { id ->
            val draft = checkNotNull(dao.version(id))
            archive.publish(draft.copy(taskId = null), "DOCUMENT")
            if (draft.conversationId != receiver.conversationId) dao.insert(WorkReference(receiver.conversationId, id))
        }
        for (event in batch + dao.pending(task.id)) {
            if (event.sentAt != null || event.receivedAt != null || event.stage !in setOf(WorkStage.PENDING, WorkStage.FAILED)) continue
            if (receiver.conversationId != current.conversationId && event.versionId != null) {
                val version = dao.version(event.versionId)
                if (version?.kind == "DOCUMENT") dao.insert(WorkReference(receiver.conversationId, version.id))
            }
            dao.update(event.copy(targetId = receiver.id, stage = WorkStage.PENDING, attempt = null,
                goalRevision = receiver.goalRevision, error = null, coverage = WorkCoverage.UNKNOWN,
                updatedAt = System.currentTimeMillis()))
        }
        // A child keeps its original task and lease. The recipient inherits only unfulfilled waits.
        val waiting = current.waitIds.filter { id ->
            val member = dao.get(id) ?: return@filter false
            dao.delivery(resultKey(member, current)) == null
        }
        val remaining = if (current.waitAny && waiting.size < current.waitIds.size) emptyList() else waiting
        if (remaining.isNotEmpty() || current.questionId != null) {
            change(receiver.copy(waitIds = remaining, waitAny = current.waitAny && remaining.isNotEmpty(),
                questionId = current.questionId))
        }
        change(current.copy(status = WorkStatus.STOPPED, draftId = null, resultId = current.draftId,
            error = null, waitIds = emptyList(), waitAny = false, questionId = null))
        dao.insert(WorkOperation(task.id, redirectKey, task.attempt, "REDIRECT", destination, receiver.id,
            WorkStage.PROCESSED, System.currentTimeMillis()))
        true
    }

    suspend fun forgetConversation(id: String, deleteVersions: Boolean = false) =
        archive.forget(id, deleteVersions)

    companion object {
        internal fun key(vararg fields: String?): String =
            MessageDigest.getInstance("SHA-256").digest(JsonInstant.encodeToString(fields.toList()).toByteArray()).toHexString()
    }

    private suspend fun change(task: WorkTask): WorkTask {
        val next = task.copy(revision = task.revision + 1, updatedAt = System.currentTimeMillis())
        dao.update(next)
        return next
    }

    private suspend fun running(task: WorkTask): WorkTask? = dao.get(task.id)?.takeIf {
        it.status == WorkStatus.RUNNING && it.lease == task.lease && it.attempt == task.attempt
    }

    internal suspend fun canExecute(task: WorkTask): Boolean = running(task)?.pauseRequested == false

    internal suspend fun canPauseAfterApproval(task: WorkTask): Boolean = db.withTransaction {
        val active = running(task) ?: return@withTransaction false
        active.pauseRequested && active.waitIds.isEmpty() && active.questionId == null &&
            active.unresolvedOperations(dao.operations(task.id)).isEmpty()
    }

    internal suspend fun canStartRequest(task: WorkTask): Boolean = db.withTransaction {
        val active = running(task) ?: return@withTransaction false
        if (!active.pauseRequested) return@withTransaction true
        val batch = inbox(active)
        val recorded = dao.operation(task.id, deliveryKey(task))?.deliveryProof()
        when {
            active.unresolvedOperations(dao.operations(task.id)).isNotEmpty() -> freeze(active, "CANCEL_UNCONFIRMED")
            recorded?.settled == false -> deliveryFailed(task, "DELIVERY_UNCONFIRMED", unknown = true)
            batch.isEmpty() && (active.waitIds.isNotEmpty() || active.questionId != null) -> rest(active)
            recorded == null && batch.all { it.stage == WorkStage.CLAIMED } -> returnUnsent(active, batch)
            settleInbox(active) -> rest(active)
        }
        false
    }

    suspend fun enqueue(
        spec: Spec,
        operationId: String,
        parent: WorkTask? = null,
        wait: Boolean = false,
        inbox: BoardStewardInboxEntity? = null,
    ): WorkTask = checkNotNull(accept(spec, operationId, parent, wait, start = false, inbox = inbox))

    suspend fun enqueueStarted(spec: Spec, operationId: String): WorkTask? =
        accept(spec, operationId, parent = null, wait = false, start = true)

    private suspend fun accept(
        spec: Spec,
        operationId: String,
        parent: WorkTask?,
        wait: Boolean,
        start: Boolean,
        inbox: BoardStewardInboxEntity? = null,
    ): WorkTask? {
        if (inbox != null) {
            require(spec.id == inbox.id && spec.conversationId == inbox.conversationId &&
                spec.role == "companion" && spec.input == inbox.text && parent == null)
        }
        val operationKey = key(parent?.id, operationId)
        val fingerprint = WorkArchive.fingerprint(spec.input)
        val requestHash = key(
            spec.anchor, spec.role, spec.label, spec.backend, spec.payload, spec.contextKey, fingerprint.first,
            spec.independent.toString(), spec.autoWake.toString(), wait.toString(),
        )
        dao.find(spec.conversationId, operationKey)?.let {
            require(it.requestHash == requestHash) { "Operation already accepted with different parameters" }
            return if (start) null else it
        }
        val staged = archive.stage(spec.conversationId, spec.id, spec.label, spec.input, fingerprint)
        return try {
            db.withTransaction {
                dao.find(spec.conversationId, operationKey)?.let {
                    archive.discard(staged)
                    return@withTransaction if (start || it.requestHash != requestHash) null else it
                }
                val owner = parent?.let { running(it) }
                if (parent != null && (owner == null || owner.pauseRequested || spec.conversationId != owner.conversationId)) {
                    archive.discard(staged)
                    return@withTransaction null
                }
                val task = WorkTask(
                    id = spec.id, conversationId = spec.conversationId, operationKey = operationKey, requestHash = requestHash,
                    anchor = spec.anchor, role = spec.role, label = spec.label, backend = spec.backend,
                    contextKey = spec.contextKey, payload = spec.payload, autoWake = spec.autoWake,
                    independent = spec.independent, parentId = owner?.id, controlParentId = owner?.id,
                    inputId = archive.publish(staged, "INPUT").id, createdAt = System.currentTimeMillis(),
                )
                dao.insert(task)
                if (inbox != null) {
                    val compact = inbox.source == CompanionEngine.Source.DIRECT_ROUTE.name &&
                        inbox.text.length > CompanionRoute.INBOX_PREVIEW_CHARS
                    val row = if (compact) inbox.copy(
                        text = inbox.text.take(CompanionRoute.INBOX_PREVIEW_CHARS).dropLastWhile { it.isHighSurrogate() },
                        target = CompanionRoute.withMaterialInput(checkNotNull(inbox.target), task.inputId),
                    ) else inbox
                    db.boardStewardDao().insertInbox(row)
                }
                if (owner != null) {
                    if (wait) change(owner.copy(waitIds = owner.waitIds + task.id))
                    localReceipt(owner, operationId, task.id)
                }
                if (start) startSegment(task) else task
            }
        } catch (error: Throwable) {
            archive.abandon(staged, error)
            throw error
        }
    }

    suspend fun claim(id: String, expectedAttempt: Int? = null, expectedRevision: Long? = null): WorkTask? = db.withTransaction {
        val task = dao.get(id)?.takeIf {
            it.status == WorkStatus.QUEUED && !it.pauseRequested &&
                (expectedAttempt == null || it.attempt == expectedAttempt) &&
                (expectedRevision == null || it.revision == expectedRevision)
        } ?: return@withTransaction null
        val active = startSegment(task)
        val operations = dao.operations(task.id)
        val unconsumedReview = operations.lastOrNull {
            it.isReview && it.name == "REVIEW" && it.attempt <= active.attempt &&
                JsonInstant.decodeFromString<Decision>(it.scope).receivedAt == null
        }
        if (operations.any { it.attempt == task.attempt && it.savedDecision } ||
            operations.any { it.internalRecord && it.attempt == active.attempt && it.name == "RESUME_TEXT" } ||
            !task.backend.startsWith("AGY") && operations.any { it.attempt == task.attempt && it.expiredCall } &&
            unconsumedReview == null &&
            operations.none { it.attempt == active.attempt && it.isReview }) return@withTransaction active
        for (event in dao.pending(task.id)) {
            if (event.kind == WorkKind.RESULT && event.error == "RESULT_NOT_SELECTED") continue
            dao.update(event.copy(stage = WorkStage.CLAIMED, attempt = active.attempt, updatedAt = active.updatedAt))
        }
        if (unconsumedReview != null && unconsumedReview.attempt != active.attempt) {
            dao.update(unconsumedReview.copy(attempt = active.attempt, updatedAt = active.updatedAt))
        }
        active
    }

    private suspend fun startSegment(task: WorkTask): WorkTask {
        val lease = Uuid.random().toString()
        val active = change(task.copy(
            status = WorkStatus.RUNNING, attempt = task.attempt + 1, lease = lease, error = null,
            resumeStatus = null, checkpointSequence = Long.MIN_VALUE,
        ))
        dao.insert(WorkAttempt(active.id, active.attempt, lease, active.updatedAt))
        return active
    }

    suspend fun bind(task: WorkTask, sessionId: String, connectionId: String): Boolean = db.withTransaction {
        running(task) ?: return@withTransaction false
        val attempt = checkNotNull(dao.attempt(task.id, task.attempt))
        dao.update(attempt.copy(sessionId = sessionId, connectionId = connectionId))
        true
    }

    internal class LegacyHistoryEvidence(
        val taskId: String,
        val conversationId: String,
        val taskAnchor: String,
        val taskInput: String?,
        val historyAttempt: Int,
        val taskAttempt: Int,
        val incomingDeliveries: Map<String, WorkDelivery>,
        val incomingOrder: Map<String, Int>,
        val currentClaimedIds: Set<String>,
        val versionsById: Map<String, WorkVersion>,
        val childrenById: Map<String, WorkTask>,
        val sentQuestionsById: Map<String, WorkDelivery>,
        val operations: List<WorkOperation>,
    )

    internal data class MainHistorySnapshot(
        val attempt: Int,
        val rawMessages: List<UIMessage>,
        val messages: List<UIMessage>,
        val normalizedLegacy: Boolean,
        internal val evidence: LegacyHistoryEvidence,
        internal val unreceivedCarrierEvents: Map<Uuid, Set<String>> = emptyMap(),
        internal val unreceivedToolEvents: Map<Triple<Uuid, Int, Int>, Set<String>> = emptyMap(),
    )

    // Replacing a history also releases its old blocks. Keep the selected pointer
    // and every block of that version in one Room snapshot.
    suspend fun history(task: WorkTask): String? = db.withTransaction {
        dao.history(task.id, task.attempt)?.historyId?.let { archive.text(it) }
    }

    /** Unified cold-read message history for non-main tasks: verifies HISTORY ownership and restores transient isSynthetic on marked deliveries. */
    internal suspend fun historyMessages(task: WorkTask): List<UIMessage>? = db.withTransaction {
        readHistoryMessagesInTransaction(task, exactAttempt = false)
    }

    /** Unified cold-read message history for main tasks: verifies HISTORY ownership, restores marked transient bits, and normalizes verified legacy envelopes in one Room snapshot. */
    internal suspend fun readMainHistory(
        task: WorkTask,
        publicMessageIds: Set<Uuid>?,
        exactAttempt: Boolean = false,
    ): MainHistorySnapshot? = db.withTransaction {
        readMainHistoryInTransaction(task, publicMessageIds, exactAttempt)
    }

    private suspend fun readHistoryMessagesInTransaction(
        task: WorkTask,
        exactAttempt: Boolean,
    ): List<UIMessage>? {
        val selected = if (exactAttempt) {
            dao.attempt(task.id, task.attempt)
        } else {
            dao.history(task.id, task.attempt)
        } ?: return null
        val historyId = selected.historyId ?: return null
        val version = checkNotNull(dao.version(historyId)) {
            "任务历史版本缺失（task=${task.id}），已保留原记录。"
        }
        check(version.kind == "HISTORY" && version.taskId == task.id && version.conversationId == task.conversationId) {
            "任务历史归属或类型不一致（task=${task.id}），已保留原记录。"
        }
        val decoded = try {
            JsonInstant.decodeFromString<List<UIMessage>>(archive.text(version.id))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw IllegalStateException("任务历史读取或解码失败（task=${task.id}），已保留原记录。")
        }
        return WorkRun.restoreMarkedPrivateDeliveries(decoded)
    }

    private suspend fun readMainHistoryInTransaction(
        task: WorkTask,
        publicMessageIds: Set<Uuid>?,
        exactAttempt: Boolean,
    ): MainHistorySnapshot? {
        val selected = if (exactAttempt) {
            dao.attempt(task.id, task.attempt)
        } else {
            dao.history(task.id, task.attempt)
        } ?: return null
        val historyId = selected.historyId ?: return null
        val version = checkNotNull(dao.version(historyId)) {
            "任务历史版本缺失（task=${task.id}），已保留原记录。"
        }
        check(version.kind == "HISTORY" && version.taskId == task.id && version.conversationId == task.conversationId) {
            "任务历史归属或类型不一致（task=${task.id}），已保留原记录。"
        }
        val rawMessages = try {
            JsonInstant.decodeFromString<List<UIMessage>>(archive.text(version.id))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw IllegalStateException("任务历史读取或解码失败（task=${task.id}），已保留原记录。")
        }
        val taskInput = dao.version(task.inputId)
            ?.takeIf { it.kind == "INPUT" && it.taskId == task.id && it.conversationId == task.conversationId }
            ?.let { archive.text(it.id) }
        val allDeliveries = dao.deliveries(task.id)
        val incoming = allDeliveries.filter { it.targetId == task.id }
        val incomingById = LinkedHashMap<String, WorkDelivery>(incoming.size)
        val incomingOrder = HashMap<String, Int>(incoming.size)
        val currentClaimedIds = HashSet<String>()
        for ((idx, item) in incoming.withIndex()) {
            incomingById[item.id] = item
            incomingOrder[item.id] = idx
            if (item.attempt == task.attempt && item.stage == WorkStage.CLAIMED) {
                currentClaimedIds += item.id
            }
        }
        val versionsById = HashMap<String, WorkVersion>()
        for (item in incoming) {
            val vid = item.versionId ?: continue
            if (vid !in versionsById) {
                dao.version(vid)?.let { versionsById[vid] = it }
            }
        }
        val sentQuestionsById = allDeliveries
            .filter { it.senderId == task.id && it.kind == WorkKind.QUESTION }
            .associateBy { it.id }
        val childrenById = dao.list(task.conversationId)
            .filter { it.parentId == task.id }
            .associateBy { it.id }
        val operations = dao.operations(task.id)
        val evidence = LegacyHistoryEvidence(
            taskId = task.id,
            conversationId = task.conversationId,
            taskAnchor = task.anchor,
            taskInput = taskInput,
            historyAttempt = selected.attempt,
            taskAttempt = task.attempt,
            incomingDeliveries = incomingById,
            incomingOrder = incomingOrder,
            currentClaimedIds = currentClaimedIds,
            versionsById = versionsById,
            childrenById = childrenById,
            sentQuestionsById = sentQuestionsById,
            operations = operations,
        )
        val normalized = WorkRun.normalizeMainHistoryWithCarriers(
            rawMessages = rawMessages,
            evidence = evidence,
            publicMessageIds = publicMessageIds,
        )
        return MainHistorySnapshot(
            attempt = selected.attempt,
            rawMessages = rawMessages,
            messages = normalized.messages,
            normalizedLegacy = normalized.messages != rawMessages,
            evidence = evidence,
            unreceivedCarrierEvents = normalized.unreceivedCarrierEvents,
            unreceivedToolEvents = normalized.unreceivedToolEvents,
        )
    }

    private suspend fun publishHistory(task: WorkTask, staged: WorkVersion) {
        val previous = dao.history(task.id, task.attempt)
        val active = checkNotNull(dao.attempt(task.id, task.attempt))
        val history = archive.publish(staged, "HISTORY")
        dao.update(active.copy(historyId = history.id))
        if (previous != null && previous.attempt != active.attempt) dao.update(previous.copy(historyId = null))
        previous?.historyId?.let { dao.version(it) }?.let { archive.discard(it) }
    }

    suspend fun storeHistory(task: WorkTask, text: String, approval: UIMessage? = null): Boolean {
        val staged = archive.stage(task.conversationId, task.id, task.label, text)
        try {
            return db.withTransaction {
                if (running(task) == null) {
                    archive.discard(staged)
                    return@withTransaction false
                }
                publishHistory(task, staged)
                if (approval != null && task.role == "main") registerApproval(task, approval.id.toString(), approval)
                true
            }
        } catch (failure: Throwable) {
            archive.abandon(staged, failure)
            throw failure
        }
    }

    // A selected document need not have an inbox event. Its receipt and the recoverable
    // model input must become durable together, including when the inbox is empty.
    internal suspend fun acknowledgeDelivery(
        task: WorkTask, history: String?, delivery: AgyDelivery? = null, reads: List<DeliveryEvidence> = emptyList(),
    ): Boolean {
        val staged = history?.let { archive.stage(task.conversationId, task.id, task.label, it) }
        try {
            return db.withTransaction {
                val events = inbox(task)
                if (running(task) == null || events.any { it.stage != WorkStage.SENT } ||
                    delivery != null && !matchesDelivery(task, events, delivery)
                ) {
                    staged?.let { archive.discard(it) }
                    return@withTransaction false
                }
                if (delivery != null) {
                    val record = dao.operation(task.id, deliveryKey(task))
                    val sent = record?.deliveryProof()
                    if (record == null || sent == null || sent.settled ||
                        sent.request != delivery.request || sent.session != delivery.session || sent.connection != delivery.connection ||
                        sent.events != delivery.events || sent.items.size != delivery.items.size ||
                        !sent.items.zip(delivery.items).all { (before, after) ->
                            before.eventId == after.eventId && before.kind == after.kind && before.versionId == after.versionId &&
                                before.sha256 == after.sha256 && before.totalBytes == after.totalBytes
                        }
                    ) {
                        staged?.let { archive.discard(it) }
                        return@withTransaction false
                    }
                    dao.update(record.copy(scope = JsonInstant.encodeToString(delivery.copy(settled = true)),
                        updatedAt = System.currentTimeMillis()))
                }
                for (event in events) {
                    val item = (delivery?.items ?: reads).singleOrNull {
                        it.kind == "text" && it.eventId == event.id && it.versionId == event.versionId
                    } ?: continue
                    check(dao.version(item.versionId)?.sha256 == item.sha256)
                    dao.update(event.copy(coverage = item.coverage, sentBytes = item.retainedBytes))
                }
                if (staged != null) publishHistory(task, staged)
                check(advanceDelivery(task, WorkStage.RECEIVED))
                check(advanceDelivery(task, WorkStage.AWAKE))
                true
            }
        } catch (failure: Throwable) {
            staged?.let { archive.abandon(it, failure) }
            throw failure
        }
    }

    suspend fun recordSteps(task: WorkTask, count: Int): Boolean = db.withTransaction {
        running(task) ?: return@withTransaction false
        val attempt = checkNotNull(dao.attempt(task.id, task.attempt))
        if (count > attempt.steps) dao.update(attempt.copy(steps = count))
        true
    }

    suspend fun recordUsage(task: WorkTask, tokens: Long, cost: Double? = null): Boolean = db.withTransaction {
        running(task) ?: return@withTransaction false
        val attempt = checkNotNull(dao.attempt(task.id, task.attempt))
        dao.update(attempt.copy(tokens = tokens, cost = cost))
        true
    }

    internal suspend fun resumeText(
        task: WorkTask, draftId: String, fragmentId: String, offset: Int, operationId: String,
    ): Boolean {
        val draft = dao.version(draftId) ?: return false
        val fragment = dao.version(fragmentId) ?: return false
        if (draft.taskId != task.id || fragment.taskId != task.id || fragment.kind != "DOCUMENT" ||
            fragment.label != "未合并的续写片段" || task.role != "main" || !task.backend.startsWith("AGY")
        ) return false
        val suffix = archive.text(fragmentId)
        require(offset in 0..suffix.length && suffix.getOrNull(offset)?.isLowSurrogate() != true)
        val text = archive.text(draftId) + suffix.substring(offset)
        return db.withTransaction {
            val current = dao.get(task.id) ?: return@withTransaction false
            val op = key("resume-text", operationId)
            val params = key(draftId, fragmentId, offset.toString())
            dao.operation(task.id, op)?.let { return@withTransaction it.parametersHash == params }
            if (task.revision != current.revision || current.attempt != task.attempt || current.draftId != draftId ||
                current.status !in setOf(WorkStatus.FAILED, WorkStatus.INTERRUPTED, WorkStatus.STOPPED, WorkStatus.UNKNOWN)
            ) return@withTransaction false
            val piece = dao.operations(task.id).lastOrNull { it.internalRecord && it.name == "CONTINUATION" }
            if (piece != null && (piece.attempt != current.attempt || piece.scope != fragmentId)) return@withTransaction false
            val joined = archive.publish(archive.stage(current.conversationId, current.id, current.label, text), "DOCUMENT")
            dao.insert(WorkOperation(task.id, op, task.attempt + 1, "RESUME_TEXT", params, joined.id,
                WorkStage.PROCESSED, System.currentTimeMillis()))
            change(current.copy(status = WorkStatus.QUEUED, error = null, resumeStatus = null, pauseRequested = false))
            true
        }
    }

    suspend fun checkpoint(
        task: WorkTask,
        text: String,
        sequence: Long = System.nanoTime(),
    ): Boolean {
        val staged = archive.stage(task.conversationId, task.id, task.label, text)
        return db.withTransaction {
            val active = dao.get(task.id)
            if (active == null || active.status !in listOf(WorkStatus.RUNNING, WorkStatus.STOPPING) ||
                active.attempt != task.attempt || active.lease != task.lease || sequence <= active.checkpointSequence
            ) {
                archive.discard(staged)
                return@withTransaction false
            }
            val draft = archive.publish(staged, "DRAFT")
            // A progress flush must not invalidate a user's already displayed stop action.
            dao.update(active.copy(draftId = draft.id, checkpointSequence = sequence, updatedAt = draft.createdAt))
            active.draftId?.let { dao.version(it) }?.let { archive.discard(it) }
            true
        }
    }

    suspend fun declareWait(task: WorkTask, ids: Collection<String>, any: Boolean = false, operationId: String? = null): Boolean =
        db.withTransaction {
            val active = running(task) ?: return@withTransaction false
            val tasks = dao.list(task.conversationId).associateBy { it.id }
            val retain = active.waitIds.isNotEmpty() && dao.openQuestions(active.id).any { it.senderId in ids }
            val selected = if (retain) (active.waitIds + ids).distinct() else ids.distinct()
            if (!active.canWaitFor(selected, tasks)) return@withTransaction false
            // "All children" can include a previous batch. Never re-arm a consumed event.
            val members = selected.filterNot { id ->
                val member = tasks.getValue(id)
                member.status.terminal && dao.delivery(resultKey(member, active))?.stage in
                    setOf(WorkStage.RECEIVED, WorkStage.AWAKE, WorkStage.PROCESSED)
            }
            if (members.isEmpty()) return@withTransaction false
            change(active.copy(waitIds = members, waitAny = if (retain) active.waitAny else any))
            if (operationId != null) localReceipt(active, operationId, members.joinToString(","))
            true
        }

    private suspend fun closeSegment(task: WorkTask, status: WorkStatus, error: String? = null) {
        val attempt = checkNotNull(dao.attempt(task.id, task.attempt))
        dao.update(attempt.copy(
            status = status, finishedAt = System.currentTimeMillis(), waitIds = task.waitIds, error = error,
        ))
    }

    private suspend fun returnClaimedUnsentInTransaction(active: WorkTask): Boolean {
        val events = inbox(active)
        if (events.isEmpty()) return false
        val recorded = dao.operation(active.id, deliveryKey(active))?.deliveryProof()
        if (recorded != null || events.any { it.stage != WorkStage.CLAIMED }) return false
        val now = System.currentTimeMillis()
        for (event in events) {
            dao.update(event.copy(stage = WorkStage.PENDING, attempt = null, updatedAt = now))
        }
        return true
    }

    private suspend fun hasUnconsumedReviewInTransaction(active: WorkTask): Boolean =
        dao.operations(active.id).any {
            it.isReview && it.name == "REVIEW" && it.attempt <= active.attempt &&
                JsonInstant.decodeFromString<Decision>(it.scope).receivedAt == null
        }

    private suspend fun settleInbox(active: WorkTask): Boolean {
        val events = inbox(active)
        if (events.all { it.stage == WorkStage.PROCESSED }) return true
        if (events.all { it.stage == WorkStage.AWAKE }) return advanceDelivery(active, WorkStage.PROCESSED)
        val uncertain = events.any { it.stage != WorkStage.CLAIMED }
        deliveryFailed(active, if (uncertain) "DELIVERY_UNCONFIRMED" else "DELIVERY_NOT_SENT", uncertain)
        return false
    }

    internal suspend fun requestDecision(task: WorkTask, id: String, call: String?, request: String): Boolean {
        val staged = archive.stage(task.conversationId, task.id, task.label, request)
        return db.withTransaction {
            val active = running(task)
            if (active == null || active.pauseRequested) {
                archive.discard(staged)
                return@withTransaction false
            }
            val version = archive.publish(staged, "TOOL_APPROVAL")
            val now = System.currentTimeMillis()
            val original = call?.let { dao.operation(task.id, it) }
            if (original != null && (original.stage == WorkStage.SENT || original.stage == WorkStage.PENDING)) dao.update(original.copy(
                stage = WorkStage.PENDING, updatedAt = now, error = "WAITING_TOOL",
            ))
            dao.insert(WorkOperation(
                active.id, "decision/$id", active.attempt, "TOOL_APPROVAL", key(call, version.sha256),
                version.id, WorkStage.PENDING, now,
            ))
            change(active.copy(error = "WAITING_TOOL"))
            true
        }
    }

    internal suspend fun recordDecision(
        task: WorkTask, id: String, call: String?, allow: Boolean, expired: Boolean = false,
    ): Boolean =
        db.withTransaction {
            val active = running(task) ?: return@withTransaction false
            val decision = dao.operation(task.id, "decision/$id") ?: return@withTransaction false
            if (decision.attempt != active.attempt || decision.stage != WorkStage.PENDING) return@withTransaction false
            val shown = dao.version(decision.scope) ?: return@withTransaction false
            if (decision.parametersHash != key(call, shown.sha256)) return@withTransaction false
            val original = call?.let { dao.operation(task.id, it) }
            val stale = expired || allow && (active.pauseRequested || original != null && (
                original.attempt != active.attempt || original.stage != WorkStage.PENDING || original.error != "WAITING_TOOL"
            ))
            val accepted = allow && !stale
            val now = System.currentTimeMillis()
            dao.update(decision.copy(
                stage = if (accepted) WorkStage.PROCESSED else WorkStage.DISCARDED, updatedAt = now,
                error = "APPROVAL_EXPIRED".takeIf { stale },
            ))
            if (original?.attempt == active.attempt && original.stage == WorkStage.PENDING && original.error == "WAITING_TOOL") {
                dao.update(original.copy(
                    stage = if (accepted) WorkStage.SENT else WorkStage.DISCARDED,
                    updatedAt = now, error = when {
                        stale -> "APPROVAL_EXPIRED"
                        accepted -> null
                        else -> "APPROVAL_DENIED"
                    },
                ))
            }
            if (dao.operations(active.id).none { it.operationId.startsWith("decision/") && it.stage == WorkStage.PENDING }) {
                change(active.copy(error = null))
            }
            !allow || accepted
        }

    private fun approvalFingerprint(message: UIMessage): String = key(
        message.id.toString(),
        *message.parts.mapIndexedNotNull { index, part ->
            if (part !is UIMessagePart.Tool || !part.isPending) null else
                key(index.toString(), part.toolCallId, part.toolName, part.input)
        }.toTypedArray(),
    )

    private suspend fun registerApproval(task: WorkTask, messageId: String, message: UIMessage? = null) {
        val id = key("approval", task.attempt.toString(), messageId)
        val existing = dao.operation(task.id, id)
        val fingerprint = message?.let(::approvalFingerprint) ?: key(messageId)
        if (existing == null) {
            dao.insert(WorkOperation(task.id, id, task.attempt, "APPROVAL", fingerprint, messageId,
                WorkStage.PENDING, System.currentTimeMillis()))
        } else {
            check(existing.stage == WorkStage.PENDING && existing.scope == messageId &&
                (message == null || existing.parametersHash == fingerprint)) { "原审批请求已改变。" }
        }
    }

    suspend fun awaitApproval(task: WorkTask, messageId: String): Boolean = db.withTransaction {
        val active = running(task) ?: return@withTransaction false
        if (active.role != "main") return@withTransaction false
        returnClaimedUnsentInTransaction(active)
        if (!settleInbox(active)) return@withTransaction false
        registerApproval(active, messageId)
        closeSegment(active, WorkStatus.PAUSED, "AWAITING_APPROVAL")
        change(active.copy(
            status = WorkStatus.PAUSED, lease = null, pauseRequested = false,
            resumeStatus = null, error = "AWAITING_APPROVAL",
        ))
        true
    }

    private suspend fun pendingApproval(records: List<WorkOperation>): Pair<WorkTask, WorkOperation>? {
        val approval = records.singleOrNull { it.stage == WorkStage.PENDING } ?: return null
        val task = dao.get(approval.taskId) ?: return null
        if (!task.awaitingApproval || task.attempt != approval.attempt) return null
        return task to approval
    }

    suspend fun approvalCurrent(
        conversationId: String,
        messageId: String,
        target: PendingToolRef? = null,
        publicMessageIds: Set<Uuid>? = null,
        publicMessage: UIMessage? = null,
        projectedPublicMessage: UIMessage? = null,
    ): Boolean = db.withTransaction {
        val records = dao.approvals(conversationId, messageId)
        if (records.isEmpty()) return@withTransaction true
        val (task, approval) = pendingApproval(records) ?: return@withTransaction false
        if (target == null) return@withTransaction true
        val isLegacyKey = approval.parametersHash == key(messageId)
        val hasExactHistory = dao.attempt(task.id, task.attempt)?.historyId != null
        if (!hasExactHistory) {
            return@withTransaction isLegacyKey
        }
        val original = try {
            approvalBatchInTransaction(task, publicMessageIds)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: return@withTransaction false
        if (original.id != target.messageId) return@withTransaction false
        fun matchesTarget(part: UIMessagePart?): Boolean =
            part is UIMessagePart.Tool && part.isPending &&
                part.toolCallId == target.tool.toolCallId &&
                part.toolName == target.tool.toolName &&
                part.input == target.tool.input
        fun alignsStructurally(lhs: UIMessage, rhs: UIMessage): Boolean =
            lhs.parts.size == rhs.parts.size && lhs.parts.indices.all { i ->
                val a = lhs.parts[i]
                val b = rhs.parts[i]
                if (a is UIMessagePart.Tool) {
                    b is UIMessagePart.Tool &&
                        a.toolCallId == b.toolCallId &&
                        a.toolName == b.toolName &&
                        a.input == b.input
                } else {
                    b !is UIMessagePart.Tool
                }
            }
        val directAligned = publicMessage == null ||
            publicMessage.id != target.messageId ||
            alignsStructurally(original, publicMessage)
        if (directAligned &&
            (isLegacyKey || approval.parametersHash == approvalFingerprint(original)) &&
            matchesTarget(original.parts.getOrNull(target.partIndex))
        ) {
            return@withTransaction true
        }
        // Compatibility with legacy projected-fingerprint cards and cropped/same-length legacy HISTORY
        // (including settled-prefix projections and hidden-tool + [Correction] same-length layouts).
        val effectivePolicy = Uuid.parseOrNull(conversationId)?.let(ContextJournal::policy)
        val projectedCandidates = buildList {
            if (projectedPublicMessage != null && projectedPublicMessage.id == target.messageId) {
                add(projectedPublicMessage)
            }
            if (effectivePolicy != null) {
                if (publicMessage != null && publicMessage.id == target.messageId) {
                    addAll(WorkRun.reconstructLegacyProjectedPendingCandidates(publicMessage, effectivePolicy))
                }
                if (directAligned) {
                    addAll(WorkRun.reconstructLegacyProjectedPendingCandidates(original, effectivePolicy))
                }
            }
        }.distinctBy { it.parts to it.sourceSlots }
        for (projView in projectedCandidates) {
            val slotMap = if (publicMessage != null && publicMessage.id == target.messageId) {
                StepSlotMap.fromBases(publicMessage, projView)
            } else {
                StepSlotMap(
                    messageId = target.messageId,
                    rootMessageId = target.messageId,
                    publicBase = null,
                    modelBase = projView,
                    originalPrefixSize = projView.parts.size,
                    projectedPrefixSlots = projView.sourceSlots,
                )
            }
            val projIdx = projView.parts.indices.singleOrNull { idx ->
                slotMap.modelToOriginal(idx) == target.partIndex
            } ?: continue
            if (!matchesTarget(projView.parts.getOrNull(projIdx))) continue
            // Case 1: unprojected original HISTORY with legacy projected fingerprint.
            if (directAligned &&
                approval.parametersHash == approvalFingerprint(projView) &&
                matchesTarget(original.parts.getOrNull(target.partIndex))
            ) {
                return@withTransaction true
            }
            // Case 2: cropped/projected legacy HISTORY aligned to projView.
            val hashMatches = isLegacyKey ||
                approval.parametersHash == approvalFingerprint(original) ||
                approval.parametersHash == approvalFingerprint(projView)
            if (hashMatches &&
                alignsStructurally(original, projView) &&
                matchesTarget(original.parts.getOrNull(projIdx))
            ) {
                return@withTransaction true
            }
        }
        false
    }

    private suspend fun approvalBatchInTransaction(
        task: WorkTask,
        publicMessageIds: Set<Uuid>? = null,
    ): UIMessage? {
        val messages = if (task.role == "main") {
            readMainHistoryInTransaction(task, publicMessageIds, exactAttempt = true)?.messages
        } else {
            readHistoryMessagesInTransaction(task, exactAttempt = true)
        } ?: return null
        val tail = if (task.role == "main") {
            WorkRun.stripTrailingNoticesAndPrivateDeliveries(messages).first.lastOrNull()
        } else {
            messages.lastOrNull()
        }
        return tail?.takeIf { it.role == MessageRole.ASSISTANT && it.getTools().any { tool -> tool.isPending } }
    }

    private suspend fun approvalBatch(task: WorkTask, publicMessageIds: Set<Uuid>? = null): UIMessage? =
        db.withTransaction { approvalBatchInTransaction(task, publicMessageIds) }

    internal suspend fun savedDecision(task: WorkTask): Uuid? =
        dao.operations(task.id).singleOrNull { it.attempt == task.attempt && it.savedDecision }
            ?.scope?.let { Uuid.parseOrNull(it) }

    internal suspend fun isolatedHistory(task: WorkTask): Boolean =
        !task.backend.startsWith("AGY") && dao.history(task.id, task.attempt)?.historyId != null &&
            dao.operations(task.id).none { it.isPendingApproval }

    // A process can disappear after a sibling's output reached the conversation but
    // before GenerationEnd. Only the exact issuing segment may own the surviving cards.
    internal suspend fun restoreMainApprovals(
        conversation: Conversation,
        policy: ContextPolicy? = null,
        originalReply: suspend (String) -> String? = { null },
    ): List<PendingToolRef> {
        val candidates = dao.list(conversation.id.toString()).filter {
            it.role == "main" && !it.backend.startsWith("AGY") && it.status == WorkStatus.INTERRUPTED &&
                it.resumeStatus in setOf(WorkStatus.RUNNING, WorkStatus.PAUSED)
        }
        val publicMessageIds = WorkRun.allPublicMessageIds(conversation)
        val visible = conversation.currentMessages.filter { it.role == MessageRole.ASSISTANT }
        val effectivePolicy = policy ?: ContextJournal.policy(conversation.id)
        val projectedVisibleById = if (
            effectivePolicy.excluded.isNotEmpty() ||
            effectivePolicy.corrections.isNotEmpty() ||
            effectivePolicy.temporary.isNotEmpty()
        ) {
            effectivePolicy.project(conversation).currentMessages
                .filter { it.role == MessageRole.ASSISTANT }
                .associateBy { it.id }
        } else {
            emptyMap()
        }
        val recovered = mutableListOf<PendingToolRef>()
        for (task in candidates) {
            val operations = dao.operations(task.id).filter { it.attempt == task.attempt }
            val marker = operations.singleOrNull { it.isPendingApproval }
            val hasExactHistory = dao.attempt(task.id, task.attempt)?.historyId != null
            val batch = if (hasExactHistory) {
                val loaded = try {
                    approvalBatch(task, publicMessageIds)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                loaded ?: continue
            } else {
                null
            }
            val shown = when {
                marker != null -> visible.singleOrNull { it.id.toString() == marker.scope }
                batch != null -> visible.singleOrNull { it.id == batch.id }
                else -> {
                    val recorded = operations.filter { it.internalRecord && it.name == "CONTEXT" }
                        .mapNotNull { originalReply(it.scope) }.toSet()
                    visible.singleOrNull { message ->
                        message.getTools().any { it.isPending } && (message.id.toString() in recorded ||
                            message.parts.withIndex().any { (index, part) ->
                                part is UIMessagePart.Tool && operations.any {
                                    it.operationId == "${task.attempt}:${message.id}:$index:${part.toolCallId}" && it.name == part.toolName
                                }
                            })
                    }
                }
            } ?: continue
            val id = shown.id.toString()
            val batchAlignedToShown = batch != null &&
                batch.id == shown.id &&
                batch.parts.size == shown.parts.size &&
                batch.parts.indices.all { i ->
                    val a = batch.parts[i]
                    val b = shown.parts[i]
                    if (a is UIMessagePart.Tool) {
                        b is UIMessagePart.Tool &&
                            a.toolCallId == b.toolCallId &&
                            a.toolName == b.toolName &&
                            a.input == b.input
                    } else {
                        b !is UIMessagePart.Tool
                    }
                }
            val required: List<PendingToolRef> = if (batch == null) {
                shown.parts.mapIndexedNotNull { index, original ->
                    if (original !is UIMessagePart.Tool || !original.isPending) null else PendingToolRef(shown.id, index, original)
                }
            } else if (batch.id != shown.id) {
                continue
            } else if (batchAlignedToShown &&
                (marker == null || marker.parametersHash == key(id) || marker.parametersHash == approvalFingerprint(batch))
            ) {
                batch.parts.mapIndexedNotNull { index, original ->
                    if (original !is UIMessagePart.Tool || !original.isPending) null else PendingToolRef(shown.id, index, original)
                }
            } else {
                val projectedCandidates = buildList {
                    projectedVisibleById[shown.id]?.let(::add)
                    addAll(WorkRun.reconstructLegacyProjectedPendingCandidates(shown, effectivePolicy))
                    if (batchAlignedToShown) {
                        addAll(WorkRun.reconstructLegacyProjectedPendingCandidates(batch, effectivePolicy))
                    }
                }.distinctBy { it.parts to it.sourceSlots }
                var matchedRefs: List<PendingToolRef>? = null
                for (projectedShown in projectedCandidates) {
                    val slotMap = StepSlotMap.fromBases(shown, projectedShown)
                    if (batchAlignedToShown &&
                        marker != null && marker.parametersHash == approvalFingerprint(projectedShown)
                    ) {
                        val mapped = mutableListOf<PendingToolRef>()
                        var valid = true
                        for ((projIdx, projPart) in projectedShown.parts.withIndex()) {
                            if (projPart !is UIMessagePart.Tool || !projPart.isPending) continue
                            val origSlot = slotMap.modelToOriginal(projIdx)
                            val batchPart = origSlot?.let { batch.parts.getOrNull(it) } as? UIMessagePart.Tool
                            if (origSlot == null || batchPart == null || !batchPart.isPending ||
                                batchPart.toolCallId != projPart.toolCallId ||
                                batchPart.toolName != projPart.toolName ||
                                batchPart.input != projPart.input
                            ) {
                                valid = false
                                break
                            }
                            mapped += PendingToolRef(shown.id, origSlot, batchPart)
                        }
                        if (valid && mapped.isNotEmpty() &&
                            mapped.size == batch.parts.count { it is UIMessagePart.Tool && it.isPending }
                        ) {
                            matchedRefs = mapped
                            break
                        }
                    } else if (batch.parts.size == projectedShown.parts.size &&
                        (marker == null ||
                            marker.parametersHash == key(id) ||
                            marker.parametersHash == approvalFingerprint(batch) ||
                            marker.parametersHash == approvalFingerprint(projectedShown))
                    ) {
                        val aligned = batch.parts.indices.all { i ->
                            val a = batch.parts[i]
                            val b = projectedShown.parts[i]
                            if (a is UIMessagePart.Tool) {
                                b is UIMessagePart.Tool &&
                                    a.toolCallId == b.toolCallId &&
                                    a.toolName == b.toolName &&
                                    a.input == b.input
                            } else {
                                b !is UIMessagePart.Tool
                            }
                        }
                        if (!aligned) continue
                        val mapped = mutableListOf<PendingToolRef>()
                        var valid = true
                        for ((projIdx, batchPart) in batch.parts.withIndex()) {
                            if (batchPart !is UIMessagePart.Tool || !batchPart.isPending) continue
                            val origSlot = slotMap.modelToOriginal(projIdx)
                            if (origSlot == null) {
                                valid = false
                                break
                            }
                            mapped += PendingToolRef(shown.id, origSlot, batchPart)
                        }
                        if (valid && mapped.isNotEmpty()) {
                            matchedRefs = mapped
                            break
                        }
                    }
                }
                matchedRefs ?: continue
            }
            if (required.isEmpty() || required.any { ref ->
                    val actual = shown.parts.getOrNull(ref.partIndex)
                    actual !is UIMessagePart.Tool || actual.toolCallId != ref.tool.toolCallId ||
                        actual.toolName != ref.tool.toolName || actual.input != ref.tool.input
                }) continue
            val pending = required.filter { ref ->
                val actual = shown.parts[ref.partIndex] as UIMessagePart.Tool
                return@filter !actual.isExecuted && actual.approvalState !is ToolApprovalState.Denied &&
                    actual.approvalState !is ToolApprovalState.Answered
            }
            db.withTransaction {
                val current = dao.get(task.id) ?: return@withTransaction
                if (current.attempt != task.attempt || current.status != WorkStatus.INTERRUPTED) return@withTransaction
                if (dao.approvals(current.conversationId, id).any { it.taskId != current.id && it.isPendingApproval }) return@withTransaction
                if (marker == null) registerApproval(current, id, batch)
                if (pending.isEmpty()) {
                    // A denial or a typed answer may have reached the chat just before
                    // the callback ran. It is safe to carry that decision, never a grant.
                    val approval = marker ?: checkNotNull(dao.operation(current.id, key("approval", current.attempt.toString(), id)))
                    dao.update(approval.copy(stage = WorkStage.PROCESSED, error = "DECISION_STORED",
                        updatedAt = System.currentTimeMillis()))
                    change(current.copy(resumeStatus = WorkStatus.QUEUED))
                } else {
                    if (current.resumeStatus != WorkStatus.PAUSED) change(current.copy(resumeStatus = WorkStatus.PAUSED))
                    recovered += pending.filter { !(shown.parts[it.partIndex] as UIMessagePart.Tool).isPending }
                }
            }
        }
        return recovered
    }

    suspend fun claimApproved(conversationId: String, messageId: String): WorkTask? = db.withTransaction {
        val records = dao.approvals(conversationId, messageId)
        if (records.isEmpty()) return@withTransaction null
        val (task, approval) = checkNotNull(pendingApproval(records)) {
            "任务尚未恢复，或审批已处理、取消或失效，请核对原消息。"
        }
        dao.update(approval.copy(stage = WorkStage.PROCESSED, updatedAt = System.currentTimeMillis()))
        // Approval resumes the original tool batch. Only a delivery segment can claim later mail.
        startSegment(task)
    }

    suspend fun stoppedApprovalMessage(task: WorkTask): String? {
        if (task.status != WorkStatus.STOPPED) return null
        return dao.operations(task.id).singleOrNull {
            it.internalRecord && it.attempt == task.attempt && it.name == "APPROVAL" && it.stage == WorkStage.DISCARDED
        }?.scope
    }

    /** The attached question owns the input while the user chooses history. No work has been dispatched. */
    internal suspend fun deferMainForHistory(task: WorkTask) = db.withTransaction {
        val active = running(task) ?: return@withTransaction
        val input = dao.version(task.inputId)
        if (active == task && task.parentId == null && task.role == "main" && task.attempt == 1 &&
            input?.taskId == task.id && input.kind == "INPUT" && dao.firstRecipient(input.id) == null &&
            dao.attempt(task.id, 1) == WorkAttempt(task.id, 1, checkNotNull(task.lease), task.updatedAt) &&
            dao.operations(task.id).isEmpty() && dao.deliveries(task.id).isEmpty() &&
            dao.list(task.conversationId).none { it.parentId == task.id || it.controlParentId == task.id } &&
            dao.ownedVersions(task.conversationId).none { it.taskId == task.id && it.id != input.id }
        ) {
            dao.deleteTask(task.id)
            archive.discard(input)
        } else {
            // A concurrent edit or delivery now owns this task. Keep it without scheduling a new turn.
            rest(active.copy(pauseRequested = true))
        }
    }

    suspend fun park(task: WorkTask): Boolean = db.withTransaction {
        val active = running(task) ?: return@withTransaction false
        returnClaimedUnsentInTransaction(active)
        if (!settleInbox(active)) return@withTransaction false
        rest(active)
        true
    }

    private suspend fun rest(active: WorkTask) {
        val status = if (active.pauseRequested) WorkStatus.PAUSED else WorkStatus.SLEEPING
        closeSegment(active, status)
        val sleeping = change(active.copy(
            status = status, lease = null, pauseRequested = false,
            resumeStatus = when {
                status != WorkStatus.PAUSED -> null
                active.waitIds.isEmpty() && active.questionId == null -> WorkStatus.QUEUED
                else -> WorkStatus.SLEEPING
            },
        ))
        if (status == WorkStatus.SLEEPING) evaluate(sleeping)
    }

    suspend fun finish(task: WorkTask, text: String): Boolean {
        // Main chat bodies already live in the conversation. Only delegated results require
        // a new, independently retained and transferable version.
        if (task.parentId == null && task.role == "main") return finishSegment(task, null)
        var staged: WorkVersion? = null
        return try {
            staged = archive.stage(task.conversationId, task.id, task.label, text)
            finishSegment(task, staged)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val fingerprint = if (staged == null) WorkArchive.fingerprint(text) else null
            db.withTransaction {
                val active = running(task) ?: return@withTransaction false
                if (!settleInbox(active)) return@withTransaction false
                val prior = active.draftId?.let { dao.version(it) }
                val draft = staged?.let { archive.publish(it, "DRAFT") } ?: prior
                val verified = staged != null || draft != null && fingerprint == (draft.sha256 to draft.bytes)
                if (prior != null && draft != prior) archive.discard(prior)
                val reason = (if (verified) "SAVE_FAILED:" else "SAVE_INCOMPLETE:") + e.javaClass.simpleName
                closeSegment(active, WorkStatus.COMPLETED, reason)
                val failed = change(active.copy(
                    status = WorkStatus.FAILED, resumeStatus = WorkStatus.COMPLETED, lease = null,
                    draftId = draft?.id, pauseRequested = false, error = reason,
                ))
                if (!verified) notifyWaiters(failed)
                false
            }
        }
    }

    private suspend fun finishSegment(task: WorkTask, staged: WorkVersion?): Boolean {
        return db.withTransaction {
            val active = running(task)
            if (active == null) {
                staged?.let { archive.discard(it) }
                return@withTransaction false
            }
            val returnedUnsent = returnClaimedUnsentInTransaction(active)
            val unconsumedReview = hasUnconsumedReviewInTransaction(active)
            if (!settleInbox(active)) {
                staged?.let { archive.discard(it) }
                return@withTransaction false
            }
            if (active.waitIds.isNotEmpty() || active.questionId != null || dao.pending(active.id).any { it.wake } ||
                returnedUnsent || unconsumedReview
            ) {
                val waiting = if (staged == null) active else {
                    active.draftId?.let { dao.version(it) }?.let { archive.discard(it) }
                    active.copy(draftId = archive.publish(staged, "DRAFT").id)
                }
                val next = if ((returnedUnsent || unconsumedReview) &&
                    waiting.waitIds.isEmpty() && waiting.questionId == null
                ) waiting.copy(pauseRequested = true) else waiting
                rest(next)
                return@withTransaction true
            }
            val result = staged?.let { archive.publish(it, "DOCUMENT") }
            closeSegment(active, WorkStatus.COMPLETED)
            active.draftId?.let { dao.version(it) }?.let { archive.discard(it) }
            val complete = change(active.copy(
                status = WorkStatus.COMPLETED, resultId = result?.id, draftId = null,
                lease = null, pauseRequested = false,
            ))
            notifyWaiters(complete)
            true
        }
    }

    suspend fun fail(task: WorkTask, reason: String, unknown: Boolean = false): Boolean = db.withTransaction {
        val active = running(task) ?: return@withTransaction false
        closeDecisions(active)
        val uncertain = interruptDeliveries(active, reason, unknown)
        val operationsUnknown = uncertainOperations(active)
        val status = if (unknown || uncertain || operationsUnknown) WorkStatus.UNKNOWN else WorkStatus.FAILED
        closeSegment(active, status, reason)
        val failed = change(active.copy(status = status, error = reason, lease = null, pauseRequested = false))
        if (status.terminal) notifyWaiters(failed)
        true
    }

    private fun resultKey(member: WorkTask, recipient: WorkTask) =
        key("result", member.id, member.attempt.toString(), recipient.id)

    private suspend fun notifyWaiters(member: WorkTask) {
        for (task in dao.waitingFor(member.id)) {
            if (member.id in task.waitIds) evaluate(task)
        }
    }

    /** A tool batch may finish dispatching after the first result comes back. Do not freeze
     * or satisfy the group until the segment is actually asleep. */
    private suspend fun evaluate(task: WorkTask, manual: Boolean = false): WorkTask {
        val pending = dao.pending(task.id)
        val requested = pending.any { it.wake }
        val members = task.waitIds.mapNotNull { dao.get(it) }
        if (!manual && members.size != task.waitIds.size && !requested) return task
        val selected = task.selectResults(members, manual)
        val ready = selected != null && task.questionId == null
        var newResult = false
        if (ready) {
            for (member in selected) {
                val event = resultKey(member, task)
                val original = dao.delivery(event)
                if (original?.stage == WorkStage.PENDING && original.error == "RESULT_NOT_SELECTED") {
                    newResult = true
                    dao.update(original.copy(error = null, wake = task.autoWake, updatedAt = System.currentTimeMillis()))
                } else if (original == null) {
                    newResult = true
                    dao.insert(WorkDelivery(
                        id = event, senderId = member.id, targetId = task.id, kind = WorkKind.RESULT,
                        versionId = member.resultId, createdAt = System.currentTimeMillis(),
                        goalRevision = task.goalRevision, wake = task.autoWake, error = member.error,
                    ))
                }
            }
        }
        if (!manual && !requested && !(newResult && task.autoWake)) return task
        val consume = manual || ready
        return change(task.copy(
            status = WorkStatus.QUEUED, waitIds = if (consume) emptyList() else task.waitIds,
            waitAny = !consume && task.waitAny,
        ))
    }

    suspend fun message(
        sender: WorkTask?,
        target: WorkTask,
        text: String,
        operationId: String,
        kind: WorkKind = WorkKind.MESSAGE,
        wake: Boolean = false,
        questionId: String? = null,
    ): WorkDelivery? {
        val eventId = key("mail", sender?.id, target.id, operationId)
        val fingerprint = WorkArchive.fingerprint(text)
        val requestHash = key(kind.name, questionId, wake.toString(), fingerprint.first)
        dao.delivery(eventId)?.let { return it.takeIf { it.requestHash == requestHash } }
        val staged = archive.stage(target.conversationId, target.id, sender?.label.orEmpty(), text, fingerprint)
        return db.withTransaction {
            dao.delivery(eventId)?.let {
                archive.discard(staged)
                return@withTransaction it.takeIf { it.requestHash == requestHash }
            }
            val source = sender?.let { running(it) }?.takeUnless { it.pauseRequested }
            val original = dao.get(target.id)
            val replyTo = if (kind == WorkKind.REPLY && questionId != null) dao.delivery(questionId) else null
            var recipient = original
            if (source != null && original != null && replyTo?.senderId == original.id && replyTo.targetId == source.id &&
                canSend(source, original.copy(questionId = questionId), kind, questionId)
            ) {
                while (recipient?.status == WorkStatus.STOPPED) {
                    val forward = dao.operations(recipient.id).lastOrNull {
                        it.name == "REDIRECT" && it.stage == WorkStage.PROCESSED
                    } ?: break
                    recipient = dao.get(forward.scope)
                }
            }
            val redirected = recipient != null && recipient.id != original?.id
            val orphan = kind == WorkKind.QUESTION && source?.parentId == target.id &&
                (recipient?.status?.terminal == true || recipient?.status == WorkStatus.STOPPING)
            if (recipient == null || original?.attempt != target.attempt ||
                !orphan && (recipient.status.terminal || recipient.status == WorkStatus.STOPPING) || sender != null && source == null ||
                sender == null && recipient.revision != target.revision ||
                (if (redirected) recipient.questionId != questionId else !canSend(source, recipient, kind, questionId))
            ) {
                archive.discard(staged)
                return@withTransaction null
            }
            val goal = if (kind == WorkKind.INSTRUCTION) recipient.goalRevision + 1 else recipient.goalRevision
            val letter = WorkDelivery(
                id = eventId, senderId = source?.id, targetId = recipient.id, kind = kind,
                versionId = archive.publish(if (redirected) staged.copy(
                    conversationId = recipient.conversationId, taskId = recipient.id) else staged, "MESSAGE").id,
                createdAt = System.currentTimeMillis(),
                goalRevision = goal, questionId = questionId, requestHash = requestHash,
                wake = !orphan && (wake || kind != WorkKind.MESSAGE),
                stage = if (orphan) WorkStage.DISCARDED else WorkStage.PENDING,
                error = "RECIPIENT_STOPPED".takeIf { orphan },
            )
            dao.insert(letter)
            if (kind == WorkKind.QUESTION) change(checkNotNull(source).copy(questionId = letter.id))
            if (source != null) localReceipt(source, operationId, letter.id)
            if (orphan) return@withTransaction letter
            val next = change(recipient.copy(
                goalRevision = goal,
                questionId = if (kind == WorkKind.REPLY) null else recipient.questionId,
            ))
            if (next.status == WorkStatus.SLEEPING && letter.wake) evaluate(next)
            letter
        }
    }

    private suspend fun canSend(
        source: WorkTask?,
        recipient: WorkTask,
        kind: WorkKind,
        questionId: String?,
    ): Boolean {
        if (source != null) {
            if (source.id == recipient.id || source.conversationId != recipient.conversationId ||
                source.anchor != recipient.anchor
            ) return false
            if (source.parentId != null && source.parentId == recipient.parentId &&
                (source.independent || recipient.independent)
            ) return false
        }
        return when (kind) {
            WorkKind.RESULT -> false
            WorkKind.INSTRUCTION -> source == null
            WorkKind.REPLY -> questionId != null && questionId == recipient.questionId &&
                (source == null || dao.delivery(questionId)?.targetId == source.id)
            WorkKind.QUESTION -> {
                if (source == null || source.questionId != null) return false
                // Questions form a separate graph from the original wait group. A child may
                // ask a waiting parent, but reciprocal unanswered questions need a user.
                var current = recipient
                val seen = mutableSetOf(source.id)
                while (seen.add(current.id)) {
                    val outstanding = current.questionId ?: return true
                    val next = dao.delivery(outstanding) ?: return false
                    current = dao.get(next.targetId) ?: return false
                }
                false
            }
            WorkKind.WAKE, WorkKind.MESSAGE -> true
        }
    }

    enum class SendDecision { SENT, REQUEUED, REJECTED }

    private suspend fun returnUnsent(active: WorkTask, batch: List<WorkDelivery>) {
        val now = System.currentTimeMillis()
        for (event in batch) {
            dao.update(event.copy(stage = WorkStage.PENDING, attempt = null, updatedAt = now))
        }
        dao.operations(active.id).lastOrNull { it.isReview && it.name == "REVIEW" && it.attempt == active.attempt }
            ?.takeIf { JsonInstant.decodeFromString<Decision>(it.scope).receivedAt == null }
            ?.let { dao.update(it.copy(attempt = active.attempt + 1)) }
        val status = if (active.pauseRequested) WorkStatus.PAUSED else WorkStatus.QUEUED
        closeSegment(active, status)
        change(active.copy(
            status = status, lease = null, pauseRequested = false,
            resumeStatus = WorkStatus.QUEUED.takeIf { status == WorkStatus.PAUSED },
        ))
    }

    private fun deliveryKey(task: WorkTask) = deliveryKey(task.id, task.attempt)
    private fun deliveryKey(taskId: String, attempt: Int) = key("agy-delivery", taskId, attempt.toString())

    private suspend fun matchesDelivery(
        task: WorkTask,
        events: List<WorkDelivery>,
        delivery: AgyDelivery,
        checkBoundSession: Boolean = true,
    ): Boolean {
        val attempt = dao.attempt(task.id, task.attempt) ?: return false
        if (attempt.lease != task.lease ||
            checkBoundSession && (attempt.sessionId != delivery.session || attempt.connectionId != delivery.connection) ||
            events.associate { it.id to it.versionId } != delivery.events
        ) return false
        val seen = hashSetOf<Triple<String?, String, String>>()
        return delivery.items.all { item ->
            val version = dao.version(item.versionId)
            seen.add(Triple(item.eventId, item.kind, item.versionId)) &&
                item.attempt == task.attempt && version != null && version.sha256 == item.sha256 && version.bytes == item.totalBytes &&
                (item.eventId == null || item.eventId in delivery.events) &&
                (item.kind != "text" || delivery.events[item.eventId] == item.versionId) &&
                item.validCoverage()
        }
    }

    internal data class MarkAgySentResult(
        val decision: SendDecision,
        val priorSessionId: String? = null,
        val priorConnectionId: String? = null,
    )

    internal suspend fun markAgySent(
        task: WorkTask,
        delivery: AgyDelivery,
        onSentInTransaction: (suspend () -> Unit)? = null,
    ): MarkAgySentResult = db.withTransaction {
        val active = running(task) ?: return@withTransaction MarkAgySentResult(SendDecision.REJECTED)
        val id = deliveryKey(active)
        if (dao.operation(active.id, id) != null) return@withTransaction MarkAgySentResult(SendDecision.REJECTED)
        val claimed = inbox(active)
        val attempt = checkNotNull(dao.attempt(active.id, active.attempt))
        check(attempt.lease == active.lease)
        check(matchesDelivery(active, claimed, delivery, checkBoundSession = false)) { "来信版本已变化，未发送。" }
        val result = markSent(task, WorkCoverage.UNKNOWN)
        if (result != SendDecision.SENT) return@withTransaction MarkAgySentResult(result)
        val priorSessionId = attempt.sessionId
        val priorConnectionId = attempt.connectionId
        onSentInTransaction?.invoke()
        dao.update(attempt.copy(sessionId = delivery.session, connectionId = delivery.connection))
        dao.insert(WorkOperation(active.id, id, active.attempt, "AGY_DELIVERY",
            key(delivery.request, delivery.session, delivery.connection), JsonInstant.encodeToString(delivery),
            WorkStage.PROCESSED, System.currentTimeMillis()))
        MarkAgySentResult(result, priorSessionId, priorConnectionId)
    }

    /** Reverts markAgySent and paired queue WRITING only when zero bytes were handed to the CLI stdin pipe. */
    internal suspend fun revertUnwrittenAgySend(
        task: WorkTask,
        request: String,
        priorSessionId: String?,
        priorConnectionId: String?,
        onRevertInTransaction: (suspend () -> Unit)? = null,
    ): Boolean = db.withTransaction {
        val active = running(task) ?: return@withTransaction false
        val id = deliveryKey(active)
        val record = dao.operation(active.id, id) ?: return@withTransaction false
        val proof = record.deliveryProof() ?: return@withTransaction false
        if (proof.settled || proof.request != request) return@withTransaction false
        val events = inbox(active)
        if (events.any { it.stage != WorkStage.SENT }) return@withTransaction false
        val now = System.currentTimeMillis()
        for (event in events) {
            dao.update(event.copy(
                stage = WorkStage.CLAIMED,
                sentAt = null,
                coverage = WorkCoverage.UNKNOWN,
                sentBytes = null,
                updatedAt = now,
            ))
        }
        dao.attempt(active.id, active.attempt)?.let { attempt ->
            if (attempt.sessionId == proof.session && attempt.connectionId == proof.connection) {
                dao.update(attempt.copy(sessionId = priorSessionId, connectionId = priorConnectionId))
            }
        }
        dao.deleteOperation(active.id, id)
        onRevertInTransaction?.invoke()
        true
    }

    /** Late first-time evidence may fill unknown facts for the same event and attempt only. */
    internal suspend fun supplementDeliveryEvidence(
        taskId: String,
        attempt: Int,
        delivery: AgyDelivery,
    ): Boolean = db.withTransaction {
        val record = dao.operation(taskId, deliveryKey(taskId, attempt)) ?: return@withTransaction false
        val prior = record.deliveryProof() ?: return@withTransaction false
        val bound = dao.attempt(taskId, attempt) ?: return@withTransaction false
        if (bound.sessionId != delivery.session || bound.connectionId != delivery.connection ||
            prior.request != delivery.request || prior.session != delivery.session || prior.connection != delivery.connection ||
            prior.events != delivery.events || prior.items.size != delivery.items.size
        ) return@withTransaction false
        val merged = prior.items.zip(delivery.items).map { (before, after) ->
            val version = dao.version(after.versionId)
            if (before.eventId != after.eventId || before.kind != after.kind || before.versionId != after.versionId ||
                before.sha256 != after.sha256 || before.totalBytes != after.totalBytes || after.attempt != attempt ||
                version == null || version.sha256 != after.sha256 || version.bytes != after.totalBytes || !after.validCoverage()
            ) return@withTransaction false
            val canUpgrade = before.coverage == WorkCoverage.UNKNOWN && after.coverage != WorkCoverage.UNKNOWN ||
                before.coverage == WorkCoverage.REFERENCE && (
                    after.source == "read_file" && (after.retainedBytes ?: 0L) > 0L ||
                        after.coverage == WorkCoverage.PARTIAL && after.retainedBytes == 0L
                ) ||
                before.coverage == WorkCoverage.PARTIAL && after.source == "read_file" &&
                    (after.retainedBytes ?: 0L) > (before.retainedBytes ?: 0L)
            if (canUpgrade) after else before
        }
        val now = System.currentTimeMillis()
        dao.update(record.copy(scope = JsonInstant.encodeToString(prior.copy(items = merged)), updatedAt = now))
        for (event in dao.inbox(taskId, attempt)) {
            if (event.stage == WorkStage.PENDING || event.stage == WorkStage.CLAIMED) continue
            val item = merged.singleOrNull {
                it.kind == "text" && it.eventId == event.id && it.versionId == event.versionId
            } ?: continue
            val canUpgrade = event.coverage == WorkCoverage.UNKNOWN && item.coverage != WorkCoverage.UNKNOWN ||
                event.coverage == WorkCoverage.REFERENCE && (
                    item.source == "read_file" && (item.retainedBytes ?: 0L) > 0L ||
                        item.coverage == WorkCoverage.PARTIAL && item.retainedBytes == 0L
                ) ||
                event.coverage == WorkCoverage.PARTIAL && item.source == "read_file" &&
                    (item.retainedBytes ?: 0L) > (event.sentBytes ?: 0L)
            if (canUpgrade) {
                dao.update(event.copy(coverage = item.coverage, sentBytes = item.retainedBytes, updatedAt = now))
            }
        }
        true
    }

    suspend fun markSent(
        task: WorkTask,
        coverage: WorkCoverage = WorkCoverage.UNKNOWN,
        sentBytes: Map<String, Long> = emptyMap(),
    ): SendDecision = db.withTransaction {
        val active = running(task) ?: return@withTransaction SendDecision.REJECTED
        val now = System.currentTimeMillis()
        val claimed = inbox(active)
        if (claimed.any { it.stage != WorkStage.CLAIMED }) return@withTransaction SendDecision.REJECTED
        if (active.pauseRequested || active.goalRevision != task.goalRevision) {
            // The prompt still contains the old goal. Hand the entire unsent batch back to
            // the queue so the next claim includes both the amendment and the earlier mail.
            returnUnsent(active, claimed)
            return@withTransaction SendDecision.REQUEUED
        }
        val events = claimed.map { event ->
            val sent = checkNotNull(event.advance(WorkStage.SENT, now))
            val total = event.versionId?.let { dao.version(it)?.bytes }
            val count = sentBytes[event.id] ?: when (coverage) {
                WorkCoverage.FULL -> total
                WorkCoverage.REFERENCE, WorkCoverage.UNAVAILABLE -> 0L
                WorkCoverage.PARTIAL, WorkCoverage.UNKNOWN -> null
            }
            val actual = when {
                count == null || total == null -> coverage
                coverage == WorkCoverage.REFERENCE && count == 0L -> WorkCoverage.REFERENCE
                count == total -> WorkCoverage.FULL
                count == 0L -> WorkCoverage.REFERENCE
                else -> WorkCoverage.PARTIAL
            }
            sent.copy(coverage = actual, sentBytes = count)
        }
        for (event in events) dao.update(event)
        SendDecision.SENT
    }

    suspend fun received(task: WorkTask): Boolean = db.withTransaction { advanceDelivery(task, WorkStage.RECEIVED) }
    suspend fun awakened(task: WorkTask): Boolean = db.withTransaction { advanceDelivery(task, WorkStage.AWAKE) }
    suspend fun processed(task: WorkTask): Boolean = db.withTransaction { advanceDelivery(task, WorkStage.PROCESSED) }

    private suspend fun advanceDelivery(task: WorkTask, stage: WorkStage): Boolean {
        running(task) ?: return false
        val now = System.currentTimeMillis()
        val events = inbox(task)
        val next = events.map { it.advance(stage, now) ?: return false }
        for (event in next) dao.update(event)
        if (stage == WorkStage.RECEIVED) {
            // A chosen document can travel without a pending letter. Keep its selection
            // through an interrupted preparation, until the recipient actually acknowledges it.
            val record = dao.operations(task.id).lastOrNull { it.isReview && it.name == "REVIEW" && it.attempt <= task.attempt }
            if (record != null) {
                val decision = JsonInstant.decodeFromString<Decision>(record.scope)
                if (decision.receivedAt == null) dao.update(record.copy(
                    scope = JsonInstant.encodeToString(decision.copy(receivedAt = now)), updatedAt = now,
                ))
            }
        }
        return true
    }

    suspend fun deliveryFailed(
        task: WorkTask,
        reason: String,
        unknown: Boolean = false,
    ): Boolean = db.withTransaction {
        val active = running(task) ?: return@withTransaction false
        val events = inbox(active)
        if (events.any { it.stage == WorkStage.PROCESSED }) return@withTransaction false
        for (event in events) {
            val stage = if (unknown) WorkStage.UNKNOWN else WorkStage.FAILED
            dao.update(event.copy(
                stage = stage, error = reason, updatedAt = System.currentTimeMillis(),
                coverage = if (event.sentAt == null) WorkCoverage.UNAVAILABLE else event.coverage,
            ))
        }
        val operationsUnknown = uncertainOperations(active)
        val status = if (unknown || operationsUnknown) WorkStatus.UNKNOWN else WorkStatus.FAILED
        closeSegment(active, status, reason)
        val failed = change(active.copy(status = status, error = reason, lease = null, pauseRequested = false))
        if (status.terminal) notifyWaiters(failed)
        true
    }

    private suspend fun interruptDeliveries(task: WorkTask, reason: String, unknown: Boolean): Boolean {
        var uncertain = false
        for (event in inbox(task)) {
            val interrupted = when (event.stage) {
                WorkStage.SENT, WorkStage.UNKNOWN -> event.copy(stage = WorkStage.UNKNOWN)
                WorkStage.CLAIMED -> event.copy(stage = WorkStage.PENDING, attempt = null)
                WorkStage.RECEIVED, WorkStage.AWAKE ->
                    event.copy(stage = if (unknown) WorkStage.UNKNOWN else WorkStage.FAILED)
                WorkStage.PENDING, WorkStage.PROCESSED, WorkStage.DISCARDED, WorkStage.FAILED -> continue
            }
            if (interrupted.stage == WorkStage.UNKNOWN) uncertain = true
            dao.update(interrupted.copy(error = reason, updatedAt = System.currentTimeMillis()))
        }
        return uncertain
    }

    /** Each independent reviewer must receive the same version, even if a file changes between calls. */
    internal suspend fun pinReviewRead(
        task: WorkTask,
        parentAttempt: Int,
        identity: String,
        digest: String,
    ): Boolean = db.withTransaction {
        val active = running(task) ?: return@withTransaction false
        val owner = active.parentId ?: return@withTransaction false
        if (!active.independent || dao.attempt(owner, parentAttempt) == null) return@withTransaction false
        val id = key("review-read", parentAttempt.toString(), identity)
        val existing = dao.operation(owner, id)
        if (existing != null) return@withTransaction existing.parametersHash == digest
        dao.insert(WorkOperation(
            owner, id, parentAttempt, "review_read", digest, task.id, WorkStage.PROCESSED, System.currentTimeMillis(),
        ))
        true
    }

    // A local observation has no send/ack window. Store only the existing log reference.
    internal suspend fun linkRecord(task: WorkTask, name: String, recordId: String) = db.withTransaction {
        if (name == "CONTINUATION") {
            if (dao.get(task.id)?.attempt != task.attempt) return@withTransaction
        } else running(task) ?: return@withTransaction
        val id = key(name, task.attempt.toString(), recordId)
        if (dao.operation(task.id, id) == null) {
            dao.insert(WorkOperation(
                task.id, id, task.attempt, name, key(recordId), recordId, WorkStage.PROCESSED, System.currentTimeMillis(),
            ))
        }
    }

    private suspend fun localReceipt(task: WorkTask, id: String, receipt: String) {
        val operation = dao.operation(task.id, id) ?: return
        if (operation.attempt != task.attempt || operation.stage != WorkStage.PENDING) return
        val scope = operation.evidence()?.copy(receipt = receipt)?.let { "call/" + JsonInstant.encodeToString(it) } ?: receipt
        dao.update(operation.copy(stage = WorkStage.PROCESSED, scope = scope, updatedAt = System.currentTimeMillis()))
    }

    // Capture the live service binding at its actual dispatch boundary. A Codemode
    // subcall is not the original operation and must not replace the script's identity.
    internal suspend fun bindExternal(
        task: WorkTask, call: String, action: ExternalAction, label: String, args: JsonObject,
    ): Boolean {
        val original = dao.operation(task.id, call) ?: return true
        val info = original.evidence() ?: return true
        if (info.stableId == BuiltinToolIds.CODEMODE) return true
        val body = args.toString()
        if (original.parametersHash != CliPrompts.hash(body)) return false
        val staged = archive.stage(task.conversationId, task.id, label, body)
        try {
            return db.withTransaction {
                val current = dao.operation(task.id, call)
                if (!canExecute(task) || current == null || current != original || current.stage != WorkStage.SENT || info.external != null) {
                    archive.discard(staged)
                    return@withTransaction false
                }
                val records = dao.operations(task.id)
                // A main-chat approval moves the same call to the next execution segment.
                val approvals = records.filter { it.internalRecord && it.name == "APPROVAL" && it.stage == WorkStage.PROCESSED }
                    .mapTo(hashSetOf()) { it.attempt }
                var start = task.attempt
                while (start - 1 in approvals) start--
                val review = records.lastOrNull { it.isReview && it.name == "REVIEW" && it.attempt in start..task.attempt }
                val choices = review?.let { JsonInstant.decodeFromString<Decision>(it.scope).choices }.orEmpty()
                val repeats = records.filter { candidate ->
                    if (choices[candidate.operationId] != Resolution.REPEAT) return@filter false
                    val signed = candidate.evidence()?.external ?: return@filter false
                    // A reused wire alias may invalidate an offer, never authorize it.
                    candidate.name == original.name || signed.server == action.server && signed.action == action.action
                }
                val allowed = repeats.firstOrNull { candidate ->
                    candidate.stage == WorkStage.UNKNOWN && candidate.evidence()?.external == action &&
                        candidate.parametersHash == staged.sha256 && repeatArguments(candidate) == args &&
                        records.none { it.evidence()?.repeatOf == candidate.operationId }
                }
                if (repeats.isNotEmpty() && allowed == null) {
                    archive.discard(staged)
                    dao.update(current.copy(stage = WorkStage.FAILED, error = "ACCESS_CHANGED", updatedAt = System.currentTimeMillis()))
                    return@withTransaction false
                }
                val version = archive.publish(staged, "TOOL_REQUEST")
                val evidence = info.copy(
                    stableId = "mcp", external = action, target = label, requestVersion = version.id,
                    preview = body.take(240).dropLastWhile { it.isHighSurrogate() }, repeatOf = allowed?.operationId,
                )
                dao.update(current.copy(scope = "call/" + JsonInstant.encodeToString(evidence), updatedAt = System.currentTimeMillis()))
                true
            }
        } catch (failure: Throwable) {
            archive.abandon(staged, failure)
            throw failure
        }
    }

    suspend fun beginOperation(
        task: WorkTask,
        operationId: String,
        name: String,
        parametersHash: String,
        scope: String = "",
        local: Boolean = false,
        arguments: JsonObject? = null,
    ): Boolean {
        val info = if (arguments == null) null else JsonInstant.decodeFromString<ToolEvidence>(scope.removePrefix("call/"))
        val staged = if (info?.repeatable == true) archive.stage(task.conversationId, task.id, name, arguments.toString()) else null
        try {
            return db.withTransaction {
                val active = running(task)
                if (active == null || active.pauseRequested && arguments != null || dao.operation(task.id, operationId) != null) {
                    staged?.let { archive.discard(it) }
                    return@withTransaction false
                }
                val saved = if (staged == null) scope else {
                    check(staged.sha256 == parametersHash)
                    val version = archive.publish(staged, "TOOL_REQUEST")
                    "call/" + JsonInstant.encodeToString(checkNotNull(info).copy(requestVersion = version.id))
                }
                dao.insert(WorkOperation(
                    task.id, operationId, task.attempt, name, parametersHash, saved,
                    if (local) WorkStage.PENDING else WorkStage.SENT, System.currentTimeMillis(),
                ))
                true
            }
        } catch (failure: Throwable) {
            staged?.let { archive.abandon(it, failure) }
            throw failure
        }
    }

    suspend fun settleOperation(
        task: WorkTask,
        operationId: String,
        stage: WorkStage,
        error: String? = null,
        confirmedHash: String? = null,
    ): Boolean = db.withTransaction {
        val operation = dao.operation(task.id, operationId) ?: return@withTransaction false
        if (confirmedHash != null && operation.parametersHash != confirmedHash) return@withTransaction false
        val lateReceipt = operation.stage == WorkStage.UNKNOWN && stage == WorkStage.PROCESSED &&
            operation.parametersHash == confirmedHash
        if (operation.attempt != task.attempt || !lateReceipt && operation.stage !in setOf(WorkStage.SENT, WorkStage.PENDING) ||
            dao.attempt(task.id, task.attempt)?.lease != task.lease
        ) return@withTransaction false
        dao.update(operation.copy(stage = stage, updatedAt = System.currentTimeMillis(), error = error))
        true
    }

    private suspend fun uncertainOperations(task: WorkTask): Boolean {
        var uncertain = false
        for (operation in task.unresolvedOperations(dao.operations(task.id))) {
            if (operation.stage == WorkStage.SENT) {
                dao.update(operation.copy(stage = WorkStage.UNKNOWN, updatedAt = System.currentTimeMillis()))
                uncertain = true
            }
            if (operation.stage == WorkStage.UNKNOWN) uncertain = true
        }
        return uncertain
    }

    suspend fun interrupt(task: WorkTask, reason: String): Boolean = db.withTransaction {
        val current = running(task) ?: return@withTransaction false
        freeze(current, reason)
        true
    }

    internal suspend fun recoverAgyReply(
        id: String,
        attempt: Int,
        sid: String,
        conversationId: String,
        attemptId: String? = null,
    ) = db.withTransaction {
        val task = dao.get(id) ?: return@withTransaction
        if (task.attempt != attempt || task.conversationId != conversationId || task.role != "main" ||
            task.status !in setOf(WorkStatus.INTERRUPTED, WorkStatus.UNKNOWN) || task.resumeStatus != WorkStatus.RUNNING ||
            task.unresolvedOperations(dao.operations(id)).isNotEmpty()) return@withTransaction
        val prior = dao.attempt(id, attempt)?.takeIf { it.sessionId == sid } ?: return@withTransaction
        val batch = inbox(task)
        if (batch.any { it.sentAt == null || it.stage !in setOf(WorkStage.UNKNOWN, WorkStage.PROCESSED) }) return@withTransaction
        val deliveryRecord = dao.operation(id, deliveryKey(task))
        val proof = deliveryRecord?.deliveryProof()
        if (deliveryRecord != null) {
            if (proof == null || proof.session != sid || proof.connection != prior.connectionId ||
                attemptId != null && proof.request != attemptId ||
                batch.associate { it.id to it.versionId } != proof.events ||
                proof.items.any { item ->
                    val version = dao.version(item.versionId)
                    item.attempt != attempt || version == null || version.sha256 != item.sha256 || version.bytes != item.totalBytes
                }
            ) return@withTransaction
        }
        val now = System.currentTimeMillis()
        for (event in batch) {
            if (event.stage == WorkStage.PROCESSED) continue
            // Consume any saved per-item delivery observation (including non-settled) to keep
            // coverage strictly truthful; advance workflow stage to PROCESSED so a task with a
            // trusted final reply finishes normally and never re-claims the original batch.
            val verified = proof?.items?.singleOrNull {
                it.kind == "text" && it.eventId == event.id && it.versionId == event.versionId &&
                    it.coverage != WorkCoverage.UNKNOWN
            }
            dao.update(event.copy(
                stage = WorkStage.PROCESSED,
                coverage = verified?.coverage ?: event.coverage,
                sentBytes = if (verified != null) verified.retainedBytes else event.sentBytes,
                receivedAt = event.receivedAt ?: now,
                awakenedAt = event.awakenedAt ?: now,
                processedAt = now,
                updatedAt = now,
                error = null,
            ))
        }
        val active = change(task.copy(status = WorkStatus.RUNNING, lease = prior.lease, resumeStatus = null, error = null))
        if (active.waitIds.isNotEmpty() || active.questionId != null || dao.pending(active.id).any { it.wake }) {
            rest(active)
        } else {
            closeSegment(active, WorkStatus.COMPLETED)
            active.draftId?.let { dao.version(it) }?.let { archive.discard(it) }
            val complete = change(active.copy(
                status = WorkStatus.COMPLETED, resultId = null, draftId = null,
                lease = null, pauseRequested = false,
            ))
            notifyWaiters(complete)
        }
    }

    suspend fun freezeOnStart() = db.withTransaction {
        archive.discardAbandoned()
        // Releases before the local commit protocol used the outer call id for API messages.
        // Reconcile only a matching receipt. A tool name by itself proves nothing.
        for (operation in dao.unsettledContacts()) {
            val info = operation.evidence()
            if (info != null && info.stableId != "coordinate") continue
            // DB60 used the bridge request id for the outer AGY record, but prefixed
            // the letter with its attempt. Require one exact event in either representation.
            val positions = if (info == null && dao.get(operation.taskId)?.backend?.startsWith("AGY") == true)
                listOf(operation.operationId, "${operation.attempt}:${operation.operationId}") else listOf(operation.operationId)
            val event = dao.deliveries(operation.taskId).singleOrNull { letter ->
                letter.senderId == operation.taskId && letter.requestHash != null &&
                    positions.any { position -> letter.id == key("mail", letter.senderId, letter.targetId, position) }
            }
            val settled = when {
                event != null -> operation.copy(stage = WorkStage.PROCESSED, error = null,
                    scope = info?.let { "call/" + JsonInstant.encodeToString(it.copy(receipt = event.id)) } ?: event.id)
                info?.stableId == "coordinate" && operation.stage == WorkStage.PENDING ->
                    operation.copy(stage = WorkStage.FAILED, error = "CONTACT_NOT_SENT")
                else -> continue
            }
            dao.update(settled.copy(updatedAt = System.currentTimeMillis()))
        }
        freezeOpen(dao.active(), "PROCESS_INTERRUPTED")
    }

    internal suspend fun freezeDeletedChat(conversationId: String) = db.withTransaction {
        freezeOpen(dao.unfinished(conversationId), "CHAT_DELETED")
    }

    private suspend fun freezeOpen(tasks: List<WorkTask>, reason: String) {
        for (task in tasks) {
            if (task.awaitingApproval ||
                task.status in listOf(WorkStatus.QUEUED, WorkStatus.RUNNING, WorkStatus.SLEEPING, WorkStatus.STOPPING)
            ) {
                freeze(task, reason)
            }
        }
    }

    internal suspend fun invalidateHistory(task: WorkTask, retain: Boolean = false) {
        val reason = "原派发消息已编辑、删除或不在当前分支。成果保留，未投递。"
        if (retain) {
            if (task.status in setOf(WorkStatus.QUEUED, WorkStatus.RUNNING, WorkStatus.SLEEPING, WorkStatus.STOPPING) ||
                task.awaitingApproval
            ) freeze(task, reason)
            return
        }
        if (task.role == "main" && task.backend.startsWith("AGY")) {
            if (task.status == WorkStatus.UNKNOWN) return
            val inFlight = task.lease != null
            val sent = inFlight && interruptDeliveries(task, reason, unknown = true)
            val uncertain = inFlight && uncertainOperations(task)
            val waiting = task.waitIds.isNotEmpty() || task.questionId != null
            val status = when {
                sent || uncertain -> WorkStatus.UNKNOWN
                task.status == WorkStatus.PAUSED || task.status == WorkStatus.INTERRUPTED -> task.status
                waiting -> WorkStatus.SLEEPING
                else -> WorkStatus.FAILED
            }
            if (inFlight) closeSegment(task, status, reason)
            val updated = change(task.copy(status = status, lease = null, error = reason))
            if (status == WorkStatus.SLEEPING) evaluate(updated)
            return
        }
        if (task.lease != null) {
            interruptDeliveries(task, reason, unknown = true)
            uncertainOperations(task)
            closeSegment(task, WorkStatus.UNKNOWN, reason)
        }
        discardPending(task, System.currentTimeMillis())
        change(task.copy(
            status = WorkStatus.UNKNOWN, lease = null, pauseRequested = false, resumeStatus = null,
            waitIds = emptyList(), waitAny = false, questionId = null, error = reason,
        ))
    }

    private suspend fun freeze(task: WorkTask, reason: String) {
        closeDecisions(task)
        val running = task.status == WorkStatus.RUNNING || task.status == WorkStatus.STOPPING
        val agy = task.backend.startsWith("AGY") ||
            dao.operations(task.id).any { it.internalRecord && it.name == "AGY_DELIVERY" }
        // AGY pending-approval freeze never advances inbox deliveries to PROCESSED;
        // submitted-unsettled items freeze to UNKNOWN while explicitly unwritten CLAIMED items return to PENDING.
        val pending = running && !agy && task.role == "main" && dao.operations(task.id).any {
            it.attempt == task.attempt && it.isPendingApproval
        }
        val processed = pending && inbox(task).all { it.stage == WorkStage.AWAKE } &&
            advanceDelivery(task, WorkStage.PROCESSED)
        val deliveryUnknown = running && !processed && interruptDeliveries(task, reason, unknown = true)
        val operationUnknown = running && uncertainOperations(task)
        val status = if (deliveryUnknown || operationUnknown || task.status == WorkStatus.STOPPING) {
            WorkStatus.UNKNOWN
        } else WorkStatus.INTERRUPTED
        if (running) closeSegment(task, status, reason)
        change(task.copy(
            status = status, lease = null, pauseRequested = false, resumeStatus = task.status, error = reason,
        ))
    }

    suspend fun previewTree(id: String): List<WorkTask> = db.withTransaction {
        val root = dao.get(id) ?: return@withTransaction emptyList()
        root.controlTree(dao.list(root.conversationId))
    }

    suspend fun control(
        id: String,
        attempt: Int,
        revision: Long,
        operationId: String,
        action: WorkAction,
        scope: Map<String, Long>? = null,
        evidence: String? = null,
    ): List<WorkTask>? = db.withTransaction {
        val task = dao.get(id) ?: return@withTransaction null
        val op = key("control", operationId)
        val ordinary = key(action.name, attempt.toString(), revision.toString(), JsonInstant.encodeToString(scope?.toSortedMap()?.toMap()))
        val hash = if (evidence != null) key(ordinary, evidence) else ordinary
        dao.operation(id, op)?.let {
            return@withTransaction if (it.parametersHash == hash) emptyList() else null
        }
        if (task.attempt != attempt || action != WorkAction.STOP_TREE && task.revision != revision) return@withTransaction null
        if (evidence != null && (action != WorkAction.RESUME || reviewOf(task).key != evidence)) return@withTransaction null
        val changed = when (action) {
            WorkAction.STOP -> {
                if (task.status.terminal || task.status == WorkStatus.STOPPING) return@withTransaction null
                listOf(stopRequest(task))
            }
            WorkAction.STOP_TREE -> {
                val tree = task.controlTree(dao.list(task.conversationId))
                if (scope != tree.associate { it.id to it.revision }) return@withTransaction null
                tree.filter { !it.status.terminal && it.status != WorkStatus.STOPPING }.map { stopRequest(it) }
            }
            WorkAction.DETACH -> {
                if (task.controlParentId == null || task.status.terminal || task.status == WorkStatus.STOPPING) {
                    return@withTransaction null
                }
                val detached = change(task.copy(controlParentId = null))
                val parent = dao.get(task.controlParentId)
                if (parent != null && task.id in parent.waitIds) {
                    val next = change(parent.copy(waitIds = parent.waitIds - task.id))
                    if (next.waitIds.isEmpty()) {
                        dao.insert(WorkDelivery(
                            id = key("detach", task.id, next.id), senderId = task.id, targetId = next.id,
                            kind = WorkKind.MESSAGE, versionId = null, createdAt = System.currentTimeMillis(),
                            goalRevision = next.goalRevision, wake = next.autoWake, error = "DETACHED",
                        ))
                    }
                    if (next.status == WorkStatus.SLEEPING) evaluate(next)
                }
                listOf(detached)
            }
            WorkAction.PAUSE -> {
                val paused = when (task.status) {
                    WorkStatus.RUNNING -> change(task.copy(pauseRequested = true))
                    WorkStatus.QUEUED, WorkStatus.SLEEPING ->
                        change(task.copy(status = WorkStatus.PAUSED, resumeStatus = task.status))
                    else -> return@withTransaction null
                }
                listOf(paused)
            }
            WorkAction.RESUME -> if (task.status == WorkStatus.RUNNING && task.pauseRequested && task.error == "WAITING_TOOL") {
                listOf(change(task.copy(pauseRequested = false)))
            } else {
                if (task.awaitingApproval || task.status !in listOf(WorkStatus.PAUSED, WorkStatus.INTERRUPTED)) {
                    return@withTransaction null
                }
                val status = when {
                    task.resumeStatus == WorkStatus.PAUSED -> WorkStatus.PAUSED
                    task.resumeStatus == WorkStatus.SLEEPING -> WorkStatus.SLEEPING
                    task.resumeStatus == WorkStatus.RUNNING &&
                        (task.waitIds.isNotEmpty() || task.questionId != null) -> WorkStatus.SLEEPING
                    else -> WorkStatus.QUEUED
                }
                val resumed = change(task.copy(
                    status = status, resumeStatus = null,
                    error = "AWAITING_APPROVAL".takeIf { status == WorkStatus.PAUSED },
                ))
                listOf(if (status == WorkStatus.SLEEPING) evaluate(resumed) else resumed)
            }
            WorkAction.WAKE -> {
                if (task.status != WorkStatus.SLEEPING || task.questionId != null) return@withTransaction null
                listOf(evaluate(task, manual = true))
            }
            WorkAction.RETRY -> {
                if (task.status != WorkStatus.FAILED) return@withTransaction null
                if (task.resumeStatus == WorkStatus.COMPLETED) {
                    if (!task.pendingPublication) return@withTransaction null
                    val draft = checkNotNull(dao.version(checkNotNull(task.draftId)))
                    val result = archive.publish(draft, "DOCUMENT")
                    val complete = change(task.copy(
                        status = WorkStatus.COMPLETED, resultId = result.id,
                        draftId = null, error = null, resumeStatus = null,
                    ))
                    notifyWaiters(complete)
                    listOf(complete)
                } else {
                    if (uncertainOperations(task)) return@withTransaction null
                    for (event in inbox(task)) {
                        if (event.stage == WorkStage.FAILED && event.sentAt == null && event.receivedAt == null) {
                            dao.update(event.copy(
                                stage = WorkStage.PENDING, attempt = null, sentAt = null, sentBytes = null,
                                coverage = WorkCoverage.UNKNOWN, updatedAt = System.currentTimeMillis(), error = null,
                            ))
                        }
                    }
                    listOf(change(task.copy(status = WorkStatus.QUEUED, error = null)))
                }
            }
        }
        dao.insert(WorkOperation(
            id, op, attempt, action.name, hash, "", WorkStage.PROCESSED, System.currentTimeMillis(),
        ))
        changed
    }

    private suspend fun closeDecisions(task: WorkTask) {
        if (task.error != "WAITING_TOOL") return
        for (item in dao.operations(task.id)) {
            if (item.stage == WorkStage.PENDING && (item.operationId.startsWith("decision/") || item.error == "WAITING_TOOL")) {
                dao.update(item.copy(stage = WorkStage.DISCARDED, updatedAt = System.currentTimeMillis(),
                    error = "APPROVAL_EXPIRED"))
            }
        }
    }

    private suspend fun discardPending(task: WorkTask, now: Long) {
        closeDecisions(task)
        for (op in dao.operations(task.id)) {
            if (op.attempt == task.attempt && op.isPendingApproval) {
                dao.update(op.copy(stage = WorkStage.DISCARDED, updatedAt = now))
            }
        }
        for (event in dao.pending(task.id)) {
            dao.update(event.copy(stage = WorkStage.DISCARDED, updatedAt = now))
        }
    }

    private suspend fun stopRequest(task: WorkTask): WorkTask {
        val status = if (task.status == WorkStatus.RUNNING) WorkStatus.STOPPING else WorkStatus.STOPPED
        val stopped = change(task.copy(
            status = status, pauseRequested = false, waitIds = emptyList(), waitAny = false, questionId = null,
            resumeStatus = null, error = if (task.awaitingApproval || task.error == "WAITING_TOOL") null else task.error,
        ))
        discardPending(task, stopped.updatedAt)
        if (status == WorkStatus.STOPPED) notifyWaiters(stopped)
        return stopped
    }

    suspend fun stopped(task: WorkTask, unknown: Boolean = false): Boolean = db.withTransaction {
        val current = dao.get(task.id) ?: return@withTransaction false
        if (current.status !in listOf(WorkStatus.STOPPING, WorkStatus.RUNNING) ||
            current.attempt != task.attempt || current.lease != task.lease
        ) return@withTransaction false
        closeDecisions(current)
        val uncertain = uncertainOperations(current) || unknown
        val status = if (uncertain) WorkStatus.UNKNOWN else WorkStatus.STOPPED
        val reason = if (uncertain) "CANCEL_UNCONFIRMED" else "USER_STOPPED"
        interruptDeliveries(current, reason, unknown)
        closeSegment(current, status, reason)
        val stopped = change(current.copy(
            status = status, lease = null, pauseRequested = false, waitIds = emptyList(), waitAny = false,
            questionId = null, error = reason,
        ))
        notifyWaiters(stopped)
        true
    }
}

private val WorkOperation.savedDecision: Boolean
    get() = internalRecord && name == "APPROVAL" && stage == WorkStage.PROCESSED && error == "DECISION_STORED"

private val WorkOperation.isPendingApproval: Boolean
    get() = internalRecord && name == "APPROVAL" && stage == WorkStage.PENDING

internal val WorkOperation.expiredCall: Boolean
    get() = error == "APPROVAL_EXPIRED" && stage == WorkStage.DISCARDED && operationId.startsWith("$attempt:")

internal fun String.callPosition(attempt: Int): String = when {
    startsWith("native:$attempt:") -> "native:" + removePrefix("native:$attempt:")
    else -> removePrefix("$attempt:")
}

internal fun WorkOperation.evidence(): WorkLedger.ToolEvidence? =
    if (scope.startsWith("call/")) runCatching {
        JsonInstant.decodeFromString<WorkLedger.ToolEvidence>(scope.removePrefix("call/"))
    }.getOrNull() else null

internal val WorkOperation.internalRecord: Boolean
    get() = !scope.startsWith("call/") && !operationId.startsWith("native:") && !operationId.startsWith("$attempt:")

internal val WorkOperation.isReview: Boolean
    get() = operationId.startsWith("review/") && (name == "REVIEW" || name == "REVIEW_NOTE") && stage == WorkStage.PROCESSED

internal fun WorkTask.unresolvedOperations(operations: List<WorkOperation>): List<WorkOperation> {
    val reviewed = operations.filter { it.isReview }
        .flatMapTo(hashSetOf()) { JsonInstant.decodeFromString<WorkLedger.Decision>(it.scope).choices
            .filterValues { choice -> choice != WorkLedger.Resolution.HOLD }.keys }
    return operations.filter {
        it.taskId == id && it.operationId !in reviewed && it.stage in setOf(WorkStage.SENT, WorkStage.UNKNOWN) &&
            (it.attempt == attempt || status == WorkStatus.UNKNOWN)
    }
}

internal val WorkTask.awaitingApproval: Boolean
    get() = status == WorkStatus.PAUSED && error == "AWAITING_APPROVAL"

private val WorkTask.pendingPublication: Boolean
    get() = status == WorkStatus.FAILED && resumeStatus == WorkStatus.COMPLETED &&
        draftId != null && error?.startsWith("SAVE_FAILED:") == true

internal fun WorkTask.actions(hasChildren: Boolean): List<WorkAction> = buildList {
    when (status) {
        WorkStatus.QUEUED -> add(WorkAction.PAUSE)
        WorkStatus.RUNNING -> if (!pauseRequested) add(WorkAction.PAUSE)
            else if (error == "WAITING_TOOL") add(WorkAction.RESUME)
        WorkStatus.SLEEPING -> {
            if (questionId == null) add(WorkAction.WAKE)
            add(WorkAction.PAUSE)
        }
        WorkStatus.INTERRUPTED -> add(WorkAction.RESUME)
        WorkStatus.PAUSED -> if (!awaitingApproval) add(WorkAction.RESUME)
        WorkStatus.FAILED -> if (resumeStatus != WorkStatus.COMPLETED || pendingPublication) add(WorkAction.RETRY)
        WorkStatus.STOPPING, WorkStatus.STOPPED, WorkStatus.COMPLETED, WorkStatus.UNKNOWN -> Unit
    }
    if (!status.terminal && status != WorkStatus.STOPPING) {
        if (controlParentId != null) add(WorkAction.DETACH)
        add(WorkAction.STOP)
    }
    if (hasChildren) add(WorkAction.STOP_TREE)
}

internal fun WorkTask.controlTree(tasks: List<WorkTask>): List<WorkTask> {
    val children = tasks.groupBy { it.controlParentId }
    val queue = ArrayDeque<WorkTask>()
    queue.addLast(this)
    return buildList {
        while (queue.isNotEmpty()) {
            val task = queue.removeFirst()
            if (task.id == this@controlTree.id || !task.status.terminal) add(task)
            queue.addAll(children[task.id].orEmpty())
        }
    }
}

internal fun WorkTask.canWaitFor(ids: List<String>, tasks: Map<String, WorkTask>): Boolean {
    val visited = mutableSetOf<String>()
    val queue = ArrayDeque(ids)
    while (queue.isNotEmpty()) {
        val next = queue.removeFirst()
        if (!visited.add(next)) continue
        val member = tasks[next] ?: return false
        if (member.id == id || member.conversationId != conversationId || member.anchor != anchor) return false
        if (parentId != null && member.parentId == parentId && (independent || member.independent)) return false
        queue.addAll(member.waitIds)
    }
    return true
}

internal fun WorkTask.selectResults(members: List<WorkTask>, manual: Boolean): List<WorkTask>? {
    if (members.isEmpty()) return null
    if (manual) return members.filter { it.status.terminal && !it.pendingPublication }
    if (waitAny) {
        members.filter { it.status == WorkStatus.COMPLETED && it.resultId != null }
            .minByOrNull { it.updatedAt }?.let { return listOf(it) }
    }
    return members.takeIf { it.all { member -> member.status.terminal && !member.pendingPublication } }
}

internal fun WorkDelivery.advance(next: WorkStage, now: Long): WorkDelivery? {
    val advanced = when {
        stage == WorkStage.CLAIMED && next == WorkStage.SENT -> copy(sentAt = now)
        stage == WorkStage.SENT && next == WorkStage.RECEIVED -> copy(receivedAt = now)
        stage == WorkStage.RECEIVED && next == WorkStage.AWAKE -> copy(awakenedAt = now)
        stage == WorkStage.AWAKE && next == WorkStage.PROCESSED -> copy(processedAt = now)
        else -> return null
    }
    return advanced.copy(stage = next, updatedAt = now)
}

package me.rerere.rikkihub.data.board

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.model.Conversation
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
    suspend fun attempts(id: String) = dao.attempts(id)
    suspend fun operations(id: String) = dao.operations(id)
    suspend fun deliveries(id: String) = dao.deliveries(id)
    suspend fun inbox(task: WorkTask) = dao.inbox(task.id, task.attempt)
    suspend fun input(task: WorkTask) = archive.text(task.inputId)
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
        val fingerprint = archive.fingerprint(text)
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

    private fun key(vararg fields: String?): String =
        MessageDigest.getInstance("SHA-256").digest(JsonInstant.encodeToString(fields.toList()).toByteArray()).toHexString()

    private suspend fun change(task: WorkTask): WorkTask {
        val next = task.copy(revision = task.revision + 1, updatedAt = System.currentTimeMillis())
        dao.update(next)
        return next
    }

    private suspend fun running(task: WorkTask): WorkTask? = dao.get(task.id)?.takeIf {
        it.status == WorkStatus.RUNNING && it.lease == task.lease && it.attempt == task.attempt
    }

    suspend fun enqueue(
        spec: Spec,
        operationId: String,
        parent: WorkTask? = null,
        wait: Boolean = false,
    ): WorkTask = checkNotNull(accept(spec, operationId, parent, wait, start = false))

    suspend fun enqueueStarted(spec: Spec, operationId: String): WorkTask? =
        accept(spec, operationId, parent = null, wait = false, start = true)

    private suspend fun accept(
        spec: Spec,
        operationId: String,
        parent: WorkTask?,
        wait: Boolean,
        start: Boolean,
    ): WorkTask? {
        val operationKey = key(parent?.id, operationId)
        val fingerprint = archive.fingerprint(spec.input)
        val requestHash = key(
            spec.anchor, spec.role, spec.label, spec.backend, spec.payload, spec.contextKey, fingerprint.first,
            spec.independent.toString(), spec.autoWake.toString(), wait.toString(),
        )
        dao.find(spec.conversationId, operationKey)?.let {
            require(it.requestHash == requestHash) { "Operation already accepted with different parameters" }
            return if (start) null else it
        }
        val staged = archive.stage(spec.conversationId, spec.id, spec.label, spec.input, fingerprint)
        return db.withTransaction {
            dao.find(spec.conversationId, operationKey)?.let {
                archive.discard(staged)
                return@withTransaction if (start || it.requestHash != requestHash) null else it
            }
            val owner = parent?.let { running(it) }
            if (parent != null && (owner == null || spec.conversationId != owner.conversationId)) {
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
            if (owner != null && wait) change(owner.copy(waitIds = owner.waitIds + task.id))
            if (start) startSegment(task) else task
        }
    }

    suspend fun claim(id: String): WorkTask? = db.withTransaction {
        val task = dao.get(id)?.takeIf { it.status == WorkStatus.QUEUED } ?: return@withTransaction null
        val active = startSegment(task)
        if (dao.operations(task.id).any { it.attempt == active.attempt && it.name == "RESUME_TEXT" }) return@withTransaction active
        for (event in dao.pending(task.id)) {
            dao.update(event.copy(stage = WorkStage.CLAIMED, attempt = active.attempt, updatedAt = active.updatedAt))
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

    suspend fun history(task: WorkTask): String? =
        dao.history(task.id, task.attempt)?.historyId?.let { archive.text(it) }

    suspend fun storeHistory(task: WorkTask, text: String): Boolean {
        val staged = archive.stage(task.conversationId, task.id, task.label, text)
        return db.withTransaction {
            if (running(task) == null) {
                archive.discard(staged)
                return@withTransaction false
            }
            val previous = dao.history(task.id, task.attempt)
            val active = checkNotNull(dao.attempt(task.id, task.attempt))
            val history = archive.publish(staged, "HISTORY")
            dao.update(active.copy(historyId = history.id))
            if (previous != null && previous.attempt != active.attempt) dao.update(previous.copy(historyId = null))
            previous?.historyId?.let { dao.version(it) }?.let { archive.discard(it) }
            true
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
            val piece = dao.operations(task.id).lastOrNull { it.name == "CONTINUATION" }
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

    suspend fun declareWait(task: WorkTask, ids: Collection<String>, any: Boolean = false): Boolean =
        db.withTransaction {
            val active = running(task) ?: return@withTransaction false
            val tasks = dao.list(task.conversationId).associateBy { it.id }
            val selected = ids.distinct()
            if (!active.canWaitFor(selected, tasks)) return@withTransaction false
            // "All children" can include a previous batch. Never re-arm a consumed event.
            val members = selected.filterNot { id ->
                val member = tasks.getValue(id)
                member.status.terminal && dao.delivery(resultKey(member, active))?.attempt != null
            }
            if (members.isEmpty()) return@withTransaction false
            change(active.copy(waitIds = members, waitAny = any))
            true
        }

    private suspend fun closeSegment(task: WorkTask, status: WorkStatus, error: String? = null) {
        val attempt = checkNotNull(dao.attempt(task.id, task.attempt))
        dao.update(attempt.copy(
            status = status, finishedAt = System.currentTimeMillis(), waitIds = task.waitIds, error = error,
        ))
    }

    private suspend fun settleInbox(active: WorkTask): Boolean {
        val events = inbox(active)
        if (events.all { it.stage == WorkStage.PROCESSED }) return true
        if (events.all { it.stage == WorkStage.AWAKE }) return advanceDelivery(active, WorkStage.PROCESSED)
        val uncertain = events.any { it.stage != WorkStage.CLAIMED }
        deliveryFailed(active, if (uncertain) "DELIVERY_UNCONFIRMED" else "DELIVERY_NOT_SENT", uncertain)
        return false
    }

    suspend fun awaitApproval(task: WorkTask, messageId: String): Boolean = db.withTransaction {
        val active = running(task) ?: return@withTransaction false
        if (active.role != "main" || !settleInbox(active)) return@withTransaction false
        val operation = key("approval", active.attempt.toString(), messageId)
        dao.insert(WorkOperation(
            active.id, operation, active.attempt, "APPROVAL", key(messageId), messageId,
            WorkStage.PENDING, System.currentTimeMillis(),
        ))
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

    suspend fun approvalCurrent(conversationId: String, messageId: String): Boolean = db.withTransaction {
        val records = dao.approvals(conversationId, messageId)
        records.isEmpty() || pendingApproval(records) != null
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
            it.attempt == task.attempt && it.name == "APPROVAL" && it.stage == WorkStage.DISCARDED
        }?.scope
    }

    suspend fun park(task: WorkTask): Boolean = db.withTransaction {
        val active = running(task) ?: return@withTransaction false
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
            val fingerprint = if (staged == null) archive.fingerprint(text) else null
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
            if (active == null || !settleInbox(active)) {
                staged?.let { archive.discard(it) }
                return@withTransaction false
            }
            if (active.waitIds.isNotEmpty() || active.questionId != null || dao.pending(active.id).any { it.wake }) {
                val waiting = if (staged == null) active else {
                    active.draftId?.let { dao.version(it) }?.let { archive.discard(it) }
                    active.copy(draftId = archive.publish(staged, "DRAFT").id)
                }
                rest(waiting)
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
        val uncertain = interruptDeliveries(active, reason, unknown)
        val status = if (unknown || uncertain || uncertainOperations(active)) WorkStatus.UNKNOWN else WorkStatus.FAILED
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
                if (dao.delivery(event) == null) {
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
            waitAny = !consume && task.waitAny, questionId = if (manual) null else task.questionId,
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
        val fingerprint = archive.fingerprint(text)
        val requestHash = key(kind.name, questionId, wake.toString(), fingerprint.first)
        dao.delivery(eventId)?.let { return it.takeIf { it.requestHash == requestHash } }
        val staged = archive.stage(target.conversationId, target.id, sender?.label.orEmpty(), text, fingerprint)
        return db.withTransaction {
            dao.delivery(eventId)?.let {
                archive.discard(staged)
                return@withTransaction it.takeIf { it.requestHash == requestHash }
            }
            val source = sender?.let { running(it) }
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
            if (recipient == null || original?.attempt != target.attempt || recipient.status.terminal ||
                recipient.status == WorkStatus.STOPPING || sender != null && source == null ||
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
                wake = wake || kind != WorkKind.MESSAGE,
            )
            dao.insert(letter)
            if (kind == WorkKind.QUESTION) change(checkNotNull(source).copy(questionId = letter.id))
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

    suspend fun markSent(
        task: WorkTask,
        coverage: WorkCoverage = WorkCoverage.UNKNOWN,
        sentBytes: Map<String, Long> = emptyMap(),
    ): SendDecision = db.withTransaction {
        val active = running(task) ?: return@withTransaction SendDecision.REJECTED
        val now = System.currentTimeMillis()
        val claimed = inbox(active)
        if (claimed.any { it.stage != WorkStage.CLAIMED }) return@withTransaction SendDecision.REJECTED
        if (active.goalRevision != task.goalRevision) {
            // The prompt still contains the old goal. Hand the entire unsent batch back to
            // the queue so the next claim includes both the amendment and the earlier mail.
            for (event in claimed) {
                dao.update(event.copy(stage = WorkStage.PENDING, attempt = null, updatedAt = now))
            }
            val status = if (active.pauseRequested) WorkStatus.PAUSED else WorkStatus.QUEUED
            closeSegment(active, status)
            change(active.copy(
                status = status, lease = null, pauseRequested = false,
                resumeStatus = WorkStatus.QUEUED.takeIf { status == WorkStatus.PAUSED },
            ))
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
                count == total -> WorkCoverage.FULL
                count == 0L -> WorkCoverage.REFERENCE
                else -> WorkCoverage.PARTIAL
            }
            sent.copy(coverage = actual, sentBytes = count)
        }
        for (event in events) dao.update(event)
        SendDecision.SENT
    }

    internal suspend fun confirmRead(task: WorkTask, eventId: String, version: WorkVersion, bytes: Long): Boolean =
        db.withTransaction {
            val active = running(task) ?: return@withTransaction false
            val event = dao.delivery(eventId) ?: return@withTransaction false
            if (event.targetId != active.id || event.attempt != active.attempt || event.stage != WorkStage.SENT ||
                event.versionId != version.id || dao.version(version.id)?.sha256 != version.sha256
            ) return@withTransaction false
            dao.update(event.copy(
                coverage = if (bytes == version.bytes) WorkCoverage.FULL else WorkCoverage.PARTIAL,
                sentBytes = bytes,
            ))
            true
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
        val status = if (unknown || uncertainOperations(active)) WorkStatus.UNKNOWN else WorkStatus.FAILED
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

    suspend fun beginOperation(
        task: WorkTask,
        operationId: String,
        name: String,
        parametersHash: String,
        scope: String = "",
    ): Boolean = db.withTransaction {
        running(task) ?: return@withTransaction false
        if (dao.operation(task.id, operationId) != null) return@withTransaction false
        dao.insert(WorkOperation(
            task.id, operationId, task.attempt, name, parametersHash, scope, WorkStage.SENT, System.currentTimeMillis(),
        ))
        true
    }

    suspend fun settleOperation(
        task: WorkTask,
        operationId: String,
        stage: WorkStage,
        error: String? = null,
    ): Boolean = db.withTransaction {
        val operation = dao.operation(task.id, operationId) ?: return@withTransaction false
        if (operation.attempt != task.attempt || operation.stage != WorkStage.SENT ||
            dao.attempt(task.id, task.attempt)?.lease != task.lease
        ) return@withTransaction false
        dao.update(operation.copy(stage = stage, updatedAt = System.currentTimeMillis(), error = error))
        true
    }

    private suspend fun uncertainOperations(task: WorkTask): Boolean {
        var uncertain = false
        for (operation in dao.operations(task.id)) {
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

    internal suspend fun recoverAgyReply(id: String, attempt: Int, sid: String, conversationId: String) {
        val task = dao.get(id) ?: return
        if (task.attempt != attempt || task.conversationId != conversationId || task.role != "main" ||
            task.status !in setOf(WorkStatus.INTERRUPTED, WorkStatus.UNKNOWN) || task.resumeStatus != WorkStatus.RUNNING ||
            dao.operations(id).any { it.stage == WorkStage.UNKNOWN || it.stage == WorkStage.SENT }) return
        val prior = dao.attempt(id, attempt)?.takeIf { it.sessionId == sid } ?: return
        val batch = inbox(task)
        if (batch.any { it.sentAt == null || it.stage !in setOf(WorkStage.UNKNOWN, WorkStage.PROCESSED) }) return
        val now = System.currentTimeMillis()
        for (event in batch) {
            if (event.stage == WorkStage.PROCESSED) continue
            dao.update(event.copy(stage = WorkStage.PROCESSED, receivedAt = event.receivedAt ?: now,
                awakenedAt = event.awakenedAt ?: now, processedAt = now, updatedAt = now, error = null))
        }
        val active = change(task.copy(status = WorkStatus.RUNNING, lease = prior.lease, resumeStatus = null, error = null))
        finishSegment(active, null)
    }

    suspend fun freezeOnStart() = db.withTransaction {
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

    internal suspend fun invalidateHistory(task: WorkTask) {
        val reason = "原派发消息已编辑、删除或不在当前分支。成果保留，未投递。"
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
        val running = task.status == WorkStatus.RUNNING || task.status == WorkStatus.STOPPING
        val deliveryUnknown = running && interruptDeliveries(task, reason, unknown = true)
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
    ): List<WorkTask>? = db.withTransaction {
        val task = dao.get(id) ?: return@withTransaction null
        val op = key("control", operationId)
        val hash = key(action.name, attempt.toString(), revision.toString(), JsonInstant.encodeToString(scope?.toSortedMap()?.toMap()))
        dao.operation(id, op)?.let {
            return@withTransaction if (it.parametersHash == hash) emptyList() else null
        }
        if (task.attempt != attempt || task.revision != revision) return@withTransaction null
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
            WorkAction.RESUME -> {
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
                if (task.status != WorkStatus.SLEEPING) return@withTransaction null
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
                        if (event.stage == WorkStage.FAILED && event.receivedAt == null) {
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

    private suspend fun discardPending(task: WorkTask, now: Long) {
        if (task.awaitingApproval || task.resumeStatus == WorkStatus.PAUSED) {
            for (op in dao.operations(task.id)) {
                if (op.attempt == task.attempt && op.name == "APPROVAL" && op.stage == WorkStage.PENDING) {
                    dao.update(op.copy(stage = WorkStage.DISCARDED, updatedAt = now))
                }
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
            resumeStatus = null, error = if (task.awaitingApproval) null else task.error,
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
        val status = if (unknown) WorkStatus.UNKNOWN else WorkStatus.STOPPED
        val reason = if (unknown) "CANCEL_UNCONFIRMED" else "USER_STOPPED"
        interruptDeliveries(current, reason, unknown)
        uncertainOperations(current)
        closeSegment(current, status, reason)
        val stopped = change(current.copy(
            status = status, lease = null, pauseRequested = false, waitIds = emptyList(), waitAny = false,
            questionId = null, error = reason,
        ))
        notifyWaiters(stopped)
        true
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
        WorkStatus.SLEEPING -> {
            add(WorkAction.WAKE)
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

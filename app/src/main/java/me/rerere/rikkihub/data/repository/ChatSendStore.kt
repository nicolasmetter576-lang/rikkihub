package me.rerere.rikkihub.data.repository

import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.entity.ChatSendInputEntity
import me.rerere.rikkihub.data.db.entity.OperationReceiptEntity
import me.rerere.rikkihub.data.files.extractUploadRelativePath
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.localFileUrls
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.HistoryChoice
import me.rerere.rikkihub.service.WorkspaceTarget
import me.rerere.rikkihub.service.forkPrefixStamps
import me.rerere.rikkihub.service.queuedHoldReason
import me.rerere.rikkihub.utils.JsonInstant
import kotlin.uuid.Uuid

private val unwrittenPhases = setOf("QUEUED", "HELD", "EDITING", "PREPARING", "ATTACHED")

/** The receipt holds ownership only. Once attached, the message node owns the only copy of the input. */
internal class ChatSendStore(private val database: AppDatabase) {
    private val dao get() = database.operationReceiptDao()

    @Serializable
    data class Target(
        val id: Uuid,
        val runId: Uuid,
        val answer: Boolean,
        val destination: String,
        val prefixLength: Int,
        val prefix: String,
        val branch: String,
        val model: Uuid?,
        val effort: String?,
        val containsQuote: Boolean,
        val files: Map<String, String>,
        val web: Uuid?,
        val needsReview: Boolean,
        val attachedDigest: String? = null,
        val attachedFiles: Map<String, String>? = null,
        @kotlinx.serialization.Transient val attached: Boolean = false,
        val workspace: WorkspaceTarget? = null,
        val historyChoice: HistoryChoice? = null,
        val holdReason: String? = null,
        val continuedFrom: Uuid? = null,
        val replyEpoch: Long? = null,
        val forkStamp: String? = null,
        val cliChoiceHash: String? = null,
    ) {
        val operation: Uuid get() = web ?: id

        fun freezeSelection(chat: Conversation): Target = copy(
            replyEpoch = chat.replyEpoch,
            forkStamp = chat.queuedPrefix(prefixLength),
            cliChoiceHash = if (answer) chat.cliSession?.agyChoiceHash() else null,
        )

        // DB62 inputs belong to the original path, which is epoch zero on migration.
        fun matchesSelection(chat: Conversation): Boolean =
            (replyEpoch ?: 0L) == chat.replyEpoch &&
                (cliChoiceHash == null || cliChoiceHash == chat.cliSession?.agyChoiceHash()) &&
                (forkStamp == null || prefixLength <= chat.messageNodes.size && forkStamp == chat.queuedPrefix(prefixLength))

        private fun Conversation.queuedPrefix(length: Int): String? {
            if (length == 0) return null
            // Only delivery status and the output of a preceding background command may settle while we wait.
            val nodes = messageNodes.subList(0, length).map { node ->
                val message = node.currentMessage
                var parts: MutableList<UIMessagePart>? = null
                message.parts.forEachIndexed { index, part ->
                    if (part !is UIMessagePart.Tool) return@forEachIndexed
                    val acp = part.metadata?.get(AcpParts.META_KEY) as? JsonObject ?: return@forEachIndexed
                    if (acp["backgroundTask"] != JsonPrimitive(true)) return@forEachIndexed
                    val stable = acp.filterKeys { it == "sessionId" || it == "commandChannel" || it == "freehandWorkspaceId" }
                    val changed = parts ?: message.parts.toMutableList().also { parts = it }
                    changed[index] = UIMessagePart.Tool(part.toolCallId, part.toolName, part.input, metadata = JsonObject(stable))
                }
                val status = message.cliHistoryStatus.takeUnless { message.role == MessageRole.USER && it == "unsent" }
                if (parts == null && status == message.cliHistoryStatus) node else node.copy(
                    messages = listOf(message.copy(parts = parts ?: message.parts, cliHistoryStatus = status)),
                    selectIndex = 0,
                )
            }
            val policy = ContextJournal.cliPolicy(id, cliSession?.agentId).selectedExclusions(this)
            return copy(messageNodes = nodes, cliSession = null).forkPrefixStamps(policy).getValue(nodes.last().id)
        }
    }

    data class Pending(
        val target: Target,
        val parts: List<UIMessagePart>,
        val phase: String,
        val afterToken: String = "",
    )

    data class Confirmation(
        val target: Target,
        val afterToken: String,
        val replyId: Uuid,
    )

    data class FinishResult(
        val phase: String?,
        val attachedHeld: Boolean,
    )

    internal data class SendInspection(
        val chatReceipt: OperationReceiptEntity?,
        val storedTarget: Target?,
        val hasAttachedInput: Boolean,
        val webReceipt: OperationReceiptEntity?,
    )

    sealed interface ClaimResult {
        data object Claimed : ClaimResult
        data class AlreadyActive(val phase: String, val operationKey: String) : ClaimResult
        data class AlreadyApplied(val operationKey: String) : ClaimResult
        data class Conflict(val phase: String?) : ClaimResult
    }

    private fun inputRow(chat: Uuid, target: Target, parts: List<UIMessagePart>): ChatSendInputEntity {
        val files = parts.localFileUrls().mapNotNull(::extractUploadRelativePath)
        val stored = if (target.holdReason != null && target.holdReason != "WAITING_SOURCE") {
            target.copy(historyChoice = null)
        } else target
        return ChatSendInputEntity(
            conversationId = chat.toString(), operationId = key(chat, target.operation),
            target = JsonInstant.encodeToString(stored),
            parts = JsonInstant.encodeToString(parts),
            uploads = if (files.isEmpty()) "" else JsonInstant.encodeToString(files),
        )
    }

    private suspend fun storedTarget(key: String): Target? =
        dao.inputTarget(key)?.let { JsonInstant.decodeFromString<Target>(it) }

    private fun Target.ownsInput(next: Target, previousRunId: Uuid): Boolean =
        id == next.id && web == next.web && answer == next.answer && runId == previousRunId &&
            model == next.model && effort == next.effort

    // Only an explicit continuation may change the selected path or the requested CLI options.
    private fun Target.keepsSelection(next: Target): Boolean =
        (replyEpoch == null || replyEpoch == next.replyEpoch) &&
            (cliChoiceHash == null || cliChoiceHash == next.cliChoiceHash) &&
            (forkStamp == null || prefixLength != next.prefixLength || forkStamp == next.forkStamp)

    private suspend fun Target.matchesStoredPath(chat: Uuid): Boolean =
        workspace == null ||
            dao.matchesSendPath(chat.toString(), workspace.generation, workspace.assistantId.toString(), replyEpoch ?: 0L)

    private fun Target.canClaim(next: Target, previousRunId: Uuid): Boolean =
        ownsInput(next, previousRunId) && files == next.files && next.runId != previousRunId && next.holdReason == null &&
            (attachedDigest == null || attachedDigest == next.attachedDigest) &&
            (attachedFiles == null || attachedFiles == next.attachedFiles) &&
            (holdReason == null || next.workspace != null) &&
            (holdReason != "HISTORY_CHOICE" || next.historyChoice != null)

    suspend fun save(
        chat: Uuid,
        target: Target,
        parts: List<UIMessagePart>,
        phase: String,
        edit: Boolean,
        previousRunId: Uuid = target.runId,
    ): Boolean = withContext(Dispatchers.IO) {
        val row = inputRow(chat, target, parts)
        val key = row.operationId
        database.withTransaction {
            val prior = dao.get(key)
            if (edit) {
                val saved = storedTarget(key)
                if (prior == null || prior.phase !in listOf("QUEUED", "EDITING", "HELD") ||
                    prior.beforeToken != previousRunId.toString() || saved == null ||
                    !saved.ownsInput(target, previousRunId)
                ) throw MutationConflictException("Queued message changed")
                // Legacy queued messages have no structured workspace. Their original destination must still match.
                val rebased = saved.workspace?.copy(branch = target.branch)
                if (saved.destination != target.destination || rebased != null && rebased != target.workspace ||
                    !saved.keepsSelection(target)
                ) {
                    throw MutationConflictException("WORKSPACE_CHANGED")
                }
                if (saved.holdReason != null && (target.holdReason == null ||
                        queuedHoldReason(saved.holdReason, target.holdReason) != target.holdReason)
                ) throw MutationConflictException(saved.holdReason)
                if (dao.replaceInput(key, row.target, row.parts, row.uploads) != 1) {
                    throw MutationConflictException("Queued message changed")
                }
            } else {
                if (prior != null || dao.get("web-send:$chat:${target.operation}")?.phase == "APPLIED") {
                    return@withTransaction false
                }
                dao.enqueue(row)
            }
            val now = System.currentTimeMillis()
            dao.upsert(OperationReceiptEntity(
                operationId = key, domain = "CHAT_SEND", objectKey = "conversation:$chat",
                phase = if (target.holdReason != null) "HELD" else phase,
                beforeToken = target.runId.toString(),
                errorCode = target.id.toString(),
                createdAt = prior?.createdAt ?: now, updatedAt = now,
            ))
            true
        }
    }

    suspend fun claimQueued(
        chat: Uuid,
        previousRunId: Uuid,
        updated: Target,
        parts: List<UIMessagePart>,
        userPaused: Boolean = false,
    ): ClaimResult = withContext(Dispatchers.IO) {
        val row = inputRow(chat, updated, parts)
        val key = row.operationId
        database.withTransaction {
            val saved = storedTarget(key)
            if (saved == null || !saved.canClaim(updated, previousRunId) || dao.hasAttachedInput(key) ||
                !updated.matchesStoredPath(chat)
            ) {
                return@withTransaction ClaimResult.Conflict(dao.get(key)?.phase)
            }
            val claimed = dao.advanceInputWithToken(
                key = key,
                fromPhase = "HELD",
                expectedBeforeToken = previousRunId.toString(),
                newPhase = if (userPaused) "HELD" else "QUEUED",
                newBeforeToken = updated.runId.toString(),
                now = System.currentTimeMillis(),
            )
            if (claimed != 1) return@withTransaction ClaimResult.Conflict(dao.get(key)?.phase)
            if (dao.replaceInput(key, row.target, row.parts, row.uploads) != 1) {
                throw MutationConflictException("Queued message changed")
            }
            ClaimResult.Claimed
        }
    }

    /**
     * Exclusively claims a HELD empty-body index row (strict SQL CAS HELD -> ATTACHED with runId rotation)
     * under the original chat-send operation key. Optionally links a new Web operationId as JOINED
     * in the same transaction without ever creating an independent agy: QUEUED receipt.
     */
    suspend fun claimAttached(
        chat: Uuid,
        previousRunId: Uuid,
        updated: Target,
        joinOperationId: Uuid? = null,
    ): ClaimResult = withContext(Dispatchers.IO) {
        val key = key(chat, updated.operation)
        val joinKey = joinOperationId?.let { "agy:$chat:$it" }
        database.withTransaction {
            val now = System.currentTimeMillis()
            val prior = dao.get(key) ?: return@withTransaction ClaimResult.Conflict(null)
            val existingJoin = joinKey?.let { dao.get(it) }
            if (existingJoin != null) {
                if (existingJoin.beforeToken != updated.id.toString()) return@withTransaction ClaimResult.Conflict(prior.phase)
                if (existingJoin.phase == "APPLIED" && prior.phase == "APPLIED" && existingJoin.afterToken == prior.afterToken) {
                    return@withTransaction ClaimResult.AlreadyApplied(key)
                }
                if (existingJoin.phase != "JOINED" || existingJoin.afterToken != key ||
                    prior.phase != "ATTACHED" && prior.phase != "WRITING"
                ) return@withTransaction ClaimResult.Conflict(prior.phase)
            }
            when (prior.phase) {
                "APPLIED" -> {
                    if (joinKey != null) {
                        dao.upsert(OperationReceiptEntity(
                            operationId = joinKey, domain = "AGY", objectKey = "conversation:$chat",
                            phase = "APPLIED", beforeToken = updated.id.toString(), afterToken = prior.afterToken,
                            createdAt = now, updatedAt = now,
                        ))
                    }
                    return@withTransaction ClaimResult.AlreadyApplied(key)
                }
                "ATTACHED", "WRITING" -> {
                    val claimed = storedTarget(key)
                    if (claimed == null || claimed.continuedFrom != previousRunId ||
                        claimed.copy(runId = updated.runId, attached = updated.attached) != updated
                    ) return@withTransaction ClaimResult.Conflict(prior.phase)
                    if (joinKey != null && existingJoin == null) {
                        dao.upsert(OperationReceiptEntity(
                            operationId = joinKey, domain = "AGY", objectKey = "conversation:$chat",
                            phase = "JOINED", beforeToken = updated.id.toString(), afterToken = key,
                            createdAt = now, updatedAt = now,
                        ))
                    }
                    return@withTransaction ClaimResult.AlreadyActive(prior.phase, key)
                }
                "HELD" -> Unit
                else -> return@withTransaction ClaimResult.Conflict(prior.phase)
            }
            val saved = storedTarget(key)
            if (prior.beforeToken != previousRunId.toString() || saved == null ||
                !saved.canClaim(updated, previousRunId) || !dao.hasAttachedInput(key) || !updated.matchesStoredPath(chat)
            ) {
                return@withTransaction ClaimResult.Conflict(prior.phase)
            }
            val claimed = dao.advanceInputWithToken(
                key = key,
                fromPhase = "HELD",
                expectedBeforeToken = previousRunId.toString(),
                newPhase = "ATTACHED",
                newBeforeToken = updated.runId.toString(),
                now = now,
            )
            if (claimed != 1) return@withTransaction ClaimResult.Conflict(dao.get(key)?.phase)
            check(dao.updateAttachedInputTarget(key, JsonInstant.encodeToString(updated)) == 1) {
                "Attached index row missing for $key"
            }
            if (joinKey != null) {
                dao.upsert(OperationReceiptEntity(
                    operationId = joinKey, domain = "AGY", objectKey = "conversation:$chat",
                    phase = "JOINED", beforeToken = updated.id.toString(), afterToken = key,
                    createdAt = now, updatedAt = now,
                ))
            }
            ClaimResult.Claimed
        }
    }

    /** Links a Web operationId to an existing chat-send receipt as JOINED without ever creating agy: QUEUED. */
    suspend fun joinAttachedOperation(chat: Uuid, target: Target, operationId: Uuid): String = withContext(Dispatchers.IO) {
        val key = key(chat, target.operation)
        val joinKey = "agy:$chat:$operationId"
        database.withTransaction {
            val now = System.currentTimeMillis()
            val owner = dao.get(key)
            if (owner?.phase == "ATTACHED" || owner?.phase == "WRITING") {
                val claimed = storedTarget(key)
                if (claimed?.copy(attached = target.attached) != target) throw MutationConflictException("CONTEXT_CHANGED")
            }
            val phase = when (owner?.phase) {
                "APPLIED" -> "APPLIED"
                "CANCELLED" -> "CANCELLED"
                "ATTACHED", "WRITING" -> "JOINED"
                else -> return@withTransaction owner?.phase ?: "CONFLICT"
            }
            val prior = dao.get(joinKey)
            val after = if (phase == "JOINED") key else owner.afterToken
            if (prior == null) {
                dao.upsert(OperationReceiptEntity(
                    operationId = joinKey, domain = "AGY", objectKey = "conversation:$chat",
                    phase = phase, beforeToken = target.id.toString(), afterToken = after,
                    createdAt = now, updatedAt = now,
                ))
            } else if (prior.beforeToken != target.id.toString() || prior.phase != phase || prior.afterToken != after) {
                throw MutationConflictException("CONTEXT_CHANGED")
            }
            owner.phase
        }
    }

    suspend fun receipt(operationKey: String): OperationReceiptEntity? = dao.get(operationKey)

    internal suspend fun inspectSendState(chat: Uuid, operation: Uuid): SendInspection = database.withTransaction {
        val chatKey = key(chat, operation)
        val webKey = "web-send:$chat:$operation"
        SendInspection(
            chatReceipt = dao.get(chatKey),
            storedTarget = storedTarget(chatKey),
            hasAttachedInput = dao.hasAttachedInput(chatKey),
            webReceipt = dao.get(webKey),
        )
    }

    suspend fun chats(): List<String> = dao.pendingChats()

    /** Busy check: unattached queued inputs or in-flight ATTACHED/WRITING rows; idle attached HELD does not block. */
    suspend fun hasPending(chat: Uuid): Boolean = dao.hasPendingBusyInputs(chat.toString())

    suspend fun hasQueuedInputs(chat: Uuid): Boolean = dao.hasQueuedInputs(chat.toString())

    suspend fun hasUnconfirmed(chat: Uuid): Boolean = dao.hasUnconfirmedSend("conversation:$chat")

    suspend fun hasAnyInputs(chat: Uuid): Boolean = dao.hasInputs(chat.toString())

    suspend fun attachedPending(chat: Uuid): List<Pending> = database.withTransaction {
        dao.attachedInputs(chat.toString()).map { row ->
            val target = JsonInstant.decodeFromString<Target>(row.target).copy(attached = true)
            val afterToken = dao.get(row.operationId)?.afterToken.orEmpty()
            Pending(target, emptyList(), row.phase, afterToken)
        }
    }

    suspend fun pending(chat: Uuid): List<Pending> = database.withTransaction {
        dao.inputs(chat.toString()).map { row ->
            val target = JsonInstant.decodeFromString<Target>(row.target).copy(attached = row.bytes == 0)
            val parts = if (row.bytes == 0) emptyList() else {
                val bytes = ByteArray(row.bytes)
                var offset = 0
                while (offset < bytes.size) {
                    val size = minOf(256 * 1024, bytes.size - offset)
                    val chunk = dao.readInput(row.operationId, offset, size)
                    check(chunk.size == size)
                    chunk.copyInto(bytes, offset)
                    offset += size
                }
                JsonInstant.decodeFromString<List<UIMessagePart>>(bytes.decodeToString(throwOnInvalidSequence = true))
            }
            val afterToken = dao.get(row.operationId)?.afterToken.orEmpty()
            Pending(target, parts, row.phase, afterToken)
        }
    }

    suspend fun received(chat: Uuid, operation: Uuid): Boolean =
        dao.get(key(chat, operation)) != null || dao.get("web-send:$chat:$operation")?.phase == "APPLIED"

    suspend fun messageId(chat: Uuid, operation: Uuid): Uuid? {
        val receiptKey = key(chat, operation)
        return storedTarget(receiptKey)?.id
            ?: dao.get(receiptKey)?.errorCode?.takeIf { it.isNotBlank() }?.let(Uuid::parseOrNull)
            ?: dao.get("web-send:$chat:$operation")?.beforeToken?.takeIf { it.isNotBlank() }?.let(Uuid::parseOrNull)
    }

    suspend fun hold(chat: Uuid) {
        dao.holdInputs("conversation:$chat", System.currentTimeMillis())
    }

    internal suspend fun holdChangedInTransaction(chat: Conversation) {
        for (row in dao.inputs(chat.id.toString())) {
            if (row.phase !in unwrittenPhases) continue
            val target = JsonInstant.decodeFromString<Target>(row.target)
            if (target.branch != chat.selectedBranch || target.prefixLength > chat.messageNodes.size ||
                !target.matchesSelection(chat)
            ) hold(chat.id, target, "WORKSPACE_CHANGED")
        }
    }

    suspend fun hold(chat: Uuid, target: Target, reason: String): Target? = database.withTransaction {
        val key = key(chat, target.operation)
        val prior = dao.get(key) ?: return@withTransaction null
        if (prior.beforeToken != target.runId.toString() || prior.phase !in unwrittenPhases) return@withTransaction null
        val held = updateHoldTarget(key, target, reason) ?: return@withTransaction null
        val now = System.currentTimeMillis()
        if (prior.phase != "HELD") {
            check(dao.advanceInput(key, listOf(prior.phase), "HELD", now) == 1)
            if (held.attached && held.holdReason != "HISTORY_CHOICE") {
                dao.finishJoinedRequests("conversation:$chat", key, "FAILED", "", now)
            }
        }
        held
    }

    private suspend fun updateHoldTarget(key: String, target: Target, reason: String): Target? {
        // An attach may have committed since the caller took its snapshot. Keep the node's digests.
        val saved = storedTarget(key) ?: return null
        if (!saved.ownsInput(target, target.runId)) return null
        val hold = queuedHoldReason(saved.holdReason, reason)
        val held = saved.copy(
            holdReason = hold,
            historyChoice = saved.historyChoice.takeIf { hold == "WAITING_SOURCE" },
            attached = dao.hasAttachedInput(key),
        )
        check(dao.updateInputTarget(key, JsonInstant.encodeToString(held)) == 1)
        return held
    }

    suspend fun cancelByOperation(
        chat: Uuid, operation: Uuid, expectedRunId: Uuid? = null,
        recordBeforeToken: Uuid? = null,
        recordMessageId: Uuid? = null,
        cancelAttached: (suspend (Target, Boolean) -> Boolean)? = null,
    ): Boolean {
        val key = key(chat, operation)
        var attached: Target? = null
        var preparing = false
        val cancelled = database.withTransaction {
            val now = System.currentTimeMillis()
            val prior = dao.get(key)
            if (expectedRunId != null && prior?.beforeToken != expectedRunId.toString()) return@withTransaction false
            if (prior == null) {
                if (dao.get("web-send:$chat:$operation")?.phase == "APPLIED") return@withTransaction false
                // Cancellation and admission can arrive in either order.
                dao.upsert(OperationReceiptEntity(
                    operationId = key, domain = "CHAT_SEND", objectKey = "conversation:$chat",
                    phase = "CANCELLED",
                    beforeToken = recordBeforeToken?.toString().orEmpty(),
                    errorCode = recordMessageId?.toString().orEmpty(),
                    createdAt = now, updatedAt = now,
                ))
                return@withTransaction true
            }
            if (prior.phase == "CANCELLED") return@withTransaction true
            if (dao.hasAttachedInput(key)) {
                if (cancelAttached == null || prior.phase !in listOf("ATTACHED", "HELD")) return@withTransaction false
                val target = storedTarget(key) ?: return@withTransaction false
                if (target.operation != operation || prior.beforeToken != target.runId.toString()) return@withTransaction false
                // Claim the unwritten row before releasing the transaction to stop its job.
                preparing = prior.phase == "ATTACHED"
                if (preparing && dao.advanceInput(key, listOf("ATTACHED"), "HELD", now) != 1) return@withTransaction false
                attached = target.copy(attached = true)
                return@withTransaction false
            }
            val updated = dao.advanceInput(
                key,
                listOf("QUEUED", "HELD", "EDITING", "PREPARING"),
                "CANCELLED",
                now,
            )
            if (updated == 1) {
                dao.removeInput(key)
                dao.finishJoinedRequests("conversation:$chat", key, "CANCELLED", "", now)
                true
            } else false
        }
        val target = attached ?: return cancelled
        return checkNotNull(cancelAttached)(target, preparing)
    }

    /** Atomically cancels matching attached HELD rows inside an existing Room transaction. */
    internal suspend fun cancelAttachedInTransaction(
        chat: Uuid,
        messageIds: Set<Uuid>? = null,
    ): Boolean {
        val now = System.currentTimeMillis()
        var cancelledAny = false
        for (row in dao.attachedInputs(chat.toString())) {
            if (row.phase != "HELD") continue
            val saved = runCatching { JsonInstant.decodeFromString<Target>(row.target) }.getOrNull()
            if (messageIds != null && saved?.id !in messageIds) continue
            val updated = dao.advanceInput(row.operationId, listOf("HELD"), "CANCELLED", now)
            if (updated == 1) {
                dao.removeInput(row.operationId)
                dao.finishJoinedRequests("conversation:$chat", row.operationId, "CANCELLED", "", now)
                cancelledAny = true
            }
        }
        return cancelledAny
    }

    /** Strictly cancels a specific attached HELD row matching messageId and expectedRunId inside an existing transaction. */
    internal suspend fun cancelAttachedStrictInTransaction(
        chat: Uuid,
        messageId: Uuid,
        expectedRunId: Uuid,
    ): Boolean {
        val now = System.currentTimeMillis()
        for (row in dao.attachedInputs(chat.toString())) {
            val saved = runCatching { JsonInstant.decodeFromString<Target>(row.target) }.getOrNull() ?: continue
            if (saved.id != messageId || saved.runId != expectedRunId) continue
            val updated = dao.advanceInputWithToken(
                key = row.operationId,
                fromPhase = "HELD",
                expectedBeforeToken = expectedRunId.toString(),
                newPhase = "CANCELLED",
                newBeforeToken = expectedRunId.toString(),
                now = now,
            )
            if (updated == 1) {
                dao.removeInput(row.operationId)
                dao.finishJoinedRequests("conversation:$chat", row.operationId, "CANCELLED", "", now)
                return true
            }
            return false
        }
        return false
    }

    suspend fun advance(chat: Uuid, target: Target, from: List<String>, phase: String) {
        val key = key(chat, target.operation)
        database.withTransaction {
            val now = System.currentTimeMillis()
            val prior = dao.get(key)
            if (prior?.beforeToken != target.runId.toString() || prior.phase !in unwrittenPhases) {
                throw MutationConflictException("Queued message changed")
            }
            if (phase == "QUEUED" || phase == "PREPARING" || phase == "ATTACHED" || phase == "APPLIED") {
                val saved = storedTarget(key) ?: throw MutationConflictException("Queued message changed")
                if (saved.holdReason != null || target.holdReason != null || dao.hasAttachedInput(key) ||
                    !saved.ownsInput(target, target.runId) || !saved.keepsSelection(target) ||
                    saved.workspace != target.workspace || saved.destination != target.destination ||
                    saved.historyChoice != target.historyChoice || !target.matchesStoredPath(chat)
                ) {
                    throw MutationConflictException("Queued message changed")
                }
            }
            if (!target.attached && (phase == "EDITING" || phase == "CANCELLED") && dao.hasAttachedInput(key)) {
                throw MutationConflictException("Queued message already attached")
            }
            if (dao.advanceInput(key, from, phase, now) != 1) throw MutationConflictException("Queued message changed")
            if (phase == "HELD" && target.holdReason != null && updateHoldTarget(key, target, target.holdReason) == null) {
                throw MutationConflictException("Queued message changed")
            }
            if (phase == "ATTACHED") check(dao.attachInput(key, JsonInstant.encodeToString(target)) == 1)
            if (phase == "APPLIED" || phase == "CANCELLED") {
                dao.removeInput(key)
                dao.finishJoinedRequests("conversation:$chat", key, phase, "", now)
            }
        }
    }

    internal suspend fun holdUnattached(chat: Uuid, target: Target): Boolean = withContext(Dispatchers.IO) {
        val key = key(chat, target.operation)
        database.withTransaction {
            val prior = dao.get(key) ?: return@withTransaction false
            if (prior.beforeToken != target.runId.toString() ||
                prior.phase !in listOf("PREPARING", "QUEUED") ||
                dao.hasAttachedInput(key)
            ) {
                return@withTransaction false
            }
            val now = System.currentTimeMillis()
            if (dao.advanceInput(key, listOf("PREPARING", "QUEUED"), "HELD", now) != 1) {
                return@withTransaction false
            }
            dao.finishJoinedRequests("conversation:$chat", key, "FAILED", "", now)
            true
        }
    }

    internal suspend fun holdAttachedWithToken(chat: Uuid, expectedTarget: Target): Boolean = withContext(Dispatchers.IO) {
        val key = key(chat, expectedTarget.operation)
        database.withTransaction {
            val prior = dao.get(key) ?: return@withTransaction false
            if (prior.phase != "ATTACHED" ||
                prior.beforeToken != expectedTarget.runId.toString() ||
                !dao.hasAttachedInput(key)
            ) {
                return@withTransaction false
            }
            if (storedTarget(key)?.copy(attached = true) != expectedTarget) {
                return@withTransaction false
            }
            val now = System.currentTimeMillis()
            val updated = dao.advanceInputWithToken(
                key = key,
                fromPhase = "ATTACHED",
                expectedBeforeToken = expectedTarget.runId.toString(),
                newPhase = "HELD",
                newBeforeToken = expectedTarget.runId.toString(),
                now = now,
            )
            if (updated != 1) return@withTransaction false
            dao.finishJoinedRequests("conversation:$chat", key, "FAILED", "", now)
            true
        }
    }

    internal suspend fun writingInTransaction(chat: Uuid, target: Target, attempt: String, sid: String): String {
        val key = key(chat, target.operation)
        val entry = dao.get(key)
        if (entry?.phase != "ATTACHED" || entry.beforeToken != target.runId.toString() ||
            target.holdReason != null || !dao.hasAttachedInput(key) ||
            storedTarget(key)?.copy(attached = true) != target || !target.matchesStoredPath(chat)
        ) {
            throw MutationConflictException("Queued message is no longer eligible")
        }
        val token = CliPrompts.hash("$attempt/$sid")
        dao.upsert(entry.copy(
            phase = "WRITING",
            afterToken = token,
            updatedAt = System.currentTimeMillis(),
        ))
        return token
    }

    suspend fun writing(chat: Uuid, target: Target, attempt: String, sid: String): String =
        database.withTransaction { writingInTransaction(chat, target, attempt, sid) }

    internal suspend fun revertUnwrittenInTransaction(chat: Uuid, target: Target, expectedAfterToken: String) {
        if (expectedAfterToken.isEmpty()) return
        val key = key(chat, target.operation)
        val entry = dao.get(key) ?: return
        if (entry.phase == "WRITING" &&
            entry.beforeToken == target.runId.toString() &&
            entry.afterToken == expectedAfterToken
        ) {
            dao.upsert(entry.copy(phase = "ATTACHED", afterToken = "", updatedAt = System.currentTimeMillis()))
        }
    }

    suspend fun revertUnwritten(chat: Uuid, target: Target, expectedAfterToken: String) {
        if (expectedAfterToken.isEmpty()) return
        database.withTransaction { revertUnwrittenInTransaction(chat, target, expectedAfterToken) }
    }

    internal suspend fun confirmInTransaction(chat: Uuid, target: Target, expectedAfterToken: String, replyId: Uuid) {
        if (expectedAfterToken.isEmpty()) return
        val key = key(chat, target.operation)
        val entry = dao.get(key) ?: return
        if (entry.phase == "WRITING" &&
            entry.beforeToken == target.runId.toString() &&
            entry.afterToken == expectedAfterToken
        ) {
            val now = System.currentTimeMillis()
            val finalToken = CliPrompts.hash("$expectedAfterToken/$replyId")
            dao.upsert(entry.copy(
                phase = "APPLIED",
                afterToken = finalToken,
                updatedAt = now,
            ))
            dao.removeInput(key)
            dao.finishJoinedRequests("conversation:$chat", key, "APPLIED", finalToken, now)
        }
    }

    internal suspend fun confirmRecoveredInTransaction(
        chat: Uuid,
        questionId: Uuid,
        attemptId: String,
        sid: String,
        replyId: Uuid,
    ) {
        val expectedToken = CliPrompts.hash("$attemptId/$sid")
        for (row in dao.inputs(chat.toString())) {
            if (row.phase != "WRITING") continue
            val saved = runCatching { JsonInstant.decodeFromString<Target>(row.target) }.getOrNull() ?: continue
            if (saved.id != questionId) continue
            val receipt = dao.get(row.operationId) ?: continue
            if (receipt.phase == "WRITING" && receipt.beforeToken == saved.runId.toString() &&
                receipt.afterToken == expectedToken
            ) {
                val now = System.currentTimeMillis()
                val finalToken = CliPrompts.hash("$expectedToken/$replyId")
                dao.upsert(receipt.copy(
                    phase = "APPLIED",
                    afterToken = finalToken,
                    updatedAt = now,
                ))
                dao.removeInput(row.operationId)
                dao.finishJoinedRequests("conversation:$chat", row.operationId, "APPLIED", finalToken, now)
            }
        }
    }

    suspend fun finish(chat: Uuid, target: Target, confirmed: Boolean): FinishResult = withContext(Dispatchers.IO) {
        val key = key(chat, target.operation)
        database.withTransaction {
            val receipt = dao.get(key) ?: return@withTransaction FinishResult(null, attachedHeld = false)
            if (receipt.beforeToken != target.runId.toString()) {
                return@withTransaction FinishResult(receipt.phase, attachedHeld = false)
            }
            val phase = when (receipt.phase) {
                "WRITING" -> if (confirmed) "APPLIED" else "UNCONFIRMED"
                "ATTACHED" -> if (confirmed) "APPLIED" else "HELD"
                "PREPARING", "QUEUED" -> "HELD"
                else -> return@withTransaction FinishResult(receipt.phase, attachedHeld = false)
            }
            val now = System.currentTimeMillis()
            dao.upsert(receipt.copy(phase = phase, updatedAt = now))
            val attachedHeld = if (phase != "HELD") {
                dao.removeInput(key)
                if (phase == "APPLIED" || phase == "UNCONFIRMED") {
                    dao.finishJoinedRequests("conversation:$chat", key, phase, receipt.afterToken, now)
                }
                false
            } else {
                dao.finishJoinedRequests("conversation:$chat", key, "FAILED", "", now)
                dao.hasAttachedInput(key)
            }
            FinishResult(phase, attachedHeld = attachedHeld)
        }
    }

    internal fun key(chat: Uuid, operation: Uuid) = "chat-send:$chat:$operation"
}

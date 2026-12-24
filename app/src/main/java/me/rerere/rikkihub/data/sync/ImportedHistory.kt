package me.rerere.rikkihub.data.sync

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.COLLABORATION_GRANT
import me.rerere.rikkihub.data.ai.tools.TOOL_REVIEW
import me.rerere.rikkihub.data.ai.tools.WORKSPACE_TOOL_IDENTITY
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeRunLogStore
import me.rerere.rikkihub.data.board.WorkArchive
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.data.board.WorkStatus
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.dao.MessageNodeDAO
import me.rerere.rikkihub.data.db.dao.ReplyTailDAO
import me.rerere.rikkihub.data.db.entity.AttachmentRetentionEntity
import me.rerere.rikkihub.data.db.entity.ReplyTailEntity
import me.rerere.rikkihub.data.db.entity.ReplyTailNodeEntity
import me.rerere.rikkihub.data.db.entity.decodeStoredMessages
import me.rerere.rikkihub.data.db.entity.encodeStoredMessages
import me.rerere.rikkihub.data.db.fts.MessageFtsManager
import me.rerere.rikkihub.data.db.fts.extractFtsText
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.files.extractUploadRelativePath
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.model.addLocalFileUrls
import me.rerere.rikkihub.data.repository.ReplyPaths
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.ContextPolicy
import me.rerere.rikkihub.service.UNRESUMABLE_TOOL_CALL_REASON
import me.rerere.rikkihub.service.closedPendingToolOutput
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.utils.encodeBuffered
import kotlin.uuid.Uuid

internal fun UIMessage.detachedForImport(): UIMessage {
    val detached = AcpParts.detachFreehandCommands(this)
    val parts = detached.parts.map { it.detachedForImport() }
    return if (parts == detached.parts) detached else detached.copy(parts = parts)
}

private fun JsonObject.detachedMetadata(): JsonObject? {
    val clean = toMutableMap().apply {
        remove("tool_result")
        remove("fork_tool_receipt")
        remove("codemode_approval_grant")
        remove("codemode_pending_snapshot")
        remove("freehand_execution_id")
        remove("freehand_target")
        // Retain the tool's origin even after its capability has expired.
        if (COLLABORATION_GRANT in this) put(COLLABORATION_GRANT, JsonPrimitive(""))
        (get(WORKSPACE_TOOL_IDENTITY) as? JsonObject)?.let {
            put(WORKSPACE_TOOL_IDENTITY, JsonObject(it - "activationSession" - "activationEpoch" - "viewFingerprint"))
        }
        (get(AcpParts.META_KEY) as? JsonObject)?.let {
            put(AcpParts.META_KEY, JsonObject(it - "sessionId" - "commandChannel" - "commandOrigin" - "freehandWorkspaceId"))
        }
        (get(TOOL_REVIEW) as? JsonObject)?.let {
            put(TOOL_REVIEW, JsonObject(it - "tool_result" - "decisionId" - "changeId"))
        }
    }
    return if (clean == this) this else clean.takeIf { it.isNotEmpty() }?.let(::JsonObject)
}

private fun UIMessagePart.detachedForImport(): UIMessagePart = when (this) {
    is UIMessagePart.Text -> metadata?.let { copy(metadata = it.detachedMetadata()) } ?: this
    is UIMessagePart.Tool -> copy(
        output = if (isExecuted) output.map { it.detachedForImport() }
            else closedPendingToolOutput(this, UNRESUMABLE_TOOL_CALL_REASON),
        approvalState = if (approvalState is ToolApprovalState.Pending) ToolApprovalState.Denied("历史审批已失效。")
            else approvalState,
        metadata = metadata?.detachedMetadata(),
    )
    else -> this
}

internal suspend fun AppDatabase.detachRelatedTools(id: String) {
    val db = openHelper.writableDatabase
    for ((table, column) in listOf("board_steward_message" to "message", "chat_send_input" to "parts")) {
        val rows = db.query(
            """SELECT rowid FROM $table WHERE conversation_id = ? AND
               (instr($column, '"tool"') > 0 OR instr($column, '"tool_result"') > 0)""",
            arrayOf(id),
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } }
        for (row in rows) {
            currentCoroutineContext().ensureActive()
            val raw = db.compileStatement("SELECT $column FROM $table WHERE rowid = ?").use {
                it.bindLong(1, row)
                checkNotNull(it.simpleQueryForString())
            }
            val updated = if (table == "board_steward_message") {
                val original = "[$raw]"
                val message = decodeStoredMessages(original).single()
                val detached = message.detachedForImport()
                if (message == detached) continue
                encodeStoredMessages(listOf(detached), Int.MAX_VALUE, original).removeSurrounding("[", "]")
            } else {
                val parts = JsonInstant.parseToJsonElement(raw).jsonArray
                val clean = parts.withoutLocalMetadata()
                if (parts == clean) continue
                clean.toString()
            }
            db.execSQL("UPDATE $table SET $column = ? WHERE rowid = ?", arrayOf<Any>(updated, row))
        }
    }
}

// Queued parts are still a draft. Keep unknown fields and the input verbatim, including literal tool examples.
private fun JsonArray.withoutLocalMetadata(): JsonArray = JsonArray(map { part ->
    if (part !is JsonObject) return@map part
    val copy = part.toMutableMap()
    (part["metadata"] as? JsonObject)?.let { metadata ->
        val detached = metadata.detachedMetadata()
        if (detached == null) copy.remove("metadata") else copy["metadata"] = detached
    }
    if (part["type"] == JsonPrimitive("tool")) {
        (part["output"] as? JsonArray)?.let { copy["output"] = it.withoutLocalMetadata() }
    }
    JsonObject(copy)
})

internal suspend fun ReplyTailDAO.refreshReplyPolicies(chat: Conversation) {
    val (policy, cleared) = ContextJournal.replyPolicyState(chat.id)
    val update = ReplyPolicyUpdate(chat, policy, cleared)
    update.collect(chat.messageNodes, chat.replyAnchorIds)
    update.write(this, tails(chat.id.toString()))
}

internal class ReplyPolicyUpdate(
    private val chat: Conversation,
    private val current: ContextPolicy,
    private val cleared: Set<String>,
) {
    private val selected = linkedMapOf<String, String>()
    private var effective = ContextPolicy()

    fun collect(nodes: List<MessageNode>, anchors: Set<Uuid>) {
        if (nodes.isEmpty()) return
        for (node in nodes) selected[node.id.toString()] = node.currentMessage.id.toString()
        val path = chat.copy(messageNodes = nodes, replyAnchorIds = anchors)
        val rules = current.selectedExclusions(path)
        val page = with(ContextJournal) { rules.messageRules(path.currentMessages) }
        if (page != ContextPolicy()) effective += page
    }

    private operator fun ContextPolicy.plus(other: ContextPolicy) = ContextPolicy(
        excluded = excluded + other.excluded,
        corrections = corrections + other.corrections,
        invalidated = invalidated + other.invalidated,
        temporary = temporary + other.temporary,
    )

    private fun ContextPolicy.versions(keep: (String) -> Boolean) = ContextPolicy(
        excluded = excluded.filterTo(linkedSetOf()) { keep(it.substringBefore("/tool/")) },
        corrections = corrections.filterKeys(keep),
        invalidated = invalidated.filterTo(linkedSetOf(), keep),
        temporary = temporary.filterKeys { it.startsWith("message/") && keep(it.substringAfter('/').substringBefore('/')) },
    )

    suspend fun write(dao: ReplyTailDAO, tails: List<ReplyTailEntity>) {
        val id = chat.id.toString()
        val active = tails.filter { it.undoToken == null && it.parkedCount == null && it.anchorNodeId in selected }
            .associateBy { it.anchorNodeId }
        // A nested selection can have several live anchors. Give each version a single owner,
        // including the shared prefix, and retire stale copies from earlier switches.
        var owner = selected.keys.firstNotNullOfOrNull(active::get) ?: return
        val owners = buildMap {
            for ((node, version) in selected) {
                owner = active[node] ?: owner
                put(version, owner.tailId)
            }
        }
        val replaced = buildSet {
            addAll(cleared)
            effective.excluded.mapTo(this) { it.substringBefore("/tool/") }
            addAll(effective.corrections.keys)
            addAll(effective.invalidated)
            effective.temporary.keys.mapTo(this) { it.substringAfter('/').substringBefore('/') }
        }
        for (tail in tails) {
            if (tail.undoToken != null) continue
            val live = active[tail.anchorNodeId] == tail
            if (!live && replaced.isEmpty()) continue
            val previous = dao.readContext(id, tail.tailId, "policy", tail.anchorNodeId)
                ?.let { JsonInstant.decodeFromString<ContextPolicy>(it) } ?: ContextPolicy()
            val next = if (live) {
                // A restored chat can be backed up again before its rules have reached the journal.
                previous.versions { it in owners && it !in replaced } +
                    effective.versions { owners[it] == tail.tailId }
            } else {
                // A clear stays recorded even after a user adds another rule on the same version.
                val renewed = previous.versions { it in cleared && it !in owners }
                previous.versions { it !in replaced } + ContextPolicy(
                    excluded = renewed.excluded.intersect(current.excluded),
                    corrections = renewed.corrections.filter { (key, value) -> current.corrections[key] == value },
                    invalidated = renewed.invalidated.intersect(current.invalidated),
                    temporary = renewed.temporary.filter { (key, value) -> current.temporary[key] == value },
                )
            }
            if (previous == next) continue
            if (next == ContextPolicy()) {
                dao.deleteContext(id, tail.tailId, "policy", tail.anchorNodeId)
            } else {
                val value = Json.encodeBuffered(ContextPolicy.serializer(), next)
                dao.putContext(id, tail.tailId, "policy", tail.anchorNodeId, value)
            }
        }
    }
}

/** The caller has opened and migrated the standalone copy, and owns the Room transaction. */
internal suspend fun AppDatabase.detachImportedHistory(
    id: String,
    rerolls: Map<Uuid, List<UIMessage>>,
    update: ReplyPolicyUpdate?,
) {
    val db = openHelper.writableDatabase
    val dao = messageNodeDao()
    val tails = dao.tails(id)
    val removed = tails.filter { it.undoToken != null }
    val deleted = mutableSetOf<Uuid>()
    val urls = linkedSetOf<String>()
    val refs = db.query(
        "SELECT operation_id FROM operation_receipts WHERE domain='MESSAGE_DELETE_REFERENCES' AND object_key=?",
        arrayOf("conversation:$id"),
    ).use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(0)) } }
    for (key in refs) {
        val raw = db.compileStatement("SELECT after_token FROM operation_receipts WHERE operation_id=?").use {
            it.bindString(1, key)
            checkNotNull(it.simpleQueryForString())
        }
        deleted += JsonInstant.decodeFromString<ReplyPaths.References>(raw).affected
    }
    // Settle explicit deletions on the copy. Dropping membership first would expose the old tail.
    for (tail in removed) {
        val count = tail.parkedCount ?: 0
        val members = dao.tailMembers(id, tail.tailId)
        check(members.size == count && members.indices.all { members[it].ordinal == it }) { "Invalid deleted reply tail" }
        var offset = 0
        while (offset < count) {
            val rows = dao.getTailNodesPaged(id, tail.tailId, 8, offset)
            check(rows.isNotEmpty()) { "Incomplete deleted reply tail" }
            for (row in rows) {
                check(members[offset++].nodeId == row.id)
                for (message in decodeStoredMessages(row.messages)) {
                    urls.addLocalFileUrls(message.parts)
                    deleted.add(message.id)
                }
            }
        }
        check(dao.deleteTailNodes(id, tail.tailId) == count)
        check(dao.deleteMembers(id, tail.tailId) == count)
        check(dao.deleteTail(id, tail.tailId) == 1)
    }
    val kept = tails.filter { it.undoToken == null }
    val members = if (kept.isEmpty()) emptyList() else dao.members(id)
    val anchors = if (update == null) emptySet() else kept.mapTo(hashSetOf()) { Uuid.parse(it.anchorNodeId) }
    val parked = if (update == null) emptySet() else members.mapTo(hashSetOf()) { it.nodeId }
    val versions = mutableMapOf<String, List<String>>()
    val selected = mutableMapOf<String, String>()
    var needsIndex = removed.isNotEmpty()
    var offset = 0
    while (true) {
        val rows = dao.originalRowsPaged(id, 8, offset)
        if (rows.isEmpty()) break
        offset += rows.size
        val active = mutableListOf<MessageNode>()
        for (row in rows) {
            currentCoroutineContext().ensureActive()
            val raw = row.messages ?: checkNotNull(dao.getOriginalNodeById(id, row.id)).messages
            val tools = "\"tool\"" in raw || "\"tool_result\"" in raw
            if (!tools && kept.isEmpty() && deleted.isEmpty() && rerolls.isEmpty()) continue
            val messages = decodeStoredMessages(raw)
            if (kept.isNotEmpty()) {
                val ids = messages.map { it.id.toString() }
                check(Uuid.parseOrNull(row.id) != null && row.selectIndex in ids.indices && ids.distinct().size == ids.size) {
                    "Invalid reply selection"
                }
                versions[row.id] = ids
                selected[row.id] = ids[row.selectIndex]
                if (update != null && row.id !in parked) {
                    active += MessageNode(Uuid.parse(row.id), messages, row.selectIndex)
                    // Do not retain multiple oversized nodes while decoding the rest of the page.
                    if (row.messages == null) {
                        update.collect(active, anchors)
                        active.clear()
                    }
                }
            }
            if (deleted.isNotEmpty()) messages.forEach { deleted.remove(it.id) }
            // Older pending rerolls only recorded the alternate question in cli_session.
            // Keep it as an unselected version of its original question, without replaying the turn.
            val alternatives = if (rerolls.isEmpty()) emptyList() else messages.flatMap { rerolls[it.id].orEmpty() }
                .filter { candidate -> candidate.id !in deleted && messages.none { it.id == candidate.id } }
                .distinctBy { it.id }
            if (!tools && alternatives.isEmpty()) continue
            val detached = (messages + alternatives).map { it.detachedForImport() }
            if (detached == messages) continue
            val encoded = encodeStoredMessages(detached, CodemodeRunLogStore.MAX_NODE_UTF8_BYTES, original = raw)
            check(dao.updateOriginalMessages(id, row.id, encoded) == 1)
            if (!needsIndex) needsIndex = alternatives.isNotEmpty() || messages.indices.any {
                messages[it] != detached[it] && messages[it].extractFtsText() != detached[it].extractFtsText()
            }
        }
        update?.collect(active, anchors)
    }
    if (kept.isNotEmpty()) {
        dao.verifyImportedReplies(id, kept, members, versions, selected)
        update?.write(dao, kept)
    }
    if (urls.isNotEmpty()) {
        val now = System.currentTimeMillis()
        attachmentRetentionDao().upsertAll(urls.mapNotNull { url ->
            val path = extractUploadRelativePath(url) ?: return@mapNotNull null
            AttachmentRetentionEntity(path, id, url, "message-delete", now, now + FilesManager.RELEASE_RETENTION_MILLIS)
        })
    }
    if (deleted.isNotEmpty()) {
        favoriteDao().deleteOrphanNodeFavorites()
        val ledger = WorkLedger(this)
        for (task in WorkArchive(this).forgetMessages(id, deleted)) {
            if (task.status != WorkStatus.COMPLETED && task.status != WorkStatus.STOPPED &&
                task.resumeStatus != WorkStatus.COMPLETED
            ) ledger.invalidateHistory(task)
        }
    }
    if (needsIndex) {
        val hasFts = db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='message_fts_rowid'")
            .use { it.moveToFirst() }
        if (hasFts) MessageFtsManager(this).deleteConversationSync(id)
        val now = System.currentTimeMillis()
        db.execSQL(
            """INSERT OR REPLACE INTO operation_receipts
               (operation_id, domain, object_key, phase, before_token, after_token, error_code, created_at, updated_at)
               SELECT 'agy-search:' || id, 'AGY_SEARCH', id, 'PENDING', '', generation || ':' || revision, '', ?, ?
               FROM conversationentity WHERE id = ? AND deleted_at IS NULL""",
            arrayOf<Any>(now, now, id),
        )
    }
}

private suspend fun MessageNodeDAO.verifyImportedReplies(
    id: String,
    tails: List<ReplyTailEntity>,
    members: List<ReplyTailNodeEntity>,
    versions: Map<String, List<String>>,
    selected: Map<String, String>,
) {
    val byId = tails.associateBy { it.tailId }
    val owners = members.associate { it.nodeId to it.tailId }
    val children = members.groupBy { it.tailId }
    val choices = choices(id).groupBy { it.anchorNodeId }
    check(choices.all { (anchor, rows) -> rows.all { byId[it.tailId]?.anchorNodeId == anchor } }) {
        "Invalid reply owner"
    }
    check(members.all { it.nodeId in versions && it.tailId in byId }) { "Missing reply member" }
    for ((anchor, paths) in tails.groupBy { it.anchorNodeId }) {
        val aliases = choices[anchor].orEmpty().associate { it.answerId to it.tailId }
        check(aliases.isNotEmpty() && aliases.keys == versions[anchor]?.toSet()) { "Invalid reply aliases" }
        val active = paths.singleOrNull { it.parkedCount == null }
        check(active != null && active.lastAnswerId == selected[anchor]) { "Invalid active reply" }
        for (tail in paths) {
            check(aliases[tail.lastAnswerId] == tail.tailId) { "Missing reply version" }
            val rows = children[tail.tailId].orEmpty()
            check(rows.size == (tail.parkedCount ?: 0) && rows.indices.all { rows[it].ordinal == it }) {
                "Incomplete reply tail"
            }
            val question = tail.pairedQuestionNodeId
            check(if (question == null) tail.pairedQuestionId == null
                else tail.pairedQuestionId in versions[question].orEmpty()) { "Missing paired question" }
        }
    }
    val verified = mutableSetOf<String>()
    for (tail in tails) {
        val path = mutableSetOf<String>()
        var key: String? = tail.tailId
        while (key != null && key !in verified) {
            check(path.add(key)) { "Cyclic reply path" }
            key = owners[byId.getValue(key).anchorNodeId]
        }
        verified.addAll(path)
    }
    for (key in contextKeys(id)) {
        check(key.subjectId == byId.getValue(key.tailId).anchorNodeId) { "Invalid reply context owner" }
        val value = checkNotNull(readContext(id, key.tailId, key.kind, key.subjectId))
        when (key.kind) {
            "policy" -> JsonInstant.decodeFromString<ContextPolicy>(value)
            "history" -> {
                val history = JsonInstant.parseToJsonElement(value)
                check(history is JsonObject) { "Invalid reply history" }
                if ("agyFragmentCopies" in history) {
                    val detached = JsonObject(history - "agyFragmentCopies")
                    putContext(id, key.tailId, key.kind, key.subjectId, Json.encodeBuffered(JsonObject.serializer(), detached))
                }
            }
        }
    }
}

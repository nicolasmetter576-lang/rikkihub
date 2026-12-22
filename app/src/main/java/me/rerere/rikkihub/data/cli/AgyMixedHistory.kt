package me.rerere.rikkihub.data.cli

import android.database.sqlite.SQLiteDatabase
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.Entry
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.Step
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.WorkingCopy
import me.rerere.workspace.WorkspaceSafeDelete
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

/** A visible answer can span several native events. Only user inputs delimit turns. */
internal object AgyMixedHistory {
    private const val USER = 14
    private const val RESPONSE = 15
    private const val CHECKPOINT = 23
    private const val TOOL_RESULT = 132

    private fun Step.isErrorStep(): Boolean {
        if (kind == 17) return true
        val status = payload.number(4)
        if (status != null && status != 3L) return true
        if (payload.bytes(31) != null) return true
        val rowStatus = row.str("status")
        return rowStatus == "ERROR" || rowStatus == "INVALID" || !row.str("error").isNullOrEmpty()
    }

    private fun Step.responseText(): String? =
        if (kind == RESPONSE) payload.message(20)?.text(1)?.takeIf { it.isNotEmpty() } else null

    private fun Step.executionId(): String? = payload.message(5)?.text(12)?.takeIf { it.isNotBlank() }

    /** Map each history entry monotonically to its native explicitUser turn index (-1 for leading assistants). */
    internal fun assignTurns(history: List<Entry>): List<Int> {
        var currentTurn = -1
        return history.map { entry ->
            when {
                entry.turnIndex != null -> {
                    currentTurn = maxOf(currentTurn, entry.turnIndex)
                    entry.turnIndex
                }
                !entry.assistant -> ++currentTurn
                else -> currentTurn
            }
        }
    }

    private fun tailProse(segment: List<Step>): List<Step> {
        val lastTool = segment.lastOrNull {
            it.kind == TOOL_RESULT || (it.kind == RESPONSE && it.payload.message(20)?.messages(7).orEmpty().isNotEmpty())
        }?.index ?: -1
        return segment.filter { it.index > lastTool && it.responseText() != null }
    }

    private fun executionRuns(segment: List<Step>): List<List<Step>> {
        val runs = mutableListOf<MutableList<Step>>()
        var currentExec: String? = null
        for (step in segment) {
            val exec = step.executionId()
            if (runs.isEmpty() || (exec != null && currentExec != null && exec != currentExec)) {
                runs.add(mutableListOf(step))
                currentExec = exec
            } else {
                runs.last().add(step)
                if (currentExec == null) currentExec = exec
            }
        }
        return runs
    }

    private fun matchesProse(expected: String, tail: List<Step>, hasPrefix: Boolean): Boolean {
        if (tail.isEmpty()) return expected.isEmpty()
        val lastText = tail.last().responseText().orEmpty()
        if (expected == lastText || expected == "\n\n$lastText") return true
        if (tail.size >= 2) {
            val normalized = if (hasPrefix && expected.startsWith("\n\n")) expected.drop(2) else expected
            val joinedGap = tail.joinToString("\n\n") { it.responseText().orEmpty() }
            val joinedTight = tail.joinToString("") { it.responseText().orEmpty() }
            if (expected == joinedGap || expected == joinedTight || normalized == joinedGap || normalized == joinedTight) {
                return true
            }
        }
        return false
    }

    private fun verifySingleAssistant(segment: List<Step>, answer: Entry) {
        val allProse = segment.filter { it.responseText() != null }
        val tail = tailProse(segment)
        if (tail.isNotEmpty()) {
            if (answer.before.isEmpty() && (answer.interrupted || answer.mixed || tail.all { it.isErrorStep() })) return
            require(matchesProse(answer.before, tail, hasPrefix = allProse.size > tail.size))
        } else {
            require(answer.before.isEmpty() || segment.any { it.isErrorStep() })
        }
    }

    private fun verifySegmentAssistants(segment: List<Step>, answers: List<Entry>) {
        if (answers.isEmpty()) {
            val completedTail = tailProse(segment).filterNot { it.isErrorStep() }
            require(completedTail.isEmpty())
            return
        }
        if (answers.size == 1) {
            verifySingleAssistant(segment, answers.single())
            return
        }
        val runs = executionRuns(segment)
        if (runs.size == answers.size) {
            for (i in answers.indices) verifySingleAssistant(runs[i], answers[i])
            return
        }
        val prose = segment.filter { it.responseText() != null }
        var cursor = 0
        for (answer in answers) {
            if (answer.before.isEmpty()) continue
            var matched = false
            while (cursor < prose.size) {
                val text = prose[cursor++].responseText().orEmpty()
                if (answer.before == text || answer.before == "\n\n$text") {
                    matched = true
                    break
                }
            }
            require(matched || segment.any { it.isErrorStep() })
        }
    }

    fun verifyTurns(steps: List<Step>, history: List<Entry>) {
        val users = steps.filter { it.explicitUser }
        val turns = assignTurns(history)
        val userEntries = history.indices.filter { !history[it].assistant }
        require(userEntries.size == users.size)
        val leadingEnd = users.firstOrNull()?.index ?: Int.MAX_VALUE
        val leadingAssistants = history.indices.filter { history[it].assistant && turns[it] < 0 }.map { history[it] }
        if (leadingAssistants.isNotEmpty()) {
            verifySegmentAssistants(steps.filter { it.index < leadingEnd }, leadingAssistants)
        }
        for ((turn, step) in users.withIndex()) {
            val question = history[userEntries[turn]]
            if (question.before.isNotEmpty()) AgyHistoryText.replay(step.payload, false, question)
            val end = users.getOrNull(turn + 1)?.index ?: Int.MAX_VALUE
            val segment = steps.filter { it.index in (step.index + 1) until end }
            val answers = history.indices.filter { history[it].assistant && turns[it] == turn }.map { history[it] }
            verifySegmentAssistants(segment, answers)
        }
    }

    /** The old question and everything it caused belong to the old selection. */
    fun truncate(copy: WorkingCopy, history: List<Entry>, keepTurns: Int): Int {
        val steps = copy.steps()
        val users = steps.filter { it.explicitUser }
        require(keepTurns in 0..users.size)
        val cut = if (keepTurns == 0) 0 else users.getOrNull(keepTurns)?.index ?: steps.size
        // Verify only the kept prefix so discarded tail errors or stops never block regeneration.
        if (cut > 0 && history.isNotEmpty()) {
            val turns = assignTurns(history)
            val prefixHistory = history.filterIndexed { i, _ -> turns[i] < keepTurns }
            if (prefixHistory.isNotEmpty()) verifyTurns(steps.take(cut), prefixHistory)
        }
        val firstRemovedGeneration = if (cut == 0) 0 else {
            steps.getOrNull(cut)?.payload?.message(5)?.message(20)?.number(3)?.toInt()
                ?: copy.rowCount("gen_metadata")
        }
        copy.db.execSQL("DELETE FROM gen_metadata WHERE idx>=?", arrayOf(firstRemovedGeneration))
        project(copy, copy, copy.root, steps, steps.take(cut), null)
        return steps.size - cut
    }

    fun rewrite(copy: WorkingCopy, history: List<Entry>, start: Int, revoke: Boolean, conversationId: Uuid?): Int {
        var steps = copy.steps()
        val users = steps.filter { it.explicitUser }
        var removedIndices = emptySet<Int>()
        if (history.any { it.deleted || it.changed || revoke && it.selectionChanged }) {
            val changes = locate(steps, users, history, revoke)
            val deletedSteps = locateDeletedSteps(steps, users, history)
            val first = (changes.keys + deletedSteps).minOrNull()
            // Automatically drop dependent native checkpoints after the earliest affected step.
            val invalid = if (first != null) {
                steps.filter { it.kind == CHECKPOINT && it.index > first }.mapTo(mutableSetOf()) { it.index }
            } else emptySet()
            val edits = changes.filterValues { it.changed && !it.deleted }
            val deletedTranscripts = history.mapIndexedNotNull { i, entry ->
                val target = entry.earlierChange ?: entry
                if (target.deleted) target.transcriptNumber ?: (i + 1) else null
            }.toSet()
            if (edits.isNotEmpty()) {
                amend(copy, steps, edits, history, conversationId, deletedSteps, deletedTranscripts)
            } else if (first != null && conversationId != null && deletedTranscripts.isNotEmpty()) {
                syncProtectedCopies(copy, steps, first, emptyMap(), deletedSteps, history, conversationId, deletedTranscripts)
            }
            removedIndices = deletedSteps + invalid
            if (start == 0 && removedIndices.isEmpty()) return 0
            if (edits.isNotEmpty() || (first != null && conversationId != null && deletedTranscripts.isNotEmpty())) {
                steps = copy.steps()
            }
            if (start == 0) {
                val kept = steps.filterNot { it.index in removedIndices }
                val sentinel = if (kept.isEmpty()) blankSentinel(steps) else null
                val surviving = sentinel?.let(::listOf) ?: kept
                project(copy, copy, copy.root, steps, surviving, sentinel)
                return steps.size - surviving.size
            }
        }
        if (start == 0) return 0
        val currentUsers = steps.filter { it.explicitUser }
        val first = startStepIndex(steps, currentUsers, history, start)
        if (conversationId != null) {
            val userEntries = history.indices.filter { !history[it].assistant }
            val records = mutableMapOf<Int, JsonObject>()
            for ((turn, user) in currentUsers.withIndex()) {
                if (user.index < first || user.index in removedIndices) continue
                val question = userEntries.getOrNull(turn)?.let(history::get) ?: continue
                if (question.deleted) continue
                val input = user.payload.message(19) ?: continue
                val next = AgyEarlierHistory.withoutReminder(input, question, conversationId) ?: continue
                copy.db.execSQL("UPDATE steps SET step_payload=? WHERE idx=?",
                    arrayOf(user.payload.rewrite(19 to listOf(next)), user.index))
                val logged = AgyHistoryText.logBody(user.row.str("content").orEmpty(),
                    input.text(2).orEmpty(), AgyProto(next).text(2).orEmpty())
                records[user.index] = JsonObject(user.row + ("content" to JsonPrimitive(logged)))
            }
            if (records.isNotEmpty()) {
                copy.logs.amend(records)
                steps = copy.steps()
            }
        }
        val visible = steps.filter { it.index >= first && it.kind != CHECKPOINT && it.index !in removedIndices }
        // An empty native trajectory would trigger another title generation on the next prompt.
        // Retain one blank text step, with no out-of-window tool call, media or reasoning.
        val sentinel = if (visible.isEmpty()) blankSentinel(steps) else null
        val kept = sentinel?.let(::listOf) ?: visible
        project(copy, copy, copy.root, steps, kept, sentinel)
        return steps.size - kept.size
    }

    private fun blankSentinel(steps: List<Step>): Step =
        steps.lastOrNull { it.kind == RESPONSE && it.payload.message(20)?.text(1) != null } ?: steps.last()

    private fun startStepIndex(steps: List<Step>, users: List<Step>, history: List<Entry>, start: Int): Int {
        if (start >= history.size) return Int.MAX_VALUE
        val turns = assignTurns(history)
        val entry = history[start]
        val turn = turns[start]
        if (!entry.assistant) return users.getOrNull(turn)?.index ?: Int.MAX_VALUE
        if (turn < 0) {
            val segEnd = users.firstOrNull()?.index ?: Int.MAX_VALUE
            val leadingIndices = history.indices.filter { history[it].assistant && turns[it] < 0 }
            val slot = leadingIndices.indexOf(start)
            if (slot <= 0) return 0
            val runs = executionRuns(steps.filter { it.index < segEnd })
            return runs.getOrNull(slot)?.firstOrNull()?.index ?: 0
        }
        val user = users.getOrNull(turn) ?: return Int.MAX_VALUE
        val siblings = history.indices.filter { history[it].assistant && turns[it] == turn }
        val slot = siblings.indexOf(start)
        if (slot <= 0) return user.index + 1
        val segEnd = users.getOrNull(turn + 1)?.index ?: Int.MAX_VALUE
        val runs = executionRuns(steps.filter { it.index in (user.index + 1) until segEnd })
        return runs.getOrNull(slot)?.firstOrNull()?.index ?: (user.index + 1)
    }

    /** The ordinal is within user-authored inputs. Identical earlier questions do not compete for a match. */
    internal fun locate(
        steps: List<Step>,
        users: List<Step>,
        history: List<Entry>,
        revoke: Boolean = false,
    ): Map<Int, Entry> = buildMap {
        val turns = assignTurns(history)
        val groupedAssistants = history.indices
            .filter { history[it].assistant }
            .groupBy { turns[it] }
        for (index in history.indices) {
            val entry = history[index]
            if (entry.deleted) continue
            if (!entry.changed && !(revoke && entry.selectionChanged)) continue
            val turn = turns[index]
            if (!entry.assistant) {
                require(turn in users.indices) { "No explicit user step for turn $turn" }
                put(users[turn].index, entry)
            } else {
                val segStart = if (turn < 0) 0 else {
                    require(turn in users.indices) { "No explicit user step for turn $turn" }
                    users[turn].index + 1
                }
                val segEnd = if (turn < 0) users.firstOrNull()?.index ?: Int.MAX_VALUE
                    else users.getOrNull(turn + 1)?.index ?: Int.MAX_VALUE
                val segment = steps.filter { it.index in segStart until segEnd }
                val siblings = groupedAssistants[turn].orEmpty()
                val targetSegment = if (siblings.size > 1) {
                    val slot = siblings.indexOf(index)
                    val runs = executionRuns(segment)
                    if (runs.size == siblings.size) runs[slot] else {
                        val tail = tailProse(segment)
                        val prose = if (tail.size >= siblings.size) tail else segment.filter { it.responseText() != null }
                        prose.getOrNull(slot)?.let(::listOf).orEmpty()
                    }
                } else segment
                locateAssistantInSegment(targetSegment, entry, turn, revoke, this)
            }
        }
    }

    private fun locateAssistantInSegment(
        segment: List<Step>,
        entry: Entry,
        turn: Int,
        revoke: Boolean,
        out: MutableMap<Int, Entry>,
    ) {
        val allProse = segment.filter { it.responseText() != null }
        val tail = tailProse(segment)
        val prose = tail.ifEmpty { allProse }
        if (prose.isEmpty()) {
            if (!entry.changed && revoke && entry.selectionChanged) {
                segment.lastOrNull()?.let { out[it.index] = entry }
                return
            }
            throw IllegalArgumentException("No editable model text in turn $turn")
        }
        val answer = prose.last()
        val text = answer.responseText().orEmpty()
        val hasPrefix = allProse.size > prose.size || prose.size > 1
        val singleBefore = if (entry.before == "\n\n$text") entry.before.drop(2) else entry.before
        if (singleBefore == text) {
            val after = if (hasPrefix || singleBefore != entry.before) entry.after.removePrefix("\n\n") else entry.after
            out[answer.index] = entry.copy(before = singleBefore, after = after)
            return
        }
        if (prose.size >= 2) {
            val hasEarlierPrefix = allProse.size > prose.size
            val normalized = if (hasEarlierPrefix && entry.before.startsWith("\n\n")) entry.before.drop(2) else entry.before
            val joinedGap = prose.joinToString("\n\n") { it.responseText().orEmpty() }
            val joinedTight = prose.joinToString("") { it.responseText().orEmpty() }
            if (entry.before == joinedGap || entry.before == joinedTight || normalized == joinedGap || normalized == joinedTight) {
                for (earlier in prose.dropLast(1)) {
                    val prevText = earlier.responseText().orEmpty()
                    out[earlier.index] = Entry(assistant = true, before = prevText, after = "")
                }
                val finalAfter = if (hasEarlierPrefix || entry.before.startsWith("\n\n")) {
                    entry.after.removePrefix("\n\n")
                } else entry.after
                out[answer.index] = entry.copy(before = text, after = finalAfter)
                return
            }
        }
        val after = if (hasPrefix || singleBefore != entry.before) entry.after.removePrefix("\n\n") else entry.after
        out[answer.index] = entry.copy(before = singleBefore, after = after)
    }

    private fun locateDeletedSteps(steps: List<Step>, users: List<Step>, history: List<Entry>): Set<Int> {
        val turns = assignTurns(history)
        val grouped = history.indices.groupBy { turns[it] }
        return buildSet {
            for ((turn, indices) in grouped) {
                val entries = indices.map { history[it] }
                if (entries.none { it.deleted }) continue
                val userEntry = entries.firstOrNull { !it.assistant }
                val assistantEntries = entries.filter { it.assistant }
                val segStart = if (turn < 0) 0 else {
                    require(turn in users.indices) { "No explicit user step for deleted turn $turn" }
                    users[turn].index + 1
                }
                val segEnd = if (turn < 0) users.firstOrNull()?.index ?: Int.MAX_VALUE
                    else users.getOrNull(turn + 1)?.index ?: Int.MAX_VALUE
                val segment = steps.filter { it.index in segStart until segEnd }
                val userDeleted = userEntry?.deleted == true
                val hasSurvivingAssistant = assistantEntries.any { !it.deleted }
                if (userDeleted) {
                    add(users[turn].index)
                    if (!hasSurvivingAssistant) {
                        segment.mapTo(this) { it.index }
                        continue
                    }
                }
                val deletedAssistants = assistantEntries.filter { it.deleted }
                if (deletedAssistants.isEmpty()) continue
                if (deletedAssistants.size == assistantEntries.size) {
                    segment.mapTo(this) { it.index }
                } else {
                    val runs = executionRuns(segment)
                    if (runs.size == assistantEntries.size) {
                        for ((slot, ans) in assistantEntries.withIndex()) {
                            if (ans.deleted) runs[slot].mapTo(this) { it.index }
                        }
                    } else {
                        val tail = tailProse(segment)
                        val prose = if (tail.size == assistantEntries.size) tail else segment.filter { it.responseText() != null }
                        for ((slot, ans) in assistantEntries.withIndex()) {
                            if (ans.deleted) prose.getOrNull(slot)?.let { add(it.index) }
                        }
                    }
                }
            }
        }
    }

    private fun amend(
        copy: WorkingCopy,
        steps: List<Step>,
        changes: Map<Int, Entry>,
        history: List<Entry>,
        conversationId: Uuid?,
        deletedSteps: Set<Int> = emptySet(),
        deletedTranscripts: Set<Int> = emptySet(),
    ) {
        val records = mutableMapOf<Int, JsonObject>()
        for (step in steps) {
            val edit = changes[step.index] ?: continue
            val revision = AgyHistoryText.revise(step.payload, step.row, edit)
            val field = if (edit.assistant) 20 else 19
            val bytes = step.payload.rewrite(field to listOf(revision.data))
            val row = JsonObject(step.row + ("content" to JsonPrimitive(revision.logged)))
            if (edit.assistant && edit.stoppedAfter != edit.interrupted) {
                val (payload, record) = reviseStop(AgyProto(bytes), row, edit.stoppedAfter)
                copy.db.execSQL(
                    "UPDATE steps SET step_payload=?,status=?,error_details=? WHERE idx=?",
                    arrayOf(payload.rewrite(), payload.number(4), payload.bytes(31), step.index),
                )
                records[step.index] = record
            } else {
                copy.db.execSQL("UPDATE steps SET step_payload=? WHERE idx=?", arrayOf(bytes, step.index))
                records[step.index] = if (edit.assistant) row.withoutThought() else row
            }
        }
        if (conversationId != null) {
            val first = (changes.keys + deletedSteps).minOrNull()
            if (first != null) {
                collectProtectedCopyUpdates(copy, steps, first, changes, deletedSteps, history, conversationId, deletedTranscripts, records)
            }
        }
        copy.logs.amend(records)
        discardAffectedSnapshots(copy, steps, changes)
    }

    private fun syncProtectedCopies(
        copy: WorkingCopy,
        steps: List<Step>,
        first: Int,
        changes: Map<Int, Entry>,
        deletedSteps: Set<Int>,
        history: List<Entry>,
        conversationId: Uuid,
        deletedTranscripts: Set<Int>,
    ) {
        val records = mutableMapOf<Int, JsonObject>()
        collectProtectedCopyUpdates(copy, steps, first, changes, deletedSteps, history, conversationId, deletedTranscripts, records)
        if (records.isNotEmpty()) copy.logs.amend(records)
    }

    private fun collectProtectedCopyUpdates(
        copy: WorkingCopy,
        steps: List<Step>,
        first: Int,
        changes: Map<Int, Entry>,
        deletedSteps: Set<Int>,
        history: List<Entry>,
        conversationId: Uuid,
        deletedTranscripts: Set<Int>,
        records: MutableMap<Int, JsonObject>,
    ) {
        val edited = history.mapIndexedNotNull { i, entry ->
            val e = entry.earlierChange ?: entry
            if (!e.deleted && e.before != e.after) (e.transcriptNumber ?: i + 1) to e else null
        }.toMap()
        if (edited.isEmpty() && deletedTranscripts.isEmpty()) return
        val userEntries = history.indices.filter { !history[it].assistant }
        steps.filter { it.explicitUser }.forEachIndexed { turn, step ->
            if (step.index <= first || step.index in changes || step.index in deletedSteps) return@forEachIndexed
            val question = userEntries.getOrNull(turn)?.let(history::get) ?: return@forEachIndexed
            if (question.deleted) return@forEachIndexed
            val input = step.payload.message(19) ?: return@forEachIndexed
            val refreshed = AgyEarlierHistory.protectedCopy(input, question, conversationId, edited, deletedTranscripts)
                ?: return@forEachIndexed
            val bytes = step.payload.rewrite(19 to listOf(refreshed))
            copy.db.execSQL("UPDATE steps SET step_payload=? WHERE idx=?", arrayOf(bytes, step.index))
            val logged = AgyHistoryText.logBody(step.row.str("content").orEmpty(),
                input.text(2).orEmpty(), AgyProto(refreshed).text(2).orEmpty())
            records[step.index] = JsonObject(step.row + ("content" to JsonPrimitive(logged)))
        }
    }

    // Native request copies in generation.1.2 contain old USER_REQUEST / answer text.
    // Clear snapshots for generations >= earliest changed step (or any generation quoting old text).
    private fun discardAffectedSnapshots(copy: WorkingCopy, steps: List<Step>, changes: Map<Int, Entry>) {
        val texts = changes.values.map { it.before }.filter { it.isNotEmpty() }
        val carry = changes.values.any { it.earlier != null }
        val firstEdited = changes.keys.minOrNull()
        val targetGen = firstEdited?.let { idx ->
            steps.firstOrNull { it.index == idx }?.payload?.message(5)?.message(20)?.number(3)?.toInt() ?: 0
        } ?: Int.MAX_VALUE
        val indices = copy.db.rawQuery("SELECT idx FROM gen_metadata ORDER BY idx", null).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getInt(0)) }
        }
        for (index in indices) {
            val generation = AgyProto(copy.blob("gen_metadata", "data", index))
            val details = generation.message(1) ?: continue
            val parts = details.messages(2)
            if (parts.isEmpty()) continue
            val found = index >= targetGen || parts.any { part ->
                val body = part.rawText()
                texts.any { it in body } || carry && "<earlier_conversation>" in body
            }
            if (!found) continue
            val bytes = generation.rewrite(1 to listOf(details.rewrite(2 to emptyList())))
            copy.db.execSQL("UPDATE gen_metadata SET data=?,size=CASE WHEN size=0 THEN 0 ELSE ? END WHERE idx=?",
                arrayOf(bytes, bytes.size, index))
        }
    }

    fun merge(
        full: File,
        active: File,
        sid: String,
        added: List<Entry>,
        prefix: Int,
        verify: (List<Step>) -> Unit,
    ) {
        AgyHistoryRewriter.withCopy(active, sid, SQLiteDatabase.OPEN_READONLY) { source ->
            val steps = source.steps()
            verify(steps.take(prefix))
            val appended = steps.drop(prefix)
            if (added.isEmpty()) {
                require(appended.none { it.explicitUser || it.responseText() != null })
            } else {
                verifyTurns(appended, added)
            }
            if (appended.isEmpty()) return@withCopy
            AgyHistoryRewriter.withCopy(full, sid, SQLiteDatabase.OPEN_READWRITE) { target ->
                require(source.trajectory == target.trajectory)
                target.db.beginTransaction()
                try {
                    project(source, target, active, steps, appended, null)
                    target.db.setTransactionSuccessful()
                } finally {
                    target.db.endTransaction()
                }
            }
        }
    }

    private fun project(
        source: WorkingCopy,
        target: WorkingCopy,
        assets: File,
        steps: List<Step>,
        kept: List<Step>,
        sentinel: Step?,
    ) {
        val db = target.db
        val append = source !== target
        val base = if (append) target.rowCount("steps") else 0
        val positions = kept.mapIndexed { i, step -> step.index to base + i }.toMap()
        val first = kept.firstOrNull()
        val firstGen = if (first == null || first.index == 0) 0 else first.payload.message(5)?.message(20)?.number(3)?.toInt() ?: 0
        val targetGenBase = if (append) target.rowCount("gen_metadata") else 0
        val generationOffset = targetGenBase - firstGen
        val keptStepGens = kept.mapNotNull { it.payload.message(5)?.message(20)?.number(3)?.toInt() }.toSet()
        val sourceGenCount = source.rowCount("gen_metadata")
        val genRows = (0 until sourceGenCount).map { i -> i to AgyProto(source.blob("gen_metadata", "data", i)) }
        val genPositions = buildMap<Int, Int> {
            var nextGen = targetGenBase
            for ((i, gen) in genRows) {
                if (i < firstGen) continue
                val refs = gen.numbers(2).mapNotNull { positions[it.toInt()] }
                if (append || refs.isNotEmpty() || i in keptStepGens) {
                    put(i, nextGen++)
                }
            }
        }
        val rows = mutableListOf<JsonObject>()
        val previews = mutableListOf<JsonObject>()
        if (append) {
            rows.addAll(target.logs.rows().values)
            previews.addAll(target.logs.rows(preview = true).values)
        }
        val compact = source.logs.rows(preview = true)
        val from = File(assets, "brain/${source.sessionId}")
        val to = File(target.root, "brain/${target.sessionId}")
        if (append || kept.size != steps.size) {
            val carried = kept.filterNot { it === sentinel }.flatMapTo(mutableSetOf()) { it.media() }
            if (append) {
                for (name in carried) {
                    val file = File(from, ".user_uploaded/$name")
                    val dest = File(to, ".user_uploaded/$name")
                    if (file.exists() && !dest.exists()) {
                        dest.parentFile?.mkdirs()
                        AgyRevisionStore.copyTree(file, dest)
                    }
                }
            } else {
                for (name in steps.flatMap { it.media() } - carried) Files.deleteIfExists(File(to, ".user_uploaded/$name").toPath())
            }
        }
        for (step in steps) {
            val index = positions[step.index]
            val folder = File(from, ".system_generated/steps/${step.index}")
            if (index == null) {
                if (!append) {
                    db.execSQL("DELETE FROM steps WHERE idx=?", arrayOf(step.index))
                    if (folder.exists()) require(WorkspaceSafeDelete.deleteTreeNoFollow(folder))
                }
                continue
            }
            if ((append || index != step.index) && folder.exists()) {
                val dest = File(to, ".system_generated/steps/$index")
                dest.parentFile?.mkdirs()
                if (append) AgyRevisionStore.copyTree(folder, dest) else Files.move(folder.toPath(), dest.toPath())
            }
            val empty = step === sentinel
            var payload = step.payload
            var row = step.row
            var preview = compact[step.index]
            if (empty) {
                val field = if (step.kind == USER) 19 else 20
                val blank = if (step.kind == USER) byteArrayOf(18, 0) else byteArrayOf(10, 0, 66, 0, 96, 2)
                payload = AgyProto(payload.rewrite(field to listOf(blank), 31 to emptyList(), 4 to listOf(AgyProto.varint(3))))
                row = JsonObject(row.withoutThought() - "error" - "error_code" - "tool_calls" - "media" + mapOf(
                    "content" to JsonPrimitive(""), "status" to JsonPrimitive("DONE"),
                ))
                preview = row
            }
            val oldGen = (payload.message(5)?.message(20)?.number(3) ?: 0L).toInt()
            val newGen = genPositions[oldGen] ?: (oldGen + generationOffset).coerceAtLeast(0)
            val relocated = index != step.index || newGen != oldGen
            if (relocated) {
                val metadata = payload.message(5)
                val link = metadata?.message(20)
                if (link != null) {
                    val next = AgyProto(link.move(2, index)).move(3, newGen)
                    payload = AgyProto(payload.rewrite(5 to listOf(metadata.rewrite(20 to listOf(next)))))
                }
                if (step.kind == CHECKPOINT) payload.message(30)?.let { checkpoint ->
                    payload = AgyProto(payload.rewrite(30 to listOf(checkpoint.move(12, index))))
                }
                if (step.kind == TOOL_RESULT) payload = relocateResult(payload, step.index, index)
                if (step.kind == 101) payload = relocateCompletion(payload, positions, source.sessionId)
            }
            if (append) {
                source.copyStep(target, step.index, index)
            }
            if (relocated || payload !== step.payload) {
                val old = if (append) index else step.index
                val fields = mutableListOf("idx=?", "step_payload=?")
                val values = mutableListOf<Any?>(index, payload.rewrite())
                if (relocated) payload.bytes(5)?.let {
                    fields.add("metadata=?")
                    values.add(it)
                }
                if (empty) {
                    fields.add("status=?")
                    values.add(payload.number(4))
                    fields.add("error_details=?")
                    values.add(payload.bytes(31))
                }
                values.add(old)
                db.execSQL("UPDATE steps SET ${fields.joinToString(",")} WHERE idx=?", values.toTypedArray())
            }
            if (row.isNotEmpty()) {
                rows.add(JsonObject(row + ("step_index" to JsonPrimitive(index))))
                previews.add(JsonObject((preview ?: AgyHistoryLogs.preview(row, null)) + ("step_index" to JsonPrimitive(index))))
            }
        }
        target.logs.write(rows, previews)
        updateMetadata(source, target, kept, sentinel, positions, genRows, genPositions)
    }

    private fun Step.media(): List<String> {
        if (kind != USER) return emptyList()
        return payload.message(19)?.messages(9).orEmpty().mapNotNull {
            it.text(5)?.substringAfterLast('/')?.takeIf { name -> name.startsWith("uploaded_media_") }
        }
    }

    private fun JsonObject.withoutThought(): JsonObject {
        val result = (this - "thinking").toMutableMap()
        val truncated = this["truncated_fields"] as? JsonArray
        if (truncated != null && JsonPrimitive("thinking") in truncated) {
            val other = truncated.filterNot { it == JsonPrimitive("thinking") }
            if (other.isEmpty()) result.remove("truncated_fields") else result["truncated_fields"] = JsonArray(other)
        }
        return JsonObject(result)
    }

    private fun AgyProto.move(field: Int, value: Int): ByteArray {
        val bytes = AgyProto.varint(value)
        if (number(field) != null) return rewrite(field to listOf(bytes))
        return if (value == 0) rewrite() else rewrite() + AgyProto.varint(field * 8) + bytes
    }

    private fun relocateResult(payload: AgyProto, old: Int, next: Int): AgyProto {
        var body = payload
        val result = body.message(140)
        val contents = result?.message(2)
        val path = contents?.text(7)
        if (path != null && "/steps/$old/" in path) {
            val output = contents.rewrite(7 to listOf(path.replace("/steps/$old/", "/steps/$next/").encodeToByteArray()))
            body = AgyProto(body.rewrite(140 to listOf(result.rewrite(2 to listOf(output)))))
        }
        val descriptor = body.message(147)
        val origin = descriptor?.message(2)
        if (origin != null) body = AgyProto(body.rewrite(147 to listOf(descriptor.rewrite(2 to listOf(origin.move(2, next))))))
        return body
    }

    private fun relocateCompletion(payload: AgyProto, positions: Map<Int, Int>, sid: String): AgyProto {
        val metadata = payload.message(5) ?: return payload
        val ref = metadata.message(40) ?: return payload
        val notification = payload.message(114) ?: return payload
        val event = notification.message(4) ?: return payload
        val result = event.message(12) ?: return payload
        val source = result.message(1) ?: return payload
        val old = ref.number(2) ?: return payload
        val next = positions[old.toInt()] ?: return payload
        if (next.toLong() == old || ref.text(1) != sid || source.text(1) != sid || result.text(4) != sid ||
            result.number(5) != old || source.number(2) != old) return payload
        val updated = result.rewrite(1 to listOf(source.move(2, next)), 5 to listOf(AgyProto.varint(next)))
        return AgyProto(payload.rewrite(
            5 to listOf(metadata.rewrite(40 to listOf(ref.move(2, next)))),
            114 to listOf(notification.rewrite(4 to listOf(event.rewrite(12 to listOf(updated))))),
        ))
    }

    private fun reviseStop(payload: AgyProto, row: JsonObject, stopped: Boolean): Pair<AgyProto, JsonObject> {
        val answer = requireNotNull(payload.message(20)).move(12, if (stopped) 18 else 2)
        val body = AgyProto(payload.rewrite(20 to listOf(answer), 31 to emptyList())).move(4, if (stopped) 7 else 3)
        val record = row.withoutThought() - "error" - "error_code"
        if (!stopped) return AgyProto(body) to JsonObject(record + ("status" to JsonPrimitive("DONE")))
        val message = "context canceled by user"
        val reason = message.encodeToByteArray()
        val details = byteArrayOf(18) + AgyProto.varint(reason.size) + reason + byteArrayOf(56, 2)
        val bytes = body + AgyProto.varint(31 * 8 + 2) + AgyProto.varint(details.size) + details
        return AgyProto(bytes) to JsonObject(record + mapOf(
            "status" to JsonPrimitive("ERROR"), "error" to JsonPrimitive(message), "error_code" to JsonPrimitive(2),
        ))
    }

    private fun WorkingCopy.copyStep(target: WorkingCopy, index: Int, next: Int) {
        db.rawQuery(
            """SELECT step_type,status,has_subtrajectory,step_format,metadata,error_details,
               permissions,task_details,render_info FROM steps WHERE idx=?""",
            arrayOf(index.toString()),
        ).use {
            require(it.moveToFirst())
            target.db.execSQL(
                """INSERT INTO steps(idx,step_type,status,has_subtrajectory,step_format,metadata,error_details,
                   permissions,task_details,render_info,step_payload) VALUES(?,?,?,?,?,?,?,?,?,?,?)""",
                arrayOf(next, it.getInt(0), it.getInt(1), it.getInt(2), it.getInt(3), it.getBlob(4),
                    it.getBlob(5), it.getBlob(6), it.getBlob(7), it.getBlob(8), blob("steps", "step_payload", index)),
            )
        }
    }

    private fun updateMetadata(
        source: WorkingCopy,
        target: WorkingCopy,
        kept: List<Step>,
        sentinel: Step?,
        positions: Map<Int, Int>,
        genRows: List<Pair<Int, AgyProto>>,
        genPositions: Map<Int, Int>,
    ) {
        val append = source !== target
        val db = target.db
        var next = if (append) target.rowCount("executor_metadata") else 0
        for (i in 0 until source.rowCount("executor_metadata")) {
            val run = AgyProto(source.blob("executor_metadata", "data", i))
            val last = (run.number(3) ?: 0).toInt()
            val end = positions[last] ?: run.text(9)?.let { execId ->
                kept.lastOrNull { it !== sentinel && it.executionId() == execId }?.let { positions[it.index] }
            }
            if (end == null) {
                if (!append) db.execSQL("DELETE FROM executor_metadata WHERE idx=?", arrayOf(i))
                continue
            }
            val value = if (end == last) run.rewrite() else run.move(3, end)
            if (append) db.execSQL("INSERT INTO executor_metadata(idx,data) VALUES(?,?)", arrayOf(next, value))
            else if (end != last || i != next) {
                db.execSQL("UPDATE executor_metadata SET idx=?,data=? WHERE idx=?", arrayOf(next, value, i))
            }
            next++
        }
        for ((i, generation) in genRows) {
            val index = genPositions[i]
            if (index == null) {
                if (!append) db.execSQL("DELETE FROM gen_metadata WHERE idx=?", arrayOf(i))
                continue
            }
            val details = generation.message(1)
            val refs = generation.numbers(2).mapNotNull { positions[it.toInt()] }
            val payload = if (details == null) generation else {
                // These request snapshots include original questions, answers and compaction
                // inputs. AGY recomputes them from the surviving steps on the next prompt.
                val attributes = details.messages(20).map { attribute ->
                    when (attribute.text(1)) {
                        "last_step_index" -> refs.firstOrNull()?.takeIf { it > 0 }?.let {
                            attribute.rewrite(2 to listOf((it - 1).toString().encodeToByteArray()))
                        }
                        "last_execution_id" -> if (index == 0) null else attribute.rewrite()
                        else -> attribute.rewrite()
                    }
                }
                val cleaned = details.rewrite(2 to emptyList(), 20 to attributes)
                AgyProto(generation.rewrite(1 to listOf(cleaned)))
            }
            val packed = refs.flatMap { AgyProto.varint(it).asIterable() }.toByteArray()
            val bytes = if (packed.isEmpty()) payload.rewrite(2 to emptyList())
                else payload.rewrite(2 to listOf(packed))
            if (append) {
                db.execSQL("INSERT INTO gen_metadata(idx,data,size) VALUES(?,?,?)", arrayOf(index, bytes, bytes.size))
            } else {
                db.execSQL(
                    "UPDATE gen_metadata SET idx=?,data=?,size=CASE WHEN size=0 THEN 0 ELSE ? END WHERE idx=?",
                    arrayOf(index, bytes, bytes.size, i),
                )
            }
        }
    }
}

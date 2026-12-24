package me.rerere.rikkihub.data.cli

import android.database.sqlite.SQLiteDatabase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.Entry
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.Step
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.WorkingCopy
import me.rerere.rikkihub.service.attachmentDigest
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

    /** Called only on a closed turn with its explicit input and ordered media already verified. */
    fun stoppedProse(turn: List<Step>): List<Step>? {
        val question = turn.singleOrNull { it.explicitUser } ?: return null
        val execution = question.executionId() ?: return null
        val segment = turn.dropWhile { it.index <= question.index }
        for (step in segment) {
            if (step.kind == 101) continue
            if (step.executionId() != execution) return null
            when (step.kind) {
                RESPONSE -> if (!step.modelText()) return null
                TOOL_RESULT -> if (step.terminalResult == null) return null
                CHECKPOINT -> if (!AgyGenerationEvidence.checkpoint(step, execution)) return null
                17 -> continue
                else -> return null
            }
        }
        val tail = tailProse(segment)
        if (tail.isEmpty() && segment.any { it.kind == 17 }) return null
        return tail
    }

    /** Continuation requests are private protocol steps, not additional chat questions.
     * The selected stopped answer is projected onto its original response afterwards. */
    fun removeStoppedContinuations(copy: WorkingCopy, steps: List<Step>, ranges: List<IntRange>) {
        val removed = ranges.flatMapTo(hashSetOf()) { it.toList() }
        val first = removed.min()
        val kept = steps.mapNotNull { step ->
            when {
                step.kind == CHECKPOINT && step.index >= first -> null
                step.index !in removed || step.kind == TOOL_RESULT -> step
                step.kind == RESPONSE && step.payload.message(20)?.messages(7).orEmpty().isNotEmpty() -> {
                    val text = step.responseText() ?: return@mapNotNull step
                    val change = AgyHistoryText.revise(step.payload, step.row, Entry(true, text, ""))
                    step.copy(
                        payload = AgyProto(step.payload.setBytes(20, change.data)),
                        row = JsonObject(step.row.withoutThought() + ("content" to JsonPrimitive(""))),
                    )
                }
                else -> null
            }
        }
        project(copy, copy, copy.root, steps, kept, null)
    }

    private fun Step.modelText(): Boolean {
        val source = payload.message(5)?.number(3)
        val author = row.str("source")
        return (source == 2L || source == null && author == "MODEL") && (author == null || author == "MODEL")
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

    private fun verifySingleAssistant(segment: List<Step>, answer: Entry, execution: String? = null) {
        val allProse = segment.filter { it.responseText() != null }
        val tail = tailProse(segment)
        if (answer.stoppedByUser) {
            // Only a frozen local answer can have a missing step or a late native suffix.
            if (tail.isEmpty() || matchesProse(answer.before, tail, allProse.size > tail.size)) return
            val owner = requireNotNull(tail.map { it.executionId() }.distinct().singleOrNull())
            require((execution == null || owner == execution) && tail.all { it.modelText() })
            return
        }
        if (tail.isNotEmpty()) {
            if (answer.before.isEmpty() && (answer.interrupted || answer.mixed || tail.all { it.isErrorStep() })) return
            require(matchesProse(answer.before, tail, hasPrefix = allProse.size > tail.size))
        } else {
            require(answer.before.isEmpty() || segment.any { it.isErrorStep() })
        }
    }

    private fun verifySegmentAssistants(segment: List<Step>, answers: List<Entry>, execution: String? = null) {
        if (answers.isEmpty()) {
            val completedTail = tailProse(segment).filterNot { it.isErrorStep() }
            require(completedTail.isEmpty())
            return
        }
        if (answers.size == 1) {
            verifySingleAssistant(segment, answers.single(), execution)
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
        verifySegmentAssistants(steps.takeWhile { it.index < leadingEnd }, leadingAssistants)
        for ((turn, step) in users.withIndex()) {
            val question = history[userEntries[turn]]
            if (question.before.isNotEmpty()) AgyHistoryText.replay(step.payload, false, question)
            val end = users.getOrNull(turn + 1)?.index ?: Int.MAX_VALUE
            val segment = steps.filter { it.index in (step.index + 1) until end }
            val answers = history.indices.filter { history[it].assistant && turns[it] == turn }.map { history[it] }
            verifySegmentAssistants(segment, answers, step.executionId())
        }
    }

    /** Cut at the original explicit-user ordinal. A hidden middle turn still occupies its source slot. */
    fun truncate(copy: WorkingCopy, history: List<Entry>, keepTurns: Int, conversationId: Uuid?, start: Int = 0): Int {
        val steps = copy.steps()
        val users = steps.filter { it.explicitUser }
        require(keepTurns in 0..users.size)
        val turns = assignTurns(history)
        val prefix = history.filterIndexed { i, _ -> turns[i] < keepTurns }
        val cut = if (prefix.isEmpty() && keepTurns == 0) 0 else users.getOrNull(keepTurns)?.index ?: steps.size
        require(start in 0..prefix.size)
        // A stop or incomplete response beyond the cut must not block regeneration.
        verifyTurns(steps.take(cut), prefix)
        val firstRemovedGeneration = if (cut == 0) 0 else {
            steps.getOrNull(cut)?.payload?.message(5)?.message(20)?.number(3)?.toInt()
                ?: copy.rowCount("gen_metadata")
        }
        copy.db.execSQL("DELETE FROM gen_metadata WHERE idx>=?", arrayOf(firstRemovedGeneration))
        if (cut == 0 || start == 0 && prefix.none { it.deleted || it.changed || it.selectionChanged || it.stoppedByUser } &&
            steps.take(cut).none { it.kind == TOOL_RESULT || it.kind == RESPONSE && it.payload.message(20)?.messages(7).orEmpty().isNotEmpty() }
        ) {
            project(copy, copy, copy.root, steps, steps.take(cut), null)
            return steps.size - cut
        }
        return rewrite(copy, prefix, start, true, conversationId, steps, cut)
    }

    fun rewrite(
        copy: WorkingCopy,
        history: List<Entry>,
        start: Int,
        revoke: Boolean,
        conversationId: Uuid?,
        original: List<Step> = copy.steps(),
        end: Int = original.size,
    ): Int {
        val steps = original.subList(0, end)
        val users = steps.filter { it.explicitUser }
        val first = if (start == 0) 0 else startStepIndex(steps, users, history, start)
        val changes = locate(steps, users, history, revoke)
        val removed = locateDeletedSteps(steps, users, history).toMutableSet()
        val toolChanges = projectTools(copy, steps, history, removed, first, start, changes.keys.minOrNull())
        val affected = (changes.keys + removed + toolChanges).minOrNull()
        for (step in steps) {
            if (step.kind == CHECKPOINT && (start > 0 || affected != null && step.index > affected)) removed += step.index
        }
        val edits = changes.filter { (index, entry) ->
            index >= first && index !in removed && (entry.bodyChanged || entry.mediaChanged)
        }
        val deletedTranscripts = history.mapIndexedNotNull { i, entry ->
            val target = entry.earlierChange ?: entry
            if (target.deleted || target.removedToolIds.isNotEmpty() || target.toolOutputChanges.isNotEmpty() ||
                target.mediaChanged
            ) target.transcriptNumber ?: (i + 1) else null
        }.toSet()
        val current = if (toolChanges.isEmpty()) steps else copy.steps(end)
        amend(copy, current, edits, history, conversationId, removed, deletedTranscripts, first, start)
        val visible = copy.steps().filter { it.index in first until end && it.index !in removed }
        // An empty trajectory restarts title generation. Keep one blank response, never a tool or its assets.
        val sentinel = if (visible.isEmpty()) blankSentinel(steps) else null
        val kept = sentinel?.let(::listOf) ?: visible
        project(copy, copy, copy.root, original, kept, sentinel)
        return original.size - kept.size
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
            if (entry.assistant && !entry.stoppedByUser && !entry.bodyChanged &&
                (entry.removedToolIds.isNotEmpty() || entry.toolOutputChanges.isNotEmpty())
            ) continue
            if (!entry.changed && !entry.stoppedByUser && !(revoke && entry.selectionChanged)) continue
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
                        require(tail.size == siblings.size)
                        listOf(tail[slot])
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
        val prose = tailProse(segment)
        if (prose.isEmpty()) {
            if (entry.stoppedByUser) return
            if (!entry.changed && revoke && entry.selectionChanged) {
                segment.lastOrNull()?.let { out[it.index] = entry }
                return
            }
            throw IllegalArgumentException("No editable model text in turn $turn")
        }
        val answer = prose.last()
        val text = answer.responseText().orEmpty()
        if (entry.stoppedByUser) {
            val before = prose.joinToString("\n\n") { it.responseText().orEmpty() }
            val after = if (allProse.size > prose.size && entry.before == "\n\n$before") {
                entry.after.removePrefix("\n\n")
            } else entry.after
            if (before == after && !entry.selectionChanged) return
            require(prose.all { it.modelText() } && prose.map { it.executionId() }.distinct().singleOrNull() != null)
            for (earlier in prose.dropLast(1)) {
                out[earlier.index] = Entry(true, earlier.responseText().orEmpty(), "")
            }
            // Keep the status of the real response. Editing visible text does not finish a stopped turn.
            out[answer.index] = entry.copy(before = text, after = after, stoppedAfter = entry.interrupted)
            return
        }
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
                        val prose = segment.filter { it.responseText() != null }
                        require(prose.size == assistantEntries.size && segment.none {
                            it.kind == TOOL_RESULT || it.payload.message(20)?.messages(7).orEmpty().isNotEmpty()
                        })
                        for ((slot, ans) in assistantEntries.withIndex()) {
                            if (ans.deleted) add(prose[slot].index)
                        }
                    }
                }
            }
        }
    }

    /** A result belongs to a call in its own explicit-user turn, even when names or inputs repeat. */
    private fun projectTools(
        copy: WorkingCopy,
        steps: List<Step>,
        history: List<Entry>,
        removed: MutableSet<Int>,
        first: Int,
        start: Int,
        firstEdit: Int?,
    ): Set<Int> {
        val turns = assignTurns(history)
        val answers = (start until history.size).filter { history[it].assistant && !history[it].deleted }
            .groupBy({ turns[it] }, history::get)
        var turn = -1
        val segments = steps.groupBy { step ->
            if (step.explicitUser) turn++
            turn
        }
        val changed = mutableSetOf<Int>()
        val records = mutableMapOf<Int, JsonObject>()
        val access = history.firstNotNullOfOrNull { it.historyAccess }
        var invalidateReads = if (first > 0) first else minOf(firstEdit ?: Int.MAX_VALUE, removed.minOrNull() ?: Int.MAX_VALUE)
        for ((ordinal, segment) in segments) {
            if (segment.last().index < first) continue
            val requests = segment.filter {
                it.kind == RESPONSE && it.index >= first && it.index !in removed &&
                    it.payload.message(20)?.messages(7).orEmpty().isNotEmpty()
            }
            val calls = requests.flatMap { it.payload.message(20)?.messages(7).orEmpty() }
            val entries = answers[ordinal].orEmpty()
            val deleted = entries.flatMapTo(mutableSetOf()) { it.removedToolIds }
            val outputs = buildMap { entries.forEach { putAll(it.toolOutputChanges) } }
            val results = segment.filter { it.kind == TOOL_RESULT && it.index >= first && it.index !in removed }
                .groupBy { requireNotNull(it.payload.message(5)?.message(4)?.text(1)) }
            if (deleted.isNotEmpty() || outputs.isNotEmpty()) {
                invalidateReads = minOf(invalidateReads, segment.first().index)
                val originalIds = entries.flatMap { it.originalToolIds }
                val ids = calls.map { it.text(1) }
                for (id in deleted + outputs.keys) {
                    require(ids.count { it == id } == 1 && (originalIds.isEmpty() || originalIds.count { it == id } == 1))
                }
            }
            val claimed = mutableSetOf<Int>()
            val issued = mutableSetOf<Pair<String, String>>()
            val discarded = mutableMapOf<Int, MutableSet<String>>()
            for (request in requests) {
                val execution = requireNotNull(request.executionId())
                for (call in request.payload.message(20)?.messages(7).orEmpty()) {
                    val id = requireNotNull(call.text(1))
                    require(issued.add(execution to id))
                    val actual = results[id].orEmpty().filter { it.executionId() == execution }
                    val complete = actual.any { it.terminalResult != null }
                    if (complete) require(actual.all { it.index > request.index && it.receiptOf(call, execution) })
                    // A request without a terminal result is not a replayable grant. Never
                    // transfer a pending command to a different writer or synthesize its result.
                    if (id in deleted || !complete ||
                        actual.any { call.readsExpiredView(request.index >= invalidateReads, access, it) }
                    ) {
                        discarded.getOrPut(request.index) { mutableSetOf() }.add(id)
                        invalidateReads = minOf(invalidateReads, request.index)
                    } else {
                        actual.mapTo(claimed) { it.index }
                    }
                }
            }
            for (rows in results.values) {
                for (row in rows) if (row.index !in claimed) removed += row.index
            }
            if (discarded.isEmpty() && outputs.isEmpty()) continue
            for (step in requests) {
                val excluded = discarded[step.index] ?: continue
                val answer = requireNotNull(step.payload.message(20))
                val batch = answer.messages(7)
                val keep = batch.map { it.text(1) !in excluded }
                if (keep.none { it } && answer.text(1).isNullOrEmpty()) {
                    removed += step.index
                    continue
                }
                val next = answer.rewrite(
                    7 to batch.mapIndexed { i, call -> if (keep[i]) call.rewrite() else null },
                    3 to emptyList(), 11 to emptyList(), 14 to emptyList(),
                )
                copy.db.execSQL("UPDATE steps SET step_payload=?,render_info=NULL WHERE idx=?",
                    arrayOf(step.payload.setBytes(20, next), step.index))
                val logged = step.row.arr("tool_calls")
                require(logged.isEmpty() || logged.size == batch.size)
                val retained = logged.filterIndexed { i, _ -> keep[i] }
                records[step.index] = JsonObject(step.row.withoutThought() + ("tool_calls" to JsonArray(retained)))
                changed += step.index
            }
            for ((id, edit) in outputs) {
                if (discarded.values.any { id in it }) continue
                val step = results[id].orEmpty().single()
                val result = requireNotNull(step.payload.message(140))
                val output = requireNotNull(result.message(2)?.text(1))
                val (before, after) = edit
                require(before == output || before == step.row.str("content") ||
                    before.isNotEmpty() && output.endsWith("\n$before"))
                // The original file and rendering can still reveal text removed from this result.
                val body = result.setBytes(2, AgyProto.textField(1, after))
                copy.db.execSQL("UPDATE steps SET step_payload=?,render_info=NULL WHERE idx=?",
                    arrayOf(step.payload.setBytes(140, body), step.index))
                val folder = File(copy.root, "brain/${copy.sessionId}/.system_generated/steps/${step.index}")
                if (folder.exists()) require(WorkspaceSafeDelete.deleteTreeNoFollow(folder))
                records[step.index] = JsonObject(step.row + ("content" to JsonPrimitive(after)))
                changed += step.index
            }
        }
        for (step in steps) {
            if (step.kind != 101) continue
            val ref = step.payload.message(5)?.message(40) ?: continue
            val index = (ref.number(2) ?: 0L).toInt()
            if (index < first || index in removed || index in changed) removed += step.index
        }
        if (records.isNotEmpty()) copy.logs.amend(records)
        return changed
    }

    private fun AgyProto.readsExpiredView(
        historyChanged: Boolean,
        access: CliPrompts.HistoryAccess?,
        receipt: Step,
    ): Boolean {
        val name = text(2) ?: return false
        val server = access?.server ?: AcpLocalBridge.SERVER_NAME
        val wrapped = name == "call_mcp_tool" || name == "mcp_tool" || name == "run_mcp_tool"
        val direct = name.removePrefix("mcp_${server}_")
        val bridge = direct.startsWith(AcpLocalBridge.NATIVE_PREFIX) || direct.startsWith(AcpLocalBridge.EXTERNAL_PREFIX)
        if (!wrapped && !bridge && name != "read_file" && name != "view_file" && name != "run_command") return false
        fun parse(raw: String?) = raw?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        val input = parse(text(3))
        if (name == "run_command") return input?.let(AgyGuardEvaluator::resultPath) != null
        val result = receipt.payload.message(140)?.message(2)
        // A clipped result preview can still carry the complete original call and output in its typed receipt.
        val typed = result?.message(6)?.takeIf { access != null && receipt.terminalResult == "DONE" }
        if (wrapped || bridge) {
            val mcp = typed?.takeIf { it.text(1) == "type.googleapis.com/exa.cortex.core.tools.McpTool" }?.message(2)
            val target = mcp?.message(2)
            target?.text(1)?.let { require(it == text(1)) }
            val owner = mcp?.text(1) ?: if (wrapped) {
                input?.str("ServerName") ?: input?.str("serverName") ?: input?.str("server_name")
            } else server
            if (owner != server) return false
            val wire = target?.text(2) ?: if (wrapped) {
                input?.str("ToolName") ?: input?.str("toolName") ?: input?.str("tool_name") ?: return false
            } else direct
            if (historyChanged && wire == "rk__history_read") return true
            if (access == null || receipt.terminalResult != "DONE") return false
            val args = if (target != null) parse(target.text(3)) else if (wrapped) {
                input?.obj("Arguments") ?: input?.obj("arguments") ?: parse(input?.str("Arguments") ?: input?.str("arguments"))
            } else input
            return access.expiredBridgeRead(wire, args) { mcp?.text(3) ?: result?.text(1) }
        }
        val source = typed?.takeIf { it.text(1) == "type.googleapis.com/exa.cortex.core.tools.ReadFile" }?.message(2)?.text(3)
        val raw = source ?: input?.let(AgyGuardEvaluator::argPath) ?: return false
        val path = AgyGuardEvaluator.normalizeGuestPath(raw.removePrefix("file://"), access?.cwd ?: "/workspace")
        if (path.startsWith("${AgyGuardEvaluator.AGY_PROFILE_GUEST_DIR}/result-") && path.endsWith(".txt") ||
            "/.system_generated/steps/" in path && path.endsWith("/output.txt")
        ) return true
        if (historyChanged && (path.startsWith("${CliHistory.GUEST_DIR}/") || "/.system_generated/logs/" in path)) return true
        return access != null && receipt.terminalResult == "DONE" &&
            access.expiredFileRead(path, input) { result?.text(1) }
    }

    private fun amend(
        copy: WorkingCopy,
        steps: List<Step>,
        changes: Map<Int, Entry>,
        history: List<Entry>,
        conversationId: Uuid?,
        deletedSteps: Set<Int>,
        deletedTranscripts: Set<Int>,
        first: Int,
        start: Int,
    ) {
        val stopped = history.mapIndexedNotNull { i, entry ->
            if (i >= start && !entry.deleted && entry.stoppedByUser) (entry.transcriptNumber ?: i + 1) to entry else null
        }.toMap()
        val edited = history.mapIndexedNotNull { i, entry ->
            val e = entry.earlierChange ?: entry
            if (!e.deleted && e.before != e.after) (e.transcriptNumber ?: i + 1) to e else null
        }.toMap()
        val questions = history.filterNot { it.assistant }
        var turn = -1
        val records = mutableMapOf<Int, JsonObject>()
        for (step in steps) {
            if (step.explicitUser) turn++
            if (step.index < first || step.index in deletedSteps) continue
            val edit = changes[step.index]
            var payload = step.payload
            var row = step.row
            if (step.explicitUser && conversationId != null) {
                val question = questions[turn]
                val input = requireNotNull(payload.message(19))
                val refreshed = when {
                    question.earlier != null -> null
                    first > 0 -> AgyEarlierHistory.withoutReminder(input, question, conversationId, stopped)
                    edited.isNotEmpty() || deletedTranscripts.isNotEmpty() ->
                        AgyEarlierHistory.protectedCopy(input, question, conversationId, edited, deletedTranscripts)
                    else -> null
                }
                if (refreshed != null) {
                    payload = AgyProto(payload.setBytes(19, refreshed))
                    val logged = AgyHistoryText.logBody(row.str("content").orEmpty(),
                        input.text(2).orEmpty(), AgyProto(refreshed).text(2).orEmpty())
                    row = JsonObject(row + ("content" to JsonPrimitive(logged)))
                }
            }
            if (edit != null) {
                val revision = AgyHistoryText.revise(payload, row, edit)
                var body = AgyProto(revision.data)
                row = JsonObject(row + ("content" to JsonPrimitive(revision.logged)))
                val retained = revision.retainedMedia
                if (retained != null) {
                    val media = body.messages(9)
                    val paths = media.map { requireNotNull(it.text(5)) }
                    val chosen = retained.associateWith { paths[it] }
                    body = AgyProto(body.rewrite(9 to media.mapIndexed { i, item -> if (i in chosen) item.rewrite() else null }))
                    row = AgyHistoryLogs.media(row, paths, chosen)
                }
                if (edit.restoreMedia != null) {
                    val restored = requireNotNull(edit.restoredMedia)
                    val bytes = java.io.ByteArrayOutputStream()
                    bytes.write(body.rewrite(9 to emptyList()))
                    for (item in restored.items) bytes.write(AgyProto.lengthDelimited(9, item))
                    body = AgyProto(bytes.toByteArray())
                    if (restored.items.isNotEmpty() || "media" in row) row = AgyHistoryLogs.withMedia(row, restored.log)
                }
                payload = AgyProto(payload.setBytes(if (edit.assistant) 20 else 19, body.rewrite()))
                if (edit.assistant) row = row.withoutThought()
            }
            if (payload === step.payload) continue
            if (edit != null && edit.assistant && edit.stoppedAfter != edit.interrupted) {
                val (stopped, record) = reviseStop(payload, row, edit.stoppedAfter)
                copy.db.execSQL(
                    "UPDATE steps SET step_payload=?,status=?,error_details=?,render_info=NULL WHERE idx=?",
                    arrayOf(stopped.rewrite(), stopped.number(4), stopped.bytes(31), step.index),
                )
                records[step.index] = record
            } else {
                copy.db.execSQL("UPDATE steps SET step_payload=?,render_info=NULL WHERE idx=?", arrayOf(payload.rewrite(), step.index))
                records[step.index] = row
            }
        }
        if (records.isNotEmpty()) copy.logs.amend(records)
    }
    fun merge(
        full: File,
        active: File,
        sid: String,
        added: List<Entry>,
        prefix: Int?,
        conversationId: Uuid?,
        cut: Boolean = false,
        history: List<Entry> = emptyList(),
        verify: (List<Step>) -> Unit,
    ) {
        AgyHistoryRewriter.withCopy(active, sid, SQLiteDatabase.OPEN_READONLY) { source ->
            val steps = source.steps()
            val questions = added.count { !it.assistant }
            val first = if (prefix == null) {
                // An undo starts from a different sealed projection of the same native trajectory.
                verify(steps)
                val users = steps.filter { it.explicitUser }
                require(questions in 1..users.size && !added.first().assistant)
                users[users.size - questions].index
            } else {
                verify(steps.take(prefix))
                prefix
            }
            if (cut && added.isEmpty()) return@withCopy
            val appended = steps.drop(first).let { tail ->
                if (!cut) tail else {
                    val end = tail.filter { it.explicitUser }.getOrNull(questions)?.index ?: steps.size
                    tail.take(end - first)
                }
            }
            if (added.isEmpty()) {
                require(appended.none {
                    it.explicitUser || it.responseText() != null || it.kind == TOOL_RESULT ||
                        it.payload.message(20)?.messages(7).orEmpty().isNotEmpty()
                })
            } else {
                verifyTurns(appended, added)
            }
            if (appended.isEmpty()) return@withCopy
            // A checkpoint created in the active view summarizes that view alone. Restoring the
            // full source must not import that summary or an injected copy of the temporary prefix.
            val inputs = added.filterNot { it.assistant }.iterator()
            val stopped = history.mapIndexedNotNull { i, entry ->
                if (entry.stoppedByUser) (entry.transcriptNumber ?: i + 1) to entry.original() else null
            }.toMap()
            val kept = appended.filterNot { it.kind == CHECKPOINT }.map { step ->
                if (!step.explicitUser || conversationId == null) return@map step
                val question = inputs.next()
                if (question.historyCopy == null) return@map step
                val input = requireNotNull(step.payload.message(19))
                val clean = AgyEarlierHistory.withoutReminder(input, question, conversationId, stopped) ?: return@map step
                val text = AgyHistoryText.logBody(step.row.str("content").orEmpty(), input.text(2).orEmpty(),
                    AgyProto(clean).text(2).orEmpty())
                step.copy(payload = AgyProto(step.payload.setBytes(19, clean)),
                    row = JsonObject(step.row + ("content" to JsonPrimitive(text))))
            }
            AgyHistoryRewriter.editCopy(full, sid) { target ->
                require(source.trajectory == target.trajectory)
                project(source, target, active, steps, kept, null)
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
        val keptStepGens = kept.mapNotNull { it.payload.message(5)?.message(20)?.let { ref -> (ref.number(3) ?: 0L).toInt() } }.toSet()
        val sourceGenCount = source.rowCount("gen_metadata")
        val genRows = (0 until sourceGenCount).map { i -> i to AgyProto(source.blob("gen_metadata", "data", i)) }
        val genPositions = buildMap<Int, Int> {
            var nextGen = targetGenBase
            for ((i, gen) in genRows) {
                if (i < firstGen) continue
                val refs = gen.numbers(2).mapNotNull { positions[it.toInt()] }
                if (refs.isNotEmpty() || i in keptStepGens) {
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
        val carried = kept.filterNot { it === sentinel }.flatMapTo(mutableSetOf()) { it.media() }
        if (append) {
            for (name in carried) {
                val file = File(from, ".user_uploaded/$name")
                val dest = File(to, ".user_uploaded/$name")
                if (!dest.exists()) AgyRevisionStore.copyTree(file, dest)
                require(dest.isFile && dest.attachmentDigest() == file.attachmentDigest())
            }
        } else {
            val uploaded = steps.flatMapTo(mutableSetOf()) { it.media() }
            for (asset in File(to, ".user_uploaded").listFiles().orEmpty()) {
                if ((asset.name in uploaded || asset.name.startsWith("uploaded_media_")) && asset.name !in carried) {
                    require(WorkspaceSafeDelete.deleteTreeNoFollow(asset))
                }
            }
        }
        val selected = kept.associateBy { it.index }
        for (original in steps) {
            val saved = selected[original.index] ?: original
            val step = if (saved === sentinel) saved else detachOutput(saved)
            val index = positions[step.index]
            val folder = File(from, ".system_generated/steps/${step.index}")
            if (index == null) {
                if (!append) {
                    db.execSQL("DELETE FROM steps WHERE idx=?", arrayOf(step.index))
                    if (folder.exists()) require(WorkspaceSafeDelete.deleteTreeNoFollow(folder))
                }
                continue
            }
            if (step === sentinel && folder.exists()) require(WorkspaceSafeDelete.deleteTreeNoFollow(folder))
            if ((append || index != step.index) && folder.exists()) {
                val dest = File(to, ".system_generated/steps/$index")
                dest.parentFile?.mkdirs()
                if (append) AgyRevisionStore.copyStepAssets(folder, dest) else Files.move(folder.toPath(), dest.toPath())
            }
            val empty = step === sentinel
            var payload = step.payload
            var row = step.row
            var preview = compact[step.index]
            if (step !== saved || step !== original) preview = AgyHistoryLogs.preview(row, preview)
            if (empty) {
                val metadata = requireNotNull(payload.message(5))
                val neutral = AgyProto(metadata.rewrite(4 to emptyList(), 40 to emptyList())).move(3, 2)
                payload = AgyProto(byteArrayOf(8, RESPONSE.toByte(), 32, 3) + AgyProto.lengthDelimited(5, neutral) +
                    AgyProto.lengthDelimited(20, byteArrayOf(10, 0, 66, 0, 96, 2)))
                row = JsonObject(row.filterKeys { it == "created_at" || it == "model" } + mapOf(
                    "type" to JsonPrimitive("PLANNER_RESPONSE"), "source" to JsonPrimitive("MODEL"),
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
            if (relocated || empty || step !== saved || append && payload !== original.payload) {
                val old = if (append) index else step.index
                val fields = mutableListOf("idx=?", "step_payload=?")
                val values = mutableListOf<Any?>(index, payload.rewrite())
                if (relocated || empty) payload.bytes(5)?.let {
                    fields.add("metadata=?")
                    values.add(it)
                }
                if (!empty && (step !== original || relocated && step.kind == TOOL_RESULT)) fields.add("render_info=NULL")
                if (empty) {
                    fields.addAll(listOf("step_type=$RESPONSE", "has_subtrajectory=0", "permissions=NULL",
                        "task_details=NULL", "render_info=NULL"))
                    fields.add("status=?")
                    values.add(payload.number(4))
                    fields.add("error_details=?")
                    values.add(payload.bytes(31))
                }
                values.add(old)
                db.execSQL("UPDATE steps SET ${fields.joinToString(",")} WHERE idx=?", values.toTypedArray())
            }
            if (row.isNotEmpty()) {
                rows.add(JsonObject(row - "stepIndex" + ("step_index" to JsonPrimitive(index))))
                previews.add(JsonObject((preview ?: AgyHistoryLogs.preview(row, null)) - "stepIndex" +
                    ("step_index" to JsonPrimitive(index))))
            }
        }
        target.logs.write(rows, previews)
        if (!append) {
            // A live writer can already have created assets for a later, uncommitted step.
            val folder = File(to, ".system_generated/steps")
            for (asset in folder.listFiles().orEmpty()) {
                val index = asset.name.toIntOrNull() ?: continue
                if (index !in kept.indices) require(WorkspaceSafeDelete.deleteTreeNoFollow(asset))
            }
        }
        updateMetadata(source, target, kept, sentinel, positions, genRows, genPositions)
    }

    private fun Step.media(): List<String> {
        if (kind != USER) return emptyList()
        return payload.message(19)?.messages(9).orEmpty().mapNotNull {
            val path = it.text(5) ?: return@mapNotNull null
            path.substringAfterLast('/').takeIf { name ->
                name.isNotEmpty() && name != "." && name != ".." &&
                    (name.startsWith("uploaded_media_") || path.endsWith("/.user_uploaded/$name"))
            }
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

    /** A tool's preview is historical content. Its private output belongs to the original execution only. */
    internal fun detachOutput(step: Step): Step {
        if (step.kind != TOOL_RESULT) return step
        val result = step.payload.message(140) ?: return step
        val body = result.message(2) ?: return step
        val path = body.text(7) ?: return step
        if ("/.system_generated/steps/" !in path || !path.endsWith("/output.txt")) return step
        var preview = AgyProto(body.rewrite(7 to emptyList()))
        val value = body.text(1)
        if (value != null && path in value) {
            preview = AgyProto(preview.setBytes(1, value.replace(path, "[output unavailable]").encodeToByteArray()))
        }
        val content = step.row.str("content")
        val row = if (content != null && path in content) {
            JsonObject(step.row + ("content" to JsonPrimitive(content.replace(path, "[output unavailable]"))))
        } else step.row
        return step.copy(payload = AgyProto(step.payload.setBytes(140, result.setBytes(2, preview.rewrite()))), row = row)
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

    /** Keep the fork's own trajectory, profile and parent binding. Only the off-mount undo
     * archive receives the full, verified step sequence and its corresponding generation rows. */
    fun copyForkSource(source: WorkingCopy, target: WorkingCopy) {
        target.db.execSQL("DELETE FROM steps")
        for (index in 0 until source.rowCount("steps")) source.copyStep(target, index, index)
        target.db.execSQL("DELETE FROM executor_metadata")
        for (index in 0 until source.rowCount("executor_metadata")) {
            target.db.execSQL("INSERT INTO executor_metadata(idx,data) VALUES(?,?)",
                arrayOf(index, source.blob("executor_metadata", "data", index)))
        }
        target.db.execSQL("DELETE FROM gen_metadata")
        for (index in 0 until source.rowCount("gen_metadata")) {
            val original = AgyProto(source.blob("gen_metadata", "data", index))
            val details = original.message(1)
            val bytes = if (details == null) original.rewrite() else original.setBytes(1, details.rewrite(2 to emptyList()))
            target.db.execSQL("INSERT INTO gen_metadata(idx,data,size) VALUES(?,?,?)", arrayOf(index, bytes, bytes.size))
        }
    }

    private fun WorkingCopy.copyStep(target: WorkingCopy, index: Int, next: Int) {
        db.rawQuery(
            """SELECT step_type,status,has_subtrajectory,step_format,length(metadata),length(error_details),
               length(permissions),length(task_details),length(render_info) FROM steps WHERE idx=?""",
            arrayOf(index.toString()),
        ).use { cursor ->
            require(cursor.moveToFirst())
            fun field(column: String, i: Int) =
                if (cursor.isNull(i)) null else blob("steps", column, index, cursor.getInt(i))
            target.db.execSQL(
                """INSERT INTO steps(idx,step_type,status,has_subtrajectory,step_format,metadata,error_details,
                   permissions,task_details,render_info,step_payload) VALUES(?,?,?,?,?,?,?,?,?,?,?)""",
                arrayOf(next, cursor.getInt(0), cursor.getInt(1), cursor.getInt(2), cursor.getInt(3),
                    field("metadata", 4), field("error_details", 5), field("permissions", 6),
                    field("task_details", 7), field("render_info", 8), blob("steps", "step_payload", index)),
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

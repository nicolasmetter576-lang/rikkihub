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

    fun verifyTurns(steps: List<Step>, history: List<Entry>) {
        val users = steps.filter { it.explicitUser }
        require(users.size * 2 == history.size)
        for ((turn, step) in users.withIndex()) {
            val question = history[turn * 2]
            if (question.before.isNotEmpty()) AgyHistoryText.replay(step.payload, false, question)
            val end = users.getOrNull(turn + 1)?.index ?: steps.size
            val answer = history[turn * 2 + 1]
            val last = steps.subList(step.index + 1, end).lastOrNull { it.kind == RESPONSE || it.kind == TOOL_RESULT }
            val text = last?.takeIf { it.kind == RESPONSE }?.payload?.message(20)?.text(1).orEmpty()
            if (text.isNotEmpty()) require(answer.before == text || answer.before == "\n\n$text")
            else require(answer.before.isEmpty() || steps.subList(step.index + 1, end).any { it.kind == 17 })
        }
    }

    /** The old question and everything it caused belong to the old selection. */
    fun truncate(copy: WorkingCopy, history: List<Entry>, keepTurns: Int): Int {
        val steps = copy.steps()
        val users = steps.filter { it.explicitUser }
        require(users.size * 2 == history.size)
        val boundary = users[keepTurns]
        verifyTurns(steps, history)
        val cut = if (keepTurns == 0) 0 else boundary.index
        val firstRemovedGeneration = if (cut == 0) 0 else
            requireNotNull(boundary.payload.message(5)?.message(20)?.number(3)).toInt()
        copy.db.execSQL("DELETE FROM gen_metadata WHERE idx>=?", arrayOf(firstRemovedGeneration))
        project(copy, copy, copy.root, steps, steps.take(cut), null)
        return steps.size - cut
    }

    fun rewrite(copy: WorkingCopy, history: List<Entry>, start: Int, revoke: Boolean, conversationId: Uuid?): Int {
        var steps = copy.steps()
        val users = steps.filter { it.explicitUser }
        if (history.any { it.changed || revoke && it.selectionChanged }) {
            val changes = locate(steps, users, history, revoke)
            val first = changes.keys.min()
            val invalid = steps.filter { it.kind == CHECKPOINT && it.index > first }
            if (invalid.isNotEmpty() && !revoke) throw AgyHistoryRewriter.CoveredBySummary()
            val edits = changes.filterValues { it.changed }
            if (edits.isNotEmpty()) amend(copy, steps, edits, history, conversationId)
            if (start == 0 && invalid.isEmpty()) return 0
            steps = copy.steps()
            if (start == 0) {
                val indices = invalid.mapTo(mutableSetOf()) { it.index }
                project(copy, copy, copy.root, steps, steps.filterNot { it.index in indices }, null)
                return indices.size
            }
        }
        if (start == 0) return 0
        val first = users.getOrNull(start / 2)?.index?.plus(start % 2) ?: Int.MAX_VALUE
        if (conversationId != null) {
            val records = mutableMapOf<Int, JsonObject>()
            for ((turn, user) in users.withIndex()) {
                if (user.index < first) continue
                val input = user.payload.message(19) ?: continue
                val next = AgyEarlierHistory.withoutReminder(input, history[turn * 2], conversationId) ?: continue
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
        val visible = steps.filter { it.index >= first && it.kind != CHECKPOINT }
        // An empty native trajectory would trigger another title generation on the next prompt.
        // Retain one blank text step, with no out-of-window tool call, media or reasoning.
        val sentinel = if (visible.isEmpty()) steps.lastOrNull {
            it.kind == RESPONSE && it.payload.message(20)?.text(1) != null
        } ?: steps.last() else null
        val kept = sentinel?.let(::listOf) ?: visible
        project(copy, copy, copy.root, steps, kept, sentinel)
        return steps.size - kept.size
    }

    /** The ordinal is within user-authored inputs. Identical earlier questions do not compete for a match. */
    internal fun locate(
        steps: List<Step>,
        users: List<Step>,
        history: List<Entry>,
        revoke: Boolean = false,
    ): Map<Int, Entry> = buildMap {
        history.forEachIndexed { index, entry ->
            if (!entry.changed && !(revoke && entry.selectionChanged)) return@forEachIndexed
            val turn = index / 2
            val user = users[turn]
            if (!entry.assistant) {
                put(user.index, entry)
            } else {
                val end = users.getOrNull(turn + 1)?.index ?: Int.MAX_VALUE
                val answer = steps.last { step ->
                    step.index in (user.index + 1) until end && step.kind == RESPONSE &&
                        !step.payload.message(20)?.text(1).isNullOrEmpty()
                }
                val text = answer.payload.message(20)?.text(1)
                val hasPrefix = steps.any { it.index in (user.index + 1) until answer.index && it.kind == RESPONSE &&
                    !it.payload.message(20)?.text(1).isNullOrEmpty() }
                val before = if (entry.before == "\n\n$text") entry.before.drop(2) else entry.before
                val after = if (hasPrefix || before != entry.before) entry.after.removePrefix("\n\n") else entry.after
                put(answer.index, entry.copy(before = before, after = after))
            }
        }
    }

    private fun amend(
        copy: WorkingCopy,
        steps: List<Step>,
        changes: Map<Int, Entry>,
        history: List<Entry>,
        conversationId: Uuid?,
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
            val edited = history.mapIndexedNotNull { i, entry ->
                val e = entry.earlierChange ?: entry
                if (e.before != e.after) (e.transcriptNumber ?: i + 1) to e else null
            }.toMap()
            val first = changes.keys.min()
            steps.filter { it.explicitUser }.forEachIndexed { turn, step ->
                if (step.index <= first || step.index in changes) return@forEachIndexed
                val question = history.getOrNull(turn * 2) ?: return@forEachIndexed
                val input = step.payload.message(19) ?: return@forEachIndexed
                val refreshed = AgyEarlierHistory.protectedCopy(input, question, conversationId, edited)
                    ?: return@forEachIndexed
                val bytes = step.payload.rewrite(19 to listOf(refreshed))
                copy.db.execSQL("UPDATE steps SET step_payload=? WHERE idx=?", arrayOf(bytes, step.index))
                val logged = AgyHistoryText.logBody(step.row.str("content").orEmpty(),
                    input.text(2).orEmpty(), AgyProto(refreshed).text(2).orEmpty())
                records[step.index] = JsonObject(step.row + ("content" to JsonPrimitive(logged)))
            }
        }
        copy.logs.amend(records)
        discardAffectedSnapshots(copy, changes)
    }

    // Native request copies in generation.1.2 contain old USER_REQUEST / answer text.
    // The companion counts, model choices and other metadata do not contain that text.
    private fun discardAffectedSnapshots(copy: WorkingCopy, changes: Map<Int, Entry>) {
        val texts = changes.values.map { it.before }.filter { it.isNotEmpty() }
        val carry = changes.values.any { it.earlier != null }
        val indices = copy.db.rawQuery("SELECT idx FROM gen_metadata ORDER BY idx", null).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getInt(0)) }
        }
        for (index in indices) {
            val generation = AgyProto(copy.blob("gen_metadata", "data", index))
            val details = generation.message(1) ?: continue
            val found = details.messages(2).any { part ->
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
            val users = appended.filter { it.explicitUser }
            require(users.size * 2 == added.size)
            for ((turn, user) in users.withIndex()) {
                val question = added[turn * 2]
                if (question.before.isNotEmpty()) AgyHistoryText.replay(user.payload, false, question)
                val answer = added[turn * 2 + 1]
                val end = users.getOrNull(turn + 1)?.index ?: Int.MAX_VALUE
                if (answer.before.isNotEmpty()) {
                    val saved = appended.lastOrNull { it.index in (user.index + 1) until end && it.kind == RESPONSE &&
                        !it.payload.message(20)?.text(1).isNullOrEmpty() }
                    val text = saved?.payload?.message(20)?.text(1)
                    require(text == answer.before || "\n\n$text" == answer.before || text == null &&
                        appended.any { it.index in (user.index + 1) until end && it.kind == 17 })
                }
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
        val generationOffset = (if (append) target.rowCount("gen_metadata") else 0) - firstGen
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
            if (index != step.index || generationOffset != 0) {
                val metadata = payload.message(5)
                val link = metadata?.message(20)
                if (link != null) {
                    val gen = (link.number(3) ?: 0L).toInt() + generationOffset
                    val next = AgyProto(link.move(2, index)).move(3, gen)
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
            if (index != step.index || generationOffset != 0 || payload !== step.payload) {
                val old = if (append) index else step.index
                val fields = mutableListOf("idx=?", "step_payload=?")
                val values = mutableListOf<Any?>(index, payload.rewrite())
                if (index != step.index || generationOffset != 0) payload.bytes(5)?.let {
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
        updateMetadata(source, target, positions, firstGen, generationOffset)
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
        positions: Map<Int, Int>,
        firstGen: Int,
        generationOffset: Int,
    ) {
        val append = source !== target
        val db = target.db
        var next = if (append) target.rowCount("executor_metadata") else 0
        for (i in 0 until source.rowCount("executor_metadata")) {
            val run = AgyProto(source.blob("executor_metadata", "data", i))
            val last = (run.number(3) ?: 0).toInt()
            val end = positions[last]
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
        val count = source.rowCount("gen_metadata")
        if (!append && firstGen > 0) db.execSQL("DELETE FROM gen_metadata WHERE idx<?", arrayOf(firstGen))
        for (i in firstGen until count) {
            val index = i + generationOffset
            val generation = AgyProto(source.blob("gen_metadata", "data", i))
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

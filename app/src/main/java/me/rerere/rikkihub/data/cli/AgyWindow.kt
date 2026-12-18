package me.rerere.rikkihub.data.cli

import android.database.sqlite.SQLiteDatabase
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.Entry
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.WorkingCopy
import okio.ByteString.Companion.toByteString
import java.io.File
import java.security.MessageDigest

/** A closed full history stays outside the guest. Only its selected suffix receives new turns. */
internal class AgyWindow private constructor(
    val count: Int,
    val start: Int,
    val fullHash: String,
    private val prefixHash: String,
) {
    private val physicalSize = (count - start).coerceAtLeast(1)

    fun encode(): String = "$count $start $fullHash $prefixHash"

    fun merge(full: File, active: File, sessionId: String, history: List<Entry>) {
        require(history.size >= count && history.size % 2 == 0)
        AgyHistoryRewriter.withCopy(active, sessionId, SQLiteDatabase.OPEN_READONLY) { source ->
            AgyHistoryRewriter.withCopy(full, sessionId, SQLiteDatabase.OPEN_READWRITE) { destination ->
                require(source.trajectory == destination.trajectory && destination.rowCount("steps") == count)
                val added = history.drop(count)
                val rows = mutableListOf<JsonObject>()
                destination.db.beginTransaction()
                try {
                    val hash = inspect(source, physicalSize, added.size) { index, row, body, turn, generationIndex ->
                        // An AGY retry consumes a native index but has no message in the public history.
                        val entry = added[rows.size]
                        val position = count + rows.size
                        rows.add(destination.insertStep(position, body, row, entry))
                        if (entry.assistant) {
                            val execution = requireNotNull(body.message(5)?.text(12))
                            val (executor, generation) = source.verifyTurn(turn, execution, index, generationIndex)
                            val target = listOf(AgyProto.varint(position))
                            val size = source.db.compileStatement("SELECT size FROM gen_metadata WHERE idx=?").use {
                                it.bindLong(1, generationIndex.toLong())
                                it.simpleQueryForLong()
                            }
                            val run = executor.rewrite(3 to target)
                            val input = generation.rewrite(2 to target)
                            destination.db.execSQL(
                                "INSERT INTO executor_metadata(idx,data) VALUES(?,?)",
                                arrayOf(position / 2, run),
                            )
                            destination.db.execSQL(
                                "INSERT INTO gen_metadata(idx,data,size) VALUES(?,?,?)",
                                arrayOf(position / 2, input, if (size == 0L) 0 else input.size),
                            )
                        }
                    }
                    require(hash == prefixHash && rows.size == added.size)
                    if (rows.isNotEmpty()) destination.logs.rewrite(rows) { _, row -> row }
                    destination.db.setTransactionSuccessful()
                } finally {
                    destination.db.endTransaction()
                }
            }
        }
    }

    private fun WorkingCopy.insertStep(
        position: Int,
        body: AgyProto,
        row: JsonObject,
        entry: Entry,
    ): JsonObject {
        require(entry.assistant == (position % 2 == 1))
        // Import exactly what was returned. A pending user edit is applied by the next
        // full-history rewrite, after the complete source has been checked.
        val text = AgyHistoryText.revise(
            body, row, entry.copy(after = entry.before), excluded = false, publicVersion = true,
        )
        val metadata = requireNotNull(body.message(5))
        val links = requireNotNull(metadata.message(20)).rewrite(
            2 to listOf(AgyProto.varint(position)),
            3 to listOf(AgyProto.varint(position / 2)),
        )
        val meta = metadata.rewrite(20 to listOf(links))
        val step = text.step(meta)
        db.execSQL(
            """INSERT INTO steps(idx,step_type,status,has_subtrajectory,metadata,step_payload,step_format)
                VALUES(?,?,3,0,?,?,0)""",
            arrayOf(position, if (entry.assistant) 15 else 14, meta, step),
        )
        return JsonObject(row - "thinking" + ("step_index" to JsonPrimitive(position)))
    }

    companion object {
        private val hashPattern = Regex("[a-f0-9]{64}")

        fun decode(value: String): AgyWindow {
            val parts = value.split(' ')
            require(parts.size == 4)
            val count = parts[0].toInt()
            val start = parts[1].toInt()
            require(count in 2..Int.MAX_VALUE - 2 && count % 2 == 0 && start in 1..count)
            require(hashPattern.matches(parts[2]) && hashPattern.matches(parts[3]))
            return AgyWindow(count, start, parts[2], parts[3])
        }

        fun capture(root: File, sessionId: String, count: Int, start: Int, fullHash: String): AgyWindow {
            require(count >= 2 && count % 2 == 0 && start in 1..count)
            val hash = AgyHistoryRewriter.withCopy(root, sessionId, SQLiteDatabase.OPEN_READONLY) {
                inspect(it, (count - start).coerceAtLeast(1), 0) { _, _, _, _, _ -> error("Unexpected appended step") }
            }
            return AgyWindow(count, start, fullHash, hash)
        }

        // AGY may shrink the last generation snapshot when the next prompt starts.
        // Persist a proof of the stable step payloads and the two validated log streams.
        private fun inspect(
            source: WorkingCopy,
            prefix: Int,
            added: Int,
            append: (Int, JsonObject, AgyProto, Int, Int) -> Unit,
        ): String {
            val size = prefix + added
            val nativeSize = source.rowCount("steps")
            require(nativeSize >= size)
            require(source.rowCount("executor_metadata") == (size + 1) / 2)
            val sequence = source.StepSequence()
            val hash = MessageDigest.getInstance("SHA-256")
            var ordinal = 0
            var skipped = 0
            var pending: String? = null
            var nextAttempt = 0
            source.logs.forEach { index, row ->
                require(ordinal < size)
                val turn = (ordinal + size % 2) / 2
                val assistant = (size - ordinal) % 2 == 1
                val step = sequence.next(index, row, turn, nextAttempt, pending)
                if (step == null || step.first == 17) {
                    require(ordinal >= prefix && assistant && pending != null)
                    if (step != null) {
                        require(step.second.message(5)?.text(12) == pending)
                        nextAttempt++
                    }
                    skipped++
                    return@forEach
                }
                val (kind, body) = step
                require(kind == if (assistant) 15 else 14)
                if (ordinal < prefix) {
                    require("thinking" !in row)
                    for (bytes in listOf(body.rewrite(), row.toString().encodeToByteArray())) {
                        hash.update(AgyProto.varint(bytes.size))
                        hash.update(bytes)
                    }
                } else {
                    val execution = requireNotNull(body.message(5)?.text(12))
                    if (assistant) {
                        require(execution == pending)
                        pending = null
                        nextAttempt = 0
                    } else {
                        require(execution.isNotBlank())
                        pending = execution
                        nextAttempt = 1
                    }
                    append(index, row, body, turn, turn + sequence.extra)
                }
                ordinal++
            }
            require(ordinal == size && ordinal + skipped == nativeSize && pending == null)
            sequence.finish((size + 1) / 2)
            return hash.digest().toByteString().hex()
        }
    }
}

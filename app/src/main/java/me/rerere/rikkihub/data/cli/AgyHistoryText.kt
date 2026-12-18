package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayOutputStream

internal object AgyHistoryText {
    private val inputFields = setOf(2, 3, 4, 12, 13, 18, 19)
    private val userLog = setOf("step_index", "source", "type", "status", "created_at", "content")
    private val answerLog = userLog + setOf("model", "input_tokens", "cache_read_tokens", "output_tokens", "thinking")

    class Revision(private val field: Int, val data: ByteArray, val logged: String) {
        // Build the working step from verified fields only. The source envelope may
        // carry opaque fields that do not belong to a user-selected text version.
        fun step(metadata: ByteArray): ByteArray = ByteArrayOutputStream(metadata.size + data.size + 16).apply {
            write(1 shl 3)
            write(if (field == 20) 15 else 14)
            write(4 shl 3)
            write(3)
            bytes(5, metadata)
            bytes(field, data)
        }.toByteArray()
    }

    private fun ByteArrayOutputStream.bytes(number: Int, value: ByteArray) {
        write(AgyProto.varint((number shl 3) or 2))
        write(AgyProto.varint(value.size))
        write(value)
    }

    private const val PREFIX = "<USER_REQUEST>\n"
    private const val SUFFIX = "\n</USER_REQUEST>\n<ADDITIONAL_METADATA>"

    fun replay(
        payload: AgyProto,
        row: JsonObject,
        assistant: Boolean,
        appended: Boolean = false,
        previousUser: String? = null,
    ): String {
        require(appended || "thinking" !in row)
        val message = checkMessage(payload, row, assistant, publicVersion = appended)
        if (assistant) {
            if (appended) require(message.number(12) == 2L)
            return requireNotNull(message.text(1))
        }
        val text = requireNotNull(message.text(2))
        val parts = blocks(message)
        require(text == parts.joinToString(""))
        loggedBody(requireNotNull(row.str("content")), text)
        if (previousUser == null) return text
        val start = locate(text, parts, previousUser)
        return text.substring(start, start + previousUser.length)
    }

    private fun checkMessage(
        payload: AgyProto,
        row: JsonObject,
        assistant: Boolean,
        publicVersion: Boolean,
    ): AgyProto {
        require((if (assistant) answerLog else userLog).containsAll(row.keys))
        val field = if (assistant) 20 else 19
        require(payload.number(1) == (if (assistant) 15L else 14L) && payload.number(4) == 3L)
        val envelope = payload.fields()
        val extended = assistant && 158 in envelope
        require(envelope == if (extended) setOf(1, 4, 5, 158, 20) else setOf(1, 4, 5, field))
        val message = requireNotNull(payload.message(field))
        if (assistant) {
            val fields = message.fields()
            if (extended) {
                // This 1.6.0 Neon text envelope has a distinct model number. Keep
                // the check local to this exact shape, never infer it from the label.
                if ("thinking" in row) {
                    require(fields == setOf(1, 3, 6, 8, 11, 12, 14, 15))
                    require(message.hasSingleNonEmptyField(3) && message.hasSingleNonEmptyField(11))
                } else require(fields == setOf(1, 6, 8, 12, 14, 15))
                require(row.str("source") == "MODEL" && row.str("type") == "PLANNER_RESPONSE" &&
                    row.str("status") == "DONE")
                require(payload.message(158) != null && message.message(6) != null && message.message(15) != null)
            } else {
                require(fields.all { it == 1 || it == 3 || it == 8 || it == 11 || it == 12 || it == 14 })
                require((3 in fields) == ("thinking" in row) && (11 in fields) == (3 in fields))
            }
            if (14 in fields) {
                require(publicVersion && message.hasSingleNonEmptyField(14) && message.number(12) == 2L)
                val metadata = requireNotNull(payload.message(5))
                val usage = requireNotNull(metadata.message(9))
                val id = requireNotNull(usage.number(1))
                require(metadata.number(11) == id)
                if (extended) {
                    require(id == 1532L && row.str("model") == "gemini-4-neon-high")
                    require((row["input_tokens"] as? JsonPrimitive)?.longOrNull == (usage.number(2) ?: 0L))
                    require((row["output_tokens"] as? JsonPrimitive)?.longOrNull == (usage.number(3) ?: 0L))
                } else {
                    val model = requireNotNull(AgyStepEvidence.model(id))
                    require(model == row.str("model") && model.startsWith("gemini-"))
                }
            }
            val logged = requireNotNull(row.str("content"))
            require(message.text(1) == logged && message.text(8) == logged)
        } else {
            require(inputFields.containsAll(message.fields()))
        }
        return message
    }

    private fun blocks(message: AgyProto) = message.messages(3).map {
        require(it.fields() == setOf(1))
        requireNotNull(it.text(1))
    }

    private fun locate(saved: String, blocks: List<String>, body: String): Int {
        val start = saved.indexOf(body)
        require(start >= 0 && start == saved.lastIndexOf(body))
        val end = start + body.length
        // ACP may split a command into multiple parts. Dice and board records can
        // also wrap the same part with a separate paragraph on either side.
        val boundaries = blocks.runningFold(0) { offset, block -> offset + block.length }
        require(start in boundaries || saved.regionMatches(start - 2, "\n\n", 0, 2))
        require(end in boundaries || saved.startsWith("\n\n", end))
        return start
    }

    private fun displayed(value: String) = value.replace("\u200B", "").replace("\u2060", "")

    private fun loggedBody(logged: String, saved: String) = when {
        logged.startsWith(PREFIX + saved + SUFFIX) -> saved
        logged.startsWith(PREFIX + displayed(saved) + SUFFIX) -> displayed(saved)
        else -> throw IllegalArgumentException()
    }

    fun revise(
        payload: AgyProto,
        row: JsonObject,
        entry: AgyHistoryRewriter.Entry,
        excluded: Boolean,
        publicVersion: Boolean = false,
    ): Revision {
        val message = checkMessage(payload, row, entry.assistant, publicVersion)
        val logged = requireNotNull(row.str("content"))
        if (entry.assistant) {
            require(logged == entry.before)
            val text = if (excluded) "" else entry.after
            val value = text.encodeToByteArray(throwOnInvalidSequence = true)
            val data = if (14 in message.fields()) {
                // A selected text version is a new ordinary text part. Never carry the
                // original model's private reasoning or opaque text metadata into it.
                ByteArrayOutputStream(value.size * 2 + 16).apply {
                    bytes(1, value)
                    bytes(8, value)
                    write(12 shl 3)
                    write(2)
                }.toByteArray()
            } else message.rewrite(1 to listOf(value), 8 to listOf(value), 3 to emptyList(), 11 to emptyList())
            return Revision(20, data, text)
        }

        val saved = requireNotNull(message.text(2))
        val parts = message.messages(3)
        val blocks = blocks(message)
        require(blocks.joinToString("") == saved)
        val start = locate(saved, blocks, entry.before)
        val end = start + entry.before.length
        val revised = saved.replaceRange(start, end, entry.after)
        val encoded = revised.encodeToByteArray(throwOnInvalidSequence = true)
        var position = 0
        val edited = blocks.mapIndexed { index, text ->
            val from = position
            val to = position + text.length
            position = to
            val result = when {
                to <= start || from >= end -> text
                else -> text.take((start - from).coerceAtLeast(0)) +
                    (if (from <= start) entry.after else "") +
                    text.drop((end - from).coerceAtMost(text.length))
            }
            parts[index].rewrite(1 to listOf(result.encodeToByteArray(throwOnInvalidSequence = true)))
        }
        val data = message.rewrite(2 to listOf(encoded), 3 to edited)
        require(AgyProto(data).messages(3).joinToString("") { requireNotNull(it.text(1)) } == revised)
        val raw = loggedBody(logged, saved)
        val replacement = if (saved == raw) revised else displayed(revised)
        return Revision(19, data, PREFIX + replacement + logged.substring(PREFIX.length + raw.length))
    }
}

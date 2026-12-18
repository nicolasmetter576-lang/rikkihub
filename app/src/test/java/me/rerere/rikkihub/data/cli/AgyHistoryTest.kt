package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgyHistoryTest {
    @get:Rule val temp = TemporaryFolder()

    private fun field(n: Int, bytes: ByteArray) =
        AgyProto.varint(n * 8 + 2) + AgyProto.varint(bytes.size) + bytes

    private fun text(n: Int, value: String) = field(n, value.encodeToByteArray())

    private fun payload(field: Int, body: ByteArray) =
        AgyProto(byteArrayOf(8, if (field == 19) 14 else 15, 32, 3, 42, 0) + field(field, body))

    private fun user(content: String, parts: List<String> = listOf(content)): AgyProto {
        val data = parts.fold(text(2, content)) { row, part -> row + field(3, text(1, part)) }
        return payload(19, data)
    }

    private fun logged(text: String) = buildJsonObject {
        put("content", "<USER_REQUEST>\n$text\n</USER_REQUEST>\n<ADDITIONAL_METADATA>\nClock\n</ADDITIONAL_METADATA>")
    }

    @Test
    fun `resizes nested UTF8 strings while retaining dynamic blocks and surrounding text`() {
        val parts = listOf("时钟与提示\n\n", "原句", "\n\n附注")
        val entry = AgyHistoryRewriter.Entry(false, "原句", "新文字🍋\n".repeat(25))
        val row = logged(parts.joinToString(""))
        val result = AgyHistoryText.revise(user(parts.joinToString(""), parts), row, entry, false)
        val revised = AgyProto(result.data)
        val wanted = listOf(parts.first(), entry.after, parts.last())
        assertEquals(wanted.joinToString(""), revised.text(2))
        assertEquals(wanted, revised.messages(3).map { it.text(1) })
        assertEquals(logged(wanted.joinToString("")).str("content"), result.logged)
    }

    @Test
    fun `a slash split across plain input parts is still one user text`() {
        val entry = AgyHistoryRewriter.Entry(false, "/story text", "short")
        val input = user(entry.before, listOf("/", "story text"))
        val changed = AgyHistoryText.revise(input, logged(entry.before), entry, false)
        assertEquals(entry.after, AgyProto(changed.data).text(2))
        assertEquals(entry.after, AgyProto(changed.data).messages(3).joinToString("") { it.text(1)!! })
    }

    @Test
    fun `input location cannot be guessed from a partial or repeated occurrence`() {
        val entry = AgyHistoryRewriter.Entry(false, "重复", "新句")
        assertFailsWith<IllegalArgumentException> {
            AgyHistoryText.revise(user("重复\n\n重复"), logged("重复\n\n重复"), entry, false)
        }
        assertFailsWith<IllegalArgumentException> {
            AgyHistoryText.revise(user(entry.before, listOf("另一句")), logged(entry.before), entry, false)
        }
        assertFailsWith<IllegalArgumentException> {
            AgyHistoryText.revise(user(entry.before), logged("已被其他人修改"), entry, false)
        }
    }

    @Test
    fun `a unique substring is insufficient without a validated input boundary`() {
        val entry = AgyHistoryRewriter.Entry(false, "cat", "fox")
        for (stray in listOf("catalog", "bobcat", "uncategorized")) {
            assertFailsWith<IllegalArgumentException> {
                AgyHistoryText.revise(user(stray), logged(stray), entry, false)
            }
        }
        val wrapped = "header\n\ncat\n\nfooter"
        val selected = AgyHistoryText.revise(user(wrapped), logged(wrapped), entry, false)
        assertEquals("header\n\nfox\n\nfooter", AgyProto(selected.data).text(2))
        val extra = JsonObject(logged(entry.before) + ("extra_copy" to JsonPrimitive(entry.before)))
        assertFailsWith<IllegalArgumentException> { AgyHistoryText.revise(user(entry.before), extra, entry, false) }
    }

    @Test
    fun `duplicate strings in distinct rows follow the selected versions`() {
        val user = user("note")
        val updated = listOf("one", "note", "another").map { after ->
            val entry = AgyHistoryRewriter.Entry(false, "note", after)
            AgyHistoryText.revise(user, logged("note"), entry, false).logged
        }
        assertEquals(listOf("one", "note", "another").map { logged(it).str("content") }, updated)
    }

    @Test
    fun `rejects signed answers and tool calls even when public text matches`() {
        val row = buildJsonObject { put("content", "answer") }
        val entry = AgyHistoryRewriter.Entry(true, "answer", "selected")
        val plain = text(1, "answer") + text(8, "answer")
        for (extra in listOf(7, 14, 99)) {
            assertFailsWith<IllegalArgumentException> {
                AgyHistoryText.revise(payload(20, plain + field(extra, byteArrayOf(1))), row, entry, false)
            }
        }
        val thinking = JsonObject(row + ("thinking" to JsonPrimitive("")))
        assertFailsWith<IllegalArgumentException> { AgyHistoryText.revise(payload(20, plain), thinking, entry, false) }
        assertFailsWith<IllegalArgumentException> {
            AgyHistoryText.revise(payload(20, text(1, "answer") + text(8, "other")), row, entry, false)
        }
    }

    @Test
    fun `unsigned text projection omits private reasoning without changing the source answer`() {
        val unsigned = text(1, "answer") + text(8, "answer") + text(3, "omitted") + field(11, byteArrayOf(8, 1))
        val source = payload(20, unsigned)
        val public = buildJsonObject {
            put("content", "answer")
            put("thinking", kotlinx.serialization.json.JsonNull)
        }
        for (new in listOf("answer", "revised")) {
            val entry = AgyHistoryRewriter.Entry(true, "answer", new)
            val projected = AgyHistoryText.revise(source, public, entry, false)
            assertEquals(setOf(1, 8), AgyProto(projected.data).fields())
            assertEquals(new, AgyProto(projected.data).text(8))
            assertContentEquals(unsigned, source.bytes(20))
            assertFailsWith<IllegalArgumentException> {
                AgyHistoryText.revise(payload(20, unsigned + field(14, byteArrayOf(1))), public, entry, false)
            }
        }
    }

    @Test
    fun `dropping one repeated metadata entry keeps other occurrences intact`() {
        val original = AgyProto(text(20, "first") + text(20, "second") + text(20, "third"))
        val changed = original.rewrite(20 to listOf("first".encodeToByteArray(), null, "third".encodeToByteArray()))
        assertContentEquals(text(20, "first") + text(20, "third"), changed)
    }

    @Test
    fun `empty window removes only text from an existing answer`() {
        val entry = AgyHistoryRewriter.Entry(true, "answer", "new answer")
        val step = payload(20, text(1, "answer") + text(8, "answer") + byteArrayOf(96, 2))
        val result = AgyHistoryText.revise(step, buildJsonObject { put("content", "answer") }, entry, true)
        val output = AgyProto(result.data)
        assertEquals("", result.logged)
        assertEquals("", output.text(1))
        assertEquals("", output.text(8))
        assertEquals(2L, output.number(12))
    }

    @Test
    fun `replay returns the native user content without transcript metadata`() {
        val parts = listOf("intro\n", "/", "example")
        val combined = parts.joinToString("")
        assertEquals(combined, AgyHistoryText.replay(user(combined, parts), logged(combined), false))
        assertFailsWith<IllegalArgumentException> {
            AgyHistoryText.replay(user(combined, parts), logged("/example"), false)
        }
        assertFailsWith<IllegalArgumentException> {
            AgyHistoryText.replay(user(combined, parts.drop(1)), logged(combined), false)
        }
    }

    @Test
    fun `replay must never publish an unsigned thought or signed payload as public text`() {
        val clean = text(1, "answer") + text(8, "answer")
        val record = buildJsonObject { put("content", "answer") }
        assertEquals("answer", AgyHistoryText.replay(payload(20, clean), record, true))
        assertFailsWith<IllegalArgumentException> {
            AgyHistoryText.replay(payload(20, clean + text(3, "private")), record, true)
        }
        assertFailsWith<IllegalArgumentException> {
            AgyHistoryText.replay(payload(20, clean + field(14, byteArrayOf(1))), record, true)
        }
    }

    @Test
    fun `packed and scalar indices move across the two byte boundary`() {
        assertContentEquals(byteArrayOf(-128, 1), AgyProto.varint(128))
        val packed = AgyProto(byteArrayOf(18, 2, -128, 1, 24, -127, 1))
        val data = packed.rewrite(2 to listOf(AgyProto.varint(126)), 3 to listOf(AgyProto.varint(127)))
        assertContentEquals(byteArrayOf(18, 1, 126, 24, 127), data)
        assertEquals(listOf(126L), AgyProto(data).numbers(2))
        assertEquals(127L, AgyProto(data).number(3))
        assertContentEquals(byteArrayOf(24, 127), AgyProto(data).rewrite(2 to emptyList()))
    }

    @Test
    fun `missing duplicate or malformed fields cannot be partially rewritten`() {
        assertFailsWith<IllegalArgumentException> { AgyProto(byteArrayOf(10, 3, 1)).rewrite() }
        assertFailsWith<IllegalArgumentException> {
            AgyProto(text(1, "one") + text(1, "two")).rewrite(1 to listOf(byteArrayOf(1)))
        }
        assertFailsWith<IllegalArgumentException> { AgyProto(text(1, "one")).rewrite(2 to listOf(byteArrayOf(1))) }
    }

    private fun log(content: String) = buildJsonObject {
        put("status", "DONE")
        put("step_index", 0)
        put("content", content)
    }

    private fun fixture(value: String): File {
        val dir = temp.newFolder()
        for (tag in listOf("transcript", "transcript_full")) {
            val row = if (tag == "transcript") AgyHistoryLogs.abbreviate(log(value)) else log(value)
            val payload = "$row\n".encodeToByteArray()
            File(dir, "$tag.jsonl").writeBytes(payload)
            val chunks = File(dir, "chunks/$tag")
            check(chunks.mkdirs())
            File(chunks, "00000000.jsonl").writeBytes(payload)
        }
        return dir
    }

    @Test
    fun `rewrites both logs and splits UTF8 at exact native byte offsets`() {
        val folder = fixture("before")
        val after = "汉".repeat(90_000)
        AgyHistoryLogs(folder).rewrite { _, _ -> log(after) }
        val full = File(folder, "transcript_full.jsonl").readBytes()
        assertContentEquals((log(after).toString() + "\n").encodeToByteArray(), full)
        val pieces = File(folder, "chunks/transcript_full").listFiles()!!.sortedBy { it.name }
        assertEquals(3, pieces.size)
        assertEquals(102400L, pieces.first().length())
        assertContentEquals(full, pieces.fold(byteArrayOf()) { bytes, file -> bytes + file.readBytes() })
        val short = Json.parseToJsonElement(File(folder, "transcript.jsonl").readText()).jsonObject
        assertEquals("汉".repeat(682) + "\n<truncated 265908 bytes>\n" + "汉".repeat(682), short.str("content"))
        assertFalse(short.str("content")!!.contains('\uFFFD'))
        AgyHistoryLogs(folder).rewrite { _, _ -> log("reduced") }
        assertEquals(listOf("00000000.jsonl"), File(folder, "chunks/transcript_full").list()!!.toList())
        assertFalse("truncated_fields" in Json.parseToJsonElement(File(folder, "transcript.jsonl").readText()).jsonObject)
    }

    private fun withLaterTool(): File {
        val folder = fixture("first")
        for (tag in listOf("transcript", "transcript_full")) {
            val argument = if (tag == "transcript") JsonPrimitive("5") else JsonPrimitive(5)
            val next = buildJsonObject {
                put("step_index", 1)
                put("status", "DONE")
                put("tool_calls", JsonArray(listOf(buildJsonObject {
                    put("name", "example")
                    put("args", buildJsonObject { put("count", argument) })
                })))
            }
            val log = folder.resolve("$tag.jsonl")
            log.appendText("$next\n")
            folder.resolve("chunks/$tag/00000000.jsonl").writeBytes(log.readBytes())
        }
        return folder
    }

    @Test
    fun `later compact tool arguments cannot invalidate an earlier sealed text prefix`() {
        val folder = withLaterTool()
        val logs = AgyHistoryLogs(folder)
        val earlier = mutableListOf<JsonObject>()
        logs.forEach(prefix = 1) { _, row -> earlier.add(row) }
        assertEquals(listOf(log("first")), earlier)
        assertFailsWith<IllegalArgumentException> { logs.forEach { _, _ -> } }
        assertFailsWith<IllegalArgumentException> { logs.rewrite { _, row -> row } }
    }

    @Test
    fun `prefix verification rejects disagreement inside the sealed range`() {
        val folder = withLaterTool()
        val log = folder.resolve("transcript_full.jsonl")
        log.writeText(log.readText().replace("first", "other"))
        folder.resolve("chunks/transcript_full/00000000.jsonl").writeBytes(log.readBytes())
        var reached = false
        assertFailsWith<IllegalArgumentException> {
            AgyHistoryLogs(folder).forEach(prefix = 1) { _, _ -> reached = true }
        }
        assertFalse(reached)
    }

    @Test
    fun `a claimed prefix cannot be longer than its recorded transcript`() {
        val folder = fixture("first")
        assertFailsWith<IllegalArgumentException> {
            AgyHistoryLogs(folder).forEach(prefix = 2) { _, _ -> }
        }
    }

    @Test
    fun `stale chunks and conflicting public logs never reach the edit callback`() {
        val folder = fixture("one")
        val piece = File(folder, "chunks/transcript/00000000.jsonl")
        val other = log("two").toString() + "\n"
        var visited = false
        piece.writeText(other)
        assertFailsWith<IllegalArgumentException> {
            AgyHistoryLogs(folder).rewrite { _, row -> visited = true; row }
        }
        File(folder, "transcript.jsonl").writeText(other)
        assertFailsWith<IllegalArgumentException> {
            AgyHistoryLogs(folder).rewrite { _, row -> visited = true; row }
        }
        assertFalse(visited)
        assertTrue(File(folder, "transcript_full.jsonl").readText().contains("one"))
    }
}

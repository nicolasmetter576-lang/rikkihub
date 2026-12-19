package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.uuid.Uuid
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
    fun `a matching user block is still addressable when prior history quotes the same phrase`() {
        val parts = listOf("人物说过继续。\n\n", "继续")
        val original = parts.joinToString("")
        val edited = AgyHistoryText.revise(
            user(original, parts), logged(original), AgyHistoryRewriter.Entry(false, "继续", "!接着写"),
        )
        assertEquals("人物说过继续。\n\n!接着写", AgyProto(edited.data).text(2))
    }

    @Test
    fun `editing adjacent prose leaves the exact file link and uploaded media intact`() {
        val uri = "file:///workspace/plot.md"
        val link = field(2, field(1, text(5, uri)))
        val attached = text(1, "image/png") + text(5, "/fixture.png")
        val raw = "first@[/workspace/plot.md]second"
        val body = text(2, raw) + field(3, text(1, "first")) + field(3, link) +
            field(3, text(1, "second")) + field(9, attached)
        val entry = AgyHistoryRewriter.Entry(false, "firstsecond", "/修改 🍋", mixed = true)
        val result = AgyHistoryText.revise(payload(19, body), logged(raw), entry)
        val message = AgyProto(result.data)
        assertEquals("/修改 🍋@[/workspace/plot.md]", message.text(2))
        assertContentEquals(link, message.messages(3)[1].rewrite())
        assertContentEquals(attached, message.bytes(9))
        assertEquals(logged(message.text(2)!!).str("content"), result.logged)
        val undo = AgyHistoryText.revise(payload(19, result.data), logged(message.text(2)!!),
            AgyHistoryRewriter.Entry(false, entry.after, entry.before, textParts = listOf("first", "second")))
        assertContentEquals(body, undo.data)
    }

    @Test
    fun `plain text file references between editable parts stay in their own slots on edit and restore`() {
        val attachment = "[File: route.txt at /upload/route.txt]"
        val texts = listOf("前半", attachment, "后半")
        val source = user(texts.joinToString(""), texts)
        val entry = AgyHistoryRewriter.Entry(false, "前半后半", "合并", mixed = true,
            originalTextParts = listOf("前半", "后半"), textParts = listOf("合并"))
        assertEquals(entry.before, AgyHistoryText.replay(source, false, entry))
        val result = AgyHistoryText.revise(source, logged(texts.joinToString("")), entry)
        assertEquals(listOf("合并", attachment, ""), AgyProto(result.data).messages(3).map { it.text(1) })
        val restored = AgyHistoryText.revise(payload(19, result.data), logged("合并$attachment"),
            entry.copy(before = entry.after, after = entry.before, originalTextParts = entry.textParts,
                textParts = entry.originalTextParts))
        assertContentEquals(source.bytes(19), restored.data)
    }

    @Test
    fun `resizes nested UTF8 strings while retaining dynamic blocks and surrounding text`() {
        val parts = listOf("时钟与提示\n\n", "原句", "\n\n附注")
        val entry = AgyHistoryRewriter.Entry(false, "原句", "新文字🍋\n".repeat(25))
        val row = logged(parts.joinToString(""))
        val result = AgyHistoryText.revise(user(parts.joinToString(""), parts), row, entry)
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
        val changed = AgyHistoryText.revise(input, logged(entry.before), entry)
        assertEquals(entry.after, AgyProto(changed.data).text(2))
        assertEquals(entry.after, AgyProto(changed.data).messages(3).joinToString("") { it.text(1)!! })
    }

    @Test
    fun `a unique substring is insufficient without a validated input boundary`() {
        val entry = AgyHistoryRewriter.Entry(false, "cat", "fox")
        for (stray in listOf("catalog", "bobcat", "uncategorized")) {
            assertFailsWith<IllegalArgumentException> {
                AgyHistoryText.revise(user(stray), logged(stray), entry)
            }
        }
        val wrapped = "header\n\ncat\n\nfooter"
        val selected = AgyHistoryText.revise(user(wrapped), logged(wrapped), entry)
        assertEquals("header\n\nfox\n\nfooter", AgyProto(selected.data).text(2))
        val extra = JsonObject(logged(entry.before) + ("extra_copy" to JsonPrimitive(entry.before)))
        assertEquals("fox", AgyProto(AgyHistoryText.revise(user("cat"), extra, entry).data).text(2))
    }

    @Test
    fun `changed answer drops only its own obsolete reasoning and signature`() {
        val metadata = text(1234, "future model") + field(7, text(4, "a tool"))
        val plain = text(1, "old") + text(8, "old")
        val signed = text(3, "private") + field(11, byteArrayOf(4)) + field(14, byteArrayOf(9))
        val original = payload(20, plain + signed + metadata)
        val row = buildJsonObject { put("model", "not-a-known-model"); put("content", "old") }
        val edit = AgyHistoryRewriter.Entry(true, "old", "new")
        val result = AgyHistoryText.revise(original, row, edit)
        assertContentEquals(text(1, "new") + text(8, "new") + metadata, result.data)
        assertContentEquals(plain + signed + metadata, original.bytes(20))
        assertFailsWith<IllegalArgumentException> { AgyHistoryText.revise(original, row, edit.copy(before = "wrong")) }
    }

    @Test
    fun `editing a one-letter prompt cannot rewrite the wrapper or leave a stale body`() {
        for (before in listOf("U", "<", "USER", "REQUEST", "_")) {
            val original = requireNotNull(logged(before).str("content"))
            assertEquals(logged("改后").str("content"), AgyHistoryText.logBody(original, before, "改后"))
        }
    }

    @Test
    fun `only complete host blocks outside the question are synchronized`() {
        val id = Uuid.random()
        val block = "<earlier_conversation>\nEarlier messages are background only. The current request takes precedence.\n\n" +
            "### Conversation Notes (notes.md)\n继续\n\n## #1 · User · 2026-12-19 02:41\n继续\n\n</earlier_conversation>"
        val quote = "我引用的是 $block"
        val edits = mapOf(1 to AgyHistoryRewriter.Entry(false, "继续", "更新后"))
        fun sync(parts: List<String>, body: String): String? {
            val original = requireNotNull(user(parts.joinToString(""), parts).message(19))
            val changed = AgyEarlierHistory.protectedCopy(original, AgyHistoryRewriter.Entry(false, body), id, edits)
            return changed?.let { AgyProto(it).text(2) }
        }
        val expected = block.replace("02:41\n继续", "02:41\n更新后")
        assertEquals("$expected\n\n$quote", sync(listOf("$block\n\n", quote), quote))
        assertEquals(null, sync(listOf(quote), quote))
        assertEquals(null, sync(listOf(block.dropLast(12), "问题"), "问题"))
        val resource = "\nContent of rikkihub://history/$id:\n"
        assertEquals("问题$resource$expected", sync(listOf("问题", resource + block), "问题"))
        assertEquals(null, sync(listOf("问题", resource.replace(id.toString(), "another") + block), "问题"))
    }

    @Test
    fun `unknown nontext parts survive without interpreting their URI or type`() {
        val unknown = field(2, text(313, "not a URI")) + text(334, "future")
        val body = text(2, "继续@@opaque") + field(3, text(1, "继续")) + field(3, unknown) + text(32, "vNext")
        val input = payload(19, body)
        for (log in listOf("truncated…", "<new>继续@@opaque</new>", "")) {
            val changed = AgyHistoryText.revise(input, buildJsonObject { put("content", log) },
                AgyHistoryRewriter.Entry(false, "继续", "/继续写"))
            assertEquals("/继续写@@opaque", AgyProto(changed.data).text(2))
            assertEquals("vNext", AgyProto(changed.data).text(32))
            assertContentEquals(unknown, AgyProto(changed.data).messages(3).last().rewrite())
            assertTrue("/继续写@@opaque" in changed.logged)
        }
    }

    @Test
    fun `a quoted earlier copy does not make the user block ambiguous`() {
        val input = user("继续\n\n继续", listOf("继续", "\n\n", "继续"))
        val result = AgyHistoryText.revise(input, logged("继续\n\n继续"), AgyHistoryRewriter.Entry(false, "继续", "再写"))
        assertEquals("继续\n\n再写", AgyProto(result.data).text(2))
    }

    @Test
    fun `dropping one repeated metadata entry keeps other occurrences intact`() {
        val original = AgyProto(text(20, "first") + text(20, "second") + text(20, "third"))
        val changed = original.rewrite(20 to listOf("first".encodeToByteArray(), null, "third".encodeToByteArray()))
        assertContentEquals(text(20, "first") + text(20, "third"), changed)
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
            val row = if (tag == "transcript") AgyHistoryLogs.preview(log(value), null) else log(value)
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
        AgyHistoryLogs(folder).amend(mapOf(0 to log(after)))
        val full = File(folder, "transcript_full.jsonl").readBytes()
        assertContentEquals((log(after).toString() + "\n").encodeToByteArray(), full)
        val pieces = File(folder, "chunks/transcript_full").listFiles()!!.sortedBy { it.name }
        assertEquals(3, pieces.size)
        assertEquals(102400L, pieces.first().length())
        assertContentEquals(full, pieces.fold(byteArrayOf()) { bytes, file -> bytes + file.readBytes() })
        val short = Json.parseToJsonElement(File(folder, "transcript.jsonl").readText()).jsonObject
        assertEquals("汉".repeat(682) + "\n<truncated 265908 bytes>\n" + "汉".repeat(682), short.str("content"))
        assertFalse(short.str("content")!!.contains('\uFFFD'))
        AgyHistoryLogs(folder).amend(mapOf(0 to log("reduced")))
        assertEquals(listOf("00000000.jsonl"), File(folder, "chunks/transcript_full").list()!!.toList())
        assertFalse("truncated_fields" in Json.parseToJsonElement(File(folder, "transcript.jsonl").readText()).jsonObject)
    }

    @Test
    fun `transcripts stored only in chunks lose their obsolete copy after editing`() {
        val folder = fixture("stale")
        for (name in listOf("transcript", "transcript_full")) folder.resolve("$name.jsonl").delete()
        AgyHistoryLogs(folder).amend(mapOf(0 to log("current")))
        for (name in listOf("transcript", "transcript_full")) {
            val restored = folder.resolve("$name.jsonl").readText()
            assertTrue("current" in restored && "stale" !in restored)
            assertEquals(restored, folder.resolve("chunks/$name/00000000.jsonl").readText())
        }
    }

    @Test
    fun `extension rows optional chunks and distinct log metadata survive an edit`() {
        val folder = fixture("old")
        val untouched = """{ "step_index": 1, "type": "NEXT", "extra": [1, 2] }"""
        val cache = folder.resolve("chunks/transcript/extra-cache").apply { mkdirs() }
        for (name in listOf("transcript_full", "transcript")) {
            folder.resolve("$name.jsonl").writeText("""{"step_index":0,"future":{"key":"$name"},"content":"old"}""" +
                "\n" + untouched + "\n")
        }
        AgyHistoryLogs(folder).amend(mapOf(0 to log("new")))
        for (name in listOf("transcript_full", "transcript")) {
            val lines = folder.resolve("$name.jsonl").readLines()
            assertEquals(untouched, lines[1])
            val row = Json.parseToJsonElement(lines[0]).jsonObject
            assertEquals(name, row.getValue("future").jsonObject.str("key"))
            assertEquals("new", row.str("content"))
        }
        assertTrue(cache.isDirectory)
    }
}

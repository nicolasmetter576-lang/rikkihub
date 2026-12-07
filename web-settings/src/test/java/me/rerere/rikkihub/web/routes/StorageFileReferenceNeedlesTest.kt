package me.rerere.rikkihub.web.routes

import android.database.sqlite.SQLiteBlobTooBigException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.db.dao.ActiveMessageNodeRow
import me.rerere.rikkihub.data.repository.decodeUploadPercentUtf8
import me.rerere.rikkihub.data.repository.extractReferencedUploadPathsFromMessages
import me.rerere.rikkihub.data.repository.hasReferencedUploadPathInActiveRows
import me.rerere.rikkihub.data.repository.scanActiveUploadMessageRows
import me.rerere.rikkihub.data.repository.storageFileReferenceNeedles
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 存储清理引用查询的形态覆盖测试。
 *
 * 真实环境：message_node.messages 存的是 `JsonInstant.encodeToString(node.messages)`。
 * Room 不可用（无 SQLite JDBC/Robolectric），故用「真实序列化产物 + instr 语义
 * （String.contains）」做等价验证，并锚定回归：旧版带引号 needle 对转义嵌套漏匹配。
 */
class StorageFileReferenceNeedlesTest {

    private val fileUrl = "file:///data/user/0/me.rerere.rikkihub/files/upload/abc-123.png"
    private val relPath = "upload/abc-123.png"

    /** 等价于 message_node.messages 列内容。 */
    private fun persist(vararg parts: UIMessagePart): String =
        JsonInstant.encodeToString(listOf(UIMessage(role = MessageRole.USER, parts = parts.toList())))

    /** instr(messages, needle) > 0 的等价物。 */
    private fun instrHits(messagesJson: String, needle: String) = messagesJson.contains(needle)

    private fun anyNeedleHits(messagesJson: String) =
        storageFileReferenceNeedles(fileUrl, relPath).any { instrHits(messagesJson, it) }

    /** 旧版行为：只用带引号编码 URL 作为 needle。 */
    private fun legacyHits(messagesJson: String) =
        instrHits(messagesJson, JsonInstant.encodeToString(fileUrl))

    @Test
    fun `plain part url hits with and without quotes`() {
        val json = persist(UIMessagePart.Image(url = fileUrl))
        assertTrue(legacyHits(json)) // "\"url\":\"file:///...\"" 精确命中
        assertTrue(anyNeedleHits(json))
    }

    @Test
    fun `tool output nested url hits`() {
        val json = persist(
            UIMessagePart.Tool(
                toolCallId = "t1",
                toolName = "read_file",
                input = "{}",
                output = listOf(UIMessagePart.Image(url = fileUrl)),
            )
        )
        assertTrue(legacyHits(json))
        assertTrue(anyNeedleHits(json))
    }

    @Test
    fun `tool input json string escaped url hits bare needle`() {
        // input 是 JSON 字符串，序列化后 file:// 变成 \"file://...\"
        val inputJson = buildJsonObject { put("path", JsonPrimitive(fileUrl)) }.toString()
        val json = persist(
            UIMessagePart.Tool(toolCallId = "t1", toolName = "read_file", input = inputJson)
        )
        // 回归锚点：旧带引号 needle 命不中（`\"file://` 前有反斜杠）
        assertFalse(legacyHits(json))
        // 新裸 needle 命中
        assertTrue(anyNeedleHits(json))
    }

    @Test
    fun `server tool JsonElement input output hits`() {
        val input = buildJsonObject { put("path", JsonPrimitive(fileUrl)) }
        val output = buildJsonObject { put("result", JsonPrimitive("ok")) }
        val json = persist(
            UIMessagePart.ServerTool(
                toolCallId = "t1",
                toolName = "fs",
                input = input,
                output = output,
                status = ServerToolStatus.COMPLETED,
            )
        )
        // JsonElement 序列化形态：{"path":"file:///..."}（外层引号不接触 file://）
        assertTrue(anyNeedleHits(json))
    }

    @Suppress("DEPRECATION")
    @Test
    fun `tool result content JsonElement hits`() {
        val content = buildJsonObject { put("uri", JsonPrimitive(fileUrl)) }
        val json = persist(
            UIMessagePart.ToolResult(toolCallId = "t1", toolName = "fs", content = content, arguments = JsonObject(emptyMap()))
        )
        assertTrue(anyNeedleHits(json))
    }

    @Test
    fun `relative path storage form hits`() {
        // 历史数据可能存裸 upload/<name>
        val json = persist(UIMessagePart.Image(url = relPath))
        assertFalse(legacyHits(json))
        assertTrue(anyNeedleHits(json))
    }

    @Test
    fun `needle rules do not overmatch foreign upload names`() {
        val json = persist(
            UIMessagePart.Image(url = "file:///data/user/0/pkg/files/upload/xyz-999.png"),
            UIMessagePart.Document(url = "file:///data/user/0/pkg/files/tool_outputs/abc-123.png", fileName = "t"),
        )
        assertFalse(anyNeedleHits(json))
    }

    @Test
    fun `foreign folder absolute path does not hit upload needle`() {
        // 名字相同但位于 skills/ —— upload needle 前缀 "upload/" 会命中…验证行为并记录
        val foreign = persist(
            UIMessagePart.Image(url = "file:///data/user/0/pkg/files/skills/abc-123.png")
        )
        // file:// needle 不命中；upload/abc-123.png needle 也不命中（路径是 skills/abc-123.png）
        assertFalse(anyNeedleHits(foreign))
    }

    @Test
    fun `needles are sanitized and non trivial`() {
        val needles = storageFileReferenceNeedles(fileUrl, relPath)
        assertTrue(needles.size >= 2)
        assertTrue(needles.all { it.length >= 6 })
        // 带引号形态保留（精确），裸形态在外
        assertTrue(needles.any { it.startsWith("\"") })
        assertTrue(needles.contains(fileUrl))
        assertTrue(needles.contains(relPath))
        // 空/短输入不产生误命中 needle
        assertTrue(storageFileReferenceNeedles("a", "b").isEmpty())
    }

    @Test
    fun `json escaped slashes hit both single needles and batch token scanner`() {
        val singleEscaped = """[{"role":"user","parts":[{"type":"text","text":"file:\/\/\/data\/user\/0\/pkg\/files\/upload\/foo.png"}]}]"""
        val doubleEscaped = """[{"role":"user","parts":[{"type":"tool","input":"{\"url\":\"file:\\\/\\\/\\\/data\\\/files\\\/upload\\\/bar-2.webp\"}"}]}]"""

        assertTrue(
            storageFileReferenceNeedles(
                "file:///data/user/0/pkg/files/upload/foo.png",
                "upload/foo.png",
            ).any { instrHits(singleEscaped, it) }
        )
        assertTrue(
            storageFileReferenceNeedles(
                "file:///data/files/upload/bar-2.webp",
                "upload/bar-2.webp",
            ).any { instrHits(doubleEscaped, it) }
        )

        assertTrue("upload/foo.png" in extractReferencedUploadPathsFromMessages(singleEscaped))
        assertTrue("upload/bar-2.webp" in extractReferencedUploadPathsFromMessages(doubleEscaped))
    }

    @Test
    fun `active upload SQL filter covers zero through deep escaped slashes without matching plain prose`() {
        val daoFile = listOf(
            java.io.File("app/src/main/java/me/rerere/rikkihub/data/db/dao/MessageNodeDAO.kt"),
            java.io.File("../app/src/main/java/me/rerere/rikkihub/data/db/dao/MessageNodeDAO.kt"),
        ).first { it.isFile }
        val daoSource = daoFile.readText()
        val queryBlock = daoSource
            .substringBefore("suspend fun getActiveUploadMessageRowsAfter")
            .substringAfterLast("@Query(")
        val sqlNeedles = Regex("""instr\(mn\.messages,\s*'([^']+)'\)\s*>\s*0""")
            .findAll(queryBlock)
            .map { match ->
                // Kotlin string literal uses `\\` for a single SQL backslash
                match.groupValues[1].replace("\\\\", "\\")
            }
            .toList()
        assertTrue("Expected SQL instr predicates in getActiveUploadMessageRowsAfter", sqlNeedles.isNotEmpty())
        fun sqlMatches(messagesJson: String): Boolean = sqlNeedles.any { messagesJson.contains(it) }

        val plain = """[{"text":"file:///f/upload/a.png"}]"""
        val oneSlash = """[{"text":"file:\/\/\/f\/upload\/a.png"}]"""
        val twoSlashes = """[{"text":"{\"url\":\"upload\\/a.png\"}"}]"""
        val threeSlashes = """[{"text":"{\"nested\":\"{\\\"url\\\":\\\"upload\\\/a.png\\\"}\"}"}]"""
        val fourSlashes = """[{"text":"{\"deep\":\"upload\\\\/a.png\"}"}]"""
        val plainProse = """[{"text":"please upload the report tomorrow"}]"""

        assertTrue(sqlMatches(plain))
        assertTrue(sqlMatches(oneSlash))
        assertTrue(sqlMatches(twoSlashes))
        assertTrue("SQL filter must match 3-backslash upload\\\\\\/", sqlMatches(threeSlashes))
        assertTrue("SQL filter must match 4-backslash upload\\\\\\\\/", sqlMatches(fourSlashes))
        assertFalse("SQL filter should skip unrelated prose containing 'upload'", sqlMatches(plainProse))

        assertTrue("upload/a.png" in extractReferencedUploadPathsFromMessages(threeSlashes))
        assertTrue("upload/a.png" in extractReferencedUploadPathsFromMessages(fourSlashes))

        // 深层转义 + 含空格/括号的特殊文件名：批量扫描与逐文件扫描都必须命中
        val specialRel = "upload/a b (1).pdf"
        val deepSpecial = """[{"text":"{\"deep\":\"upload\\\\/a b (1).pdf\"}"}]"""
        val deepSpecialPercent = """[{"text":"{\"deep\":\"upload\\\\/a%20b%20(1).pdf\"}"}]"""
        assertTrue(sqlMatches(deepSpecial))
        assertTrue(specialRel in extractReferencedUploadPathsFromMessages(deepSpecial, listOf(specialRel)))
        assertTrue(specialRel in extractReferencedUploadPathsFromMessages(deepSpecialPercent, listOf(specialRel)))

        val singleCheckHit = runBlocking {
            hasReferencedUploadPathInActiveRows(
                relativePath = specialRel,
                pageSize = 2,
                fetchPage = { afterRowId, limit ->
                    listOf(
                        ActiveMessageNodeRow(1L, plain),
                        ActiveMessageNodeRow(2L, deepSpecial),
                    ).filter { it.rowId > afterRowId }.take(limit)
                },
            )
        }
        assertTrue("Single-file fallback scan must match 4-backslash special filename", singleCheckHit)

        val plainDeepHit = runBlocking {
            hasReferencedUploadPathInActiveRows(
                relativePath = "upload/a.png",
                pageSize = 1,
                fetchPage = { afterRowId, limit ->
                    listOf(ActiveMessageNodeRow(1L, fourSlashes)).filter { it.rowId > afterRowId }.take(limit)
                },
            )
        }
        assertTrue("Single-file fallback scan must match 4-backslash plain filename", plainDeepHit)
    }

    @Test
    fun `percent encoded spaces cjk and plus filenames match without corrupting literal plus`() {
        val cjkSpaceRel = "upload/uuid.2026 会议纪要.pdf"
        val cjkSpaceEncodedJson = persist(
            UIMessagePart.Document(
                url = "file:///data/user/0/me.rerere.rikkihub/files/upload/uuid.2026%20%E4%BC%9A%E8%AE%AE%E7%BA%AA%E8%A6%81.pdf",
                fileName = "会议纪要.pdf",
            )
        )
        assertTrue(cjkSpaceRel in extractReferencedUploadPathsFromMessages(cjkSpaceEncodedJson))
        assertTrue(
            storageFileReferenceNeedles(
                "file:///data/user/0/me.rerere.rikkihub/files/upload/uuid.2026 会议纪要.pdf",
                cjkSpaceRel,
            ).any { instrHits(cjkSpaceEncodedJson, it) }
        )

        // 字面量 '+' 与 '%2B' 都必须归一到 '+'，绝不能像 URLDecoder 那样把 '+' 误转成空格
        assertEquals("uuid.v1+patch+2.bin", decodeUploadPercentUtf8("uuid.v1+patch%2B2.bin"))
        val literalPlusJson = persist(
            UIMessagePart.Document(
                url = "file:///data/user/0/pkg/files/upload/uuid.v1+patch.bin",
                fileName = "v1+patch",
            )
        )
        val encodedPlusJson = persist(
            UIMessagePart.Document(
                url = "file:///data/user/0/pkg/files/upload/uuid.v1%2Bpatch.bin",
                fileName = "v1+patch",
            )
        )
        val fromLiteralPlus = extractReferencedUploadPathsFromMessages(literalPlusJson)
        assertTrue("upload/uuid.v1+patch.bin" in fromLiteralPlus)
        assertFalse("upload/uuid.v1 patch.bin" in fromLiteralPlus)
        assertTrue("upload/uuid.v1+patch.bin" in extractReferencedUploadPathsFromMessages(encodedPlusJson))

        // 含括号 + 空格 + '+' 的历史特殊文件名（Android Uri.encode 不编码括号，定界符截断由候选针兜底）
        val parenRel = "upload/my file (1)+v2.png"
        val androidUriJson = persist(
            UIMessagePart.Image(url = "file:///data/user/0/pkg/files/upload/my%20file%20(1)%2Bv2.png")
        )
        val rfcUriJson = persist(
            UIMessagePart.Image(url = "file:///data/user/0/pkg/files/upload/my%20file%20%281%29%2Bv2.png")
        )
        val rawUnencodedJson = persist(
            UIMessagePart.Image(url = "file:///data/user/0/pkg/files/upload/my file (1)+v2.png")
        )
        assertTrue(parenRel in extractReferencedUploadPathsFromMessages(androidUriJson, listOf(parenRel)))
        assertTrue(parenRel in extractReferencedUploadPathsFromMessages(rfcUriJson, listOf(parenRel)))
        assertTrue(parenRel in extractReferencedUploadPathsFromMessages(rawUnencodedJson, listOf(parenRel)))
    }

    @Test
    fun `scanActiveUploadMessageRows falls back to limit 1 on multi row blob overflow and rethrows unreadable single row`() = runBlocking {
        val rows = listOf(
            ActiveMessageNodeRow(1L, persist(UIMessagePart.Image("file:///f/files/upload/one.png"))),
            ActiveMessageNodeRow(2L, persist(UIMessagePart.Image("file:///f/files/upload/two.png"))),
            ActiveMessageNodeRow(5L, """[{"text":"escaped upload\/three.jpg"}]"""),
        )
        val found = scanActiveUploadMessageRows(pageSize = 2) { afterRowId, limit ->
            if (afterRowId == 0L && limit > 1) {
                throw allocateBlobTooBig()
            }
            rows.filter { it.rowId > afterRowId }.take(limit)
        }
        assertTrue("upload/one.png" in found)
        assertTrue("upload/two.png" in found)
        assertTrue("upload/three.jpg" in found)

        // 单行自身超限（limit=1 仍抛 SQLiteBlobTooBigException）：严禁静默跳过，必须原样重抛以触发 CHECK_FAILED
        try {
            scanActiveUploadMessageRows(pageSize = 2) { afterRowId, limit ->
                if ((afterRowId == 0L && limit > 1) || afterRowId >= 1L) throw allocateBlobTooBig()
                listOf(rows[0])
            }
            fail("Expected SQLiteBlobTooBigException to propagate for unreadable single active row")
        } catch (_: SQLiteBlobTooBigException) {
            // expected fail-closed propagation
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun allocateBlobTooBig(): SQLiteBlobTooBigException {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        return unsafeClass
            .getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, SQLiteBlobTooBigException::class.java) as SQLiteBlobTooBigException
    }
}

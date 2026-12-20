package me.rerere.rikkihub.data.freehand

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FreehandOutputTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun strictCommandArguments() {
        fun parse(extra: String) = FreehandCommand.parse(Json.parseToJsonElement("""{"command":"echo hi"$extra}"""))
        assertEquals(120, parse("").timeoutSeconds)
        assertEquals(120, parse(""","timeout_s":null""").timeoutSeconds)
        assertEquals(86400, parse(""","timeout_s":86400""").timeoutSeconds)
        for (invalid in listOf("0", "-1", "1.5", "86401", "true", "\"10\"", "{}")) {
            val error = assertThrows(IllegalArgumentException::class.java) { parse(""","timeout_s":$invalid""") }
            assertTrue(error.message!!.contains("1..86400"))
        }
        assertThrows(IllegalArgumentException::class.java) { parse(""","arg":0""") }
    }

    @Test fun bothPipesDrainBeyondKernelBuffersAndPreserveUtf8() = runBlocking {
        val process = ProcessBuilder("bash", "-c",
            """printf '首'; printf '错' >&2
               |for n in {1..25000}; do printf '你好🌐'; printf '错误日志' >&2; done
               |printf '中间唯一一行'; printf '最后'; printf '尾' >&2; exit 13""".trimMargin()).start()
        process.outputStream.close()
        val store = FreehandOutputStore(tmp.root)
        val (out, err) = withTimeout(15_000) { store.capture("w", "c", "id", process.inputStream, process.errorStream) }
        assertEquals(13, process.waitFor())
        assertTrue(out.bytes > 131072 && err.bytes > 131072)
        assertFalse(out.partial || err.partial || out.binary || err.binary)
        val a = out.preview(out.budget(err))
        val b = err.preview(err.budget(out))
        assertTrue(a.startsWith("首") && a.endsWith("最后") && !a.contains('\uFFFD'))
        assertTrue(b.startsWith("错") && b.endsWith("尾"))
        assertEquals(16_000, out.budget(err) + err.budget(out))
        val exchange = tmp.newFolder("freehand-exchange", "w", "c")
        val copy = store.copyReadback(out, exchange)
        assertTrue(copy.readText().contains("中间唯一一行"))
        copy.writeText("edited")
        assertTrue(out.file.readText().contains("中间唯一一行"))
    }

    @Test fun rawLimitDoesNotLimitDrainOrTail() = runBlocking {
        val store = FreehandOutputStore(tmp.root, commandLimit = 1024)
        val (out, err) = store.capture("w", "c", "id",
            ("中".repeat(100_000) + "tail").byteInputStream(), "warn".byteInputStream())
        assertTrue(out.partial)
        assertEquals(1024L, out.saved + err.saved)
        assertEquals(300004L, out.bytes)
        assertEquals(15996, out.budget(err))
        assertTrue(out.preview(out.budget(err)).endsWith("tail"))
        assertThrows(IllegalStateException::class.java) { store.copyReadback(out, tmp.root) }
        Unit
    }

    @Test fun diskFailureAndBinaryDoNotHangOrClaimReadback() = runBlocking {
        tmp.newFile("freehand-outputs")
        val (out, err) = FreehandOutputStore(tmp.root).capture("w", "c", "id",
            ByteArray(200_000).inputStream(), ByteArray(100_000) { -1 }.inputStream())
        assertTrue(out.partial && err.partial && out.binary && err.binary)
        assertEquals("[二进制输出 · 200000 字节]", out.preview(0))
        assertEquals(100000L, err.bytes)
    }

    @Test fun conversationAndAppQuotasAlsoCountCopiesAndExpiredFiles() = runBlocking {
        val store = FreehandOutputStore(tmp.root, conversationLimit = 20, appLimit = 24)
        suspend fun capture(chat: String, execution: String) = store.capture("w", chat, execution,
            "0123456789".byteInputStream(), "".byteInputStream()).first
        val first = capture("c", "1")
        store.copyReadback(first, tmp.newFolder("freehand-exchange", "w", "c"))
        assertEquals(0L, capture("c", "2").saved)
        assertEquals(4L, capture("other", "3").saved)
        first.file.setLastModified(1)
        assertTrue(capture("other", "4").partial)
        assertTrue(first.file.exists())
        File(tmp.root, "freehand-exchange/w/c/outputs/1.stdout").delete()
        assertFalse(capture("c", "5").partial)
        assertFalse(first.file.exists())
    }

    @Test fun workerOutputsHaveSeparateFoldersAndShareTheConversationQuota() = runBlocking {
        val store = FreehandOutputStore(tmp.root, conversationLimit = 15)
        suspend fun capture(owner: String) = store.capture("w", owner, "same",
            "0123456789".byteInputStream(), "".byteInputStream()).first
        val first = capture("c.task-one")
        val second = capture("c.task-two")
        assertNotEquals(first.file.parentFile, second.file.parentFile)
        assertEquals(10L, first.saved)
        assertEquals(5L, second.saved)
        assertEquals(0L, capture("c").saved)
        val other = capture("cc.task-one")
        assertEquals(10L, other.saved)
        FreehandTranscriptStore.clear(tmp.root, "c")
        assertTrue(other.file.exists())
        assertFalse(first.file.exists())
        assertFalse(second.file.exists())
    }
}

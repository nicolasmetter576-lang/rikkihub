package me.rerere.rikkihub.data.distill

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.withTestCleanup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.uuid.Uuid

/** Runs the real job pipeline against a local server and checks the request bodies it actually sends. */
@RunWith(AndroidJUnit4::class)
class DistillBookJobInstrumentedTest {
    private val koin get() = GlobalContext.get()
    private val materials get() = koin.get<DistillMaterialService>()
    private val jobs get() = koin.get<DistillJobService>()

    @Test
    fun onlySelectedChaptersLeaveTheDevice() = withBook { style, book, model, server ->
        val narrowed = edit(book, DistillMaterialEdit.Select(listOf(0, 2)))

        val job = run(style, narrowed, model)

        val sent = server.requests.single()
        assertTrue(sent.contains("檐下滴水不停"))
        assertTrue(sent.contains("晨光洒在石桥上"))
        assertFalse("A chapter the user left out was sent", sent.contains("长街尽头的灯笼"))
        assertTrue("The model must know this is not the whole book", sent.contains("选定的片段"))
        assertEquals(book.id, job.sourceId)
        assertEquals(narrowed.revision, job.sourceVersion)
    }

    @Test
    fun wholeBookIsSentWithoutTheExcerptNote() = withBook { style, book, model, server ->
        run(style, book, model)

        val sent = server.requests.single()
        assertTrue(sent.contains("长街尽头的灯笼"))
        assertFalse(sent.contains("选定的片段"))
    }

    @Test
    fun retryRepeatsTheFrozenTextAndAStaleSelectionIsRejected() = withBook { style, book, model, server ->
        val narrowed = edit(book, DistillMaterialEdit.Select(listOf(0)))
        val job = run(style, narrowed, model)
        val changed = edit(narrowed, DistillMaterialEdit.Select(listOf(1)))

        val retried = jobs.retry(DistillRetryJobParams(jobId = job.id))
        await((retried as DistillJobStartResult.Accepted).job.id)
        val resent = server.requests.last()
        assertTrue(resent.contains("檐下滴水不停"))
        assertFalse(resent.contains("长街尽头的灯笼"))
        assertTrue(resent.contains("选定的片段"))

        val stale = jobs.start(params(style, narrowed, model))
        assertEquals(DistillErrorCodes.SOURCE_MISMATCH, (stale as DistillJobStartResult.Rejected).errorCode)
        assertEquals(changed.revision, stale.currentSourceVersion)
        assertEquals("Rejected jobs must not reach the provider", 2, server.requests.size)
    }

    @Test
    fun emptySelectionAndMissingTextAreRejectedBeforeSending() = withBook { style, book, model, server ->
        val none = edit(book, DistillMaterialEdit.Select(emptyList()))
        val empty = jobs.start(params(style, none, model))
        assertEquals(DistillErrorCodes.EMPTY_SOURCE, (empty as DistillJobStartResult.Rejected).errorCode)

        val all = edit(none, DistillMaterialEdit.Select(listOf(0, 1, 2)))
        val row = koin.get<AppDatabase>().distillDao().getMaterial(book.id)!!
        assertTrue(koin.get<DistillMaterialStore>().resolve(row.textFile)!!.delete())
        val missing = jobs.start(params(style, all, model))
        assertEquals(DistillErrorCodes.SOURCE_UNAVAILABLE, (missing as DistillJobStartResult.Rejected).errorCode)
        assertFalse(materials.list(style.id).single().textAvailable)
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun pastedTextIsUsedAgainAfterLeavingTheBook() = withBook(pasted = "粘贴的原文，窗外起风了。") { style, _, model, server ->
        materials.activate(style.id, null)
        val source = koin.get<DistillRepository>().getStyleDetail(style.id)!!.source!!

        val started = jobs.start(
            DistillStartJobParams(
                styleId = style.id,
                modelOverride = DistillModelSelection(modelId = model.id.toString()),
                sourceId = source.id,
                sourceVersion = source.version,
                sourceText = source.content,
            ),
        )
        await((started as DistillJobStartResult.Accepted).job.id)

        val sent = server.requests.single()
        assertTrue(sent.contains("窗外起风了"))
        assertFalse(sent.contains("檐下滴水不停"))
    }

    @Test
    fun capacityCountsThePromptAndStaysSilentForUnknownWindows() = withBook { style, _, model, _ ->
        val known = jobs.capacity(style.id, DistillModelSelection(modelId = model.id.toString()))!!
        assertEquals(32_000, known.contextWindow)
        assertTrue(known.availableTokens!! in 1 until 32_000 - 1_600)
        assertEquals(null, jobs.capacity(Uuid.random().toString(), null))
    }

    private suspend fun edit(book: DistillMaterial, edit: DistillMaterialEdit): DistillMaterial =
        (materials.edit(book.id, book.revision, edit) as DistillMaterialResult.Updated).material

    private fun params(style: DistillStyleDetail, book: DistillMaterial, model: Model) = DistillStartJobParams(
        styleId = style.id,
        modelOverride = DistillModelSelection(modelId = model.id.toString()),
        sourceId = book.id,
        sourceVersion = book.revision,
    )

    private suspend fun run(style: DistillStyleDetail, book: DistillMaterial, model: Model): DistillJob {
        val started = jobs.start(params(style, book, model))
        assertTrue("Job was not accepted: $started", started is DistillJobStartResult.Accepted)
        return await((started as DistillJobStartResult.Accepted).job.id)
    }

    private suspend fun await(jobId: String): DistillJob = withTimeout(30_000) {
        jobs.observeJob(jobId).first { it != null && !it.status.isActive }!!
    }

    private fun withBook(
        pasted: String = "",
        block: suspend (DistillStyleDetail, DistillMaterial, Model, RecordingServer) -> Unit,
    ) = runBlocking {
        val settings = koin.get<SettingsStore>()
        val database = koin.get<AppDatabase>()
        val server = RecordingServer()
        val model = Model(modelId = "distill-book-test", displayName = "Book test", contextLength = 32_000)
        val provider = ProviderSetting.OpenAI(
            name = "Distill book test",
            apiKey = "test",
            baseUrl = "http://127.0.0.1:${server.port}/v1",
            models = listOf(model),
        )
        val style = koin.get<DistillRepository>().createStyle(
            DistillCreateStyleRequest(name = "测试文风", sourceTitle = "粘贴", sourceText = pasted),
        )
        withTestCleanup(
            { database.distillDao().hardDeleteStyle(style.id) },
            { settings.update { s -> s.copy(providers = s.providers.filterNot { it.id == provider.id }) } },
            { server.close() },
        ) {
            settings.update { s -> s.copy(providers = s.providers + provider) }
            withTimeout(10_000) { settings.settingsFlow.first { s -> s.providers.any { it.id == provider.id } } }
            val book = materials.import(style.id, Uuid.random().toString(), "长街.txt", BOOK.byteInputStream())
            assertNotNull(book)
            assertEquals(3, book!!.sections.size)
            block(style, book, model, server)
        }
    }

    /** Answers every chat request with a short completion and keeps the decoded body. */
    private class RecordingServer : AutoCloseable {
        val requests = CopyOnWriteArrayList<String>()
        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = socket.localPort

        init {
            thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { runCatching { client.use(::answer) } }
                }
            }
        }

        override fun close() = socket.close()

        private fun answer(client: Socket) {
            val input = client.getInputStream().buffered()
            val headers = ArrayList<String>()
            while (true) {
                val line = StringBuilder()
                while (true) {
                    val byte = input.read()
                    if (byte < 0) return
                    if (byte == '\n'.code) break
                    if (byte != '\r'.code) line.append(byte.toChar())
                }
                if (line.isEmpty()) break
                headers.add(line.toString())
            }
            val length = headers.first { it.startsWith("Content-Length:", ignoreCase = true) }
                .substringAfter(':').trim().toInt()
            val bytes = ByteArray(length)
            java.io.DataInputStream(input).readFully(bytes)
            val body = bytes.toString(Charsets.UTF_8)
            requests.add(body)
            val message = "\"role\":\"assistant\",\"content\":\"## 1. 行文\\n\\n短句。\""
            val usage = "\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"total_tokens\":15}"
            val head = "\"id\":\"1\",\"created\":1,\"model\":\"distill-book-test\""
            val streaming = Regex("\"stream\"\\s*:\\s*true").containsMatchIn(body)
            val answer = if (streaming) {
                "data: {$head,\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{$message},\"finish_reason\":null}]}\n\n" +
                    "data: {$head,\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],$usage}\n\n" +
                    "data: [DONE]\n\n"
            } else {
                "{$head,\"object\":\"chat.completion\",\"choices\":[{\"index\":0,\"message\":{$message},\"finish_reason\":\"stop\"}],$usage}"
            }.toByteArray()
            val type = if (streaming) "text/event-stream" else "application/json"
            client.getOutputStream().run {
                write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${answer.size}\r\nConnection: close\r\n\r\n".toByteArray())
                write(answer)
                flush()
            }
        }
    }

    private companion object {
        val BOOK = """
            第一章 雨夜
            檐下滴水不停，灯火微明。
            第二章 归途
            长街尽头的灯笼一盏盏灭了。
            第三章 天明
            晨光洒在石桥上。
        """.trimIndent()
    }
}

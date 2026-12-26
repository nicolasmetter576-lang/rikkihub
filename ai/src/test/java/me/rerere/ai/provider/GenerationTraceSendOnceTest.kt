package me.rerere.ai.provider

import me.rerere.ai.provider.GenerationTrace.Companion.generationCalls
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class GenerationTraceSendOnceTest {
    @Test
    fun `a request that broke on a reused connection is not sent again when it may only leave once`() {
        assertEquals(1, timesReceived(sendOnce = true))
    }

    @Test
    fun `other requests keep the automatic resend of OkHttp`() {
        assertTrue(timesReceived(sendOnce = false) > 1)
    }

    /** Answers the first request, then drops the connection after reading each later one completely. */
    private fun timesReceived(sendOnce: Boolean): Int = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
        val received = AtomicInteger()
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching { socket.use { serve(it, received) } } }
            }
        }
        val calls = OkHttpClient().generationCalls(GenerationTrace.newPool())
        fun post() = calls.newCall(
            Request.Builder()
                .url("http://127.0.0.1:${server.localPort}/")
                .tag(GenerationTrace::class.java, GenerationTrace(withoutPings = true, sendOnce = sendOnce))
                .post("book".toRequestBody())
                .build(),
        ).execute().use { it.body.string() }

        assertEquals("ok", post())
        val failure = runCatching { post() }.exceptionOrNull()
        assertTrue("$failure", failure is IOException)
        received.get() - 1
    }

    private fun serve(socket: Socket, received: AtomicInteger) {
        val input = socket.getInputStream()
        while (true) {
            val text = StringBuilder()
            while (!text.endsWith("\r\n\r\nbook")) {
                val byte = input.read()
                if (byte < 0) return
                text.append(byte.toChar())
            }
            if (received.getAndIncrement() > 0) return
            socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".toByteArray())
        }
    }
}

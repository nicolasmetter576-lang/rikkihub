package me.rerere.ai.provider

import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.BufferedSink
import okio.ForwardingSource
import okio.buffer
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * One provider attempt. Credential switches and WebSocket fallback each start a new exchange.
 *
 * @param sendOnce never repeats a request that already started leaving the device. OkHttp otherwise sends
 * it again by itself when a reused connection breaks, although the service may have processed it.
 */
class GenerationTrace(
    val withoutPings: Boolean = false,
    val sendOnce: Boolean = false,
) : AbstractCoroutineContextElement(GenerationTrace) {
    class IncompleteStream(message: String) : IOException(message)
    class UpstreamFailure(message: String, val code: Int?, val status: String?) : IOException(message)

    enum class Failure { DNS, CONNECT, TLS, TIMEOUT, INTERRUPTED }

    class Exchange internal constructor(protocol: String? = null) : EventListener() {
        private val start = System.nanoTime()
        @Volatile private var endedAt: Long? = null
        val elapsedMs get() = TimeUnit.NANOSECONDS.toMillis((endedAt ?: System.nanoTime()) - start)
        @Volatile var protocol = protocol
            private set
        @Volatile var sent = false
            private set
        @Volatile var status: Int? = null
            private set
        @Volatile var headersMs: Long? = null
            private set
        @Volatile var lastReadMs: Long? = null
            private set
        @Volatile var failure: Failure? = null
            private set

        override fun followUpDecision(call: Call, networkResponse: Response, nextRequest: Request?) {
            if (nextRequest != null) resetExchange()
        }

        override fun retryDecision(call: Call, exception: IOException, retry: Boolean) {
            if (retry) resetExchange()
        }

        private fun resetExchange() {
            protocol = null
            sent = false
            status = null
            headersMs = null
            lastReadMs = null
            failure = null
        }

        internal fun connected(negotiated: Protocol) {
            protocol = when (negotiated) {
                Protocol.HTTP_2, Protocol.H2_PRIOR_KNOWLEDGE -> "HTTP/2"
                else -> negotiated.toString().uppercase()
            }
        }

        override fun requestBodyEnd(call: Call, byteCount: Long) {
            sent = true
        }

        override fun responseHeadersEnd(call: Call, response: Response) {
            status = response.code
            headersMs = elapsedMs
        }

        override fun callEnd(call: Call) {
            endedAt = System.nanoTime()
        }

        override fun callFailed(call: Call, ioe: IOException) {
            endedAt = System.nanoTime()
            failure = when (ioe) {
                is UnknownHostException -> Failure.DNS
                is ConnectException, is NoRouteToHostException -> Failure.CONNECT
                is SSLException -> Failure.TLS
                is SocketTimeoutException -> Failure.TIMEOUT
                else -> Failure.INTERRUPTED
            }
        }

        fun webSocketOpen() {
            headersMs = elapsedMs
            status = 101
            sent = true
        }

        fun received() {
            lastReadMs = elapsedMs
        }

        fun timedOut() {
            failure = Failure.TIMEOUT
        }
    }

    @Volatile var exchange: Exchange? = null
        private set

    fun startWebSocket(): Exchange = Exchange("WebSocket").also { exchange = it }

    companion object : CoroutineContext.Key<GenerationTrace> {
        const val PING_SECONDS = 30L

        fun newPool() = ConnectionPool(5, PING_SECONDS, TimeUnit.SECONDS)

        fun OkHttpClient.generationCalls(pool: ConnectionPool): Call.Factory {
            val original = eventListenerFactory
            val observed = newBuilder()
                .eventListenerFactory { call ->
                    val exchange = Exchange()
                    call.request().tag(GenerationTrace::class.java)!!.exchange = exchange
                    original.create(call) + exchange
                }
                .addNetworkInterceptor { chain ->
                    val request = chain.request()
                    val exchange = request.tag(GenerationTrace::class.java)?.exchange
                    exchange?.connected(chain.connection()!!.protocol())
                    val response = chain.proceed(request)
                    // SSE error parsing needs the original response body to recognize context overflow.
                    if (exchange == null || !response.isSuccessful) return@addNetworkInterceptor response

                    // Count successful body reads, including SSE comments, without inspecting the bytes.
                    val body = response.body
                    val source = object : ForwardingSource(body.source()) {
                        override fun read(sink: Buffer, byteCount: Long): Long {
                            val count = super.read(sink, byteCount)
                            if (count > 0) exchange.received()
                            return count
                        }
                    }
                    response.newBuilder()
                        .body(source.buffer().asResponseBody(body.contentType(), body.contentLength()))
                        .build()
                }
                .build()
            // OkHttp binds PING to the physical connection. Reusing the ordinary pool defeats both policies.
            val pinging = observed.newBuilder()
                .connectionPool(pool)
                .pingInterval(PING_SECONDS, TimeUnit.SECONDS)
                .build()
            return Call.Factory { original ->
                val trace = original.tag(GenerationTrace::class.java)
                val request = if (trace?.sendOnce == true) original.sentOnce() else original
                when {
                    trace == null -> this.newCall(request)
                    trace.withoutPings -> observed.newCall(request)
                    else -> pinging.newCall(request)
                }
            }
        }

        private fun Request.sentOnce(): Request {
            val content = body ?: return this
            return newBuilder().method(
                method,
                object : RequestBody() {
                    override fun contentType() = content.contentType()
                    override fun contentLength() = content.contentLength()
                    override fun writeTo(sink: BufferedSink) = content.writeTo(sink)
                    override fun isOneShot() = true
                },
            ).build()
        }
    }
}

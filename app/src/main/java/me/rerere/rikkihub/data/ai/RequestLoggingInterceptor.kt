package me.rerere.rikkihub.data.ai

import me.rerere.ai.util.CredentialLogTag
import me.rerere.ai.util.SensitiveBodyLogTag
import me.rerere.common.android.LogEntry
import me.rerere.common.android.Logging
import okhttp3.Interceptor
import okhttp3.RequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSink
import okio.ForwardingSink
import okio.buffer

/**
 * HTTP request logger for the in-app log page (on by default since 2.8.0, user-switchable). Every header on the credential
 * denylist is masked before the entry is stored — auth material must never
 * reach the in-app log surface. Query credentials (`key=`/
 * `token=`/`access_token=`/`ticket=` style params) are masked in the logged
 * URL as well.
 */
class RequestLoggingInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        if (!Logging.isRequestLoggingEnabled()) {
            return chain.proceed(chain.request())
        }

        val request = chain.request()
        val startTime = System.currentTimeMillis()
        val sensitive = request.tag(SensitiveBodyLogTag::class.java) != null ||
            (request.method == "GET" && request.url.encodedPath.trimEnd('/').endsWith("/models"))

        val requestHeaders = if (sensitive) emptyMap() else request.headers.toRedactedMap()
        val staticBodyLabel = when {
            sensitive -> "[sensitive content not captured]"
            request.url.host == "oauth2.googleapis.com" && request.url.encodedPath == "/token" -> {
                "[token exchange body not captured]"
            }
            else -> null
        }

        val originalBody = request.body
        val tap = if (
            staticBodyLabel == null &&
            originalBody != null &&
            !originalBody.isOneShot() &&
            !originalBody.isDuplex()
        ) {
            TeeRequestBody(originalBody, MAX_LOGGED_BODY_BYTES.toLong())
        } else {
            null
        }
        val outgoing = if (tap != null) {
            request.newBuilder().method(request.method, tap).build()
        } else {
            request
        }

        fun resolveLoggedBody(): String? = when {
            staticBodyLabel != null -> staticBodyLabel
            originalBody == null -> null
            tap == null -> "[streaming body not captured]"
            tap.written -> tap.capturedText()
            else -> runCatching { loggedRequestBody(originalBody, MAX_LOGGED_BODY_BYTES) }
                .getOrElse { "[body capture failed: ${it.javaClass.simpleName}]" }
        }

        val loggedUrl = if (sensitive) request.url.redact() else redactLoggedUrl(request.url.toString())
        val credentialLabel = request.tag(CredentialLogTag::class.java)?.label?.takeIf { it.isNotBlank() }

        val response: Response
        var error: String? = null

        try {
            response = chain.proceed(outgoing)
        } catch (e: Exception) {
            error = if (sensitive) e.javaClass.simpleName else e.message
            Logging.logRequest(
                LogEntry.RequestLog(
                    tag = "HTTP",
                    url = loggedUrl,
                    method = request.method,
                    requestHeaders = requestHeaders,
                    requestBody = resolveLoggedBody(),
                    error = error,
                    credentialLabel = credentialLabel
                )
            )
            throw e
        }

        val durationMs = System.currentTimeMillis() - startTime
        val responseHeaders = if (sensitive) emptyMap() else response.headers.toRedactedMap()

        Logging.logRequest(
            LogEntry.RequestLog(
                tag = "HTTP",
                url = loggedUrl,
                method = request.method,
                requestHeaders = requestHeaders,
                requestBody = resolveLoggedBody(),
                responseCode = response.code,
                responseHeaders = responseHeaders,
                durationMs = durationMs,
                error = error,
                credentialLabel = credentialLabel
            )
        )

        if (tap == null || response.request.body !== tap) return response
        return response.newBuilder()
            .request(response.request.newBuilder().method(response.request.method, originalBody).build())
            .build()
    }

    private companion object {
        const val MAX_LOGGED_BODY_BYTES = 4096
    }
}

/**
 * Taps the first [limit] bytes while OkHttp writes the real network stream,
 * avoiding a second full serialization of repeatable [RequestBody] payloads.
 */
private class TeeRequestBody(
    private val delegate: RequestBody,
    private val limit: Long,
) : RequestBody() {
    private val head = Buffer()
    @Volatile
    var written: Boolean = false
        private set
    @Volatile
    private var truncated: Boolean = false

    override fun contentType() = delegate.contentType()
    override fun contentLength() = delegate.contentLength()
    override fun isOneShot() = delegate.isOneShot()
    override fun isDuplex() = delegate.isDuplex()

    override fun writeTo(sink: BufferedSink) {
        head.clear()
        truncated = false
        written = true
        val tee = object : ForwardingSink(sink) {
            override fun write(source: Buffer, byteCount: Long) {
                val remaining = limit - head.size
                if (remaining > 0L) {
                    val keep = minOf(byteCount, remaining)
                    source.copyTo(head, 0L, keep)
                    if (byteCount > keep) truncated = true
                } else if (byteCount > 0L) {
                    truncated = true
                }
                super.write(source, byteCount)
            }
        }.buffer()
        delegate.writeTo(tee)
        tee.emit()
    }

    fun capturedText(): String {
        val text = head.readUtf8()
        return if (truncated) "$text…[truncated]" else text
    }
}

/**
 * Head of a request body for the in-memory log. Memory stays bounded by [limit] and serialization
 * aborts as soon as [limit] bytes plus the truncation bit are observed, so large streaming bodies
 * are never serialized in full or marked written. One-shot and duplex bodies are not read at all.
 */
internal fun loggedRequestBody(body: RequestBody, limit: Int): String {
    if (body.isOneShot() || body.isDuplex()) return "[streaming body not captured]"
    val capped = HeadCaptureSink(limit.toLong())
    try {
        val buffered = capped.buffer()
        body.writeTo(buffered)
        buffered.flush()
    } catch (_: CaptureLimitReachedException) {
        // Early abort once head + truncation flag are recorded.
    }
    val text = capped.head.readUtf8()
    return if (capped.truncated) "$text…[truncated]" else text
}

private class CaptureLimitReachedException : RuntimeException(null, null, false, false)

private class HeadCaptureSink(private val limit: Long) : okio.Sink {
    val head = Buffer()
    var truncated = false
        private set

    override fun write(source: Buffer, byteCount: Long) {
        val keep = minOf(byteCount, limit - head.size).coerceAtLeast(0L)
        if (keep > 0L) head.write(source, keep)
        if (byteCount > keep) {
            truncated = true
            source.skip(byteCount - keep)
            throw CaptureLimitReachedException()
        }
    }

    override fun flush() = Unit
    override fun timeout(): okio.Timeout = okio.Timeout.NONE
    override fun close() = Unit
}

private const val REDACTED = "██"

/**
 * Headers that can carry credential material (auth tokens, cookies, API keys,
 * signatures). Compared case-insensitively; anything matching is masked.
 */
internal val SENSITIVE_HEADER_NAMES = setOf(
    "authorization",
    "proxy-authorization",
    "www-authenticate",
    "proxy-authenticate",
    "cookie",
    "set-cookie",
    "x-api-key",
    "api-key",
    "x-goog-api-key",
    "anthropic-api-key",
    "x-auth-token",
    "x-access-token",
    "x-session-token",
    "x-device-token",
    "x-csrf-token",
    "x-xsrf-token",
    "private-token",
    "session-token",
)

/** Query parameters whose values may be credential material in a logged URL. */
internal val SENSITIVE_QUERY_PARAMS = setOf(
    "access_token",
    "ticket",
    "token",
    "key",
    "api_key",
    "apikey",
    "password",
    "secret",
    "signature",
    "sig",
    "auth",
)

internal fun okhttp3.Headers.toRedactedMap(): Map<String, String> {
    return names().associateWith { name ->
        if (name.lowercase() in SENSITIVE_HEADER_NAMES) {
            REDACTED
        } else {
            get(name) ?: ""
        }
    }
}

/**
 * Mask credential-looking query params in a logged URL. Non-URL input is
 * returned unchanged (fail-open for the display string only — secrets still
 * never appear because the mask runs before logging).
 */
internal fun redactLoggedUrl(url: String): String {
    val queryIndex = url.indexOf('?')
    if (queryIndex < 0) return url
    val base = url.substring(0, queryIndex)
    val rest = url.substring(queryIndex + 1)
    val fragmentIndex = rest.indexOf('#')
    val query = if (fragmentIndex >= 0) rest.substring(0, fragmentIndex) else rest
    val fragment = if (fragmentIndex >= 0) rest.substring(fragmentIndex) else ""
    val redacted = query.split('&').joinToString("&") { pair ->
        val name = pair.substringBefore('=')
        val decoded = runCatching { java.net.URLDecoder.decode(name, Charsets.UTF_8) }
            .getOrDefault(name)
        if (decoded.lowercase() in SENSITIVE_QUERY_PARAMS && pair.contains('=')) {
            "$name=$REDACTED"
        } else {
            pair
        }
    }
    return "$base?$redacted$fragment"
}

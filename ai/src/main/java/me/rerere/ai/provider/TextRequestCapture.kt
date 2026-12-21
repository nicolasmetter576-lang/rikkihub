package me.rerere.ai.provider

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToStream
import me.rerere.ai.util.ConcatenatedJsonObjects
import me.rerere.ai.util.SensitiveBodyLogTag
import me.rerere.ai.util.StreamingJsonRequestBody
import me.rerere.ai.util.json
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSink
import okio.ForwardingSink
import okio.Sink
import okio.Timeout
import okio.buffer
import java.util.concurrent.atomic.AtomicInteger

/** One provider invocation can result in several distinct POSTs (fallback, failover or redirect). */
class TextRequestCapture(
    private val model: String,
    private val attempt: Int,
    customBody: List<CustomBody>,
    private val record: (String, String, String, String, Boolean) -> Unit,
) {
    private val exchanges = AtomicInteger()
    private val protectedFields = customBody.mapNotNullTo(mutableSetOf()) { field ->
        field.key.takeIf { credentialKey(it) || field.value.hasCredential() }
    }
    private val redact = protectedFields.isNotEmpty()

    private class Tag(
        val capture: TextRequestCapture,
        val protocol: String,
        val projection: ((BufferedSink) -> Unit)?,
    )

    private fun event(kind: String, text: String, source: String, failed: Boolean = false) {
        runCatching { record(kind, model, text, source, failed) }
    }

    fun failed(reason: String) {
        event("error", reason, "API #$attempt.${exchanges.get()}", true)
    }

    fun completed(protocol: String) {
        event("request_complete", "response.completed", "$protocol #$attempt.${exchanges.get()}")
    }

    suspend fun webSocketFrame(frame: JsonObject, reused: Boolean) {
        val incremental = "previous_response_id" in frame
        val source = "Codex WebSocket #$attempt.${exchanges.incrementAndGet()}" +
            (if (reused) " · reused" else " · new") + (if (incremental) " · delta" else " · full") + " · 已脱敏"
        event("status", "response.create · queued", source)
        try {
            withContext(Dispatchers.Default) {
                val parts = Parts(source, codexProjection = true, incremental = incremental)
                parts.project { writeCodexProjection(frame, it) }
                parts.finish()
            }
        } catch (cancel: CancellationException) {
            event("error", "请求记录中断", source, true)
            throw cancel
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    fun writeCodexProjection(body: JsonObject, sink: BufferedSink) {
        val projected = JsonObject(body.mapValues { (key, value) ->
            if (key in protectedFields) hidden else when (key) {
                "input" -> if (value is JsonArray) JsonArray(value.map { it.codexItem() }) else value.recordText()
                "tools" -> if (value is JsonArray) JsonArray(value.map { it.codexTool() }) else hidden
                "reasoning" -> (value as? JsonObject)?.recordFields("effort", "summary", "context") ?: hidden
                "text" -> (value as? JsonObject)?.recordFields("verbosity") ?: hidden
                "model", "type", "stream", "store", "instructions", "tool_choice",
                "service_tier", "max_output_tokens", "parallel_tool_calls" -> value.recordText()
                else -> hidden
            }
        })
        json.encodeToStream(JsonElement.serializer(), projected, sink.outputStream())
    }

    /** Called only on explicitly tagged generation POSTs, after the regular request logger. */
    companion object : Interceptor {
        fun codexToolText(text: String): String {
            if ('\n' !in text || '{' !in text && '[' !in text) return text.projectToolText()
            // Responses joins MCP results with newlines. A single result can itself span many lines.
            return buildString {
                var start = 0
                while (start < text.length) {
                    var first = start
                    while (first < text.length && text[first] != '\n' && text[first].isWhitespace()) first++
                    val boundary = when (text.getOrNull(first)) {
                        '{', '[' -> ConcatenatedJsonObjects.findContainerEnd(text, first) ?: text.length
                        else -> first
                    }
                    val end = text.indexOf('\n', boundary).let { if (it < 0) text.length else it }
                    append(text.substring(start, end).projectToolText())
                    if (end < text.length) append('\n')
                    start = end + 1
                }
            }
        }

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val tag = request.tag(Tag::class.java) ?: return chain.proceed(request)
            val body = request.body
            if (request.method != "POST" || body == null) return chain.proceed(request)
            return tag.capture.exchange(chain, request, tag, body)
        }

        fun Request.Builder.captureTextRequest(
            capture: TextRequestCapture?,
            protocol: String,
            projection: ((BufferedSink) -> Unit)? = null,
        ): Request.Builder = apply {
            if (capture != null) {
                // The ordinary HTTP log runs first and only knows how to suppress an entire body.
                if (capture.redact || projection != null) tag(SensitiveBodyLogTag::class.java, SensitiveBodyLogTag)
                tag(Tag::class.java, Tag(capture, protocol, projection))
            }
        }
    }

    private fun exchange(chain: Interceptor.Chain, request: Request, tag: Tag, body: RequestBody): Response {
        val source = "${tag.protocol} POST #$attempt.${exchanges.incrementAndGet()}" +
            if (redact || tag.projection != null) " · 已脱敏" else ""
        var wroteBody = false
        val outgoing = runCatching {
            // Never try decoding unknown request types (in particular Connect-RPC
            // embeds authentication data in its binary payload).
            check(body is StreamingJsonRequestBody<*> || tag.projection != null)
            check(!body.isDuplex())
            check(redact || tag.projection != null || request.tag(SensitiveBodyLogTag::class.java) == null)
            val capture = Parts(
                source,
                codexProjection = tag.protocol == "Codex" || tag.protocol == "Responses" && tag.projection != null,
            )
            val observed = object : RequestBody() {
                override fun contentType() = body.contentType()
                override fun contentLength() = body.contentLength()
                override fun isOneShot() = body.isOneShot()

                override fun writeTo(sink: BufferedSink) {
                    if (tag.projection != null || redact) {
                        body.writeTo(sink)
                        capture.project {
                            if (tag.projection != null) tag.projection(it)
                            else writeRedacted((body as StreamingJsonRequestBody<*>).jsonPayload!!, it, protectedFields)
                        }
                    } else {
                        // Only the actual transport write is observed. Never replay a request
                        // body or retain the streaming JSON payload after its first chunk.
                        val tee = object : ForwardingSink(sink) {
                            override fun write(source: Buffer, byteCount: Long) {
                                capture.append(source, byteCount)
                                super.write(source, byteCount)
                            }
                        }.buffer()
                        body.writeTo(tee)
                        tee.emit()
                    }
                    wroteBody = true
                    capture.finish()
                }
            }
            request.newBuilder().post(observed).build()
        }.getOrElse {
            event("error", "未能记录请求正文", source, true)
            request
        }
        val response = try {
            chain.proceed(outgoing)
        } catch (failure: Throwable) {
            event("error", "POST · ${failure.javaClass.simpleName}", source, true)
            throw failure
        }
        if (!wroteBody && outgoing !== request) event("error", "未写入请求正文", source, true)
        // Codex can refresh a rejected credential. Its terminal error is recorded by the enclosing attempt.
        event("response_status", "HTTP ${response.code}", source, !response.isSuccessful && tag.protocol != "Codex")
        // OkHttp may reuse the last request body for a follow-up POST. Never let a
        // previous exchange's observer become its input, or run via the HTTP logger.
        if (outgoing === request || response.request.body !== outgoing.body) return response
        return response.newBuilder().request(response.request.newBuilder().post(body).build()).build()
    }

    private inner class Parts(
        private val source: String,
        private val codexProjection: Boolean,
        private val incremental: Boolean = false,
    ) : Sink {
        private val pending = Buffer()
        private var next = 1
        private var failed = false

        private inline fun observe(block: () -> Unit) {
            if (failed) return
            try {
                block()
            } catch (_: Throwable) {
                failed = true
                event("error", "请求正文记录不完整", source, true)
            }
        }

        fun project(write: (BufferedSink) -> Unit) = observe {
            val output = buffer()
            write(output)
            output.emit()
        }

        override fun write(source: Buffer, byteCount: Long) {
            append(source, byteCount)
            source.skip(byteCount)
        }

        fun append(source: Buffer, byteCount: Long) = observe {
            source.copyTo(pending, 0L, byteCount)
            while (pending.size > PART_BYTES) {
                var end = PART_BYTES
                while ((pending[end].toInt() and 0xc0) == 0x80) end--
                emitPart(end, last = false)
            }
        }

        fun finish() = observe { emitPart(pending.size, last = true) }

        private fun emitPart(length: Long, last: Boolean) {
            val text = pending.readByteArray(length).decodeToString(throwOnInvalidSequence = true)
            val suffix = when {
                next == 1 && last -> ""
                last -> " · $next/$next"
                else -> " · $next/…"
            }
            val kind = when {
                codexProjection && suffix.isNotEmpty() -> "request_part"
                incremental -> "request_delta"
                else -> "request"
            }
            event(kind, text, source + suffix)
            next++
        }

        override fun close() = Unit
        override fun flush() = Unit
        override fun timeout() = Timeout.NONE
    }
}

private const val PART_BYTES = 1024L * 1024

private val hidden = JsonPrimitive("[redacted]")
private val secretValue = Regex("""(?i)\bbearer\s+\S+|(?:sk-|AIza)[\w-]{12,}|data:[^\s,]{0,150};base64,""")
private val assignedField = Regex("""(?:^|[\s{(,;?&"'\\])([\w.-]{1,96})["'\\]*\s*[:=]""")
private val codexPrivateFields = setOf(
    "accountid", "chatgptaccountid", "codexaccount", "sessionid", "xsessionid", "threadid",
    "previousresponseid", "promptcachekey", "encryptedcontent",
    "filedata", "base64", "blob", "fileurl", "serverurl", "imageurl", "audiourl", "xamzsignature", "xgoogsignature",
)

private fun protectedCodexField(key: String): Boolean =
    credentialKey(key) || key.filter(Char::isLetterOrDigit).lowercase() in codexPrivateFields

private fun String.sensitiveValue(): Boolean =
    secretValue.containsMatchIn(this) || assignedField.findAll(this).any { protectedCodexField(it.groupValues[1]) }

private fun JsonElement.toolRecord(): JsonElement = when (this) {
    is JsonArray -> JsonArray(map { it.toolRecord() })
    is JsonObject -> {
        val media = "mimeType" in this || "mime_type" in this || (get("type") as? JsonPrimitive)?.content in mediaTypes
        JsonObject(mapValues { (key, value) ->
            when {
                protectedCodexField(key) || media && key == "data" -> hidden
                // CustomHeader and CustomBody carry the protected field name separately.
                key == "value" && (protectedName("name") || protectedName("key")) -> hidden
                else -> value.toolRecord()
            }
        })
    }
    // A file read or an MCP error can wrap another JSON document in a string.
    is JsonPrimitive -> recordText()
}

private val mediaTypes = setOf("audio", "image", "video", "input_image", "input_audio", "input_file")

private fun JsonObject.protectedName(key: String): Boolean =
    (get(key) as? JsonPrimitive)?.content?.let(::protectedCodexField) == true

private fun String.projectToolText(): String {
    val start = firstOrNull { !it.isWhitespace() }
    val original = if (start == '{' || start == '[') runCatching { json.parseToJsonElement(this) }.getOrNull() else null
    if (original == null) return if (sensitiveValue()) hidden.content else this
    val filtered = original.toolRecord()
    return if (filtered == original) this else filtered.toString()
}

private fun JsonElement.recordText(): JsonElement = when {
    this !is JsonPrimitive -> hidden
    !isString -> this
    else -> JsonPrimitive(TextRequestCapture.codexToolText(content))
}

private fun JsonObject.recordFields(vararg names: String) =
    JsonObject(filterKeys { it in names }.mapValues { it.value.recordText() })

// Only known textual parts are useful for the reader. In particular never copy opaque server items or URLs.
private fun JsonElement.codexContent(): JsonElement {
    if (this !is JsonArray) return recordText()
    return JsonArray(map { part ->
        if (part is JsonObject && part["type"] in textParts) part.recordFields("type", "text") else hidden
    })
}

private val textParts = setOf(JsonPrimitive("input_text"), JsonPrimitive("output_text"))
private val messageRoles = setOf(JsonPrimitive("user"), JsonPrimitive("assistant"), JsonPrimitive("developer"), JsonPrimitive("system"))

private fun JsonElement.codexItem(): JsonElement {
    if (this !is JsonObject) return hidden
    return when (get("type")) {
        null, JsonPrimitive("message") -> if (get("role") in messageRoles) JsonObject(
            recordFields("type", "role", "phase") + ("content" to (get("content")?.codexContent() ?: hidden))
        ) else hidden
        JsonPrimitive("reasoning") -> recordFields("type")
        JsonPrimitive("function_call") -> recordFields("type", "name", "arguments")
        JsonPrimitive("function_call_output") -> JsonObject(
            recordFields("type") + ("output" to (get("output")?.codexContent() ?: hidden))
        )
        else -> hidden
    }
}

private fun JsonElement.codexTool(): JsonElement {
    if (this !is JsonObject) return hidden
    return when (get("type")) {
        JsonPrimitive("function") -> JsonObject(recordFields("type", "name", "description", "strict") +
            ("parameters" to (get("parameters")?.toolRecord() ?: hidden)))
        JsonPrimitive("web_search"), JsonPrimitive("image_generation") -> recordFields("type")
        else -> hidden
    }
}

private val credentialNames = setOf(
    "key", "auth", "authentication", "bearer", "basicauth", "cookie", "cookies", "headers", "credential",
    "credentials", "serviceaccount", "passphrase", "password", "accesskey", "secretkey", "secretaccesskey",
    "accesskeyid", "keysecret", "clientassertion", "oauth", "xauth", "sessionkey", "privatekeyid",
    "tokenkey", "apikeys", "authorizationcode", "signaturekey", "sessioncredential", "accesstokenkey",
    "ticket", "sig", "signature",
)

private fun credentialKey(key: String): Boolean {
    val name = key.filter(Char::isLetterOrDigit).lowercase()
    return name in credentialNames || name.endsWith("apikey") || name.endsWith("privatekey") ||
        name.endsWith("token") || name.endsWith("secret") || name.endsWith("authorization") ||
        name.endsWith("password") || name.endsWith("cookie")
}

private fun JsonElement.hasCredential(): Boolean = when (this) {
    is JsonObject -> any { (key, value) -> credentialKey(key) || value.hasCredential() }
    is JsonArray -> any { it.hasCredential() }
    is JsonPrimitive -> false
}

private fun JsonElement.redacted(fields: Set<String>? = null): JsonElement = when (this) {
    is JsonObject -> JsonObject(mapValues { (key, value) ->
        when {
            // Keep unrelated protocol fields such as a Claude thinking block's signature intact.
            fields != null && key !in fields -> value
            credentialKey(key) -> JsonPrimitive("[redacted]")
            else -> value.redacted()
        }
    })
    is JsonArray -> JsonArray(map { it.redacted() })
    is JsonPrimitive -> this
}

@OptIn(ExperimentalSerializationApi::class)
internal fun writeRedacted(payload: JsonObject, sink: BufferedSink, fields: Set<String>? = null) {
    json.encodeToStream(JsonElement.serializer(), payload.redacted(fields), sink.outputStream())
}

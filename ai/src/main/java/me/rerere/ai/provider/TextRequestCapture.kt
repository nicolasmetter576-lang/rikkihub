package me.rerere.ai.provider

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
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
        val IMAGE_GENERATION_CALL_SAFE_FIELDS = setOf(
            "type",
            "status",
            "output_format",
            "size",
            "quality",
            "background",
            "action",
        )

        /**
         * 识别字符串中的纯 JSON 或带普通文字前缀/后缀的内嵌 JSON 片段并做递归脱敏，
         * 保留普通正文与普通非媒体函数 result 的完整可读性。
         */
        fun redactEmbeddedJsonText(
            text: String,
            redactElement: (JsonElement) -> JsonElement,
            redactPlainText: (String) -> String,
        ): String {
            if ('{' !in text && '[' !in text) return redactPlainText(text)
            val firstNonBlank = text.firstOrNull { !it.isWhitespace() }
            if (firstNonBlank == '{' || firstNonBlank == '[') {
                val whole = runCatching { json.parseToJsonElement(text) }.getOrNull()
                if (whole != null) {
                    val filtered = redactElement(whole)
                    return if (filtered == whole) text else filtered.toString()
                }
            }
            val lastClose = maxOf(text.lastIndexOf('}'), text.lastIndexOf(']'))
            if (lastClose <= 0) return redactPlainText(text)
            val out = StringBuilder(text.length)
            var cursor = 0
            var scan = 0
            var attempts = 0
            while (scan < lastClose && attempts < 128) {
                val nextObj = text.indexOf('{', scan)
                val nextArr = text.indexOf('[', scan)
                val pos = when {
                    nextObj < 0 -> nextArr
                    nextArr < 0 -> nextObj
                    else -> minOf(nextObj, nextArr)
                }
                if (pos < 0 || pos >= lastClose) break
                val ch = text[pos]
                // 快速预检：合法 JSON 对象 `{` 后首个非空白字符必为 `"` 或 `}`；
                // 跳过代码/日志里的普通花括号避免无谓扫描。
                if (ch == '{') {
                    var peek = pos + 1
                    while (peek < text.length && text[peek].isWhitespace()) peek++
                    val nextChar = text.getOrNull(peek)
                    if (nextChar != '"' && nextChar != '}') {
                        scan = pos + 1
                        continue
                    }
                }
                attempts++
                val end = ConcatenatedJsonObjects.findContainerEnd(text, pos)
                if (end != null && end > pos) {
                    val candidate = text.substring(pos, end + 1)
                    val parsed = runCatching { json.parseToJsonElement(candidate) }.getOrNull()
                    if (parsed != null) {
                        if (pos > cursor) out.append(redactPlainText(text.substring(cursor, pos)))
                        val filtered = redactElement(parsed)
                        out.append(if (filtered == parsed) candidate else filtered.toString())
                        cursor = end + 1
                        scan = cursor
                        continue
                    }
                }
                scan = pos + 1
            }
            if (cursor == 0) return redactPlainText(text)
            if (cursor < text.length) out.append(redactPlainText(text.substring(cursor)))
            return out.toString()
        }

        fun codexToolText(text: String): String =
            redactEmbeddedJsonText(
                text = text,
                redactElement = { it.toolRecord() },
                redactPlainText = { segment -> if (segment.sensitiveValue()) hidden.content else segment },
            )

        fun sanitizeErrorText(raw: String, maxLength: Int = 360): String =
            redactEmbeddedJsonText(
                text = raw,
                redactElement = { it.errorRecord() },
                redactPlainText = ::redactErrorPlainText,
            ).trim().take(maxLength)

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
    "partialimageb64", "b64json", "revisedprompt", "inputimagemask",
)

private fun protectedCodexField(key: String): Boolean =
    credentialKey(key) || key.filter(Char::isLetterOrDigit).lowercase() in codexPrivateFields

private const val MAX_ERROR_PLAIN_TEXT_SCAN_LENGTH = 16_384

private val errorDataUrlRegex = Regex("""(?i)data:[^\s,;"'}\]]{0,150};base64,[A-Za-z0-9+/=_-]*""")
private val errorRawBase64Regex = Regex(
    """(?<![A-Za-z0-9+/_-])(?:[A-Za-z0-9+/]{80,}+|[A-Za-z0-9_-]{80,}+)={0,2}(?![A-Za-z0-9+/_=-])"""
)
private val errorCredentialRegex = Regex(
    """(?i)\bbearer\s+\S+|(?:sk-|AIza)[\w-]{12,}|(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]{1,64}+@[A-Za-z0-9.-]{1,253}\.[A-Za-z]{2,24}\b"""
)
private val errorSensitiveQuotedAssignmentRegex = Regex(
    """(?i)\b(revised[_-]?prompt|chatgpt[_-]?account[_-]?id|account[_-]?id|codex[_-]?account|user[_-]?id|org[_-]?id|organization[_-]?id|workspace[_-]?id|email|b64[_-]?json|partial[_-]?image[_-]?b64|input[_-]?image[_-]?mask|encrypted[_-]?content|session[_-]?id|x[_-]?session[_-]?id|thread[_-]?id|previous[_-]?response[_-]?id|prompt[_-]?cache[_-]?key|access[_-]?token|refresh[_-]?token|id[_-]?token|api[_-]?key|authorization|cookie|password|secret)\b(\s*[:=]\s*)(?:"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*')"""
)
private val errorSensitivePromptUnquotedAssignmentRegex = Regex(
    """(?i)\b(revised[_-]?prompt)\b(\s*[:=]\s*)([^,;}\]\r\n]+)"""
)
private val errorSensitiveUnquotedAssignmentRegex = Regex(
    """(?i)\b(chatgpt[_-]?account[_-]?id|account[_-]?id|codex[_-]?account|user[_-]?id|org[_-]?id|organization[_-]?id|workspace[_-]?id|email|b64[_-]?json|partial[_-]?image[_-]?b64|input[_-]?image[_-]?mask|encrypted[_-]?content|session[_-]?id|x[_-]?session[_-]?id|thread[_-]?id|previous[_-]?response[_-]?id|prompt[_-]?cache[_-]?key|access[_-]?token|refresh[_-]?token|id[_-]?token|api[_-]?key|authorization|cookie|password|secret)\b(\s*[:=]\s*)([^\s,;}\]"]+)"""
)
private val errorExtraSensitiveKeys = setOf(
    "userid",
    "email",
    "inlinedata",
    "orgid",
    "organizationid",
    "workspaceid",
)

private fun isSensitiveErrorKey(key: String): Boolean {
    val normalized = key.filter(Char::isLetterOrDigit).lowercase()
    return protectedCodexField(key) || normalized in errorExtraSensitiveKeys
}

private fun redactErrorPlainText(segment: String): String {
    val bounded = if (segment.length > MAX_ERROR_PLAIN_TEXT_SCAN_LENGTH) {
        segment.take(MAX_ERROR_PLAIN_TEXT_SCAN_LENGTH)
    } else {
        segment
    }
    return bounded
        .replace(errorDataUrlRegex, "[redacted-media]")
        .replace(errorRawBase64Regex, "[redacted-base64]")
        .replace(errorSensitiveQuotedAssignmentRegex, "$1$2\"[redacted]\"")
        .replace(errorSensitivePromptUnquotedAssignmentRegex, "$1$2[redacted]")
        .replace(errorSensitiveUnquotedAssignmentRegex, "$1$2[redacted]")
        .replace(errorCredentialRegex, "[redacted]")
}

private fun JsonElement.errorRecord(depth: Int = 0): JsonElement = when (this) {
    is JsonArray -> if (depth >= 8) hidden else JsonArray(map { it.errorRecord(depth + 1) })
    is JsonObject -> if (depth >= 8) hidden else {
        val itemType = (get("type") as? JsonPrimitive)?.contentOrNull
        if (itemType == "image_generation_call") {
            JsonObject(
                filterKeys { it in TextRequestCapture.IMAGE_GENERATION_CALL_SAFE_FIELDS }
                    .mapValues { (_, value) -> value.errorRecord(depth + 1) }
            )
        } else {
            val media = "mimeType" in this || "mime_type" in this || itemType in mediaTypes
            JsonObject(mapValues { (key, value) ->
                when {
                    isSensitiveErrorKey(key) ||
                        (media && (key == "data" || key == "mask" || key == "result" || key == "id")) -> hidden
                    key == "value" && (protectedName("name") || protectedName("key")) -> hidden
                    else -> value.errorRecord(depth + 1)
                }
            })
        }
    }
    is JsonPrimitive -> if (isString) {
        val next = if (depth < 6 && ('{' in content || '[' in content)) {
            TextRequestCapture.redactEmbeddedJsonText(
                text = content,
                redactElement = { it.errorRecord(depth + 1) },
                redactPlainText = ::redactErrorPlainText,
            )
        } else {
            redactErrorPlainText(content)
        }
        JsonPrimitive(next)
    } else {
        this
    }
}

private fun String.sensitiveValue(): Boolean =
    secretValue.containsMatchIn(this) || assignedField.findAll(this).any { protectedCodexField(it.groupValues[1]) }

private fun JsonElement.toolRecord(): JsonElement = when (this) {
    is JsonArray -> JsonArray(map { it.toolRecord() })
    is JsonObject -> {
        val itemType = (get("type") as? JsonPrimitive)?.content
        if (itemType == "image_generation_call") {
            JsonObject(
                filterKeys { it in TextRequestCapture.IMAGE_GENERATION_CALL_SAFE_FIELDS }
                    .mapValues { (_, value) -> value.toolRecord() }
            )
        } else {
            val media = "mimeType" in this || "mime_type" in this || itemType in mediaTypes
            JsonObject(mapValues { (key, value) ->
                when {
                    protectedCodexField(key) ||
                        (media && (key == "data" || key == "mask")) -> hidden
                    // CustomHeader and CustomBody carry the protected field name separately.
                    key == "value" && (protectedName("name") || protectedName("key")) -> hidden
                    else -> value.toolRecord()
                }
            })
        }
    }
    // A file read or an MCP error can wrap another JSON document in a string.
    is JsonPrimitive -> recordText()
}

private val mediaTypes = setOf("audio", "image", "video", "input_image", "input_audio", "input_file", "image_generation_call")

private fun JsonObject.protectedName(key: String): Boolean =
    (get(key) as? JsonPrimitive)?.content?.let(::protectedCodexField) == true

private fun JsonElement.recordText(): JsonElement = when {
    this !is JsonPrimitive -> hidden
    !isString -> this
    else -> JsonPrimitive(TextRequestCapture.codexToolText(content))
}

private fun JsonObject.recordFields(vararg names: String) =
    JsonObject(filterKeys { it in names }.mapValues { it.value.recordText() })

// Only known textual parts and redacted media placeholders are useful for the reader.
private fun JsonElement.codexContent(): JsonElement {
    if (this !is JsonArray) return recordText()
    return JsonArray(map { part ->
        if (part is JsonObject) {
            when (part["type"]) {
                in textParts -> part.recordFields("type", "text")
                JsonPrimitive("input_image") -> part.recordFields("type")
                else -> hidden
            }
        } else hidden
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

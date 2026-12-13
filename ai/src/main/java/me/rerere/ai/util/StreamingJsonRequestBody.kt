package me.rerere.ai.util

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToStream
import me.rerere.ai.ui.StreamChunk
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.OutputStream
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicReference

private val JSON_MEDIA_TYPE: MediaType = "application/json".toMediaType()
internal const val DEFAULT_EARLY_RELEASE_MIN_BYTES: Long = 64L * 1024L

// The JVM JSON writer copies each quoted value into one char array, even on a counting pass.
private fun JsonObject.directAsciiPaths(): IdentityHashMap<JsonElement, Boolean>? {
    var paths: IdentityHashMap<JsonElement, Boolean>? = null
    fun visit(value: JsonElement, depth: Int): Boolean {
        // Deeper custom payloads stay on the original serializer.
        if (depth > 64) return false
        var selected = false
        when (value) {
            is JsonObject -> for (child in value.values) if (visit(child, depth + 1)) selected = true
            is JsonArray -> for (child in value) if (visit(child, depth + 1)) selected = true
            is JsonPrimitive -> selected = value.isString && value.content.length >= 64 * 1024 &&
                value.content.all { it in ' '..'~' && it != '"' && it != '\\' }
        }
        if (selected) {
            val index = paths ?: IdentityHashMap<JsonElement, Boolean>().also { paths = it }
            index[value] = true
        }
        return selected
    }
    visit(this, 0)
    return paths
}

/**
 * Streams a serializable payload into OkHttp's [BufferedSink] with an exact [contentLength].
 * A large payload and its write plan can be released once written to the transport and
 * the first [StreamChunk] commits.
 */
@OptIn(ExperimentalSerializationApi::class)
class StreamingJsonRequestBody<T : Any>(
    private val json: Json,
    private val serializer: SerializationStrategy<T>,
    payload: T,
    private val mediaType: MediaType = JSON_MEDIA_TYPE,
    private val earlyReleaseMinBytes: Long = DEFAULT_EARLY_RELEASE_MIN_BYTES,
) : RequestBody() {
    private class Payload<T>(val value: T, val direct: IdentityHashMap<JsonElement, Boolean>?)

    private val payloadRef = AtomicReference<Payload<T>?>(
        Payload(
            payload,
            if (payload is JsonObject && serializer === JsonObject.serializer() && !json.configuration.prettyPrint) {
                payload.directAsciiPaths()
            } else null,
        )
    )
    internal val jsonPayload: JsonObject? get() = payloadRef.get()?.value as? JsonObject
    @Volatile
    private var cachedLength: Long = -1L
    @Volatile
    private var writtenOnce: Boolean = false
    @Volatile
    private var releaseEvaluated: Boolean = false

    fun releasePayload() {
        if (releaseEvaluated) return
        if (!writtenOnce) return
        releaseEvaluated = true
        if (contentLength() >= earlyReleaseMinBytes) {
            payloadRef.set(null)
        }
    }

    internal fun isReleasedForTest(): Boolean = payloadRef.get() == null

    override fun contentType(): MediaType = mediaType

    override fun contentLength(): Long {
        val known = cachedLength
        if (known >= 0L) return known
        val current = payloadRef.get()
            ?: throw IllegalStateException("RequestBody payload already released after stream commit")
        val counter = ByteCountingOutputStream()
        writePayload(current, counter) { counter.count += it.length }
        cachedLength = counter.count
        return counter.count
    }

    override fun writeTo(sink: BufferedSink) {
        val current = payloadRef.get()
            ?: throw IllegalStateException("RequestBody payload already released after stream commit")
        writePayload(current, sink.outputStream()) { text ->
            // Okio appends a whole writeUtf8 range to its buffer before emitting segments.
            var start = 0
            while (start < text.length) {
                val end = start + minOf(8192, text.length - start)
                sink.writeUtf8(text, start, end)
                start = end
            }
        }
        writtenOnce = true
    }

    private fun writePayload(payload: Payload<T>, out: OutputStream, writeAscii: (String) -> Unit) {
        val paths = payload.direct ?: return json.encodeToStream(serializer, payload.value, out)
        fun emit(value: JsonElement) {
            if (value !in paths) return json.encodeToStream(JsonElement.serializer(), value, out)
            when (value) {
                is JsonObject -> {
                    out.write('{'.code)
                    var first = true
                    for ((key, child) in value) {
                        if (!first) out.write(','.code)
                        first = false
                        json.encodeToStream(String.serializer(), key, out)
                        out.write(':'.code)
                        emit(child)
                    }
                    out.write('}'.code)
                }
                is JsonArray -> {
                    out.write('['.code)
                    value.forEachIndexed { i, child ->
                        if (i > 0) out.write(','.code)
                        emit(child)
                    }
                    out.write(']'.code)
                }
                is JsonPrimitive -> {
                    out.write('"'.code)
                    // This path only contains printable ASCII with no JSON escape characters.
                    writeAscii(value.content)
                    out.write('"'.code)
                }
            }
        }
        emit(payload.value as JsonObject)
    }

    private class ByteCountingOutputStream : OutputStream() {
        var count: Long = 0L
        override fun write(b: Int) {
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            count += len
        }
    }
}

fun Json.streamingJsonObjectBody(
    value: JsonObject,
    earlyReleaseMinBytes: Long = DEFAULT_EARLY_RELEASE_MIN_BYTES,
): StreamingJsonRequestBody<JsonObject> =
    StreamingJsonRequestBody(this, JsonObject.serializer(), value, earlyReleaseMinBytes = earlyReleaseMinBytes)

fun Flow<StreamChunk>.releaseOnFirstChunk(body: StreamingJsonRequestBody<*>): Flow<StreamChunk> =
    onEach { body.releasePayload() }

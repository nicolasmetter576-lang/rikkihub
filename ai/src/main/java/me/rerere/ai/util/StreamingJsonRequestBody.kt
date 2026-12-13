package me.rerere.ai.util

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToStream
import me.rerere.ai.ui.StreamChunk
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicReference

private val JSON_MEDIA_TYPE: MediaType = "application/json".toMediaType()
internal const val DEFAULT_EARLY_RELEASE_MIN_BYTES: Long = 64L * 1024L

/**
 * Streams a serializable payload directly into OkHttp's [BufferedSink] with an exact
 * zero-allocation [contentLength], avoiding multi-MB intermediate UTF-16 [String] and
 * [ByteArray] copies while allowing early payload release for large payloads once
 * written to the transport and the first [StreamChunk] commits.
 */
@OptIn(ExperimentalSerializationApi::class)
class StreamingJsonRequestBody<T : Any>(
    private val json: Json,
    private val serializer: SerializationStrategy<T>,
    payload: T,
    private val mediaType: MediaType = JSON_MEDIA_TYPE,
    private val earlyReleaseMinBytes: Long = DEFAULT_EARLY_RELEASE_MIN_BYTES,
) : RequestBody() {
    private val payloadRef = AtomicReference<T?>(payload)
    internal val jsonPayload: JsonObject? get() = payloadRef.get() as? JsonObject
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
        json.encodeToStream(serializer, current, counter)
        cachedLength = counter.count
        return counter.count
    }

    override fun writeTo(sink: BufferedSink) {
        val current = payloadRef.get()
            ?: throw IllegalStateException("RequestBody payload already released after stream commit")
        json.encodeToStream(serializer, current, sink.outputStream())
        writtenOnce = true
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

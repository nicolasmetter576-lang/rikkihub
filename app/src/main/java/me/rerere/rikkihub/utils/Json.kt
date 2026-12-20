package me.rerere.rikkihub.utils

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.encodeToStream
import kotlinx.serialization.SerializationStrategy
import okio.Buffer
import kotlinx.serialization.json.JsonPrimitive

val JsonInstant by lazy {
    Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
}

// A single growing UTF-16 writer can require several times the size of a
// user's preset. Keep the wire format identical and accumulate segmented UTF-8.
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
internal fun <T> Json.encodeBuffered(serializer: SerializationStrategy<T>, value: T): String {
    val buffer = Buffer()
    encodeToStream(serializer, value, buffer.outputStream())
    return buffer.readUtf8()
}

val JsonInstantPretty by lazy {
    Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }
}

val JsonElement.jsonPrimitiveOrNull: JsonPrimitive?
    get() = this as? JsonPrimitive

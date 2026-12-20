package me.rerere.tavern.core

import java.io.OutputStream
import java.io.Writer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

fun JsonElement.writeTavernJson(output: OutputStream) {
    val writer = output.bufferedWriter()
    writer.writeElement(this)
    writer.flush()
}

private fun Writer.writeElement(value: JsonElement) {
    when (value) {
        is JsonObject -> {
            write("{")
            value.entries.forEachIndexed { index, (key, item) ->
                if (index > 0) write(",")
                writeElement(JsonPrimitive(key))
                write(":")
                writeElement(item)
            }
            write("}")
        }
        is JsonArray -> {
            write("[")
            value.forEachIndexed { index, item ->
                if (index > 0) write(",")
                writeElement(item)
            }
            write("]")
        }
        is JsonPrimitive -> {
            val text = value.content
            if (!value.isString || text.length <= DEFAULT_BUFFER_SIZE) {
                write(value.toString())
                return
            }
            // The stream encoder otherwise allocates a char array as long as
            // the largest script. Let the same JSON codec escape small slices.
            write("\"")
            var start = 0
            while (start < text.length) {
                var end = start + minOf(text.length - start, DEFAULT_BUFFER_SIZE)
                if (end < text.length && text[end - 1].isHighSurrogate()) end--
                val slice = JsonPrimitive(text.substring(start, end)).toString()
                write(slice, 1, slice.length - 2)
                start = end
            }
            write("\"")
        }
    }
}

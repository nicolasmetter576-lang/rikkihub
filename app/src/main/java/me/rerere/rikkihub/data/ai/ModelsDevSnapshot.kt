package me.rerere.rikkihub.data.ai

import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import me.rerere.ai.registry.ModelsDevCatalog
import java.io.InputStream
import java.io.InputStreamReader
import java.io.StringWriter
import java.math.BigDecimal
import java.math.RoundingMode

internal object ModelsDevSnapshot {
    const val MIN_ENTRIES = 1000
    private const val MAX_ENTRIES = 100_000
    private const val IMAGE_INPUT = 1
    private const val IMAGE_OUTPUT = 2
    private const val TOOL_CALL = 4
    private const val REASONING = 8

    // Keep provider priority and voting rules in sync with scripts/models-dev/update.py.
    private val officialProviders = setOf(
        "anthropic", "openai", "google", "deepseek", "xai", "mistral", "moonshotai", "zhipuai",
        "alibaba", "minimax", "cohere",
    )

    fun convert(input: InputStream): String {
        val votes = sortedMapOf<String, Votes>()
        JsonReader(InputStreamReader(input, Charsets.UTF_8.newDecoder())).use { reader ->
            reader.fields { provider ->
                val official = provider in officialProviders
                reader.fields { field ->
                    if (field == "models") {
                        reader.fields { id -> reader.readModel(id, official, votes) }
                    } else reader.skipValue()
                }
            }
            require(reader.peek() == JsonToken.END_DOCUMENT)
        }
        require(votes.size >= MIN_ENTRIES) { "Incomplete models.dev catalog" }
        val result = StringWriter()
        JsonWriter(result).use { writer ->
            writer.beginObject()
            writer.name("version").value(ModelsDevCatalog.FORMAT_VERSION.toLong())
            writer.name("source").value("https://models.dev/api.json")
            writer.name("entries").beginObject()
            for ((id, entry) in votes) {
                writer.name(id)
                entry.writeTo(writer)
            }
            writer.endObject()
            writer.endObject()
        }
        return result.toString()
    }

    private inline fun <T> JsonReader.readIf(token: JsonToken, read: () -> T): T? {
        if (peek() == token) return read()
        skipValue()
        return null
    }

    private inline fun JsonReader.fields(consume: (String) -> Unit) {
        readIf(JsonToken.BEGIN_OBJECT) {
            beginObject()
            while (hasNext()) consume(nextName())
            endObject()
        }
    }

    private fun JsonReader.readModel(id: String, official: Boolean, votes: MutableMap<String, Votes>) {
        if (peek() != JsonToken.BEGIN_OBJECT) {
            skipValue()
            return
        }
        var canonical: String? = null
        var flags = 0
        var context: Int? = null
        var price: Price? = null
        fields { field ->
            when (field) {
                "canonical_model_id" -> canonical = readIf(JsonToken.STRING) { nextString() }
                "modalities" -> fields { direction ->
                    when (direction) {
                        "input" -> if (includesImage()) flags = flags or IMAGE_INPUT
                        "output" -> if (includesImage()) flags = flags or IMAGE_OUTPUT
                        else -> skipValue()
                    }
                }
                "tool_call" -> if (readIf(JsonToken.BOOLEAN) { nextBoolean() } == true) flags = flags or TOOL_CALL
                "reasoning" -> if (readIf(JsonToken.BOOLEAN) { nextBoolean() } == true) flags = flags or REASONING
                "limit" -> fields { key ->
                    if (key == "context") {
                        context = readIf(JsonToken.NUMBER) { nextString().toIntOrNull()?.takeIf { it > 0 } }
                    } else skipValue()
                }
                "cost" -> price = readPrice()
                else -> skipValue()
            }
        }
        val aliases = buildSet {
            for (raw in listOfNotNull(id, canonical)) {
                val full = raw.trim().lowercase()
                add(full)
                add(full.substringAfterLast('/'))
            }
            remove("")
        }
        for (key in aliases) {
            votes.getOrPut(key) {
                require(votes.size < MAX_ENTRIES) { "Oversized models.dev catalog" }
                Votes()
            }.add(flags, context, price, official)
        }
    }

    private fun JsonReader.includesImage(): Boolean = readIf(JsonToken.BEGIN_ARRAY) {
        beginArray()
        var image = false
        while (hasNext()) {
            if (readIf(JsonToken.STRING) { nextString() } == "image") image = true
        }
        endArray()
        image
    } == true

    private data class Price(val input: BigDecimal, val output: BigDecimal, val cache: BigDecimal?)

    private fun JsonReader.readPrice(): Price? {
        fun amount(): BigDecimal? = readIf(JsonToken.NUMBER) {
            val value = nextString().toDoubleOrNull()?.takeIf { it in 0.0..1_000_000.0 } ?: return@readIf null
            // Python round(float, 6) uses the exact binary value, including at half-way boundaries.
            val rounded = BigDecimal(value).setScale(6, RoundingMode.HALF_EVEN).stripTrailingZeros()
            if (rounded.scale() < 0) rounded.setScale(0) else rounded
        }

        var input: BigDecimal? = null
        var output: BigDecimal? = null
        var cache: BigDecimal? = null
        fields { field ->
            when (field) {
                "input" -> input = amount()
                "output" -> output = amount()
                "cache_read" -> cache = amount()
                else -> skipValue()
            }
        }
        return Price(input ?: return null, output ?: return null, cache)
    }

    private class Votes {
        private var total = 0
        private val counts = IntArray(4)
        private val contexts = mutableMapOf<Int, Int>()
        private val prices = mutableMapOf<Price, Int>()
        private var hasOfficialPrice = false

        fun add(flags: Int, context: Int?, price: Price?, official: Boolean) {
            total++
            for (bit in counts.indices) {
                if (flags and (1 shl bit) != 0) counts[bit]++
            }
            if (context != null) contexts[context] = (contexts[context] ?: 0) + 1
            if (price == null || (hasOfficialPrice && !official)) return
            if (official && !hasOfficialPrice) {
                prices.clear()
                hasOfficialPrice = true
            }
            prices[price] = (prices[price] ?: 0) + 1
        }

        fun writeTo(writer: JsonWriter) {
            var flags = 0
            for (bit in counts.indices) {
                if (counts[bit] * 2 >= total) flags = flags or (1 shl bit)
            }
            val context = contexts.maxWithOrNull(compareBy({ it.value }, { it.key }))?.key ?: 0
            val price = prices.maxWithOrNull(compareBy({ it.value }, { it.key.input }, { it.key.output }))?.key
            writer.beginArray().value(flags.toLong()).value(context.toLong())
            if (price != null) {
                writer.value(price.input).value(price.output)
                if (price.cache == null) writer.nullValue() else writer.value(price.cache)
            }
            writer.endArray()
        }
    }
}

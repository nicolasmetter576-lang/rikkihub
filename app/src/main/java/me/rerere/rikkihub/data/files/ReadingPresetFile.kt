package me.rerere.rikkihub.data.files

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.double
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.encodeToStream
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.rikkihub.ui.theme.ReadingPicture
import me.rerere.rikkihub.ui.theme.ReadingPreset
import me.rerere.rikkihub.ui.theme.ReadingStyle
import java.io.File
import java.io.OutputStream
import java.util.Base64
import kotlin.math.roundToInt

private val rgb = Regex("#[a-fA-F0-9]{6}")

internal fun ReadingPreset.isValidReadingPreset(): Boolean {
    if (style.name.isBlank() || style.name.length > 32 ||
        !rgb.matches(style.bg) || !rgb.matches(style.ink) ||
        listOfNotNull(style.quote, style.link, style.select, style.caret).any { !rgb.matches(it) } ||
        style.grain !in setOf("book", "cotton") || style.strength !in 0..100 || style.level !in 40..100
    ) return false
    val image = composition ?: return true
    return with(image) {
        (asset == null || ReadingFiles.assetName.matches(asset)) &&
            fit in setOf("cover", "contain", "tile") && x in 0f..1f && y in 0f..1f &&
            scale in (if (fit == "cover") 1f else .4f)..(if (fit == "contain") 1f else 3f) &&
            opacity in 0..100 && blur in 0..20 && lightness in -100..100
    }
}

internal object ReadingPresetFile {
    private const val FORMAT = "rikkihub.reading-style"
    const val MAX_BYTES = 16 * 1024 * 1024
    private val json = Json { encodeDefaults = true }

    @OptIn(ExperimentalSerializationApi::class)
    fun write(preset: ReadingPreset, image: ReadingShareImage?, open: () -> OutputStream) {
        require(preset.isValidReadingPreset())
        val prefix = "data:image/webp;base64,"
        val fields = buildJsonObject {
            put("format", FORMAT)
            put("version", 1)
            put("style", json.encodeToJsonElement(preset.style))
            (image?.picture ?: preset.composition)?.let { composition ->
                put("composition", JsonObject(json.encodeToJsonElement(composition).jsonObject - "asset"))
            }
            if (image != null) put("picture", prefix)
        }
        val document = if (image == null) fields else {
            val length = (image.encoded.size + 2) / 3 * 4
            require(length + json.encodeToString(fields).encodeToByteArray().size <= MAX_BYTES)
            val data = prefix + Base64.getEncoder().encodeToString(image.encoded)
            JsonObject(fields + ("picture" to JsonPrimitive(data)))
        }
        open().use { json.encodeToStream(document, it) }
    }

    private fun JsonObject.text(key: String): String {
        val value = getValue(key).jsonPrimitive
        require(value.isString)
        return value.content
    }

    private fun JsonObject.color(key: String): String? =
        if (this[key] == null || this[key] == JsonNull) null else text(key).uppercase()

    private fun JsonObject.scalar(key: String): JsonPrimitive =
        getValue(key).jsonPrimitive.also { require(!it.isString) }

    private fun JsonObject.number(key: String, min: Double, max: Double): Double =
        scalar(key).double.also { require(it in min..max) }

    @OptIn(ExperimentalSerializationApi::class)
    suspend fun read(file: File, importImage: suspend (String) -> String): ReadingPreset {
        val document = file.inputStream().use { json.decodeFromStream<JsonObject>(it) }
        require(document.text("format") == FORMAT && document.scalar("version").double == 1.0)
        val style = with(document.getValue("style").jsonObject) {
            ReadingStyle(
                name = text("name").trim(),
                bg = text("bg").uppercase(),
                ink = text("ink").uppercase(),
                quote = color("quote"),
                link = color("link"),
                select = color("select"),
                caret = color("caret"),
                level = number("level", 40.0, 100.0).roundToInt(),
                grain = text("grain"),
                paper = scalar("paper").boolean,
                strength = number("strength", 0.0, 100.0).roundToInt(),
                guard = scalar("guard").boolean,
            )
        }
        val composition = document["composition"]?.takeUnless { it == JsonNull }?.jsonObject?.run {
            require("asset" !in this)
            val fit = text("fit")
            ReadingPicture(
                visible = scalar("visible").boolean,
                fit = fit,
                x = number("x", 0.0, 1.0).toFloat(),
                y = number("y", 0.0, 1.0).toFloat(),
                scale = number("scale", if (fit == "cover") 1.0 else .4, if (fit == "contain") 1.0 else 3.0).toFloat(),
                lightness = number("lightness", -100.0, 100.0).roundToInt(),
                opacity = number("opacity", 0.0, 100.0).roundToInt(),
                blur = number("blur", 0.0, 20.0).roundToInt(),
            )
        }
        val preset = ReadingPreset(style, composition)
        require(preset.isValidReadingPreset())
        if (document["picture"] == null || document["picture"] == JsonNull) return preset
        requireNotNull(composition)
        val data = document.text("picture")
        val mime = when (data.substringBefore(',')) {
            "data:image/jpeg;base64" -> "image/jpeg"
            "data:image/png;base64" -> "image/png"
            "data:image/webp;base64" -> "image/webp"
            else -> throw IllegalArgumentException()
        }
        // Decode in complete quartets without copying the full data URL into another large string and byte array.
        val decoder = Base64.getDecoder()
        file.outputStream().use { output ->
            var start = data.indexOf(',') + 1
            while (start < data.length) {
                val end = minOf(start + 64 * 1024, data.length)
                require(end == data.length || data[end - 1] != '=')
                output.write(decoder.decode(data.substring(start, end)))
                start = end
            }
        }
        return preset.copy(composition = composition.copy(asset = importImage(mime)))
    }
}

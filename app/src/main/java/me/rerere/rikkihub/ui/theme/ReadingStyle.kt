package me.rerere.rikkihub.ui.theme

import androidx.annotation.StringRes
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.files.isValidReadingPreset

@Serializable
data class ReadingStyle(
    val name: String,
    val bg: String,
    val ink: String,
    val quote: String? = null,
    val link: String? = null,
    val select: String? = null,
    val caret: String? = null,
    val level: Int = 100,
    val grain: String = "book",
    val paper: Boolean = false,
    val strength: Int = 32,
    val guard: Boolean = true,
)

@Serializable
data class ReadingPicture(
    val asset: String? = null,
    val visible: Boolean = true,
    val fit: String = "cover",
    val x: Float = .5f,
    val y: Float = .5f,
    val scale: Float = 1f,
    val lightness: Int = 0,
    val opacity: Int = 12,
    val blur: Int = 0,
)

@Serializable
data class ReadingPreset(
    val style: ReadingStyle,
    val composition: ReadingPicture? = null,
)

@Serializable
enum class ReadingScene(@StringRes val title: Int) {
    EDIT(R.string.reading_edit),
    READ(R.string.reading_read),
    PREVIEW(R.string.reading_preview),
    NOTE(R.string.reading_note),
    WRITE(R.string.reading_write),
    CHAT(R.string.reading_chat),
}

@Serializable
sealed interface ReadingChoice {
    @Serializable @SerialName("original")
    data object Original : ReadingChoice

    @Serializable @SerialName("inherit")
    data object Inherit : ReadingChoice

    @Serializable @SerialName("fixed")
    data class Fixed(val id: String) : ReadingChoice

    @Serializable @SerialName("auto")
    data class Auto(val light: String = "rice", val dark: String = "warm") : ReadingChoice

    fun id(darkMode: Boolean): String? = when (this) {
        Original, Inherit -> null
        is Fixed -> id
        is Auto -> if (darkMode) dark else light
    }

    fun select(id: String, darkMode: Boolean): ReadingChoice = when (this) {
        is Auto -> if (darkMode) copy(dark = id) else copy(light = id)
        is Fixed, Original, Inherit -> Fixed(id)
    }
}

@Serializable
data class ReadingSettings(
    val presets: Map<String, ReadingPreset> = emptyMap(),
    val defaults: ReadingChoice = ReadingChoice.Auto(),
    val scenes: Map<ReadingScene, ReadingChoice> = emptyMap(),
    val assistantOverrides: Set<String> = emptySet(),
    val recentColors: List<String> = emptyList(),
) {
    fun choice(scene: ReadingScene?): ReadingChoice =
        if (scene == null) defaults else scenes[scene] ?: ReadingChoice.Original

    fun resolve(choice: ReadingChoice): ReadingChoice =
        if (choice == ReadingChoice.Inherit) defaults else choice

    fun preset(id: String?): ReadingPreset? = if (id == null) null else builtins[id] ?: presets[id]

    internal companion object {
        val builtins = mapOf(
            "warm" to ReadingPreset(ReadingStyle("Warm charcoal", "#242321", "#B9B3A8")),
            "jade" to ReadingPreset(ReadingStyle("Inkstone", "#191D1E", "#A4A9A7")),
            "rice" to ReadingPreset(ReadingStyle("Rice paper", "#EBE4D4", "#4D493F")),
        )
    }
}

internal fun Appearance.fromStorage(): Appearance {
    val presets = reading.presets.filter { (id, item) ->
        id !in ReadingSettings.builtins && id.isNotBlank() && item.isValidReadingPreset()
    }
    fun known(id: String) = id in presets || id in ReadingSettings.builtins
    fun normalize(choice: ReadingChoice): ReadingChoice = when (choice) {
        is ReadingChoice.Fixed -> if (known(choice.id)) choice else ReadingChoice.Original
        is ReadingChoice.Auto -> ReadingChoice.Auto(
            light = choice.light.takeIf(::known) ?: "rice",
            dark = choice.dark.takeIf(::known) ?: "warm",
        )
        ReadingChoice.Inherit, ReadingChoice.Original -> choice
    }
    val hex = Regex("#[a-fA-F0-9]{6}")
    val clean = reading.copy(
        presets = presets,
        scenes = reading.scenes.mapValues { normalize(it.value) },
        defaults = if (reading.defaults == ReadingChoice.Inherit) ReadingChoice.Original else normalize(reading.defaults),
        recentColors = reading.recentColors.filter(hex::matches).distinct().take(8),
    )
    return if (clean == reading) this else copy(reading = clean)
}

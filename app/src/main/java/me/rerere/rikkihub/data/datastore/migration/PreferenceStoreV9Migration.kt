package me.rerere.rikkihub.data.datastore.migration

import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.floatOrNull
import me.rerere.rikkihub.data.assistive.AssistiveBallConfig
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.utils.JsonInstant

private val oldFloatingFields = setOf(
    "enableFloatingChatWindow", "floatingChatOpacity", "floatingChatAutoHide", "floatingChatStripWhileGenerating",
)

internal fun migrateAssistiveBallDisplay(display: JsonObject): Pair<AssistiveBallConfig, JsonObject> {
    val defaults = AssistiveBallConfig()
    val config = defaults.copy(
        opacity = (display["floatingChatOpacity"] as? JsonPrimitive)?.floatOrNull
            ?.takeIf(Float::isFinite)?.coerceIn(0.3f, 1f) ?: defaults.opacity,
        autoHide = (display["floatingChatAutoHide"] as? JsonPrimitive)?.booleanOrNull ?: defaults.autoHide,
        stripWhileGenerating = (display["floatingChatStripWhileGenerating"] as? JsonPrimitive)?.booleanOrNull
            ?: defaults.stripWhileGenerating,
    )
    return config to JsonObject(display - oldFloatingFields)
}

class PreferenceStoreV9Migration : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean =
        (currentData[SettingsStore.VERSION] ?: 0) < 9

    override suspend fun migrate(currentData: Preferences): Preferences {
        if (!shouldMigrate(currentData)) return currentData
        val prefs = currentData.toMutablePreferences()
        val display = prefs[SettingsStore.DISPLAY_SETTING]?.let {
            runCatching { JsonInstant.parseToJsonElement(it) as? JsonObject }.getOrNull()
        }
        val (config, cleaned) = migrateAssistiveBallDisplay(display ?: JsonObject(emptyMap()))
        if (prefs[SettingsStore.ASSISTIVE_BALL_CONFIG] == null) {
            prefs[SettingsStore.ASSISTIVE_BALL_CONFIG] = JsonInstant.encodeToString(config)
        }
        if (display != null && display != cleaned) {
            prefs[SettingsStore.DISPLAY_SETTING] = JsonInstant.encodeToString(cleaned)
        }
        prefs[SettingsStore.VERSION] = 9
        return prefs.toPreferences()
    }

    override suspend fun cleanUp() {}
}

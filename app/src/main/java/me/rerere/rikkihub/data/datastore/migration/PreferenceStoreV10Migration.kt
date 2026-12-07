package me.rerere.rikkihub.data.datastore.migration

import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.utils.JsonInstant

/**
 * Legacy pre-2.84 settings wrote `"defaultCliPermissionMode": "ask"` on every assistant because
 * `encodeDefaults = true` and no global default existed yet. Rewrite only exact `"ask"` to `null`
 * ("follow global") while preserving explicit `"auto"` and any unknown values untouched.
 */
internal fun migrateLegacyAssistantCliPermissionModes(assistants: JsonArray): JsonArray = JsonArray(
    assistants.map { element ->
        val obj = element as? JsonObject ?: return@map element
        val raw = (obj["defaultCliPermissionMode"] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.contentOrNull
        if (raw == "ask") {
            JsonObject(obj + ("defaultCliPermissionMode" to JsonNull))
        } else {
            obj
        }
    },
)

class PreferenceStoreV10Migration : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean =
        (currentData[SettingsStore.VERSION] ?: 0) < 10

    override suspend fun migrate(currentData: Preferences): Preferences {
        if (!shouldMigrate(currentData)) return currentData
        val prefs = currentData.toMutablePreferences()
        val rawAssistants = prefs[SettingsStore.ASSISTANTS]
        if (rawAssistants != null) {
            val parsed = runCatching { JsonInstant.parseToJsonElement(rawAssistants) as? JsonArray }.getOrNull()
            if (parsed != null) {
                val migrated = migrateLegacyAssistantCliPermissionModes(parsed)
                if (migrated != parsed) {
                    prefs[SettingsStore.ASSISTANTS] = JsonInstant.encodeToString(migrated)
                }
            }
        }
        prefs[SettingsStore.VERSION] = 10
        return prefs.toPreferences()
    }

    override suspend fun cleanUp() {}
}

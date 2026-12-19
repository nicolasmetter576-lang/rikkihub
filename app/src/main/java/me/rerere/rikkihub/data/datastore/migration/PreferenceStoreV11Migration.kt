package me.rerere.rikkihub.data.datastore.migration

import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.files.SkillManager
import me.rerere.rikkihub.utils.JsonInstant

// 旧版只存技能名。即使名字恰为新版内置配置技能的标识，也属于用户技能。
internal fun migrateLegacySkillNames(assistants: JsonArray): JsonArray = JsonArray(assistants.map { element ->
    val assistant = element as? JsonObject ?: return@map element
    val skills = assistant["enabledSkills"] as? JsonArray ?: return@map element
    val keys = JsonArray(skills.map { name ->
        if (name is JsonPrimitive && name.isString) JsonPrimitive(SkillManager.userKey(name.content)) else name
    })
    if (keys == skills) assistant else JsonObject(assistant + ("enabledSkills" to keys))
})

class PreferenceStoreV11Migration : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean =
        (currentData[SettingsStore.VERSION] ?: 0) < 11

    override suspend fun migrate(currentData: Preferences): Preferences {
        if (!shouldMigrate(currentData)) return currentData
        val prefs = currentData.toMutablePreferences()
        prefs[SettingsStore.ASSISTANTS]?.let { raw ->
            val assistants = runCatching { JsonInstant.parseToJsonElement(raw) as? JsonArray }.getOrNull()
            if (assistants != null) {
                val migrated = migrateLegacySkillNames(assistants)
                if (migrated != assistants) prefs[SettingsStore.ASSISTANTS] = JsonInstant.encodeToString(migrated)
            }
        }
        prefs[SettingsStore.VERSION] = 11
        return prefs.toPreferences()
    }

    override suspend fun cleanUp() {}
}

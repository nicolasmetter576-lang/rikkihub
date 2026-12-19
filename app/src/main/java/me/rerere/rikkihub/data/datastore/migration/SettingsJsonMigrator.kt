package me.rerere.rikkihub.data.datastore.migration

import android.util.Log
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkihub.data.assistive.AssistiveBallConfig
import me.rerere.rikkihub.utils.JsonInstant

private const val TAG = "SettingsJsonMigrator"

/**
 * 对备份文件中的 settings.json 应用与 DataStore migration 相同的迁移逻辑。
 *
 * DataStore migration 作用于分散的 key-value 存储，而备份文件中的 settings.json
 * 是整个 [me.rerere.rikkihub.data.datastore.Settings] 对象的序列化结果。
 * 此工具类负责在反序列化前对旧格式的 JSON 执行等价的迁移操作。
 */
object SettingsJsonMigrator {

    /**
     * 对 settings JSON 字符串依次应用所有版本的迁移。
     * 若发生异常则返回原始 JSON，不中断恢复流程。
     */
    fun migrate(settingsJson: String, tavernAssistantIds: Set<String> = emptySet()): String {
        return runCatching {
            val root = JsonInstant.parseToJsonElement(settingsJson).jsonObject.toMutableMap()

            // V9 reads the old display JSON before Settings deserialization drops its retired keys.
            val oldDisplay = root.remove("display_setting") as? JsonObject
            val display = root["displaySetting"] as? JsonObject
            val (assistive, cleaned) = migrateAssistiveBallDisplay(
                JsonObject(oldDisplay.orEmpty() + display.orEmpty()),
            )
            if (oldDisplay != null || display != null) root["displaySetting"] = cleaned
            val existingAssistive = root.remove("assistive_ball_config")
            if ("assistiveBall" !in root) {
                root["assistiveBall"] = existingAssistive ?: JsonInstant.encodeToJsonElement(
                    AssistiveBallConfig.serializer(), assistive,
                )
            }

            // V1: 修复 mcpServers 中全限定类名的 type 字段
            root["mcpServers"]?.let { element ->
                val migrated = migrateMcpServersJson(JsonInstant.encodeToString(element))
                root["mcpServers"] = JsonInstant.parseToJsonElement(migrated)
            }

            // V2: 修复 assistants 中 UIMessagePart 的 type 字段
            root["assistants"]?.let { element ->
                val migrated = migrateAssistantsJson(JsonInstant.encodeToString(element))
                root["assistants"] = JsonInstant.parseToJsonElement(migrated)
            }

            // V3: 将 assistants 中内嵌的 quickMessages 提取为全局 quickMessages
            root["assistants"]?.let { element ->
                val (migratedAssistants, extractedQuickMessages) =
                    migrateAssistantsQuickMessages(JsonInstant.encodeToString(element))
                root["assistants"] = JsonInstant.parseToJsonElement(migratedAssistants)

                if (extractedQuickMessages.isNotEmpty()) {
                    val existing = root["quickMessages"]
                    val existingArray = existing?.let {
                        runCatching { JsonInstant.parseToJsonElement(JsonInstant.encodeToString(it)) as? JsonArray }.getOrNull()
                    } ?: JsonArray(emptyList())
                    val existingIds = existingArray.mapNotNull {
                        (it as? JsonObject)?.get("id")?.toString()?.trim('"')
                    }.toSet()
                    val merged = JsonArray(
                        existingArray + extractedQuickMessages.filter { e ->
                            val id = (e as? JsonObject)?.get("id")?.toString()?.trim('"')
                            id != null && id !in existingIds
                        }
                    )
                    root["quickMessages"] = merged
                }
            }

            // V4: 移除已删除的搜索服务类型并修正选中下标
            root["searchServices"]?.let { element ->
                val selected = (root["searchServiceSelected"] as? JsonPrimitive)?.intOrNull ?: 0
                val (migrated, newSelected) =
                    dropRemovedSearchServices(JsonInstant.encodeToString(element), selected)
                root["searchServices"] = JsonInstant.parseToJsonElement(migrated)
                root["searchServiceSelected"] = JsonPrimitive(newSelected)
            }

            // V5: 助手提示词/正则 → 酒馆预设，模式注入 → 提示词库，世界书条目 → 酒馆条目，补全局酒馆设置
            (root["assistants"] as? JsonArray)?.let { root["assistants"] = TavernSettingsMigration.migrateAssistants(it) }
            (root["modeInjections"] as? JsonArray)?.let {
                root["promptLibrary"] = TavernSettingsMigration.migrateModeInjections(it)
                root.remove("modeInjections")
            }
            // V6: 助手预设补角色卡与用户设定的标记
            (root["assistants"] as? JsonArray)?.let { root["assistants"] = TavernSettingsMigration.addCardMarkers(it) }
            // V7: 助手的酒馆模式开关，按内容判断（会话里和角色聊过的助手由调用方从备份的数据库查出来）
            (root["assistants"] as? JsonArray)?.let {
                root["assistants"] = TavernSettingsMigration.addTavernMode(it, root["tavern"] as? JsonObject, tavernAssistantIds)
            }
            val lorebooks = root["lorebooks"] as? JsonArray
            lorebooks?.let { root["lorebooks"] = TavernSettingsMigration.migrateLorebooks(it) }
            if ("tavern" !in root) root["tavern"] = TavernSettingsMigration.defaultTavernSettings(!lorebooks.isNullOrEmpty())

            // V10: 旧版（2.84 前）备份里助手默认带 "defaultCliPermissionMode":"ask"，转为 null（跟随全局）；保留显式 "auto"
            if ("defaultCliPermissionMode" !in root) {
                (root["assistants"] as? JsonArray)?.let {
                    root["assistants"] = migrateLegacyAssistantCliPermissionModes(it)
                }
                root["defaultCliPermissionMode"] = JsonPrimitive("ask")
            }

            if ("skillKeyVersion" !in root) {
                (root["assistants"] as? JsonArray)?.let { root["assistants"] = migrateLegacySkillNames(it) }
                root["skillKeyVersion"] = JsonPrimitive(1)
            }

            JsonInstant.encodeToString(JsonObject(root))
        }.onFailure {
            Log.e(TAG, "migrate: Failed to migrate settings JSON, using original", it)
        }.getOrDefault(settingsJson)
    }
}

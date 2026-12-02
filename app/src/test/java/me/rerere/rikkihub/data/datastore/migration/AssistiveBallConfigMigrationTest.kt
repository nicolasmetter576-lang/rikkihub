package me.rerere.rikkihub.data.datastore.migration

import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkihub.data.assistive.AssistiveActionRef
import me.rerere.rikkihub.data.assistive.AssistiveBallConfig
import me.rerere.rikkihub.data.assistive.AssistiveBallExportBundle
import me.rerere.rikkihub.data.assistive.AssistiveBuiltInAction
import me.rerere.rikkihub.data.assistive.AssistiveMenuEntry
import me.rerere.rikkihub.data.assistive.AssistiveNotePasteMode
import me.rerere.rikkihub.data.assistive.AssistiveProfile
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.projectSettingsForWeb
import org.junit.Assert.*
import org.junit.Test

class AssistiveBallConfigMigrationTest {
    private val legacy = """{"enableFloatingChatWindow":true,"floatingChatOpacity":0.55,"floatingChatAutoHide":false,"floatingChatStripWhileGenerating":false,"showModelName":false}"""
    private val imported = AssistiveBallConfig(enabled = true, autoHide = false)

    @Test fun dataStoreMigratesFromV8AndNeverReenablesTheOldSwitch() = runBlocking {
        val migration = PreferenceStoreV9Migration()
        val input = mutablePreferencesOf(SettingsStore.VERSION to 8, SettingsStore.DISPLAY_SETTING to legacy)
        assertTrue(migration.shouldMigrate(input))
        val result = migration.migrate(input)
        assertEquals(9, result[SettingsStore.VERSION])
        assertFalse(migration.shouldMigrate(result))
        assertEquals(result, migration.migrate(result))
        val config = JsonInstant.decodeFromString<AssistiveBallConfig>(result[SettingsStore.ASSISTIVE_BALL_CONFIG]!!)
        assertFalse(config.enabled)
        assertFalse(config.autoHide)
        assertFalse(config.stripWhileGenerating)
        assertEquals(0.55f, config.opacity, 0f)
        assertEquals(setOf("showModelName"), JsonInstant.parseToJsonElement(result[SettingsStore.DISPLAY_SETTING]!!).jsonObject.keys)
    }

    @Test fun migrationRespectsAnExistingDataStoreConfig() = runBlocking {
        val existing = JsonInstant.encodeToString(imported)
        val data = mutablePreferencesOf(SettingsStore.VERSION to 8, SettingsStore.DISPLAY_SETTING to legacy,
            SettingsStore.ASSISTIVE_BALL_CONFIG to existing)
        assertEquals(existing, PreferenceStoreV9Migration().migrate(data)[SettingsStore.ASSISTIVE_BALL_CONFIG])
    }

    @Test fun bothBackupKeySpellingsMigrateIdempotently() {
        for (displayKey in listOf("display_setting", "displaySetting")) {
            val migrated = SettingsJsonMigrator.migrate("""{"$displayKey":$legacy}""")
            assertEquals(migrated, SettingsJsonMigrator.migrate(migrated))
            val settings = JsonInstant.decodeFromString<Settings>(migrated)
            assertFalse(settings.assistiveBall.enabled)
            assertFalse(settings.assistiveBall.stripWhileGenerating)
            assertFalse(settings.assistiveBall.autoHide)
            assertFalse(settings.displaySetting.showModelName)
        }
        for (key in listOf("assistiveBall", "assistive_ball_config")) {
            val migrated = SettingsJsonMigrator.migrate(
                """{"displaySetting":$legacy,"$key":${JsonInstant.encodeToString(imported)}}""",
            )
            assertEquals(imported, JsonInstant.decodeFromString<Settings>(migrated).assistiveBall)
            assertEquals(migrated, SettingsJsonMigrator.migrate(migrated))
        }
    }

    @Test fun bundleRoundTripsAndBoundsInputBeforeParsing() {
        assertEquals(imported, AssistiveBallExportBundle.decode(AssistiveBallExportBundle.encode(imported)).config)
        assertTrue(runCatching {
            AssistiveBallExportBundle.decode(ByteArray(AssistiveBallExportBundle.MAX_BYTES + 1))
        }.isFailure)
    }

    @Test fun bundleClipsSlotsAndFoldersAndIgnoresUnrecognizedAndOutOfScopeActions() {
        fun ref(name: String) = """{"type":"builtin","action":"$name"}"""
        fun action(name: String) = """{"type":"action","action":${ref(name)}}"""
        val manyActions = List(10) { action("history") }.joinToString(",")
        val manyChildren = List(10) { ref("history") }.joinToString(",")
        val badEntries = listOf(action("nav_back"), action("note_new"), action("unknown"), """{"type":"folder","title":"x","items":[{"type":"folder"}]}""")
        val input = """
            {"version":1,"config":{
              "menuStyle":"radial",
              "inAppProfile":{"slots":[{"type":"folder","title":"Useful","items":[$manyChildren]},$manyActions],
                "gestures":{"doubleTap":${ref("history")},"left":${ref("note_list")}}},
              "externalProfile":{"slots":[${badEntries.joinToString(",")}],
                "gestures":{"doubleTap":${ref("capture_app_screen")},"longPress":${ref("capture_app_screen")},"left":${ref("note_list")}}}
            }}
        """.trimIndent()
        val result = AssistiveBallExportBundle.decode(input.encodeToByteArray())
        assertEquals(8, result.config.inAppProfile.slots.size)
        assertEquals(8, (result.config.inAppProfile.slots.first() as AssistiveMenuEntry.Folder).items.size)
        assertEquals(5, result.clipped)
        assertEquals(5, result.skipped)
        assertEquals(0, result.restoredMenus)
        assertEquals(
            AssistiveActionRef.BuiltIn(AssistiveBuiltInAction.CHAT_PANEL),
            result.config.inAppProfile.gestures.longPress,
        )
        assertEquals(
            listOf(
                AssistiveMenuEntry.Action(AssistiveActionRef.BuiltIn(AssistiveBuiltInAction.NOTE_LIST)),
            ),
            result.config.externalProfile.slots,
        )
        assertNull(result.config.externalProfile.gestures.longPress)
    }

    @Test fun onlyUncustomizedProfilesReceiveNoteSlotsAndImportIsIdempotent() {
        fun slot(action: AssistiveBuiltInAction) = AssistiveMenuEntry.Action(AssistiveActionRef.BuiltIn(action))
        val noteSlots = listOf(slot(AssistiveBuiltInAction.NOTE_LIST))
        val defaults = AssistiveBallConfig()
        val legacy = defaults.inAppProfile.copy(slots = defaults.inAppProfile.slots - noteSlots.toSet())
        val custom = AssistiveProfile(slots = listOf(slot(AssistiveBuiltInAction.HISTORY)), customizedByUser = true)
        val encoded = JsonInstant.encodeToString(AssistiveBallConfig(inAppProfile = legacy, externalProfile = custom))
        val migrated = JsonInstant.decodeFromString<AssistiveBallConfig>(encoded).withDefaultNoteSlots()
        assertEquals(defaults.inAppProfile, migrated.inAppProfile)
        assertEquals(custom, migrated.externalProfile)
        assertEquals(AssistiveNotePasteMode.ASK_EVERY_TIME, migrated.notePasteMode)
        assertSame(migrated, migrated.withDefaultNoteSlots())

        val full = legacy.copy(slots = legacy.slots + slot(AssistiveBuiltInAction.CAMERA_SEND) + slot(AssistiveBuiltInAction.VOICE_INPUT))
        val updated = full.withDefaultNoteSlots()
        assertEquals(8, updated.slots.size)
        assertEquals(1, updated.slots.count { it in noteSlots })
        assertSame(updated, updated.withDefaultNoteSlots())
        assertSame(custom, custom.withDefaultNoteSlots())

        val configured = migrated.copy(notePasteMode = AssistiveNotePasteMode.AS_FILE)
        val bundle = AssistiveBallExportBundle.encode(configured)
        assertTrue(bundle.decodeToString().contains("as_file"))
        assertEquals(configured, AssistiveBallExportBundle.decode(bundle).config)
    }

    @Test fun noteNewMigratesToNoteListAndDeduplicatesOnlyNoteList() {
        fun ref(action: AssistiveBuiltInAction) = AssistiveActionRef.BuiltIn(action)
        fun slot(action: AssistiveBuiltInAction) = AssistiveMenuEntry.Action(ref(action))

        val rawJson = """
            {
              "enabled": true,
              "inAppProfile": {
                "slots": [
                  {"type":"action","action":{"type":"builtin","action":"note_new"}},
                  {"type":"action","action":{"type":"builtin","action":"note_list"}},
                  {"type":"action","action":{"type":"builtin","action":"history"}},
                  {"type":"action","action":{"type":"builtin","action":"history"}},
                  {"type":"folder","title":"Notes","items":[
                    {"type":"builtin","action":"note_new"},
                    {"type":"builtin","action":"note_list"},
                    {"type":"builtin","action":"translator"}
                  ]}
                ],
                "gestures": {"longPress": {"type":"builtin","action":"note_new"}},
                "customizedByUser": true
              }
            }
        """.trimIndent()
        val decoded = JsonInstant.decodeFromString<AssistiveBallConfig>(rawJson)
        assertTrue(decoded.enabled)
        val normalized = decoded.withDefaultNoteSlots().normalized()
        assertEquals(
            listOf(
                slot(AssistiveBuiltInAction.NOTE_LIST),
                slot(AssistiveBuiltInAction.HISTORY),
                slot(AssistiveBuiltInAction.HISTORY),
                AssistiveMenuEntry.Folder(
                    title = "Notes",
                    items = listOf(ref(AssistiveBuiltInAction.NOTE_LIST), ref(AssistiveBuiltInAction.TRANSLATOR)),
                ),
            ),
            normalized.inAppProfile.slots,
        )
        assertEquals(ref(AssistiveBuiltInAction.NOTE_LIST), normalized.inAppProfile.gestures.longPress)

        val fullWithLegacyNoteNew = AssistiveProfile(
            slots = listOf(
                slot(AssistiveBuiltInAction.NOTE_NEW),
                slot(AssistiveBuiltInAction.CHAT_PANEL),
                slot(AssistiveBuiltInAction.NEW_CHAT),
                slot(AssistiveBuiltInAction.HISTORY),
                slot(AssistiveBuiltInAction.TRANSLATOR),
                slot(AssistiveBuiltInAction.OPEN_SETTINGS),
                slot(AssistiveBuiltInAction.VOICE_INPUT),
                slot(AssistiveBuiltInAction.CAMERA_SEND),
            ),
            customizedByUser = false,
        ).withDefaultNoteSlots()
        assertEquals(8, fullWithLegacyNoteNew.slots.size)
        assertEquals(slot(AssistiveBuiltInAction.NOTE_LIST), fullWithLegacyNoteNew.slots.first())
        assertEquals(slot(AssistiveBuiltInAction.CAMERA_SEND), fullWithLegacyNoteNew.slots.last())
    }

    @Test fun assistiveConfigRemainsLocalToAndroidSettings() {
        val settings = Settings(assistiveBall = imported)
        assertTrue("assistiveBall" in JsonInstant.encodeToJsonElement(Settings.serializer(), settings).jsonObject)
        assertFalse("assistiveBall" in projectSettingsForWeb(settings))
    }
}

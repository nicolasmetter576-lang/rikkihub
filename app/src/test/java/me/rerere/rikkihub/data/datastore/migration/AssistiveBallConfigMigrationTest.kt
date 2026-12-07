package me.rerere.rikkihub.data.datastore.migration

import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkihub.data.assistive.AssistiveActionRef
import me.rerere.rikkihub.data.assistive.AssistiveBallConfig
import me.rerere.rikkihub.data.assistive.AssistiveBallExportBundle
import me.rerere.rikkihub.data.assistive.AssistiveBuiltInAction
import me.rerere.rikkihub.data.assistive.AssistiveGestureBindings
import me.rerere.rikkihub.data.assistive.AssistiveMenuEntry
import me.rerere.rikkihub.data.assistive.AssistiveNotePasteMode
import me.rerere.rikkihub.data.assistive.AssistiveProfile
import me.rerere.rikkihub.data.assistive.AssistiveQuickInstruction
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

    @Test fun panelModesDefaultOffForOldConfigsAndSurviveExport() {
        val old = JsonInstant.decodeFromString<AssistiveBallConfig>("""{"enabled":true,"opacity":0.6}""")
        assertFalse(old.panelLocked)
        assertFalse(old.panelOutsideScrim)
        val set = imported.copy(panelLocked = true, panelOutsideScrim = true)
        assertEquals(set, AssistiveBallExportBundle.decode(AssistiveBallExportBundle.encode(set)).config)
    }

    @Test fun legacyGestureBindingsKeepTheLongPressDefaultAndLeaveDoubleTapUnbound() {
        val config = JsonInstant.decodeFromString<AssistiveBallConfig>("""
            {"inAppProfile":{"gestures":{}},"externalProfile":{"gestures":{"longPress":null}}}
        """.trimIndent())
        assertEquals(AssistiveActionRef.BuiltIn(AssistiveBuiltInAction.CHAT_PANEL), config.inAppProfile.gestures.longPress)
        assertNull(config.inAppProfile.gestures.doubleTap)
        assertNull(config.externalProfile.gestures.longPress)
        assertNull(config.externalProfile.gestures.doubleTap)
    }

    @Test fun externalDoubleTapResolvesOnlyActionsAvailableOutsideTheApp() {
        val capture = AssistiveActionRef.BuiltIn(AssistiveBuiltInAction.CAPTURE_APP_SCREEN)
        val chat = AssistiveActionRef.BuiltIn(AssistiveBuiltInAction.NEW_CHAT)
        val instruction = AssistiveQuickInstruction("send", "Send", "{选中文字}")
        val instructionRef = AssistiveActionRef.Instruction(instruction.id)
        val profile = AssistiveProfile(gestures = AssistiveGestureBindings(doubleTap = capture))
        val config = AssistiveBallConfig(
            inAppProfile = profile,
            externalProfile = profile,
            quickInstructions = listOf(instruction),
        )

        assertEquals(capture, config.profileFor(true).gestures.doubleTap)
        assertNull(config.profileFor(false).gestures.doubleTap)
        for (ref in listOf(chat, instructionRef)) {
            val external = profile.copy(gestures = profile.gestures.copy(doubleTap = ref))
            assertEquals(ref, config.copy(externalProfile = external).profileFor(false).gestures.doubleTap)
        }
    }

    @Test fun exportRoundTripPreservesDoubleTapBindingsAndDropsDanglingInstructions() {
        val defaults = AssistiveBallConfig()
        val instruction = AssistiveQuickInstruction("send", "Send", "{选中文字}")
        val history = AssistiveActionRef.BuiltIn(AssistiveBuiltInAction.HISTORY)
        val instructionRef = AssistiveActionRef.Instruction(instruction.id)
        val config = defaults.copy(
            inAppProfile = defaults.inAppProfile.copy(gestures = AssistiveGestureBindings(longPress = null, doubleTap = history)),
            externalProfile = defaults.externalProfile.copy(gestures = AssistiveGestureBindings(doubleTap = instructionRef)),
            quickInstructions = listOf(instruction),
        )
        val restored = AssistiveBallExportBundle.decode(AssistiveBallExportBundle.encode(config))
        assertEquals(0, restored.skipped)
        assertEquals(config, restored.config)

        val withoutInstruction = config.copy(quickInstructions = emptyList())
        val repaired = AssistiveBallExportBundle.decode(AssistiveBallExportBundle.encode(withoutInstruction)).config
        assertEquals(history, repaired.inAppProfile.gestures.doubleTap)
        assertNull(repaired.externalProfile.gestures.doubleTap)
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
        assertEquals(6, result.skipped)
        assertEquals(0, result.restoredMenus)
        assertEquals(
            AssistiveActionRef.BuiltIn(AssistiveBuiltInAction.CHAT_PANEL),
            result.config.inAppProfile.gestures.longPress,
        )
        assertEquals(AssistiveActionRef.BuiltIn(AssistiveBuiltInAction.HISTORY), result.config.inAppProfile.gestures.doubleTap)
        assertEquals(
            listOf(
                AssistiveMenuEntry.Action(AssistiveActionRef.BuiltIn(AssistiveBuiltInAction.NOTE_LIST)),
            ),
            result.config.externalProfile.slots,
        )
        assertNull(result.config.externalProfile.gestures.longPress)
        assertNull(result.config.externalProfile.gestures.doubleTap)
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
                "gestures": {
                  "longPress": {"type":"builtin","action":"note_new"},
                  "doubleTap": {"type":"builtin","action":"note_new"}
                },
                "customizedByUser": true
              }
            }
        """.trimIndent()
        val decoded = JsonInstant.decodeFromString<AssistiveBallConfig>(rawJson)
        assertTrue(decoded.enabled)
        val migrated = decoded.withDefaultNoteSlots()
        assertEquals(ref(AssistiveBuiltInAction.NOTE_LIST), migrated.inAppProfile.gestures.doubleTap)
        assertEquals(ref(AssistiveBuiltInAction.NOTE_LIST), decoded.inAppProfile.availableIn(true).gestures.doubleTap)
        val normalized = migrated.normalized()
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

    @Test fun autoScreenTranslateActionRoundTripsInBothProfilesAndKeepsDefaultSlots() {
        val defaults = AssistiveBallConfig()
        assertEquals(7, defaults.inAppProfile.slots.size)
        assertEquals(7, defaults.externalProfile.slots.size)

        val autoRef = AssistiveActionRef.BuiltIn(AssistiveBuiltInAction.AUTO_SCREEN_TRANSLATE)
        val configured = defaults.copy(
            inAppProfile = defaults.inAppProfile.copy(
                slots = listOf(AssistiveMenuEntry.Action(autoRef)),
                gestures = AssistiveGestureBindings(doubleTap = autoRef),
                customizedByUser = true,
            ),
            externalProfile = defaults.externalProfile.copy(
                slots = listOf(AssistiveMenuEntry.Action(autoRef)),
                gestures = AssistiveGestureBindings(longPress = autoRef, doubleTap = autoRef),
                customizedByUser = true,
            ),
        )
        val bytes = AssistiveBallExportBundle.encode(configured)
        assertTrue(bytes.decodeToString().contains("auto_screen_translate"))
        val decoded = AssistiveBallExportBundle.decode(bytes)
        assertEquals(0, decoded.skipped)
        assertEquals(configured, decoded.config)
        assertEquals(autoRef, decoded.config.profileFor(true).gestures.doubleTap)
        assertEquals(autoRef, decoded.config.profileFor(false).gestures.doubleTap)
    }
}

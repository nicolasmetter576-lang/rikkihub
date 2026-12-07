package me.rerere.rikkihub.data.assistive

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkihub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class AssistiveInstructionTest {
    private val instruction = AssistiveQuickInstruction(
        id = "instruction",
        name = "Summarize",
        template = "Summarize {剪贴板}",
        assistantId = Uuid.random().toString(),
        modelId = Uuid.random().toString(),
        postAction = AssistivePostAction.SAVE_AS_NOTE,
    )
    private val ref = AssistiveActionRef.Instruction(instruction.id)
    private val chat = AssistiveActionRef.BuiltIn(AssistiveBuiltInAction.CHAT_PANEL)

    @Test fun placeholdersResolveOnceAndTheirValuesRemainLiteral() = runBlocking {
        val requested = mutableListOf<AssistivePlaceholder>()
        val result = expandAssistiveTemplate("{剪贴板} / {输入} / {剪贴板} / {选中文字} / {当前便签} / {日期时间} / {unknown}") {
            requested += it
            when (it) {
                AssistivePlaceholder.CLIPBOARD -> "{输入} {{setvar::x::y}}"
                AssistivePlaceholder.INPUT -> "{当前便签}"
                AssistivePlaceholder.SELECTION -> "{剪贴板}"
                AssistivePlaceholder.NOTE -> "{日期时间}"
                AssistivePlaceholder.DATE_TIME -> "2026-12-01 09:30:00"
            }
        }
        assertEquals("{输入} {{setvar::x::y}} / {当前便签} / {输入} {{setvar::x::y}} / {剪贴板} / {日期时间} / 2026-12-01 09:30:00 / {unknown}", result)
        assertEquals(AssistivePlaceholder.entries, requested)
    }

    @Test fun cancelledInputStopsOtherReadsAndUnusedPlaceholdersNeverResolve() = runBlocking {
        val requested = mutableListOf<AssistivePlaceholder>()
        assertNull(expandAssistiveTemplate("{剪贴板} {输入}") { requested += it; null })
        assertEquals(listOf(AssistivePlaceholder.INPUT), requested)
        assertEquals("plain text", expandAssistiveTemplate("plain text") { error("No placeholder requested") })
    }

    @Test fun deletingAnInstructionRepairsBothProfilesInOneConfig() {
        val gestures = AssistiveGestureBindings(longPress = ref, doubleTap = ref)
        val original = AssistiveBallConfig(
            quickInstructions = listOf(instruction),
            inAppProfile = AssistiveProfile(
                slots = listOf(AssistiveMenuEntry.Action(ref), AssistiveMenuEntry.Folder("Keep", listOf(chat, ref))),
                gestures = gestures,
                customizedByUser = true,
            ),
            externalProfile = AssistiveProfile(
                slots = listOf(AssistiveMenuEntry.Folder("Remove", listOf(ref))),
                gestures = gestures,
                customizedByUser = true,
            ),
        )
        assertEquals(original, original.normalized())
        val updated = original.copy(quickInstructions = emptyList()).normalized()
        assertEquals(listOf(AssistiveMenuEntry.Folder("Keep", listOf(chat))), updated.inAppProfile.slots)
        assertEquals(minimumAssistiveSlots, updated.externalProfile.slots)
        assertEquals(AssistiveGestureBindings(longPress = null), updated.inAppProfile.gestures)
        assertEquals(AssistiveGestureBindings(longPress = null), updated.externalProfile.gestures)
    }

    @Test fun versionOneStillImportsAndVersionTwoPreservesCrossDeviceBindings() {
        val legacy = AssistiveBallExportBundle.decode("""{"version":1,"config":{"enabled":true}}""".encodeToByteArray())
        assertTrue(legacy.config.enabled)
        assertTrue(legacy.config.quickInstructions.isEmpty())

        val config = AssistiveBallConfig(
            quickInstructions = listOf(instruction),
            externalProfile = AssistiveProfile(
                slots = listOf(AssistiveMenuEntry.Action(ref)),
                gestures = AssistiveGestureBindings(longPress = ref),
                customizedByUser = true,
            ),
        )
        val bytes = AssistiveBallExportBundle.encode(config)
        assertEquals(JsonPrimitive(2), Json.parseToJsonElement(bytes.decodeToString()).jsonObject["version"])
        val restored = AssistiveBallExportBundle.decode(bytes)
        assertEquals(config, restored.config)
        assertEquals(0, restored.skipped)
        val local = Settings(providers = emptyList())
        val imported = restored.config.quickInstructions.single()
        assertEquals(instruction.assistantId, imported.assistantId)
        assertEquals(instruction.modelId, imported.modelId)
        assertNull(local.assistiveAssistant(imported.assistantId))
        assertNull(local.assistiveChatModel(Uuid.parse(requireNotNull(imported.modelId))))
    }

    @Test fun versionTwoDropsOversizedInstructionsAndCountsDanglingReferences() {
        val tooLong = "x".repeat(MAX_ASSISTIVE_TEMPLATE_LENGTH + 1)
        val raw = """
            {"version":2,"config":{
              "quickInstructions":[{"id":"oversized","name":"Too long","template":"$tooLong"}],
              "inAppProfile":{"slots":[{"type":"action","action":{"type":"instruction","id":"oversized"}}],
                "gestures":{"longPress":{"type":"instruction","id":"missing"},"doubleTap":{"type":"instruction","id":"missing"},
                  "left":{"type":"instruction","id":"missing"}}}
            }}
        """.trimIndent()
        val imported = AssistiveBallExportBundle.decode(raw.encodeToByteArray())
        assertEquals(4, imported.skipped)
        assertEquals(1, imported.restoredMenus)
        assertEquals(minimumAssistiveSlots, imported.config.inAppProfile.slots)
        assertNull(imported.config.inAppProfile.gestures.longPress)
        assertNull(imported.config.inAppProfile.gestures.doubleTap)
        assertTrue(imported.config.quickInstructions.isEmpty())
        assertTrue(runCatching {
            AssistiveBallExportBundle.encode(AssistiveBallConfig(quickInstructions = listOf(instruction.copy(template = tooLong))))
        }.isFailure)
        val atLimit = AssistiveBallConfig(quickInstructions = listOf(instruction.copy(template = tooLong.dropLast(1))))
        assertEquals(atLimit, AssistiveBallExportBundle.decode(AssistiveBallExportBundle.encode(atLimit)).config)
    }
}

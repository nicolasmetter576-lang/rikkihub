package me.rerere.rikkihub.ui.context

import kotlinx.serialization.json.Json
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.ui.components.message.selectedReplyText
import me.rerere.rikkihub.ui.components.message.reviewText
import me.rerere.workspace.WorkspaceStorageArea
import org.junit.Assert.*
import org.junit.Test

class TabletLayoutTest {
    @Test fun usableWidthExcludesHingesAndHonoursBothPanesAtEveryThreshold() {
        for (dp in listOf(320, 360, 375, 376, 377, 599, 600, 601, 737, 738, 739, 839)) {
            assertNull("single pane at $dp", paneBounds(dp, 1f, 1f))
        }
        for (width in listOf(840, 841, 1099, 1100, 1101, 1182, 1200, 1600)) {
            val bounds = checkNotNull(paneBounds(width, 1f, 1f))
            assertEquals(434, bounds.divider(width, 58, 0f))
            assertEquals(400, width - bounds.divider(width, 58, 1f))
        }
        assertEquals(517, paneBounds(1182, 1f, 1f)!!.divider(1182, 58, .46f) - 58)
        assertNull(paneBounds(840, 1f, 1.8f))
        assertNull(paneBounds(1000, 1f, 1f, 370..408))
        val fixed = paneBounds(1000, 1f, 1f, 480..520)!!
        assertEquals(40, fixed.gap)
        assertEquals(480, fixed.divider(1000, 58, 1f))
    }

    @Test fun backwardRangesKeepExactSpacesAndNeverSplitSurrogatePairs() {
        val text = "A🌊  \r\n乙"
        assertEquals("🌊  \r\n", selectedReplyText(text, 7, 1))
        assertNull(selectedReplyText(text, 2, 5))
        assertNull(selectedReplyText(text, 0, 2))
        assertNull(selectedReplyText(text, 5, 5))
    }

    @Test fun reviewDistinguishesTrailingWhitespaceFromTypedMarkers() {
        assertNotEquals(reviewText("甲 "), reviewText("甲·"))
        assertNotEquals(reviewText("甲 "), reviewText("甲\\s"))
        assertNotEquals(reviewText("甲\t\t"), reviewText("甲→"))
        assertNotEquals(reviewText("甲\r\n"), reviewText("甲\n"))
    }

    @Test fun devicePreferenceRetainsOnlyOneTypedLocatorAndTheIntendedRatio() {
        val target = MaterialPage.File("A", WorkspaceStorageArea.FILES, "notes/章节.md")
        val value = TabletPreferences(.52f, MaterialPin(target, "proof", "epoch"))
        val bytes = Json.encodeToString(value)
        assertEquals(value, Json.decodeFromString<TabletPreferences>(bytes))
        assertNotEquals(target, target.copy(workspace = "B"))
        assertNotEquals(target, target.copy(area = WorkspaceStorageArea.LINUX))
    }

    @Test fun unrelatedDeepLinksDoNotFabricateAParentAndNestedDirectoriesDoNotStack() {
        val setting = Screen.Setting
        assertEquals(-1, directoryIndex(listOf(setting), Screen.SettingProviderDetail("a")))
        assertEquals(1, directoryIndex(listOf(setting, Screen.SettingProvider), Screen.SettingProviderDetail("a")))
        assertEquals(0, directoryIndex(listOf(Screen.Assistant, Screen.AssistantDetail("a")), Screen.AssistantPrompt("a")))
        assertEquals(-1, directoryIndex(listOf(Screen.BookOutline("a")), Screen.ChapterOutline("b", "chapter")))
    }
}

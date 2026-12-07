package me.rerere.rikkihub.service.autotranslate

import me.rerere.rikkihub.data.datastore.ScreenshotOcrMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class AutoTranslateProtocolsTest {

    @Test
    fun blockCacheInvalidatesOnSelectionGenerationWindowOrSettingsChangeAndEvictsLru() {
        val cache = AutoTranslateBlockCache(maxEntries = 2)
        val model1 = Uuid.random()
        val model2 = Uuid.random()
        val scope1 = AutoTranslateCacheScope(10, 1L, "zh-CN", model1, ScreenshotOcrMode.OFFLINE_PADDLE, 0)
        assertTrue(cache.updateScope(scope1))
        assertFalse(cache.updateScope(scope1))

        assertTrue(cache.putAll(mapOf("Hello" to "你好", "World" to "世界"), scope1))
        assertEquals("你好", cache.get("Hello")) // touches Hello so World is LRU
        assertTrue(cache.putAll(mapOf("Third" to "第三"), scope1))
        assertEquals(2, cache.size())
        assertNull(cache.get("World"))
        assertEquals("你好", cache.get("Hello"))

        // Re-select bumps selectionGeneration even if coordinates match -> clears cache
        val scopeReselect = scope1.copy(selectionGeneration = 2L)
        assertTrue(cache.updateScope(scopeReselect))
        assertEquals(0, cache.size())
        // Stale scope putAll is rejected
        assertFalse(cache.putAll(mapOf("Stale" to "旧"), scope1))
        assertEquals(0, cache.size())

        // Model / target window / thinking budget changes also invalidate
        assertTrue(cache.putAll(mapOf("Keep" to "保留"), scopeReselect))
        assertTrue(cache.updateScope(scopeReselect.copy(effectiveModelId = model2)))
        assertEquals(0, cache.size())
    }

    @Test
    fun batchProtocolRejectsDuplicateConflictsOutOfRangeAndAbnormalStops() {
        val valid = AutoTranslateBatchProtocol.parseResponse(
            raw = """```json
                {"items":[{"id":0,"translation":"你好"},{"id":"1","translation":"世界"}]}
                ```""".trimIndent(),
            finishReason = "stop",
            expectedIds = setOf(0, 1),
        )
        assertTrue(valid.complete)
        assertEquals(mapOf(0 to "你好", 1 to "世界"), valid.translations)

        // Conflicting duplicate id 0, out-of-range id 9, blank id 2 -> only id 1 accepted, incomplete!
        val partial = AutoTranslateBatchProtocol.parseResponse(
            raw = """{"items":[
                {"id":0,"translation":"一"},
                {"id":0,"translation":"二"},
                {"id":1,"translation":"成功"},
                {"id":2,"translation":"   "},
                {"id":9,"translation":"越界"}
            ]}""",
            finishReason = "stop",
            expectedIds = setOf(0, 1, 2),
        )
        assertFalse(partial.complete)
        assertEquals(mapOf(1 to "成功"), partial.translations)

        // STEP_LIMIT / MAX_TOKENS marks abnormalStop and complete=false
        val stepLimited = AutoTranslateBatchProtocol.parseResponse(
            raw = """{"items":[{"id":0,"translation":"你好"}]}""",
            finishReason = "max_turn_requests",
            expectedIds = setOf(0),
        )
        assertTrue(stepLimited.abnormalStop)
        assertFalse(stepLimited.complete)
    }

    @Test
    fun visionParserHandlesValidBoxesEmptyRefusalAbnormalStopAndLosslessDegradation() {
        val perBlock = AutoTranslateVisionParser.parseFinal(
            raw = """{"empty":false,"blocks":[
                {"source":"Start","translation":"开始","left":100,"top":100,"right":400,"bottom":200},
                {"source":"Exit","translation":"退出","left":100,"top":300,"right":400,"bottom":400}
            ]}""",
            finishReason = "stop",
        )
        assertTrue(perBlock is AutoVisionParsed.PerBlock)
        assertEquals(2, (perBlock as AutoVisionParsed.PerBlock).blocks.size)

        // Explicit empty -> Empty
        assertEquals(
            AutoVisionParsed.Empty,
            AutoTranslateVisionParser.parseFinal("""{"empty":true,"blocks":[]}""", "stop"),
        )

        // Missing empty flag with empty blocks -> Failed (not Empty!)
        assertTrue(AutoTranslateVisionParser.parseFinal("""{"blocks":[]}""", "stop") is AutoVisionParsed.Failed)

        // Abnormal stop reasons incl. STEP_LIMIT -> Failed
        for (reason in listOf("length", "content_filter", "max_turn_requests", "incomplete")) {
            val res = AutoTranslateVisionParser.parseFinal("""{"empty":true,"blocks":[]}""", reason)
            assertTrue("Expected Failed for finishReason=$reason, got $res", res is AutoVisionParsed.Failed)
        }

        // Refusal -> Failed
        assertTrue(
            AutoTranslateVisionParser.parseFinal("I'm sorry, I cannot read the image.", "stop") is AutoVisionParsed.Failed,
        )

        // 1 block with valid box + 1 block missing box -> lossless WholeRegion keeping BOTH blocks (S5!)
        val partialBoxes = AutoTranslateVisionParser.parseFinal(
            raw = """{"empty":false,"blocks":[
                {"source":"Line 1","translation":"第一行","left":100,"top":100,"right":500,"bottom":200},
                {"source":"Line 2","translation":"第二行"}
            ]}""",
            finishReason = "stop",
        )
        assertTrue(partialBoxes is AutoVisionParsed.WholeRegion)
        assertEquals(2, (partialBoxes as AutoVisionParsed.WholeRegion).blocks.size)

        // Array box (axis-ambiguous) -> lossless WholeRegion
        val arrayBox = AutoTranslateVisionParser.parseFinal(
            raw = """{"empty":false,"blocks":[{"source":"Hi","translation":"你好","box":[10,20,300,400]}]}""",
            finishReason = "stop",
        )
        assertTrue(arrayBox is AutoVisionParsed.WholeRegion)

        // Severely overlapping boxes -> lossless WholeRegion
        val overlapping = AutoTranslateVisionParser.parseFinal(
            raw = """{"empty":false,"blocks":[
                {"source":"A","translation":"甲","left":100,"top":100,"right":600,"bottom":400},
                {"source":"B","translation":"乙","left":110,"top":105,"right":590,"bottom":395}
            ]}""",
            finishReason = "stop",
        )
        assertTrue(overlapping is AutoVisionParsed.WholeRegion)
    }
}

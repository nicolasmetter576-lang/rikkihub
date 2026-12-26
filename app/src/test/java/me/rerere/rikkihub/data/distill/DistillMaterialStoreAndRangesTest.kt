package me.rerere.rikkihub.data.distill

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DistillMaterialStoreAndRangesTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newStore(): DistillMaterialStore = DistillMaterialStore(File(tempFolder.root, "materials"))

    // ---- DistillMaterialStore ----

    @Test
    fun publishAndReadRangesInOrderIncludingClampingAndInvalidNames() {
        val store = newStore()
        val text = "0123456789abcdefghij"
        val name = store.publishText(text)

        assertTrue("Published name must match valid pattern: $name", DistillMaterialFiles.isValidName(name))
        assertNotNull(store.resolve(name))

        val slices = store.readText(
            name,
            listOf(
                DistillTextRange(10, 15),
                DistillTextRange(0, 4),
                DistillTextRange(7, 7),
                DistillTextRange(-5, 3),
                DistillTextRange(18, 999),
            ),
        )
        assertEquals(listOf("abcde", "0123", "", "012", "ij"), slices)

        assertNull("Missing file must return null", store.readText("00000000-0000-0000-0000-000000000000.text", listOf(DistillTextRange(0, 1))))
        assertNull("Path traversal name must be rejected", store.readText("../$name", listOf(DistillTextRange(0, 1))))
        assertNull("Invalid extension must be rejected", store.resolve("not-a-uuid.txt"))
    }

    @Test
    fun publishAndReadSurrogatePairsByUtf16Offsets() {
        val store = newStore()
        val extB = "\uD840\uDC00" // 𠀀 (2 UTF-16 code units)
        val smile = "\uD83D\uDE00" // 😀 (2 UTF-16 code units)
        val text = "甲${extB}乙${smile}丙"
        // Offsets: 0='甲', 1..3=extB, 3='乙', 4..6=smile, 6='丙'
        assertEquals(7, text.length)

        val name = store.publishText(text)
        val slices = store.readText(
            name,
            listOf(
                DistillTextRange(0, 1),
                DistillTextRange(1, 3),
                DistillTextRange(3, 6),
                DistillTextRange(0, text.length),
            ),
        )
        assertEquals(listOf("甲", extB, "乙$smile", text), slices)
    }

    @Test
    fun publishAndReadLongTextSpanningMultipleBufferBlocks() {
        val store = newStore()
        // DistillMaterialStore uses 65,536-char IO buffer blocks; build > 2.5 blocks (~170,000 chars)
        val block = 65_536
        val prefix = "甲".repeat(block - 3)
        val seam1 = "边界壹" + "跨越一" // straddles 65,536
        val middle = "乙".repeat(block - 6)
        val seam2 = "边界贰" + "跨越二" // straddles 131,072
        val suffix = "丙".repeat(40_000) + "终章"
        val full = prefix + seam1 + middle + seam2 + suffix
        assertTrue("Text must exceed two 64K-char buffer blocks", full.length > block * 2 + 30_000)

        val name = store.publishText(full)
        val seam1Start = prefix.length
        val seam2Start = prefix.length + seam1.length + middle.length
        val slices = store.readText(
            name,
            listOf(
                DistillTextRange(0, 5),
                DistillTextRange(seam1Start, seam1Start + seam1.length),
                DistillTextRange(seam2Start, seam2Start + seam2.length),
                DistillTextRange(full.length - 4, full.length),
                DistillTextRange(0, full.length),
            ),
        )
        assertNotNull(slices)
        assertEquals("甲甲甲甲甲", slices!![0])
        assertEquals(seam1, slices[1])
        assertEquals(seam2, slices[2])
        assertEquals("丙丙终章", slices[3])
        assertEquals(full, slices[4])
    }

    @Test
    fun sweepDeletesOnlyUnreferencedFilesAndRespectsCanSweepAndBackupPins() = runBlocking {
        val store = newStore()
        val kept = store.publishText("保留正文")
        val orphan = store.publishText("孤立正文")
        val pinned = store.publishText("备份占用正文")
        val originalSource = File(tempFolder.root, "raw.txt").apply { writeText("原文") }
        val keptOrig = store.publishOriginal(originalSource)
        val orphanOrig = store.publishOriginal(originalSource)

        // When canSweepNow() is false, nothing may be deleted.
        store.sweep(referenced = { setOf(kept, keptOrig) }, canSweepNow = { false })
        assertNotNull(store.resolve(kept))
        assertNotNull(store.resolve(orphan))
        assertNotNull(store.resolve(pinned))
        assertNotNull(store.resolve(keptOrig))
        assertNotNull(store.resolve(orphanOrig))

        // Pin `pinned` and `orphan` with overlapping pins, then sweep.
        val pin1 = store.pinForBackup(setOf(pinned, orphan))
        val pin2 = store.pinForBackup(setOf(pinned))
        try {
            store.sweep(referenced = { setOf(kept, keptOrig) }, canSweepNow = { true })
            assertNotNull("Referenced text must stay", store.resolve(kept))
            assertNotNull("Referenced original must stay", store.resolve(keptOrig))
            assertNotNull("Pinned file must stay during backup", store.resolve(pinned))
            assertNotNull("Pinned orphan must stay during backup", store.resolve(orphan))
            assertNull("Unreferenced unpinned original must be deleted", store.resolve(orphanOrig))

            // Close pin1: `orphan` is now unpinned, but `pinned` is still held by pin2.
            pin1.close()
            store.sweep(referenced = { setOf(kept, keptOrig) }, canSweepNow = { true })
            assertNull("Unpinned orphan must be deleted after pin1 closes", store.resolve(orphan))
            assertNotNull("File still held by pin2 must remain", store.resolve(pinned))
        } finally {
            pin1.close()
            pin2.close()
        }

        // After all pins close, `pinned` is no longer protected and must be swept.
        store.sweep(referenced = { setOf(kept, keptOrig) }, canSweepNow = { true })
        assertNull("Unreferenced file must be deleted after backup pin closes", store.resolve(pinned))
        assertNotNull("Referenced text must still stay", store.resolve(kept))
        assertNotNull("Referenced original must still stay", store.resolve(keptOrig))
    }

    // ---- DistillMaterialService.selectedRanges ----

    private fun section(start: Int, end: Int, selected: Boolean, supplement: Boolean = false) =
        DistillMaterialSection(
            title = "",
            preview = "",
            level = 1,
            start = start,
            end = end,
            tokens = 1,
            supplement = supplement,
            selected = selected,
        )

    @Test
    fun selectedRangesMergesAdjacentSelectedAndSplitsOnUnselectedGaps() {
        val sections = listOf(
            section(0, 10, selected = false, supplement = true),
            section(10, 30, selected = true),
            section(30, 50, selected = true),
            section(50, 70, selected = false),
            section(70, 90, selected = true),
        )
        assertEquals(
            listOf(DistillTextRange(10, 50), DistillTextRange(70, 90)),
            DistillMaterialService.selectedRanges(sections),
        )
    }

    @Test
    fun selectedRangesHandlesEmptyAndAllSelectedAndAllUnselected() {
        assertTrue(DistillMaterialService.selectedRanges(emptyList()).isEmpty())

        val none = listOf(section(0, 20, selected = false), section(20, 40, selected = false))
        assertTrue(DistillMaterialService.selectedRanges(none).isEmpty())

        val all = listOf(section(0, 20, selected = true), section(20, 40, selected = true))
        assertEquals(listOf(DistillTextRange(0, 40)), DistillMaterialService.selectedRanges(all))

        // Empty volume header (start == end) is skipped and must not break merging of adjacent selected chapters.
        val withEmptyVolume = listOf(
            section(0, 0, selected = true),
            section(0, 20, selected = true),
            section(20, 20, selected = false),
            section(20, 50, selected = true),
            section(50, 50, selected = true),
        )
        assertEquals(
            listOf(DistillTextRange(0, 50)),
            DistillMaterialService.selectedRanges(withEmptyVolume),
        )
    }
}

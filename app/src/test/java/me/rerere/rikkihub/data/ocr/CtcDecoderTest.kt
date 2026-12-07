package me.rerere.rikkihub.data.ocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.FloatBuffer

class CtcDecoderTest {
    private val dict = listOf("a", "b", "c", " ")

    private fun buildLogits(steps: List<Pair<Int, Float>>, numClasses: Int): FloatArray {
        val out = FloatArray(steps.size * numClasses) { 0.01f }
        for ((t, pair) in steps.withIndex()) {
            val (classIdx, prob) = pair
            out[t * numClasses + classIdx] = prob
        }
        return out
    }

    @Test
    fun collapsesConsecutiveDuplicatesAndBlankBreaksRepetition() {
        // Class mapping: 0=blank, 1='a', 2='b', 3='c', 4=' '
        val steps = listOf(
            0 to 0.99f,
            1 to 0.90f,
            1 to 0.85f, // consecutive duplicate collapsed
            0 to 0.99f, // blank breaks repetition
            1 to 0.80f, // second 'a' emitted
            2 to 0.95f,
            2 to 0.92f, // consecutive duplicate collapsed
            4 to 0.88f, // space
            3 to 0.95f,
        )
        val numClasses = 5
        val logits = buildLogits(steps, numClasses)

        val result = CtcDecoder.decode(
            output = logits,
            shape = longArrayOf(1L, steps.size.toLong(), numClasses.toLong()),
            characterList = dict,
        )

        assertNotNull(result)
        assertEquals("aab c", result!!.text)
        val expectedConfidence = (0.90f + 0.80f + 0.95f + 0.88f + 0.95f) / 5f
        assertEquals(expectedConfidence, result.confidence, 1e-5f)
    }

    @Test
    fun filtersResultsBelowConfidenceThreshold() {
        val numClasses = 5
        val lowConfidence = buildLogits(listOf(1 to 0.45f, 2 to 0.50f), numClasses)
        val highConfidence = buildLogits(listOf(1 to 0.50f, 2 to 0.52f), numClasses)

        assertNull(
            CtcDecoder.decode(
                output = lowConfidence,
                shape = longArrayOf(1L, 2L, numClasses.toLong()),
                characterList = dict,
            ),
        )

        val kept = CtcDecoder.decode(
            output = highConfidence,
            shape = longArrayOf(1L, 2L, numClasses.toLong()),
            characterList = dict,
        )
        assertNotNull(kept)
        assertEquals("ab", kept!!.text)
        assertEquals(0.51f, kept.confidence, 1e-5f)
    }

    @Test
    fun filtersBlankOnlyAndWhitespaceOnlyOutputs() {
        val numClasses = 5
        val allBlank = buildLogits(listOf(0 to 0.99f, 0 to 0.98f), numClasses)
        val onlySpace = buildLogits(listOf(4 to 0.95f, 0 to 0.99f, 4 to 0.92f), numClasses)

        assertNull(CtcDecoder.decode(allBlank, longArrayOf(1L, 2L, numClasses.toLong()), dict))
        assertNull(CtcDecoder.decode(onlySpace, longArrayOf(1L, 3L, numClasses.toLong()), dict))
    }

    @Test
    fun ignoresOutOfRangeClassIndicesSafely() {
        // numClasses > dict.size + 1 (e.g. model output padding classes)
        val numClasses = 8
        val steps = listOf(
            1 to 0.90f,
            6 to 0.99f, // out-of-range class, must be ignored without crash
            7 to 0.99f, // out-of-range class
            2 to 0.80f,
        )
        val logits = buildLogits(steps, numClasses)

        val result = CtcDecoder.decode(
            output = logits,
            shape = longArrayOf(1L, steps.size.toLong(), numClasses.toLong()),
            characterList = dict,
        )

        assertNotNull(result)
        assertEquals("ab", result!!.text)
        assertEquals(0.85f, result.confidence, 1e-5f)
    }

    @Test
    fun decodesDirectlyFromFloatBufferWithReusableRowBuffer() {
        val numClasses = 5
        val reusableRow = FloatArray(numClasses)
        val buf1 = FloatBuffer.wrap(buildLogits(listOf(1 to 0.92f, 2 to 0.88f), numClasses))
        val buf2 = FloatBuffer.wrap(buildLogits(listOf(3 to 0.96f, 0 to 0.99f, 3 to 0.94f), numClasses))
        buf1.position(3) // caller position must not break rewind on duplicate

        val res1 = CtcDecoder.decode(buf1, longArrayOf(1L, 2L, numClasses.toLong()), dict, reusableRow)
        val res2 = CtcDecoder.decode(buf2, longArrayOf(1L, 3L, numClasses.toLong()), dict, reusableRow)

        assertEquals(3, buf1.position())
        assertEquals("ab", res1?.text)
        assertEquals("cc", res2?.text)
    }
}

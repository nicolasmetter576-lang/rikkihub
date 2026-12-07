package me.rerere.rikkihub.data.ocr

import java.nio.FloatBuffer

data class CtcDecodeResult(
    val text: String,
    val confidence: Float,
)

object CtcDecoder {
    const val DEFAULT_SCORE_THRESHOLD = 0.5f
    private const val BLANK_INDEX = 0

    /**
     * Decodes a single `[1, timeSteps, numClasses]` CTC probability tensor directly from
     * [buffer] one timestep row at a time using a reusable [rowBuffer] to avoid copying
     * the full `[T, C]` tensor into the JVM heap.
     */
    fun decode(
        buffer: FloatBuffer,
        shape: LongArray,
        characterList: List<String>,
        rowBuffer: FloatArray? = null,
        scoreThreshold: Float = DEFAULT_SCORE_THRESHOLD,
    ): CtcDecodeResult? {
        require(shape.size == 3) { "Expected 3D CTC output tensor [B, T, C], got ${shape.contentToString()}" }
        val timeSteps = shape[1].toInt()
        val numClasses = shape[2].toInt()
        if (timeSteps <= 0 || numClasses <= 0) return null

        val readBuf = buffer.duplicate()
        readBuf.rewind()
        if (timeSteps.toLong() * numClasses.toLong() > readBuf.remaining().toLong()) return null

        val row = if (rowBuffer != null && rowBuffer.size >= numClasses) {
            rowBuffer
        } else {
            FloatArray(numClasses)
        }

        val sb = StringBuilder()
        var sumProb = 0.0
        var keptCount = 0
        var prevIdx = -1

        for (t in 0 until timeSteps) {
            readBuf.get(row, 0, numClasses)
            var maxIdx = 0
            var maxVal = row[0]
            for (c in 1 until numClasses) {
                val v = row[c]
                if (v > maxVal) {
                    maxVal = v
                    maxIdx = c
                }
            }

            if (maxIdx != BLANK_INDEX && maxIdx != prevIdx) {
                val charIdx = maxIdx - 1
                if (charIdx in characterList.indices) {
                    sb.append(characterList[charIdx])
                    sumProb += maxVal
                    keptCount++
                }
            }
            prevIdx = maxIdx
        }

        if (keptCount == 0) return null
        val confidence = (sumProb / keptCount).toFloat()
        val text = sb.toString()
        if (text.isBlank() || confidence < scoreThreshold) return null
        return CtcDecodeResult(text = text, confidence = confidence)
    }

    fun decode(
        output: FloatArray,
        shape: LongArray,
        characterList: List<String>,
        rowBuffer: FloatArray? = null,
        scoreThreshold: Float = DEFAULT_SCORE_THRESHOLD,
    ): CtcDecodeResult? = decode(
        buffer = FloatBuffer.wrap(output),
        shape = shape,
        characterList = characterList,
        rowBuffer = rowBuffer,
        scoreThreshold = scoreThreshold,
    )
}

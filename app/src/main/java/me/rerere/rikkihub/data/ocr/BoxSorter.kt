package me.rerere.rikkihub.data.ocr

import kotlin.math.abs

object BoxSorter {
    const val ROW_THRESHOLD_Y = 10f

    fun <T> sortInReadingOrder(
        items: List<T>,
        topLeft: (T) -> OcrPoint,
    ): List<T> {
        if (items.size <= 1) return items

        val list = items.toMutableList()
        list.sortWith(compareBy<T>({ topLeft(it).y }, { topLeft(it).x }))

        // Adjacent bubble left-to-right within a 10px row band (avoids intransitive Comparator).
        for (i in 0 until list.size - 1) {
            var j = i
            while (j >= 0) {
                val next = list[j + 1]
                val curr = list[j]
                val nextPt = topLeft(next)
                val currPt = topLeft(curr)
                if (abs(nextPt.y - currPt.y) < ROW_THRESHOLD_Y && nextPt.x < currPt.x) {
                    list[j] = next
                    list[j + 1] = curr
                    j--
                } else {
                    break
                }
            }
        }
        return list
    }

    fun sortQuads(quads: List<List<OcrPoint>>): List<List<OcrPoint>> =
        sortInReadingOrder(quads) { it.firstOrNull() ?: OcrPoint(0f, 0f) }

    fun sortBlocks(blocks: List<OcrTextBlock>): List<OcrTextBlock> =
        sortInReadingOrder(blocks) { it.quad.firstOrNull() ?: OcrPoint(it.left, it.top) }

    fun joinOcrLines(blocks: List<OcrTextBlock>): String {
        val nonBlank = sortBlocks(blocks).filter { it.text.isNotBlank() }
        if (nonBlank.isEmpty()) return ""

        val sb = StringBuilder()
        var prev = nonBlank[0]
        sb.append(prev.text.trim())

        for (i in 1 until nonBlank.size) {
            val curr = nonBlank[i]
            if (isSameRow(prev, curr)) {
                sb.append(' ')
            } else {
                sb.append('\n')
            }
            sb.append(curr.text.trim())
            prev = curr
        }
        return sb.toString()
    }

    private fun isSameRow(prev: OcrTextBlock, next: OcrTextBlock): Boolean {
        if (next.left < prev.left) return false
        val prevH = prev.bottom - prev.top
        val nextH = next.bottom - next.top
        if (prevH <= 0f || nextH <= 0f) {
            return abs(next.top - prev.top) < ROW_THRESHOLD_Y
        }
        val overlap = minOf(prev.bottom, next.bottom) - maxOf(prev.top, next.top)
        if (overlap <= 0f) return false
        val minH = minOf(prevH, nextH)
        val maxH = maxOf(prevH, nextH)
        val centerDiff = abs((prev.top + prev.bottom) * 0.5f - (next.top + next.bottom) * 0.5f)
        return overlap >= 0.45f * minH || centerDiff <= 0.5f * maxH
    }
}

fun joinOcrLines(blocks: List<OcrTextBlock>): String = BoxSorter.joinOcrLines(blocks)

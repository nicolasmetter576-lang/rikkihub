package me.rerere.ai.util

import java.io.ByteArrayOutputStream

private val ICC_PROFILE = "ICC_PROFILE".toByteArray(Charsets.US_ASCII)

/**
 * 去掉 JPEG 里的拍摄信息（位置、机型、时间、缩略图、备注），画面数据逐字节保留。
 * 主图结束后附带的内容（动态照片的视频、HDR 增益图）一并丢弃。结构读不懂时返回 null。
 */
internal fun stripJpegMetadata(bytes: ByteArray): ByteArray? {
    if (bytes.size < 4 || bytes.u8(0) != 0xFF || bytes.u8(1) != 0xD8) return null
    val output = ByteArrayOutputStream(bytes.size)
    output.write(bytes, 0, 2)
    var position = 2
    while (position + 1 < bytes.size) {
        if (bytes.u8(position) != 0xFF) return null
        val marker = bytes.u8(position + 1)
        if (marker == 0xFF) { // 段前允许填充 0xFF
            position++
            continue
        }
        if (marker == 0xD9) {
            output.write(bytes, position, 2)
            return output.toByteArray()
        }
        if (position + 3 >= bytes.size) return null
        val end = position + 2 + (bytes.u8(position + 2) shl 8 or bytes.u8(position + 3))
        if (end < position + 4 || end > bytes.size) return null
        // APP0 是 JFIF 头，APP14 决定颜色转换，APP2 里的 ICC 决定色彩，都影响画面
        val keep = when (marker) {
            0xE0, 0xEE -> true
            0xE2 -> bytes.startsWith(ICC_PROFILE, position + 4)
            in 0xE1..0xEF, 0xFE -> false
            else -> true
        }
        if (keep) output.write(bytes, position, end - position)
        position = end
        if (marker == 0xDA) {
            // 扫描数据里 FF00 是转义，FFD0..FFD7 是重启标记，其余标记结束这段扫描
            var next = position
            while (next + 1 < bytes.size &&
                !(bytes.u8(next) == 0xFF && bytes.u8(next + 1).let { it != 0 && it != 0xFF && it !in 0xD0..0xD7 })
            ) next++
            if (next + 1 >= bytes.size) return null
            output.write(bytes, position, next - position)
            position = next
        }
    }
    return null
}

private val PNG_METADATA = setOf("eXIf", "tEXt", "zTXt", "iTXt", "tIME")

/** 去掉 PNG 里的文字、时间和拍摄信息块。结构读不懂时返回 null。 */
internal fun stripPngMetadata(bytes: ByteArray): ByteArray? {
    if (bytes.size < 8) return null
    val output = ByteArrayOutputStream(bytes.size)
    output.write(bytes, 0, 8)
    var position = 8
    while (position + 12 <= bytes.size) {
        val length = (0..3).fold(0L) { value, index -> value shl 8 or bytes.u8(position + index).toLong() }
        val end = position + 12 + length
        if (end > bytes.size) return null
        val type = String(bytes, position + 4, 4, Charsets.US_ASCII)
        if (type !in PNG_METADATA) output.write(bytes, position, (end - position).toInt())
        if (type == "IEND") return output.toByteArray()
        position = end.toInt()
    }
    return null
}

private fun ByteArray.u8(index: Int): Int = this[index].toInt() and 0xFF

private fun ByteArray.startsWith(prefix: ByteArray, offset: Int): Boolean =
    offset + prefix.size <= size && prefix.indices.all { this[offset + it] == prefix[it] }

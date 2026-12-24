package me.rerere.ai.util

import java.awt.Color
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.plugins.jpeg.JPEGImageWriteParam
import javax.imageio.stream.ImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream
import kotlin.math.sqrt

private const val JVM_MIN_SHRINK_EDGE = 512
private const val JVM_MIN_SHRINK_QUALITY = 60

object JvmImageCodec : PlatformImageCodec {

    override fun probeDimensions(file: File): Pair<Int, Int>? {
        if (!file.isFile) return null
        val header = runCatching {
            file.inputStream().use { input ->
                val buf = ByteArray(30)
                val read = readUpTo(input, buf)
                if (read > 0) buf.copyOf(read) else ByteArray(0)
            }
        }.getOrNull() ?: return null

        if (isRiffWebp(header)) {
            return parseWebpDimensions(header)
        }

        return runCatching {
            ImageIO.createImageInputStream(file)?.use { probeWithImageIO(it) }
        }.getOrNull()
    }

    override fun probeDimensions(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.isEmpty()) return null
        if (isRiffWebp(bytes)) {
            return parseWebpDimensions(bytes)
        }
        return runCatching {
            ImageIO.createImageInputStream(ByteArrayInputStream(bytes))?.use { probeWithImageIO(it) }
        }.getOrNull()
    }

    override fun readExifOrientation(file: File): Int {
        if (!file.isFile) return ExifOrientation.NORMAL
        return runCatching {
            file.inputStream().buffered().use { input ->
                readJpegExifOrientation(input)
            }
        }.getOrDefault(ExifOrientation.NORMAL)
    }

    override fun supportsDecode(mimeType: String): Boolean =
        ImageIO.getImageReadersByMIMEType(mimeType).hasNext()

    override fun renderImage(file: File, compression: ImageCompression, maxPixels: Long): ByteArray {
        val (srcWidth, srcHeight) = probeDimensions(file)
            ?: throw IllegalArgumentException("Failed to decode image: ${file.absolutePath}")
        val (fitWidth, fitHeight) = compression.fit(srcWidth, srcHeight)
        val (targetWidth, targetHeight) = fitImageSize(fitWidth, fitHeight, maxOf(fitWidth, fitHeight), maxPixels)

        val decoded = ImageIO.read(file)
            ?: throw IllegalArgumentException("Failed to decode image: ${file.absolutePath}")
        val scaled = if (decoded.width > targetWidth || decoded.height > targetHeight) {
            scaleBufferedImage(decoded, targetWidth, targetHeight)
        } else {
            decoded
        }
        val upright = applyExifTransform(scaled, mapExifOrientationToTransform(readExifOrientation(file)))
        return encodeBufferedImage(upright, compression)
    }

    private fun probeWithImageIO(stream: ImageInputStream): Pair<Int, Int>? {
        val readers = ImageIO.getImageReaders(stream)
        if (!readers.hasNext()) return null
        val reader = readers.next()
        return try {
            reader.input = stream
            val width = reader.getWidth(0)
            val height = reader.getHeight(0)
            if (width > 0 && height > 0) width to height else null
        } finally {
            reader.dispose()
        }
    }

    private fun readUpTo(input: java.io.InputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val n = input.read(buffer, total, buffer.size - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private fun isRiffWebp(bytes: ByteArray): Boolean =
        bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() &&
            bytes[11] == 'P'.code.toByte()

    internal fun parseWebpDimensions(bytes: ByteArray): Pair<Int, Int>? {
        if (!isRiffWebp(bytes) || bytes.size < 20) return null
        val fourCC = String(bytes, 12, 4, Charsets.US_ASCII)
        return when (fourCC) {
            "VP8 " -> {
                if (bytes.size < 30) return null
                // Still images are keyframes (bit 0 == 0) with 3-byte start code 9D 01 2A.
                if ((bytes[20].toInt() and 0x01) != 0) return null
                if (bytes.u8(23) != 0x9D || bytes.u8(24) != 0x01 || bytes.u8(25) != 0x2A) return null
                val width = (bytes.u8(26) or (bytes.u8(27) shl 8)) and 0x3FFF
                val height = (bytes.u8(28) or (bytes.u8(29) shl 8)) and 0x3FFF
                if (width > 0 && height > 0) width to height else null
            }

            "VP8L" -> {
                if (bytes.size < 25) return null
                if (bytes.u8(20) != 0x2F) return null
                val bits = bytes.u8(21) or
                    (bytes.u8(22) shl 8) or
                    (bytes.u8(23) shl 16) or
                    (bytes.u8(24) shl 24)
                val width = (bits and 0x3FFF) + 1
                val height = ((bits ushr 14) and 0x3FFF) + 1
                if (width > 0 && height > 0) width to height else null
            }

            "VP8X" -> {
                if (bytes.size < 30) return null
                val chunkSize = bytes.u8(16) or
                    (bytes.u8(17) shl 8) or
                    (bytes.u8(18) shl 16) or
                    (bytes.u8(19) shl 24)
                if (chunkSize < 10) return null
                val width = (bytes.u8(24) or (bytes.u8(25) shl 8) or (bytes.u8(26) shl 16)) + 1
                val height = (bytes.u8(27) or (bytes.u8(28) shl 8) or (bytes.u8(29) shl 16)) + 1
                if (width > 0 && height > 0) width to height else null
            }

            else -> null
        }
    }

    private fun readJpegExifOrientation(input: java.io.InputStream): Int {
        if (input.read() != 0xFF || input.read() != 0xD8) return ExifOrientation.NORMAL
        while (true) {
            var b = input.read()
            if (b != 0xFF) return ExifOrientation.NORMAL
            while (b == 0xFF) b = input.read()
            if (b < 0 || b == 0xD9 || b == 0xDA) return ExifOrientation.NORMAL
            val hi = input.read()
            val lo = input.read()
            if (hi < 0 || lo < 0) return ExifOrientation.NORMAL
            val segmentLength = (hi shl 8) or lo
            if (segmentLength < 2) return ExifOrientation.NORMAL
            val payloadLen = segmentLength - 2
            if (b == 0xE1 && payloadLen >= 14) {
                val payload = ByteArray(payloadLen)
                if (readUpTo(input, payload) != payloadLen) return ExifOrientation.NORMAL
                parseExifApp1Orientation(payload)?.let { return it }
            } else {
                var remaining = payloadLen.toLong()
                while (remaining > 0) {
                    val skipped = input.skip(remaining)
                    if (skipped <= 0) {
                        if (input.read() < 0) return ExifOrientation.NORMAL
                        remaining--
                    } else {
                        remaining -= skipped
                    }
                }
            }
        }
    }

    private fun parseExifApp1Orientation(payload: ByteArray): Int? {
        if (payload.size < 14) return null
        if (payload[0] != 'E'.code.toByte() || payload[1] != 'x'.code.toByte() ||
            payload[2] != 'i'.code.toByte() || payload[3] != 'f'.code.toByte() ||
            payload[4] != 0.toByte() || payload[5] != 0.toByte()
        ) return null
        val tiff = 6
        val littleEndian = when {
            payload[tiff] == 'I'.code.toByte() && payload[tiff + 1] == 'I'.code.toByte() -> true
            payload[tiff] == 'M'.code.toByte() && payload[tiff + 1] == 'M'.code.toByte() -> false
            else -> return null
        }
        fun u16(offset: Int): Int = if (littleEndian) {
            payload.u8(offset) or (payload.u8(offset + 1) shl 8)
        } else {
            (payload.u8(offset) shl 8) or payload.u8(offset + 1)
        }
        fun u32(offset: Int): Long = if (littleEndian) {
            payload.u8(offset).toLong() or
                (payload.u8(offset + 1).toLong() shl 8) or
                (payload.u8(offset + 2).toLong() shl 16) or
                (payload.u8(offset + 3).toLong() shl 24)
        } else {
            (payload.u8(offset).toLong() shl 24) or
                (payload.u8(offset + 1).toLong() shl 16) or
                (payload.u8(offset + 2).toLong() shl 8) or
                payload.u8(offset + 3).toLong()
        }
        if (u16(tiff + 2) != 42) return null
        val ifdOffset = u32(tiff + 4)
        if (ifdOffset < 8 || tiff + ifdOffset + 2 > payload.size) return null
        val ifdStart = (tiff + ifdOffset).toInt()
        val entryCount = u16(ifdStart)
        for (i in 0 until entryCount) {
            val entry = ifdStart + 2 + i * 12
            if (entry + 12 > payload.size) break
            val tag = u16(entry)
            if (tag == 0x0112) {
                val value = u16(entry + 8)
                return if (value in ExifOrientation.NORMAL..ExifOrientation.ROTATE_270) value else null
            }
        }
        return null
    }

    private fun scaleBufferedImage(source: BufferedImage, targetWidth: Int, targetHeight: Int): BufferedImage {
        val type = if (source.colorModel.hasAlpha()) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB
        val dest = BufferedImage(targetWidth, targetHeight, type)
        val g = dest.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.drawImage(source, 0, 0, targetWidth, targetHeight, null)
        } finally {
            g.dispose()
        }
        return dest
    }

    private fun applyExifTransform(source: BufferedImage, transform: ExifTransformType): BufferedImage {
        if (transform == ExifTransformType.NONE) return source
        val w = source.width
        val h = source.height
        val (outW, outH, at) = when (transform) {
            ExifTransformType.NONE -> return source
            ExifTransformType.FLIP_HORIZONTAL ->
                Triple(w, h, AffineTransform(-1.0, 0.0, 0.0, 1.0, w.toDouble(), 0.0))
            ExifTransformType.ROTATE_180 ->
                Triple(w, h, AffineTransform(-1.0, 0.0, 0.0, -1.0, w.toDouble(), h.toDouble()))
            ExifTransformType.FLIP_VERTICAL ->
                Triple(w, h, AffineTransform(1.0, 0.0, 0.0, -1.0, 0.0, h.toDouble()))
            ExifTransformType.TRANSPOSE ->
                Triple(h, w, AffineTransform(0.0, 1.0, 1.0, 0.0, 0.0, 0.0))
            ExifTransformType.ROTATE_90 ->
                Triple(h, w, AffineTransform(0.0, 1.0, -1.0, 0.0, h.toDouble(), 0.0))
            ExifTransformType.TRANSVERSE ->
                Triple(h, w, AffineTransform(0.0, -1.0, -1.0, 0.0, h.toDouble(), w.toDouble()))
            ExifTransformType.ROTATE_270 ->
                Triple(h, w, AffineTransform(0.0, -1.0, 1.0, 0.0, 0.0, w.toDouble()))
        }
        val type = if (source.colorModel.hasAlpha()) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB
        val dest = BufferedImage(outW, outH, type)
        val g = dest.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g.drawImage(source, at, null)
        } finally {
            g.dispose()
        }
        return dest
    }

    private fun BufferedImage.hasTransparentPixels(): Boolean {
        if (!colorModel.hasAlpha()) return false
        val row = IntArray(width)
        for (y in 0 until height) {
            getRGB(0, y, width, 1, row, 0, width)
            if (row.any { (it ushr 24) != 0xFF }) return true
        }
        return false
    }

    private fun flattenOnWhite(source: BufferedImage): BufferedImage {
        if (!source.colorModel.hasAlpha() && source.type == BufferedImage.TYPE_INT_RGB) return source
        val flat = BufferedImage(source.width, source.height, BufferedImage.TYPE_INT_RGB)
        val g = flat.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, source.width, source.height)
            g.drawImage(source, 0, 0, null)
        } finally {
            g.dispose()
        }
        return flat
    }

    private fun encodeBufferedImage(source: BufferedImage, compression: ImageCompression): ByteArray {
        val transparent = source.hasTransparentPixels()
        val format = when (compression.format) {
            ImageSendFormat.AUTO -> if (transparent) ImageSendFormat.PNG else ImageSendFormat.JPEG
            ImageSendFormat.WEBP -> if (ImageIO.getImageWritersByMIMEType("image/webp").hasNext()) {
                ImageSendFormat.WEBP
            } else {
                if (transparent) ImageSendFormat.PNG else ImageSendFormat.JPEG
            }
            else -> compression.format
        }
        var current = if (format == ImageSendFormat.JPEG) flattenOnWhite(source) else source
        val limit = compression.maxKilobytes * 1024L
        var quality = compression.quality

        while (true) {
            val encoded = encodeOnce(current, format, quality)
            if (limit <= 0 || encoded.size <= limit || maxOf(current.width, current.height) <= JVM_MIN_SHRINK_EDGE) {
                return encoded
            }
            if (format != ImageSendFormat.PNG && quality > JVM_MIN_SHRINK_QUALITY) {
                quality = (quality - 10).coerceAtLeast(JVM_MIN_SHRINK_QUALITY)
                continue
            }
            val scale = sqrt(limit.toDouble() / encoded.size).coerceIn(0.5, 0.9)
            current = scaleBufferedImage(
                current,
                (current.width * scale).toInt().coerceAtLeast(1),
                (current.height * scale).toInt().coerceAtLeast(1),
            )
            if (format == ImageSendFormat.JPEG) {
                current = flattenOnWhite(current)
            }
        }
    }

    private fun encodeOnce(image: BufferedImage, format: ImageSendFormat, quality: Int): ByteArray {
        val output = ByteArrayOutputStream()
        when (format) {
            ImageSendFormat.PNG -> {
                check(ImageIO.write(image, "png", output)) { "Failed to compress PNG image" }
            }

            ImageSendFormat.AUTO, ImageSendFormat.JPEG -> {
                val writers = ImageIO.getImageWritersByFormatName("jpeg")
                check(writers.hasNext()) { "No JPEG image writer available" }
                val writer = writers.next()
                try {
                    val param = JPEGImageWriteParam(null).apply {
                        compressionMode = ImageWriteParam.MODE_EXPLICIT
                        compressionQuality = (quality.coerceIn(1, 100) / 100f)
                    }
                    MemoryCacheImageOutputStream(output).use { ios ->
                        writer.output = ios
                        writer.write(null, IIOImage(image, null, null), param)
                    }
                } finally {
                    writer.dispose()
                }
            }

            ImageSendFormat.WEBP -> {
                val writers = ImageIO.getImageWritersByMIMEType("image/webp")
                check(writers.hasNext()) { "No WebP image writer available" }
                val writer = writers.next()
                try {
                    val param = writer.defaultWriteParam.apply {
                        if (canWriteCompressed()) {
                            compressionMode = ImageWriteParam.MODE_EXPLICIT
                            compressionQuality = (quality.coerceIn(1, 100) / 100f)
                        }
                    }
                    MemoryCacheImageOutputStream(output).use { ios ->
                        writer.output = ios
                        writer.write(null, IIOImage(image, null, null), param)
                    }
                } finally {
                    writer.dispose()
                }
            }
        }
        return output.toByteArray()
    }

    private fun ByteArray.u8(index: Int): Int = this[index].toInt() and 0xFF
}

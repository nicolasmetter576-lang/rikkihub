package me.rerere.ai.util

import java.io.File

internal object ExifOrientation {
    const val UNDEFINED = 0
    const val NORMAL = 1
    const val FLIP_HORIZONTAL = 2
    const val ROTATE_180 = 3
    const val FLIP_VERTICAL = 4
    const val TRANSPOSE = 5
    const val ROTATE_90 = 6
    const val TRANSVERSE = 7
    const val ROTATE_270 = 8
}

interface PlatformImageCodec {
    fun probeDimensions(file: File): Pair<Int, Int>?
    fun probeDimensions(bytes: ByteArray): Pair<Int, Int>?
    fun readExifOrientation(file: File): Int
    fun supportsDecode(mimeType: String): Boolean
    fun renderImage(file: File, compression: ImageCompression, maxPixels: Long): ByteArray
}

object PlatformImageCodecs {
    @Volatile
    private var installed: PlatformImageCodec? = null

    val current: PlatformImageCodec
        get() = installed ?: JvmImageCodec

    fun install(codec: PlatformImageCodec) {
        installed = codec
    }
}

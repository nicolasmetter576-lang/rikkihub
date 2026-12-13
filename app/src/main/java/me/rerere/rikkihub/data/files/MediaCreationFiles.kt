package me.rerere.rikkihub.data.files

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Log
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.toBitmap
import me.rerere.mediagen.model.ImageRole
import me.rerere.rikkihub.utils.ImageUtils
import java.io.File
import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

/**
 * 媒体创作用到的本地媒体处理：把相册里的素材导入应用目录、读取尺寸、抽取视频帧。
 * 都是阻塞调用，需要在 IO 线程使用。
 */
object MediaCreationFiles {
    data class MediaInfo(
        val width: Int,
        val height: Int,
        val durationSeconds: Double? = null,
    )

    /**
     * 解码并按 EXIF 摆正后重新编码：各家接口对 HEIC、超大尺寸和 EXIF 方向的处理不一致，统一成它们都接受的格式。
     */
    fun importImage(context: Context, uri: Uri, dir: File): File {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        // 长边缩到 MAX_IMAGE_SIZE 以内，避免超大照片解码时占满内存
        var sampleSize = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sampleSize > MAX_IMAGE_SIZE) sampleSize *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val decoded = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
            ?: error("无法读取图片")
        val bitmap = ImageUtils.correctImageOrientation(context, uri, decoded)
        try {
            // 带透明通道的图片保留 PNG，其余用 JPEG 控制体积
            val (format, extension) = if (bitmap.hasAlpha()) {
                Bitmap.CompressFormat.PNG to "png"
            } else {
                Bitmap.CompressFormat.JPEG to "jpg"
            }
            dir.mkdirs()
            return File(dir, "${Uuid.random()}.$extension").also { file ->
                file.outputStream().use { bitmap.compress(format, JPEG_QUALITY, it) }
            }
        } finally {
            bitmap.recycle()
        }
    }

    /** 编辑接口只收静态位图。保留原产出，草稿使用 GIF 首帧或 SVG 的渲染副本。 */
    suspend fun rasterizeReference(context: Context, source: File, target: File) {
        val bitmap = if (source.extension.equals("gif", true)) {
            checkNotNull(BitmapFactory.decodeFile(source.absolutePath))
        } else {
            val request = ImageRequest.Builder(context)
                .data(source)
                .size(2048, 2048)
                .allowHardware(false)
                .build()
            checkNotNull(SingletonImageLoader.get(context).execute(request).image).toBitmap()
        }
        target.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    /** 画板会缩小大图，提交的透明图层必须还原到原图的像素尺寸。 */
    fun saveEditLayer(ink: Bitmap, role: ImageRole, source: File, target: File) {
        val size = checkNotNull(imageInfo(source))
        if (role == ImageRole.MASK) {
            // 蒙版透明处才是要修改的区域。半透明笔刷也要涂出完全透明的像素。
            val pixels = IntArray(ink.width)
            for (y in 0 until ink.height) {
                ink.getPixels(pixels, 0, ink.width, 0, y, ink.width, 1)
                for (x in pixels.indices) pixels[x] = if (pixels[x] ushr 24 == 0) -1 else 0
                ink.setPixels(pixels, 0, ink.width, 0, y, ink.width, 1)
            }
        }
        val layer = Bitmap.createScaledBitmap(ink, size.width, size.height, role != ImageRole.MASK)
        try {
            target.outputStream().use { check(layer.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            if (layer !== ink) layer.recycle()
        }
    }

    fun maskOverlay(source: File, mask: File): Bitmap? {
        val size = imageInfo(source) ?: return null
        if (imageInfo(mask) != size) return null
        val options = BitmapFactory.Options().apply {
            inMutable = true
            inSampleSize = 1
            while (maxOf(size.width, size.height) / inSampleSize > 1024) inSampleSize *= 2
        }
        val base = BitmapFactory.decodeFile(source.path, options) ?: return null
        val layer = BitmapFactory.decodeFile(mask.path, options) ?: run {
            base.recycle()
            return null
        }
        try {
            val row = IntArray(layer.width)
            for (y in 0 until layer.height) {
                layer.getPixels(row, 0, row.size, 0, y, row.size, 1)
                for (x in row.indices) {
                    val opacity = (255 - (row[x] ushr 24)) * 2 / 3
                    row[x] = (opacity shl 24) or 0xFF3050
                }
                layer.setPixels(row, 0, row.size, 0, y, row.size, 1)
            }
            Canvas(base).drawBitmap(layer, null, Rect(0, 0, base.width, base.height), null)
            return base
        } finally {
            layer.recycle()
        }
    }

    fun validEditLayer(source: File, overlay: File, role: ImageRole): Boolean {
        val size = imageInfo(source) ?: return false
        if (size.width.toLong() * size.height > 16_777_216 || !overlay.extension.equals("png", true) ||
            overlay.length() > 50_000_000 || imageInfo(overlay) != size
        ) return false
        val bitmap = BitmapFactory.decodeFile(overlay.absolutePath) ?: return false
        try {
            if (!bitmap.hasAlpha()) return false
            val row = IntArray(size.width)
            var transparent = false
            var marked = false
            for (y in 0 until size.height) {
                bitmap.getPixels(row, 0, size.width, 0, y, size.width, 1)
                for (pixel in row) {
                    if (pixel ushr 24 == 0) transparent = true else marked = true
                }
                if (transparent && (marked || role == ImageRole.MASK)) return true
            }
            return false
        } finally {
            bitmap.recycle()
        }
    }

    fun importVideo(context: Context, uri: Uri, dir: File): File {
        val extension = when (context.contentResolver.getType(uri)?.lowercase()) {
            "video/quicktime" -> "mov"
            "video/webm" -> "webm"
            else -> "mp4"
        }
        dir.mkdirs()
        val file = File(dir, "${Uuid.random()}.$extension")
        val input = context.contentResolver.openInputStream(uri) ?: error("无法读取视频")
        input.use { source -> file.outputStream().use { source.copyTo(it) } }
        return file
    }

    fun imageInfo(file: File): MediaInfo? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        return MediaInfo(width = bounds.outWidth, height = bounds.outHeight)
    }

    fun videoInfo(file: File): MediaInfo? = file.withRetriever { retriever ->
        val width = retriever.metadataInt(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH) ?: return@withRetriever null
        val height = retriever.metadataInt(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT) ?: return@withRetriever null
        val rotated = retriever.metadataInt(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) in listOf(90, 270)
        MediaInfo(
            width = if (rotated) height else width,
            height = if (rotated) width else height,
            durationSeconds = retriever.metadataInt(MediaMetadataRetriever.METADATA_KEY_DURATION)?.let { it / 1000.0 },
        )
    }

    /**
     * 把视频的第一帧或最后一帧存成 JPEG，抽不出来时返回 false。
     */
    fun extractFrame(video: File, target: File, last: Boolean): Boolean = video.withRetriever { retriever ->
        val bitmap = if (last) retriever.lastFrame() else retriever.getFrameAtTime(0)
        bitmap ?: return@withRetriever false
        try {
            target.parentFile?.mkdirs()
            target.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
        } finally {
            bitmap.recycle()
        }
    } ?: false

    /** 视频第一帧的缩略图，给没有封面文件的视频素材显示用。 */
    fun videoThumbnail(file: File, size: Int = 256): Bitmap? = file.withRetriever { retriever ->
        extractScaledFrame(retriever, size)
    }

    /**
     * 带磁盘 LRU 缓存的无封面视频缩略图（WebP，长边 <= 320px，总目录上限 16 MiB）。
     * 命中直接返回缓存文件供 Coil [AsyncImage] 复用内存与 Bitmap 池，避免列表滚动反复解码 MP4。
     */
    fun cachedVideoThumbnail(cacheDir: File, videoFile: File): File? {
        if (!videoFile.isFile) return null
        val thumbDir = File(cacheDir, VIDEO_THUMBS_DIR)
        val key = sha256("${videoFile.absolutePath}|${videoFile.length()}|${videoFile.lastModified()}").take(32)
        val target = File(thumbDir, "$key.webp")
        if (target.isFile && target.length() > 0L) {
            target.setLastModified(System.currentTimeMillis())
            return target
        }
        val bitmap = videoFile.withRetriever { retriever ->
            extractScaledFrame(retriever, VIDEO_THUMB_MAX_EDGE)
        } ?: return null
        try {
            thumbDir.mkdirs()
            val temp = File.createTempFile("tmp_", PARTIAL_SUFFIX, thumbDir)
            try {
                temp.outputStream().use { out ->
                    check(bitmap.compress(FileUtils.lossyWebpFormat(), VIDEO_THUMB_WEBP_QUALITY, out)) {
                        "Failed to encode video thumbnail"
                    }
                }
                if (!temp.renameTo(target)) {
                    target.delete()
                    check(temp.renameTo(target)) { "Failed to move video thumbnail to $target" }
                }
            } finally {
                temp.delete()
            }
            trimVideoThumbs(thumbDir)
            return target
        } catch (e: Exception) {
            Log.w(TAG, "cachedVideoThumbnail: failed for ${videoFile.absolutePath}", e)
            return null
        } finally {
            bitmap.recycle()
        }
    }

    private fun extractScaledFrame(retriever: MediaMetadataRetriever, maxEdge: Int): Bitmap? {
        val rawWidth = retriever.metadataInt(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
        val rawHeight = retriever.metadataInt(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
        val rotated = retriever.metadataInt(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) in listOf(90, 270)
        val orientedWidth = if (rotated) rawHeight else rawWidth
        val orientedHeight = if (rotated) rawWidth else rawHeight

        val frame = if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 &&
            orientedWidth != null && orientedWidth > 0 &&
            orientedHeight != null && orientedHeight > 0
        ) {
            val scale = minOf(1f, maxEdge.toFloat() / max(orientedWidth, orientedHeight))
            val dstW = (orientedWidth * scale).roundToInt().coerceAtLeast(1)
            val dstH = (orientedHeight * scale).roundToInt().coerceAtLeast(1)
            retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, dstW, dstH)
                ?: retriever.getFrameAtTime(0)
        } else {
            retriever.getFrameAtTime(0)
        } ?: return null

        val longest = max(frame.width, frame.height)
        if (longest <= maxEdge || longest <= 0) return frame
        val scale = maxEdge.toFloat() / longest
        val dstW = (frame.width * scale).roundToInt().coerceAtLeast(1)
        val dstH = (frame.height * scale).roundToInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(frame, dstW, dstH, true)
        if (scaled !== frame) frame.recycle()
        return scaled
    }

    @Synchronized
    private fun trimVideoThumbs(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile && it.extension == "webp" } ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_VIDEO_THUMB_CACHE_BYTES) return
        val byLastUsed = files.map { it to it.lastModified() }.sortedBy { it.second }
        for ((file, _) in byLastUsed) {
            if (total <= MAX_VIDEO_THUMB_CACHE_BYTES) break
            val size = file.length()
            if (file.delete()) total -= size
        }
    }

    private fun sha256(input: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun MediaMetadataRetriever.lastFrame(): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val frameCount = metadataInt(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
            if (frameCount != null && frameCount > 0) {
                runCatching { getFrameAtIndex(frameCount - 1) }.getOrNull()?.let { return it }
            }
        }
        val durationUs = (metadataInt(MediaMetadataRetriever.METADATA_KEY_DURATION) ?: return null) * 1000L
        return getFrameAtTime(durationUs, MediaMetadataRetriever.OPTION_CLOSEST)
            ?: getFrameAtTime(durationUs, MediaMetadataRetriever.OPTION_PREVIOUS_SYNC)
    }

    private fun MediaMetadataRetriever.metadataInt(key: Int): Int? = extractMetadata(key)?.toIntOrNull()

    private fun <T> File.withRetriever(block: (MediaMetadataRetriever) -> T): T? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(absolutePath)
            block(retriever)
        } catch (e: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** 还没下载完的结果文件带这个后缀，下载完成后改名去掉。 */
    const val PARTIAL_SUFFIX = ".part"

    private const val TAG = "MediaCreationFiles"
    private const val VIDEO_THUMBS_DIR = "video_thumbs"
    private const val VIDEO_THUMB_MAX_EDGE = 320
    private const val VIDEO_THUMB_WEBP_QUALITY = 85
    private const val MAX_VIDEO_THUMB_CACHE_BYTES = 16L * 1024 * 1024
    private const val MAX_IMAGE_SIZE = 4096
    private const val JPEG_QUALITY = 95
}

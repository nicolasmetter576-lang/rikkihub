package me.rerere.rikkihub.data.files

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import java.io.File
import java.io.IOException
import kotlin.math.max
import kotlin.math.roundToInt

/** 单次局部编辑的坐标变换。底图和蒙版共用同一个裁剪框及处理画布。 */
internal class MaskedEdit(
    private val source: File,
    private val mask: File,
    resolution: String?,
) {
    val size = resolution?.takeUnless { it.equals("auto", ignoreCase = true) } ?: "1024x1024"
    private val width = size.substringBefore('x').toInt()
    private val height = size.substringAfter('x').toInt()
    private val original = checkNotNull(MediaCreationFiles.imageInfo(source))
    private val crop = selectionBounds().apply {
        val padding = (minOf(width(), height()) * 0.1f).roundToInt().coerceAtLeast(1)
        inset(-padding, -padding)
    }
    private val content = RectF().also {
        val scale = minOf(width.toFloat() / crop.width(), height.toFloat() / crop.height())
        val dx = (width - crop.width() * scale) / 2
        val dy = (height - crop.height() * scale) / 2
        it.set(dx, dy, width - dx, height - dy)
    }

    private fun selectionBounds(): Rect {
        val bitmap = checkNotNull(BitmapFactory.decodeFile(mask.path))
        try {
            val row = IntArray(bitmap.width)
            val bounds = Rect()
            for (y in 0 until bitmap.height) {
                bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
                val left = row.indexOfFirst { Color.alpha(it) < 255 }
                if (left == -1) continue
                val right = row.indexOfLast { Color.alpha(it) < 255 }
                bounds.union(left, y, right + 1, y + 1)
            }
            return bounds
        } finally {
            bitmap.recycle()
        }
    }

    fun prepare(directory: File): List<String> {
        directory.mkdirs()
        val frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val transform = Matrix().apply { setRectToRect(RectF(crop), content, Matrix.ScaleToFit.FILL) }
            return listOf(source, mask).mapIndexed { index, input ->
                val isMask = index == 1
                val bitmap = checkNotNull(BitmapFactory.decodeFile(input.path))
                try {
                    frame.eraseColor(if (isMask) Color.WHITE else Color.TRANSPARENT)
                    val paint = Paint().apply {
                        isFilterBitmap = !isMask
                        xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC)
                    }
                    Canvas(frame).apply {
                        clipRect(content)
                        drawBitmap(bitmap, transform, paint)
                    }
                } finally {
                    bitmap.recycle()
                }
                val file = File(directory, "in_$index.png")
                file.outputStream().use { check(frame.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                file.absolutePath
            }
        } finally {
            frame.recycle()
        }
    }

    fun preview(patch: Bitmap): Bitmap {
        val sample = sampleSize(original.width, original.height)
        return composite(patch, sample) { bitmap, _ -> bitmap.copy(Bitmap.Config.ARGB_8888, false) }
    }

    /** 返回选区里原先可见的内容是否被全部清空。 */
    fun save(result: File, target: File): Boolean {
        val patch = BitmapFactory.decodeFile(result.path) ?: throw IOException("Unreadable image")
        return patch.usePixels {
            if (patch.width.toLong() * height != patch.height.toLong() * width) {
                throw IOException("Unexpected image aspect ratio")
            }
            composite(patch, 1) { bitmap, cleared ->
                target.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                cleared
            }
        }
    }

    private fun sampleSize(w: Int, h: Int): Int {
        var sample = 1
        while (max(w, h) / sample > 768) sample *= 2
        return sample
    }

    private inline fun <T> Bitmap.usePixels(block: () -> T): T = try {
        block()
    } finally {
        recycle()
    }

    private inline fun <T> composite(patch: Bitmap, sample: Int, emit: (Bitmap, Boolean) -> T): T {
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inMutable = true
        }
        val result = BitmapFactory.decodeFile(source.path, options) ?: throw IOException("Unreadable source")
        return result.usePixels {
            result.setHasAlpha(true)
            val sx = result.width.toFloat() / original.width
            val sy = result.height.toFloat() / original.height
            val projected = RectF(
                content.left * patch.width / width, content.top * patch.height / height,
                content.right * patch.width / width, content.bottom * patch.height / height,
            )
            val destination = RectF(crop.left * sx, crop.top * sy, crop.right * sx, crop.bottom * sy)
            val transform = Matrix().apply { setRectToRect(projected, destination, Matrix.ScaleToFit.FILL) }
            val cleared = blend(result, patch, transform, sample)
            emit(result, cleared)
        }
    }

    // 分条解码蒙版、投影结果，避免同时分配三张原图大小的位图。
    @Suppress("DEPRECATION")
    private fun blend(result: Bitmap, patch: Bitmap, transform: Matrix, sample: Int): Boolean {
        val w = result.width
        val h = result.height
        val strip = Bitmap.createBitmap(w, minOf(128, h), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(strip)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val old = IntArray(w)
        val edits = IntArray(w)
        val protection = IntArray(w * strip.height)
        var hadContent = false
        var hasContent = false
        val decoder = BitmapRegionDecoder.newInstance(mask.path, false)
        try {
            for (y in 0 until h step strip.height) {
                val rows = minOf(strip.height, h - y)
                val area = Rect(0, y * sample, original.width, minOf(original.height, (y + rows) * sample))
                val part = decoder.decodeRegion(area, BitmapFactory.Options().apply { inSampleSize = sample })
                    ?: throw IOException("Unreadable mask region")
                part.usePixels {
                    strip.eraseColor(Color.TRANSPARENT)
                    canvas.drawBitmap(part, null, Rect(0, 0, w, rows), null)
                }
                strip.getPixels(protection, 0, w, 0, 0, w, rows)
                strip.eraseColor(Color.TRANSPARENT)
                canvas.save()
                canvas.translate(0f, -y.toFloat())
                canvas.drawBitmap(patch, transform, paint)
                canvas.restore()
                for (line in 0 until rows) {
                    result.getPixels(old, 0, w, 0, y + line, w, 1)
                    strip.getPixels(edits, 0, w, 0, line, w, 1)
                    for (x in 0 until w) {
                        val keep = Color.alpha(protection[line * w + x])
                        if (keep == 255) continue
                        hadContent = hadContent || Color.alpha(old[x]) != 0
                        old[x] = if (keep == 0) edits[x] else mix(old[x], edits[x], keep)
                        hasContent = hasContent || Color.alpha(old[x]) != 0
                    }
                    result.setPixels(old, 0, w, 0, y + line, w, 1)
                }
            }
        } finally {
            decoder.recycle()
            strip.recycle()
        }
        return hadContent && !hasContent
    }

    private fun mix(old: Int, edit: Int, keep: Int): Int {
        val a = Color.alpha(old) * keep
        val b = Color.alpha(edit) * (255 - keep)
        val sum = a + b
        if (sum == 0) return Color.TRANSPARENT
        fun channel(shift: Int) =
            (((old shr shift and 255) * a + (edit shr shift and 255) * b + sum / 2) / sum)
        return Color.argb((sum + 127) / 255, channel(16), channel(8), channel(0))
    }
}

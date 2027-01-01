package me.rerere.rikkihub.ui.theme

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.data.files.ReadingFiles
import java.lang.ref.WeakReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal data class ReadingPaper(
    val bg: Color,
    val ink: Color,
    val quote: Color,
    val link: Color,
    val select: Color,
    val caret: Color,
    val selectedInk: Color,
    val dark: Boolean,
    val guard: Boolean,
    val minContrast: Double,
    val minLuminance: Double,
    val maxLuminance: Double,
    val minRgb: Color = bg,
    val maxRgb: Color = bg,
    val weakest: Offset? = null,
    val opacity: Float = 0f,
    val strength: Float = 0f,
    val missingImage: Boolean = false,
    val rendering: Boolean = false,
    val bitmap: ImageBitmap? = null,
    val tiled: Boolean = false,
    val opaqueBitmap: Boolean = false,
    val sourceSize: IntSize = IntSize.Zero,
    internal val sharePreset: ReadingPreset? = null,
    internal val viewport: IntSize = IntSize.Zero,
) {
    val canShareImage get() = !rendering && sharePreset != null
}

private val linear = DoubleArray(256) {
    val channel = it / 255.0
    if (channel <= .04045) channel / 12.92 else ((channel + .055) / 1.055).pow(2.4)
}
private val red = DoubleArray(256) { linear[it] * .2126 }
private val green = DoubleArray(256) { linear[it] * .7152 }
private val blue = DoubleArray(256) { linear[it] * .0722 }

private fun luminance(rgb: Int) = red[rgb ushr 16 and 255] + green[rgb ushr 8 and 255] + blue[rgb and 255]

internal fun Color.readingLuminance(): Double = luminance(toArgb())

internal fun readingContrast(a: Double, b: Double): Double = (maxOf(a, b) + .05) / (minOf(a, b) + .05)

private fun Color.mixRgb(other: Color, weight: Float): Color {
    val from = toArgb()
    val to = other.toArgb()
    fun channel(shift: Int): Int {
        val v = (from ushr shift) and 255
        return (v + (((to ushr shift) and 255) - v) * weight).roundToInt()
    }
    return Color(channel(16), channel(8), channel(0))
}

internal fun Color.readableOn(background: Color, target: Double = 4.5): Color {
    val y = background.readingLuminance()
    if (readingContrast(readingLuminance(), y) >= target) return this
    return adjustInk(y, readingContrast(1.0, y) > readingContrast(0.0, y), target)
}

internal fun Color.adjustInk(limit: Double, light: Boolean, target: Double): Color {
    fun passes(color: Color): Boolean {
        val ink = color.readingLuminance()
        return (ink >= limit) == light && readingContrast(ink, limit) >= target
    }
    if (passes(this)) return this
    val end = if (light) Color.White else Color.Black
    var low = 0f
    var high = 1f
    repeat(12) {
        val mid = (low + high) / 2f
        if (passes(mixRgb(end, mid))) high = mid else low = mid
    }
    return mixRgb(end, high)
}

private fun String.rgb() = Color(0xff000000.toInt() or substring(1).toInt(16))

private fun ReadingPaper.markers(style: ReadingStyle): ReadingPaper {
    val paper = bg.readingLuminance()
    val limit = if (dark) maxOf(paper, maxLuminance) else minOf(paper, minLuminance)
    fun marker(value: String?, night: Color, day: Color, target: Double): Color {
        val requested = value?.rgb() ?: if (dark) night else day
        return if (guard) requested.adjustInk(limit, dark, target) else requested
    }
    val selection = marker(style.select, Color(0xFF435A55), Color(0xFFB4CBC1), 3.0)
    return copy(
        quote = marker(style.quote, Color(0xFFD2B995), Color(0xFF765535), 4.5),
        link = marker(style.link, Color(0xFF9DBEB9), Color(0xFF325E57), 4.5),
        select = selection,
        selectedInk = ink.readableOn(selection),
        caret = marker(style.caret, Color(0xFFBDDFCD), Color(0xFF266157), 3.0),
    )
}

internal fun plainReadingPaper(preset: ReadingPreset, strongBlack: Boolean = false): ReadingPaper {
    val style = preset.style
    val base = style.bg.rgb()
    val bg = if (strongBlack) Color.Black else base
    val configured = base.mixRgb(style.ink.rgb(), style.level / 100f)
    val guard = style.guard || strongBlack
    val y = bg.readingLuminance()
    val ink = if (guard && readingContrast(configured.readingLuminance(), y) < 4.5) {
        configured.readableOn(bg, if (strongBlack) 7.0 else 4.55)
    } else configured
    val foreground = ink.readingLuminance()
    return ReadingPaper(
        bg = bg, ink = ink, quote = ink, link = ink, select = ink, caret = ink, selectedInk = ink,
        guard = guard, dark = foreground >= y,
        minContrast = readingContrast(y, foreground), minLuminance = y, maxLuminance = y,
    ).markers(style)
}

private fun ReadingPicture.bounds(source: IntSize, target: IntSize): RectF {
    val sx = target.width.toFloat() / source.width
    val sy = target.height.toFloat() / source.height
    val factor = scale * when (fit) {
        "contain" -> minOf(sx, sy)
        "tile" -> minOf(target.width, target.height) * .56f / maxOf(source.width, source.height)
        else -> maxOf(sx, sy)
    }
    val w = source.width * factor
    val h = source.height * factor
    fun align(view: Int, extent: Float, focus: Float): Float {
        if (fit == "contain") return (view - extent) * (1f - focus)
        val origin = view / 2f - extent * focus
        if (fit == "tile") return origin
        return origin.coerceIn(minOf(0f, view - extent), maxOf(0f, view - extent))
    }
    val left = align(target.width, w, x)
    val top = align(target.height, h, y)
    return RectF(left, top, left + w, top + h)
}

internal fun ReadingPicture.transformed(
    sourceSize: IntSize,
    size: IntSize,
    pan: Offset,
    zoom: Float,
): ReadingPicture {
    if (sourceSize == IntSize.Zero || size == IntSize.Zero) return this
    val next = copy(scale = (scale * zoom).coerceIn(if (fit == "cover") 1f else .4f, if (fit == "contain") 1f else 3f))
    val rect = next.bounds(sourceSize, size)
    fun move(view: Int, origin: Float, extent: Float, delta: Float, focus: Float): Float {
        if (delta == 0f) return focus
        if (fit == "contain") {
            val room = view - extent
            return if (room < 1f) focus else (focus - delta / room).coerceIn(0f, 1f)
        }
        val position = (view / 2f - origin - delta) / extent
        if (fit == "tile") return position - floor(position)
        val padding = minOf(.5f, view / (extent * 2f))
        return position.coerceIn(padding, 1 - padding)
    }
    return next.copy(
        x = move(size.width, rect.left, rect.width(), pan.x, x),
        y = move(size.height, rect.top, rect.height(), pan.y, y),
    )
}

private fun ReadingPicture.position(source: Bitmap, target: IntSize, rect: RectF): Bitmap {
    val output = Bitmap.createBitmap(target.width, target.height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(output)
    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    if (fit == "tile") {
        paint.shader = BitmapShader(source, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT).apply {
            setLocalMatrix(Matrix().apply {
                setScale(rect.width() / source.width, rect.height() / source.height)
                postTranslate(rect.left, rect.top)
            })
        }
        canvas.drawPaint(paint)
    } else {
        canvas.drawBitmap(source, null, rect, paint)
    }
    return output
}

// Crop the untoned background alone. A partially visible tile must not disclose the rest of its period.
internal fun ReadingPaper.shareCrop(source: Bitmap): Pair<Bitmap, ReadingPicture> {
    val picture = sharePreset!!.composition!!
    val rect = picture.bounds(sourceSize, viewport)
    val reset = picture.copy(fit = "cover", x = .5f, y = .5f, scale = 1f)
    return when {
        picture.fit == "contain" -> source to picture
        picture.fit == "tile" -> if (rect.width() <= viewport.width && rect.height() <= viewport.height) {
            source to picture
        } else {
            picture.position(source, viewport, rect) to reset
        }
        else -> {
            val x = ceil(-rect.left * source.width / rect.width()).toInt().coerceAtLeast(0)
            val y = ceil(-rect.top * source.height / rect.height()).toInt().coerceAtLeast(0)
            val endX = floor((viewport.width - rect.left) * source.width / rect.width()).toInt().coerceAtMost(source.width)
            val endY = floor((viewport.height - rect.top) * source.height / rect.height()).toInt().coerceAtMost(source.height)
            val crop = if (endX > x && endY > y) Bitmap.createBitmap(source, x, y, endX - x, endY - y)
                else picture.position(source, viewport, rect)
            crop to reset
        }
    }
}

private const val GRAIN_SIZE = 320
private val book by lazy { fibers(cotton = false) }
private val cotton by lazy { fibers(cotton = true) }

private fun fibers(cotton: Boolean): FloatArray {
    // Use the same repeatable fibers on Android and the web.
    var seed = if (cotton) 918 else 57
    fun random(): Double {
        seed = seed * 1664525 + 1013904223
        return seed.toUInt().toDouble() / 4294967296.0
    }
    val tile = FloatArray(GRAIN_SIZE * GRAIN_SIZE) {
        ((random() + random() + random() - 1.5) * if (cotton) .48 else .62).toFloat()
    }
    fun add(x: Int, y: Int, value: Float) {
        val index = y.mod(GRAIN_SIZE) * GRAIN_SIZE + x.mod(GRAIN_SIZE)
        tile[index] += value
    }
    repeat(if (cotton) 2450 else 4600) {
        val x = (random() * GRAIN_SIZE).toInt()
        val y = (random() * GRAIN_SIZE).toInt()
        val angle = (random() - .5) * PI
        val dx = cos(angle)
        val dy = sin(angle)
        val weight = (if (cotton) .39f else .23f) * if (random() > .51) 1 else -1
        val length = 2 + (random().pow(2) * (if (cotton) 33 else 8)).toInt()
        repeat(length) { j ->
            val px = (x + dx * j).roundToInt()
            val py = (y + dy * j + sin(j * .23) * .6).roundToInt()
            val amount = weight * (.55 + .45 * sin(PI * j / length)).toFloat()
            add(px, py, amount)
            if (cotton) {
                add(px, py + 1, amount * .46f)
                add(px, py - 1, -amount * .34f)
            }
        }
    }
    val mean = tile.average().toFloat()
    for (i in tile.indices) tile[i] = (tile[i] - mean).coerceIn(-1f, 1f)
    return tile
}

private val renderDispatcher = Dispatchers.Default.limitedParallelism(1)
private data class SurfaceKey(
    val preset: ReadingPreset,
    val size: IntSize,
    val density: Float,
    val allowTiled: Boolean = true,
)
private val surfaces = linkedMapOf<SurfaceKey, WeakReference<ReadingPaper>>()

internal fun readingPaperTileDimensions(
    photo: Boolean,
    viewport: IntSize,
    density: Float,
): IntSize {
    if (photo) return viewport
    val period = (GRAIN_SIZE * density / 1.5f).roundToInt().coerceAtLeast(1)
    return IntSize(
        minOf(period, viewport.width).coerceAtLeast(1),
        minOf(period, viewport.height).coerceAtLeast(1),
    )
}

internal fun shouldUseTiledReadingPaper(
    tileSize: IntSize,
    viewport: IntSize,
    allowTiled: Boolean,
): Boolean = allowTiled && (tileSize.width < viewport.width || tileSize.height < viewport.height)

private fun rasterSize(size: IntSize): IntSize {
    val scale = minOf(1f, 2048f / maxOf(size.width, size.height), sqrt(2_560_000f / size.width / size.height))
    return IntSize(
        (size.width * scale).roundToInt().coerceAtLeast(1),
        (size.height * scale).roundToInt().coerceAtLeast(1),
    )
}

internal suspend fun frameReadingPicture(
    context: Context,
    preset: ReadingPreset,
    size: IntSize,
): ReadingPaper = withContext(renderDispatcher) {
    val paper = plainReadingPaper(preset)
    val picture = preset.composition!!
    val source = ReadingFiles.image(context, picture.asset!!) ?: return@withContext paper.copy(missingImage = true)
    ensureActive()
    val dimensions = IntSize(source.width, source.height)
    val viewport = rasterSize(size)
    val bitmap = picture.position(source, viewport, picture.bounds(dimensions, viewport))
    paper.copy(bitmap = bitmap.asImageBitmap(), sourceSize = dimensions, viewport = viewport)
}

internal suspend fun renderReadingPaper(
    context: Context,
    preset: ReadingPreset,
    size: IntSize,
    density: Float,
    strongBlack: Boolean = false,
    allowTiled: Boolean = true,
): ReadingPaper {
    val plain = plainReadingPaper(preset, strongBlack)
    if (strongBlack || size.width <= 0 || size.height <= 0) return plain
    val picture = preset.composition?.takeIf { it.visible && it.opacity > 0 && it.asset != null }
    val style = preset.style
    val strength = if (style.paper) style.strength.toFloat() else 0f
    if (picture == null && strength == 0f) return plain
    val viewport = rasterSize(size)
    val key = SurfaceKey(
        preset = preset,
        size = viewport,
        density = density * maxOf(viewport.width, viewport.height) / maxOf(size.width, size.height),
        allowTiled = allowTiled,
    )
    return withContext(renderDispatcher) {
        surfaces[key]?.get()?.let { return@withContext it }
        val source = picture?.asset?.let { ReadingFiles.image(context, it) }
        ensureActive()
        val base = plain.copy(
            missingImage = picture != null && source == null,
            sourceSize = source?.let { IntSize(it.width, it.height) } ?: IntSize.Zero,
            viewport = viewport,
        )
        if (source == null && strength == 0f) return@withContext base
        val result = composite(base, key, source, strength)
        ensureActive()
        if (!result.missingImage) {
            if (surfaces.size >= 16) surfaces.remove(surfaces.keys.first())
            surfaces[key] = WeakReference(result)
        }
        result
    }
}

private fun soften(output: Bitmap, amount: Float) {
    if (amount <= 0f) return
    val factor = 1 + amount * .7f
    val width = (output.width / factor).roundToInt().coerceAtLeast(1)
    val height = (output.height / factor).roundToInt().coerceAtLeast(1)
    var previous = output
    while (previous.width > width || previous.height > height) {
        val smaller = Bitmap.createScaledBitmap(previous, maxOf(width, previous.width / 2), maxOf(height, previous.height / 2), true)
        if (previous !== output) previous.recycle()
        previous = smaller
    }
    if (previous === output) return
    output.eraseColor(0)
    Canvas(output).drawBitmap(previous, null, RectF(0f, 0f, output.width.toFloat(), output.height.toFloat()), Paint(Paint.FILTER_BITMAP_FLAG))
    previous.recycle()
}

private suspend fun composite(
    base: ReadingPaper,
    key: SurfaceKey,
    source: Bitmap?,
    requestedStrength: Float,
): ReadingPaper {
    val (preset, viewport, density, allowTiled) = key
    val picture = preset.composition
    val photo = source != null && picture != null
    val period = (GRAIN_SIZE * density / 1.5f).roundToInt().coerceAtLeast(1)
    val tileSize = readingPaperTileDimensions(photo, viewport, density)
    val w = tileSize.width
    val h = tileSize.height
    val output = if (photo) {
        picture.position(source, viewport, picture.bounds(base.sourceSize, viewport))
    } else {
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    }
    val job = currentCoroutineContext()
    try {
        if (photo) soften(output, picture.blur * density)
        job.ensureActive()
        val raw = if (photo) IntArray(w * h).also { output.getPixels(it, 0, w, 0, 0, w, h) } else null
        val grain = when {
            requestedStrength == 0f -> null
            preset.style.grain == "cotton" -> cotton
            else -> book
        }
        val columns = IntArray(w) { (it % period) * GRAIN_SIZE / period }
        val lightness = (picture?.lightness ?: 0) / 100f
        val tones = FloatArray(256) { it * (1f - abs(lightness)) + 255f * maxOf(0f, lightness) }
        val bg = base.bg.toArgb()
        val r = bg ushr 16 and 255
        val g = bg ushr 8 and 255
        val b = bg and 255
        fun blend(pixel: Int, opacity: Float, shade: Float): Int {
            val alpha = (pixel ushr 24) * (opacity / 25500f)
            val dr = (r + .5f + shade + (tones[pixel ushr 16 and 255] - r) * alpha).toInt().coerceIn(0, 255)
            val dg = (g + .5f + shade + (tones[pixel ushr 8 and 255] - g) * alpha).toInt().coerceIn(0, 255)
            val db = (b + .5f + shade + (tones[pixel and 255] - b) * alpha).toInt().coerceIn(0, 255)
            return 0xff000000.toInt() or (dr shl 16) or (dg shl 8) or db
        }
        val ink = base.ink.readingLuminance()
        fun score(y: Double): Double = when {
            !base.guard -> readingContrast(ink, y)
            base.dark -> (ink + .05) / (y + .05)
            else -> (y + .05) / (ink + .05)
        }
        var opacity = if (photo) picture.opacity.toFloat() else 0f
        var strength = requestedStrength
        val rows = IntArray(w * minOf(h, 16))
        // Tighten the common limit at each failing pixel, then verify all pixels at that final pair of values.
        while (true) {
            var changed = false
            var visible = false
            var min = 1.0
            var max = 0.0
            var minRed = 255
            var minGreen = 255
            var minBlue = 255
            var maxRed = 0
            var maxGreen = 0
            var maxBlue = 0
            var worst = 22.0
            var spot = Offset.Zero
            for (y in 0 until h) {
                if (y % 16 == 0) job.ensureActive()
                val line = (y % period) * GRAIN_SIZE / period * GRAIN_SIZE
                val row = y % 16
                for (x in 0 until w) {
                    val noise = if (grain != null) grain[line + columns[x]] * .1f else 0f
                    val pixel = raw?.get(y * w + x) ?: 0
                    val shade = strength * noise
                    val merged = blend(pixel, opacity, shade)
                    val lum = luminance(merged)
                    val ratio = score(lum)
                    if (base.guard && ratio < 4.5) {
                        val fadePaper = score(luminance(blend(0, 0f, shade))) < 4.5
                        var high = if (fadePaper) strength else opacity
                        var low = 0f
                        repeat(12) {
                            val mid = (low + high) / 2
                            val candidate = if (fadePaper) blend(0, 0f, mid * noise) else blend(pixel, mid, shade)
                            if (score(luminance(candidate)) >= 4.5) low = mid else high = mid
                        }
                        if (fadePaper) strength = low
                        opacity = if (fadePaper) 0f else low
                        changed = true
                    }
                    if (changed) continue
                    if (!visible && opacity > 0f && abs(lightness) < 1f && merged != blend(0, 0f, shade)) {
                        val alpha = (pixel ushr 24) * (opacity / 25500f)
                        visible = alpha * maxOf(
                            abs(tones[pixel ushr 16 and 255] - r),
                            abs(tones[pixel ushr 8 and 255] - g),
                            abs(tones[pixel and 255] - b),
                        ) > .5f
                    }
                    rows[row * w + x] = merged
                    min = minOf(min, lum)
                    max = maxOf(max, lum)
                    minRed = minOf(minRed, merged ushr 16 and 255)
                    minGreen = minOf(minGreen, merged ushr 8 and 255)
                    minBlue = minOf(minBlue, merged and 255)
                    maxRed = maxOf(maxRed, merged ushr 16 and 255)
                    maxGreen = maxOf(maxGreen, merged ushr 8 and 255)
                    maxBlue = maxOf(maxBlue, merged and 255)
                    if (ratio < worst) {
                        worst = ratio
                        spot = Offset((x + .5f) / viewport.width, (y + .5f) / viewport.height)
                    }
                }
                if (!changed && (row == 15 || y == h - 1)) output.setPixels(rows, 0, w, 0, y - row, w, row + 1)
            }
            if (changed) continue
            if (minRed == r && maxRed == r && minGreen == g && maxGreen == g && minBlue == b && maxBlue == b) {
                output.recycle()
                return base.copy(opacity = opacity, strength = strength)
            }
            val isSubViewportTile = w < viewport.width || h < viewport.height
            val useTiled = shouldUseTiledReadingPaper(tileSize, viewport, allowTiled)
            val bitmap = if (!isSubViewportTile || useTiled) {
                output
            } else {
                val expanded = Bitmap.createBitmap(viewport.width, viewport.height, Bitmap.Config.ARGB_8888)
                Canvas(expanded).drawPaint(Paint().apply { shader = BitmapShader(output, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT) })
                output.recycle()
                expanded
            }
            return base.copy(
                minContrast = worst, minLuminance = min, maxLuminance = max,
                minRgb = Color(minRed, minGreen, minBlue), maxRgb = Color(maxRed, maxGreen, maxBlue),
                weakest = spot.takeIf { min != max }, opacity = opacity, strength = strength,
                bitmap = bitmap.asImageBitmap(), tiled = useTiled, opaqueBitmap = true,
                sharePreset = preset.takeIf { visible },
            ).markers(preset.style)
        }
    } catch (failure: Throwable) {
        output.recycle()
        throw failure
    }
}

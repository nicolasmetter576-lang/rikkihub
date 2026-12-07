package me.rerere.rikkihub.ui.floating.autotranslate

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import me.rerere.rikkihub.service.accessibility.RikkihubAccessibilityService
import me.rerere.rikkihub.service.autotranslate.CleanFrameMarker
import me.rerere.rikkihub.service.autotranslate.RegionRect
import me.rerere.rikkihub.service.autotranslate.RenderedFrameSnapshot
import me.rerere.rikkihub.service.autotranslate.RenderedTextBlock
import kotlin.math.abs

/**
 * Lightweight native Canvas View hosted inside a trusted `TYPE_ACCESSIBILITY_OVERLAY` window
 * (`FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE`). Zero Compose Recomposer overhead, pixel-exact
 * alignment, binary-searched auto-fit `StaticLayout` text sizing with ellipsis truncation, and
 * optional API <= 33 clean-frame 4-color sentinel marker.
 */
internal class AutoTranslateOverlayView(context: Context) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val scaledDensity = context.resources.displayMetrics.scaledDensity

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val sentinelPaint = Paint().apply {
        style = Paint.Style.FILL
        isAntiAlias = false
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val tmpRectF = RectF()

    private var snapshot: RenderedFrameSnapshot? = null
    private var paused: Boolean = false
    private var wholeRegionMode: Boolean = false
    private var drawSentinel: Boolean = false
    private var alignmentSuppressed: Boolean = false
    private var drawOffsetX: Float = 0f
    private var drawOffsetY: Float = 0f

    private val minBlockTextPx = spToPx(9f)
    private val maxBlockTextPx = spToPx(26f)
    private val wholeDefaultTextPx = spToPx(14f)
    private val wholeMinTextPx = spToPx(10f)
    private val blockPadPx = 2f * density
    private val blockCornerPx = 4f * density
    private val wholePadPx = 8f * density
    private val wholeCornerPx = 8f * density

    fun updateRenderState(
        snapshot: RenderedFrameSnapshot?,
        paused: Boolean,
        wholeRegionMode: Boolean,
        drawSentinel: Boolean,
    ) {
        this.snapshot = snapshot
        this.paused = paused
        this.wholeRegionMode = wholeRegionMode
        this.drawSentinel = drawSentinel
        invalidate()
    }

    fun updateAlignment(suppressed: Boolean, offsetX: Float = 0f, offsetY: Float = 0f) {
        if (alignmentSuppressed != suppressed || drawOffsetX != offsetX || drawOffsetY != offsetY) {
            alignmentSuppressed = suppressed
            drawOffsetX = offsetX
            drawOffsetY = offsetY
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Subtle region border so the user always sees the watched area
        borderPaint.color = if (paused) {
            Color.argb(140, 180, 180, 180)
        } else {
            Color.argb(170, 96, 165, 250)
        }
        val halfStroke = borderPaint.strokeWidth / 2f
        tmpRectF.set(halfStroke, halfStroke, w - halfStroke, h - halfStroke)
        canvas.drawRoundRect(tmpRectF, 4f * density, 4f * density, borderPaint)

        // API <= 33 clean-frame observable 4x2 px sentinel at (0, 0) whenever visible
        if (drawSentinel && visibility == VISIBLE) {
            for (x in 0 until CleanFrameMarker.MARKER_WIDTH) {
                sentinelPaint.color = CleanFrameMarker.SENTINEL_COLORS[x]
                canvas.drawRect(
                    x.toFloat(),
                    0f,
                    (x + 1).toFloat(),
                    CleanFrameMarker.MARKER_HEIGHT.toFloat(),
                    sentinelPaint,
                )
            }
        }

        if (paused || alignmentSuppressed) return
        val snap = snapshot ?: return

        canvas.save()
        if (drawOffsetX != 0f || drawOffsetY != 0f) {
            canvas.translate(drawOffsetX, drawOffsetY)
        }
        try {
            val useWhole = wholeRegionMode || snap.forceWholeRegion
            if (useWhole) {
                if (snap.wholeRegionText.isNotBlank()) {
                    drawWholeRegion(canvas, snap, w, h)
                }
            } else {
                for (block in snap.blocks) {
                    drawBlock(canvas, block, w, h)
                }
            }
        } finally {
            canvas.restore()
        }
    }

    private fun drawWholeRegion(canvas: Canvas, snap: RenderedFrameSnapshot, w: Float, h: Float) {
        fillPaint.color = snap.wholeBgColor
        val inset = borderPaint.strokeWidth
        tmpRectF.set(inset, inset, (w - inset).coerceAtLeast(inset + 1f), (h - inset).coerceAtLeast(inset + 1f))
        canvas.drawRoundRect(tmpRectF, wholeCornerPx, wholeCornerPx, fillPaint)

        val availW = (w - wholePadPx * 2f).toInt().coerceAtLeast(1)
        val availH = (h - wholePadPx * 2f).toInt().coerceAtLeast(1)
        val layout = buildFittedLayout(
            text = snap.wholeRegionText,
            color = snap.wholeTextColor,
            availWidth = availW,
            availHeight = availH,
            maxTextPx = wholeDefaultTextPx,
            minTextPx = wholeMinTextPx,
            alignment = Layout.Alignment.ALIGN_NORMAL,
        )
        canvas.save()
        canvas.translate(wholePadPx, wholePadPx)
        canvas.clipRect(0, 0, availW, availH)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun drawBlock(canvas: Canvas, block: RenderedTextBlock, viewW: Float, viewH: Float) {
        if (block.translatedText.isBlank()) return
        val left = (block.leftPx - blockPadPx).coerceIn(0f, viewW)
        val top = (block.topPx - blockPadPx).coerceIn(0f, viewH)
        val right = (block.rightPx + blockPadPx).coerceIn(left + 1f, viewW)
        val bottom = (block.bottomPx + blockPadPx).coerceIn(top + 1f, viewH)
        val boxW = right - left
        val boxH = bottom - top
        if (boxW < 4f || boxH < 4f) return

        fillPaint.color = block.bgColor
        tmpRectF.set(left, top, right, bottom)
        canvas.drawRoundRect(tmpRectF, blockCornerPx, blockCornerPx, fillPaint)

        val innerPad = (1.5f * density).coerceAtMost(minOf(boxW, boxH) * 0.15f)
        val availW = (boxW - innerPad * 2f).toInt().coerceAtLeast(1)
        val availH = (boxH - innerPad * 2f).toInt().coerceAtLeast(1)
        val targetStartPx = (boxH * 0.78f).coerceIn(minBlockTextPx, maxBlockTextPx)

        val layout = buildFittedLayout(
            text = block.translatedText,
            color = block.textColor,
            availWidth = availW,
            availHeight = availH,
            maxTextPx = targetStartPx,
            minTextPx = minBlockTextPx,
            alignment = Layout.Alignment.ALIGN_NORMAL,
        )

        val offsetY = ((availH - layout.height) / 2f).coerceAtLeast(0f)
        canvas.save()
        canvas.translate(left + innerPad, top + innerPad + offsetY)
        canvas.clipRect(0, 0, availW, availH)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun buildFittedLayout(
        text: String,
        color: Int,
        availWidth: Int,
        availHeight: Int,
        maxTextPx: Float,
        minTextPx: Float,
        alignment: Layout.Alignment,
    ): StaticLayout {
        textPaint.color = color
        // Fast path: try maxTextPx first
        textPaint.textSize = maxTextPx
        val initial = createStaticLayout(text, availWidth, alignment, maxLines = Int.MAX_VALUE, ellipsize = false)
        if (initial.height <= availHeight) return initial

        // Binary search between minTextPx and maxTextPx
        var lo = minTextPx
        var hi = maxTextPx
        var best: StaticLayout? = null
        repeat(6) {
            val mid = (lo + hi) * 0.5f
            textPaint.textSize = mid
            val candidate = createStaticLayout(text, availWidth, alignment, maxLines = Int.MAX_VALUE, ellipsize = false)
            if (candidate.height <= availHeight) {
                best = candidate
                lo = mid
            } else {
                hi = mid
            }
        }
        if (best != null) return best!!

        // Still overflows at minTextPx -> clamp lines and ellipsize cleanly
        textPaint.textSize = minTextPx
        val fm = textPaint.fontMetrics
        val lineH = (fm.descent - fm.ascent).coerceAtLeast(1f)
        val maxLines = (availHeight / lineH).toInt().coerceAtLeast(1)
        return createStaticLayout(text, availWidth, alignment, maxLines = maxLines, ellipsize = true)
    }

    private fun createStaticLayout(
        text: String,
        width: Int,
        alignment: Layout.Alignment,
        maxLines: Int,
        ellipsize: Boolean,
    ): StaticLayout = StaticLayout.Builder.obtain(text, 0, text.length, textPaint, width)
        .setAlignment(alignment)
        .setIncludePad(false)
        .setLineSpacing(0f, 1.05f)
        .setMaxLines(maxLines)
        .apply {
            if (ellipsize) setEllipsize(TextUtils.TruncateAt.END)
        }
        .build()

    private fun spToPx(sp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics)
            .takeIf { it > 0f } ?: (sp * scaledDensity)
}

/**
 * Main-thread owner of the trusted `TYPE_ACCESSIBILITY_OVERLAY` window bound to a specific
 * connected [RikkihubAccessibilityService] instance and session epoch (S2 & S4).
 */
internal class AutoTranslateOverlayWindow(
    private val onAlignmentMismatch: ((Boolean) -> Unit)? = null,
) {
    private var attachedService: RikkihubAccessibilityService? = null
    private var windowManager: WindowManager? = null
    private var view: AutoTranslateOverlayView? = null
    private var params: WindowManager.LayoutParams? = null
    private var targetRegion: RegionRect? = null
    private var repositionAttempted: Boolean = false
    private var hiddenForCapture: Boolean = false

    val isAttached: Boolean get() = view != null && windowManager != null

    fun currentMountedScreenRect(): RegionRect? {
        val v = view ?: return targetRegion
        if (!v.isAttachedToWindow) return targetRegion
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        val w = v.width
        val h = v.height
        return if (w > 0 && h > 0) {
            RegionRect(loc[0], loc[1], loc[0] + w, loc[1] + h)
        } else {
            targetRegion
        }
    }

    fun attach(
        service: RikkihubAccessibilityService,
        region: RegionRect,
        drawSentinel: Boolean,
    ): Boolean {
        detach()
        val wm = service.getSystemService(WindowManager::class.java) ?: return false
        val overlayView = AutoTranslateOverlayView(service).apply {
            updateRenderState(
                snapshot = null,
                paused = false,
                wholeRegionMode = false,
                drawSentinel = drawSentinel,
            )
        }
        val lp = WindowManager.LayoutParams(
            region.width,
            region.height,
            region.left,
            region.top,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            alpha = 1.0f
            title = "RikkiHub-AutoTranslateOverlay"
            when {
                Build.VERSION.SDK_INT >= 30 -> {
                    fitInsetsTypes = 0
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
                Build.VERSION.SDK_INT >= 28 -> {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
        }

        overlayView.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            verifyPlacementOnMain(v as AutoTranslateOverlayView)
        }

        return try {
            wm.addView(overlayView, lp)
            attachedService = service
            windowManager = wm
            view = overlayView
            params = lp
            targetRegion = region
            repositionAttempted = false
            hiddenForCapture = false
            true
        } catch (_: Throwable) {
            detach()
            false
        }
    }

    fun updateRenderState(
        snapshot: RenderedFrameSnapshot?,
        paused: Boolean,
        wholeRegionMode: Boolean,
        drawSentinel: Boolean,
    ) {
        view?.updateRenderState(
            snapshot = snapshot,
            paused = paused,
            wholeRegionMode = wholeRegionMode,
            drawSentinel = drawSentinel,
        )
    }

    fun setHiddenForCapture(hidden: Boolean) {
        val v = view ?: return
        val wm = windowManager ?: return
        val lp = params ?: return
        if (hiddenForCapture == hidden) return
        hiddenForCapture = hidden
        v.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        lp.alpha = if (hidden) 0f else 1.0f
        if (v.isAttachedToWindow) {
            runCatching { wm.updateViewLayout(v, lp) }
        }
    }

    fun detachIfOwnedBy(service: RikkihubAccessibilityService) {
        if (attachedService === service) {
            detach()
        }
    }

    fun detach() {
        val v = view
        val wm = windowManager
        view = null
        windowManager = null
        attachedService = null
        params = null
        targetRegion = null
        repositionAttempted = false
        hiddenForCapture = false
        if (v != null && wm != null) {
            runCatching {
                if (v.isAttachedToWindow) {
                    wm.removeViewImmediate(v)
                } else {
                    wm.removeView(v)
                }
            }
        }
    }

    private fun verifyPlacementOnMain(overlayView: AutoTranslateOverlayView) {
        if (overlayView !== view || !overlayView.isAttachedToWindow) return
        val desired = targetRegion ?: return
        val lp = params ?: return
        val wm = windowManager ?: return
        if (overlayView.width <= 0 || overlayView.height <= 0) return

        val loc = IntArray(2)
        overlayView.getLocationOnScreen(loc)
        val actual = RegionRect(loc[0], loc[1], loc[0] + overlayView.width, loc[1] + overlayView.height)

        val dx = desired.left - actual.left
        val dy = desired.top - actual.top
        val dw = desired.width - actual.width
        val dh = desired.height - actual.height
        val posAligned = abs(dx) <= 2 && abs(dy) <= 2
        val sizeAligned = abs(dw) <= 2 && abs(dh) <= 2

        if (posAligned && sizeAligned) {
            overlayView.updateAlignment(suppressed = false, offsetX = 0f, offsetY = 0f)
            onAlignmentMismatch?.invoke(false)
            return
        }

        if (!repositionAttempted) {
            repositionAttempted = true
            lp.x += dx
            lp.y += dy
            lp.width = desired.width
            lp.height = desired.height
            runCatching { wm.updateViewLayout(overlayView, lp) }
            return
        }

        // Only draw if actual window completely covers desired ROI (S4); never clip blindly outside window
        if (actual.contains(desired, tolerancePx = 2)) {
            overlayView.updateAlignment(
                suppressed = false,
                offsetX = (desired.left - actual.left).toFloat(),
                offsetY = (desired.top - actual.top).toFloat(),
            )
            onAlignmentMismatch?.invoke(false)
        } else {
            overlayView.updateAlignment(suppressed = true)
            onAlignmentMismatch?.invoke(true)
        }
    }
}

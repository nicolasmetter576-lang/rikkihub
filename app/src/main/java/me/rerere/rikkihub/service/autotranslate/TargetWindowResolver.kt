package me.rerere.rikkihub.service.autotranslate

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

internal object AccessibilityWindowTypes {
    const val TYPE_APPLICATION = 1
    const val TYPE_INPUT_METHOD = 2
    const val TYPE_SYSTEM = 3
    const val TYPE_ACCESSIBILITY_OVERLAY = 4
    const val TYPE_SPLIT_SCREEN_DIVIDER = 5
    const val TYPE_MAGNIFICATION_OVERLAY = 6
}

internal data class WindowSnapshot(
    val windowId: Int,
    val type: Int,
    val layer: Int,
    val bounds: RegionRect,
    val regionRects: List<RegionRect>,
    val hasParent: Boolean,
    val isPip: Boolean,
    val displayId: Int,
    val packageName: String? = null,
) {
    fun intersectsRegion(target: RegionRect): Boolean {
        if (!bounds.intersects(target)) return false
        if (regionRects.isEmpty()) return true
        return regionRects.any { it.intersects(target) }
    }

    fun coversRegion(target: RegionRect, tolerancePx: Int = 4): Boolean {
        if (!bounds.contains(target, tolerancePx)) return false
        if (regionRects.isEmpty()) return true
        // Fast exact check when single rect
        if (regionRects.size == 1) {
            return regionRects[0].contains(target, tolerancePx)
        }
        // Check 4 corners and center of target inside union of regionRects
        val shrunk = RegionRect(
            left = (target.left + tolerancePx).coerceAtMost(target.right - 1),
            top = (target.top + tolerancePx).coerceAtMost(target.bottom - 1),
            right = (target.right - tolerancePx).coerceAtLeast(target.left + 1),
            bottom = (target.bottom - tolerancePx).coerceAtLeast(target.top + 1),
        )
        val cx = (shrunk.left + shrunk.right) / 2
        val cy = (shrunk.top + shrunk.bottom) / 2
        val probes = arrayOf(
            shrunk.left to shrunk.top,
            (shrunk.right - 1) to shrunk.top,
            shrunk.left to (shrunk.bottom - 1),
            (shrunk.right - 1) to (shrunk.bottom - 1),
            cx to cy,
        )
        return probes.all { (px, py) ->
            regionRects.any { r -> px in r.left until r.right && py in r.top until r.bottom }
        }
    }
}

internal data class TargetWindowAnchor(
    val windowId: Int,
    val bounds: RegionRect,
    val displayWidth: Int,
    val displayHeight: Int,
    val displayRotation: Int,
    val packageName: String?,
)

internal sealed interface TargetResolutionResult {
    data class Resolved(
        val anchor: TargetWindowAnchor,
        val effectiveRegion: RegionRect,
    ) : TargetResolutionResult

    data object RegionTooSmall : TargetResolutionResult
    data object NoTargetWindow : TargetResolutionResult
    data object CrossWindowOrOccluded : TargetResolutionResult
    data object GeometryUnverified : TargetResolutionResult
}

internal sealed interface WatchVerifyResult {
    data class Ok(val currentBounds: RegionRect) : WatchVerifyResult
    data object Rotated : WatchVerifyResult
    data object WindowLost : WatchVerifyResult
    data object Occluded : WatchVerifyResult
    data object GeometryChanged : WatchVerifyResult
}

internal data class VerifiedCropMapping(
    val cropRect: RegionRect,
    val scaleX: Float,
    val scaleY: Float,
)

internal object TargetWindowResolver {
    const val MIN_REGION_WIDTH_PX = 48
    const val MIN_REGION_HEIGHT_PX = 32
    const val FULL_DISPLAY_TOLERANCE_PX = 2
    private const val UNIFORM_SCALE_TOLERANCE = 0.02f

    /**
     * Trims ONLY edges of [rawRegion] that overlap known system bar rects (status/nav/cutout),
     * clamping to `[0..displayWidth, 0..displayHeight]`.
     */
    fun trimKnownSystemBars(
        rawRegion: RegionRect,
        systemBarRects: List<RegionRect>,
        displayWidth: Int,
        displayHeight: Int,
    ): RegionRect? {
        var l = rawRegion.left.coerceIn(0, displayWidth)
        var t = rawRegion.top.coerceIn(0, displayHeight)
        var r = rawRegion.right.coerceIn(0, displayWidth)
        var b = rawRegion.bottom.coerceIn(0, displayHeight)
        if (r <= l || b <= t) return null

        for (bar in systemBarRects) {
            if (bar.isEmpty) continue
            val current = RegionRect(l, t, r, b)
            if (!current.intersects(bar)) continue
            // Top bar (e.g. status bar / top cutout)
            if (bar.top <= 2 && bar.bottom < displayHeight / 2 && bar.bottom > t && bar.left <= l + 2 && bar.right >= r - 2) {
                t = bar.bottom
            }
            // Bottom bar (e.g. navigation bar)
            if (bar.bottom >= displayHeight - 2 && bar.top > displayHeight / 2 && bar.top < b && bar.left <= l + 2 && bar.right >= r - 2) {
                b = bar.top
            }
            // Left bar (e.g. landscape nav bar / cutout)
            if (bar.left <= 2 && bar.right < displayWidth / 2 && bar.right > l && bar.top <= t + 2 && bar.bottom >= b - 2) {
                l = bar.right
            }
            // Right bar (e.g. landscape nav bar / cutout)
            if (bar.right >= displayWidth - 2 && bar.left > displayWidth / 2 && bar.left < r && bar.top <= t + 2 && bar.bottom >= b - 2) {
                r = bar.left
            }
        }
        val trimmed = RegionRect(l, t, r, b)
        return if (trimmed.width >= MIN_REGION_WIDTH_PX && trimmed.height >= MIN_REGION_HEIGHT_PX) {
            trimmed
        } else {
            null
        }
    }

    /**
     * Resolves the target application window for [rawRegion].
     * - Rejects any non-exempt window above the primary target whose pixel intersection with
     *   [effectiveRegion] is non-empty (IME, unknown TYPE_SYSTEM, other apps, dialogs, other a11y overlays).
     * - When [requireFullDisplayGeometry] is true (API 34+ `takeScreenshotOfWindow`), enforces that the
     *   target window is a root full-display Activity window so buffer origin is provably `(0, 0)`.
     */
    fun resolveTarget(
        rawRegion: RegionRect,
        systemBarRects: List<RegionRect>,
        windows: List<WindowSnapshot>,
        ownWindowIds: Set<Int>,
        ownOverlayRects: List<RegionRect>,
        ownPackageName: String?,
        displayId: Int,
        displayWidth: Int,
        displayHeight: Int,
        displayRotation: Int,
        requireFullDisplayGeometry: Boolean,
    ): TargetResolutionResult {
        val effectiveRegion = trimKnownSystemBars(rawRegion, systemBarRects, displayWidth, displayHeight)
            ?: return TargetResolutionResult.RegionTooSmall

        val onDisplay = windows
            .filter { it.displayId == displayId }
            .sortedByDescending { it.layer }

        val overlapping = onDisplay.filter { win ->
            !isExemptWindow(win, effectiveRegion, systemBarRects, ownWindowIds, ownOverlayRects, ownPackageName) &&
                win.intersectsRegion(effectiveRegion)
        }
        if (overlapping.isEmpty()) return TargetResolutionResult.NoTargetWindow

        val primary = overlapping.first()
        if (primary.type != AccessibilityWindowTypes.TYPE_APPLICATION) {
            return TargetResolutionResult.CrossWindowOrOccluded
        }
        // `primary` is the highest-layer non-exempt window intersecting effectiveRegion.
        // Lower-layer windows strictly behind a full-covering `primary` (e.g. Launcher behind a full-screen Activity)
        // are occluded by `primary`; split-screen siblings or smaller dialogs fail `coversRegion` below.
        if (!primary.coversRegion(effectiveRegion, tolerancePx = 4)) {
            return TargetResolutionResult.CrossWindowOrOccluded
        }

        if (requireFullDisplayGeometry && !isVerifiableFullDisplayWindow(primary, displayWidth, displayHeight)) {
            return TargetResolutionResult.GeometryUnverified
        }

        return TargetResolutionResult.Resolved(
            anchor = TargetWindowAnchor(
                windowId = primary.windowId,
                bounds = primary.bounds,
                displayWidth = displayWidth,
                displayHeight = displayHeight,
                displayRotation = displayRotation,
                packageName = primary.packageName,
            ),
            effectiveRegion = effectiveRegion,
        )
    }

    /**
     * Re-verifies that [anchor] is still present, unmoved, unrotated, and NOT occluded by ANY
     * non-exempt window intersecting [effectiveRegion].
     */
    fun verifyWatchState(
        anchor: TargetWindowAnchor,
        effectiveRegion: RegionRect,
        systemBarRects: List<RegionRect>,
        windows: List<WindowSnapshot>,
        ownWindowIds: Set<Int>,
        ownOverlayRects: List<RegionRect>,
        ownPackageName: String?,
        displayId: Int,
        currentRotation: Int,
        requireFullDisplayGeometry: Boolean,
    ): WatchVerifyResult {
        if (currentRotation != anchor.displayRotation) {
            return WatchVerifyResult.Rotated
        }
        val onDisplay = windows
            .filter { it.displayId == displayId }
            .sortedByDescending { it.layer }

        val target = onDisplay.firstOrNull { it.windowId == anchor.windowId }
            ?: return WatchVerifyResult.WindowLost

        if (abs(target.bounds.left - anchor.bounds.left) > FULL_DISPLAY_TOLERANCE_PX ||
            abs(target.bounds.top - anchor.bounds.top) > FULL_DISPLAY_TOLERANCE_PX ||
            abs(target.bounds.right - anchor.bounds.right) > FULL_DISPLAY_TOLERANCE_PX ||
            abs(target.bounds.bottom - anchor.bounds.bottom) > FULL_DISPLAY_TOLERANCE_PX
        ) {
            return WatchVerifyResult.GeometryChanged
        }

        if (requireFullDisplayGeometry &&
            !isVerifiableFullDisplayWindow(target, anchor.displayWidth, anchor.displayHeight)
        ) {
            return WatchVerifyResult.GeometryChanged
        }

        // Check every non-exempt window above target for ANY non-empty pixel overlap with effectiveRegion
        for (win in onDisplay) {
            if (win.windowId == target.windowId) break
            if (isExemptWindow(win, effectiveRegion, systemBarRects, ownWindowIds, ownOverlayRects, ownPackageName)) {
                continue
            }
            if (win.intersectsRegion(effectiveRegion)) {
                return WatchVerifyResult.Occluded
            }
        }

        if (!target.coversRegion(effectiveRegion, tolerancePx = 4)) {
            return WatchVerifyResult.Occluded
        }
        return WatchVerifyResult.Ok(target.bounds)
    }

    /**
     * Computes verified crop pixels in a captured window or full-screen bitmap.
     * Returns `null` when bitmap geometry cannot be verified against the physical display `(0, 0)`
     * origin (caller pauses with `GEOMETRY_UNVERIFIED`).
     */
    fun computeVerifiedCrop(
        anchor: TargetWindowAnchor,
        effectiveRegion: RegionRect,
        bitmapWidth: Int,
        bitmapHeight: Int,
    ): VerifiedCropMapping? {
        if (bitmapWidth <= 0 || bitmapHeight <= 0) return null
        val dw = anchor.displayWidth
        val dh = anchor.displayHeight
        if (dw <= 0 || dh <= 0) return null

        val isExact1To1 = abs(bitmapWidth - dw) <= FULL_DISPLAY_TOLERANCE_PX &&
            abs(bitmapHeight - dh) <= FULL_DISPLAY_TOLERANCE_PX
        val scaleX = if (isExact1To1) 1f else bitmapWidth.toFloat() / dw.toFloat()
        val scaleY = if (isExact1To1) 1f else bitmapHeight.toFloat() / dh.toFloat()

        if (!isExact1To1) {
            if (scaleX !in 0.5f..2.0f || scaleY !in 0.5f..2.0f) return null
            if (abs(scaleX - scaleY) > UNIFORM_SCALE_TOLERANCE) return null
        }

        val left = floor(effectiveRegion.left * scaleX).toInt().coerceIn(0, bitmapWidth - 1)
        val top = floor(effectiveRegion.top * scaleY).toInt().coerceIn(0, bitmapHeight - 1)
        val right = ceil(effectiveRegion.right * scaleX).toInt().coerceIn(left + 1, bitmapWidth)
        val bottom = ceil(effectiveRegion.bottom * scaleY).toInt().coerceIn(top + 1, bitmapHeight)
        if (right <= left || bottom <= top) return null

        return VerifiedCropMapping(
            cropRect = RegionRect(left, top, right, bottom),
            scaleX = scaleX,
            scaleY = scaleY,
        )
    }

    private fun isVerifiableFullDisplayWindow(
        window: WindowSnapshot,
        displayWidth: Int,
        displayHeight: Int,
    ): Boolean {
        if (window.type != AccessibilityWindowTypes.TYPE_APPLICATION) return false
        if (window.hasParent || window.isPip) return false
        return abs(window.bounds.left) <= FULL_DISPLAY_TOLERANCE_PX &&
            abs(window.bounds.top) <= FULL_DISPLAY_TOLERANCE_PX &&
            abs(window.bounds.right - displayWidth) <= FULL_DISPLAY_TOLERANCE_PX &&
            abs(window.bounds.bottom - displayHeight) <= FULL_DISPLAY_TOLERANCE_PX
    }

    private fun isExemptWindow(
        win: WindowSnapshot,
        effectiveRegion: RegionRect,
        systemBarRects: List<RegionRect>,
        ownWindowIds: Set<Int>,
        ownOverlayRects: List<RegionRect>,
        ownPackageName: String?,
    ): Boolean {
        if (win.windowId in ownWindowIds) return true
        // Own trusted TYPE_ACCESSIBILITY_OVERLAY matching our mounted region rect (or own package)
        if (win.type == AccessibilityWindowTypes.TYPE_ACCESSIBILITY_OVERLAY &&
            (ownOverlayRects.any { matchesRectApprox(win.bounds, it) } ||
                (ownPackageName != null && win.packageName == ownPackageName))
        ) {
            return true
        }
        // Own TYPE_APPLICATION_OVERLAY (reported as TYPE_SYSTEM in AOSP) matching our mounted control bar / ball / selector
        if (win.type == AccessibilityWindowTypes.TYPE_SYSTEM &&
            ownOverlayRects.any { matchesRectApprox(win.bounds, it) } &&
            (win.packageName == null || ownPackageName == null || win.packageName == ownPackageName)
        ) {
            return true
        }
        // Known system bars already trimmed away from effectiveRegion (if they don't intersect effectiveRegion anyway)
        if (win.type == AccessibilityWindowTypes.TYPE_SYSTEM &&
            systemBarRects.any { matchesRectApprox(win.bounds, it) } &&
            !win.intersectsRegion(effectiveRegion)
        ) {
            return true
        }
        return false
    }

    private fun matchesRectApprox(a: RegionRect, b: RegionRect, tol: Int = 8): Boolean =
        abs(a.left - b.left) <= tol &&
            abs(a.top - b.top) <= tol &&
            abs(a.right - b.right) <= tol &&
            abs(a.bottom - b.bottom) <= tol
}

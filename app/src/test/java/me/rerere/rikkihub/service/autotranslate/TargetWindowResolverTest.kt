package me.rerere.rikkihub.service.autotranslate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TargetWindowResolverTest {

    private val displayW = 1080
    private val displayH = 2400
    private val statusBar = RegionRect(0, 0, 1080, 128)
    private val navBar = RegionRect(0, 2260, 1080, 2400)
    private val bars = listOf(statusBar, navBar)

    private fun appWindow(
        id: Int,
        layer: Int,
        bounds: RegionRect = RegionRect(0, 0, displayW, displayH),
        hasParent: Boolean = false,
        isPip: Boolean = false,
        pkg: String = "com.example.app",
    ) = WindowSnapshot(
        windowId = id,
        type = AccessibilityWindowTypes.TYPE_APPLICATION,
        layer = layer,
        bounds = bounds,
        regionRects = listOf(bounds),
        hasParent = hasParent,
        isPip = isPip,
        displayId = 0,
        packageName = pkg,
    )

    @Test
    fun resolvesFullDisplayAppEvenWhenLauncherExistsBehindItAndTrimsStatusBar() {
        val launcher = appWindow(id = 1, layer = 1, pkg = "com.android.launcher")
        val target = appWindow(id = 10, layer = 20, pkg = "com.example.reader")
        val ownBar = WindowSnapshot(
            windowId = 99,
            type = AccessibilityWindowTypes.TYPE_SYSTEM,
            layer = 40,
            bounds = RegionRect(800, 150, 1050, 210),
            regionRects = listOf(RegionRect(800, 150, 1050, 210)),
            hasParent = false,
            isPip = false,
            displayId = 0,
            packageName = "me.rerere.rikkihub",
        )
        val raw = RegionRect(100, 50, 900, 600) // overlaps status bar (0..128)
        val res = TargetWindowResolver.resolveTarget(
            rawRegion = raw,
            systemBarRects = bars,
            windows = listOf(launcher, target, ownBar),
            ownWindowIds = emptySet(),
            ownOverlayRects = listOf(ownBar.bounds),
            ownPackageName = "me.rerere.rikkihub",
            displayId = 0,
            displayWidth = displayW,
            displayHeight = displayH,
            displayRotation = 0,
            requireFullDisplayGeometry = true,
        )
        assertTrue("Expected Resolved, got $res", res is TargetResolutionResult.Resolved)
        val resolved = res as TargetResolutionResult.Resolved
        assertEquals(10, resolved.anchor.windowId)
        assertEquals(RegionRect(100, 128, 900, 600), resolved.effectiveRegion)
    }

    @Test
    fun rejectsSplitScreenAndFloatingWindowsWhenFullDisplayGeometryRequired() {
        val topSplit = appWindow(id = 11, layer = 20, bounds = RegionRect(0, 0, 1080, 1180))
        val res = TargetWindowResolver.resolveTarget(
            rawRegion = RegionRect(100, 200, 900, 800),
            systemBarRects = bars,
            windows = listOf(topSplit),
            ownWindowIds = emptySet(),
            ownOverlayRects = emptyList(),
            ownPackageName = "me.rerere.rikkihub",
            displayId = 0,
            displayWidth = displayW,
            displayHeight = displayH,
            displayRotation = 0,
            requireFullDisplayGeometry = true,
        )
        assertEquals(TargetResolutionResult.GeometryUnverified, res)
    }

    @Test
    fun detectsThinStripOcclusionFromImeOrUnknownSystemWindow() {
        val target = appWindow(id = 10, layer = 20)
        val anchor = TargetWindowAnchor(10, target.bounds, displayW, displayH, 0, target.packageName)
        val region = RegionRect(100, 400, 900, 900)

        // Thin 3x300 px strip from IME overlapping bottom edge of region must trigger Occluded (B3)
        val ime = WindowSnapshot(
            windowId = 50,
            type = AccessibilityWindowTypes.TYPE_INPUT_METHOD,
            layer = 35,
            bounds = RegionRect(0, 897, 1080, 1800),
            regionRects = listOf(RegionRect(0, 897, 1080, 1800)),
            hasParent = false,
            isPip = false,
            displayId = 0,
            packageName = "com.google.android.inputmethod.latin",
        )
        val verify = TargetWindowResolver.verifyWatchState(
            anchor = anchor,
            effectiveRegion = region,
            systemBarRects = bars,
            windows = listOf(target, ime),
            ownWindowIds = emptySet(),
            ownOverlayRects = emptyList(),
            ownPackageName = "me.rerere.rikkihub",
            displayId = 0,
            currentRotation = 0,
            requireFullDisplayGeometry = true,
        )
        assertEquals(WatchVerifyResult.Occluded, verify)

        // Rotation triggers Rotated
        val rotated = TargetWindowResolver.verifyWatchState(
            anchor = anchor,
            effectiveRegion = region,
            systemBarRects = bars,
            windows = listOf(target),
            ownWindowIds = emptySet(),
            ownOverlayRects = emptyList(),
            ownPackageName = "me.rerere.rikkihub",
            displayId = 0,
            currentRotation = 1,
            requireFullDisplayGeometry = true,
        )
        assertEquals(WatchVerifyResult.Rotated, rotated)
    }

    @Test
    fun verifiedCropAccepts1To1AndUniformScaleAndRejectsDistortedBuffer() {
        val anchor = TargetWindowAnchor(10, RegionRect(0, 0, 1080, 2400), 1080, 2400, 0, "pkg")
        val region = RegionRect(100, 200, 600, 500)

        val exact = TargetWindowResolver.computeVerifiedCrop(anchor, region, 1080, 2400)
        assertNotNull(exact)
        assertEquals(region, exact!!.cropRect)

        val uniformHalf = TargetWindowResolver.computeVerifiedCrop(anchor, region, 540, 1200)
        assertNotNull(uniformHalf)
        assertEquals(RegionRect(50, 100, 300, 250), uniformHalf!!.cropRect)

        // Non-uniform aspect distortion (e.g. shadowed/letterboxed surface) must return null
        assertNull(TargetWindowResolver.computeVerifiedCrop(anchor, region, 1080, 1800))
    }
}

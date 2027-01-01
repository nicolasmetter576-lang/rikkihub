package me.rerere.rikkihub.ui.theme

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.colorspace.ColorSpace
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.unit.IntSize
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadingPaperTilingTest {

    private class FakeImageBitmap(
        override val width: Int,
        override val height: Int,
    ) : ImageBitmap {
        override val colorSpace: ColorSpace = ColorSpaces.Srgb
        override val hasAlpha: Boolean = false
        override val config: ImageBitmapConfig = ImageBitmapConfig.Argb8888
        override fun readPixels(
            buffer: IntArray,
            startX: Int,
            startY: Int,
            width: Int,
            height: Int,
            bufferOffset: Int,
            stride: Int,
        ) = Unit
        override fun prepareToDraw() = Unit
    }

    private fun themeSource(name: String): String {
        val base = File("src/main/java/me/rerere/rikkihub/ui/theme")
            .takeIf { it.isDirectory } ?: File("app/src/main/java/me/rerere/rikkihub/ui/theme")
        return File(base, name).readText()
    }

    @Test
    fun `pure paper grain chooses sub-viewport tile size and marks tiled when smaller than viewport`() {
        val viewport = IntSize(922, 2048)
        val tileSize = readingPaperTileDimensions(photo = false, viewport = viewport, density = 2.56f)

        assertTrue("Tile width must be smaller than viewport", tileSize.width < viewport.width)
        assertTrue("Tile height must be smaller than viewport", tileSize.height < viewport.height)
        assertEquals(tileSize.width, tileSize.height)
        assertTrue(shouldUseTiledReadingPaper(tileSize, viewport, allowTiled = true))
        assertFalse(shouldUseTiledReadingPaper(tileSize, viewport, allowTiled = false))

        // Tiny swatches (smaller than grain period) match the viewport and need no tiling.
        val swatch = IntSize(80, 46)
        val swatchTile = readingPaperTileDimensions(photo = false, viewport = swatch, density = 3.0f)
        assertEquals(swatch, swatchTile)
        assertFalse(shouldUseTiledReadingPaper(swatchTile, swatch, allowTiled = true))

        // Photo backgrounds always cover the full viewport and never tile.
        val photoTile = readingPaperTileDimensions(photo = true, viewport = viewport, density = 2.56f)
        assertEquals(viewport, photoTile)
        assertFalse(shouldUseTiledReadingPaper(photoTile, viewport, allowTiled = true))
    }

    @Test
    fun `opaque bitmap covering viewport skips redundant background fill`() {
        val base = plainReadingPaper(
            ReadingPreset(ReadingStyle(name = "Rice", bg = "#EBE4D4", ink = "#2F2B24", paper = true, strength = 40)),
        )
        val fakeTile = FakeImageBitmap(546, 546)
        val fakeFull = FakeImageBitmap(1080, 2400)

        // Plain paper without bitmap still draws bg.
        assertFalse(shouldSkipReadingPaperBgFill(base, Size(1080f, 2400f), IntSize(1080, 2400)))

        // Tiled opaque paper covers any canvas size via ImageShader repeat -> skip redundant bg fill.
        val tiledOpaque = base.copy(bitmap = fakeTile, tiled = true, opaqueBitmap = true)
        assertTrue(shouldSkipReadingPaperBgFill(tiledOpaque, Size(1080f, 2400f), IntSize(1080, 2400)))
        assertTrue(shouldSkipReadingPaperBgFill(tiledOpaque, Size(1440f, 3200f), IntSize(1080, 2400)))

        // Non-tiled opaque full-viewport paper skips bg fill only when viewport covers canvas.
        val fullOpaque = base.copy(bitmap = fakeFull, tiled = false, opaqueBitmap = true)
        assertTrue(shouldSkipReadingPaperBgFill(fullOpaque, Size(1080f, 2400f), IntSize(1080, 2400)))
        assertFalse(shouldSkipReadingPaperBgFill(fullOpaque, Size(1200f, 2400f), IntSize(1080, 2400)))

        // Non-opaque bitmap (e.g. framed contain picture with transparent borders) must still draw bg.
        val nonOpaque = base.copy(bitmap = fakeFull, tiled = false, opaqueBitmap = false)
        assertFalse(shouldSkipReadingPaperBgFill(nonOpaque, Size(1080f, 2400f), IntSize(1080, 2400)))
    }

    @Test
    fun `ReadingSurface uses cached repeated ShaderBrush and Appearance moves cloth off main thread`() {
        val surface = themeSource("ReadingSurface.kt")
        assertTrue(surface.contains("ShaderBrush(ImageShader(bitmap, TileMode.Repeated, TileMode.Repeated))"))
        assertTrue(surface.contains("drawWithCache"))
        assertTrue(surface.contains("allowTiled = true"))

        val appearance = themeSource("Appearance.kt")
        assertTrue(appearance.contains("ClothTextureCache"))
        assertTrue(appearance.contains("Dispatchers.Default"))
        assertFalse(appearance.contains("private val cloth by lazy"))
    }
}

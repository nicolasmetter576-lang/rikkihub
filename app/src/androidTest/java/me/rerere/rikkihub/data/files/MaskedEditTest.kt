package me.rerere.rikkihub.data.files

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory

@RunWith(AndroidJUnit4::class)
class MaskedEditTest {
    private val dir = createTempDirectory(
        InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.toPath(), "masked-edit"
    ).toFile()
    private val output = File(dir, "out.png")

    @After
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun png(name: String, w: Int, h: Int, color: (Int, Int) -> Int): File {
        val pixels = IntArray(w * h) { color(it % w, it / w) }
        val bitmap = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        return File(dir, name).also { file ->
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }

    @Test
    fun onlySelectedSubjectReachesServerAndOutsidePixelsStayIdentical() {
        val source = png("source.png", 320, 200) { x, y ->
            when {
                (x - 90) * (x - 90) + (y - 100) * (y - 100) <= 38 * 38 -> Color.RED
                (x - 230) * (x - 230) + (y - 100) * (y - 100) <= 38 * 38 -> Color.GREEN
                else -> Color.TRANSPARENT
            }
        }
        val mask = png("mask.png", 320, 200) { x, y ->
            if ((x - 90) * (x - 90) + (y - 100) * (y - 100) <= 56 * 56) Color.TRANSPARENT else Color.WHITE
        }
        val edit = MaskedEdit(source, mask, "1024x640")
        val parts = edit.prepare(dir)
        val upload = BitmapFactory.decodeFile(parts.first())
        val matte = BitmapFactory.decodeFile(parts.last())
        assertEquals(Color.RED, upload.getPixel(512, 320))
        assertEquals(0, Color.alpha(matte.getPixel(512, 320)))
        assertEquals(255, Color.alpha(matte.getPixel(0, 0)))
        val pixels = IntArray(upload.width * upload.height)
        upload.getPixels(pixels, 0, upload.width, 0, 0, upload.width, upload.height)
        assertFalse(pixels.any { Color.green(it) > 0 })
        val patch = png("patch.png", 1024, 640) { _, _ -> Color.BLUE }
        assertFalse(edit.save(patch, output))
        val result = BitmapFactory.decodeFile(output.path)
        val before = BitmapFactory.decodeFile(source.path)
        val alpha = BitmapFactory.decodeFile(mask.path)
        assertEquals(320, result.width)
        assertEquals(200, result.height)
        for (y in 0 until 200) for (x in 0 until 320) {
            val expected = if (Color.alpha(alpha.getPixel(x, y)) == 0) Color.BLUE else before.getPixel(x, y)
            assertEquals("($x, $y)", expected, result.getPixel(x, y))
        }
        val preview = edit.preview(BitmapFactory.decodeFile(patch.path))
        assertTrue(preview.sameAs(result))
    }

    @Test
    fun transparentPatchClearsSelectedPixelsAndReportsCompleteErasure() {
        val source = png("base.png", 201, 153) { _, _ -> Color.RED }
        val mask = png("mask.png", 201, 153) { x, y ->
            when {
                x < 10 && y < 10 || x > 190 && y > 145 -> Color.TRANSPARENT
                else -> Color.WHITE
            }
        }
        val edit = MaskedEdit(source, mask, null)
        val patch = png("erase.png", 1024, 1024) { _, _ -> Color.TRANSPARENT }
        assertTrue(edit.save(patch, output))
        val result = BitmapFactory.decodeFile(output.path)
        assertEquals(0, result.getPixel(0, 0))
        assertEquals(0, result.getPixel(200, 152))
        assertEquals(Color.RED, result.getPixel(100, 65))
    }

    @Test
    fun softMaskMixesPremultipliedColors() {
        val source = png("base.png", 128, 128) { _, _ -> Color.RED }
        val mask = png("mask.png", 128, 128) { x, _ -> if (x < 32) 0 else 0x80000000.toInt() }
        val patch = png("patch.png", 1024, 1024) { _, _ -> Color.BLUE }
        val edit = MaskedEdit(source, mask, null)
        assertFalse(edit.save(patch, output))
        assertEquals(Color.rgb(128, 0, 127), BitmapFactory.decodeFile(output.path).getPixel(64, 64))
    }

    @Test(expected = IOException::class)
    fun mismatchedResultIsNotStretched() {
        val source = png("source.png", 120, 100) { _, _ -> Color.BLACK }
        val mask = png("mask.png", 120, 100) { x, _ -> if (x < 60) 0 else Color.WHITE }
        MaskedEdit(source, mask, "1024x640").save(source, output)
    }
}

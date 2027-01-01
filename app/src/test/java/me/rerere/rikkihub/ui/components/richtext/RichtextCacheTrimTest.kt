package me.rerere.rikkihub.ui.components.richtext

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RichtextCacheTrimTest {

    private fun appSource(relative: String): String {
        val base = File("src/main/java/me/rerere/rikkihub")
            .takeIf { it.isDirectory } ?: File("app/src/main/java/me/rerere/rikkihub")
        return File(base, relative).readText()
    }

    @Test
    fun `clearSimpleHtmlCache evicts cached parsed documents and large html bypasses cache`() {
        clearSimpleHtmlCache()
        val html = "<p>Hello <b>RikkiHub</b></p>"
        val first = parseSimpleHtmlDocument(html)
        val second = parseSimpleHtmlDocument(html)
        assertSame("Repeated parse within size limit must hit cache", first, second)
        assertEquals("Hello RikkiHub", first.body().text())

        clearSimpleHtmlCache()
        val third = parseSimpleHtmlDocument(html)
        assertNotSame("clearSimpleHtmlCache must evict previous Document", first, third)
        assertEquals("Hello RikkiHub", third.body().text())

        val oversized = "<p>" + "a".repeat(16_500) + "</p>"
        val bigFirst = parseSimpleHtmlDocument(oversized)
        val bigSecond = parseSimpleHtmlDocument(oversized)
        assertNotSame("Oversized HTML must not be cached", bigFirst, bigSecond)
        clearSimpleHtmlCache()
    }

    @Test
    fun `clearLatexCaches is safe and partial streaming formulas do not spam stderr`() {
        clearLatexCaches()
        val originalErr = System.err
        val captured = ByteArrayOutputStream()
        try {
            System.setErr(PrintStream(captured, true, Charsets.UTF_8.name()))
            assertNull(getLatexDrawable(latex = """\frac{1""", fontSize = 36f, color = 0xFF000000.toInt(), background = 0))
            assertTrue(splitLatex(latex = """\begin{matrix} a &""", maxWidthPx = 400f, fontSize = 36f, color = 0xFF000000.toInt()).isEmpty())
            clearLatexCaches()
        } finally {
            System.setErr(originalErr)
        }
        assertEquals("Streaming LaTeX parse fallback must not print stack traces", "", captured.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun `onTrimMemory, Coil child client, and micro-widget optimizations are wired`() {
        val app = appSource("RikkihubApp.kt")
        assertTrue(app.contains("import me.rerere.rikkihub.di.newChildClient"))
        assertTrue(app.contains("callFactory = { get<OkHttpClient>().newChildClient() }"))
        assertTrue(app.contains("me.rerere.rikkihub.ui.components.richtext.clearLatexCaches()"))
        assertTrue(app.contains("me.rerere.rikkihub.ui.components.richtext.clearSimpleHtmlCache()"))

        val latex = appSource("ui/components/richtext/LatexText.kt")
        assertFalse("LatexText must not call printStackTrace()", latex.contains("printStackTrace()"))
        assertTrue(latex.contains("internal fun clearLatexCaches()"))

        val shimmer = appSource("ui/modifier/Shimmer.kt")
        assertTrue(shimmer.contains("if (!isLoading) return this"))
        assertFalse(shimmer.contains("composed {"))
        assertTrue(shimmer.contains("drawWithCache"))
        assertTrue(shimmer.contains("shader.setLocalMatrix(matrix)"))

        val dot = appSource("ui/components/ui/DotLoading.kt")
        assertTrue(dot.contains("graphicsLayer { alpha = alphaState.value }"))
        assertFalse(dot.contains(".alpha("))

        val aurora = appSource("ui/pages/chat/MeshGradientBackground.kt")
        assertTrue(aurora.contains("LocalLifecycleOwner"))
        assertTrue(aurora.contains("isPowerSaveMode"))
        assertTrue(aurora.contains("withFrameNanos"))

        val distillVm = appSource("ui/pages/distill/DistillVM.kt")
        assertTrue(distillVm.contains("var lastScrollAnchor: DistillScrollAnchor?"))
        assertTrue(distillVm.contains("fun updateScrollAnchorQuiet(anchor: DistillScrollAnchor)"))

        val library = appSource("ui/pages/distill/LibrarySection.kt")
        assertTrue(library.contains("selectedBlockIdsByStyle: Map<String, Set<String>> = remember(state.selectedBlocks)"))
    }
}

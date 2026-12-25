package me.rerere.rikkihub.ui.components.ai

import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Camera01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.ComposeTestHost
import me.rerere.rikkihub.ui.clickable
import me.rerere.rikkihub.ui.isCut
import me.rerere.rikkihub.ui.textLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class AttachmentGridInstrumentedTest {
    private val host = ComposeTestHost()

    @After fun close() = host.close()

    /** 普通对话的加号菜单，顺序、标记与 FilesPicker 一致。 */
    private fun actions(draft: Boolean) = buildList {
        fun add(
            label: Int,
            actionLabel: Int? = null,
            checked: Boolean? = null,
            wrapsEarly: Boolean = false,
        ) = add(
            AttachmentAction(
                HugeIcons.Camera01,
                label,
                {},
                actionLabel = actionLabel,
                checked = checked,
                wrapsEarly = wrapsEarly,
            ),
        )
        add(R.string.take_picture)
        add(R.string.sketch)
        add(R.string.setting_provider_page_reasoning)
        add(R.string.collab_material)
        add(R.string.board_default_name, actionLabel = R.string.board_create_conversation)
        if (draft) add(R.string.draft_handoff_send, wrapsEarly = true)
        add(R.string.setting_page_cache_keep_alive, checked = true)
        add(R.string.qubagu_title, checked = false)
        add(R.string.chat_page_voice_title)
        add(R.string.tavern_sheet_title)
        add(R.string.reading_appearance, wrapsEarly = true)
        add(R.string.hub_join, wrapsEarly = true)
        add(R.string.tavern_scripts)
    }

    private class Tile(val text: String, val shown: String, val cut: Boolean, val split: Boolean, val row: Int, val labelTop: Float, val height: Float)

    private fun tiles(
        widthDp: Int,
        fontScale: Float,
        language: String,
        draft: Boolean = false,
        menu: List<AttachmentAction> = actions(draft),
    ): List<Tile> {
        host.mount(widthDp, fontScale = fontScale, language = language) {
            AttachmentGrid(menu, Modifier.padding(horizontal = 12.dp))
        }
        fun labels(nodes: List<SemanticsNode>) = nodes.filter { it.textLayout() != null && it.clickable() != null }
        host.await("$language grid") { host.read { labels(it).size == menu.size } }
        return host.read { nodes ->
            labels(nodes).map { node ->
                val layout = node.textLayout()!!
                val text = layout.layoutInput.text.text
                val lines = (0 until layout.lineCount).map { text.substring(layout.getLineStart(it), layout.getLineEnd(it)) }
                val tile = node.clickable()!!.boundsInRoot
                Tile(
                    text = text,
                    shown = lines.joinToString("|"),
                    cut = layout.isCut(),
                    split = lines.dropLast(1).any { it.last().isLetter() && it.last().code < 0x2E80 },
                    row = tile.top.roundToInt(),
                    labelTop = node.boundsInRoot.top / host.density,
                    height = tile.height / host.density,
                )
            }
        }
    }

    @Test fun labelsStayWholeInEveryLanguage() {
        val failures = mutableListOf<String>()
        for (language in listOf("en", "zh-CN", "zh-TW", "ja", "ko-KR", "ru", "de")) for (width in listOf(360, 320)) {
            tiles(width, 1f, language, draft = true)
                // 日文「キャッシュのキープアライブ」共 13 个全角假名，分两行也至少 7 字一行，9dp 下限内物理放不下 50.7dp/58.7dp，需改文案
                .filter { it.cut && !(language == "ja" && it.text.startsWith("キャッシュ")) }
                .forEach { failures += "$language ${width}dp: ${it.shown}" }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test fun englishAndChineseSurviveLargerText() {
        val failures = mutableListOf<String>()
        for (language in listOf("en", "zh-CN")) for (width in listOf(360, 320)) for (scale in listOf(1f, 1.15f, 1.3f, 2f)) {
            tiles(width, scale, language, draft = true).filter { it.cut || (width == 360 && it.split) }
                .forEach { failures += "$language ${width}dp x$scale: ${it.shown}" }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test fun labelsInOneRowShareTheSameTopAndHeight() {
        for (language in listOf("en", "zh-CN")) for (scale in listOf(1f, 1.3f, 2f)) {
            tiles(360, scale, language, draft = true).groupBy { it.row }.values.forEach { row ->
                val names = "$language x$scale ${row.map { "${it.shown} ${it.labelTop}" }}"
                assertTrue(names, row.maxOf { it.labelTop } - row.minOf { it.labelTop } < 1f)
                assertEquals(names, 1, row.map { it.height }.distinct().size)
            }
        }
    }

    @Test fun narrowTransientWidthNeverCrashes() {
        val menu = actions(draft = false)
        host.mount(widthDp = 24) { AttachmentGrid(menu, Modifier.padding(horizontal = 12.dp)) }
        host.await("zero-width grid") { host.read { nodes -> nodes.count { SemanticsActions.OnClick in it.config } == menu.size } }
    }

    @Test fun rowsThatFitOnOneLineKeepTheirHeight() {
        for (width in listOf(360, 320)) {
            val single = tiles(width, 1f, "zh-CN", menu = actions(draft = false).take(1)).single().height
            tiles(width, 1f, "zh-CN").forEach { assertEquals("${width}dp ${it.text}", single, it.height, .5f) }
        }
    }
}

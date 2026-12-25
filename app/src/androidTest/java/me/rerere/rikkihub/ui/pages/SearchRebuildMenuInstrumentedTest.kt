package me.rerere.rikkihub.ui.pages

import android.content.res.Configuration
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.ComposeTestHost
import me.rerere.rikkihub.ui.pages.search.SearchPage
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class SearchRebuildMenuInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val english = context.createConfigurationContext(
        Configuration(context.resources.configuration).apply { setLocale(Locale.ENGLISH) },
    )
    private val host = ComposeTestHost()

    @After fun close() = host.close()

    @Test fun rebuildIsNamedInAMenuAndStillAsksFirst() {
        val rebuild = english.getString(R.string.search_page_rebuild_button)
        val explanation = english.getString(R.string.search_page_rebuild_index_desc)
        host.mount(widthDp = 360) { SearchPage() }
        host.await("search page") { host.has(english.getString(R.string.search_page_title)) }
        assertFalse("Rebuild must not sit behind a bare refresh icon", host.has(rebuild))

        host.click(english.getString(R.string.more_options))
        host.click(rebuild)
        host.await("confirmation") { host.has(explanation) }
        host.click(english.getString(R.string.cancel))
        host.await("closed confirmation") { !host.has(explanation) }
    }
}

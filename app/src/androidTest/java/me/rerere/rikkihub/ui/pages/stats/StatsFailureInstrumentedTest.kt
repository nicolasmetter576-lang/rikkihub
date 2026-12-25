package me.rerere.rikkihub.ui.pages.stats

import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.data.ai.UsageAmount
import me.rerere.rikkihub.data.ai.UsageProviderKind
import me.rerere.rikkihub.data.ai.UsageRange
import me.rerere.rikkihub.data.ai.UsageStatsReport
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

/** 失败只出现在自己那一块，其余内容照常显示。 */
@RunWith(AndroidJUnit4::class)
class StatsFailureInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var scenario: ActivityScenario<RouteActivity>
    private var stats by mutableStateOf(AppStats())
    private var retries = 0

    private val report = UsageStatsReport(
        range = UsageRange.D30, bucketUnit = "day", total = UsageAmount(requests = 4321),
        trend = emptyList(), models = emptyList(), sources = emptyList(), providers = emptyList(),
    )
    private val requests = formatCount(4321)
    private val overview = StatsOverview(
        conversations = 876, messages = 5, requestsPerDay = mapOf(LocalDate.now() to 1), launchCount = 3, loadedAt = 1_700_000_000_000,
    )

    @Before fun open() {
        scenario = ActivityScenario.launch(Intent(context, RouteActivity::class.java))
        // 应用自己的首屏可能晚一步盖上来，没看到页面就再放一次
        repeat(3) {
            scenario.onActivity { activity ->
                activity.setContent {
                    RikkihubTheme {
                        Box(Modifier.safeDrawingPadding()) {
                            StatsContent(stats, PaddingValues(), onRangeChange = {}, onRetry = { retries++ }, onDelete = {})
                        }
                    }
                }
            }
            if (appears(string(R.string.stats_range_7d), 4_000)) return
        }
        error("The stats page did not appear")
    }

    @After fun close() = scenario.close()

    @Test fun aQuotaFailureKeepsTheReportAndNamesTheProvider() {
        show(AppStats(report = report, overview = overview, failedQuotas = setOf(UsageProviderKind.DEVIN)))
        assertShown(requests)
        assertShown(context.getString(R.string.stats_quota_update_failed, "Devin"))
        assertAbsent(string(R.string.stats_load_failed))
    }

    @Test fun aFailedRangeOffersRetryWithoutTheOldNumbers() {
        show(AppStats(range = UsageRange.D7, report = report, reportFailed = true))
        assertShown(string(R.string.stats_load_failed))
        assertShown(string(R.string.stats_range_30d))
        assertAbsent(requests)
        find(string(R.string.stats_refresh)).let { found ->
            var target = found
            while (target != null && !target.isClickable) target = target.parent
            assertNotNull("retry button", target)
            target!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        instrumentation.waitForIdleSync()
        assertEquals(1, retries)
    }

    @Test fun aFailedUpdateKeepsTheOldReportAndSaysWhenItWasRead() {
        show(AppStats(report = report, reportLoadedAt = 1_700_000_000_000, reportFailed = true))
        assertShown(requests)
        assertShown(context.getString(R.string.stats_update_failed, "").substringBefore('.').trim(), exact = false)
        assertAbsent(string(R.string.stats_load_failed))
    }

    @Test fun anUnreadOverviewShowsNoZeros() {
        show(AppStats(overviewFailed = true))
        assertShown(string(R.string.stats_page_heatmap_title))
        assertShown(string(R.string.stats_load_failed))
        assertAbsent(string(R.string.stats_page_total_conversations))
    }

    private fun string(id: Int) = context.getString(id)

    private fun show(next: AppStats) {
        instrumentation.runOnMainSync { stats = next }
        instrumentation.waitForIdleSync()
        SystemClock.sleep(500)
    }

    private fun find(text: String, exact: Boolean = true): AccessibilityNodeInfo? {
        fun visit(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (!node.refresh()) return null
            val shown = node.text?.toString()
            if ((shown == text || !exact && shown?.contains(text) == true) &&
                !Rect().also(node::getBoundsInScreen).isEmpty
            ) return node
            for (i in 0 until node.childCount) node.getChild(i)?.let(::visit)?.let { return it }
            return null
        }
        return instrumentation.uiAutomation.rootInActiveWindow?.takeIf { it.packageName == context.packageName }?.let(::visit)
    }

    private fun appears(text: String, timeoutMs: Long = 8_000, exact: Boolean = true): Boolean {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < end) {
            if (find(text, exact) != null) return true
            SystemClock.sleep(80)
        }
        return false
    }

    private fun assertShown(text: String, exact: Boolean = true) = assertEquals("shows: $text", true, appears(text, exact = exact))

    private fun assertAbsent(text: String) = assertNull("must not show: $text", find(text))
}

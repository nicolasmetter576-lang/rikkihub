package me.rerere.rikkihub.data.update

import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.ui.components.ui.toast.ToastAction
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.components.ui.toast.Toaster
import me.rerere.rikkihub.ui.components.ui.toast.rememberToasterState
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds

@RunWith(AndroidJUnit4::class)
class AppUpdateNotificationInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var scenario: ActivityScenario<RouteActivity>

    @Before
    fun setUp() {
        scenario = ActivityScenario.launch(Intent(context, RouteActivity::class.java))
    }

    @After
    fun tearDown() {
        if (::scenario.isInitialized) scenario.close()
    }

    @Test
    fun updateNotificationBannerOpensReleaseUrlOnBodyClickAndActionClick() {
        val openedUrls = CopyOnWriteArrayList<String>()
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val baseUrl = "http://127.0.0.1:${server.localPort}"
        val expectedUrl = "$baseUrl/nicolasmetter576-lang/rikkihub/releases/tag/v2.999.0"
        val serverThread = thread(isDaemon = true) {
            runCatching {
                while (!server.isClosed) {
                    val socket = server.accept()
                    socket.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val response = "HTTP/1.1 302 Found\r\n" +
                            "Location: $expectedUrl\r\n" +
                            "Content-Length: 0\r\n" +
                            "Connection: close\r\n\r\n"
                        s.getOutputStream().write(response.toByteArray())
                        s.getOutputStream().flush()
                    }
                }
            }
        }

        try {
            var lastCheckedDay = Long.MIN_VALUE
            val checker = AppUpdateChecker(
                createClient = { OkHttpClient() },
                isAutoCheckEnabled = { true },
                readLastCheckedDay = { lastCheckedDay },
                writeLastCheckedDay = { lastCheckedDay = it },
                currentVersionProvider = { "2.124.0" },
                todayEpochDay = { 20_800L },
                releaseLatestUrl = "$baseUrl/nicolasmetter576-lang/rikkihub/releases/latest",
                apiLatestUrl = "$baseUrl/repos/nicolasmetter576-lang/rikkihub/releases/latest",
            )

            runBlocking { checker.checkIfDue() }
            val prompt = checkNotNull(checker.pendingPrompt.value)
            assertEquals("v2.999.0", prompt.tag)
            assertEquals(expectedUrl, prompt.url)

            val expectedMessage = context.getString(R.string.update_available_notification, prompt.displayVersion)
            val actionLabel = context.getString(R.string.update_notification_action)

            // 1. Tap on notification body opens the release URL and dismisses the banner.
            scenario.onActivity { activity ->
                activity.setContent {
                    RikkihubTheme {
                        val toastState = rememberToasterState()
                        LaunchedEffect(Unit) {
                            checker.consumePrompt(prompt)
                            val openRelease = { openedUrls.add(prompt.url); Unit }
                            toastState.show(
                                message = expectedMessage,
                                type = ToastType.Info,
                                duration = 15.seconds,
                                action = ToastAction(actionLabel, openRelease),
                                onClick = openRelease,
                            )
                        }
                        Box(Modifier.fillMaxSize()) {
                            Toaster(state = toastState, modifier = Modifier.align(Alignment.TopCenter))
                        }
                    }
                }
            }

            waitFor("prompt consumed") { checker.pendingPrompt.value == null }
            clickText(expectedMessage)
            waitFor("body click opens release URL") { openedUrls.size == 1 }
            assertEquals(expectedUrl, openedUrls[0])
            waitFor("banner dismissed after body click") { findByText(expectedMessage) == null }

            // 2. Tap on action button opens the release URL once and dismisses the banner.
            scenario.onActivity { activity ->
                activity.setContent {
                    RikkihubTheme {
                        val toastState = rememberToasterState()
                        LaunchedEffect(Unit) {
                            val openRelease = { openedUrls.add(prompt.url); Unit }
                            toastState.show(
                                message = expectedMessage,
                                type = ToastType.Info,
                                duration = 15.seconds,
                                action = ToastAction(actionLabel, openRelease),
                                onClick = openRelease,
                            )
                        }
                        Box(Modifier.fillMaxSize()) {
                            Toaster(state = toastState, modifier = Modifier.align(Alignment.TopCenter))
                        }
                    }
                }
            }

            clickText(actionLabel)
            waitFor("action click opens release URL") { openedUrls.size == 2 }
            assertEquals(expectedUrl, openedUrls[1])
            waitFor("banner dismissed after action click") { findByText(expectedMessage) == null }
        } finally {
            runCatching { server.close() }
            serverThread.join(1000)
        }
    }

    private fun allRoots(): List<AccessibilityNodeInfo> {
        val ui = instrumentation.uiAutomation
        val list = mutableListOf<AccessibilityNodeInfo>()
        ui.rootInActiveWindow?.let { list += it }
        ui.windows?.forEach { w -> w.root?.let { root -> if (root !in list) list += root } }
        return list
    }

    private fun findNode(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            if (predicate(node)) return node
            for (i in 0 until node.childCount) {
                visit(node.getChild(i))?.let { return it }
            }
            return null
        }
        for (root in allRoots()) {
            visit(root)?.let { return it }
        }
        return null
    }

    private fun findByText(text: String): AccessibilityNodeInfo? =
        findNode { it.text?.toString() == text }

    private fun clickText(text: String) {
        var node: AccessibilityNodeInfo? = null
        waitFor("text=$text") {
            node = findByText(text)
            node != null
        }
        var cur: AccessibilityNodeInfo? = node
        while (cur != null) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
            cur = cur.parent
        }
        assertTrue("Could not click $text", checkNotNull(node).performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun waitFor(label: String, ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (ready()) return
            SystemClock.sleep(80)
        }
        error("Timed out waiting for $label")
    }
}

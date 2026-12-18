package me.rerere.rikkihub.ui.pages

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.Density
import androidx.lifecycle.viewModelScope
import androidx.navigation3.ui.LocalNavAnimatedContentScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.rerere.mediagen.model.MediaKind
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.data.ai.TranslationRunner
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.entity.MediaCreationSessionEntity
import me.rerere.rikkihub.data.model.MediaCreationOutput
import me.rerere.rikkihub.data.model.MediaCreationRecord
import me.rerere.rikkihub.data.model.MediaCreationStatus
import me.rerere.rikkihub.data.repository.MediaCreationRepository
import me.rerere.rikkihub.ui.components.ui.toast.rememberToasterState
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalSharedTransitionScope
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.context.Navigator
import me.rerere.rikkihub.ui.pages.mediacreation.MediaCreationPage
import me.rerere.rikkihub.ui.pages.translator.TranslatorPage
import me.rerere.rikkihub.ui.pages.translator.TranslatorVM
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import java.time.Instant
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class TabletCreationInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation = instrumentation.uiAutomation
    private val koin = GlobalContext.get()
    private lateinit var activity: RouteActivity
    private var fraction by mutableFloatStateOf(1f)

    @OptIn(ExperimentalComposeUiApi::class)
    private fun mount(content: @Composable () -> Unit) {
        val scenario = ActivityScenario.launch<RouteActivity>(Intent(instrumentation.targetContext, RouteActivity::class.java))
        scenario.onActivity {
            activity = it
            it.setContent {
                RikkihubTheme {
                    SharedTransitionLayout {
                        CompositionLocalProvider(
                            LocalSharedTransitionScope provides this,
                            LocalNavController provides Navigator(mutableListOf()),
                            LocalSettings provides Settings(),
                            LocalToaster provides rememberToasterState(),
                        ) {
                            BoxWithConstraints(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
                                val density = minOf(constraints.maxWidth / 1182f, constraints.maxHeight / 738f)
                                CompositionLocalProvider(LocalDensity provides Density(density)) {
                                    Box(Modifier.fillMaxHeight().fillMaxWidth(fraction)) {
                                        AnimatedContent(Unit) { _ ->
                                            CompositionLocalProvider(LocalNavAnimatedContentScope provides this) { content() }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @After fun finish() {
        if (::activity.isInitialized) instrumentation.runOnMainSync { activity.finish() }
    }

    private fun find(tag: String, text: String? = null): AccessibilityNodeInfo? {
        fun visit(node: AccessibilityNodeInfo, container: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (!node.refresh()) return null
            val match = container ?: node.takeIf { it.viewIdResourceName == tag }
            if (match != null && (text == null || node.text?.contains(text) == true)) return match
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { visit(it, match) }?.let { return it }
            }
            return null
        }
        val root = automation.rootInActiveWindow ?: return null
        if (root.packageName != activity.packageName) return null
        return visit(root, null)
    }

    private fun await(label: String, details: () -> String = { "" }, check: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 10_000L
        while (SystemClock.uptimeMillis() < end) {
            if (check()) return
            SystemClock.sleep(80)
        }
        val root = automation.rootInActiveWindow
        error("Timed out waiting for $label, window=${root?.windowId}, app=${root?.packageName}, " +
            "destroyed=${activity.isDestroyed}, finishing=${activity.isFinishing}${details()}")
    }

    @Test fun translationStreamKeepsOneRequestAndBothTextsWhenNarrowing() {
        val resume = CompletableDeferred<Unit>()
        var calls = 0
        val runner = TranslationRunner(
            readSettings = { Settings() },
            streamTranslation = { _, _, _ ->
                flow {
                    calls++
                    emit("ferry")
                    resume.await()
                    emit("ferry terminal")
                }
            },
            recordHistory = { _, _, _, _ -> },
        )
        val vm = TranslatorVM(koin.get(), runner, koin.get())
        try {
            mount { TranslatorPage(vm) }
            await("wide translator") { find("translator_result") != null }
            instrumentation.runOnMainSync {
                vm.updateInputText("渡口")
                vm.translate()
            }
            await("separate translation") { find("translator_result", "ferry") != null }
            val original = Rect().also(find("translator_source")!!::getBoundsInScreen)
            val translated = Rect().also(find("translator_result")!!::getBoundsInScreen)
            assertTrue("The two texts cannot overlap", original.right <= translated.left || translated.right <= original.left)
            instrumentation.runOnMainSync { fraction = .48f }
            await("stacked translation") { find("translator_result") == null && find("translator_source", "ferry") != null }
            resume.complete(Unit)
            instrumentation.runOnMainSync { fraction = 1f }
            await("restored result") { find("translator_result", "ferry terminal") != null }
            assertEquals(1, calls)
            assertEquals("渡口", vm.inputText.value)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test fun mediaPreviewFollowsTheSelectedVersionWithoutReplacingTheDraft() {
        val repository = koin.get<MediaCreationRepository>()
        val id = Uuid.random()
        val provider = Uuid.random()
        val node = Uuid.random()
        val entry = MediaCreationSessionEntity(id.toString(), "Tablet test", """{"prompt":"draft-marker"}""", 1, 1)
        runBlocking { koin.get<AppDatabase>().mediaCreationDao().insertSession(entry) }
        try {
            val image = File(repository.sessionDir(id), "output.png")
            image.parentFile!!.mkdirs()
            val bitmap = Bitmap.createBitmap(32, 16, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.BLUE)
            image.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
            val output = MediaCreationOutput(repository.relativePath(image), "image/png", 32, 16)
            val versions = listOf("first-version", "second-version", "newest")
            runBlocking {
                for ((i, prompt) in versions.withIndex()) {
                    repository.insertRecord(
                        MediaCreationRecord(
                            sessionId = id, nodeId = if (i == 2) Uuid.random() else node,
                            providerId = provider, providerName = "local", modelId = "local", kind = MediaKind.IMAGE,
                            prompt = prompt, status = MediaCreationStatus.SUCCEEDED, outputs = listOf(output),
                            createAt = Instant.ofEpochMilli(10L + i),
                        ),
                    )
                }
            }
            mount { MediaCreationPage(id.toString()) }
            val row = "media_record_$node"
            fun awaitPreview(expected: String): AccessibilityNodeInfo {
                val initial = expected == "newest"
                val rowVersion = if (initial) "second-version" else expected
                lateinit var target: AccessibilityNodeInfo
                await("preview $expected", details = {
                    val item = find(row)
                    ", row=${versions.firstOrNull { find(row, it) != null }}, checked=${item?.isChecked}, " +
                        "clickable=${item?.isClickable}, preview=${versions.firstOrNull { find("media_preview", it) != null }}"
                }) {
                    if (find("media_preview", expected) == null) return@await false
                    target = find(row, rowVersion) ?: return@await false
                    // Compose exposes selected on a non-tab row as checked to accessibility.
                    target.isVisibleToUser && target.isEnabled && target.isClickable && target.isChecked == !initial
                }
                return target
            }
            val target = awaitPreview("newest")
            assertTrue("Select the older record", target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            awaitPreview("second-version")
            runBlocking { repository.switchVersion(node, -1) }
            awaitPreview("first-version")
            instrumentation.runOnMainSync { fraction = .48f }
            await("narrow timeline") { find("media_preview") == null && find("media_timeline") != null }
            instrumentation.runOnMainSync { fraction = 1f }
            awaitPreview("first-version")
            runBlocking {
                assertEquals("draft-marker", repository.getSession(id)!!.draft.prompt)
                assertEquals(3, repository.getRecordsOfSession(id).size)
            }
        } finally {
            finish()
            runBlocking { repository.deleteSession(id) }
        }
    }
}

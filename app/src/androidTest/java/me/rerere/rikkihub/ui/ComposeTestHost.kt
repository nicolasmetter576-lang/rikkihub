package me.rerere.rikkihub.ui

import android.content.Intent
import android.content.res.Configuration
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.ui.components.ui.toast.rememberToasterState
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalSharedTransitionScope
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.context.Navigator
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import java.util.Locale

/** 按指定宽度、字号和语言挂一块界面，直接读语义树里的文字排版结果。 */
internal class ComposeTestHost {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private var activity: RouteActivity? = null
    private var content: @Composable () -> Unit = {}
    private var generation = 0

    /** 当前视口里 1dp 折合的像素，随 [mount] 更新。 */
    @Volatile var density = 1f
        private set

    fun mount(
        widthDp: Int,
        heightDp: Int = 640,
        fontScale: Float = 1f,
        language: String = "en",
        content: @Composable () -> Unit,
    ) {
        val tag = "host-${++generation}"
        this.content = {
            RikkihubTheme {
                SharedTransitionLayout {
                    CompositionLocalProvider(
                        LocalSharedTransitionScope provides this,
                        LocalNavController provides Navigator(mutableListOf()),
                        LocalSettings provides Settings(),
                        LocalToaster provides rememberToasterState(),
                    ) {
                        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
                            val fit = minOf(
                                LocalDensity.current.density,
                                constraints.maxWidth / widthDp.toFloat(),
                                constraints.maxHeight / heightDp.toFloat(),
                            )
                            density = fit
                            val base = LocalContext.current
                            val localized = remember(language) {
                                base.createConfigurationContext(
                                    Configuration(base.resources.configuration).apply {
                                        setLocale(Locale.forLanguageTag(language))
                                    },
                                )
                            }
                            CompositionLocalProvider(
                                LocalContext provides localized,
                                LocalConfiguration provides localized.resources.configuration,
                                LocalDensity provides Density(fit, fontScale),
                            ) {
                                key(tag) {
                                    Box(Modifier.width(widthDp.dp).height(heightDp.dp).testTag(tag)) { content() }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (activity == null) {
            ActivityScenario.launch<RouteActivity>(Intent(instrumentation.targetContext, RouteActivity::class.java))
        }
        activity = null
        attach()
        await("mounted content") {
            read { nodes -> nodes.any { it.config.getOrNull(SemanticsProperties.TestTag) == tag } }
        }
    }

    /** RouteActivity 启动后可能自己重建一次，内容要跟着重新挂上。 */
    private fun attach() = instrumentation.runOnMainSync {
        val current = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
            .filterIsInstance<RouteActivity>().firstOrNull() ?: return@runOnMainSync
        if (current !== activity) {
            activity = current
            val body = content
            current.setContent { body() }
        }
    }

    fun close() {
        instrumentation.runOnMainSync { activity?.finish() }
    }

    fun await(label: String, check: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 15_000L
        while (SystemClock.uptimeMillis() < end) {
            attach()
            if (check()) return
            SystemClock.sleep(80)
        }
        error("Timed out waiting for $label, visible: ${read { nodes -> nodes.map { it.label() }.filter(String::isNotEmpty) }}")
    }

    fun <T> read(block: (List<SemanticsNode>) -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync {
            result = runCatching {
                block(
                    WindowInspector.getGlobalWindowViews().flatMap(::composeRoots)
                        .flatMap { it.semanticsOwner.unmergedRootSemanticsNode.tree() },
                )
            }
        }
        return result!!.getOrThrow()
    }

    fun has(label: String): Boolean = read { nodes -> nodes.any { it.label() == label } }

    /** 点最近的可点上级，[last] 用来在同名控件里取靠后的那个。 */
    fun click(label: String, last: Boolean = false) {
        await("clickable $label") {
            read { nodes ->
                val matches = nodes.filter { it.label() == label }.mapNotNull { it.clickable() }
                val target = if (last) matches.lastOrNull() else matches.firstOrNull()
                target?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true
            }
        }
    }

    private fun composeRoots(view: View): List<ViewRootForTest> = buildList {
        if (view is ViewRootForTest) add(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) addAll(composeRoots(view.getChildAt(i)))
    }

    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }
}

internal fun SemanticsNode.label(): String =
    config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()
        ?: config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()

internal fun SemanticsNode.clickable(): SemanticsNode? =
    generateSequence(this) { it.parent }.firstOrNull {
        SemanticsActions.OnClick in it.config && SemanticsProperties.Disabled !in it.config
    }

/** 语义树给出的 hasVisualOverflow 在文字窄于可用宽度时也会为真，这里只看真正少显示的字。 */
internal fun TextLayoutResult.isCut(): Boolean =
    multiParagraph.didExceedMaxLines || (0 until lineCount).any(::isLineEllipsized)

internal fun SemanticsNode.textLayout(): TextLayoutResult? {
    val results = mutableListOf<TextLayoutResult>()
    config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
    return results.firstOrNull()
}

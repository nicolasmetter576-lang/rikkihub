package me.rerere.baselineprofile

import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Generates the startup profile (cold start only) and the baseline profile (chat rendering, drawer, settings).
 *
 * We recommend you start with this but add important user flows to the profile to improve their performance.
 * Refer to the [baseline profile documentation](https://d.android.com/topic/performance/baselineprofiles)
 * for more information.
 *
 * You can run the generator with the "Generate Baseline Profile" run configuration in Android Studio or
 * the equivalent `generateBaselineProfile` gradle task:
 * ```
 * ./gradlew :app:generateReleaseBaselineProfile
 * ```
 * The run configuration runs the Gradle task and applies filtering to run only the generators.
 *
 * Check [documentation](https://d.android.com/topic/performance/benchmarking/macrobenchmark-instrumentation-args)
 * for more information about available instrumentation arguments.
 *
 * After you run the generator, you can verify the improvements running the [StartupBenchmarks] benchmark.
 *
 * When using this class to generate a baseline profile, only API 33+ or rooted API 28+ are supported.
 *
 * The minimum required version of androidx.benchmark to generate a baseline profile is 1.2.0.
 **/
@RunWith(AndroidJUnit4::class)
@LargeTest
class BaselineProfileGenerator {

    @get:Rule
    val rule = BaselineProfileRule()

    private val packageName: String
        get() = InstrumentationRegistry.getArguments().getString("targetAppId")
            ?: throw Exception("targetAppId not passed as instrumentation runner arg")

    /** Cold start up to an interactive chat page; the only journey in the startup profile (DEX layout). */
    @Test
    fun startup() = rule.collect(packageName = packageName, includeInStartupProfile = true) {
        pressHome()
        startActivityAndWait()
        device.wait(Until.hasObject(By.res("chat_input")), 10_000)
    }

    /**
     * Hot paths after startup: long-press send adds a user message without calling a model,
     * so Markdown, table, code highlighting and formula rendering run offline; then the
     * drawer (absent on wide screens, where it is always open) and the settings page.
     */
    @Test
    fun chatRenderingAndSettings() = rule.collect(packageName = packageName, includeInStartupProfile = false) {
        pressHome()
        startActivityAndWait()
        device.wait(Until.hasObject(By.res("chat_input")), 10_000)

        val input = device.findObject(By.res("chat_input")) ?: error("chat input not found")
        input.click()
        input.text = MESSAGE
        device.wait(Until.hasObject(By.res("chat_send_button")), 3_000)
        device.findObject(By.res("chat_send_button"))?.longClick()
        device.wait(Until.hasObject(By.textContains("Hello Rikkihub")), 10_000)
        device.waitForIdle()

        device.findObject(By.res("chat_drawer_button"))?.click()
        device.wait(Until.hasObject(By.res("drawer_settings_button")), 5_000)
        device.findObject(By.res("drawer_settings_button"))?.click()
        device.waitForIdle()
        device.pressBack()
        device.waitForIdle()
    }

    private companion object {
        val MESSAGE = """
            # Hello Rikkihub

            这是一段 **Markdown** 文本，包含 *斜体*、`行内代码` 和列表：

            - 第一项
            - [链接](https://github.com)

            > 引用块示例

            | 名称 | 数值 |
            | --- | --- |
            | alpha | 1 |
            | beta | 2 |

            公式：${'$'}E=mc^2${'$'}

            ```kotlin
            fun main() {
                println("Hello, world!")
            }
            ```
        """.trimIndent()
    }
}

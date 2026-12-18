package me.rerere.rikkihub.ui.pages.chat.cli

import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.data.cli.AcpAgentInfo
import me.rerere.rikkihub.data.cli.AcpChoice
import me.rerere.rikkihub.data.cli.AcpConfigOption
import me.rerere.rikkihub.data.cli.AcpRuntimeInfo
import me.rerere.rikkihub.data.cli.AgyProfileMode
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliPermissionMode
import me.rerere.rikkihub.data.cli.CliProcessState
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.cli.CustomCliAgentConfig
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.ui.components.ui.toast.rememberToasterState
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.ColorMode
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class CliSessionSheetInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var scenario: ActivityScenario<RouteActivity>

    private val sampleRuntime = AcpRuntimeInfo(
        configOptions = listOf(
            AcpConfigOption(
                id = "model",
                name = "Model",
                category = "model",
                currentValue = "gemini-4-hydrogen",
                options = listOf(
                    AcpChoice("gemini-4-neon", "Gemini 4 Neon"),
                    AcpChoice("gemini-4-carbon", "Gemini 4 Carbon"),
                    AcpChoice("gemini-4-hydrogen", "Gemini 4 Hydrogen"),
                    AcpChoice("orch-neon", "Orchestrator (Neon)"),
                    AcpChoice("orch-carbon", "Orchestrator (Carbon)"),
                    AcpChoice("orch-argon", "Orchestrator (Argon)"),
                    AcpChoice("claude-opus-5.5", "Claude Opus 5.5"),
                    AcpChoice("claude-sonnet-5.5", "Claude Sonnet 5.5"),
                ),
            ),
            AcpConfigOption(
                id = "thought_level",
                name = "Thinking Level",
                category = "thought_level",
                currentValue = "extra",
                options = listOf(
                    AcpChoice("low", "Low"),
                    AcpChoice("medium", "Medium"),
                    AcpChoice("high", "High"),
                    AcpChoice("extra", "Extra"),
                ),
            ),
            AcpConfigOption(
                id = "mode",
                name = "Mode",
                category = "mode",
                currentValue = "default",
                options = listOf(
                    AcpChoice("default", "Default"),
                    AcpChoice("accept-edits", "Accept edits"),
                    AcpChoice("auto", "Auto"),
                    AcpChoice("plan", "Plan"),
                ),
            ),
        ),
        commandsReady = true,
    )

    @Before
    fun setUp() {
        scenario = ActivityScenario.launch(Intent(context, RouteActivity::class.java))
    }

    @After
    fun tearDown() {
        if (::scenario.isInitialized) scenario.close()
    }

    private fun mount(
        settings: Settings = Settings(),
        colorMode: ColorMode = ColorMode.DARK,
        content: @Composable () -> Unit,
    ) {
        scenario.onActivity { activity ->
            activity.setContent {
                RikkihubTheme(colorMode = colorMode) {
                    CompositionLocalProvider(
                        LocalSettings provides settings,
                        LocalToaster provides rememberToasterState(),
                    ) {
                        content()
                    }
                }
            }
        }
    }

    private fun sampleConversation(
        withHistory: Boolean = false,
        permissionMode: CliPermissionMode = CliPermissionMode.AUTO,
    ): Conversation {
        val nodes = if (withHistory) {
            listOf(
                MessageNode(
                    messages = listOf(
                        UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("hi"))),
                    ),
                ),
            )
        } else emptyList()
        return Conversation(
            assistantId = Uuid.random(),
            messageNodes = nodes,
            cliSession = ConversationCliSession(
                agentId = CliAgent.AGY,
                permissionMode = permissionMode,
                configValues = mapOf(
                    "model" to "gemini-4-hydrogen",
                    "thought_level" to "extra",
                    "mode" to "default",
                ),
                usesSharedWorkspace = true,
            ),
        )
    }

    private fun liveProcess(conversationId: Uuid, runtimeFlow: MutableStateFlow<AcpRuntimeInfo>) =
        CliProcessState(
            conversationId = conversationId,
            agentId = CliAgent.AGY,
            agent = AcpAgentInfo(
                name = "agy",
                version = "1.5.30",
                loadSession = true,
                resume = true,
                close = true,
                imagePrompts = true,
                authMethods = emptyList(),
                agySystemPromptAppend = true,
            ),
            runtime = runtimeFlow,
            busy = false,
        )

    @Test
    fun quickSheetSelectsModelWithoutDismissingAndSwitchesInPlaceToFull() {
        val conv = sampleConversation()
        val runtimeFlow = MutableStateFlow(sampleRuntime)
        var settingsState by mutableStateOf(Settings())
        var dismissed = false
        val picked = mutableListOf<Pair<String, String>>()

        mount(settings = settingsState) {
            CliSessionSheet(
                conversation = conv,
                assistant = Assistant(),
                settings = settingsState,
                workspaceId = "ws-test",
                processState = liveProcess(conv.id, runtimeFlow),
                onDismiss = { dismissed = true },
                onSelectAgent = {},
                onPermissionMode = {},
                onConfigOption = { key, value ->
                    picked += key to value
                    runtimeFlow.value = runtimeFlow.value.copy(
                        configOptions = runtimeFlow.value.configOptions.map { opt ->
                            if (opt.id == key) opt.copy(currentValue = value) else opt
                        },
                    )
                },
                onModel = {},
                onMode = {},
                onRestart = {},
                onAssistantDefault = {},
                onOpenTerminal = {},
                onUpdateSettings = { transform -> settingsState = transform(settingsState) },
                stderrTail = { null },
                usesSharedWorkspace = true,
                initialMode = CliSheetMode.QUICK,
            )
        }

        waitForTag("cli_sheet_quick")
        clickText("Claude Opus 5.5")
        waitFor("model option callback") { ("model" to "claude-opus-5.5") in picked }
        assertFalse("QUICK sheet must remain open after picking model", dismissed)
        assertNotNull(findByTag("cli_sheet_quick"))

        clickText("High")
        waitFor("effort option callback") { ("thought_level" to "high") in picked }

        clickTag("cli_save_as_default")
        waitFor("default config saved") {
            settingsState.cliAgentDefaults.any {
                it.id == CliAgent.AGY && it.configValues["model"] == "claude-opus-5.5" && it.configValues["thought_level"] == "high"
            }
        }

        clickTag("cli_open_full_cockpit")
        waitForTag("cli_sheet_full")
        assertFalse("in-place switch must not dismiss sheet", dismissed)
    }

    @Test
    fun fullSheetPureChatSwitchesNativeAndRawPreventsReclickAndExpandsControls() {
        var conv by mutableStateOf(sampleConversation(withHistory = true))
        val runtimeFlow = MutableStateFlow(sampleRuntime)
        val selectedAgents = mutableListOf<String?>()
        val permissions = mutableListOf<CliPermissionMode>()
        var restarted = false

        mount {
            CliSessionSheet(
                conversation = conv,
                assistant = Assistant(),
                settings = Settings(),
                workspaceId = "ws-test",
                processState = liveProcess(conv.id, runtimeFlow),
                onDismiss = {},
                onSelectAgent = { selectedAgents += it },
                onProfileMode = { mode ->
                    conv = conv.copy(cliSession = conv.cliSession?.copy(profileMode = mode))
                },
                onPermissionMode = {
                    permissions += it
                    conv = conv.copy(cliSession = conv.cliSession?.copy(permissionMode = it))
                },
                onConfigOption = { _, _ -> },
                onModel = {},
                onMode = {},
                onRestart = { restarted = true },
                onAssistantDefault = {},
                onOpenTerminal = {},
                onUpdateSettings = {},
                stderrTail = { "[agy] ready\n[guard] 0 denied" },
                usesSharedWorkspace = true,
                initialMode = CliSheetMode.FULL,
            )
        }

        waitForTag("cli_sheet_full")
        waitForTag("cli_agy_open_guard")
        assertTrue("Pure chat defaults to native", waitForTag("cli_agy_mode_native").isChecked)
        assertFalse("Pure chat has no workspace agents", waitForTag("cli_agy_mode_workspace").isEnabled)
        fun selectProfile(tag: String, expected: AgyProfileMode, label: Int) {
            val option = waitForTag(tag)
            assertTrue("$tag must be selectable", option.isEnabled)
            assertTrue("Click $tag", option.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            waitFor("$expected profile callback") { conv.cliSession?.profileMode == expected }
            // Android may cache isChecked after a Compose selection. The sheet title reflects the active mode.
            val subtitle = context.getString(R.string.cli_pure_chat_short) + " · " + context.getString(label)
            waitFor("$expected profile in the sheet title") { findTextContaining(subtitle) != null }
        }
        selectProfile("cli_agy_mode_raw", AgyProfileMode.RAW_AGY, R.string.cli_agy_mode_raw)
        selectProfile("cli_agy_mode_native", AgyProfileMode.NATIVE_ALIGNED, R.string.cli_agy_mode_native_short)

        // Compose can omit ACTION_CLICK on the selected radio button. Tap its visible bounds instead.
        if (findByTag("cli_engine_dropdown") != null) clickTag("cli_engine_dropdown")
        val agent = waitForTag("cli_agent_agy")
        assertTrue(agent.isVisibleToUser && agent.isChecked)
        val bounds = Rect().also(agent::getBoundsInScreen)
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, bounds.exactCenterX(), bounds.exactCenterY(), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true))
            event.recycle()
        }
        SystemClock.sleep(200)
        assertTrue("Re-clicking active engine must not call onSelectAgent", selectedAgents.isEmpty())

        // Collapsed summary row expands inline model grid on click
        assertNull(findByText("Claude Opus 5.5"))
        clickTag("cli_session_summary_row")
        waitFor("expanded model grid") { findByText("Claude Opus 5.5") != null }

        // Collapse again to keep controls in view, then test permission, restart, and stderr log
        clickTag("cli_session_summary_row")
        waitFor("collapsed model grid") { findByText("Claude Opus 5.5") == null }

        clickTag("cli_permission_ask")
        waitFor("permission switched to ASK") { CliPermissionMode.ASK in permissions }

        clickTag("cli_restart")
        waitFor("restart invoked") { restarted }

        clickTag("cli_stderr_toggle")
        waitForTag("cli_stderr_copy")
        waitFor("stderr content rendered") { findTextContaining("[agy] ready") != null }
    }

    @Test
    fun fullSheetCollapsesEnginesIntoDropdownWhenMoreThanThreeAgents() {
        val conv = sampleConversation()
        val settingsWithCustom = Settings(
            customCliAgents = listOf(
                CustomCliAgentConfig(id = "custom:mycli", name = "MyCLI", executable = "mycli"),
            ),
        )
        val runtimeFlow = MutableStateFlow(sampleRuntime)

        mount(settings = settingsWithCustom) {
            CliSessionSheet(
                conversation = conv,
                assistant = Assistant(),
                settings = settingsWithCustom,
                workspaceId = "ws-test",
                processState = liveProcess(conv.id, runtimeFlow),
                onDismiss = {},
                onSelectAgent = {},
                onPermissionMode = {},
                onConfigOption = { _, _ -> },
                onModel = {},
                onMode = {},
                onRestart = {},
                onAssistantDefault = {},
                onOpenTerminal = {},
                onUpdateSettings = {},
                stderrTail = { null },
                usesSharedWorkspace = true,
                initialMode = CliSheetMode.FULL,
            )
        }

        waitForTag("cli_engine_dropdown")
        assertNull("Engine list starts collapsed when >3 engines", findByTag("cli_agent_mycli"))

        clickTag("cli_engine_dropdown")
        waitForTag("cli_agent_mycli")
        assertNotNull(findByTag("cli_agent_off"))
    }

    @Test
    fun fullSheetLocalWorkspaceShowsThreeAgyModesAndRemoteFallsBackFromQuick() {
        val conv = sampleConversation()
        val runtimeFlow = MutableStateFlow(sampleRuntime)
        var exited = false
        var remote by mutableStateOf(false)

        mount {
            CliSessionSheet(
                conversation = conv,
                assistant = Assistant(),
                settings = Settings(),
                workspaceId = "ws-local",
                processState = liveProcess(conv.id, runtimeFlow),
                onDismiss = {},
                onSelectAgent = {},
                onExitCliToOrdinaryChat = { exited = true },
                onPermissionMode = {},
                onConfigOption = { _, _ -> },
                onModel = {},
                onMode = {},
                onRestart = {},
                onAssistantDefault = {},
                onOpenTerminal = {},
                onUpdateSettings = {},
                stderrTail = { null },
                remoteWorkspace = remote,
                usesSharedWorkspace = false,
                initialMode = if (remote) CliSheetMode.QUICK else CliSheetMode.FULL,
            )
        }

        waitForTag("cli_agy_mode_native")
        assertNotNull(findByTag("cli_agy_mode_workspace"))
        assertNotNull(findByTag("cli_agy_mode_raw"))

        remote = true
        waitForTag("cli_exit_ordinary_chat")
        assertNotNull("QUICK must fall back to FULL on remoteWorkspace", findByTag("cli_sheet_full"))
        clickTag("cli_exit_ordinary_chat")
        waitFor("exit ordinary chat callback") { exited }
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
            if (node == null || !node.refresh()) return null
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

    private fun findByTag(tag: String): AccessibilityNodeInfo? =
        findNode { it.viewIdResourceName == tag }

    private fun findByText(text: String): AccessibilityNodeInfo? =
        findNode { it.text?.toString() == text }

    private fun findTextContaining(sub: String): AccessibilityNodeInfo? =
        findNode { it.text?.toString()?.contains(sub) == true }

    private fun waitForTag(tag: String): AccessibilityNodeInfo {
        var found: AccessibilityNodeInfo? = null
        waitFor("tag=$tag") {
            found = findByTag(tag)
            found != null
        }
        return checkNotNull(found)
    }

    private fun clickTag(tag: String) {
        val node = waitForTag(tag)
        performClickUpTree(node, "tag=$tag")
    }

    private fun clickText(text: String) {
        var node: AccessibilityNodeInfo? = null
        waitFor("text=$text") {
            node = findByText(text)
            node != null
        }
        performClickUpTree(checkNotNull(node), "text=$text")
    }

    private fun performClickUpTree(start: AccessibilityNodeInfo, label: String) {
        var cur: AccessibilityNodeInfo? = start
        while (cur != null) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
            cur = cur.parent
        }
        assertTrue("Could not click $label", start.performAction(AccessibilityNodeInfo.ACTION_CLICK))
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

package me.rerere.rikkihub.data.ai.tavern

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.FakeContext
import me.rerere.rikkihub.data.ai.transformers.TransformerContext
import me.rerere.rikkihub.data.ai.transformers.VisualPass
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.AssistantPresets
import me.rerere.rikkihub.data.model.TavernSettings
import me.rerere.rikkihub.data.model.withRegexScripts
import me.rerere.tavern.core.JsMatch
import me.rerere.tavern.core.JsRegex
import me.rerere.tavern.core.JsRegexFactory
import me.rerere.tavern.regex.QuickJsRegexRuntime
import me.rerere.tavern.regex.RegexPlacement
import me.rerere.tavern.regex.RegexScript
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.ExperimentalTime
import kotlin.time.TestTimeSource

@OptIn(ExperimentalTime::class)
class TavernRegexOutputTransformerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val matchCalls = AtomicInteger(0)
    private val underlyingRegex = QuickJsRegexRuntime()
    private val countingFactory = object : JsRegexFactory, AutoCloseable {
        override suspend fun compile(source: String, flags: String): JsRegex =
            wrap(underlyingRegex.compile(source, flags))

        override suspend fun compileFromString(input: String): JsRegex? =
            underlyingRegex.compileFromString(input)?.let(::wrap)

        private fun wrap(delegate: JsRegex): JsRegex = object : JsRegex by delegate {
            override suspend fun matchAll(text: String): List<JsMatch> {
                matchCalls.incrementAndGet()
                return delegate.matchAll(text)
            }
        }

        override fun close() = underlyingRegex.close()
    }

    private val runtime = TavernRuntime(regexFactory = countingFactory)
    private val clock = TestTimeSource()
    private val transformer = TavernRegexOutputTransformer(runtime).apply {
        timeSource = clock
    }
    private val preparation = TurnPreparation(runtime)
    private val model = Model(modelId = "test-model")

    @After
    fun tearDown() {
        runtime.close()
    }

    private fun script(
        id: String,
        find: String,
        replace: String,
        vararg placement: Int,
        markdownOnly: Boolean = false,
        promptOnly: Boolean = false,
        disabled: Boolean = false,
    ) = RegexScript(
        id = id,
        scriptName = id,
        findRegex = find,
        replaceString = replace,
        placement = placement.toList(),
        markdownOnly = markdownOnly,
        promptOnly = promptOnly,
        disabled = disabled,
    )

    private fun context(
        assistant: Assistant,
        settings: Settings = Settings(),
        turn: PreparedTurn? = null,
        visualPass: VisualPass = VisualPass.FINAL,
    ) = TransformerContext(
        context = FakeContext(tempFolder.newFolder()),
        model = model,
        assistant = assistant,
        settings = settings,
        turn = turn,
        visualPass = visualPass,
    )

    @Test
    fun `non output scripts short circuit and return identical messages reference without running regex`() = runBlocking {
        val assistant = Assistant(
            name = "Bot",
            promptPreset = AssistantPresets.withSystemPrompt("P").withRegexScripts(
                listOf(
                    script("user", "/cat/g", "dog", RegexPlacement.USER_INPUT),
                    script("display", "/cat/g", "dog", RegexPlacement.AI_OUTPUT, markdownOnly = true),
                    script("prompt", "/cat/g", "dog", RegexPlacement.AI_OUTPUT, promptOnly = true),
                    script("disabled", "/cat/g", "dog", RegexPlacement.AI_OUTPUT, disabled = true),
                )
            ),
        )
        val messages = listOf(UIMessage.user("cat"), UIMessage.assistant("cat reply"))
        matchCalls.set(0)

        val previewOut = transformer.visualTransform(context(assistant, visualPass = VisualPass.PREVIEW), messages)
        val finalOut = transformer.visualTransform(context(assistant, visualPass = VisualPass.FINAL), messages)

        assertSame(messages, previewOut)
        assertSame(messages, finalOut)
        assertEquals(0, matchCalls.get())
    }

    @Test
    fun `streaming preview clones variable scopes so macro writes never pollute authoritative turn state`() = runBlocking {
        val mutatingScript = script(
            id = "mut",
            find = "/\\[stat]/g",
            replace = "count={{incvar::hits}}{{setglobalvar::gflag::touched}}",
            RegexPlacement.AI_OUTPUT,
        )
        val assistant = Assistant(
            name = "Bot",
            tavernMode = true,
            promptPreset = AssistantPresets.withSystemPrompt("P").withRegexScripts(listOf(mutatingScript)),
        )
        val initialMetadata = TavernConversationState(
            variables = buildJsonObject { put("hits", JsonPrimitive("1")) }
        ).toMetadata()
        val settings = Settings(
            tavern = TavernSettings(globalVariables = buildJsonObject { put("gflag", JsonPrimitive("clean")) })
        )
        val turn = preparation.prepare(
            TurnRequest(
                assistant = assistant,
                settings = settings,
                model = model,
                conversationId = null,
                metadata = initialMetadata,
                conversationLibraryEntryIds = emptySet(),
                conversationLorebookIds = emptySet(),
                customSystemPrompt = null,
                messages = listOf(UIMessage.user("hello")),
                userName = "Alice",
                charName = "Bot",
            )
        )

        val baseReply = UIMessage.assistant("[stat] frame 0")
        repeat(6) { idx ->
            clock += 60.milliseconds
            val preview = transformer.visualTransform(
                context(assistant, settings, turn = turn, visualPass = VisualPass.PREVIEW),
                listOf(baseReply.copy(parts = listOf(UIMessagePart.Text("[stat] frame $idx")))),
            ).single()
            assertEquals("count=2 frame $idx", preview.toText())
        }

        // Streaming previews must NEVER mutate turn local/global variable scopes!
        assertEquals("1", (turn.newConversationState().variables["hits"] as? JsonPrimitive)?.content)
        assertFalse(turn.globalVariablesChanged)

        // Finalization (visualPass = VisualPass.FINAL) evaluates against authoritative turn variables exactly once.
        val settled = transformer.visualTransform(
            context(assistant, settings, turn = turn, visualPass = VisualPass.FINAL),
            listOf(baseReply.copy(parts = listOf(UIMessagePart.Text("[stat] final")))),
        ).single()
        assertEquals("count=2 final", settled.toText())
        assertEquals("2", (turn.newConversationState().variables["hits"] as? JsonPrimitive)?.content)
        assertTrue(turn.globalVariablesChanged)
        assertEquals("touched", (turn.newGlobalVariables()["gflag"] as? JsonPrimitive)?.content)
    }

    @Test
    fun `streaming throttle preserves rendered panel inside window caches completed reasoning and isolates host signatures`() = runBlocking {
        val panelScript = script(
            id = "panel",
            find = "/<panel>([\\s\\S]*?)</panel>/g",
            replace = "[{{user}}:$1]",
            RegexPlacement.AI_OUTPUT,
        )
        val thinkScript = script(
            id = "think",
            find = "/secret/g",
            replace = "redacted",
            RegexPlacement.REASONING,
        )
        val assistant = Assistant(
            name = "Bot",
            promptPreset = AssistantPresets.withSystemPrompt("P").withRegexScripts(listOf(panelScript, thinkScript)),
        )
        val aliceSettings = Settings(displaySetting = Settings().displaySetting.copy(userNickname = "Alice"))
        val bobSettings = Settings(displaySetting = Settings().displaySetting.copy(userNickname = "Bob"))

        val replyBase = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning("secret plan"),
                UIMessagePart.Text("<panel>v1</panel> tail"),
            ),
        )

        // Frame 1 at t=0 evaluates both Reasoning and Text.
        matchCalls.set(0)
        val f1 = transformer.visualTransform(
            context(assistant, aliceSettings, visualPass = VisualPass.PREVIEW),
            listOf(replyBase),
        ).single()
        assertEquals("redacted plan", (f1.parts[0] as UIMessagePart.Reasoning).reasoning)
        assertEquals("[Alice:v1] tail", (f1.parts[1] as UIMessagePart.Text).text)
        assertEquals(2, matchCalls.get())

        // Frame 2 at t=10ms (< 48ms throttle window): Reasoning hits PreviewPartCache, Text reuses rendered f1 output (no raw <panel> flash!).
        clock += 10.milliseconds
        val f2Input = replyBase.copy(
            parts = listOf(
                replyBase.parts[0],
                UIMessagePart.Text("<panel>v2</panel> tail more"),
            )
        )
        val f2 = transformer.visualTransform(
            context(assistant, aliceSettings, visualPass = VisualPass.PREVIEW),
            listOf(f2Input),
        ).single()
        assertEquals(2, matchCalls.get())
        assertEquals("redacted plan", (f2.parts[0] as UIMessagePart.Reasoning).reasoning)
        assertEquals("[Alice:v1] tail", (f2.parts[1] as UIMessagePart.Text).text)

        // Frame 3 at t=60ms (>= 48ms window): Reasoning STILL hits PreviewPartCache (0 calls), Text re-evaluates (1 call).
        clock += 50.milliseconds
        val f3 = transformer.visualTransform(
            context(assistant, aliceSettings, visualPass = VisualPass.PREVIEW),
            listOf(f2Input),
        ).single()
        assertEquals(3, matchCalls.get())
        assertEquals("[Alice:v2] tail more", (f3.parts[1] as UIMessagePart.Text).text)

        // Different hostSignature (Bob vs Alice) never hits Alice's PreviewPartCache or throttle entry.
        val bobFrame = transformer.visualTransform(
            context(assistant, bobSettings, visualPass = VisualPass.PREVIEW),
            listOf(f2Input),
        ).single()
        assertEquals("[Bob:v2] tail more", (bobFrame.parts[1] as UIMessagePart.Text).text)

        // Finalization (visualPass = VisualPass.FINAL) immediately bypasses throttle even 1ms later.
        clock += 1.milliseconds
        val finalInput = replyBase.copy(
            parts = listOf(
                replyBase.parts[0],
                UIMessagePart.Text("<panel>final</panel> done"),
            )
        )
        val settled = transformer.visualTransform(
            context(assistant, aliceSettings, visualPass = VisualPass.FINAL),
            listOf(finalInput),
        ).single()
        assertEquals("[Alice:final] done", (settled.parts[1] as UIMessagePart.Text).text)
    }
}

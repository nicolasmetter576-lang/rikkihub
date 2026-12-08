package me.rerere.rikkihub.data.ai.dice

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.FakeContext
import me.rerere.rikkihub.data.ai.tavern.TavernInputProcessor
import me.rerere.rikkihub.data.ai.tavern.TavernRuntime
import me.rerere.rikkihub.data.ai.transformers.TransformerContext
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.export.DiceSerializer
import me.rerere.rikkihub.data.export.ExportData
import me.rerere.rikkihub.data.export.ExportSerializer
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Dice
import me.rerere.rikkihub.data.model.DiceOutcome
import me.rerere.rikkihub.data.model.DicePosition
import me.rerere.rikkihub.data.model.DiceProblem
import me.rerere.rikkihub.data.model.DiceRoll
import me.rerere.rikkihub.data.model.DiceRules
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import kotlin.random.Random
import kotlin.uuid.Uuid

class DiceTest {
    private val runtime = TavernRuntime()
    private val input = TavernInputProcessor(runtime)

    @After fun close() = runtime.close()

    /** Always rolls [value] on a range dice (and the lowest face on an expression). */
    private fun fixed(value: Int, min: Int = 1) = object : Random() {
        override fun nextBits(bitCount: Int): Int = 0
        override fun nextInt(from: Int, until: Int): Int = (value - min + from).coerceIn(from, until - 1)
    }

    private fun die(
        tag: String = "dice",
        position: DicePosition = DicePosition.USER_BOTTOM,
        prompt: String = "P",
        name: String = "d",
    ) = Dice(
        name = name, tag = tag, position = position, roll = DiceRoll.Range(1, 20),
        outcomes = listOf(DiceOutcome(1, 10, "low", prompt), DiceOutcome(11, 20, "high", "")),
    )

    private fun exportText(dice: List<Dice>) =
        ExportSerializer.DefaultJson.encodeToString(ExportData.serializer(), DiceSerializer.export(dice))

    private fun ctx() = TransformerContext(
        context = FakeContext(Files.createTempDirectory("dice").toFile()),
        model = Model(modelId = "m1"), assistant = Assistant(), settings = Settings(),
    )

    private fun userWith(results: List<DiceResult>, vararg parts: UIMessagePart) =
        UIMessage(role = MessageRole.USER, parts = DiceRecord.attach(parts.toList(), results))

    private fun result(tag: String, position: DicePosition, text: String) =
        DiceResult(id = "x", name = "n", tag = tag, position = position, roll = "1–20", value = 3, text = text)

    // ------------------------------------------------------------ rules

    @Test fun expressionsParseAndFormatBack() {
        assertEquals(DiceRoll.Expression(2, 6, 3), DiceRules.parseExpression("2d6+3"))
        assertEquals(DiceRoll.Expression(1, 20, 0), DiceRules.parseExpression(" d20 "))
        assertEquals(DiceRoll.Expression(3, 6, -1), DiceRules.parseExpression("3D6 - 1"))
        listOf("", "2d", "2x6", "2d6+", "99999999999d6").forEach { assertNull(it, DiceRules.parseExpression(it)) }
        assertEquals("3d6-1", DiceRules.format(DiceRoll.Expression(3, 6, -1)))
        assertEquals("1–20", DiceRules.format(DiceRoll.Range(1, 20)))
    }

    @Test fun validationFindsBrokenAndOverlappingOutcomes() {
        val dice = Dice(
            roll = DiceRoll.Range(1, 20),
            outcomes = listOf(DiceOutcome(1, 10), DiceOutcome(10, 12), DiceOutcome(15, 25), DiceOutcome(9, 3)),
        )
        assertEquals(
            listOf(DiceProblem.OutcomeOutOfRange(2), DiceProblem.OutcomeOutOfRange(3), DiceProblem.OutcomeOverlap(1, 0)),
            DiceRules.validate(dice),
        )
        assertEquals(
            listOf(DiceProblem.InvalidTag, DiceProblem.InvalidRoll),
            DiceRules.validate(Dice(tag = "1x", roll = DiceRoll.Expression(101, 6))),
        )
        listOf("dice", "_x", "骰子", "a.b-c_1").forEach { assertTrue(it, DiceRules.isValidTag(it)) }
        listOf("", "1a", "-a", ".a", "a b", "a<b").forEach { assertTrue(it, !DiceRules.isValidTag(it)) }
    }

    @Test fun probabilitiesAreExactAndTheLargestExpressionStaysNormalized() {
        val twoD6 = Dice(roll = DiceRoll.Expression(2, 6), outcomes = listOf(DiceOutcome(7, 7), DiceOutcome(2, 3), DiceOutcome(0, 99)))
        val (seven, low, all) = DiceRules.outcomeProbabilities(twoD6)
        assertEquals(6.0 / 36, seven, 1e-12)
        assertEquals(3.0 / 36, low, 1e-12)
        assertEquals(1.0, all, 1e-9)
        val big = Dice(roll = DiceRoll.Expression(100, 1000), outcomes = listOf(DiceOutcome(100, 100_000)))
        assertEquals(1.0, DiceRules.outcomeProbabilities(big).single(), 1e-6)
    }

    @Test fun importedDiceAreAppendedWithNumberedDuplicateNames() {
        val existing = listOf(Dice(name = "Fate"), Dice(name = "Fate (2)"))
        val names = DiceRules.appendImported(existing, listOf(Dice(name = "Fate"), Dice(name = "Fate"), Dice(name = "New"))).map { it.name }
        assertEquals(listOf("Fate", "Fate (2)", "Fate (3)", "Fate (4)", "New"), names)
    }

    @Test fun exportFilesRoundTripWithNewIdsAndInvalidDiceAreRefused() {
        val dice = die()
        val one = DiceSerializer.decode(exportText(listOf(dice)))
        assertEquals(dice.copy(id = one.single().id), one.single())
        assertNotEquals(dice.id, one.single().id)
        assertEquals(2, DiceSerializer.decode(exportText(listOf(dice, die(tag = "b")))).size)
        val broken = runCatching { DiceSerializer.decode(exportText(listOf(dice.copy(tag = "1x")))) }
        assertTrue(broken.isFailure)
    }

    // ------------------------------------------------------------ rolling

    @Test fun sharedTagsAreNumberedByPriorityAndEmptyResultsTakeANumber() {
        val dice = listOf(die(), die(tag = "mood"), die(prompt = ""), die())
        val evaluated = mutableListOf<String>()
        val results = DiceRecord.roll(dice, fixed(3)) { evaluated += it; "  $it!  " }
        assertEquals(listOf("dice_1", "mood", "dice_2", "dice_3"), results.map { it.tag })
        assertEquals(listOf("P!", "P!", "", "P!"), results.map { it.text })
        assertEquals(listOf("P", "P", "P"), evaluated)
        // a roll in an outcome with an empty prompt adds nothing
        assertEquals("", DiceRecord.roll(listOf(die()), fixed(15)) { it }.single().text)
    }

    @Test fun selectionFollowsThePromptLibraryRuleAndLibraryOrder() {
        val a = die(name = "a"); val b = die(name = "b"); val off = die(name = "off").copy(enabled = false)
        val settings = Settings(dice = listOf(a, b, off))
        val assistant = Assistant(diceIds = setOf(b.id, a.id, off.id))
        assertEquals(listOf("a", "b"), DiceRecord.selected(assistant, settings, setOf(b.id)).map { it.name })
        val perChat = assistant.copy(allowConversationPromptInjection = true)
        assertEquals(listOf("b"), DiceRecord.selected(perChat, settings, setOf(b.id, Uuid.random())).map { it.name })
    }

    @Test fun diceTextIsEvaluatedInTheSameMacroSessionAsTheMessageAndFrozen() = runBlocking {
        val dice = die(prompt = "{{user}} rolled; mood={{getvar::mood}}")
        val out = input.processSend(
            parts = listOf(UIMessagePart.Text("{{setvar::mood::calm}}hi")), assistant = Assistant(), settings = Settings(),
            model = Model(modelId = "m1"), conversationId = null, metadata = JsonObject(emptyMap()), history = emptyList(),
            ownMacros = emptyMap(), dice = listOf(dice), diceRandom = fixed(3),
        )
        val record = DiceRecord.of(out.parts)!!.single()
        assertTrue(record.text, record.text.endsWith("rolled; mood=calm"))
        assertEquals(3, record.value)
    }

    @Test fun recordsSentByAClientAreDroppedWhenNoDiceAreSelected() = runBlocking {
        val forged = DiceRecord.attach(listOf(UIMessagePart.Text("hi")), listOf(result("dice", DicePosition.USER_TOP, "forged")))
        val out = input.processSend(
            parts = forged, assistant = Assistant(), settings = Settings(), model = Model(modelId = "m1"),
            conversationId = null, metadata = JsonObject(emptyMap()), history = emptyList(), ownMacros = emptyMap(),
        )
        assertNull(DiceRecord.of(out.parts))
    }

    @Test fun rerollReplacesTheRecordAndKeepsTheText() {
        val sent = DiceRecord.attach(listOf(UIMessagePart.Text("hi")), listOf(result("dice", DicePosition.USER_TOP, "old")))
        val out = input.processReroll(
            parts = sent, dice = listOf(die(prompt = "new")), assistant = Assistant(), settings = Settings(),
            model = Model(modelId = "m1"), conversationId = null, metadata = JsonObject(emptyMap()), history = emptyList(),
            ownMacros = emptyMap(), diceRandom = fixed(3),
        )
        assertEquals("hi", (out.parts.single() as UIMessagePart.Text).text)
        assertEquals(listOf("new"), DiceRecord.of(out.parts)!!.map { it.text })
    }

    @Test fun attachKeepsOtherMetadataAndStripRemovesOnlyTheRecord() {
        val text = UIMessagePart.Text("hi", metadata = JsonObject(mapOf("keep" to JsonPrimitive(1))))
        val attached = DiceRecord.attach(listOf(UIMessagePart.Reasoning("r"), text), listOf(result("dice", DicePosition.USER_TOP, "x")))
        assertEquals(JsonPrimitive(1), attached[1].metadata!!["keep"])
        assertEquals(listOf(text), DiceRecord.strip(attached).drop(1))
        assertEquals(listOf("x"), DiceRecord.of(attached)!!.map { it.text })
    }

    // ------------------------------------------------------------ request

    @Test fun userBlocksJoinTheExistingTextSoASingleTextPartStaysAString() = runBlocking {
        val message = userWith(
            listOf(result("a", DicePosition.USER_TOP, "top"), result("b", DicePosition.USER_BOTTOM, "bottom"), result("c", DicePosition.USER_BOTTOM, "")),
            UIMessagePart.Text("hello"),
        )
        val out = DiceTransformer.transform(ctx(), listOf(message)).single()
        assertEquals(1, out.parts.size)
        assertEquals("<a>\ntop\n</a>\n\nhello\n\n<b>\nbottom\n</b>", (out.parts.single() as UIMessagePart.Text).text)
    }

    @Test fun topGoesIntoTheFirstTextAndBottomIntoTheLastAndImageOnlyMessagesGetTheirOwnParts() = runBlocking {
        val results = listOf(result("a", DicePosition.USER_TOP, "top"), result("b", DicePosition.USER_BOTTOM, "bottom"))
        val image = UIMessagePart.Image("https://example.com/a.png")
        val split = DiceTransformer.transform(ctx(), listOf(userWith(results, UIMessagePart.Text("one"), image, UIMessagePart.Text("two")))).single()
        assertEquals(listOf("<a>\ntop\n</a>\n\none", "two\n\n<b>\nbottom\n</b>"), split.parts.filterIsInstance<UIMessagePart.Text>().map { it.text })
        val imageOnly = DiceTransformer.transform(ctx(), listOf(userWith(results, image))).single()
        assertEquals(3, imageOnly.parts.size)
        assertTrue(imageOnly.parts[1] is UIMessagePart.Image)
    }

    @Test fun systemBlockUsesOnlyTheLatestRealUserMessageAndGoesToTheEndOfTheFirstSystemMessage() = runBlocking {
        val old = userWith(listOf(result("s", DicePosition.SYSTEM_END, "old")), UIMessagePart.Text("1"))
        val latest = userWith(listOf(result("s", DicePosition.SYSTEM_END, "new")), UIMessagePart.Text("2"))
        val synthetic = UIMessage.user("note").copy(isSynthetic = true)
        val out = DiceTransformer.transform(ctx(), listOf(UIMessage.system("main"), old, UIMessage.assistant("ok"), latest, synthetic))
        assertEquals("main\n\n<s>\nnew\n</s>", out[0].toText())
        assertEquals("1", out[1].toText())
        val noSystem = DiceTransformer.transform(ctx(), listOf(latest))
        assertEquals(MessageRole.SYSTEM, noSystem[0].role)
        assertEquals("<s>\nnew\n</s>", noSystem[0].toText())
    }

    @Test fun systemTopGoesBeforeTheFirstSystemMessageAndEndAfterIt() = runBlocking {
        val latest = userWith(
            listOf(
                result("e", DicePosition.SYSTEM_END, "end"),
                result("t", DicePosition.SYSTEM_TOP, "top"),
                result("t2", DicePosition.SYSTEM_TOP, "top2"),
            ),
            UIMessagePart.Text("hi"),
        )
        val out = DiceTransformer.transform(ctx(), listOf(UIMessage.system("main"), latest))
        assertEquals("<t>\ntop\n</t>\n\n<t2>\ntop2\n</t2>\n\nmain\n\n<e>\nend\n</e>", out[0].toText())
        assertTrue(out[0].isSynthetic)
        assertEquals("hi", out[1].toText())

        val topOnly = userWith(listOf(result("t", DicePosition.SYSTEM_TOP, "top")), UIMessagePart.Text("hi"))
        assertEquals("<t>\ntop\n</t>\n\nmain", DiceTransformer.transform(ctx(), listOf(UIMessage.system("main"), topOnly))[0].toText())
        val noSystem = DiceTransformer.transform(ctx(), listOf(latest))
        assertEquals(MessageRole.SYSTEM, noSystem[0].role)
        assertEquals("<t>\ntop\n</t>\n\n<t2>\ntop2\n</t2>\n\n<e>\nend\n</e>", noSystem[0].toText())
        // CLI sends both as turn context blocks, top first
        assertEquals(listOf("<t>\ntop\n</t>\n\n<t2>\ntop2\n</t2>", "<e>\nend\n</e>"), DiceRecord.systemBlocks(listOf(latest)))
    }

    @Test fun systemTopSurvivesExportAndImport() {
        val text = exportText(listOf(die(position = DicePosition.SYSTEM_TOP)))
        assertTrue(text, text.contains("\"SYSTEM_TOP\""))
        assertEquals(DicePosition.SYSTEM_TOP, DiceSerializer.decode(text).single().position)
    }

    @Test fun messagesWithoutRecordsAreLeftAlone() = runBlocking {
        val messages = listOf(UIMessage.system("main"), UIMessage.user("hi"))
        assertEquals(messages, DiceTransformer.transform(ctx(), messages))
    }
}

package me.rerere.rikkihub.web

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.tavern.TavernRuntime
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.freehand.ContextDisplay
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.AssistantPresets
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.model.TavernSettings
import me.rerere.rikkihub.data.model.withRegexScripts
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.web.dto.WebDisplayProjector
import me.rerere.rikkihub.web.dto.toDto
import me.rerere.rikkihub.web.dto.toListDto
import me.rerere.rikkihub.data.repository.CharacterRepository
import me.rerere.rikkihub.data.repository.FakeCharacterDAO
import me.rerere.tavern.card.CharacterCard
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonArray
import me.rerere.tavern.core.JsMatch
import me.rerere.tavern.core.JsRegex
import me.rerere.tavern.core.JsRegexFactory
import me.rerere.tavern.regex.QuickJsRegexRuntime
import me.rerere.tavern.regex.RegexPlacement
import me.rerere.tavern.regex.RegexScript
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** 网页端「仅显示」正则：服务端用 App 同一个引擎算好随消息下发，存储里的文字不动。 */
class WebDisplayProjectionTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runtime = TavernRuntime()

    @After
    fun tearDown() {
        runtime.close()
    }

    private fun store(): SettingsStore {
        val root = tmp.newFolder()
        val dataStore = PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(root, "settings.preferences_pb") })
        return SettingsStore.forTesting(dataStore, MutationRuntime(File(root, "runtime"), File(root, "restore.marker")), scope)
    }

    private fun displayScript(find: String, replace: String, minDepth: Int? = null, maxDepth: Int? = null) = RegexScript(
        id = "s-$find", scriptName = "s", findRegex = "/$find/g", replaceString = replace,
        placement = listOf(RegexPlacement.USER_INPUT, RegexPlacement.AI_OUTPUT, RegexPlacement.REASONING),
        markdownOnly = true, minDepth = minDepth, maxDepth = maxDepth,
    )

    private fun message(role: MessageRole, vararg parts: UIMessagePart) = UIMessage(role = role, parts = parts.toList())

    private fun conversation(assistant: Assistant, vararg messages: UIMessage) =
        Conversation(assistantId = assistant.id, messageNodes = messages.map { MessageNode.of(it) })

    private suspend fun SettingsStore.projector(assistant: Assistant, tavern: TavernSettings): WebDisplayProjector {
        update { it.copy(assistants = listOf(assistant), tavern = tavern) }
        withTimeout(10_000) { settingsFlow.first { s -> s.assistants.any { it.id == assistant.id } && s.tavern == tavern } }
        return WebDisplayProjector(this, runtime)
    }

    @Test
    fun `display only scripts change the shown text and leave the stored text alone`() = runBlocking {
        val assistant = Assistant(name = "a")
        val conversation = conversation(
            assistant,
            message(MessageRole.USER, UIMessagePart.Text("cat for me")),
            message(MessageRole.ASSISTANT, UIMessagePart.Reasoning("thinking about a cat"), UIMessagePart.Text("a cat sat"), UIMessagePart.Text("nothing here")),
        )
        val projector = store().projector(assistant, TavernSettings(regexScripts = listOf(displayScript("cat", "dog"))))

        val projected = projector.project(conversation.toDto(), conversation)

        val user = projected.messages[0].messages.single()
        assertEquals(mapOf(0 to "dog for me"), user.display)
        val reply = projected.messages[1].messages.single()
        assertEquals(mapOf(0 to "thinking about a dog", 1 to "a dog sat"), reply.display)
        // 下发的 parts 还是存储里的原文
        assertEquals("a cat sat", (reply.parts[1] as UIMessagePart.Text).text)
    }

    @Test
    fun `display only scripts put shortened TEXT display in contextPartDisplay and leave contextDisplay text intact`() = runBlocking {
        val assistant = Assistant(name = "a")
        val u1 = message(MessageRole.USER, UIMessagePart.Text("cat user"))
        val a1 = message(MessageRole.ASSISTANT, UIMessagePart.Text("cat reply"), UIMessagePart.Text("keep"))
        val conversation = conversation(assistant, u1, a1)
        val projector = store().projector(
            assistant,
            TavernSettings(regexScripts = listOf(displayScript("cat", "dog", minDepth = 0, maxDepth = 0))),
        )
        val rawDisplay = ContextDisplay(
            parts = mapOf(
                u1.id.toString() to listOf(ContextDisplay.Part(ContextDisplay.Kind.TEXT, "short cat user")),
                a1.id.toString() to listOf(
                    ContextDisplay.Part(ContextDisplay.Kind.TEXT, "short cat reply"),
                    ContextDisplay.Part(ContextDisplay.Kind.TOOL_OUTPUT, "cat tool"),
                ),
            ),
        )
        val projected = projector.project(conversation.toDto().copy(contextDisplay = rawDisplay), conversation)
        // contextDisplay.parts 保持未经「仅显示」正则处理的原精简文字，供网页复制使用
        val outParts = projected.contextDisplay!!.parts
        assertEquals("short cat user", outParts[u1.id.toString()]!![0].text)
        assertEquals("short cat reply", outParts[a1.id.toString()]!![0].text)
        assertEquals("cat tool", outParts[a1.id.toString()]!![1].text)
        // 仅显示正则结果放在独立的 contextPartDisplay：u1 depth=1 超出 maxDepth=0，a1 TOOL_OUTPUT 不受影响
        assertEquals(mapOf(a1.id.toString() to mapOf(0 to "short dog reply")), projected.contextPartDisplay)
    }

    @Test
    fun `a characters own display scripts count only after the user allowed them`() = runBlocking {
        val assistant = Assistant(name = "a")
        val characters = CharacterRepository(FakeCharacterDAO(), tmp.newFolder())
        val card = CharacterCard.blank("Ines").withExtension("regex_scripts", JsonArray(listOf(displayScript("cat", "dog").toJson())))
        val record = characters.create(card)
        val settings = store()
        settings.projector(assistant, TavernSettings()) // puts the assistant into the store
        val projector = WebDisplayProjector(settings, runtime, characters)
        val withCharacter = conversation(assistant, message(MessageRole.ASSISTANT, UIMessagePart.Text("a cat sat"))).copy(characterId = record.id)
        val without = conversation(assistant, message(MessageRole.ASSISTANT, UIMessagePart.Text("a cat sat")))

        // somebody else's script: nothing runs until the user says so
        assertNull(projector.project(withCharacter.toDto(), withCharacter).messages.single().messages.single().display)
        assertFalse(projector.dependsOnDepth(assistant.id, record.id))

        val key = "character:${record.id}"
        settings.update { it.copy(tavern = it.tavern.copy(regexAllowed = it.tavern.regexAllowed + key)) }
        withTimeout(10_000) { settings.settingsFlow.first { s -> key in s.tavern.regexAllowed } }
        assertEquals(mapOf(0 to "a dog sat"), projector.project(withCharacter.toDto(), withCharacter).messages.single().messages.single().display)
        // a conversation with another character, or none, is not affected
        assertNull(projector.project(without.toDto(), without).messages.single().messages.single().display)
        val node = withCharacter.messageNodes.single().toDto()
        assertEquals(
            mapOf(0 to "a dog sat"),
            projector.projectNode(node, 0, 1, assistant.id, record.id).messages.single().display,
        )
        assertNull(projector.projectNode(node, 0, 1, assistant.id, null).messages.single().display)
    }

    @Test
    fun `the conversation dto carries the character id`() {
        val characterId = kotlin.uuid.Uuid.random()
        val assistant = Assistant(name = "a")
        val c = conversation(assistant, message(MessageRole.USER, UIMessagePart.Text("hi"))).copy(characterId = characterId)
        assertEquals(characterId.toString(), c.toDto().characterId)
        assertEquals(characterId.toString(), c.toListDto().characterId)
        assertNull(conversation(assistant).toDto().characterId)
    }

    @Test
    fun `without display scripts nothing is added and nothing runs`() = runBlocking {
        val assistant = Assistant(name = "a")
        val conversation = conversation(assistant, message(MessageRole.ASSISTANT, UIMessagePart.Text("a cat sat")))
        // 普通脚本（会改存储）不是显示脚本
        val plain = displayScript("cat", "dog").copy(markdownOnly = false)
        val projector = store().projector(assistant, TavernSettings(regexScripts = listOf(plain)))
        val dto = conversation.toDto()
        assertTrue(projector.project(dto, conversation) === dto)
        assertNull(dto.messages.single().messages.single().display)
    }

    @Test
    fun `a disabled script and a script of another placement do nothing`() = runBlocking {
        val assistant = Assistant(name = "a")
        val conversation = conversation(assistant, message(MessageRole.ASSISTANT, UIMessagePart.Text("a cat sat")))
        val off = displayScript("cat", "dog").copy(disabled = true)
        val userOnly = displayScript("cat", "dog").copy(placement = listOf(RegexPlacement.USER_INPUT))
        val projector = store().projector(assistant, TavernSettings(regexScripts = listOf(off, userOnly)))
        val projected = projector.project(conversation.toDto(), conversation)
        assertNull(projected.messages.single().messages.single().display)
    }

    @Test
    fun `the assistant's own scripts count for that assistant`() = runBlocking {
        val script = displayScript("cat", "dog")
        val assistant = Assistant(name = "a", promptPreset = AssistantPresets.withSystemPrompt("x").withRegexScripts(listOf(script)))
        val other = Assistant(name = "b")
        val settings = store()
        val projector = settings.projector(assistant, TavernSettings())
        val own = conversation(assistant, message(MessageRole.ASSISTANT, UIMessagePart.Text("cat")))
        assertEquals(mapOf(0 to "dog"), projector.project(own.toDto(), own).messages.single().messages.single().display)
        val foreign = conversation(other, message(MessageRole.ASSISTANT, UIMessagePart.Text("cat")))
        assertNull(projector.project(foreign.toDto(), foreign).messages.single().messages.single().display)
    }

    @Test
    fun `depth ranges follow the distance from the end of the conversation`() = runBlocking {
        val assistant = Assistant(name = "a")
        val conversation = conversation(
            assistant,
            message(MessageRole.ASSISTANT, UIMessagePart.Text("cat 0")),
            message(MessageRole.USER, UIMessagePart.Text("cat 1")),
            message(MessageRole.ASSISTANT, UIMessagePart.Text("cat 2")),
        )
        // 只处理离末尾 0..1 条的消息
        val projector = store().projector(assistant, TavernSettings(regexScripts = listOf(displayScript("cat", "dog", minDepth = 0, maxDepth = 1))))
        assertTrue(projector.dependsOnDepth(assistant.id))
        val projected = projector.project(conversation.toDto(), conversation)
        assertEquals(listOf(null, mapOf(0 to "dog 1"), mapOf(0 to "dog 2")), projected.messages.map { it.messages.single().display })

        // 流式更新单个节点时按它在会话里的下标算同一个深度
        val node = conversation.toDto().messages[1]
        assertEquals(mapOf(0 to "dog 1"), projector.projectNode(node, nodeIndex = 1, nodeCount = 3, assistantId = assistant.id).messages.single().display)
        assertNull(projector.projectNode(conversation.toDto().messages[0], 0, 3, assistant.id).messages.single().display)
    }

    @Test
    fun `a script that depends on nothing deep does not ask for snapshots`() = runBlocking {
        val assistant = Assistant(name = "a")
        val projector = store().projector(assistant, TavernSettings(regexScripts = listOf(displayScript("cat", "dog"))))
        assertFalse(projector.dependsOnDepth(assistant.id))
    }

    @Test
    fun `cli conversations apply markdownOnly display scripts for full projection, single nodes and depth checks`() = runBlocking {
        val assistant = Assistant(name = "a")
        val cli = ConversationCliSession(agentId = "builtin:agy")
        val cliChat = conversation(
            assistant,
            message(MessageRole.USER, UIMessagePart.Text("cat in user prompt")),
            message(MessageRole.ASSISTANT, UIMessagePart.Reasoning("cat thought"), UIMessagePart.Text("cat in reply")),
        ).copy(cliSession = cli)
        val normalChat = conversation(
            assistant,
            message(MessageRole.ASSISTANT, UIMessagePart.Text("cat in reply")),
        )
        val projector = store().projector(
            assistant,
            TavernSettings(regexScripts = listOf(displayScript("cat", "dog", minDepth = 0, maxDepth = 2))),
        )

        val cliDto = cliChat.toDto()
        val projectedCli = projector.project(cliDto, cliChat)
        assertTrue(projector.dependsOnDepth(cliChat))
        assertEquals(mapOf(0 to "dog thought", 1 to "dog in reply"), projectedCli.messages[1].messages.single().display)

        val cliNode = cliDto.messages[1]
        val projectedNode = projector.projectNode(cliNode, cliChat, nodeIndex = 1)
        assertEquals(mapOf(0 to "dog thought", 1 to "dog in reply"), projectedNode.messages.single().display)

        // Same assistant & script still applies to non-CLI conversations.
        assertTrue(projector.dependsOnDepth(normalChat))
        assertEquals(mapOf(0 to "dog in reply"), projector.project(normalChat.toDto(), normalChat).messages.single().messages.single().display)
        assertEquals(mapOf(0 to "dog in reply"), projector.projectNode(normalChat.toDto().messages[0], normalChat, nodeIndex = 0).messages.single().display)
    }

    @Test
    fun `streaming frames use isolated ring cache without evicting settled historical messages`() = runBlocking {
        val matchCounter = AtomicInteger(0)
        val baseRegex = QuickJsRegexRuntime()
        val countingFactory = object : JsRegexFactory, AutoCloseable {
            override suspend fun compile(source: String, flags: String): JsRegex =
                wrap(baseRegex.compile(source, flags))

            override suspend fun compileFromString(input: String): JsRegex? =
                baseRegex.compileFromString(input)?.let(::wrap)

            private fun wrap(delegate: JsRegex): JsRegex = object : JsRegex by delegate {
                override suspend fun matchAll(text: String): List<JsMatch> {
                    matchCounter.incrementAndGet()
                    return delegate.matchAll(text)
                }
            }

            override fun close() = baseRegex.close()
        }

        TavernRuntime(regexFactory = countingFactory).use { instrumentedRuntime ->
            val assistant = Assistant(name = "a")
            val settingsStore = store()
            val tavern = TavernSettings(regexScripts = listOf(displayScript("cat", "dog")))
            settingsStore.update { it.copy(assistants = listOf(assistant), tavern = tavern) }
            withTimeout(10_000) {
                settingsStore.settingsFlow.first { s -> s.assistants.any { it.id == assistant.id } && s.tavern == tavern }
            }
            val projector = WebDisplayProjector(settingsStore, instrumentedRuntime)

            val finishedAt = LocalDateTime(2026, 12, 1, 12, 0, 0)
            val historyMessages = (1..200).map { idx ->
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Text("historical cat #$idx")),
                    finishedAt = finishedAt,
                )
            }
            val settledConv = Conversation(
                assistantId = assistant.id,
                messageNodes = historyMessages.map { MessageNode.of(it) },
            )

            matchCounter.set(0)
            projector.project(settledConv.toDto(isGenerating = false), settledConv, isGenerating = false)
            assertEquals(200, matchCounter.get())

            // Simulate 300 streaming frames with finishedAt == null (exceeding old 256-slot cache).
            repeat(300) { frame ->
                val streamingMsg = UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Reasoning("closed cat thought"),
                        UIMessagePart.Text("streaming cat token $frame"),
                    ),
                    finishedAt = null,
                )
                val streamingNode = MessageNode.of(streamingMsg)
                val streamingConv = settledConv.copy(messageNodes = settledConv.messageNodes + streamingNode)
                val projectedNode = projector.projectNode(
                    node = streamingNode.toDto(),
                    conversation = streamingConv,
                    nodeIndex = streamingConv.messageNodes.lastIndex,
                    isGenerating = true,
                )
                assertEquals("closed dog thought", projectedNode.messages.single().display?.get(0))
                assertEquals("streaming dog token $frame", projectedNode.messages.single().display?.get(1))
            }

            // All 200 settled historical messages must STILL hit the settled cache (0 regex matches!).
            val beforeHistoryReproject = matchCounter.get()
            val reprojected = projector.project(settledConv.toDto(isGenerating = false), settledConv, isGenerating = false)
            assertEquals(beforeHistoryReproject, matchCounter.get())
            assertEquals("historical dog #1", reprojected.messages.first().messages.single().display?.get(0))
            assertEquals("historical dog #200", reprojected.messages.last().messages.single().display?.get(0))
        }
    }

    @Test
    fun `display macro local variables do not leak across messages in a single projection`() = runBlocking {
        val assistant = Assistant(name = "a")
        val setScript = RegexScript(
            id = "leak-set",
            scriptName = "leak-set",
            findRegex = "/\\[set]/g",
            replaceString = "{{setvar::leaked::dirty}}SET",
            placement = listOf(RegexPlacement.USER_INPUT),
            markdownOnly = true,
        )
        val readScript = RegexScript(
            id = "leak-read",
            scriptName = "leak-read",
            findRegex = "/\\[read]/g",
            replaceString = "READ:{{getvar::leaked}}",
            placement = listOf(RegexPlacement.AI_OUTPUT),
            markdownOnly = true,
        )
        val projector = store().projector(assistant, TavernSettings(regexScripts = listOf(setScript, readScript)))
        val conv = conversation(
            assistant,
            message(MessageRole.USER, UIMessagePart.Text("[set]")),
            message(MessageRole.ASSISTANT, UIMessagePart.Text("[read]")),
        )

        val projected = projector.project(conv.toDto(), conv)
        assertEquals("SET", projected.messages[0].messages.single().display?.get(0))
        assertEquals("READ:", projected.messages[1].messages.single().display?.get(0))
    }

    @Test
    fun `character cache is bounded to 32 entries including misses and invalidated synchronously by clearCache and invalidateCharacter`() =
        runBlocking {
            val assistant = Assistant(name = "a")
            val characters = CharacterRepository(FakeCharacterDAO(), tmp.newFolder())
            val initialCard = CharacterCard.blank("Bound").withExtension(
                "regex_scripts",
                JsonArray(listOf(displayScript("cat", "dog-v1").toJson())),
            )
            val tracked = characters.create(initialCard)
            val settings = store()
            val allowedKey = "character:${tracked.id}"
            settings.projector(assistant, TavernSettings(regexAllowed = setOf(allowedKey)))
            val projector = WebDisplayProjector(settings, runtime, characters)

            val convTracked = conversation(
                assistant,
                message(MessageRole.ASSISTANT, UIMessagePart.Text("a cat sat")),
            ).copy(characterId = tracked.id)
            assertEquals(
                mapOf(0 to "a dog-v1 sat"),
                projector.project(convTracked.toDto(), convTracked).messages.single().messages.single().display,
            )

            // Populate > 32 distinct character IDs (mix of created records and missing/null lookups)
            repeat(20) { i ->
                val rec = characters.create(CharacterCard.blank("C-$i"))
                projector.dependsOnDepth(assistant.id, rec.id)
            }
            repeat(25) {
                projector.dependsOnDepth(assistant.id, kotlin.uuid.Uuid.random())
            }
            assertEquals(
                "Character cache must be strictly bounded to 32 LRU entries (including null misses)",
                32,
                projector.characterCacheSizeForTest(),
            )

            // clearCache() synchronously clears character cache too
            projector.clearCache()
            assertEquals(0, projector.characterCacheSizeForTest())

            // Re-prime tracked character, update card in repository, then invalidateCharacter() picks up v2 immediately
            assertEquals(
                mapOf(0 to "a dog-v1 sat"),
                projector.project(convTracked.toDto(), convTracked).messages.single().messages.single().display,
            )
            val updatedCard = CharacterCard.blank("Bound").withExtension(
                "regex_scripts",
                JsonArray(listOf(displayScript("cat", "dog-v2").toJson())),
            )
            characters.update(tracked.id) { rec -> rec.copy(card = updatedCard) }
            projector.invalidateCharacter(tracked.id)

            assertEquals(
                mapOf(0 to "a dog-v2 sat"),
                projector.project(convTracked.toDto(), convTracked).messages.single().messages.single().display,
            )
        }
}

package me.rerere.rikkihub.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.ModelSnapshot
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.GenerationChunk
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.ai.UsageTestDAO
import me.rerere.rikkihub.data.ai.tools.shouldUseExternalWebSearch
import me.rerere.rikkihub.data.ai.transformers.OcrFailureException
import me.rerere.rikkihub.data.board.BoardSettings
import me.rerere.rikkihub.data.cli.AGY_CONTENT_SAFETY_ERROR
import me.rerere.rikkihub.data.cli.AGY_EXECUTOR_ERROR
import me.rerere.rikkihub.data.cli.AcpPromptResult
import me.rerere.rikkihub.data.cli.AgyPendingTurn
import me.rerere.rikkihub.data.cli.AgyProfileStore
import me.rerere.rikkihub.data.cli.AgyTail
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliContentSafetyException
import me.rerere.rikkihub.data.cli.CliContextBudgetException
import me.rerere.rikkihub.data.cli.CliHandoffException
import me.rerere.rikkihub.data.cli.CliInputTooLargeException
import me.rerere.rikkihub.data.cli.CliOutputTruncatedException
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.cli.CliSourceException
import me.rerere.rikkihub.data.cli.CliStepLimitException
import me.rerere.rikkihub.data.cli.CliToolsUnavailableException
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.files.SkillManager
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.model.automaticCollaboration
import me.rerere.rikkihub.data.model.mergeCollaborationEdit
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.model.resolveCollaboration
import me.rerere.rikkihub.data.model.toMessageNode
import me.rerere.rikkihub.ui.pages.chat.recoverableCause
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.uuid.Uuid

class ChatServiceTest {
    @get:Rule
    val tempFolder = TemporaryFolder()
    @Test
    fun `legacy Trine snapshots keep the expert selection but discard the old parallel limit`() {
        val json = Json { encodeDefaults = true }
        val restored = json.decodeFromString(
            CollaborationConfig.serializer(),
            """{"mode":"TRINE","parallelSpecialists":1,"enabledSpecialistIds":["editor"]}""",
        )
        assertEquals(CollaborationConfig(mode = CollaborationMode.TRINE, enabledSpecialistIds = setOf("editor")), restored)
        assertFalse(json.encodeToString(CollaborationConfig.serializer(), restored).contains("parallelSpecialists"))
    }

    @Test
    fun `legacy board settings apply only while both collaboration choices are absent`() {
        val assistant = Assistant()
        val chat = Conversation(assistantId = assistant.id, messageNodes = emptyList())
        val board = BoardSettings(mainAware = false, stewardModelId = "s", instructions = "check facts")
        assertEquals(CollaborationConfig(), chat.resolveCollaboration(assistant, null))
        assertEquals(
            CollaborationConfig(mode = CollaborationMode.TRINE, mainAware = false, stewardModelId = "s", instructions = "check facts", allowRedispatch = false, companionSubagents = false),
            chat.resolveCollaboration(assistant, board),
        )
        val fusion = CollaborationConfig(mode = CollaborationMode.FUSION, fusionSpecialistId = "specialist")
        val configured = assistant.copy(collaboration = fusion)
        assertEquals(fusion, chat.resolveCollaboration(configured, board))
        val solo = CollaborationConfig(enabledSpecialistIds = emptySet())
        val explicit = chat.copy(collaborationOverride = solo)
        assertEquals(solo, explicit.resolveCollaboration(configured, board))
        assertEquals(solo, explicit.resolveCollaboration(assistant, null))
        assertEquals(fusion, explicit.copy(collaborationOverride = null).resolveCollaboration(configured, board))
    }

    @Test
    fun `changing follow time keeps board-only routing and inherits subsequent assistant choices`() {
        val owner = Assistant()
        val chat = Conversation(assistantId = owner.id, messageNodes = emptyList())
        val board = BoardSettings(mainAware = false)
        val original = chat.resolveCollaboration(owner, board)
        val local = chat.copy(collaborationOverride = original.copy(autoFollow = false).edited(original, null))
        val automatic = local.resolveCollaboration(owner, board)
        assertFalse(automatic.autoFollow)
        assertFalse(automatic.companionSubagents)
        assertFalse(automatic.mainAware)
        val assigned = owner.copy(collaboration = CollaborationConfig(mode = CollaborationMode.FUSION, mainAware = false, activeWake = false))
        val changed = local.resolveCollaboration(assigned, board)
        assertEquals(CollaborationMode.FUSION, changed.mode)
        assertTrue(changed.mainAware && changed.activeWake)
        assertFalse(changed.autoFollow)
    }

    @Test fun `board preferences merge into the latest chat and only explicit activation enables dispatch`() {
        val owner = Assistant()
        val board = BoardSettings(mainAware = false, instructions = "board")
        val original = Conversation(assistantId = owner.id, messageNodes = emptyList())
        val seen = original.resolveCollaboration(owner, board)
        fun save(chat: Conversation, target: CollaborationConfig, choose: Boolean = false): Conversation {
            val effective = chat.resolveCollaboration(owner, board)
            return chat.copy(collaborationOverride = chat.collaborationOverride.mergeCollaborationEdit(
                original.collaborationOverride, seen, target, effective, choose,
            ))
        }
        val follow = save(original, seen.copy(autoFollow = false))
        val text = save(follow, seen.copy(instructions = "check chapter 3"))
        val generation = save(text, seen.copy(autoContinue = true))
        val merged = generation.resolveCollaboration(owner, board)
        assertTrue(generation.automaticCollaboration(owner))
        assertEquals(CollaborationMode.TRINE, merged.mode)
        assertFalse(merged.autoFollow || merged.allowRedispatch || merged.companionSubagents || merged.mainAware)
        assertTrue(merged.autoContinue)
        assertEquals("check chapter 3", merged.instructions)
        assertTrue(runCatching { save(generation, seen.copy(instructions = "older draft")) }
            .exceptionOrNull() is MutationConflictException)
        val active = save(generation, seen, choose = true)
        assertFalse(active.automaticCollaboration(owner))
        assertEquals(CollaborationMode.TRINE, active.resolveCollaboration(owner, board).mode)
        assertTrue(active.resolveCollaboration(owner, board).allowRedispatch)
    }

    @Test
    fun `configuration skill preserves collaboration after moving a configured conversation`() {
        val config = CollaborationConfig(mode = CollaborationMode.TRINE, enabledSpecialistIds = setOf("writer"))
        val assistant = Assistant(enabledSkills = setOf(SkillManager.CONFIGURATION))
        val chat = Conversation(assistantId = assistant.id, messageNodes = emptyList(), collaborationOverride = config)
        assertEquals(config, chat.resolveCollaboration(assistant, BoardSettings()))
    }

    @Test
    fun `fork conversation inherits folder and workspace context`() {
        val source = Conversation(
            assistantId = Uuid.random(),
            title = "Source conversation",
            messageNodes = emptyList(),
            workspaceCwd = "/workspace/project",
            folderId = Uuid.random(),
            collaborationOverride = CollaborationConfig(mode = CollaborationMode.FUSION, autoFollow = false),
            revision = 9,
            generation = 3,
        )

        val fork = createForkConversation(source, emptyList())

        assertNotEquals(source.id, fork.id)
        assertEquals(source.assistantId, fork.assistantId)
        assertEquals(source.workspaceCwd, fork.workspaceCwd)
        assertEquals(source.folderId, fork.folderId)
        assertEquals(source.collaborationOverride, fork.collaborationOverride)
        assertEquals(0L, fork.revision)
        assertEquals(0L, fork.generation)
        val compressed = createCompressedConversation(source, emptyList())
        assertEquals(source.collaborationOverride, compressed.collaborationOverride)
        assertNotEquals(source.id, compressed.id)
        assertEquals(0L, compressed.revision)
        assertEquals(0L, compressed.generation)
        assertEquals("Source conversation(1)", fork.title)
        assertFalse(fork.isPinned)
    }

    @Test
    fun `fork title increments existing numeric suffix instead of stacking`() {
        assertEquals("Chat(2)", forkConversationTitle("Chat(1)", emptySet()))
        assertEquals("Chat(4)", forkConversationTitle("Chat(1)", setOf("Chat(2)", "Chat(3)")))
        assertEquals("Chat(1)", forkConversationTitle("Chat", emptySet()))
        assertEquals("Chat(2)", forkConversationTitle("Chat", setOf("Chat(1)")))
        assertEquals("Chat(abc)(1)", forkConversationTitle("Chat(abc)", emptySet()))
    }

    @Test
    fun `fork title keeps blank titles blank and ignores spaced numbers`() {
        assertEquals("", forkConversationTitle("", setOf("(1)")))
        assertEquals("", forkConversationTitle("   ", emptySet()))
        assertEquals("Notes (2024)(1)", forkConversationTitle("Notes (2024)", emptySet()))
        assertEquals("(1)(1)", forkConversationTitle("(1)", emptySet()))
        assertEquals("会议纪要(3)", forkConversationTitle("会议纪要(2)", emptySet()))
    }

    @Test
    fun `background generation params include model custom request configuration`() {
        val headers = listOf(CustomHeader(name = "X-Gateway-Token", value = "test-token"))
        val bodies = listOf(CustomBody(key = "gateway_mode", value = JsonPrimitive("strict")))
        val model = Model(
            modelId = "custom-chat-model",
            customHeaders = headers,
            customBodies = bodies,
        )

        val params = backgroundTextGenerationParams(model)

        assertEquals(model, params.model)
        assertEquals(ReasoningLevel.AUTO, params.reasoningLevel)
        assertEquals(headers, params.customHeaders)
        assertEquals(bodies, params.customBody)
    }

    @Test
    fun `external web search is disabled when assistant preference is disabled`() {
        val assistant = Assistant(enableWebSearch = false)
        val model = Model()

        assertFalse(shouldUseExternalWebSearch(assistant, model))
    }

    @Test
    fun `external web search is enabled when assistant preference is enabled`() {
        val assistant = Assistant(enableWebSearch = true)
        val model = Model()

        assertTrue(shouldUseExternalWebSearch(assistant, model))
    }

    @Test
    fun `built-in search suppresses enabled external web search`() {
        val assistant = Assistant(enableWebSearch = true)
        val model = Model(tools = setOf(BuiltInTools.Search))

        assertFalse(shouldUseExternalWebSearch(assistant, model))
    }

    @Test
    fun `built-in search remains exclusive when external web search is disabled`() {
        val assistant = Assistant(enableWebSearch = false)
        val model = Model(tools = setOf(BuiltInTools.Search))

        assertFalse(shouldUseExternalWebSearch(assistant, model))
    }

    @Test
    fun `unrelated built-in tools do not suppress external web search`() {
        val assistant = Assistant(enableWebSearch = true)
        val model = Model(tools = setOf(BuiltInTools.UrlContext))

        assertTrue(shouldUseExternalWebSearch(assistant, model))
    }

    @Test
    fun `classifyGenerationStopReason maps step limit and provider finish reasons while suppressing approval pause`() {
        assertEquals(
            MessageStopReason.STEP_LIMIT,
            classifyGenerationStopReason(GenerationChunk.GenerationEnd.Reason.STEP_LIMIT, "tool_calls"),
        )
        assertEquals(
            MessageStopReason.MAX_TOKENS,
            classifyGenerationStopReason(GenerationChunk.GenerationEnd.Reason.COMPLETED, "length"),
        )
        assertEquals(
            MessageStopReason.CONTENT_FILTER,
            classifyGenerationStopReason(GenerationChunk.GenerationEnd.Reason.COMPLETED, "SAFETY"),
        )
        assertNull(
            classifyGenerationStopReason(GenerationChunk.GenerationEnd.Reason.COMPLETED, "stop"),
        )
        assertNull(
            classifyGenerationStopReason(GenerationChunk.GenerationEnd.Reason.AWAITING_APPROVAL, "length"),
        )
    }

    @Test
    fun `classifyCliStopReason maps abnormal ACP stop reasons and ignores normal completion`() {
        assertEquals(MessageStopReason.MAX_TOKENS, classifyCliStopReason("max_tokens"))
        assertEquals(MessageStopReason.STEP_LIMIT, classifyCliStopReason("max_turn_requests"))
        assertEquals(MessageStopReason.CONTENT_FILTER, classifyCliStopReason("refusal"))
        assertNull(classifyCliStopReason("end_turn"))
        assertNull(classifyCliStopReason("cancelled"))
        assertNull(classifyCliStopReason(null))
        assertNull(classifyCliStopReason("custom_gateway_done"))
    }

    @Test
    fun `resolveNativeCliStopReason maps AGY AgyEnd precisely while keeping third-party whitelist intact`() {
        // Third-party ACP (agy = false) strictly preserves classifyCliStopReason whitelist.
        assertEquals(MessageStopReason.CONTENT_FILTER, resolveNativeCliStopReason(false, AcpPromptResult("refusal", null)))
        assertEquals(MessageStopReason.MAX_TOKENS, resolveNativeCliStopReason(false, AcpPromptResult("max_tokens", null)))
        assertEquals(MessageStopReason.STEP_LIMIT, resolveNativeCliStopReason(false, AcpPromptResult("max_turn_requests", null)))
        assertNull(resolveNativeCliStopReason(false, AcpPromptResult("safety", null)))
        assertNull(resolveNativeCliStopReason(false, AcpPromptResult("unknown_third_party", null)))

        // Built-in AGY (agy = true) consumes AgyEnd.kind directly.
        fun agyResult(kind: AcpPromptResult.AgyEnd.Kind) =
            AcpPromptResult("end_turn", null, agyEnd = AcpPromptResult.AgyEnd(kind))
        assertNull(resolveNativeCliStopReason(true, agyResult(AcpPromptResult.AgyEnd.Kind.COMPLETE)))
        assertNull(resolveNativeCliStopReason(true, agyResult(AcpPromptResult.AgyEnd.Kind.CANCELLED)))
        assertEquals(MessageStopReason.CONTENT_FILTER, resolveNativeCliStopReason(true, agyResult(AcpPromptResult.AgyEnd.Kind.CONTENT_FILTER)))
        assertEquals(MessageStopReason.MAX_TOKENS, resolveNativeCliStopReason(true, agyResult(AcpPromptResult.AgyEnd.Kind.MAX_TOKENS)))
        assertEquals(MessageStopReason.MAX_TOKENS, resolveNativeCliStopReason(true, agyResult(AcpPromptResult.AgyEnd.Kind.OUTPUT_LIMIT)))
        assertEquals(MessageStopReason.STEP_LIMIT, resolveNativeCliStopReason(true, agyResult(AcpPromptResult.AgyEnd.Kind.STEP_LIMIT)))
        assertEquals(MessageStopReason.INCOMPLETE, resolveNativeCliStopReason(true, agyResult(AcpPromptResult.AgyEnd.Kind.INTERNAL_ERROR)))
        assertEquals(MessageStopReason.INCOMPLETE, resolveNativeCliStopReason(true, agyResult(AcpPromptResult.AgyEnd.Kind.INPUT_BUDGET)))
        assertEquals(MessageStopReason.INCOMPLETE, resolveNativeCliStopReason(true, agyResult(AcpPromptResult.AgyEnd.Kind.INCOMPLETE)))
    }

    @Test
    fun `CliChatStatus recoverableCause preserves priority and unwraps inner specific CliSourceException subclasses`() {
        val convId = Uuid.random()
        fun err(t: Throwable, affectsReply: Boolean = true) = ChatError(error = t, conversationId = convId, affectsReply = affectsReply)

        // affectsReply = false always yields null.
        assertNull(err(CliContentSafetyException(), affectsReply = false).recoverableCause())

        // High-priority dedicated exceptions win even if wrapping another cause.
        val toolsErr = CliToolsUnavailableException(2, true).apply { initCause(CliContentSafetyException()) }
        assertSame(toolsErr, err(toolsErr).recoverableCause())
        val largeErr = CliInputTooLargeException(90_000, 40_000).apply { initCause(CliOutputTruncatedException()) }
        assertSame(largeErr, err(largeErr).recoverableCause())
        val handoffErr = CliHandoffException("bad").apply { initCause(CliStepLimitException()) }
        assertSame(handoffErr, err(handoffErr).recoverableCause())
        val ocrErr = OcrFailureException(emptyList(), Uuid.random(), "quota")
        assertSame(ocrErr, err(ocrErr).recoverableCause())

        // Generic CliSourceException wrapping a specific subclass unwraps to the inner specific subclass (<= 8 layers).
        for (specific in listOf(
            CliContentSafetyException(),
            CliOutputTruncatedException(),
            CliContextBudgetException(),
            CliStepLimitException(),
        )) {
            val wrapped = CliSourceException("generic outer").apply {
                initCause(IllegalStateException("mid", specific))
            }
            assertSame(specific::class.simpleName, specific, err(wrapped).recoverableCause())
        }

        // Generic CliSourceException with no specific inner subclass falls back to itself.
        val generic = CliSourceException("plain cli error").apply { initCause(RuntimeException("io")) }
        assertSame(generic, err(generic).recoverableCause())
    }

    @Test
    fun `confirmedAgyQuote requires exact match, single occurrence, clean user binding, and no media or truncation`() = runBlocking {
        val sid = "sid-quote-test"
        val linux = tempFolder.newFolder("linux-quote")
        val dataDir = AgyProfileStore.cliDataDir(linux)
        val logsDir = File(dataDir, "brain/$sid/.system_generated/logs").apply { mkdirs() }
        val logFile = File(logsDir, "transcript_full.jsonl")
        val userPrompt = "请原样输出告警示例"
        val candidate = "$AGY_EXECUTOR_ERROR exact quote"
        val escapedCandidate = candidate.replace("\"", "\\\"")

        fun writeLines(vararg lines: String) {
            logFile.writeText(lines.joinToString("\n") + "\n")
        }

        val emptyCursor = AgyProfileStore.Companion.TranscriptCursor(sid, "", 0L, -1, 0, "")
        fun pending(
            media: List<String> = emptyList(),
            promptHash: String? = CliPrompts.hash(userPrompt),
        ) = AgyPendingTurn(
            question = Uuid.random(),
            reply = Uuid.random(),
            originalHistory = "fp",
            promptHash = promptHash,
            cursor = emptyCursor,
            candidate = ConversationCliSession(agentId = CliAgent.AGY, acpSessionId = sid),
            media = media,
        )

        // 1. Exact match with intermediate SYSTEM retry USER_INPUT and next USER_EXPLICIT truncation succeeds.
        writeLines(
            """{"step_index":0,"source":"USER_EXPLICIT","type":"USER_INPUT","status":"DONE","content":"<USER_REQUEST>\n$userPrompt\n</USER_REQUEST>\n<ADDITIONAL_METADATA>meta"}""",
            """{"step_index":1,"source":"SYSTEM","type":"USER_INPUT","status":"DONE","content":"internal retry"}""",
            """{"step_index":2,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"\n\n$escapedCandidate"}""",
            """{"step_index":3,"source":"USER_EXPLICIT","type":"USER_INPUT","status":"DONE","content":"next turn"}""",
            """{"step_index":4,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"later answer"}""",
        )
        assertEquals(
            CliPrompts.hash("\n\n$candidate"),
            confirmedAgyQuote(AgyTail(candidate, stripped = "\n\n"), pending(), linux),
        )
        // Whitespace-only trim mismatch must NOT pass (strict equality).
        assertNull(confirmedAgyQuote(AgyTail("$candidate ", stripped = "\n\n"), pending(), linux))
        // Non-empty media must skip quote confirmation.
        assertNull(confirmedAgyQuote(AgyTail(candidate, stripped = "\n\n"), pending(media = listOf("sha-img")), linux))
        // Wrong promptHash must fail.
        assertNull(confirmedAgyQuote(AgyTail(candidate, stripped = "\n\n"), pending(promptHash = CliPrompts.hash("other")), linux))

        // 2. Truncated model step or non-empty tool_calls must fail.
        writeLines(
            """{"step_index":0,"source":"USER_EXPLICIT","type":"USER_INPUT","status":"DONE","content":"$userPrompt"}""",
            """{"step_index":1,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"$escapedCandidate","truncated_fields":["content"]}""",
        )
        assertNull(confirmedAgyQuote(AgyTail(candidate), pending(), linux))

        writeLines(
            """{"step_index":0,"source":"USER_EXPLICIT","type":"USER_INPUT","status":"DONE","content":"$userPrompt"}""",
            """{"step_index":1,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"$escapedCandidate","tool_calls":[{"name":"read_file"}]}""",
        )
        assertNull(confirmedAgyQuote(AgyTail(candidate), pending(), linux))

        // 3. Duplicate candidate occurrences in the same delta are ambiguous -> must return null.
        writeLines(
            """{"step_index":0,"source":"USER_EXPLICIT","type":"USER_INPUT","status":"DONE","content":"$userPrompt"}""",
            """{"step_index":1,"source":"SYSTEM","type":"ERROR_MESSAGE","status":"DONE","content":"$escapedCandidate"}""",
            """{"step_index":2,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"$escapedCandidate"}""",
        )
        assertNull(confirmedAgyQuote(AgyTail(candidate), pending(), linux))

        // 4. Clean single exact safety quote succeeds and returns content hash.
        val safetyText = "$AGY_CONTENT_SAFETY_ERROR."
        writeLines(
            """{"step_index":0,"source":"USER_EXPLICIT","type":"USER_INPUT","status":"DONE","content":"$userPrompt"}""",
            """{"step_index":1,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"$safetyText"}""",
        )
        assertEquals(
            CliPrompts.hash(safetyText),
            confirmedAgyQuote(AgyTail(safetyText), pending(), linux),
        )

        // 5. P1-9: Quote repeated in a LATER USER_EXPLICIT turn must NOT reject turn 1's single valid occurrence.
        writeLines(
            """{"step_index":0,"source":"USER_EXPLICIT","type":"USER_INPUT","status":"DONE","content":"<USER_REQUEST>\n$userPrompt\n</USER_REQUEST>"}""",
            """{"step_index":1,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"$escapedCandidate"}""",
            """{"step_index":2,"source":"USER_EXPLICIT","type":"USER_INPUT","status":"DONE","content":"<USER_REQUEST>\nrepeat again\n</USER_REQUEST>"}""",
            """{"step_index":3,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"$escapedCandidate"}""",
        )
        assertEquals(
            CliPrompts.hash(candidate),
            confirmedAgyQuote(AgyTail(candidate), pending(), linux),
        )

        // 6. P1-9: toolCalls and plannerResponse.toolCalls / plannerResponse.tool_calls must be rejected.
        for (toolJson in listOf(
            """"toolCalls":[{"name":"read_file"}]""",
            """"plannerResponse":{"toolCalls":[{"name":"read_file"}]}""",
            """"plannerResponse":{"tool_calls":[{"name":"read_file"}]}""",
        )) {
            writeLines(
                """{"step_index":0,"source":"USER_EXPLICIT","type":"USER_INPUT","status":"DONE","content":"<USER_REQUEST>\n$userPrompt\n</USER_REQUEST>"}""",
                """{"step_index":1,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"$escapedCandidate",$toolJson}""",
            )
            assertNull("Must reject model step carrying $toolJson", confirmedAgyQuote(AgyTail(candidate), pending(), linux))
        }

        // 7. P1-9: stripAgyUserWrapper handles </USER_REQUEST> with or without <ADDITIONAL_METADATA>, preserving exact whitespace (no trim).
        assertEquals("  padded prompt  ", stripAgyUserWrapper("<USER_REQUEST>\n  padded prompt  \n</USER_REQUEST>"))
        assertEquals("  padded prompt  ", stripAgyUserWrapper("<USER_REQUEST>\n  padded prompt  \n</USER_REQUEST>\n<ADDITIONAL_METADATA>meta"))
        assertEquals("  padded prompt  ", stripAgyUserWrapper("<USER_REQUEST>  padded prompt  </USER_REQUEST>"))
        assertEquals("  padded prompt  ", stripAgyUserWrapper("<USER_REQUEST>  padded prompt  </USER_REQUEST>\n<ADDITIONAL_METADATA>meta"))
        val paddedPrompt = "  keep spaces  "
        writeLines(
            """{"step_index":0,"source":"USER_EXPLICIT","type":"USER_INPUT","status":"DONE","content":"<USER_REQUEST>\n$paddedPrompt\n</USER_REQUEST>"}""",
            """{"step_index":1,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"$safetyText"}""",
        )
        assertEquals(
            CliPrompts.hash(safetyText),
            confirmedAgyQuote(AgyTail(safetyText), pending(promptHash = CliPrompts.hash(paddedPrompt)), linux),
        )
        assertNull(
            "Trimmed prompt hash must NOT match padded logged user prompt",
            confirmedAgyQuote(AgyTail(safetyText), pending(promptHash = CliPrompts.hash(paddedPrompt.trim())), linux),
        )
    }

    @Test
    fun `P1-12 waiting native AGY CONTENT_FILTER with usage projects stopReason and records usage once before checkAgy throws`() =
        runBlocking {
            val unsafeField = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
            val unsafe = unsafeField.get(null) as sun.misc.Unsafe
            val waitingRun = (unsafe.allocateInstance(WorkRun::class.java) as WorkRun).apply {
                WorkRun::class.java.getDeclaredField("waiting").apply { isAccessible = true }.setBoolean(this, true)
                WorkRun::class.java.getDeclaredField("sent").apply { isAccessible = true }.setBoolean(this, true)
                WorkRun::class.java.getDeclaredField("received").apply { isAccessible = true }.setBoolean(this, false)
                WorkRun::class.java.getDeclaredField("uncertain").apply { isAccessible = true }.setBoolean(this, false)
            }
            val usageDao = UsageTestDAO()
            val scope = CoroutineScope(Job())
            val usageRecorder = UsageRecorder(usageDao, scope)
            val agent = CliAgent.BUILT_IN.first { it.id == CliAgent.AGY }
            var reply = UIMessage.assistant("Partial native reply")
            val result = AcpPromptResult(
                stopReason = "end_turn",
                usage = kotlinx.serialization.json.buildJsonObject {
                    put("inputTokens", JsonPrimitive(120))
                    put("outputTokens", JsonPrimitive(30))
                    put("totalTokens", JsonPrimitive(150))
                },
                parked = true,
                agyEnd = AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.CONTENT_FILTER),
            )
            val thrown = runCatching {
                projectNativeCliTurnResultAndCheckHandoff(
                    agy = true,
                    result = result,
                    agent = agent,
                    modelName = "agy-model-1",
                    conversationId = Uuid.random(),
                    modelSnapshot = ModelSnapshot(modelId = "agy-model-1", displayName = "AGY"),
                    contextLength = 128_000,
                    contextUsed = 120,
                    generationTimeMs = 500L,
                    usageRecorder = usageRecorder,
                    workRun = waitingRun,
                    publish = { transform -> reply = transform(reply) },
                )
            }.exceptionOrNull()

            assertTrue("checkAgy must still throw on waiting + CONTENT_FILTER, got $thrown", thrown is IllegalStateException)
            assertTrue("workRun.uncertain must be preserved", waitingRun.uncertain)
            assertEquals(
                "Concrete stopReason must be projected before checkAgy throws",
                MessageStopReason.CONTENT_FILTER,
                reply.stopReason,
            )
            assertEquals(TokenUsage(120, 30, 0, 150), reply.usage)
            assertEquals("CLI usage must be recorded exactly once even when checkAgy throws", 1, usageDao.records.size)
            assertEquals(120L, usageDao.records.single().promptTokens)
            assertEquals(30L, usageDao.records.single().completionTokens)
            assertEquals(150L, usageDao.records.single().totalTokens)
            scope.coroutineContext[Job]?.cancel()
            Unit
        }

    @Test
    fun `WorkRun checkAgy and acknowledgeAgy reject non-COMPLETE AgyEnd even with end_turn and parked`() = runBlocking {
        val unsafeField = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null) as sun.misc.Unsafe
        fun newRun(waiting: Boolean, sent: Boolean): WorkRun {
            val run = unsafe.allocateInstance(WorkRun::class.java) as WorkRun
            WorkRun::class.java.getDeclaredField("waiting").apply { isAccessible = true }.setBoolean(run, waiting)
            WorkRun::class.java.getDeclaredField("sent").apply { isAccessible = true }.setBoolean(run, sent)
            WorkRun::class.java.getDeclaredField("received").apply { isAccessible = true }.setBoolean(run, false)
            WorkRun::class.java.getDeclaredField("uncertain").apply { isAccessible = true }.setBoolean(run, false)
            return run
        }

        // checkAgy marks uncertain and throws when waiting + parked + non-COMPLETE AgyEnd.
        val waitingRun = newRun(waiting = true, sent = true)
        assertThrows(IllegalStateException::class.java) {
            waitingRun.checkAgy(
                AcpPromptResult(
                    stopReason = "end_turn",
                    usage = null,
                    parked = true,
                    agyEnd = AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.CONTENT_FILTER),
                ),
            )
        }
        assertTrue(waitingRun.uncertain)

        // checkAgy passes when waiting + parked + COMPLETE AgyEnd.
        val okWaiting = newRun(waiting = true, sent = true)
        okWaiting.checkAgy(
            AcpPromptResult(
                stopReason = "end_turn",
                usage = null,
                parked = true,
                agyEnd = AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.COMPLETE),
            ),
        )
        assertFalse(okWaiting.uncertain)

        // acknowledgeAgy returns early without acknowledging delivery (ledger is null -> would throw NPE if it tried).
        val ackRun = newRun(waiting = false, sent = true)
        ackRun.acknowledgeAgy(
            AcpPromptResult(
                stopReason = "end_turn",
                usage = null,
                agyEnd = AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.CONTENT_FILTER),
            ),
        )
        assertFalse(ackRun.received)
    }

    @Test
    fun `assistiveActivity tracks pending approvals across state writes branch switches and ABA session replacement`() = runBlocking {
        val scope = CoroutineScope(Job())
        val activeReplyJobs = MutableStateFlow<Map<Uuid, Uuid>>(emptyMap())
        val pendingSessions = MutableStateFlow<Set<ConversationSession>>(emptySet())
        val activityFlow = buildAssistiveActivityFlow(activeReplyJobs, pendingSessions)

        fun registerCallback(session: ConversationSession, pending: Boolean) {
            pendingSessions.update { if (pending) it + session else it - session }
        }

        val pendingTool = UIMessagePart.Tool(
            toolCallId = "call-1",
            toolName = "bash",
            input = "{}",
            approvalState = ToolApprovalState.Pending,
        )
        val approvedTool = pendingTool.copy(
            approvalState = ToolApprovalState.Approved,
            output = listOf(UIMessagePart.Text("done")),
        )
        val pendingAssistant = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(pendingTool))
        val settledAssistant = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(approvedTool))

        // 1. Initial conversation already carrying a pending approval notifies immediately.
        val conv1Id = Uuid.random()
        val initialWithPending = Conversation.ofId(
            id = conv1Id,
            messages = listOf(UIMessage.user("run").toMessageNode(), pendingAssistant.toMessageNode()),
        )
        val session1 = ConversationSession(
            id = conv1Id,
            initial = initialWithPending,
            scope = scope,
            onIdle = {},
            onPendingApprovalChanged = ::registerCallback,
        )
        assertEquals(setOf(conv1Id), activityFlow.first().awaitingApproval)

        // 2. Switching branch to a non-pending sibling clears conv1Id; switching back restores it.
        val dualBranchNode = MessageNode(
            messages = listOf(pendingAssistant, settledAssistant),
            selectIndex = 1,
        )
        session1.updateState { it.copy(messageNodes = listOf(it.messageNodes[0], dualBranchNode)) }
        assertEquals(emptySet<Uuid>(), activityFlow.first().awaitingApproval)

        session1.updateState {
            it.copy(messageNodes = listOf(it.messageNodes[0], dualBranchNode.copy(selectIndex = 0)))
        }
        assertEquals(setOf(conv1Id), activityFlow.first().awaitingApproval)

        // 3. Discarded initialize() load does not overwrite in-memory state's pending flag.
        val conv2Id = Uuid.random()
        val session2 = ConversationSession(
            id = conv2Id,
            initial = Conversation.ofId(id = conv2Id),
            scope = scope,
            onIdle = {},
            onPendingApprovalChanged = ::registerCallback,
        )
        session2.initialize {
            // Mutate in-memory state before DB load returns so `loaded` is discarded.
            session2.replaceConversation(
                Conversation.ofId(
                    id = conv2Id,
                    messages = listOf(settledAssistant.toMessageNode()),
                )
            )
            Conversation.ofId(
                id = conv2Id,
                messages = listOf(pendingAssistant.toMessageNode()),
            )
        }
        assertFalse(conv2Id in activityFlow.first().awaitingApproval)

        // 4. Same-Uuid ABA replacement: removing oldSession does not erase newSession's pending approval.
        val sharedId = Uuid.random()
        val oldSession = ConversationSession(
            id = sharedId,
            initial = Conversation.ofId(id = sharedId, messages = listOf(pendingAssistant.toMessageNode())),
            scope = scope,
            onIdle = {},
            onPendingApprovalChanged = ::registerCallback,
        )
        val newSession = ConversationSession(
            id = sharedId,
            initial = Conversation.ofId(id = sharedId, messages = listOf(pendingAssistant.toMessageNode())),
            scope = scope,
            onIdle = {},
            onPendingApprovalChanged = ::registerCallback,
        )
        assertEquals(setOf(conv1Id, sharedId), activityFlow.first().awaitingApproval)

        oldSession.cleanup()
        pendingSessions.update { it - oldSession }
        assertTrue(sharedId in activityFlow.first().awaitingApproval)

        newSession.cleanup()
        session1.cleanup()
        session2.cleanup()
        assertEquals(emptySet<Uuid>(), activityFlow.first().awaitingApproval)
    }
}

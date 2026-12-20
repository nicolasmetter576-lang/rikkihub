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
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.GenerationChunk
import me.rerere.rikkihub.data.ai.tools.shouldUseExternalWebSearch
import me.rerere.rikkihub.data.board.BoardSettings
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ChatServiceTest {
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

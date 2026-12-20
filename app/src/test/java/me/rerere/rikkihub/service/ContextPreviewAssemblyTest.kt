package me.rerere.rikkihub.service

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.WorkspaceToolWirePolicy
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.WorkspaceToolIdentity
import me.rerere.ai.ui.WorkspaceToolMode
import me.rerere.rikkihub.data.ai.FakeContext
import me.rerere.rikkihub.data.ai.dice.DiceRecord
import me.rerere.rikkihub.data.ai.dice.DiceResult
import me.rerere.rikkihub.data.ai.dice.DiceTransformer
import me.rerere.rikkihub.data.model.DicePosition
import me.rerere.rikkihub.data.ai.requestPromptSection
import me.rerere.rikkihub.data.ai.tavern.TavernRuntime
import me.rerere.rikkihub.data.ai.tavern.TurnPreparation
import me.rerere.rikkihub.data.ai.tavern.TurnRequest
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.ChatToolSnapshot
import me.rerere.rikkihub.data.ai.tools.ToolCategory
import me.rerere.rikkihub.data.ai.tools.createWorkspaceToolSnapshot
import me.rerere.rikkihub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkihub.data.ai.transformers.MessageTitleConventionTransformer
import me.rerere.rikkihub.data.ai.transformers.TimeReminderTransformer
import me.rerere.rikkihub.data.ai.transformers.TransformerContext
import me.rerere.rikkihub.data.ai.transformers.WorkspaceReminderTransformer
import me.rerere.rikkihub.data.board.BoardTransformer
import me.rerere.rikkihub.data.board.StewardLetters
import me.rerere.rikkihub.data.board.StewardRecord
import me.rerere.rikkihub.data.cli.AgyContextSection
import me.rerere.rikkihub.data.cli.AgyGuardConfig
import me.rerere.rikkihub.data.cli.AgyProfileMode
import me.rerere.rikkihub.data.cli.AgyProfileStore
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.cli.CliTavernAdapter
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.freehand.FreehandMemorySummary
import me.rerere.rikkihub.data.freehand.FreehandPrompts
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.AssistantPresets
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MemoryFile
import me.rerere.rikkihub.data.model.toMessageNode
import me.rerere.rikkihub.data.workspace.WorkspaceFileSnapshotTransformer
import me.rerere.rikkihub.data.workspace.WorkspaceRequestCapabilities
import me.rerere.rikkihub.data.workspace.withWorkspaceFileSnapshot
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.workspace.WorkspaceShellStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

class ContextPreviewAssemblyTest {
    @get:Rule val temp = TemporaryFolder()
    private val runtime = TavernRuntime()

    @After fun close() = runtime.close()

    @Test fun jsonDeserializationRemainsBackwardCompatibleWithoutNewFields() {
        val legacySectionJson = """{"kind":"prompt","title":"SYSTEM","text":"hello","source":"RikkiHub"}"""
        val section = JsonInstant.decodeFromString(ContextSection.serializer(), legacySectionJson)
        assertEquals(emptyList<ContextSegment>(), section.segments)
        assertEquals("hello", section.text)

        val legacySummaryJson = """{"active":true,"canUndo":false,"omittedTurnCount":2,"customBlockCount":1,"attachedImageCount":0,"messages":[]}"""
        val summary = JsonInstant.decodeFromString(FreehandMemorySummary.serializer(), legacySummaryJson)
        assertTrue(summary.active)
        assertFalse(summary.pending)

        val withSegments = section.copy(
            segments = listOf(
                ContextSegment("assistant_prompt", "", "sys", "main", "assistant/1"),
                ContextSegment("workspace_reminder", "WS", "<workspace>info</workspace>", "workspace", "workspace/w1"),
            ),
        )
        val roundTripped = JsonInstant.decodeFromString(
            ContextSection.serializer(),
            JsonInstant.encodeToString(ContextSection.serializer(), withSegments),
        )
        assertEquals(withSegments, roundTripped)
    }

    @Test fun policyFilterClearsFreehandCommandNameAndMatchesDevinRenames() {
        val ws = WorkspaceEntity(
            id = "w1", name = "local", root = "ws", createdAt = 1, updatedAt = 2,
            freehand = true, shellStatus = WorkspaceShellStatus.READY.name,
        )
        val slice = createWorkspaceToolSnapshot(ws, null, loadWorkspace = { ws })
        val snapshot = ChatToolSnapshot(
            tools = slice.tools,
            bindings = slice.tools.associateBy { it.name },
            wirePolicy = slice.wirePolicy.copy(freehandToolNames = setOf("bash")),
        )
        assertEquals("bash", snapshot.freehandWireName())
        assertEquals("bash", snapshot.wirePolicy?.freehandCommandName)

        val filtered = ContextPolicy(disabledTools = setOf("bash")).filter(snapshot)
        assertTrue(filtered.tools.isEmpty())
        assertNull(filtered.freehandWireName())
        assertNull(filtered.wirePolicy?.freehandCommandName)
        assertEquals(emptySet<String>(), filtered.wirePolicy?.freehandToolNames)

        val devinModel = Model(id = Uuid.random(), modelId = "devin-chat")
        val devinSettings = Settings(providers = listOf(ProviderSetting.Devin(models = listOf(devinModel))))
        val renamed = snapshot.withSafeProviderRenamesAndFilter(devinModel, devinSettings, ContextPolicy())
        assertEquals("rikki_bash", renamed.freehandWireName())
        assertEquals("rikki_bash", renamed.wirePolicy?.freehandCommandName)

        val disabledDevin = snapshot.withSafeProviderRenamesAndFilter(
            devinModel, devinSettings, ContextPolicy(disabledTools = setOf("rikki_bash")),
        )
        assertNull(disabledDevin.freehandWireName())
        assertNull(disabledDevin.wirePolicy?.freehandCommandName)
        assertTrue(disabledDevin.tools.isEmpty())
    }

    @Test fun standardApiPreviewMatchesRealOutboundByteForByteAndSplitsAllSegmentsInOrder() = runBlocking {
        val wsId = Uuid.random()
        val model = Model(modelId = "test-model")
        val assistant = Assistant(
            name = "Coder",
            workspaceId = wsId,
            enableMemory = true,
            enableMessageTitle = true,
            promptPreset = AssistantPresets.withSystemPrompt("You are a helpful coding assistant."),
        )
        val settings = Settings(
            assistants = listOf(assistant),
            messageTitlePrompt = "End with <rk-title>Title</rk-title>.",
        )
        val memoryFiles = listOf(
            MemoryFile(path = MemoryFile.PROFILE_PATH, content = "User likes concise answers.", updatedAt = 1L),
        )
        val skillTool = Tool(
            name = "use_skill",
            description = "Load a skill",
            systemPrompt = { _, _ -> "<available_skills>code-review</available_skills>" },
            execute = { emptyList() },
        )
        val customTool = Tool(
            name = "calc",
            description = "Calculate",
            systemPrompt = { _, _ -> "Always double check math." },
            execute = { emptyList() },
        )
        val caps = WorkspaceRequestCapabilities(
            workspaceId = wsId.toString(),
            workspaceName = "DemoWS",
            availableToolNames = mapOf(BuiltinToolIds.WORKSPACE_SHELL to "workspace_shell"),
            exposedTargets = setOf("/upload"),
            reminderPrompt = "<workspace>\nWorkspace DemoWS\n- Rootfs: Debian 12, shell /bin/bash\n</workspace>",
            instructionsCwd = "/workspace",
            instructionsEligible = true,
            shellReady = true,
            useSkillWireName = "use_skill",
        )
        val snapshot = ChatToolSnapshot(
            tools = listOf(skillTool, customTool),
            bindings = mapOf("use_skill" to skillTool, "calc" to customTool),
            workspaceCapabilities = caps,
            toolCategories = mapOf("use_skill" to ToolCategory.SKILLS, "calc" to ToolCategory.LOCAL),
        )

        val userDice = listOf(
            DiceResult(id = "d3", name = "UserTop", tag = "user_top", position = DicePosition.USER_TOP, roll = "1d4", value = 4, text = "User top roll"),
            DiceResult(id = "d4", name = "UserEnd", tag = "user_end", position = DicePosition.USER_BOTTOM, roll = "1d4", value = 1, text = "User end roll"),
        )
        val systemDice = listOf(
            DiceResult(id = "d1", name = "TopDie", tag = "top_die", position = DicePosition.SYSTEM_TOP, roll = "1d6", value = 5, text = "Lucky top"),
            DiceResult(id = "d2", name = "EndDie", tag = "end_die", position = DicePosition.SYSTEM_END, roll = "1d6", value = 2, text = "Steady end"),
        )
        val firstParts = StewardRecord.attach(
            DiceRecord.attach(
                listOf(UIMessagePart.Text("Check my repo")).withWorkspaceFileSnapshot("<workspace_files>\nREADME.md\n</workspace_files>"),
                userDice,
            ),
            StewardLetters(listOf(StewardLetters.Letter("l1", "Board note from steward", "TRINE"))),
        )
        val rawFirstUser = UIMessage(role = MessageRole.USER, parts = firstParts)
        val plainReply = UIMessage.assistant("Sure, looking now.")
        val plainFollowUp = UIMessage(
            role = MessageRole.USER,
            parts = DiceRecord.attach(listOf(UIMessagePart.Text("Any news?")), systemDice),
        )
        val policy = ContextPolicy(corrections = mapOf(rawFirstUser.id.toString() to "Focus on src/ only"))
        val baseConv = Conversation(
            assistantId = assistant.id,
            messageNodes = listOf(rawFirstUser.toMessageNode(), plainReply.toMessageNode(), plainFollowUp.toMessageNode()),
        )
        val projectedMessages = policy.project(baseConv).currentMessages

        val turn = TurnPreparation(runtime).prepare(
            TurnRequest(
                assistant = assistant,
                settings = settings,
                model = model,
                conversationId = baseConv.id,
                metadata = JsonObject(emptyMap()),
                conversationLibraryEntryIds = emptySet(),
                conversationLorebookIds = emptySet(),
                customSystemPrompt = null,
                messages = projectedMessages,
                userName = "User",
                charName = "Coder",
                dryRun = true,
            ),
        )
        val ctx = TransformerContext(
            context = FakeContext(temp.root),
            model = model,
            assistant = assistant,
            settings = settings,
            workspaceCwd = "/workspace",
            workspaceCapabilities = caps,
            turn = turn,
        )
        val wsReminder = WorkspaceReminderTransformer({ null }) { _, path, _ ->
            if (path == "/workspace/AGENTS.md") "Follow strict compatibility." else ""
        }
        val noOpTemplate = object : InputMessageTransformer {
            override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>) = messages
        }
        val boardDeliveryText = "<project_updates>\nTask A updated\n</project_updates>"

        val (ownRaw, ownSegments) = buildRequestPromptParts(
            assistant = assistant,
            memories = memoryFiles,
            settings = settings,
            snapshot = snapshot,
            model = model,
            messages = projectedMessages,
            boardDeliveryText = boardDeliveryText,
        )
        val realOwnRaw = requestPromptSection(assistant, memoryFiles, settings, snapshot, model, projectedMessages) +
            "\n$boardDeliveryText"
        assertEquals("buildRequestPromptParts must match requestPromptSection byte-for-byte", realOwnRaw, ownRaw)

        // Real outbound pipeline
        val realAssembled = turn.build(TimeReminderTransformer.transform(ctx, projectedMessages), realOwnRaw.removePrefix("\n"))
        var realOutbound = realAssembled
        for (transformer in listOf(
            WorkspaceFileSnapshotTransformer,
            noOpTemplate,
            wsReminder,
            MessageTitleConventionTransformer,
            DiceTransformer,
            BoardTransformer { true },
        )) {
            realOutbound = transformer.transform(ctx, realOutbound)
        }

        // Segmented preview pipeline
        val preview = assembleStandardApiPreview(
            ctx = ctx,
            turn = turn,
            allMessages = projectedMessages,
            ownText = ownRaw.removePrefix("\n"),
            ownSegments = ownSegments,
            assistant = assistant,
            customSystemPrompt = null,
            characterId = null,
            workspaceId = wsId.toString(),
            workspaceName = "DemoWS",
            policy = policy,
            uploadDir = temp.root,
            templateTransformer = noOpTemplate,
            workspaceReminderTransformer = wsReminder,
            companionVisible = true,
        )

        assertEquals(realOutbound.size, preview.size)
        for (i in realOutbound.indices) {
            assertEquals("Message #$i text must match real outbound byte-for-byte",
                realOutbound[i].inspectionText(), preview[i].message.inspectionText())
        }

        // Verify SYSTEM segment order & content
        val systemSegs = preview.first().segments
        val expectedSystemKinds = buildList {
            add("dice")
            add("assistant_prompt")
            add("memory")
            add("skills")
            add("tool_prompt")
            if (systemSegs.any { it.kind == "parallel_tools" }) add("parallel_tools")
            add("project_delivery")
            add("workspace_reminder")
            add("workspace_instructions")
            add("message_title")
            add("dice")
        }
        assertEquals(expectedSystemKinds, systemSegs.map { it.kind })
        val wsSeg = systemSegs.first { it.kind == "workspace_reminder" }
        assertTrue(wsSeg.text.contains("Debian 12"))
        assertEquals("workspace/$wsId", wsSeg.origin)
        val agentsSeg = systemSegs.first { it.kind == "workspace_instructions" }
        assertTrue(agentsSeg.text.contains("Follow strict compatibility."))
        assertEquals("workspace/$wsId", agentsSeg.origin)

        // Verify enriched USER message segments in exact order
        val firstUserPreview = preview.first { it.message.id == rawFirstUser.id }
        assertEquals(
            listOf("dice", "message", "correction", "workspace_file_snapshot", "dice", "board"),
            firstUserPreview.segments.map { it.kind },
        )
        assertEquals("workspace/$wsId", firstUserPreview.segments.first { it.kind == "workspace_file_snapshot" }.origin)

        // Plain messages keep empty segments
        assertTrue(preview.first { it.message.id == plainReply.id }.segments.isEmpty())
        assertTrue(preview.first { it.message.id == plainFollowUp.id }.segments.isEmpty())
    }

    @Test fun freehandApiPreviewNeverFabricatesWorkspaceOrAgentsAndSplitsAssistantFromFreehand() = runBlocking {
        val wsId = Uuid.random()
        val assistant = Assistant(
            name = "FreehandBot",
            workspaceId = wsId,
            promptPreset = AssistantPresets.withSystemPrompt("Be direct."),
        )
        val userMsg = UIMessage.user("Analyze logs")
        val turn = TurnPreparation(runtime).prepare(
            TurnRequest(
                assistant = assistant,
                settings = Settings(assistants = listOf(assistant)),
                model = Model(modelId = "test"),
                conversationId = null,
                metadata = JsonObject(emptyMap()),
                conversationLibraryEntryIds = emptySet(),
                conversationLorebookIds = emptySet(),
                customSystemPrompt = null,
                messages = listOf(userMsg),
                userName = "U",
                charName = "FreehandBot",
                dryRun = true,
                freehandMode = true,
            ),
        )
        val freehandPrompt = FreehandPrompts.render("/.freehand/transcript.json", "bash")
        val freehandSegs = listOf(ContextSegment("freehand_guide", "", freehandPrompt, "Freehand", "workspace/$wsId"))
        val realBuilt = turn.build(listOf(userMsg), freehandPrompt)
        val segmented = buildSegmentedTurnMessages(
            turn = turn,
            history = listOf(userMsg),
            rikkihubContext = freehandPrompt,
            rikkihubSegments = freehandSegs,
            assistant = assistant,
            customSystemPrompt = null,
            characterId = null,
            workspaceId = wsId.toString(),
        )
        assertEquals(realBuilt.size, segmented.size)
        assertEquals(realBuilt.first().inspectionText(), segmented.first().message.inspectionText())
        assertEquals(listOf("assistant_prompt", "freehand_guide"), segmented.first().segments.map { it.kind })
        assertFalse(segmented.first().message.inspectionText().contains("<workspace>"))
        assertFalse(segmented.first().message.inspectionText().contains("AGENTS.md"))
    }

    @Test fun agySameDeliveryMergingAndFreehandBridgedToolsStayByteExact() = runBlocking {
        val wsId = Uuid.random()
        val ws = WorkspaceEntity(wsId.toString(), "Local", "ws", WorkspaceShellStatus.READY.name, 1, 2, freehand = true)
        val assistant = Assistant(workspaceId = wsId, promptPreset = AssistantPresets.withSystemPrompt("Hello"))
        val cli = CliAgent.initialSession(CliAgent.AGY, freehandWorkspaceId = ws.id)
        val turn = TurnPreparation(runtime).prepare(
            TurnRequest(
                assistant = assistant,
                settings = Settings(assistants = listOf(assistant)),
                model = Model(modelId = "agy"),
                conversationId = null,
                metadata = JsonObject(emptyMap()),
                conversationLibraryEntryIds = emptySet(),
                conversationLorebookIds = emptySet(),
                customSystemPrompt = null,
                messages = emptyList(),
                userName = "U",
                charName = "A",
                dryRun = true,
                freehandMode = true,
            ),
        )
        val (prompt, stablePromptSections) = CliTavernAdapter.buildFreehandStablePromptDetailed(
            turn, CliTavernAdapter.freehandPrompt(true),
        )
        val store = AgyProfileStore(temp.root)
        val prepared = store.prepareProfile(
            conversationId = Uuid.random(),
            cliSession = cli,
            workspace = ws,
            hostFilesDir = temp.newFolder("files"),
            filesScope = null,
            assistant = assistant,
            guardConfig = AgyGuardConfig(),
            stableSystemPrompt = prompt,
            bridgedMcpTools = listOf("rk__coordinate"),
            projectedSubagents = emptyList(),
            usesSharedWorkspace = false,
            writeToDisk = false,
            stablePromptSections = stablePromptSections,
            bridgedToolGuide = "rk__coordinate [reply] Communicate with collaborator.",
            catalogueIdentity = "cat-1",
        )
        assertEquals(
            listOf("preset:main", "freehand_runtime", "bridged_tools"),
            prepared.preview.stableSections.map { it.key },
        )

        val merged = mergeAgyStableSections(
            stableSections = prepared.preview.stableSections,
            freehand = true,
            assistantId = assistant.id.toString(),
            characterId = null,
            workspaceId = ws.id,
            workspaceName = ws.name,
            libraryIdentifiers = emptySet(),
            systemPromptText = prepared.preview.systemPromptText,
        )
        assertEquals(1, merged.size)
        assertEquals(prepared.preview.systemPromptText, merged.single().text)
        assertEquals(
            listOf("assistant_prompt", "freehand_guide", "tool_prompt"),
            merged.single().segments.map { it.kind },
        )

        // Different delivery channels must NOT be merged into one card
        val mixed = listOf(
            AgyContextSection("preset:main", "Main", "STABLE_PROMPT", "AGENT_MD_BODY", 4, "Main"),
            AgyContextSection("workspace_env", "Env", "STABLE_PROMPT", "AGENT_MD_BODY", 3, "Env"),
            AgyContextSection("append", "Append", "STABLE_PROMPT", "SYSTEM_PROMPT_APPEND", 6, "Append"),
        )
        val splitByDelivery = mergeAgyStableSections(
            stableSections = mixed,
            freehand = false,
            assistantId = assistant.id.toString(),
            characterId = null,
            workspaceId = ws.id,
            workspaceName = ws.name,
            libraryIdentifiers = emptySet(),
        )
        assertEquals(2, splitByDelivery.size)
        assertEquals("AGENT_MD_BODY", splitByDelivery[0].delivery)
        assertEquals(listOf("assistant_prompt", "workspace_env"), splitByDelivery[0].segments.map { it.kind })
        assertEquals("SYSTEM_PROMPT_APPEND", splitByDelivery[1].delivery)
        assertEquals(1, splitByDelivery[1].segments.size)
    }

    @Test fun originWhitelistAndThreeStateMeterAndOmittedReasonsWorkAccurately() {
        // Honest origin whitelist (§4.2.1)
        assertNull(sanitizeContextOrigin("conversation"))
        assertNull(sanitizeContextOrigin("role/companion"))
        assertNull(sanitizeContextOrigin("role/expert:abc"))
        assertNull(sanitizeContextOrigin("workspace/"))
        assertEquals("workspace/w1", sanitizeContextOrigin("workspace/w1"))
        assertEquals("subagent/p1", sanitizeContextOrigin("subagent/p1"))
        assertEquals("generic_subagent/a1", sanitizeContextOrigin("generic_subagent/a1"))
        assertEquals("assistant/a1", sanitizeContextOrigin("assistant/a1"))
        assertEquals("skills", sanitizeContextOrigin("skills"))

        // Three-state meter fallback (§5.3)
        val sections = listOf(
            ContextSection("prompt", "SYSTEM", "sys", tokens = 120),
            ContextSection("history", "USER", "hi", tokens = 30),
            ContextSection("tools", "bash", "desc", tokens = 50),
            ContextSection("template", "main", "sys", tokens = 120), // excluded from sum
            ContextSection("history", "USER", "old", tokens = 900, omitted = "limit"), // excluded
        )
        val estimated = ContextMeter(used = null, window = 128_000).withEstimatedFallback(sections, cli = false)
        assertEquals(200, estimated.used)
        assertTrue(estimated.estimated)

        val measured = ContextMeter(used = 500, window = 128_000).withEstimatedFallback(sections, cli = false)
        assertEquals(500, measured.used)
        assertFalse(measured.estimated)

        val cliUnmeasured = ContextMeter(used = null, window = 128_000).withEstimatedFallback(sections, cli = true)
        assertNull(cliUnmeasured.used)
        assertFalse(cliUnmeasured.estimated)

        // Omitted reason classification (B9)
        val mOld = UIMessage.user("before checkpoint")
        val mCheckpoint = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("summary")),
            isContextCheckpoint = true,
        )
        val mExcluded = UIMessage.user("excluded")
        val mInvalidated = UIMessage.user("invalidated")
        val mOverLimit = UIMessage.user("over limit")
        val mFreehandDropped = UIMessage.user("dropped by freehand")
        val mBudgetDropped = UIMessage.user("dropped by budget")
        val mKept = UIMessage.user("kept")
        val all = listOf(mOld, mCheckpoint, mExcluded, mInvalidated, mOverLimit, mFreehandDropped, mBudgetDropped, mKept)
        val conv = Conversation(assistantId = Uuid.random(), messageNodes = all.map { it.toMessageNode() })
        val policy = ContextPolicy(
            excluded = setOf(mExcluded.id.toString()),
            invalidated = setOf(mInvalidated.id.toString()),
        )
        val projected = policy.project(conv).currentMessages
        val cpCut = checkpointCoveredMessageIds(projected)
        val limited = setOf(mCheckpoint.id.toString(), mFreehandDropped.id.toString(), mBudgetDropped.id.toString(), mKept.id.toString())
        val freehandRetained = setOf(mCheckpoint.id.toString(), mBudgetDropped.id.toString(), mKept.id.toString())

        assertEquals("checkpoint", classifyOmittedHistoryReason(mOld, conv, policy, projected, cpCut, limited, freehandRetained, false))
        assertEquals("excluded", classifyOmittedHistoryReason(mExcluded, conv, policy, projected, cpCut, limited, freehandRetained, false))
        assertEquals("invalidated", classifyOmittedHistoryReason(mInvalidated, conv, policy, projected, cpCut, limited, freehandRetained, false))
        assertEquals("limit", classifyOmittedHistoryReason(mOverLimit, conv, policy, projected, cpCut, limited, freehandRetained, false))
        assertEquals("freehand", classifyOmittedHistoryReason(mFreehandDropped, conv, policy, projected, cpCut, limited, freehandRetained, false))
        assertEquals("budget", classifyOmittedHistoryReason(mBudgetDropped, conv, policy, projected, cpCut, limited, freehandRetained, false))
    }
}

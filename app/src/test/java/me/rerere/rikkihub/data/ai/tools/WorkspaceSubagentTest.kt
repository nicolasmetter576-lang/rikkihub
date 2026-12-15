package me.rerere.rikkihub.data.ai.tools

import me.rerere.tavern.regex.RegexScript
import me.rerere.rikkihub.data.model.regexScripts
import me.rerere.rikkihub.data.model.withRegexScripts
import me.rerere.rikkihub.data.model.mainPromptText
import me.rerere.rikkihub.data.model.AssistantPresets
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.rikkihub.data.ai.WorkspaceToolFixture
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.workspace.WorkspaceRequestCapabilities
import me.rerere.rikkihub.data.workspace.workspaceReminderPrompt
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.db.entity.BoardEntity
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.SubagentPolicy
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class WorkspaceSubagentTest {
    @Test
    fun catalogAndApprovalsIncludeSubagentOnBothSurfaces() {
        assertEquals(BuiltinToolIds.SUBAGENT, BuiltinToolCatalog.require(BuiltinToolIds.SUBAGENT).id)
        assertTrue(WorkspaceToolEnablement.idsFor(WorkspaceMode.NORMAL).contains(BuiltinToolIds.SUBAGENT))
        assertTrue(WorkspaceToolEnablement.idsFor(WorkspaceMode.HARNESS_MINIMAL).contains(BuiltinToolIds.SUBAGENT))
        assertTrue(workspaceToolApprovalItemsFor(WorkspaceMode.NORMAL).contains(BuiltinToolIds.SUBAGENT))
        assertTrue(workspaceToolApprovalItemsFor(WorkspaceMode.HARNESS_MINIMAL).contains(BuiltinToolIds.SUBAGENT))
        assertFalse(resolveWorkspaceToolApproval(BuiltinToolIds.SUBAGENT, emptyMap()))
        assertTrue(resolveWorkspaceToolApproval(BuiltinToolIds.SUBAGENT, mapOf(BuiltinToolIds.SUBAGENT to true)))
    }

    @Test
    fun remindersNameSubagent() {
        // 模板里的 {{available_tools}} 由真实能力快照渲染：分别按 normal /
        // harness_minimal 能力面渲染 reminder，断言 subagent 以 wire 名入列，
        // 未启用时明确不推荐（不能是默认模板字面提示）。
        val capsNormal = WorkspaceRequestCapabilities(
            workspaceId = "ws-1",
            workspaceName = "demo",
            harnessMinimal = false,
            availableToolNames = mapOf(
                BuiltinToolIds.WORKSPACE_SHELL to BuiltinToolIds.WORKSPACE_SHELL,
                BuiltinToolIds.WORKSPACE_WRITE_FILE to BuiltinToolIds.WORKSPACE_WRITE_FILE,
                BuiltinToolIds.SUBAGENT to BuiltinToolIds.SUBAGENT,
            ),
            exposedTargets = setOf("/upload", "/skills"),
        )
        val capsHarness = capsNormal.copy(
            harnessMinimal = true,
            availableToolNames = mapOf(
                BuiltinToolIds.BASH to BuiltinToolIds.BASH,
                BuiltinToolIds.STR_REPLACE_EDITOR to BuiltinToolIds.STR_REPLACE_EDITOR,
                BuiltinToolIds.SUBAGENT to BuiltinToolIds.SUBAGENT,
            ),
        )
        val capsNoSubagent = capsNormal.copy(
            availableToolNames = capsNormal.availableToolNames - BuiltinToolIds.SUBAGENT,
        )

        val defaultReminder = workspaceReminderPrompt(
            workspaceName = "demo",
            harnessMinimal = false,
            exposedTargets = capsNormal.exposedTargets,
            cwd = null,
            overrides = emptyMap(),
            capabilities = capsNormal,
        )
        val harnessReminder = workspaceReminderPrompt(
            workspaceName = "demo",
            harnessMinimal = true,
            exposedTargets = capsHarness.exposedTargets,
            cwd = null,
            overrides = emptyMap(),
            capabilities = capsHarness,
        )
        val noSubagentReminder = workspaceReminderPrompt(
            workspaceName = "demo",
            harnessMinimal = false,
            exposedTargets = capsNormal.exposedTargets,
            cwd = null,
            overrides = emptyMap(),
            capabilities = capsNoSubagent,
        )

        assertTrue(defaultReminder.contains("`subagent`"))
        assertTrue(harnessReminder.contains("`subagent`"))
        // 能力面未含 subagent 时渲染不推荐它
        assertFalse(noSubagentReminder.contains("`subagent`"))
    }

    @Test
    fun schemaHidesContextUnlessAllowed() {
        val hidden = subagentParameters(allowContext = false)
        val shown = subagentParameters(allowContext = true)
        assertFalse(hidden.properties.containsKey("context"))
        assertTrue(shown.properties.containsKey("context"))
        assertEquals(listOf("prompt"), hidden.required)
        assertEquals(listOf("prompt"), shown.required)
    }

    @Test
    fun parseArgsRejectsMissingAndOversizedFields() {
        val missing = parseSubagentArgs(buildJsonObject {}, allowContext = true)
        assertTrue(missing is SubagentParseResult.Fail)
        assertEquals("error", (missing as SubagentParseResult.Fail).status)

        val tooLongPrompt = parseSubagentArgs(
            buildJsonObject { put("prompt", "x".repeat(SUBAGENT_MAX_FIELD_CHARS + 1)) },
            allowContext = true,
        )
        assertEquals("prompt_too_long", (tooLongPrompt as SubagentParseResult.Fail).status)

        val tooLongContext = parseSubagentArgs(
            buildJsonObject {
                put("prompt", "do it")
                put("context", "y".repeat(SUBAGENT_MAX_FIELD_CHARS + 1))
            },
            allowContext = true,
        )
        assertEquals("context_too_long", (tooLongContext as SubagentParseResult.Fail).status)
    }

    @Test
    fun parseArgsIgnoresContextWhenSwitchOff() {
        val parsed = parseSubagentArgs(
            buildJsonObject {
                put("prompt", "edit notes")
                put("description", "fix file")
                put("context", "secret parent chat")
            },
            allowContext = false,
        ) as SubagentParseResult.Ok
        assertEquals("edit notes", parsed.args.prompt)
        assertEquals("fix file", parsed.args.description)
        assertNull(parsed.args.context)
    }

    @Test
    fun workerAssistantIsStripped() {
        val parent = Assistant(
            promptPreset = AssistantPresets.withSystemPrompt("You are a pirate")
                .withRegexScripts(listOf(RegexScript(id = "r1", findRegex = "/a/g", replaceString = "b", placement = listOf(2)))),
            enableMemory = true,
            enableWebSearch = true,
            localTools = emptyList(),
            messageTemplate = "{{ role }} {{ message }}",
        )
        val worker = stripWorkerAssistant(parent)
        assertEquals(SUBAGENT_WORKER_PREAMBLE, worker.mainPromptText)
        assertEquals("{{ message }}", worker.messageTemplate)
        assertTrue(worker.promptPreset.regexScripts.isEmpty())
        assertFalse(worker.enableMemory)
        assertFalse(worker.enableWebSearch)
        assertTrue(worker.localTools.isEmpty())
        assertFalse(worker.allowConversationSystemPrompt)
        assertEquals(parent.id, worker.id)
        assertEquals(parent.workspaceId, worker.workspaceId)
    }

    @Test
    fun maxStepsCeilingIs120ButLegacyDefaultRemains24() {
        assertEquals(120, SUBAGENT_MAX_STEPS)
        assertEquals(24, SUBAGENT_DEFAULT_STEPS)
    }

    @Test
    fun resolveModelRequiresToolAbilityAndFallsBackToParent() {
        val parentId = Uuid.parse("11111111-1111-1111-1111-111111111111")
        val childId = Uuid.parse("22222222-2222-2222-2222-222222222222")
        val parent = Model(
            id = parentId,
            modelId = "parent",
            displayName = "parent",
            type = ModelType.CHAT,
            abilities = listOf(ModelAbility.TOOL),
        )
        val child = Model(
            id = childId,
            modelId = "child",
            displayName = "child",
            type = ModelType.CHAT,
            abilities = listOf(ModelAbility.TOOL),
        )
        val noTool = Model(
            id = Uuid.parse("33333333-3333-3333-3333-333333333333"),
            modelId = "plain",
            displayName = "plain",
            type = ModelType.CHAT,
        )
        val settings = Settings(
            providers = listOf(
                ProviderSetting.OpenAI(models = listOf(parent, child, noTool)),
            ),
        )
        assertEquals(parent, resolveSubagentModel(settings, parent, null))
        assertEquals(child, resolveSubagentModel(settings, parent, childId.toString()))
        assertNull(resolveSubagentModel(settings, parent, noTool.id.toString()))
        assertNull(resolveSubagentModel(settings, parent.copy(abilities = emptyList()), null))
    }

    @Test
    fun resultJsonAndStepLimitDetection() {
        val result = encodeSubagentResult(
            SubagentRunResult(
                status = "ok",
                summary = "done",
                toolsUsed = listOf("workspace_edit_file"),
                editedPaths = listOf("/workspace/a.txt"),
                truncated = false,
                logPath = "/tool_outputs/abc.json",
                stepCount = 2,
                title = "edit",
            )
        )
        assertEquals("ok", result.subagentString("status"))
        assertEquals("done", result.subagentString("summary"))
        assertEquals("/tool_outputs/abc.json", result.subagentString("log_path"))

        val assistantWithTool = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "1",
                    toolName = BuiltinToolIds.WORKSPACE_WRITE_FILE,
                    input = """{"path":"/workspace/a.txt","text":"hi"}""",
                )
            ),
        )
        // 已弃用的消息条数口径: 真实多步 transcript 是单条 merged assistant,
        // 这里保留断言语义仅证明遗留 helper 的文档化行为 (条数达到 max 且尾部有工具)。
        @Suppress("DEPRECATION")
        assertTrue(subagentHitStepLimit(List(24) { assistantWithTool }, 24))
        @Suppress("DEPRECATION")
        assertFalse(subagentHitStepLimit(listOf(UIMessage.assistant("done")), 24))
        @Suppress("DEPRECATION")
        // 真实形态 (24 步合 1 条): 旧口径漏报, 生产已改用 GenerationEnd 事件
        assertFalse(subagentHitStepLimit(listOf(assistantWithTool), 24))

        val (tools, paths) = collectSubagentStats(listOf(assistantWithTool), false)
        assertEquals(listOf(BuiltinToolIds.WORKSPACE_WRITE_FILE), tools)
        assertEquals(listOf("/workspace/a.txt"), paths)
    }

    @Test
    fun workerKeepsVerbatimTextBeforeConstructingTheCompactCard() {
        val first = "  <rk-title>题记</rk-title>\n"
        val tail = "末行🌙  \n"
        val answer = UIMessage(role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text(first), UIMessagePart.Text(tail)))
        assertEquals(first + tail, lastAssistantText(listOf(answer)))
    }

    @Test
    fun workerPreservesSignificantWhitespaceInSubmittedMaterial() {
        val material = "  chapter one\n    line two\n"
        val parsed = parseSubagentArgs(buildJsonObject {
            put("prompt", material)
            put("context", material)
        }, allowContext = true) as SubagentParseResult.Ok
        assertEquals(material, parsed.args.context)
        assertEquals(material, parsed.args.prompt)
    }

    @Test
    fun workerIdentityDoesNotDictateReportLengthOrCommunicationPolicy() {
        for (preamble in listOf(SPECIALIST_WORKER_PREAMBLE, SUBAGENT_WORKER_PREAMBLE)) {
            assertFalse(preamble.contains("concise"))
            assertFalse(preamble.contains("delegate further"))
            assertFalse(preamble.contains("cannot dispatch"))
        }
    }

    private fun route(
        config: CollaborationConfig?,
        policy: SubagentPolicy = SubagentPolicy(genericToolEnabled = true),
        board: BoardEntity? = null,
    ): CompanionRoute {
        val actor = Assistant(collaboration = config, subagents = policy)
        return CompanionRoute(
            Conversation(assistantId = actor.id, messageNodes = emptyList()),
            actor, board, emptyList(), Settings(assistants = listOf(actor)),
        )
    }

    @Test
    fun trineNeverIssuesDownstreamWorkersToTheMainChat() {
        val trine = route(CollaborationConfig(mode = CollaborationMode.TRINE, companionSubagents = true))
        assertFalse(trine.canIssueWorker(false, "main"))
        assertFalse(trine.canIssueSpecialists(false))
        assertTrue(trine.canIssueWorker(true, "companion"))
        assertTrue(trine.canIssueSpecialists(true))
        assertFalse(trine.canIssueWorker(false, "expert:critic"))
        assertFalse(trine.canIssueWorker(false, "subagent"))
        val legacy = route(null, board = BoardEntity("board", "sample", "CONVERSATION", createdAt = 0L, updatedAt = 0L))
        assertEquals(CollaborationMode.TRINE, legacy.mode)
        assertFalse(legacy.canIssueWorker(false, "main"))
        assertFalse(legacy.canIssueSpecialists(false))
    }

    @Test
    fun fusionUsesTwoIndependentGenericGrantsWithoutExposingTheLibrary() {
        val config = CollaborationConfig(mode = CollaborationMode.FUSION)
        val main = route(config)
        assertTrue(main.canIssueWorker(false, "main"))
        assertFalse(main.canIssueWorker(true, "companion"))
        val helper = route(config.copy(companionSubagents = true), SubagentPolicy(genericToolEnabled = false))
        assertFalse(helper.canIssueWorker(false, "main"))
        assertTrue(helper.canIssueWorker(true, "companion"))
        assertFalse(helper.canIssueSpecialists(true))
        assertFalse(helper.canIssueSpecialists(false))
    }

    @Test
    fun soloRespectsSeparateGenericAndNamedGrantsAndExplicitRedispatch() {
        val policy = SubagentPolicy(genericToolEnabled = false)
        val solo = route(CollaborationConfig(mode = CollaborationMode.SOLO), policy)
        assertFalse(solo.canIssueWorker(false, "main"))
        assertTrue(solo.canIssueSpecialists(false))
        assertFalse(solo.canIssueWorker(false, "expert:judge"))
        val issued = route(
            CollaborationConfig(mode = CollaborationMode.SOLO, allowRedispatch = true),
            policy.copy(genericToolEnabled = true, specialistOverrides = mapOf(CollaborationMode.SOLO to false)),
        )
        assertTrue(issued.canIssueWorker(false, "main"))
        assertFalse(issued.canIssueSpecialists(false))
        assertTrue(issued.canIssueWorker(false, "expert:judge"))
    }

    @Test
    fun independentReviewDoesNotInheritAnotherAgentsDraftsOrExternalServices() {
        fun tool(name: String) = Tool(name = name, description = name, parameters = { null }, execute = { emptyList() })
        val offered = mapOf(
            SpecialistCapability.MEMORY_READ to listOf(tool(MemoryToolNames.LIST)),
            SpecialistCapability.MEMORY_WRITE to listOf(tool(MemoryToolNames.WRITE)),
            SpecialistCapability.BOARD to listOf(tool("board_edit")),
            SpecialistCapability.WEB_AND_EXTERNAL to listOf(tool("mcp__research__lookup"), tool(BuiltinToolIds.SEARCH_WEB)),
        )
        assertEquals(listOf(BuiltinToolIds.SEARCH_WEB), offered.forIndependentReview().values.flatten().map { it.name })
    }

    @Test
    fun onlyManagedCallsCanRequestIndependentOrDeferredWork() {
        for (field in listOf("wait", "independent")) {
            assertTrue(field in subagentParameters(false, managed = true).properties)
            assertFalse(field in subagentParameters(false).properties)
        }
    }

    @Test
    fun independentReadCannotReachSharedResultsEvenWhenTheWorkspaceMountsThem() = runBlocking {
        val root = Files.createTempDirectory("review-scope").toFile()
        try {
            WorkspaceToolFixture(root, BuiltinToolIds.WORKSPACE_READ_FILE).use { files ->
                files.outputsDir.resolve("peer.txt").writeText("private")
                files.workspaceFiles.resolve("material.txt").writeText("original")
                val read = files.snapshot().forSubagent(null, allowWrites = false).tools.single().reviewScope(null)
                for (path in listOf("/tool_outputs/peer.txt", "/subagent_runs/peer.json", "/skills/demo/SKILL.md",
                    "/workspace/../tool_outputs/peer.txt", "/workspace/sub/../../subagent_runs/data")) {
                    assertTrue(path, runCatching { read.execute(buildJsonObject { put("path", path) }) }.isFailure)
                }
                val allowed = read.execute(buildJsonObject { put("path", "/workspace/material.txt") })
                assertTrue((allowed.single() as UIMessagePart.Text).text.contains("original"))
            }
        } finally {
            root.deleteRecursively()
        }
        Unit
    }

    @Test
    fun workspaceAssignmentsKeepTheIdentityOfTheActorThatGrantedTools() {
        val role = WorkspaceSubagentPreset(key = "read", capabilities = setOf(SpecialistCapability.WORKSPACE_READ))
        val copy = role.copy(id = Uuid.random().toString(), libraryPresetId = role.id)
        assertEquals("expert:${role.id}", role.workerRole())
        assertEquals(role.workerRole(), copy.workerRole())
        assertEquals("subagent", null.workerRole())
    }
}

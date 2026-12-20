package me.rerere.rikkihub.data.cli

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.tavern.TavernRuntime
import me.rerere.rikkihub.data.ai.tavern.TurnPreparation
import me.rerere.rikkihub.data.ai.tavern.TurnRequest
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.AssistantPresets
import me.rerere.rikkihub.data.model.AuthorsNoteDefaults
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.Lorebook
import me.rerere.rikkihub.data.model.TavernSettings
import me.rerere.rikkihub.data.model.toMessageNode
import me.rerere.rikkihub.data.model.withEntryAdded
import me.rerere.rikkihub.data.model.withEntryEnabled
import me.rerere.rikkihub.service.PendingCliOverride
import me.rerere.rikkihub.service.agyResumeId
import me.rerere.rikkihub.service.applyAgyBackgroundReceipt
import me.rerere.rikkihub.service.applyMoveConversationToAssistant
import me.rerere.rikkihub.service.cliPromptBlocks
import me.rerere.rikkihub.service.createForkConversation
import me.rerere.rikkihub.service.finishStaleCliState
import me.rerere.rikkihub.service.queuedFreehandBinding
import me.rerere.rikkihub.service.resolveInitialCliSession
import me.rerere.rikkihub.service.supportsNativeCompact
import me.rerere.rikkihub.web.CodedApiException
import me.rerere.rikkihub.web.routes.CliSwitch
import me.rerere.rikkihub.web.routes.checkCliSelectionIdentity
import me.rerere.rikkihub.web.routes.cliSwitch
import me.rerere.tavern.core.PromptRole
import me.rerere.tavern.prompt.InjectionPosition
import me.rerere.tavern.prompt.PromptEntry
import me.rerere.tavern.prompt.PromptMarkers
import me.rerere.tavern.worldinfo.WorldInfoEntry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.HttpURLConnection
import java.net.URL
import kotlin.uuid.Uuid

class FreehandAgyPipelineTest {
    @get:Rule val temp = TemporaryFolder()
    private val workspaceId = Uuid.random()
    private val ws = WorkspaceEntity(workspaceId.toString(), "Local", "ws", createdAt = 1, updatedAt = 2, freehand = true)
    private val actor = Assistant(workspaceId = workspaceId, defaultCliAgentId = CliAgent.AGY)
    private val cli = CliAgent.initialSession(CliAgent.AGY, freehandWorkspaceId = ws.id)
    private val conversation = Conversation(assistantId = actor.id, messageNodes = emptyList(), cliSession = cli,
        workspaceCwd = "/workspace/notes")
    private val args = buildJsonObject { put("CommandLine", "echo ok"); put("Cwd", "/workspace/notes") }

    private fun initial(
        assistant: Assistant = actor, mode: AgyProfileMode = AgyProfileMode.NATIVE_ALIGNED,
        override: PendingCliOverride? = null, workspace: WorkspaceEntity = ws,
    ) = resolveInitialCliSession(override = override, assistant = assistant, workspace = workspace, agyDefaultProfileMode = mode)

    @Test fun A01_defaultsRespectExplicitChoicesAndLegacySessions() {
        val selected = initial(actor.copy(defaultCliPermissionMode = CliPermissionMode.AUTO))!!
        assertEquals("builtin:agy", selected.agentId)
        assertEquals(CliPermissionMode.AUTO, selected.permissionMode)
        assertEquals(AgyProfileMode.FREEHAND, selected.profileMode)
        assertEquals(ws.id, selected.freehandWorkspaceId)
        assertNull(initial(actor.copy(defaultCliAgentId = null)))
        assertNull(initial(override = PendingCliOverride.Disabled))
        assertEquals(CliAgent.DROID, initial(actor.copy(defaultCliAgentId = CliAgent.DROID))?.agentId)
        val old = Json.decodeFromString<ConversationCliSession>("""{"agentId":"builtin:agy","acpSessionId":"old"}""")
        assertFalse(old.isFreehandAgy)
        assertSame(old, initial(override = PendingCliOverride.Enabled(old)))
        assertEquals(AgyProfileMode.RAW_AGY, AgyProfileStore(temp.root).resolveEffectiveMode(old, AgyGuardConfig(), false))
        assertEquals(cli, Json.decodeFromString<ConversationCliSession>(Json.encodeToString(cli)))
        assertFalse(initial(workspace = ws.copy(freehand = false))!!.isFreehandAgy)
    }

    @Test fun A01_scopedDefaultDoesNotReplaceTheWorkspaceRoleOrAnotherCli() {
        for (mode in listOf(AgyProfileMode.RAW_AGY, AgyProfileMode.WORKSPACE_AGENT)) {
            assertEquals(mode, initial(mode = mode)?.profileMode)
            val enabled = actor.withCliDefault(cli, true, CliPermissionMode.ASK)
            assertEquals(cli, initial(enabled, mode))
            val disabled = enabled.withCliDefault(cli, false, CliPermissionMode.ASK)
            assertEquals(mode, initial(disabled, mode)?.profileMode)
            assertFalse(initial(disabled)!!.isFreehandAgy)
        }
        val other = actor.copy(defaultCliAgentId = CliAgent.DROID).withCliDefault(cli, true, CliPermissionMode.ASK)
        assertEquals(CliAgent.DROID, other.defaultCliAgentId)
        assertEquals(cli, initial(other))
        assertEquals(CliAgent.DROID, initial(other, workspace = ws.copy(freehand = false))?.agentId)
        assertThrows(IllegalArgumentException::class.java) {
            AgyGuardConfigStore().save(temp.root, AgyGuardConfig(defaultMode = AgyProfileMode.FREEHAND))
        }
    }

    @Test fun A02_sameIdSwitchUsesHistoryAndNeverMutatesTheSource() {
        val old = conversation.copy(cliSession = ConversationCliSession(CliAgent.AGY, profileMode = AgyProfileMode.RAW_AGY))
        val history = old.copy(messageNodes = listOf(UIMessage.user("original").toMessageNode()))
        assertEquals(CliSwitch.IN_PLACE, cliSwitch(old, CliAgent.AGY, true, ws.id, false))
        assertEquals(CliSwitch.IN_PLACE, cliSwitch(conversation, CliAgent.AGY, false, ws.id, false))
        assertEquals(CliSwitch.KEEP, cliSwitch(conversation, CliAgent.AGY, true, ws.id, false))
        assertEquals(CliSwitch.NEW_CHAT, cliSwitch(history, CliAgent.AGY, true, ws.id, true))
        assertEquals(CliSwitch.NEW_CHAT, cliSwitch(null, null, false, ws.id, true))
        assertEquals("original", history.currentMessages.single().toText())
        assertEquals("/workspace/notes", history.workspaceCwd)
        assertThrows(CodedApiException::class.java) { cliSwitch(history, CliAgent.AGY, true, ws.id, false) }
    }

    @Test fun A02_staleOrAmbiguousWebSelectionIsAConflict() {
        for ((current, expected) in listOf(true to false, false to true, false to null, true to null)) {
            val conflict = assertThrows(CodedApiException::class.java) {
                checkCliSelectionIdentity(current, expected, CliAgent.AGY, WorkspaceMode.FREEHAND)
            }
            assertEquals(HttpStatusCode.Conflict, conflict.status)
            assertEquals("CLI_CHANGED", conflict.errorCode)
        }
        checkCliSelectionIdentity(false, null, CliAgent.AGY, WorkspaceMode.NORMAL)
        checkCliSelectionIdentity(false, false, CliAgent.AGY, WorkspaceMode.FREEHAND)
    }

    @Test fun A03_staleQueueMoveAndForkDiscardRuntimeOnly() {
        val live = conversation.copy(cliSession = cli.copy(acpSessionId = "active", runtimeGeneration = "runtime", hostKey = ws.id))
        val moved = applyMoveConversationToAssistant(live, Uuid.random(), true, Uuid.random(), newWorkspaceRemote = true)
        val fork = createForkConversation(live, emptyList(), remoteWorkspace = true)
        for (next in listOf(moved, fork)) {
            assertEquals(cli.reset(), next.cliSession)
            assertEquals(ws.id, next.cliSession!!.freehandWorkspaceId)
            assertTrue(next.cliSession.isFreehandAgy)
        }
        assertNotEquals(live.queuedFreehandBinding { 1L }, live.queuedFreehandBinding { 2L })
        assertNotEquals(live.queuedFreehandBinding(), moved.queuedFreehandBinding())
        assertNotEquals(live.queuedFreehandBinding(), live.copy(workspaceCwd = null).queuedFreehandBinding())
        assertNotEquals(live.queuedFreehandBinding(), live.copy(cliSession = null).queuedFreehandBinding())
        assertNotEquals(live.queuedFreehandBinding(), live.copy(generation = 2).queuedFreehandBinding())
        assertFalse(cli.matchesFreehandWorkspace(actor.copy(workspaceId = Uuid.random()), ws))
        assertFalse(cli.matchesFreehandWorkspace(actor, ws.copy(freehand = false)))
        assertFalse(cli.matchesFreehandWorkspace(actor, ws.copy(toolEnablement = """{"workspace_shell":false}""")))
    }

    @Test fun A03_importDetachesOldApprovalsAndUnfinishedCommands() {
        val pending = AcpParts.fold(UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()),
            AcpParts.commandCall("approval", args, "pending")).getTools().single()
        val detached = AcpParts.detachFreehandCommands(background().copy(
            parts = background().parts + pending.copy(approvalState = ToolApprovalState.Pending),
        ))
        val (command, oldApproval) = detached.getTools()
        assertEquals("interrupted_unconfirmed", AcpParts.status(command))
        assertNull(AcpParts.unconfirmedWorkspace(command))
        assertNull(command.metadata!!.obj("acp")!!.str("sessionId"))
        assertTrue(oldApproval.approvalState is ToolApprovalState.Denied)
        assertFalse(oldApproval.isPending)
        assertTrue(oldApproval.isExecuted)
        val fork = createForkConversation(conversation, listOf(background().toMessageNode()))
        assertNull(AcpParts.unconfirmedWorkspace(fork.currentMessages.single().getTools().single()))
    }

    private suspend fun prepare(
        runtime: TavernRuntime, assistant: Assistant, override: String? = null, settings: Settings = Settings(),
    ) = TurnPreparation(runtime).prepare(TurnRequest(
        assistant, settings, Model(), null, JsonObject(emptyMap()), emptySet(), emptySet(), override,
        listOf(UIMessage.user("Hello")), userName = "U", charName = "A", freehandMode = true,
    ))

    @Test fun A04_frozenAssistantAndDepthUseExactlyOneRuntimeParagraphGroup() = runBlocking {
        val runtime = TavernRuntime()
        try {
            val extra = PromptEntry(identifier = "second", role = PromptRole.SYSTEM, content = "  Second\n text  ", marker = false)
            val preset = AssistantPresets.withSystemPrompt("Hello {{user}}")
                .withEntryAdded(extra, PromptMarkers.RIKKIHUB_CONTEXT)
                .withEntryAdded(extra.copy(identifier = "off", content = "OFF"), PromptMarkers.RIKKIHUB_CONTEXT)
                .withEntryEnabled("off", false)
                .withEntryAdded(extra.copy(identifier = "deep", content = "Depth {{char}}",
                    injectionPosition = InjectionPosition.ABSOLUTE, injectionDepth = 1), PromptMarkers.RIKKIHUB_CONTEXT)
            val assistant = actor.copy(promptPreset = preset, tavernMode = true, allowConversationSystemPrompt = true)
            val turn = prepare(runtime, assistant, "  ")
            val (body, sections) = CliTavernAdapter.buildFreehandStablePromptDetailed(turn)
            assertEquals("Hello U\n  Second\n text  \n$AGY_FREEHAND_RUNTIME_PROMPT", body)
            assertEquals(4, AGY_FREEHAND_RUNTIME_PROMPT.split("\n\n").size)
            assertEquals(body, sections.joinToString("\n") { it.content })
            assertEquals(body, CliTavernAdapter.buildFreehandStablePromptDetailed(turn).first)
            val dynamic = CliTavernAdapter.buildDynamicLayer(turn, emptyMap(), 1)
            assertEquals("随本轮发送", dynamic.sections.single().label)
            assertTrue(dynamic.blockText!!.contains("Depth A"))
            assertEquals("Override U\n$AGY_FREEHAND_RUNTIME_PROMPT",
                CliTavernAdapter.buildFreehandStablePromptDetailed(prepare(runtime, assistant, "Override {{user}}")).first)
            assertEquals(AGY_FREEHAND_RUNTIME_PROMPT,
                CliTavernAdapter.buildFreehandStablePromptDetailed(prepare(runtime, actor)).first)
        } finally {
            runtime.close()
        }
    }

    @Test fun A04_doesNotSilentlyPromoteIndependentMessagesToSystem() = runBlocking {
        val runtime = TavernRuntime()
        try {
            val preset = AssistantPresets.withSystemPrompt("main").withEntryAdded(
                PromptEntry(identifier = "example", name = "example", role = PromptRole.USER, content = "independent"),
                PromptMarkers.RIKKIHUB_CONTEXT,
            )
            val turn = prepare(runtime, actor.copy(tavernMode = true, promptPreset = preset))
            val failure = runCatching { CliTavernAdapter.buildFreehandStablePromptDetailed(turn) }.exceptionOrNull()
            assertTrue(failure?.message.orEmpty().contains("example"))
        } finally {
            runtime.close()
        }
    }

    @Test fun A05_sourcesOutsideAssistantCannotMutateVariables() = runBlocking {
        val runtime = TavernRuntime()
        try {
            val poison = "{{setglobalvar::blocked::true}}LEAK"
            val book = Lorebook(name = "book", entries = listOf(WorldInfoEntry(uid = 1, constant = true, content = poison)))
            val id = Uuid.random()
            val turn = prepare(runtime, actor.copy(tavernMode = true, libraryEntryIds = setOf(id), lorebookIds = setOf(book.id)),
                settings = Settings(tavern = TavernSettings(personaDescription = poison, authorsNote = AuthorsNoteDefaults(poison)),
                    lorebooks = listOf(book), promptLibrary = listOf(PromptEntry(identifier = id.toString(), content = poison))))
            assertEquals(AGY_FREEHAND_RUNTIME_PROMPT, CliTavernAdapter.buildFreehandStablePromptDetailed(turn).first)
            assertFalse(turn.globalVariablesChanged)
            assertTrue(turn.activations.isEmpty())
            assertNull(CliTavernAdapter.buildDynamicLayer(turn, emptyMap(), 1).blockText)
        } finally {
            runtime.close()
        }
    }

    @Test fun A05_profileExcludesDefaultComponentsSkillsSubagentsAndUnissuedMcp() {
        val store = AgyProfileStore(temp.newFolder("profiles"))
        val files = temp.newFolder("files")
        val id = Uuid.random()
        val body = "  Assistant  \n$AGY_FREEHAND_RUNTIME_PROMPT"
        fun profile(scope: String? = null, disabled: Set<String> = emptySet(), disk: Boolean = false) = store.prepareProfile(
            id, cli, ws.copy(codemodeMode = "only"), files, scope,
            actor.copy(enableWebSearch = true, enabledSkills = setOf("leak"), enableMemory = true),
            AgyGuardConfig(allowAskQuestion = true, allowUpdateSteps = true, customPostOverrideText = "LEAK",
                customAllowedSubagents = listOf("leak")), body, bridgedMcpTools = listOf("rk__history_read", "rk__use_skill"),
            allowNativeSubagents = true, bridgedToolGuide = "LEAK", disabledNativeTools = disabled, writeToDisk = disk,
        )
        val profile = profile(disk = true)
        assertEquals(setOf("run_command"), profile.allowedBuiltinTools)
        assertTrue(profile.allowedSubagents.isEmpty())
        assertEquals("", profile.systemPromptAppend)
        assertEquals("", profile.sessionStartMessage)
        assertEquals(listOf("manage_task"), profile.preview.platformDeclarations)
        assertEquals(0, profile.preview.estimatedBaselineChars)
        assertTrue(profile.preview.bridgedMcpTools.isEmpty())
        assertTrue(profile.preview.nativeSkills.isEmpty())
        assertEquals(body, profile.preview.systemPromptText)
        val config = profile.profileMountSource!!.resolve("config")
        val md = config.resolve("agents/${profile.resolvedAgentName}.md").readText()
        assertTrue(md.endsWith("\n\n$body"))
        assertTrue(md.contains("excludeDefaultComponents: true"))
        assertTrue(md.contains("mcpServers: []"))
        assertFalse(md.contains("LEAK"))
        assertTrue(config.resolve("hooks.json").readText().contains("PreToolUse"))
        assertNotEquals(profile.agentProfileHash, profile("notes").agentProfileHash)
        assertTrue(profile(disabled = setOf("run_command")).allowedBuiltinTools.isEmpty())
        val dir = files.resolve(".agents/agents").apply { mkdirs() }
        dir.resolve("test.md").writeText(md)
        val parsed = store.scanWorkspaceAgents(files).single()
        assertTrue(parsed.excludeDefaultComponents)
        assertEquals(listOf("run_command"), parsed.tools)
        assertFalse(parsed.subagent)
    }

    @Test fun freehandProfileBindsTheIssuedContactsEvenWithCommandsDisabled() {
        val profiles = AgyProfileStore(temp.newFolder("contacts"))
        val chat = Uuid.random()
        val files = temp.newFolder("work")
        val names = listOf("rk__invoke_specialist", "rk__coordinate")
        fun prepare(directory: String, command: Boolean) = profiles.prepareProfile(
            chat, cli, ws, files, null, actor, AgyGuardConfig(), "assistant",
            bridgedMcpTools = names, bridgedToolGuide = "contact guide", catalogueIdentity = directory,
            disabledNativeTools = if (command) emptySet() else setOf("run_command"),
            writeToDisk = true,
        )
        val contacts = prepare("selected", false)
        assertEquals(names.sorted(), contacts.preview.bridgedMcpTools)
        assertTrue(contacts.allowedBuiltinTools.isEmpty())
        val markdown = contacts.profileMountSource!!.resolve("config/agents/${contacts.resolvedAgentName}.md").readText()
        assertTrue(markdown.contains("- name: ${AcpLocalBridge.SERVER_NAME}"))
        assertTrue(markdown.contains("contact guide"))
        assertFalse(markdown.contains("read_file"))
        assertEquals(contacts.agentProfileHash, prepare("selected", false).agentProfileHash)
        assertNotEquals(contacts.agentProfileHash, prepare("changed", false).agentProfileHash)
        val active = prepare("selected", true)
        assertEquals(setOf("run_command"), active.allowedBuiltinTools)
        assertEquals(names.sorted(), active.preview.bridgedMcpTools)
        assertNotEquals(contacts.agentProfileHash, active.agentProfileHash)
    }

    @Test fun freehandBridgeAllowsOnlyTheCurrentCollaborationDirectoryEvenWithoutCommands() {
        val ctx = AgyGuardEvalContext(workspaceId = ws.id, hostFilesDir = temp.root, freehand = true,
            config = AgyGuardConfig(), allowedBuiltinTools = emptySet(), allowedMcpToolNames = setOf("rk__coordinate"))
        fun decision(tool: String, server: String, name: String) = AgyGuardEvaluator.evaluate(buildJsonObject {
            put("hookEventName", "PreToolUse")
            putJsonObject("toolCall") {
                put("name", tool)
                putJsonObject("args") {
                    put("ServerName", server)
                    put("ToolName", name)
                }
            }
        }, ctx).str("decision")
        for (method in listOf("call_mcp_tool", "mcp_tool")) {
            assertEquals("allow", decision(method, AcpLocalBridge.SERVER_NAME, "rk__coordinate"))
            assertEquals("deny", decision(method, "other", "rk__coordinate"))
            assertEquals("deny", decision(method, AcpLocalBridge.SERVER_NAME, "rk__workspace_read_file"))
        }
        assertEquals("deny", decision("run_command", AcpLocalBridge.SERVER_NAME, "rk__coordinate"))
    }

    @Test fun A06_remoteMissingUnboundAndSharedPureChatFailClosed() {
        assertNull(initial(override = PendingCliOverride.Enabled(cli), workspace = ws.copy(remoteEnabled = true)))
        assertFalse(cli.matchesFreehandWorkspace(actor, ws.copy(remoteEnabled = true)))
        assertFalse(cli.matchesFreehandWorkspace(actor, null))
        assertFalse(cli.matchesFreehandWorkspace(actor.copy(workspaceId = null), ws))
        assertFalse(cli.copy(usesSharedWorkspace = true).matchesFreehandWorkspace(actor, ws))
        assertFalse(cli.copy(freehandWorkspaceId = null).matchesFreehandWorkspace(actor, ws))
        assertTrue(cli.matchesFreehandWorkspace(actor, ws.copy(linuxRuntimeId = "shared")))
        assertNotEquals(AgyProfileMode.FREEHAND, AgyProfileStore(temp.root).resolveEffectiveMode(cli, AgyGuardConfig(), true))
    }

    @Test fun A07_mandatoryConfirmationWinsAndOnlyOneMatchingDecisionIsConsumed() = runBlocking {
        val auto = cli.copy(permissionMode = CliPermissionMode.AUTO)
        assertTrue(auto.commandNeedsApproval(ws.copy(toolApprovals = """{"bash":false,"workspace_shell":true}""")))
        assertTrue(cli.commandNeedsApproval(ws.copy(toolApprovals = """{"bash":false}""")))
        assertFalse(auto.commandNeedsApproval(ws.copy(toolApprovals = """{"bash":false}""")))
        val effects = mutableListOf<String>()
        var current = true
        val gate = FreehandCommandGate({ current }, { id, _ -> effects += "approved:$id"; true },
            { id, _ -> effects += "saved:$id"; id != "failed" })
        fun request(id: String, input: JsonObject = args) = AcpPermissionRequest(
            id, AcpParts.commandCall(id, input, "pending"),
            listOf(AcpPermissionOption("always", "Always", "allow_always"), AcpPermissionOption("once", "Once", "allow_once")),
        )
        assertEquals(AcpPermissionOutcome.Cancelled, gate.permission(request("never")))
        assertFalse(gate.beforeCommand("", args))
        assertFalse(gate.beforeCommand("failed", args))
        assertEquals(AcpPermissionOutcome.Cancelled, gate.permission(request("failed")))
        assertEquals(1, List(2) { async { gate.beforeCommand("ok", args) } }.awaitAll().count { it })
        assertEquals(listOf("approved:failed", "saved:failed", "approved:ok", "saved:ok"), effects)
        assertEquals(AcpPermissionOutcome.Selected("once"), gate.permission(request("ok")))
        assertEquals(AcpPermissionOutcome.Cancelled, gate.permission(request("ok")))
        assertTrue(gate.beforeCommand("changed", args))
        assertEquals(AcpPermissionOutcome.Cancelled, gate.permission(request("changed", buildJsonObject { put("CommandLine", "other") })))
        assertTrue(gate.beforeCommand("revoked", args))
        current = false
        assertEquals(AcpPermissionOutcome.Cancelled, gate.permission(request("revoked")))
        assertFalse(gate.beforeCommand("later", args))
    }

    @Test fun A07_realBridgeRejectsUnownedToolsAndFailedCheckpoints() = runBlocking {
        val owner = Job()
        val ctx = AgyGuardEvalContext(workspaceId = ws.id, hostFilesDir = temp.root, freehand = true,
            allowedBuiltinTools = setOf("run_command"), currentAcpSessionIdProvider = { "sid" },
            config = AgyGuardConfig(blockPlatformResources = false, customAllowedTools = listOf("manage_task", "read_file")))
        val gate = FreehandCommandGate({ true }, { id, _ -> id != "denied" }, { id, _ -> id != "failed" })
        val bridge = AcpLocalBridge(ActiveTurnContext(guardContext = ctx, owner = owner, beforeCommand = gate::beforeCommand)).start()
        try {
            fun decide(id: String, name: String = "run_command", line: String = "echo ok", sid: String = "sid"): String? {
                val conn = URL(bridge.hookEndpointUrl).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Authorization", "Bearer ${bridge.hookToken}")
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                val payload = buildJsonObject {
                    put("hookEventName", "PreToolUse")
                    put("conversationId", sid)
                    putJsonObject("toolCall") {
                        put("id", id)
                        put("name", name)
                        putJsonObject("args") { put("CommandLine", line) }
                    }
                }
                conn.outputStream.use { it.write(payload.toString().toByteArray()) }
                return Json.parseToJsonElement(conn.inputStream.bufferedReader().use { it.readText() }).jsonObject.str("decision")
            }
            for (tool in listOf("read_file", "write_file", "manage_task", "invoke_subagent", "call_mcp_tool")) {
                assertEquals(tool, "deny", decide(tool, tool))
            }
            assertEquals("deny", decide("dir", line = "cat /.rikkihub-agy/runtime.env"))
            assertEquals("deny", decide("log", line = "cat ~/.gemini/antigravity-cli/log/full"))
            assertEquals("deny", decide("other", sid = "elsewhere"))
            assertEquals("deny", decide("failed"))
            assertEquals("deny", decide("denied"))
            assertEquals("allow", decide("ok"))
            assertEquals("deny", decide("ok"))
            assertTrue(bridge.exposedToolNames().isEmpty())
            owner.cancel()
            assertEquals("deny", decide("cancelled"))
        } finally {
            bridge.close()
            owner.cancel()
        }
    }

    private fun started() = AcpParts.startCommand(
        UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()), "call", args, ws.id, "sid",
    )

    private fun background() = AcpParts.fold(started(), buildJsonObject {
        put("sessionUpdate", "tool_call_update")
        put("toolCallId", "call")
        put("status", "completed")
        put("rawOutput", "Tool is running as a background task with task id: job42")
    })

    @Test fun A08_terminalReceiptReplacesOnlyTheMatchingBackgroundCardOnce() {
        val original = background()
        val card = original.getTools().single()
        assertEquals("background", AcpParts.status(card))
        assertNull(card.finishedAt)
        assertEquals("job42", card.metadata!!.obj("acp")!!.str("backgroundTaskId"))
        assertEquals(JsonPrimitive(true), card.metadata!!.obj("acp")!!["backgroundTask"])
        val chat = conversation.copy(cliSession = cli.copy(acpSessionId = "sid"),
            messageNodes = listOf(original.toMessageNode(), UIMessage.user("later").toMessageNode()))
        fun notification(task: String) = buildJsonObject {
            put("sessionUpdate", "task_notification")
            put("taskId", task)
            put("exitCode", 7)
            put("message", "failure")
        }
        val done = notification("job42")
        assertSame(chat, chat.applyAgyBackgroundReceipt("other-session", done))
        assertSame(chat, chat.applyAgyBackgroundReceipt("sid", notification("other")))
        val settled = chat.applyAgyBackgroundReceipt("sid", done)
        val finished = settled.currentMessages.first().getTools().single()
        assertEquals("failed", AcpParts.status(finished))
        assertEquals(JsonPrimitive(7), finished.metadata!!.obj("acp")!!["exitCode"])
        assertNotNull(finished.finishedAt)
        assertEquals("later", settled.currentMessages.last().toText())
        assertSame(settled, settled.applyAgyBackgroundReceipt("sid", done))
    }

    @Test fun A08_idleAcpRoutesLateToolFramesOnlyToTheirOwnChannel() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val agent = AcpSessionChannelTest.FakeAgent()
            val session = agent.session(scope)
            session.initialize()
            val original = session.open(null, "/workspace", null, JsonArray(emptyList())).channel
            val other = session.open(null, "/workspace", null, JsonArray(emptyList())).channel
            val events = mutableListOf<String>()
            original.onBackgroundUpdate = { events += it.str("toolCallId").orEmpty() }
            other.onBackgroundUpdate = { events += "wrong channel" }
            agent.update(original.sessionId, "unowned text")
            agent.send(buildJsonObject {
                put("jsonrpc", "2.0")
                put("method", "session/update")
                putJsonObject("params") {
                    put("sessionId", original.sessionId)
                    putJsonObject("update") {
                        put("sessionUpdate", "tool_call_update")
                        put("toolCallId", "call")
                        put("status", "completed")
                        put("rawOutput", "Command exited with code 0")
                    }
                }
            })
            agent.commands(other.sessionId, "barrier")
            withTimeout(5000) { other.runtime.first { it.commandsReady } }
            assertEquals(listOf("call"), events)
            assertNull(original.mcpName)
            session.close()
        } finally {
            scope.cancel()
        }
    }

    @Test fun A09_emptyCancellationFrameIsNotAConfirmedExitAndUnsavedIntentWasNeverRun() {
        val emptyFailure = AcpParts.fold(started(), buildJsonObject {
            put("sessionUpdate", "tool_call_update")
            put("toolCallId", "call")
            put("status", "failed")
        })
        val stopped = AcpParts.finishTools(emptyFailure, "cancelled", cancelledCalls = setOf("call"))
        assertEquals("interrupted_unconfirmed", AcpParts.status(stopped.getTools().single()))
        val denied = AcpParts.checkpointFailed(started(), "call")
        val card = AcpParts.finishTools(denied, "cancelled").getTools().single()
        assertNull(card.startedAt)
        assertTrue(card.approvalState is ToolApprovalState.Denied)
        assertNull(AcpParts.unconfirmedWorkspace(card))
    }

    @Test fun A09_stopRestartAndDisconnectDoNotInventCommandExit() {
        for (message in listOf(started(), background())) {
            val stopped = AcpParts.finishTools(message, "cancelled", cancelledCalls = setOf("call"))
            val lost = AcpParts.finishTools(message, "lost", disconnected = true)
            val restart = conversation.copy(messageNodes = listOf(message.toMessageNode()))
                .finishStaleCliState("closed").currentMessages.single()
            for (result in listOf(stopped, lost, restart)) {
                val tool = result.getTools().single()
                assertEquals("interrupted_unconfirmed", AcpParts.status(tool))
                assertEquals(ws.id, AcpParts.unconfirmedWorkspace(tool))
                assertTrue(tool.isExecuted)
                assertNull(tool.finishedAt)
                assertTrue(tool.output.last().let { it as UIMessagePart.Text }.text.contains("未确认"))
            }
        }
        val finished = AcpParts.commandResult(started(), "call", buildJsonObject { put("result", "Command exited with code 0") })
        assertEquals("completed", AcpParts.status(AcpParts.finishTools(finished, "cancel", cancelledCalls = emptySet()).getTools().single()))
    }

    @Test fun A10_workspaceDocumentsStayPathsAndExpiredOrEscapingFilesFail() = runBlocking {
        val files = temp.newFolder("workspace")
        val notes = files.resolve("notes").apply { mkdirs() }
        val large = notes.resolve("long.txt").apply { writeText("SECRET".repeat(80_000)) }
        val document = UIMessagePart.Document(large.toURI().toString(), "long.txt", "text/plain",
            buildJsonObject { put("workspacePath", "/workspace/notes/long.txt") })
        suspend fun deliver(scope: String) = cliPromptBlocks(UIMessage(role = MessageRole.USER, parts = listOf(document)), false,
            filesScope = scope, freehandFiles = files, readDocumentText = { error("Do not inline") })
        val text = deliver("notes").single().str("text")!!
        assertTrue(text.contains("/workspace/notes/long.txt"))
        assertTrue(text.contains("480000"))
        assertFalse(text.contains("SECRET"))
        assertTrue(runCatching { deliver("outside") }.isFailure)
        large.delete()
        assertTrue(runCatching { deliver("notes") }.isFailure)
    }

    @Test fun A10_audioUsesNativeBlockAndInternalOutputIsPreviewOnly() = runBlocking {
        val audio = temp.newFile("a.wav").apply { writeBytes(byteArrayOf(1, 2)) }
        val blocks = cliPromptBlocks(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Audio(audio.toURI().toString()))),
            images = false, allowedImageDirs = listOf(temp.root), audio = true, freehandFiles = temp.root)
        assertEquals("audio", blocks.single().str("type"))
        assertEquals("AQI=", blocks.single().str("data"))
        val short = AcpParts.fold(started(), buildJsonObject {
            put("sessionUpdate", "tool_call_update")
            put("toolCallId", "call")
            put("status", "completed")
            put("rawOutput", "truncated output: /root/.gemini/antigravity-cli/log/x")
        })
        assertEquals(JsonPrimitive(true), short.getTools().single().metadata!!.obj("acp")!!["previewOnly"])
    }

    @Test fun A11_noBusinessMcpAllowsColdResumeWithoutRelaxingLegacyGate() {
        val none = JsonArray(emptyList())
        val bridge = JsonArray(listOf(buildJsonObject { put("name", "rikkihub") }))
        assertEquals("sid", agyResumeId("sid", true, none, "1.6.0"))
        assertNull(agyResumeId("sid", true, bridge, "1.6.0"))
        assertEquals("sid", agyResumeId("sid", true, bridge, "1.5.31"))
        assertNull(agyResumeId(null, true, none, "1.6.0"))
    }

    @Test fun A11_disablingHistorySendsNoPriorMessagesOrNotes() {
        val history = listOf(UIMessage.user("WITHDRAWN"), UIMessage.assistant("old response"))
        val disabled = CliHistoryPrompt(enabled = false, guide = "SECRET GUIDE")
        val delivery = disabled.freehandTranscript(history, "notes", true, "scope")
        assertTrue(delivery.isEmpty())
        assertEquals("", CliHistory.buildInlineHistory(delivery, userNotes = "SECRET NOTES").blockText)
    }

    @Test fun A11_inlineHistoryDoesNotAdvertiseMissingFilesOrTools() {
        val old = UIMessage.user("before".repeat(20_000))
        val allowed = UIMessage.user("current")
        val entries = CliHistoryPrompt().freehandTranscript(listOf(old, allowed), null, true, "scope")
        val inline = CliHistory.buildInlineHistory(entries, maxBytes = 2048, disabledTools = setOf("rk__history_read"))
        assertTrue(inline.truncated)
        assertTrue(inline.blockText.contains("current"))
        assertFalse(inline.blockText.contains("rk__history_read"))
        assertFalse(inline.blockText.contains(CliHistory.GUEST_DIR))
        assertEquals("", CliHistory.buildInlineHistory(emptyList()).blockText)
        val original = CliPrompts.historyFingerprint(listOf(old, allowed))
        assertNotEquals(original, CliPrompts.historyFingerprint(listOf(allowed)))
        assertNotEquals(original, CliPrompts.historyFingerprint(listOf(old.copy(parts = listOf(UIMessagePart.Text("edit"))), allowed)))
        assertNotEquals(original, CliPrompts.historyFingerprint(listOf(old, UIMessage.user("current"))))
    }

    @Test fun A12_compactRequiresARealCommandAndAlignedHistory() {
        val history = listOf(UIMessage.user("old"), UIMessage.assistant("answer"))
        val live = cli.copy(acpSessionId = "sid", historyFingerprint = CliPrompts.historyFingerprint(history))
        val compact = AcpRuntimeInfo(commands = listOf(AcpCommand("compact", "Compress")))
        assertTrue(live.supportsNativeCompact(compact, history))
        assertFalse(live.supportsNativeCompact(null, history))
        assertFalse(live.supportsNativeCompact(AcpRuntimeInfo(commands = listOf(AcpCommand("usage", ""))), history))
        assertFalse(live.supportsNativeCompact(compact, history.dropLast(1)))
        assertFalse(live.reset().supportsNativeCompact(compact, history))
    }
}

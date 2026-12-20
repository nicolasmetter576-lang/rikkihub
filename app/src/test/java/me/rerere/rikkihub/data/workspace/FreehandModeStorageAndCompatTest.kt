package me.rerere.rikkihub.data.workspace

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.WorkspaceToolIdentity
import me.rerere.ai.ui.WorkspaceToolMode
import me.rerere.rikkihub.data.ai.FakeContext
import me.rerere.rikkihub.data.ai.testChatModel
import me.rerere.rikkihub.data.ai.testProviderSetting
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.ChatToolFactory
import me.rerere.rikkihub.data.ai.tools.SpecialistCapability
import me.rerere.rikkihub.data.ai.tools.ToolOverride
import me.rerere.rikkihub.data.ai.tools.WORKSPACE_TOOL_IDENTITY
import me.rerere.rikkihub.data.ai.tools.WorkspaceGateToolRunner
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPreset
import me.rerere.rikkihub.data.ai.tools.WorkspaceToolCaller
import me.rerere.rikkihub.data.ai.tools.WorkspaceToolEnablement
import me.rerere.rikkihub.data.ai.tools.WorkspaceToolRunner
import me.rerere.rikkihub.data.ai.tools.WorkspaceToolUnavailableException
import me.rerere.rikkihub.data.ai.tools.createWorkspaceToolSnapshot
import me.rerere.rikkihub.data.ai.tools.declaredWorkspaceToolIds
import me.rerere.rikkihub.data.ai.tools.enabledWorkspaceToolIds
import me.rerere.rikkihub.data.ai.tools.forSubagent
import me.rerere.rikkihub.data.ai.tools.isFreehandCommandEnabled
import me.rerere.rikkihub.data.ai.tools.previewControlledSubagentTools
import me.rerere.rikkihub.data.ai.tools.requireWorkspaceToolAdmissible
import me.rerere.rikkihub.data.ai.tools.resolveFreehandBashApproval
import me.rerere.rikkihub.data.ai.tools.specialistTools
import me.rerere.rikkihub.data.ai.tools.withWorkspaceExecutionGuard
import me.rerere.rikkihub.data.ai.tools.workspaceToolIdentity
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.cli.AgyGuardConfig
import me.rerere.rikkihub.data.cli.AgyGuardConfigStore
import me.rerere.rikkihub.data.cli.AgyProfileStore
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.WorkspaceDaoUpdateTest.FakeWorkspaceDAO
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.files.SkillManager
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.vault.VaultEntry
import me.rerere.rikkihub.data.vault.VaultTransfer
import me.rerere.rikkihub.data.vault.VaultVersion
import me.rerere.rikkihub.data.vault.WorkVault
import me.rerere.rikkihub.service.WorkFiles
import me.rerere.rikkihub.service.WorkspacePendingToolStatus
import me.rerere.rikkihub.service.buildWorkspacePendingToolJudge
import me.rerere.rikkihub.service.patchWorkspacePendingToolCalls
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.time.Instant
import kotlin.uuid.Uuid

class FreehandModeStorageAndCompatTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dao = FakeWorkspaceDAO()
    private val settings by lazy {
        SettingsStore.forTesting(
            PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "settings.preferences_pb") },
            MutationRuntime(File(tmp.root, "mutation"), File(tmp.root, "restore.marker")), scope,
        )
    }
    private val repo by lazy {
        val manager = WorkspaceManager(tmp.root)
        WorkspaceRepository(dao, LocalWorkspaceBackend(manager, RootfsInstaller(manager), File(tmp.root, "native"), null), settings)
    }
    private val row = WorkspaceEntity(
        id = Uuid.random().toString(), name = "Draft", root = "draft", createdAt = 1, updatedAt = 2,
        shellStatus = WorkspaceShellStatus.READY.name, codemodeMode = "only", freehand = true,
    )
    private val bash = BuiltinToolIds.BASH
    private val shell = BuiltinToolIds.WORKSPACE_SHELL

    @After
    fun close() = scope.cancel()

    private inline fun <reified T : Any> unusedService(): T {
        val type = Class.forName("sun.misc.Unsafe")
        val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return type.getMethod("allocateInstance", Class::class.java).invoke(unsafe, T::class.java) as T
    }

    private fun pending(identity: WorkspaceToolIdentity?, name: String = bash) = UIMessagePart.Tool(
        "call", name, "{}", approvalState = ToolApprovalState.Pending,
        metadata = identity?.let { JsonObject(mapOf(WORKSPACE_TOOL_IDENTITY to JsonInstant.encodeToJsonElement(it))) },
    )

    @Test
    fun `both transitions preserve stored settings and restore their effects`() = runBlocking {
        for (from in WorkspaceMode.entries) for (to in WorkspaceMode.entries - from) {
            for (script in listOf(CodemodeMode.HYBRID, CodemodeMode.ONLY)) {
                val id = "${from.id}-${to.id}-${script.id}"
                val original = row.withMode(from).copy(
                    id = id, root = id, codemodeMode = script.id, codemodeApproval = "always",
                    toolEnablement = """{"workspace_shell":false,"bash":true}""",
                    toolApprovals = """{"workspace_shell":true,"bash":false}""",
                )
                dao.insert(original)
                for (target in listOf(to, from)) {
                    assertTrue(id, repo.setMode(id, target))
                    val saved = dao.getById(id)!!
                    assertEquals(id, original.withMode(target), saved.copy(updatedAt = original.updatedAt))
                    assertEquals(id, target, saved.mode)
                    if (target == WorkspaceMode.FREEHAND) {
                        assertEquals(id, CodemodeMode.OFF, saved.effectiveCodemodeMode)
                        assertTrue(id, repo.executionMountTargets(id).isEmpty())
                        assertTrue(id, declaredWorkspaceToolIds(saved).isEmpty())
                    } else {
                        assertEquals(id, script, saved.effectiveCodemodeMode)
                        assertEquals(id, setOf("/upload", "/skills", "/tool_outputs", "/subagent_runs"), saved.exposedMountTargets())
                    }
                }
            }
        }
    }

    @Test
    fun `creation keeps runtime choice and starts with no shared mounts`() = runBlocking {
        val local = repo.create("Local", WorkspaceMode.FREEHAND, linuxRuntimeIdOverride = WorkspaceRuntimeIds.SHARED)
        assertTrue(local.isSharedRuntime)
        assertFalse(local.exposeUpload || local.exposeSkills || local.exposeToolOutputs)
        val remote = repo.create("SSH", WorkspaceMode.FREEHAND, remoteEnabled = true, linuxRuntimeIdOverride = WorkspaceRuntimeIds.SHARED)
        assertNull(remote.linuxRuntimeId)
        assertEquals(WorkspaceMode.FREEHAND, dao.getById(local.id)!!.mode)
    }


    @Test
    fun `both command switches and every approval combination including SSH defaults`() {
        assertEquals(listOf(bash), WorkspaceToolEnablement.idsFor(WorkspaceMode.FREEHAND))
        val cases = listOf(
            emptyMap<String, Boolean>() to (false to true),
            mapOf(shell to false) to (false to true),
            mapOf(shell to true) to (true to true),
            mapOf(bash to false) to (false to false),
            mapOf(bash to true) to (true to true),
            mapOf(bash to false, shell to false) to (false to false),
            mapOf(bash to false, shell to true) to (true to true),
            mapOf(bash to true, shell to false) to (true to true),
            mapOf(bash to true, shell to true) to (true to true),
        )
        for ((overrides, expected) in cases) {
            assertEquals(overrides.toString(), expected.first, resolveFreehandBashApproval(overrides))
            assertEquals(overrides.toString(), expected.second, resolveFreehandBashApproval(overrides, true))
            val ws = row.copy(toolEnablement = JsonInstant.encodeToString(overrides))
            assertEquals(overrides.toString(), false !in overrides.values, ws.isFreehandCommandEnabled())
        }
        assertFalse(row.copy(toolEnablement = "invalid").isFreehandCommandEnabled())
        assertFalse(row.copy(toolEnablement = """{"bash":"true"}""").isFreehandCommandEnabled())
    }

    @Test
    fun `both permission sources revoke prior Bash bindings and paused Codemode edits do not cancel Bash`() = runBlocking {
        dao.insert(row)
        val gate = repo.runtimeGate
        fun epoch() = gate.currentToolEpoch(row.id, bash)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val running = launch(Dispatchers.IO) {
            gate.withOperation(row.id, WorkspaceOperationKind.TOOL, setOf(bash)) {
                started.complete(Unit)
                release.await()
            }
        }
        started.await()
        try {
            val prior = epoch()
            repo.setCodemodeMode(row.id, CodemodeMode.OFF)
            assertTrue(running.isActive)
            assertEquals(prior, epoch())
            assertTrue(gate.currentEpoch(row.id) > 0L)
        } finally {
            release.complete(Unit)
            running.join()
        }
        for (id in listOf(shell, bash)) {
            val issued = workspaceToolIdentity(dao.getById(row.id)!!, bash, WorkspaceGateToolRunner(gate))
            repo.setToolApproval(row.id, id, true)
            assertTrue(epoch() > issued.activationEpoch)
            repo.setToolApproval(row.id, id, false)
            val enabled = epoch()
            repo.setToolEnablement(row.id, id, false)
            assertTrue(epoch() > enabled)
            val disabled = dao.getById(row.id)!!
            assertEquals("TOOL_DISABLED", buildWorkspacePendingToolJudge(disabled, emptyMap())
                .resolve(pending(issued), "m").reason)
            val error = assertThrows(WorkspaceToolUnavailableException::class.java) {
                requireWorkspaceToolAdmissible(issued, disabled)
            }
            assertEquals(WorkspaceToolUnavailableException.Reason.TOOL_DISABLED, error.reason)
            repo.setToolEnablement(row.id, id, true)
            val judge = buildWorkspacePendingToolJudge(dao.getById(row.id), emptyMap(), runtimeGate = gate)
            assertEquals("EPOCH_REVOKED", judge.resolve(pending(issued), "m").reason)
        }
        val beforeSwitch = workspaceToolIdentity(row, bash, WorkspaceGateToolRunner(gate))
        repo.setMode(row.id, WorkspaceMode.NORMAL)
        repo.setMode(row.id, WorkspaceMode.FREEHAND)
        val judge = buildWorkspacePendingToolJudge(dao.getById(row.id), emptyMap(), runtimeGate = gate)
        assertEquals("EPOCH_REVOKED", judge.resolve(pending(beforeSwitch), "m").reason)
    }

    @Test
    fun `saved ONLY still issues a guarded single Bash schema with its alias and a write permit`() = runBlocking {
        val admissions = mutableListOf<Boolean>()
        val runner = WorkspaceToolRunner { request, validate, execute ->
            validate()
            admissions += request.writesFiles
            execute()
        }
        val ws = row.copy(toolApprovals = """{"workspace_shell":true,"bash":false}""")
        val slice = createWorkspaceToolSnapshot(
            ws, null, toolRunner = runner, loadWorkspace = { ws }, overrides = mapOf(bash to ToolOverride(name = "run_it")),
        )
        assertTrue(slice.codemodeNestedTools.isEmpty())
        assertEquals("", slice.capabilities.reminderPrompt)
        assertEquals(mapOf(bash to "run_it"), slice.capabilities.availableToolNames)
        assertTrue(slice.wirePolicy.forbiddenWireNames.containsAll(listOf(
            shell, "subagent", "workspace_read_file", "workspace_list_files", "workspace_search", "codemode",
        )))
        val tool = slice.tools.single()
        val identity = tool.workspaceIdentity!!
        assertEquals("freehand", identity.mode)
        assertEquals("freehand_bash", identity.implementationId)
        assertTrue(tool.needsApproval(JsonNull))
        val params = tool.parameters() as InputSchema.Obj
        assertEquals(listOf("command"), params.required)
        assertEquals(setOf("command", "timeout_s"), params.properties.keys)
        val timeout = params.properties.getValue("timeout_s").jsonObject
        assertEquals("1", timeout.getValue("minimum").jsonPrimitive.content)
        assertEquals("86400", timeout.getValue("maximum").jsonPrimitive.content)
        requireWorkspaceToolAdmissible(identity, ws)
        assertThrows(WorkspaceToolUnavailableException::class.java) {
            requireWorkspaceToolAdmissible(identity.copy(implementationId = bash), ws)
        }
        tool.execute(JsonNull)
        assertEquals(listOf(true), admissions)
    }

    @Test
    fun `child snapshots keep the one allowed command and reject disabled names and aliases`() {
        val overrides = mapOf(bash to ToolOverride("run"), shell to ToolOverride("legacy_command"))
        for (name in listOf(bash, "run", shell, "legacy_command")) {
            val slice = createWorkspaceToolSnapshot(
                row, null, loadWorkspace = { row }, overrides = overrides, disabledTools = setOf(name),
            )
            assertTrue(name, slice.tools.isEmpty())
            assertTrue(name, slice.wirePolicy.forbiddenWireNames.containsAll(listOf(bash, "run")))
            assertTrue(name, slice.forSubagent(null).tools.isEmpty())
        }
        val child = createWorkspaceToolSnapshot(
            row, null, loadWorkspace = { row }, overrides = overrides, caller = WorkspaceToolCaller.SUBAGENT_CHILD,
        )
        assertEquals("run", child.tools.single().name)
        assertEquals(bash, child.tools.single().workspaceIdentity?.stableId)
        assertEquals("run", child.wirePolicy.freehandCommandName)
        assertFalse("run" in child.wirePolicy.forbiddenWireNames)
    }

    @Test
    fun `queued Bash is checked after acquiring the write permit and cannot survive disable then enable`() = runBlocking {
        dao.insert(row)
        val gate = repo.runtimeGate
        val runner = WorkspaceGateToolRunner(gate)
        val identity = workspaceToolIdentity(row, bash, runner)
        var calls = 0
        val guarded = Tool(name = bash, description = "", execute = {
            calls++
            listOf(UIMessagePart.Text("ran"))
        }).withWorkspaceExecutionGuard(identity, repo::getById, runner, WorkspaceToolCaller.PARENT)
        val release = CompletableDeferred<Unit>()
        val holder = launch(start = CoroutineStart.UNDISPATCHED) {
            gate.withWorkspaceWriteAdmission(row.id) { release.await() }
        }
        val queued = async(start = CoroutineStart.UNDISPATCHED) { guarded.execute(JsonNull) }
        try {
            assertFalse(queued.isCompleted)
            repo.setToolEnablement(row.id, shell, false)
            repo.setToolEnablement(row.id, shell, true)
        } finally {
            release.complete(Unit)
            holder.join()
        }
        val result = JsonInstant.parseToJsonElement((queued.await().single() as UIMessagePart.Text).text).jsonObject
        assertEquals("unavailable", result.getValue("status").jsonPrimitive.content)
        assertEquals("GATE_DENIED", result.getValue("reason").jsonPrimitive.content)
        assertEquals(0, calls)
    }

    @Test
    fun `pending reconciliation distinguishes alias implementation workspace and interrupted calls`() {
        val alias = "run"
        val overrides = mapOf(bash to ToolOverride(name = alias))
        val standard = row.withMode(WorkspaceMode.NORMAL).copy(codemodeMode = "off")
        val current = workspaceToolIdentity(row, bash)
        val old = current.copy(mode = "harness_minimal", implementationId = "bash")
        val judge = buildWorkspacePendingToolJudge(row, overrides)
        val valid = pending(current, alias)
        assertEquals(WorkspacePendingToolStatus.READY, judge.resolve(valid, "m").status)
        assertEquals("CODEMODE_DISABLED", judge.resolve(pending(null, "codemode"), "m").reason)
        assertEquals("LEGACY_UNBOUND_IN_FREEHAND", judge.resolve(pending(null, alias), "m").reason)
        assertEquals("LEGACY_UNBOUND_IN_FREEHAND", judge.resolve(pending(null), "m").reason)
        for (bad in listOf(old, current.copy(workspaceId = "other"), current.copy(implementationId = bash))) {
            assertEquals(WorkspacePendingToolStatus.UNAVAILABLE, judge.resolve(pending(bad, alias), "m").status)
        }
        assertEquals(WorkspacePendingToolStatus.UNAVAILABLE, buildWorkspacePendingToolJudge(standard, overrides)
            .resolve(valid, "m").status)
        val done = valid.copy(output = listOf(UIMessagePart.Text("done")))
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
            pending(old, alias), pending(old, alias).copy(startedAt = Instant.fromEpochMilliseconds(1)), done, valid,
        ))
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = listOf(MessageNode(messages = listOf(message))))
        val patched = conversation.patchWorkspacePendingToolCalls(judge)
        assertEquals(2, patched.patchedParts)
        val parts = patched.conversation.messageNodes.single().messages.single().getTools()
        fun status(index: Int) = JsonInstant.parseToJsonElement((parts[index].output.single() as UIMessagePart.Text).text)
            .jsonObject.getValue("status").jsonPrimitive.content
        assertEquals("unavailable", status(0))
        assertEquals("outcome_unknown", status(1))
        assertSame(done, parts[2])
        assertSame(valid, parts[3])
    }

    @Test
    fun `API and workers share Bash without exposing standard file readers and text models can still reply`() = runBlocking {
        dao.insert(row)
        val manager = WorkspaceManager(tmp.root)
        manager.ensureWorkspace(row.root)
        for (name in listOf("sh", "bash")) {
            File(manager.linuxDir(row.root), "bin/$name").apply {
                parentFile!!.mkdirs()
                writeText("fixture")
                setExecutable(true)
            }
        }
        val model = testChatModel()
        val assistant = Assistant(
            chatModelId = model.id,
            workspaceId = Uuid.parse(row.id), enableMemory = false, enableWebSearch = false,
            collaboration = CollaborationConfig(mode = CollaborationMode.TRINE),
        )
        settings.update { it.copy(assistants = it.assistants + assistant, providers = it.providers + testProviderSetting(model)) }
        val live = withTimeout(5_000) { settings.settingsFlow.first { value -> value.assistants.any { it.id == assistant.id } } }
        val factory = ChatToolFactory(
            unusedService(), unusedService(), unusedService(), unusedService(),
            SkillManager(tmp.root, { tmp.root }, {}), repo, FakeContext(tmp.root), settings,
            unusedService(), unusedService(),
        )
        val chat = Conversation(assistantId = assistant.id, messageNodes = emptyList())
        val snapshot = factory.createSnapshot(live, assistant, model, conversation = chat, readOnly = true)
        assertEquals(listOf(bash), snapshot.tools.map { it.name })
        assertEquals(WorkspaceToolMode.FREEHAND, snapshot.bindings.getValue(bash).workspaceIdentity?.mode)
        val route = CompanionRoute(chat, assistant, null, emptyList(), live)
        factory.specialists.withCompanionTools(route, { true }) { assertEquals(listOf(bash), it.map(Tool::name)) }
        assertTrue(factory.createSnapshot(live, assistant, model.copy(abilities = emptyList()),
            conversation = chat, readOnly = true).tools.isEmpty())
        val preset = WorkspaceSubagentPreset(capabilities = SpecialistCapability.entries.toSet())
        assertEquals(setOf(bash), row.specialistTools(preset))
        assertEquals(setOf(bash), row.previewControlledSubagentTools(preset))
        val slice = createWorkspaceToolSnapshot(row, null, loadWorkspace = { row })
        assertEquals(listOf(bash), slice.forSubagent(preset).tools.map(Tool::name))
        assertEquals(listOf(bash), slice.forSubagent(preset, independent = true).tools.map(Tool::name))
        assertTrue(slice.forSubagent(preset, allowWrites = false).tools.isEmpty())
        assertFalse(WorkFiles.allowsRead(slice.tools, row.id, emptySet()))
        val cli = chat.copy(cliSession = ConversationCliSession(CliAgent.AGY))
        val profiles = AgyProfileStore(tmp.root)
        assertFalse(WorkFiles.canRead(
            CompanionRoute(cli, assistant, null, emptyList(), live), "main", null, factory, repo, profiles, AgyGuardConfigStore(),
        ))
        assertEquals(listOf("run_command"), profiles.resolveAllowedBuiltinTools(row, assistant, AgyGuardConfig(), false, true))
        assertTrue(profiles.resolveAllowedBuiltinTools(
            row.copy(toolEnablement = """{"workspace_shell":false}"""), assistant, AgyGuardConfig(), false,
        ).isEmpty())
    }

    @Test
    fun `model vault projection refuses Freehand before publishing a file`() = runBlocking {
        dao.insert(row)
        val vault = unusedService<WorkVault>()
        WorkVault::class.java.getDeclaredField("workspaces").apply { isAccessible = true }.set(vault, repo)
        val transfer = VaultTransfer(vault)
        val version = VaultVersion("v", 1, 0, "hash", emptyList(), "test")
        val entry = VaultEntry("e", null, "report.md", false, 1, 2, versions = listOf(version))
        val refusal = runCatching {
            transfer.projectModel(row.id, entry.name, entry, version) { error("Freehand reached file publication") }
        }
        assertTrue(refusal.exceptionOrNull() is IllegalArgumentException)
    }
}

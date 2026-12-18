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
    fun `all twelve directed transitions preserve stored settings and restore their effects`() = runBlocking {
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
                    assertFalse(id, saved.hasConflictingModeFlags)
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
    fun `creation keeps runtime choice and starts with no shared mounts and book toggles preserve other modes`() = runBlocking {
        val local = repo.create("Local", WorkspaceMode.FREEHAND, linuxRuntimeIdOverride = WorkspaceRuntimeIds.SHARED)
        assertTrue(local.isSharedRuntime)
        assertFalse(local.exposeUpload || local.exposeSkills || local.exposeToolOutputs)
        val remote = repo.create("SSH", WorkspaceMode.FREEHAND, remoteEnabled = true, linuxRuntimeIdOverride = WorkspaceRuntimeIds.SHARED)
        assertNull(remote.linuxRuntimeId)
        repo.setBookMode(local.id, false)
        assertEquals(WorkspaceMode.FREEHAND, dao.getById(local.id)!!.mode)
        repo.setBookMode(local.id, true)
        val book = dao.getById(local.id)!!
        assertTrue(book.bookMode)
        assertFalse(book.harnessMinimal || book.freehand)
    }

    @Test
    fun `corrupt mode bits disable all tools until explicit repair and invalid writes never publish`() = runBlocking {
        for ((index, bad) in listOf(
            row.copy(bookMode = true), row.copy(harnessMinimal = true), row.copy(bookMode = true, harnessMinimal = true),
            row.copy(freehand = false, bookMode = true, harnessMinimal = true),
        ).withIndex()) {
            val corrupt = bad.copy(id = "bad$index")
            assertTrue(corrupt.hasConflictingModeFlags)
            assertEquals(if (bad.harnessMinimal) WorkspaceMode.HARNESS_MINIMAL else WorkspaceMode.BOOK, corrupt.mode)
            assertTrue(corrupt.exposedMountTargets().isEmpty())
            assertTrue(enabledWorkspaceToolIds(corrupt).isEmpty())
            val slice = createWorkspaceToolSnapshot(corrupt, null, loadWorkspace = { corrupt })
            assertTrue(slice.tools.isEmpty() && slice.codemodeNestedTools.isEmpty())
            dao.insert(corrupt)
            repo.setMode(corrupt.id, WorkspaceMode.FREEHAND)
            val repaired = dao.getById(corrupt.id)!!
            assertFalse(repaired.hasConflictingModeFlags)
            assertEquals(setOf(bash), declaredWorkspaceToolIds(repaired))
            val epochs = repo.runtimeGate.currentEpochs(corrupt.id)
            val refused = runCatching { repo.applyConfigPatch(corrupt.id) { it.copy(bookMode = true, name = "partial") } }
            assertEquals("Conflicting workspace mode flags", refused.exceptionOrNull()?.message)
            val refusedDao = runCatching { dao.updateInTransaction(corrupt.id) { it.copy(harnessMinimal = true) } }
            assertEquals("Conflicting workspace mode flags", refusedDao.exceptionOrNull()?.message)
            assertEquals(repaired, dao.getById(corrupt.id))
            assertEquals(epochs, repo.runtimeGate.currentEpochs(corrupt.id))
        }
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
        repo.setMode(row.id, WorkspaceMode.HARNESS_MINIMAL)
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
        assertTrue(slice.wirePolicy.forbiddenWireNames.containsAll(listOf(shell, "subagent", "str_replace_editor", "codemode")))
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
        val minimal = row.withMode(WorkspaceMode.HARNESS_MINIMAL).copy(codemodeMode = "off")
        Tool(name = bash, description = "", execute = { emptyList() }).withWorkspaceExecutionGuard(
            workspaceToolIdentity(minimal, bash), { minimal }, runner, WorkspaceToolCaller.PARENT,
        ).execute(JsonNull)
        assertEquals(listOf(true, false), admissions)
    }

    @Test
    fun `disabled command names and aliases cannot reopen Bash and child snapshots forbid it`() {
        val overrides = mapOf(bash to ToolOverride("run"), shell to ToolOverride("legacy_command"))
        for (name in listOf(bash, "run", shell, "legacy_command")) {
            val slice = createWorkspaceToolSnapshot(
                row, null, loadWorkspace = { row }, overrides = overrides, disabledTools = setOf(name),
            )
            assertTrue(name, slice.tools.isEmpty())
            assertTrue(name, slice.wirePolicy.forbiddenWireNames.containsAll(listOf(bash, "run")))
        }
        val child = createWorkspaceToolSnapshot(
            row, null, loadWorkspace = { row }, overrides = overrides, caller = WorkspaceToolCaller.SUBAGENT_CHILD,
        )
        assertTrue(child.tools.isEmpty())
        assertTrue(child.wirePolicy.forbiddenWireNames.containsAll(listOf(bash, "run")))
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
        val minimal = row.withMode(WorkspaceMode.HARNESS_MINIMAL).copy(codemodeMode = "off")
        val current = workspaceToolIdentity(row, bash)
        val old = workspaceToolIdentity(minimal, bash)
        val judge = buildWorkspacePendingToolJudge(row, overrides)
        val valid = pending(current, alias)
        assertEquals(WorkspacePendingToolStatus.READY, judge.resolve(valid, "m").status)
        assertEquals("CODEMODE_DISABLED", judge.resolve(pending(null, "codemode"), "m").reason)
        assertEquals("LEGACY_UNBOUND_IN_FREEHAND", judge.resolve(pending(null, alias), "m").reason)
        assertEquals("LEGACY_UNBOUND_IN_FREEHAND", judge.resolve(pending(null), "m").reason)
        for (bad in listOf(old, current.copy(workspaceId = "other"), current.copy(implementationId = bash))) {
            assertEquals(WorkspacePendingToolStatus.UNAVAILABLE, judge.resolve(pending(bad, alias), "m").status)
        }
        assertEquals(WorkspacePendingToolStatus.UNAVAILABLE, buildWorkspacePendingToolJudge(minimal, overrides)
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
    fun `main API gets Bash while steward specialists and CLI file readers receive no file access`() = runBlocking {
        dao.insert(row)
        val assistant = Assistant(
            workspaceId = Uuid.parse(row.id), enableMemory = false, enableWebSearch = false,
            collaboration = CollaborationConfig(mode = CollaborationMode.TRINE),
        )
        settings.update { it.copy(assistants = it.assistants + assistant) }
        val live = withTimeout(5_000) { settings.settingsFlow.first { value -> value.assistants.any { it.id == assistant.id } } }
        val factory = ChatToolFactory(
            unusedService(), unusedService(), unusedService(), unusedService(),
            SkillManager(tmp.root, { tmp.root }, {}), repo, FakeContext(tmp.root), settings,
            unusedService(), unusedService(), unusedService(),
        )
        val chat = Conversation(assistantId = assistant.id, messageNodes = emptyList())
        val snapshot = factory.createSnapshot(live, assistant, testChatModel(), conversation = chat, readOnly = true)
        assertEquals(listOf(bash), snapshot.tools.map { it.name })
        assertEquals(WorkspaceToolMode.FREEHAND, snapshot.bindings.getValue(bash).workspaceIdentity?.mode)
        val route = CompanionRoute(chat, assistant, null, emptyList(), live)
        factory.specialists.withCompanionTools(route, { true }) { assertTrue(it.isEmpty()) }
        val preset = WorkspaceSubagentPreset(capabilities = SpecialistCapability.entries.toSet())
        assertTrue(row.specialistTools(preset, true)!!.isEmpty())
        assertNull(row.previewControlledSubagentTools(preset, true))
        val slice = createWorkspaceToolSnapshot(row, null, loadWorkspace = { row })
        assertTrue(slice.forSubagent(preset).tools.isEmpty())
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

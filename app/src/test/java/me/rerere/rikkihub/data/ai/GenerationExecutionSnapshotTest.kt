package me.rerere.rikkihub.data.ai

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolConcurrency
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.WorkspaceToolIdentity
import me.rerere.ai.ui.WorkspaceToolMode
import me.rerere.rikkihub.data.ai.mcp.LiveMcpToolPolicy
import me.rerere.rikkihub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkihub.data.ai.mcp.McpServerConfig
import me.rerere.rikkihub.data.ai.mcp.McpTool
import me.rerere.rikkihub.data.ai.mcp.byWireName
import me.rerere.rikkihub.data.ai.mcp.isOfferedMcpToolsSnapshotCurrent
import me.rerere.rikkihub.data.ai.mcp.offeredMcpTools
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.ChatToolSnapshot
import me.rerere.rikkihub.data.ai.tools.ToolCategory
import me.rerere.rikkihub.data.ai.tools.ToolReuseTarget
import me.rerere.rikkihub.data.board.BoardKind
import me.rerere.rikkihub.data.board.InMemoryBoardDAO
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.BoardConversationBindingEntity
import me.rerere.rikkihub.data.db.entity.BoardEntity
import me.rerere.rikkihub.data.db.entity.SubagentPresetLibraryEntity
import me.rerere.rikkihub.data.files.SkillManager
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.effectiveWorkspaceBindingId
import me.rerere.rikkihub.data.model.effectiveWorkspaceIds
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.SubagentPresetLibraryStore
import me.rerere.rikkihub.data.repository.SubagentPresetRepository
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceChangeSpec
import me.rerere.rikkihub.data.workspace.WorkspaceEpochs
import me.rerere.rikkihub.data.workspace.WorkspaceRequestCapabilities
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import me.rerere.rikkihub.service.ContextPolicy
import me.rerere.rikkihub.service.GateWorkspaceStamp
import me.rerere.rikkihub.service.buildExecutionReuseValidator
import me.rerere.rikkihub.service.isSkillIndependentReusableToolTarget
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

class GenerationExecutionSnapshotTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val conversationId = Uuid.random()

    private fun multiToolAttempt(count: Int, toolName: String, inputJson: String = "{}"): ScriptedAttempt =
        ScriptedAttempt(
            buildList {
                for (i in 0 until count) {
                    add(StreamChunk.ToolCallStart(id = "c$i", toolName = toolName))
                    add(StreamChunk.ToolCallDelta(id = "c$i", inputDelta = inputJson))
                    add(StreamChunk.ToolCallEnd(id = "c$i"))
                }
                add(StreamChunk.Finish("tool_calls"))
            },
        )

    private fun workspaceTool(
        name: String,
        stableId: String = BuiltinToolIds.WORKSPACE_READ_FILE,
        parallel: Boolean = true,
        body: suspend (JsonElement) -> List<UIMessagePart> = { listOf(UIMessagePart.Text("""{"ok":true}""")) },
    ) = Tool(
        name = name,
        description = "workspace tool $name",
        parameters = { null },
        workspaceIdentity = WorkspaceToolIdentity(
            workspaceId = "ws-1",
            stableId = stableId,
            implementationId = stableId,
            mode = WorkspaceToolMode.NORMAL,
            viewFingerprint = "root:files:mode:normal",
        ),
        concurrency = if (parallel) ToolConcurrency.Parallel else ToolConcurrency.Exclusive,
        execute = body,
    )

    private fun plainTool(
        name: String,
        body: suspend (JsonElement) -> List<UIMessagePart> = { listOf(UIMessagePart.Text("""{"ok":true}""")) },
    ) = Tool(
        name = name,
        description = "tool $name",
        parameters = { null },
        concurrency = ToolConcurrency.Parallel,
        execute = body,
    )

    private fun reusableSnapshot(
        vararg tools: Tool,
        categories: Map<String, ToolCategory> = tools.associate { it.name to ToolCategory.WORKSPACE },
        caps: WorkspaceRequestCapabilities? = null,
        isCurrent: () -> Boolean = { true },
        validateReuse: suspend (ToolReuseTarget) -> Boolean = { target ->
            target is ToolReuseTarget.Execute || target is ToolReuseTarget.Readback
        },
    ): ChatToolSnapshot = ChatToolSnapshot(
        tools = tools.toList(),
        bindings = tools.associateBy { it.name },
        toolCategories = categories,
        workspaceCapabilities = caps,
        isCurrent = isCurrent,
        validateReuse = validateReuse,
    )

    private fun buildLoop(attempts: List<ScriptedAttempt>): Pair<GenerationLoop, File> {
        val dir = tempFolder.newFolder()
        val provider = ScriptedProvider(ArrayDeque(attempts))
        val loop = GenerationLoop(
            context = FakeContext(dir),
            providerManager = ProviderManager(OkHttpClient(), dir, dir).apply {
                registerProvider("openai", provider)
            },
            json = JsonInstant,
        ).apply {
            statusStrings = StatusStringResolver { resId, args ->
                "status:$resId" + if (args.isNotEmpty()) ":" + args.joinToString(",") else ""
            }
        }
        return loop to dir
    }

    @Test
    fun `reusable workspace tools reduce step snapshot assemblies to 2 for K=1 K=5 and K=10`() = runBlocking {
        for (k in listOf(1, 5, 10)) {
            val assemblies = AtomicInteger(0)
            val executions = AtomicInteger(0)
            val reader = workspaceTool("workspace_read_file", BuiltinToolIds.WORKSPACE_READ_FILE) {
                executions.incrementAndGet()
                listOf(UIMessagePart.Text("""{"content":"ok"}"""))
            }
            val model = testChatModel()
            val settings = testSettings(model).copy(
                toolExecution = testSettings(model).toolExecution.copy(maxParallel = 4),
            )
            val (loop, _) = buildLoop(listOf(multiToolAttempt(k, "workspace_read_file")))
            val chunks = loop.generateTextObserved(
                settings = settings,
                model = model,
                messages = listOf(UIMessage.user("read $k files")),
                assistant = testAssistant(),
                tools = emptyList(),
                maxSteps = 1,
                conversationId = conversationId,
                toolSnapshotProvider = {
                    assemblies.incrementAndGet()
                    reusableSnapshot(reader)
                },
            ).toList()

            assertEquals("all K=$k tool calls must execute", k, executions.get())
            assertEquals("stable reusable step for K=$k must assemble only twice (Request + Approval)", 2, assemblies.get())
            assertTrue(chunks.filterIsInstance<GenerationChunk.Messages>().isNotEmpty())
        }
    }

    @Test
    fun `provider without validateReuse retains per call snapshot refresh`() = runBlocking {
        val assemblies = AtomicInteger(0)
        val reader = workspaceTool("workspace_read_file", BuiltinToolIds.WORKSPACE_READ_FILE)
        val model = testChatModel()
        val settings = testSettings(model)
        val (loop, _) = buildLoop(listOf(multiToolAttempt(3, "workspace_read_file")))
        loop.generateTextObserved(
            settings = settings,
            model = model,
            messages = listOf(UIMessage.user("hi")),
            assistant = testAssistant(),
            tools = emptyList(),
            maxSteps = 1,
            conversationId = conversationId,
            toolSnapshotProvider = {
                assemblies.incrementAndGet()
                // validateReuse = null (default) -> must refresh per call.
                ChatToolSnapshot(
                    tools = listOf(reader),
                    bindings = mapOf(reader.name to reader),
                    toolCategories = mapOf(reader.name to ToolCategory.WORKSPACE),
                )
            },
        ).toList()
        // 1 Request + 1 Approval + 3 Execute = 5 assemblies (non-truncated skips outputSnapshot).
        assertEquals(5, assemblies.get())
    }

    @Test
    fun `concurrent K=10 readers hitting single invalidation coalesce into one rebuild`() = runBlocking {
        val assemblies = AtomicInteger(0)
        val executions = AtomicInteger(0)
        val rebuildEntered = CompletableDeferred<Unit>()
        val releaseRebuild = CompletableDeferred<Unit>()
        val staleGen1 = AtomicBoolean(false)

        val reader = workspaceTool("workspace_read_file", BuiltinToolIds.WORKSPACE_READ_FILE) {
            executions.incrementAndGet()
            listOf(UIMessagePart.Text("""{"ok":true}"""))
        }
        val model = testChatModel()
        val settings = testSettings(model).copy(
            toolExecution = testSettings(model).toolExecution.copy(maxParallel = 10),
        )
        val (loop, _) = buildLoop(listOf(multiToolAttempt(10, "workspace_read_file")))
        val runJob = async {
            loop.generateTextObserved(
                settings = settings,
                model = model,
                messages = listOf(UIMessage.user("read 10")),
                assistant = testAssistant(),
                tools = emptyList(),
                maxSteps = 1,
                conversationId = conversationId,
                toolSnapshotProvider = {
                    val call = assemblies.incrementAndGet()
                    when (call) {
                        1 -> reusableSnapshot(reader) // Request
                        2 -> {
                            // Approval seeds gen1, then invalidate before parallel Execute starts.
                            staleGen1.set(true)
                            reusableSnapshot(reader, validateReuse = { !staleGen1.get() })
                        }
                        3 -> {
                            // Single-flight winner rebuild.
                            rebuildEntered.complete(Unit)
                            releaseRebuild.await()
                            reusableSnapshot(reader, validateReuse = { true })
                        }
                        else -> reusableSnapshot(reader, validateReuse = { true })
                    }
                },
            ).toList()
        }
        rebuildEntered.await()
        releaseRebuild.complete(Unit)
        runJob.await()

        assertEquals(10, executions.get())
        // 1 Request + 1 Approval + exactly 1 single-flight rebuild shared by all 10 parallel readers = 3.
        assertEquals("K=10 concurrent invalidation must trigger exactly 1 single-flight rebuild", 3, assemblies.get())
    }

    @Test
    fun `outputSnapshot refresh failure refuses executionSnapshot fallback for disk save and readback hint`() = runBlocking {
        val bigOutput = "Z".repeat(40 * 1024)
        val shellTool = workspaceTool("workspace_shell", BuiltinToolIds.WORKSPACE_SHELL, parallel = false) {
            listOf(UIMessagePart.Text(bigOutput))
        }
        val capsWithReadback = WorkspaceRequestCapabilities(
            workspaceId = "ws-1",
            workspaceName = "ws",
            availableToolNames = mapOf(BuiltinToolIds.WORKSPACE_SHELL to "workspace_shell"),
            exposedTargets = setOf("/tool_outputs"),
            policyEpoch = 0L,
        )
        val calls = AtomicInteger(0)
        val model = testChatModel()
        val settings = testSettings(model)
        val (loop, filesDir) = buildLoop(listOf(toolStepScript("c1", "workspace_shell", "{}")))
        val chunks = loop.generateTextObserved(
            settings = settings,
            model = model,
            messages = listOf(UIMessage.user("run big command")),
            assistant = testAssistant(),
            tools = emptyList(),
            maxSteps = 1,
            conversationId = conversationId,
            toolSnapshotProvider = {
                val n = calls.incrementAndGet()
                // Request (1), Approval (2), Execute (3) succeed; Readback outputSnapshot (4) fails!
                if (n <= 3) {
                    ChatToolSnapshot(
                        tools = listOf(shellTool),
                        bindings = mapOf(shellTool.name to shellTool),
                        toolCategories = mapOf(shellTool.name to ToolCategory.WORKSPACE),
                        workspaceCapabilities = capsWithReadback,
                    )
                } else {
                    error("output snapshot refresh unavailable")
                }
            },
        ).toList()

        val toolPart = chunks.filterIsInstance<GenerationChunk.Messages>().last().messages.last().getTools().single()
        val outputText = toolPart.output.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue("output must be truncated to preview", outputText.contains("Tool output truncated"))
        assertTrue("output must explicitly indicate not saved", outputText.contains("not saved"))
        assertFalse("must NOT emit readback file path when outputSnapshot refresh failed", outputText.contains("/tool_outputs/"))
        val outDir = File(filesDir, "tool_outputs")
        assertTrue("must NOT persist full output to disk on refresh failure", !outDir.exists() || outDir.listFiles().isNullOrEmpty())
    }

    @Test
    fun `non truncated output skips outputSnapshot rebuild`() = runBlocking {
        val calls = AtomicInteger(0)
        val reader = workspaceTool("workspace_read_file", BuiltinToolIds.WORKSPACE_READ_FILE) {
            listOf(UIMessagePart.Text("small result"))
        }
        val model = testChatModel()
        val settings = testSettings(model)
        val (loop, _) = buildLoop(listOf(toolStepScript("c1", "workspace_read_file", "{}")))
        loop.generateTextObserved(
            settings = settings,
            model = model,
            messages = listOf(UIMessage.user("hi")),
            assistant = testAssistant(),
            tools = emptyList(),
            maxSteps = 1,
            conversationId = conversationId,
            toolSnapshotProvider = {
                calls.incrementAndGet()
                ChatToolSnapshot(
                    tools = listOf(reader),
                    bindings = mapOf(reader.name to reader),
                    toolCategories = mapOf(reader.name to ToolCategory.WORKSPACE),
                )
            },
        ).toList()
        // Request (1) + Approval (2) + Execute (3); outputSnapshot skipped because output <= 32 KiB.
        assertEquals(3, calls.get())
    }

    @Test
    fun `boardSteward null path invalidates reuse when ContextJournal policy changes`() = runBlocking {
        val model = testChatModel()
        val assistant = testAssistant()
        val settings = testSettings(model).copy(
            assistants = listOf(assistant),
            readEpoch = 1L,
            readRevision = 10L,
            init = false,
        )
        val conv = Conversation(
            id = conversationId,
            assistantId = assistant.id,
            messageNodes = emptyList(),
        )
        val reader = workspaceTool("workspace_read_file", BuiltinToolIds.WORKSPACE_READ_FILE)
        val gate = WorkspaceRuntimeGate()
        val wsId = Uuid.random()
        val wsIdStr = wsId.toString()
        var currentPolicy = ContextPolicy()

        val baseSnapshot = ChatToolSnapshot(
            tools = listOf(reader),
            bindings = mapOf(reader.name to reader),
            toolCategories = mapOf(reader.name to ToolCategory.WORKSPACE),
            isCurrent = { currentPolicy == ContextPolicy() },
        )
        val validator = buildExecutionReuseValidator(
            candidate = baseSnapshot,
            capturedSettings = settings,
            capturedConversation = conv,
            workspaceIds = conv.effectiveWorkspaceIds(settings),
            capturedWorkspaceBindingId = conv.effectiveWorkspaceBindingId(settings),
            capturedPolicy = ContextPolicy(),
            capturedActivationSession = gate.activationSession,
            capturedGateStates = listOf(GateWorkspaceStamp(wsIdStr, gate.currentEpochs(wsIdStr), blocked = false)),
            capturedHasProjectMember = false,
            capturedVaultStamp = "",
            capturedLibraryStamp = null,
            capturedBoardStamp = null,
            capturedBranchNodes = null,
            readSettings = { settings },
            readConversation = { conv },
            readPolicy = { currentPolicy },
            readActivationSession = { gate.activationSession },
            readGateState = { id -> gate.snapshot(id).let { it.epochs to (it.closed || it.sealed || it.quarantined) } },
            readHasProjectMember = { false },
            readVaultStamp = { "" },
            readLibraryStamp = { null },
            readBoardStamp = null, // boardSteward == null early-return path
            readBranchNodes = null,
        )
        assertNotNull(validator)
        val target = ToolReuseTarget.Execute(
            wireName = reader.name,
            stableId = BuiltinToolIds.WORKSPACE_READ_FILE,
            category = ToolCategory.WORKSPACE,
        )
        assertTrue(validator!!(target))

        // Mutating ContextJournal policy on the boardSteward == null path MUST immediately invalidate reuse.
        currentPolicy = ContextPolicy(disabledTools = setOf("workspace_read_file"))
        assertFalse(validator(target))

        // Reset policy and verify RuntimeGate policy epoch bump also invalidates reuse.
        currentPolicy = ContextPolicy()
        assertTrue(validator(target))
        gate.publishAndCancel(wsIdStr, WorkspaceChangeSpec.toolPolicy(setOf(BuiltinToolIds.WORKSPACE_READ_FILE))) {}
        assertFalse(validator(target))
    }

    @Test
    fun `skill safety whitelist excludes use_skill codemode subagent specialist creator and qubagu tools`() {
        val readTool = workspaceTool("workspace_read_file", BuiltinToolIds.WORKSPACE_READ_FILE)
        val shellTool = workspaceTool("workspace_shell", BuiltinToolIds.WORKSPACE_SHELL)
        val subagentTool = workspaceTool("subagent", BuiltinToolIds.SUBAGENT)
        val codemodeTool = workspaceTool("codemode", BuiltinToolIds.CODEMODE)
        val useSkillTool = plainTool(BuiltinToolIds.USE_SKILL)
        val qubaguTool = plainTool(BuiltinToolIds.QUBAGU_RULES_READ)
        val creatorTool = plainTool(BuiltinToolIds.CREATOR_LIST_OBJECTS)
        val specialistTool = plainTool(BuiltinToolIds.INVOKE_SPECIALIST)
        val dispatchTool = plainTool(BuiltinToolIds.DISPATCH_SPECIALIST)
        val companionTool = plainTool(BuiltinToolIds.COMPANION_REQUEST)
        val boardTool = plainTool(BuiltinToolIds.BOARD_REQUEST)
        val projectTool = plainTool("project_board")
        val mcpTool = plainTool("mcp__demo__ping")
        val memoryTool = plainTool(BuiltinToolIds.MEMORY_READ)

        val allTools = listOf(
            readTool, shellTool, subagentTool, codemodeTool, useSkillTool, qubaguTool,
            creatorTool, specialistTool, dispatchTool, companionTool, boardTool, projectTool, mcpTool, memoryTool,
        )
        val snapshot = ChatToolSnapshot(
            tools = allTools,
            bindings = allTools.associateBy { it.name },
            toolCategories = mapOf(
                readTool.name to ToolCategory.WORKSPACE,
                shellTool.name to ToolCategory.WORKSPACE,
                subagentTool.name to ToolCategory.WORKSPACE,
                codemodeTool.name to ToolCategory.WORKSPACE,
                useSkillTool.name to ToolCategory.SKILLS,
                qubaguTool.name to ToolCategory.SKILLS,
                creatorTool.name to ToolCategory.SKILLS,
                specialistTool.name to ToolCategory.LOCAL,
                dispatchTool.name to ToolCategory.LOCAL,
                companionTool.name to ToolCategory.LOCAL,
                boardTool.name to ToolCategory.LOCAL,
                projectTool.name to ToolCategory.LOCAL,
                mcpTool.name to ToolCategory.MCP,
                memoryTool.name to ToolCategory.LOCAL,
            ),
            collaborationIdentities = mapOf(
                specialistTool.name to { "spec" },
                projectTool.name to { "proj" },
                mcpTool.name to { "mcp:1" },
                useSkillTool.name to { "skill:1" },
            ),
        )

        // Allowed standalone skill-independent tools.
        assertTrue(isSkillIndependentReusableToolTarget(
            ToolReuseTarget.Execute(readTool.name, BuiltinToolIds.WORKSPACE_READ_FILE, ToolCategory.WORKSPACE),
            snapshot, emptyMap(),
        ))
        assertTrue(isSkillIndependentReusableToolTarget(
            ToolReuseTarget.Readback(shellTool.name, BuiltinToolIds.WORKSPACE_SHELL, ToolCategory.WORKSPACE),
            snapshot, emptyMap(),
        ))
        assertTrue(isSkillIndependentReusableToolTarget(
            ToolReuseTarget.Execute(mcpTool.name, null, ToolCategory.MCP),
            snapshot, emptyMap(),
        ))
        assertTrue(isSkillIndependentReusableToolTarget(
            ToolReuseTarget.Execute(memoryTool.name, BuiltinToolIds.MEMORY_READ, ToolCategory.LOCAL),
            snapshot, emptyMap(),
        ))

        // Strictly excluded stages and tools (must return false -> force factory rebuild).
        assertFalse(isSkillIndependentReusableToolTarget(ToolReuseTarget.Request, snapshot, emptyMap()))
        assertFalse(isSkillIndependentReusableToolTarget(ToolReuseTarget.Approval, snapshot, emptyMap()))
        assertFalse(isSkillIndependentReusableToolTarget(
            ToolReuseTarget.Execute(useSkillTool.name, BuiltinToolIds.USE_SKILL, ToolCategory.SKILLS),
            snapshot, emptyMap(),
        ))
        assertFalse(isSkillIndependentReusableToolTarget(
            ToolReuseTarget.Execute(codemodeTool.name, BuiltinToolIds.CODEMODE, ToolCategory.WORKSPACE),
            snapshot, emptyMap(),
        ))
        assertFalse(isSkillIndependentReusableToolTarget(
            ToolReuseTarget.Execute(subagentTool.name, BuiltinToolIds.SUBAGENT, ToolCategory.WORKSPACE),
            snapshot, emptyMap(),
        ))
        assertFalse(isSkillIndependentReusableToolTarget(
            ToolReuseTarget.Execute(specialistTool.name, BuiltinToolIds.INVOKE_SPECIALIST, ToolCategory.LOCAL),
            snapshot, emptyMap(),
        ))
        assertFalse(isSkillIndependentReusableToolTarget(
            ToolReuseTarget.Execute(dispatchTool.name, BuiltinToolIds.DISPATCH_SPECIALIST, ToolCategory.LOCAL),
            snapshot, emptyMap(),
        ))
        assertFalse(isSkillIndependentReusableToolTarget(
            ToolReuseTarget.Execute(companionTool.name, BuiltinToolIds.COMPANION_REQUEST, ToolCategory.LOCAL),
            snapshot, emptyMap(),
        ))
        assertFalse(isSkillIndependentReusableToolTarget(
            ToolReuseTarget.Execute(boardTool.name, BuiltinToolIds.BOARD_REQUEST, ToolCategory.LOCAL),
            snapshot, emptyMap(),
        ))
        assertFalse(isSkillIndependentReusableToolTarget(
            ToolReuseTarget.Execute(creatorTool.name, BuiltinToolIds.CREATOR_LIST_OBJECTS, ToolCategory.SKILLS),
            snapshot, emptyMap(),
        ))
        assertFalse(isSkillIndependentReusableToolTarget(
            ToolReuseTarget.Execute(qubaguTool.name, BuiltinToolIds.QUBAGU_RULES_READ, ToolCategory.SKILLS),
            snapshot, emptyMap(),
        ))
        assertFalse(isSkillIndependentReusableToolTarget(
            ToolReuseTarget.Execute(projectTool.name, null, ToolCategory.LOCAL),
            snapshot, emptyMap(),
        ))
        assertFalse(isSkillIndependentReusableToolTarget(
            ToolReuseTarget.Execute("unknown_hallucinated_tool", null, null),
            snapshot, emptyMap(),
        ))
    }

    @Test
    fun `subagent preset library revision change immediately invalidates reuse stamp`() = runBlocking {
        val state = MutableStateFlow<SubagentPresetLibraryEntity?>(
            SubagentPresetLibraryEntity(id = 1, presets = "[]", revision = 1L, builtinsVersion = 1),
        )
        val mutex = Mutex()
        val store = object : SubagentPresetLibraryStore {
            override fun observe(): Flow<SubagentPresetLibraryEntity?> = state
            override suspend fun read(): SubagentPresetLibraryEntity? = mutex.withLock { state.value }
            override suspend fun initialize(entity: SubagentPresetLibraryEntity) {
                mutex.withLock { if (state.value == null) state.value = entity }
            }
            override suspend fun compareAndSet(next: SubagentPresetLibraryEntity, expectedRevision: Long): Boolean =
                mutex.withLock {
                    if (state.value?.revision != expectedRevision) return@withLock false
                    state.value = next
                    true
                }
            override suspend fun <T> transaction(block: suspend () -> T): T = block()
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dir = tempFolder.newFolder()
            val settingsStore = SettingsStore.forTesting(
                PreferenceDataStoreFactory.create(scope = scope) { File(dir, "s.preferences_pb") },
                MutationRuntime(File(dir, "mut"), File(dir, "restore.marker")),
                scope,
            )
            val dao = Proxy.newProxyInstance(
                WorkspaceDAO::class.java.classLoader,
                arrayOf(WorkspaceDAO::class.java),
            ) { _, method, _ ->
                if (method.name == "getAll") emptyList<Any>() else null
            } as WorkspaceDAO
            val manager = WorkspaceManager(File(dir, "ws"))
            val wsRepo = WorkspaceRepository(
                dao,
                LocalWorkspaceBackend(manager, RootfsInstaller(manager), File(dir, "native"), null),
                settingsStore,
            )
            val repo = SubagentPresetRepository(store, wsRepo)

            val before = repo.libraryStamp()
            assertTrue(before.present)
            assertEquals(1L, before.revision)
            assertEquals(1, before.builtinsVersion)

            val model = testChatModel()
            val assistant = testAssistant()
            val publishedSettings = testSettings(model).copy(
                assistants = listOf(assistant),
                readEpoch = 2L,
                readRevision = 5L,
                init = false,
            )
            val conv = Conversation(id = conversationId, assistantId = assistant.id, messageNodes = emptyList())
            val reader = workspaceTool("workspace_read_file", BuiltinToolIds.WORKSPACE_READ_FILE)
            val snapshot = ChatToolSnapshot(
                tools = listOf(reader),
                bindings = mapOf(reader.name to reader),
                toolCategories = mapOf(reader.name to ToolCategory.WORKSPACE),
            )
            val validator = buildExecutionReuseValidator(
                candidate = snapshot,
                capturedSettings = publishedSettings,
                capturedConversation = conv,
                workspaceIds = conv.effectiveWorkspaceIds(publishedSettings),
                capturedWorkspaceBindingId = conv.effectiveWorkspaceBindingId(publishedSettings),
                capturedPolicy = ContextPolicy(),
                capturedActivationSession = "s1",
                capturedGateStates = emptyList(),
                capturedHasProjectMember = false,
                capturedVaultStamp = null,
                capturedLibraryStamp = before,
                capturedBoardStamp = null,
                capturedBranchNodes = null,
                readSettings = { publishedSettings },
                readConversation = { conv },
                readPolicy = { ContextPolicy() },
                readActivationSession = { "s1" },
                readGateState = { WorkspaceEpochs() to false },
                readHasProjectMember = { false },
                readVaultStamp = { null },
                readLibraryStamp = { repo.libraryStamp() },
                readBoardStamp = null,
                readBranchNodes = null,
            )!!
            val target = ToolReuseTarget.Execute(reader.name, BuiltinToolIds.WORKSPACE_READ_FILE, ToolCategory.WORKSPACE)
            assertTrue(validator(target))

            // Simulate direct DB CAS commit advancing subagent_preset_library.revision without waiting for Flow.
            state.value = state.value!!.copy(revision = 2L)
            val after = repo.libraryStamp()
            assertNotEquals(before, after)
            assertEquals(2L, after.revision)
            assertFalse("subagent_preset_library revision bump must immediately invalidate reuse", validator(target))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `board repository toolStamp detects lock head and settings changes immediately`() = runBlocking {
        val dao = InMemoryBoardDAO()
        val repo = BoardRepository(dao, tempFolder.newFolder("boards"))
        val chatId = conversationId.toString()
        val assistantId = Uuid.random().toString()

        val initial = repo.toolStamp(chatId, assistantId)
        assertNull(initial.effectiveBoardId)

        val board = BoardEntity(
            id = "b-1",
            name = "Board 1",
            kind = BoardKind.CONVERSATION.name,
            ownerConversationId = chatId,
            headRevisionId = "rev-1",
            settings = """{"mainAware":true}""",
            locked = false,
            createdAt = 100L,
            updatedAt = 100L,
        )
        dao.insertBoard(board)
        dao.upsertConversationBinding(BoardConversationBindingEntity(chatId, board.id))
        val bound = repo.toolStamp(chatId, assistantId)
        assertEquals("b-1", bound.effectiveBoardId)
        assertFalse(bound.locked)
        assertEquals("rev-1", bound.headRevisionId)
        assertNotEquals(initial, bound)

        // Lock board (mainAware unchanged!): toolStamp MUST change.
        dao.upsertBoard(board.copy(locked = true, updatedAt = 101L))
        val locked = repo.toolStamp(chatId, assistantId)
        assertTrue(locked.locked)
        assertNotEquals(bound, locked)

        // Advance headRevisionId: toolStamp MUST change.
        dao.setHead(board.id, "rev-2", 102L)
        val movedHead = repo.toolStamp(chatId, assistantId)
        assertEquals("rev-2", movedHead.headRevisionId)
        assertNotEquals(locked, movedHead)
    }

    @Test
    fun `skill manager catalogSnapshot scans once preserves digests and readOnly has zero side effects`() = runBlocking {
        // 1. readOnly = true creates zero directories and never invokes ensureBuiltins.
        val emptyRoot = tempFolder.newFolder("skills-ro")
        var builtinsCalls = 0
        val roManager = SkillManager(
            filesRoot = emptyRoot,
            ensureBuiltins = { builtinsCalls++; File(emptyRoot, "builtin_skills") },
            pruneEnabled = {},
        )
        val roSnap = roManager.catalogSnapshot(readOnly = true, enabled = setOf("demo"))
        assertTrue(roSnap.skills.isEmpty())
        assertTrue(roSnap.enabledSkills.isEmpty())
        assertTrue(roSnap.fileDigests.isEmpty())
        assertEquals(0, builtinsCalls)
        assertTrue(emptyRoot.listFiles().orEmpty().isEmpty())

        // 2. Non-empty skill dir returns exact metadata and file SHA-256 digests in one snapshot.
        val root = tempFolder.newFolder("skills-rw")
        val demoDir = File(root, "skills/demo").apply { mkdirs() }
        File(demoDir, "SKILL.md").writeText("---\nname: demo\ndescription: demo skill\n---\nHello body")
        File(demoDir, "extra.md").writeText("extra file")
        val manager = SkillManager(
            filesRoot = root,
            ensureBuiltins = { File(root, "builtin_skills").apply { mkdirs() } },
            pruneEnabled = {},
        )
        val snap = manager.catalogSnapshot(readOnly = false, enabled = setOf("demo"))
        assertEquals(listOf("demo"), snap.skills.map { it.name })
        assertEquals(listOf("demo"), snap.enabledSkills.map { it.name })
        val digests = snap.fileDigests["demo"]
        assertNotNull(digests)
        assertEquals(setOf("SKILL.md", "extra.md"), digests!!.keys)
        assertEquals(64, digests["SKILL.md"]!!.length)
        assertEquals(64, digests["extra.md"]!!.length)
    }

    @Test
    fun `mcp manager hoists wire regex and checks settings reference in O(1)`() {
        // 1. byWireName sanitizes invalid characters and disambiguates collisions.
        val s1 = Uuid.random()
        val s2 = Uuid.random()
        val policies = listOf(
            LiveMcpToolPolicy(s1, "my server!", McpTool(name = "read.file"), needsApproval = false, authorization = "1/0/0"),
            LiveMcpToolPolicy(s2, "srv", McpTool(name = "dup"), needsApproval = false, authorization = "1/0/0"),
            LiveMcpToolPolicy(s1, "srv", McpTool(name = "dup"), needsApproval = false, authorization = "1/0/0"),
        )
        val wired = policies.byWireName()
        assertEquals(3, wired.size)
        assertTrue(wired.keys.all { it.matches(Regex("[A-Za-z0-9_-]+")) })

        // 2. isOfferedMcpToolsSnapshotCurrent short-circuits on identical Settings reference and detects change.
        val serverId = Uuid.random()
        val assistant = Assistant(mcpServers = setOf(serverId))
        val server = McpServerConfig.SseTransportServer(
            id = serverId,
            commonOptions = McpCommonOptions(
                enable = true,
                name = "demo",
                tools = listOf(McpTool(enable = true, name = "ping")),
            ),
            url = "http://localhost:9999",
        )
        val capturedSettings = Settings(
            assistants = listOf(assistant),
            mcpServers = listOf(server),
        )
        val capturedEntries = capturedSettings.offeredMcpTools(assistant)
        assertEquals(1, capturedEntries.size)
        assertTrue(isOfferedMcpToolsSnapshotCurrent(capturedSettings, capturedSettings, assistant, capturedEntries))

        // Unrelated setting copy with unchanged MCP offerings remains current.
        val unrelatedCopy = capturedSettings.copy(readRevision = 99L)
        assertTrue(isOfferedMcpToolsSnapshotCurrent(unrelatedCopy, capturedSettings, assistant, capturedEntries))

        // Disabling the server invalidates live tools snapshot.
        val disabledServer = capturedSettings.copy(
            mcpServers = listOf(server.copy(commonOptions = server.commonOptions.copy(enable = false))),
        )
        assertFalse(isOfferedMcpToolsSnapshotCurrent(disabledServer, capturedSettings, assistant, capturedEntries))
    }
}

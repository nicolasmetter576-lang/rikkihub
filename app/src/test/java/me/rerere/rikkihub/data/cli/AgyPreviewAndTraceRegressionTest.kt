package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.data.book.history.BookHistory
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.files.SkillManager
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeCoordinator
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeManager
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.Uuid

class AgyPreviewAndTraceRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `readTranscriptTrace parses real created_at, thinking, and survives large trailing GENERIC line`() {
        val linuxDir = tempFolder.newFolder("linux-real")
        val logFile = File(linuxDir, "root/.gemini/antigravity-cli/brain/sess-real/.system_generated/logs/transcript.jsonl")
        logFile.parentFile?.mkdirs()
        val bigPayload = "X".repeat(300 * 1024)
        logFile.writeText(
            listOf(
                """{"step_index":0,"source":"USER_EXPLICIT","type":"USER_INPUT","status":"DONE","created_at":"2026-12-07T04:51:36Z","content":"Hello real trace"}""",
                """{"step_index":1,"source":"SYSTEM_SDK","type":"SYSTEM_MESSAGE","status":"DONE","created_at":"2026-12-07T04:51:36Z","content":"<SYSTEM_MESSAGE>SessionStart override</SYSTEM_MESSAGE>"}""",
                """{"step_index":2,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","created_at":"2026-12-07T04:51:37Z","model":"gemini-4-neon-xhigh","input_tokens":2108,"cache_read_tokens":6992,"output_tokens":490,"thinking":"Inspecting workspace files","tool_calls":[{"name":"read_file","args":{"Path":"/workspace/a.md"}}]}""",
                """{"step_index":3,"source":"MODEL","type":"GENERIC","status":"DONE","created_at":"2026-12-07T04:51:38Z","content":"$bigPayload"}""",
            ).joinToString("\n") + "\n",
        )

        val trace = AgyProfileStore.readTranscriptTrace(linuxDir, "sess-real")
        assertTrue(trace.available)
        assertTrue("Expected steps to survive a >256KiB trailing GENERIC line", trace.totalSteps >= 2)
        assertEquals("2026-12-07T04:51:36Z", trace.steps.first().timestamp)
        val planner = trace.steps.first { it.type == "PLANNER_RESPONSE" }
        assertTrue("Expected thinking or summary when response is absent", planner.textPreview.contains("Inspecting workspace files"))
    }

    @Test
    fun `readTranscriptTrace rejects dot-dot sessionId and symlinked transcript files`() {
        val linuxDir = tempFolder.newFolder("linux-sec")
        val outside = tempFolder.newFile("secret.jsonl").apply {
            writeText("""{"step_index":0,"type":"USER_INPUT","content":"SECRET_DATA"}""" + "\n")
        }
        val logsDir = File(linuxDir, "root/.gemini/antigravity-cli/brain/sess-link/.system_generated/logs").apply { mkdirs() }
        Files.createSymbolicLink(File(logsDir, "transcript.jsonl").toPath(), outside.toPath())

        val linked = AgyProfileStore.readTranscriptTrace(linuxDir, "sess-link")
        assertFalse("Symlinked transcript.jsonl escaping logs dir must be rejected", linked.available)

        val traversalDir = File(linuxDir, "root/.gemini/antigravity-cli/.system_generated/logs").apply { mkdirs() }
        File(traversalDir, "transcript.jsonl").writeText("""{"type":"USER_INPUT","content":"TRAVERSAL"}""" + "\n")
        val dotDot = AgyProfileStore.readTranscriptTrace(linuxDir, "..")
        assertFalse("Session id '..' must be rejected", dotDot.available)
    }

    @Test
    fun `readTranscriptTrace does not mix token counts across separate PLANNER_RESPONSE steps`() {
        val linuxDir = tempFolder.newFolder("linux-tokens")
        val logFile = File(linuxDir, "root/.gemini/antigravity-cli/brain/sess-tok/.system_generated/logs/transcript.jsonl")
        logFile.parentFile?.mkdirs()
        logFile.writeText(
            listOf(
                """{"step_index":0,"type":"PLANNER_RESPONSE","model":"m1","input_tokens":1000,"cache_read_tokens":800,"output_tokens":50,"content":"step1"}""",
                """{"step_index":1,"type":"PLANNER_RESPONSE","model":"m1","input_tokens":2000,"output_tokens":75,"content":"step2"}""",
            ).joinToString("\n") + "\n",
        )

        val trace = AgyProfileStore.readTranscriptTrace(linuxDir, "sess-tok")
        assertTrue(trace.available)
        assertEquals(2000L, trace.latestInputTokens)
        assertNull("Latest step omitted cache_read_tokens and must not inherit an older step's cache count", trace.latestCacheReadTokens)
        assertEquals(75L, trace.latestOutputTokens)
    }

    @Test
    fun `prepareProfile exposes real workspace agent body when replaceWorkspaceAgentBody is false`() {
        val filesDir = tempFolder.newFolder("ws-files")
        val agentsDir = File(filesDir, ".agents/agents").apply { mkdirs() }
        File(agentsDir, "chief-creator.md").writeText(
            """
            ---
            name: chief-creator
            description: Chief editor
            mainAgent: true
            tools: [read_file]
            ---

            REAL_WORKSPACE_AGENT_BODY_LINE_1
            """.trimIndent(),
        )
        val store = AgyProfileStore(tempFolder.newFolder("profiles"))
        val prepared = store.prepareProfile(
            conversationId = Uuid.random(),
            cliSession = ConversationCliSession(
                agentId = CliAgent.AGY,
                profileMode = AgyProfileMode.WORKSPACE_AGENT,
                workspaceAgentName = "chief-creator",
                replaceWorkspaceAgentBody = false,
            ),
            workspace = null,
            hostFilesDir = filesDir,
            filesScope = null,
            assistant = Assistant(name = "A"),
            guardConfig = AgyGuardConfig(),
            stableSystemPrompt = "RIKKIHUB_PROMPT",
            writeToDisk = false,
        )
        assertTrue(
            "Expected real workspace agent body in preview instead of placeholder, got: ${prepared.preview.systemPromptText}",
            prepared.preview.systemPromptText.contains("REAL_WORKSPACE_AGENT_BODY_LINE_1"),
        )
    }

    @Test
    fun `localLinuxDir respects workspace entity runtime mode even when topology cache is cold or stale`() = runBlocking {
        val filesRoot = tempFolder.newFolder("app-files").canonicalFile
        val cacheDir = tempFolder.newFolder("app-cache").canonicalFile
        val sharedRoot = File(filesRoot, "workspace_runtimes/shared").apply {
            File(this, "bin").mkdirs()
            File(this, "etc").mkdirs()
            File(this, "root").mkdirs()
            File(this, "bin/sh").apply { writeText("#!/bin/sh\n"); setExecutable(true, false) }
        }
        val staleCache = AtomicReference<String?>(null)
        val wm = WorkspaceManager(
            baseDir = File(filesRoot, "workspaces"),
            linuxDirResolver = { root ->
                if (staleCache.get() == WorkspaceRuntimeIds.SHARED) sharedRoot
                else File(File(filesRoot, "workspaces"), "$root/linux")
            },
            isSharedRuntimeResolver = { staleCache.get() == WorkspaceRuntimeIds.SHARED },
            sharedLinuxDirProvider = { sharedRoot },
        )
        val wsShared = WorkspaceEntity(
            id = "ws-shared",
            name = "SharedWS",
            root = "shared-ws",
            linuxRuntimeId = WorkspaceRuntimeIds.SHARED,
            shellStatus = WorkspaceShellStatus.READY.name,
            createdAt = 1L,
            updatedAt = 1L,
        )
        val wsIso = WorkspaceEntity(
            id = "ws-iso",
            name = "IsoWS",
            root = "iso-ws",
            linuxRuntimeId = null,
            shellStatus = WorkspaceShellStatus.READY.name,
            createdAt = 1L,
            updatedAt = 1L,
        )
        val dao = MinimalWorkspaceDao(listOf(wsShared, wsIso))
        val gate = WorkspaceRuntimeGate()
        val coord = WorkspaceRuntimeCoordinator()
        val installer = RootfsInstaller(wm)
        val rtManager = WorkspaceRuntimeManager(
            filesRoot = filesRoot,
            cacheDir = cacheDir,
            workspaceManager = wm,
            installer = installer,
            dao = dao,
            runtimeGate = gate,
            coordinator = coord,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        )
        val repo = WorkspaceRepository(
            dao = dao,
            manager = LocalWorkspaceBackend(wm, installer, File("/tmp"), null),
            settingsStore = detachedSettingsStore(),
            runtimeGate = gate,
            runtimeCoordinator = coord,
            runtimeManagerProvider = { rtManager },
            localWorkspaceManager = wm,
        )

        // Cold cache (null): shared entity must still resolve to sharedLinuxDir
        staleCache.set(null)
        assertEquals(sharedRoot.canonicalFile, repo.localLinuxDir(wsShared.id)?.canonicalFile)

        // Stale cache (SHARED): isolated entity must still resolve to privateLinuxDir
        staleCache.set(WorkspaceRuntimeIds.SHARED)
        assertEquals(wm.privateLinuxDir(wsIso.root).canonicalFile, repo.localLinuxDir(wsIso.id)?.canonicalFile)
    }

    @Test
    fun `readTranscriptTrace handles UTF-8 across 64KiB chunk boundary, half-written line, and all step types`() {
        val linuxDir = tempFolder.newFolder("linux-utf8")
        val logFile = File(linuxDir, "root/.gemini/antigravity-cli/brain/sess-utf8/.system_generated/logs/transcript.jsonl")
        logFile.parentFile?.mkdirs()
        // Construct >70 KiB of multi-byte UTF-8 lines so the 64 KiB backward chunk cuts inside a CJK sequence
        val lines = mutableListOf<String>()
        lines += """{"step_index":0,"source":"SYSTEM_SDK","type":"SYSTEM_MESSAGE","status":"DONE","created_at":"2026-12-07T04:51:30Z","content":"<SYSTEM_MESSAGE>RikkiHub SessionStart override active</SYSTEM_MESSAGE>"}"""
        val cjkChunk = "中文轨迹跨分块测试".repeat(220) // ~6 KB UTF-8 per line
        for (i in 1..12) {
            lines += """{"step_index":$i,"source":"USER_EXPLICIT","type":"USER_INPUT","status":"DONE","created_at":"2026-12-07T04:51:${30 + i}Z","content":"第${i}轮：$cjkChunk"}"""
        }
        lines += """{"step_index":13,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","created_at":"2026-12-07T04:52:00Z","model":"gemini-4-neon","input_tokens":2108,"cache_read_tokens":6992,"output_tokens":490,"thinking":"分析世界书与工作区","tool_calls":[{"name":"read_file","args":{"Path":"/workspace/章节.md"}}],"truncated_fields":["content"]}"""
        lines += """{"step_index":14,"source":"SYSTEM","type":"ERROR_MESSAGE","status":"FAILED","created_at":"2026-12-07T04:52:01Z","error":"rate limit exceeded"}"""
        // Append an incomplete trailing JSON line (simulating concurrent write)
        val raw = lines.joinToString("\n") + "\n" + """{"step_index":15,"type":"USER_INPUT","content":"half-writ"""
        logFile.writeText(raw, Charsets.UTF_8)

        val trace = AgyProfileStore.readTranscriptTrace(linuxDir, "sess-utf8")
        assertTrue(trace.available)
        assertEquals("OK", trace.diagnosticCode)
        assertEquals(76, trace.latestStepTokens?.cacheHitPercent)
        assertEquals("UNCACHED_PLUS_CACHE", trace.latestStepTokens?.accountingMode)
        assertTrue(trace.timeline.any { it.type == "SYSTEM_MESSAGE" && it.isRikkihubSessionStart })
        assertTrue(trace.timeline.any { it.type == "ERROR_MESSAGE" && it.isError && it.contentPreview.contains("rate limit") })
        val planner = trace.timeline.first { it.type == "PLANNER_RESPONSE" }
        assertEquals(13, planner.sourceStepIndex)
        assertTrue(planner.hasTruncatedFields)
        assertEquals("read_file", planner.toolCalls.first().name)
        assertTrue(planner.toolCalls.first().argsSummary.contains("章节.md"))
        // Verify CJK characters were not corrupted across the 64 KiB boundary
        val userEntry = trace.timeline.first { it.sourceStepIndex == 5 }
        assertTrue(userEntry.contentPreview.contains("中文轨迹跨分块测试"))
        assertFalse(userEntry.contentPreview.contains('\uFFFD'))
    }

    @Test
    fun `readTranscriptTrace reports accurate diagnostic codes and honest token accounting`() {
        val linuxDir = tempFolder.newFolder("linux-diag")
        assertEquals("NO_SESSION", AgyProfileStore.readTranscriptTrace(linuxDir, null).diagnosticCode)
        assertEquals("HOST_UNAVAILABLE", AgyProfileStore.readTranscriptTrace(null, "sess-1").diagnosticCode)
        assertEquals("FILE_MISSING", AgyProfileStore.readTranscriptTrace(linuxDir, "sess-missing").diagnosticCode)
        assertEquals("UNSAFE_PATH", AgyProfileStore.readTranscriptTrace(linuxDir, "../escape").diagnosticCode)

        val emptyFile = File(linuxDir, "root/.gemini/antigravity-cli/brain/sess-empty/.system_generated/logs/transcript.jsonl")
        emptyFile.parentFile?.mkdirs()
        emptyFile.writeText("")
        assertEquals("EMPTY_FILE", AgyProfileStore.readTranscriptTrace(linuxDir, "sess-empty").diagnosticCode)

        val nestedUsageFile = File(linuxDir, "root/.gemini/antigravity-cli/brain/sess-nested/.system_generated/logs/transcript.jsonl")
        nestedUsageFile.parentFile?.mkdirs()
        nestedUsageFile.writeText(
            """{"type":"PLANNER_RESPONSE","model":"m","usage":{"inputTokens":1000,"cacheReadTokens":800,"outputTokens":100},"text":"ok"}""" + "\n",
        )
        val nested = AgyProfileStore.readTranscriptTrace(linuxDir, "sess-nested")
        assertTrue(nested.available)
        assertEquals("TOTAL_INCLUSIVE", nested.latestStepTokens?.accountingMode)
        assertEquals(80, nested.latestStepTokens?.cacheHitPercent)
        assertEquals(80, nested.cacheHitPercent)

        val badTokensFile = File(linuxDir, "root/.gemini/antigravity-cli/brain/sess-badtok/.system_generated/logs/transcript.jsonl")
        badTokensFile.parentFile?.mkdirs()
        badTokensFile.writeText(
            """{"step_index":0,"type":"PLANNER_RESPONSE","input_tokens":-1,"cache_read_tokens":500,"content":"bad"}""" + "\n",
        )
        val badTok = AgyProfileStore.readTranscriptTrace(linuxDir, "sess-badtok")
        assertTrue(badTok.available)
        assertEquals("UNKNOWN", badTok.latestStepTokens?.accountingMode)
        assertNull(badTok.latestStepTokens?.cacheHitPercent)
    }

    @Test
    fun `readTranscriptStepDetail loads 0-based step from transcript_full and rejects symlinks`() {
        val linuxDir = tempFolder.newFolder("linux-detail")
        val logsDir = File(linuxDir, "root/.gemini/antigravity-cli/brain/sess-det/.system_generated/logs").apply { mkdirs() }
        File(logsDir, "transcript.jsonl").writeText(
            """{"step_index":0,"type":"USER_INPUT","content":"short"}""" + "\n" +
                """{"step_index":1,"type":"PLANNER_RESPONSE","thinking":"t-short","content":"truncated...","truncated_fields":["content"]}""" + "\n",
        )
        File(logsDir, "transcript_full.jsonl").writeText(
            """{"step_index":0,"type":"USER_INPUT","content":"short"}""" + "\n" +
                """{"step_index":1,"type":"PLANNER_RESPONSE","thinking":"FULL_THINKING_BODY","content":"FULL_CONTENT_UNTRUNCATED"}""" + "\n",
        )

        val detail = AgyProfileStore.readTranscriptStepDetail(linuxDir, "sess-det", 1)
        assertNotNull(detail)
        assertTrue(detail!!.fromFullLog)
        assertEquals("FULL_CONTENT_UNTRUNCATED", detail.content)
        assertEquals("FULL_THINKING_BODY", detail.thinking)
        assertNull(AgyProfileStore.readTranscriptStepDetail(linuxDir, "..", 0))

        // Symlinked transcript_full.jsonl must be rejected
        val outside = tempFolder.newFile("secret-full.jsonl").apply {
            writeText("""{"step_index":0,"type":"USER_INPUT","content":"SECRET"}""" + "\n")
        }
        val linkLogs = File(linuxDir, "root/.gemini/antigravity-cli/brain/sess-det-link/.system_generated/logs").apply { mkdirs() }
        Files.createSymbolicLink(File(linkLogs, "transcript_full.jsonl").toPath(), outside.toPath())
        assertNull(AgyProfileStore.readTranscriptStepDetail(linuxDir, "sess-det-link", 0))
    }

    @Test
    fun `prepareProfile reads scoped workspace agent body without doubling filesScope`() {
        val filesDir = tempFolder.newFolder("ws-scoped-files")
        val scopedAgentsDir = File(filesDir, "sub/dir/.agents/agents").apply { mkdirs() }
        File(scopedAgentsDir, "editor.md").writeText(
            """
            ---
            name: editor
            description: Scoped editor
            mainAgent: true
            tools: [read_file]
            ---

            SCOPED_AGENT_BODY_OK
            """.trimIndent(),
        )
        val store = AgyProfileStore(tempFolder.newFolder("profiles-scoped"))
        val prepared = store.prepareProfile(
            conversationId = Uuid.random(),
            cliSession = ConversationCliSession(
                agentId = CliAgent.AGY,
                profileMode = AgyProfileMode.WORKSPACE_AGENT,
                workspaceAgentName = "editor",
                replaceWorkspaceAgentBody = false,
            ),
            workspace = null,
            hostFilesDir = filesDir,
            filesScope = "sub/dir",
            assistant = Assistant(name = "A"),
            guardConfig = AgyGuardConfig(),
            stableSystemPrompt = "RIKKIHUB_PROMPT",
            writeToDisk = false,
        )
        assertTrue(prepared.preview.systemPromptText.contains("SCOPED_AGENT_BODY_OK"))
        assertTrue(prepared.preview.generatedAgentFrontmatter.contains("name: rikkihub-ws-editor"))
    }

    @Test
    fun `rikkihubAppendixDetailed matches rikkihubAppendix byte-for-byte`() {
        val assistant = Assistant(name = "Writer", enableMemory = true)
        val settings = Settings()
        val legacy = CliPrompts.rikkihubAppendix(
            assistant = assistant,
            settings = settings,
            exposedTargets = setOf("/upload"),
            bridgedToolCheatSheet = "- tool_a: test",
        )
        val (detailed, sections) = CliPrompts.rikkihubAppendixDetailed(
            assistant = assistant,
            settings = settings,
            exposedTargets = setOf("/upload"),
            bridgedToolCheatSheet = "- tool_a: test",
        )
        assertEquals(legacy, detailed)
        assertEquals(CliPrompts.hash(legacy), CliPrompts.hash(detailed))
        assertTrue(sections.isNotEmpty())
    }

    @Test
    fun `peekCliLockNews and listSkillsReadOnly have zero side effects`() = runBlocking {
        // 1. SkillManager.listSkillsReadOnly creates zero directories
        val freshRoot = tempFolder.newFolder("fresh-skills-root")
        var builtinsCalled = false
        val sm = SkillManager(
            filesRoot = freshRoot,
            ensureBuiltins = {
                builtinsCalled = true
                File(freshRoot, "builtin_skills").apply { mkdirs() }
            },
            pruneEnabled = {},
        )
        assertTrue(sm.listSkillsReadOnly().isEmpty())
        assertFalse("listSkillsReadOnly must not invoke ensureBuiltins", builtinsCalled)
        assertTrue("listSkillsReadOnly must not create any directory", freshRoot.listFiles().orEmpty().isEmpty())

        // 2. BookHistory.peekCliLockNews does not consume cliDigests or mark notices delivered
        val bookFiles = File(tempFolder.newFolder("book-ws"), "files").apply { mkdirs() }.canonicalFile
        val chapterFile = File(bookFiles, "ch1.md").apply { writeText("第1段\n\n第2段\n") }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val bh = BookHistory(scope, freeSpace = { Long.MAX_VALUE }) { 1_000_000L }
        bh.setBooks(mapOf("ws1" to bookFiles))
        bh.lockChapter("ws1", "ch1.md", chapterFile.readBytes(), web = false)

        val peek1 = bh.peekCliLockNews("ws1", "conv1", fresh = false)
        val peek2 = bh.peekCliLockNews("ws1", "conv1", fresh = false)
        assertNotNull(peek1)
        assertNotNull("Second peek must still see undelivered lock state", peek2)

        val realSend1 = bh.cliLockNews("ws1", "conv1", fresh = false)
        assertNotNull("Real send after peeks must still receive lock state", realSend1)
        val realSend2 = bh.cliLockNews("ws1", "conv1", fresh = false)
        assertNull("Second real send with unchanged lock state should be deduplicated", realSend2)
    }

    private fun detachedSettingsStore(): SettingsStore {
        val field = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe")
        field.isAccessible = true
        val unsafe = field.get(null) as sun.misc.Unsafe
        return unsafe.allocateInstance(SettingsStore::class.java) as SettingsStore
    }

    private class MinimalWorkspaceDao(initial: List<WorkspaceEntity>) : WorkspaceDAO {
        private val rows = LinkedHashMap<String, WorkspaceEntity>().apply { initial.forEach { put(it.id, it) } }
        private val flow = MutableStateFlow(rows.values.toList())
        override fun listFlow(): Flow<List<WorkspaceEntity>> = flow
        override suspend fun getById(id: String): WorkspaceEntity? = rows[id]
        override suspend fun getAll(): List<WorkspaceEntity> = rows.values.toList()
        override suspend fun insert(workspace: WorkspaceEntity) { rows[workspace.id] = workspace; flow.value = rows.values.toList() }
        override suspend fun updateName(id: String, name: String, updatedAt: Long): Int = 0
        override suspend fun updateSubagentModelId(id: String, modelId: String?, updatedAt: Long): Int = 0
        override suspend fun updateSubagentAllowContext(id: String, allowContext: Boolean, updatedAt: Long): Int = 0
        override suspend fun updateSubagentPresetsJson(id: String, json: String, updatedAt: Long): Int = 0
        override suspend fun updateExposeUpload(id: String, exposed: Boolean, updatedAt: Long): Int = 0
        override suspend fun updateExposeSkills(id: String, exposed: Boolean, updatedAt: Long): Int = 0
        override suspend fun updateExposeToolOutputs(id: String, exposed: Boolean, updatedAt: Long): Int = 0
        override suspend fun updateToolApprovalsJson(id: String, json: String, updatedAt: Long): Int = 0
        override suspend fun updateToolEnablementJson(id: String, json: String, updatedAt: Long): Int = 0
        override suspend fun updateLastAccessAt(id: String, lastAccessAt: Long?, updatedAt: Long): Int = 0
        override suspend fun touchUpdatedAt(id: String, updatedAt: Long): Int = 0
        override suspend fun updateShellStatus(id: String, shellStatus: String, updatedAt: Long): Int = 0
        override suspend fun setShellCompatibilityMode(id: String, enabled: Boolean, updatedAt: Long): Int = 0
        override suspend fun setFirstMessageFileSnapshot(id: String, enabled: Boolean, updatedAt: Long): Int = 0
        override suspend fun setFirstMessageFileSnapshotDepth(id: String, depth: Int, updatedAt: Long): Int = 0
        override suspend fun setBookMode(id: String, enabled: Boolean, updatedAt: Long): Int = 0
        override suspend fun setBookPromptLanguage(id: String, language: String, updatedAt: Long): Int = 0
        override suspend fun setRemoteEnabled(id: String, enabled: Boolean, updatedAt: Long): Int = 0
        override suspend fun setHarnessMinimal(id: String, enabled: Boolean, updatedAt: Long): Int = 0
        override suspend fun setFreehand(id: String, enabled: Boolean, updatedAt: Long): Int =
            if (rows.computeIfPresent(id) { _, row -> row.copy(freehand = enabled, updatedAt = updatedAt) } != null) 1 else 0
        override suspend fun setCodemodeMode(id: String, mode: String, updatedAt: Long): Int = 0
        override suspend fun setCodemodeApproval(id: String, approval: String, updatedAt: Long): Int = 0
        override suspend fun updateLinuxRuntimeId(id: String, runtimeId: String?, updatedAt: Long): Int = 0
        override suspend fun updateShellStatusForIds(ids: List<String>, shellStatus: String, updatedAt: Long): Int = 0
        override suspend fun deleteById(id: String): Int = 0
    }
}

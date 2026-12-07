package me.rerere.rikkihub.data.workspace

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.FakeContext
import me.rerere.rikkihub.data.ai.tools.BookLockPrompts
import me.rerere.rikkihub.data.ai.tools.BookPromptLanguage
import me.rerere.rikkihub.data.ai.tools.BookToolPrompts
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.ToolOverride
import me.rerere.rikkihub.data.ai.tools.applyBuiltinOverride
import me.rerere.rikkihub.data.ai.tools.builtinToolPlaceholders
import me.rerere.rikkihub.data.ai.tools.createSkillTools
import me.rerere.rikkihub.data.ai.tools.createWorkspaceToolSnapshot
import me.rerere.rikkihub.data.ai.tools.withProviderWireToolRenames
import me.rerere.rikkihub.data.ai.tools.WorkspacePersistentBashSessionManager
import me.rerere.rikkihub.data.ai.transformers.TransformerContext
import me.rerere.rikkihub.data.ai.transformers.WorkspaceReminderTransformer
import me.rerere.rikkihub.data.book.history.BookLockedException
import me.rerere.rikkihub.data.book.history.BookLocks
import me.rerere.rikkihub.data.book.history.PassageLock
import me.rerere.rikkihub.data.creator.runtime.CreatorSchemaCatalog
import me.rerere.rikkihub.data.creator.session.CreatorObjectKind
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.files.SkillMetadata
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.workspace.RootfsEnvironment
import me.rerere.workspace.WorkspaceShellStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

/**
 * Repro tests verifying remote workspace system prompt, tool description, parameter schema,
 * AGENTS.md path, and override alignment defects on baseline 2.70.1.
 */
class RemoteWorkspacePromptAlignmentReproTest {
    private fun remoteWorkspace(
        id: String = "ws-remote-1",
        harnessMinimal: Boolean = false,
        bookMode: Boolean = false,
        bookPromptLanguage: String = "zh",
    ) = WorkspaceEntity(
        id = id,
        name = "MyPC",
        root = id,
        shellStatus = WorkspaceShellStatus.DISABLED.name,
        createdAt = 1L,
        updatedAt = 1L,
        harnessMinimal = harnessMinimal,
        bookMode = bookMode,
        bookPromptLanguage = bookPromptLanguage,
        remoteEnabled = true,
    )

    private fun paramDescription(schema: InputSchema?, prop: String): String {
        val obj = schema as InputSchema.Obj
        return obj.properties[prop]?.jsonObject?.get("description")?.jsonPrimitive?.content.orEmpty()
    }

    @Test
    fun `remote normal workspace prompt and tools do not claim proot rootfs or mounted at workspace`() {
        val ws = remoteWorkspace()
        val snap = createWorkspaceToolSnapshot(
            workspace = ws,
            workspaceRepository = null,
            loadWorkspace = { ws },
            exposedTargets = setOf("/tool_outputs"),
        )
        val reminder = snap.capabilities.reminderPrompt!!
        assertFalse("Remote reminder must not mention proot rootfs:\n$reminder", reminder.contains("proot", ignoreCase = true))
        assertFalse("Remote reminder must not mention Rootfs:\n$reminder", reminder.contains("Rootfs", ignoreCase = true))
        assertFalse("Remote reminder must not claim mounted at /workspace:\n$reminder", reminder.contains("mounted at /workspace"))
        assertFalse("Remote reminder must not claim sandboxed:\n$reminder", reminder.contains("sandboxed", ignoreCase = true))
        assertTrue("Remote reminder should state SSH/SFTP remote connection:\n$reminder", reminder.contains("SSH/SFTP"))

        val byId = snap.tools.associateBy { it.workspaceIdentity!!.stableId }
        val readTool = byId[BuiltinToolIds.WORKSPACE_READ_FILE]!!
        val writeTool = byId[BuiltinToolIds.WORKSPACE_WRITE_FILE]!!
        val editTool = byId[BuiltinToolIds.WORKSPACE_EDIT_FILE]!!
        val shellTool = byId[BuiltinToolIds.WORKSPACE_SHELL]!!

        for (tool in listOf(readTool, writeTool, editTool, shellTool)) {
            assertFalse("${tool.name} desc must not mention Rootfs: ${tool.description}", tool.description.contains("Rootfs", ignoreCase = true))
        }
        assertFalse("workspace_shell desc must not say mounted at /workspace: ${shellTool.description}", shellTool.description.contains("mounted at /workspace"))
        assertFalse("workspace_read_file path param must not say Rootfs", paramDescription(readTool.parameters(), "path").contains("Rootfs", ignoreCase = true))
        assertFalse("workspace_write_file path param must not say Rootfs", paramDescription(writeTool.parameters(), "path").contains("Rootfs", ignoreCase = true))
        assertFalse("workspace_edit_file path param must not say Rootfs", paramDescription(editTool.parameters(), "path").contains("Rootfs", ignoreCase = true))
    }

    @Test
    fun `remote harness minimal prompt and bash tool do not claim offline apt pip or proot rootfs`() {
        val ws = remoteWorkspace(harnessMinimal = true)
        val unsafe = Class.forName("sun.misc.Unsafe")
        val instance = unsafe.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val dummyBashMgr = unsafe.getMethod("allocateInstance", Class::class.java)
            .invoke(instance, WorkspacePersistentBashSessionManager::class.java) as WorkspacePersistentBashSessionManager

        val snap = createWorkspaceToolSnapshot(
            workspace = ws,
            workspaceRepository = null,
            persistentBashSessionManager = dummyBashMgr,
            loadWorkspace = { ws },
            exposedTargets = setOf("/tool_outputs"),
        )
        val reminder = snap.capabilities.reminderPrompt!!
        assertFalse("Remote harness reminder must not mention proot:\n$reminder", reminder.contains("proot", ignoreCase = true))
        assertFalse("Remote harness reminder must not mention Rootfs:\n$reminder", reminder.contains("Rootfs", ignoreCase = true))
        assertFalse("Remote harness reminder must not say mounted at /workspace:\n$reminder", reminder.contains("mounted at /workspace"))

        val byId = snap.tools.associateBy { it.workspaceIdentity!!.stableId }
        val bashTool = byId[BuiltinToolIds.BASH]!!
        assertFalse("Remote bash must not claim no internet:\n${bashTool.description}", bashTool.description.contains("don't have access to the internet", ignoreCase = true))
        assertFalse("Remote bash must not claim apt and pip mirror:\n${bashTool.description}", bashTool.description.contains("apt and pip", ignoreCase = true))
        assertFalse(
            "Remote bash.command param must not hardcode bash:\n${paramDescription(bashTool.parameters(), "command")}",
            paramDescription(bashTool.parameters(), "command").contains("The bash command"),
        )
    }

    @Test
    fun `remote book workspace prompt and shell tool reflect SSH sync instead of mounted Linux`() {
        for (lang in listOf("zh", "en")) {
            val ws = remoteWorkspace(bookMode = true, bookPromptLanguage = lang)
            val snap = createWorkspaceToolSnapshot(
                workspace = ws,
                workspaceRepository = null,
                loadWorkspace = { ws },
                exposedTargets = setOf("/tool_outputs"),
            )
            val reminder = snap.capabilities.reminderPrompt!!
            if (lang == "zh") {
                assertFalse("ZH remote book reminder must not claim 挂载在 `/workspace`:\n$reminder", reminder.contains("书稿文件夹挂载在 `/workspace`"))
                assertFalse("ZH remote book reminder must not say 在 Linux 里跑命令:\n$reminder", reminder.contains("在 Linux 里跑命令"))
            } else {
                assertFalse("EN remote book reminder must not claim mounted at `/workspace`:\n$reminder", reminder.contains("folder is mounted at `/workspace`"))
                assertFalse("EN remote book reminder must not say run Linux commands:\n$reminder", reminder.contains("run Linux commands"))
            }
            val shellTool = snap.tools.first { it.workspaceIdentity!!.stableId == BuiltinToolIds.WORKSPACE_SHELL }
            assertFalse("Remote book shell ($lang) must not mention Linux:\n${shellTool.description}", shellTool.description.contains("Linux"))
        }
    }

    @Test
    fun `legacy transformer without capabilities still emits remote prompt and skips root agents md`() = runBlocking {
        val ws = remoteWorkspace(id = "00000000-0000-0000-0000-000000000001")
        val readPaths = mutableListOf<String>()
        val transformer = WorkspaceReminderTransformer(
            loadWorkspace = { ws },
            rootfsEnvironment = { rootfsEnvironmentPromptLines(RootfsEnvironment(shell = "ssh", distro = null)) },
            readInstructions = { _, path, _ ->
                readPaths += path
                ""
            },
        )
        val ctx = TransformerContext(
            context = FakeContext(File(".")),
            model = Model(),
            assistant = Assistant(workspaceId = Uuid.parse(ws.id)),
            settings = Settings(),
            workspaceCwd = null,
            workspaceCapabilities = null,
        )
        val out = transformer.transform(ctx, listOf(UIMessage.user("hi")))
        val systemText = (out.first { it.role == MessageRole.SYSTEM }.parts.first() as UIMessagePart.Text).text

        assertFalse("Legacy remote reminder must not mention proot:\n$systemText", systemText.contains("proot", ignoreCase = true))
        assertFalse("Legacy remote reminder must not mention Rootfs:\n$systemText", systemText.contains("Rootfs", ignoreCase = true))
        assertFalse("Remote workspace must never read phone /root/.agents/AGENTS.md", "/root/.agents/AGENTS.md" in readPaths)
    }

    @Test
    fun `builtinToolPlaceholders preserves directory names starting with workspace prefix`() {
        val ph = builtinToolPlaceholders(cwd = "/workspace-project")
        assertFalse(
            "cwd_clause must not corrupt /workspace-project into '-project': ${ph["cwd_clause"]}",
            ph["cwd_clause"].orEmpty().contains("'-project'"),
        )
    }

    @Test
    fun `renamed use_skill updates built-in default system prompt even with mergeSystemPrompt custom prompt`() = runBlocking {
        val dir = Files.createTempDirectory("skill-repro-").toFile()
        try {
            val skill = SkillMetadata(name = "demo", description = "demo skill", skillDir = dir, isBuiltin = false)
            val tool = createSkillTools(setOf("demo"), listOf(skill)).single()
            val overrides = mapOf(
                BuiltinToolIds.USE_SKILL to ToolOverride(name = "load_skill", systemPrompt = "Custom prefix."),
            )
            val applied = tool.applyBuiltinOverride(overrides)
            val prompt = applied.systemPrompt(Model(), emptyList())
            assertTrue("Custom prefix must be preserved:\n$prompt", prompt.contains("Custom prefix."))
            assertTrue("Built-in prompt must use renamed wire name load_skill:\n$prompt", prompt.contains("`load_skill`"))
            assertFalse("Built-in prompt must not hardcode old `use_skill`:\n$prompt", prompt.contains("`use_skill`"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `book lock refusal and creator catalog do not hardcode tool names or sandbox-only wording`() {
        val bigText = "A".repeat(1500)
        val issues = listOf(
            BookLocks.Issue(PassageLock("p1", 1L, "s1", listOf(bigText), listOf(bigText)), BookLocks.IssueKind.CHANGED),
            BookLocks.Issue(PassageLock("p2", 1L, "s2", listOf(bigText), listOf(bigText)), BookLocks.IssueKind.CHANGED),
        )
        val err = BookLockedException("ch1.md", BookLockedException.Reason.PASSAGES, issues)
        val zhRefusal = BookLockPrompts.refusal(BookPromptLanguage.ZH, err, "/workspace/ch1.md", null)
        assertFalse("ZH lock refusal must not hardcode book_read:\n$zhRefusal", zhRefusal.contains("book_read"))
        assertFalse("ZH lock refusal must not hardcode workspace_edit_file:\n$zhRefusal", zhRefusal.contains("workspace_edit_file"))

        val wsDoc = CreatorSchemaCatalog.describe(CreatorObjectKind.WORKSPACE)["summary"]?.jsonPrimitive?.content.orEmpty()
        assertTrue(
            "Creator workspace summary should reflect both local and remote SSH workspaces:\n$wsDoc",
            wsDoc.contains("SSH", ignoreCase = true) || wsDoc.contains("remote", ignoreCase = true),
        )
    }

    @Test
    fun `remote prompt reflects Windows style, hides path in scoped mode, and avoids real path on namespace conflict`() {
        val ws = remoteWorkspace()
        // 1. Windows unscoped: shows display path, warns Windows shell, allows real absolute path in file tools
        val winSnap = createWorkspaceToolSnapshot(
            workspace = ws,
            workspaceRepository = null,
            loadWorkspace = { ws },
            exposedTargets = setOf("/tool_outputs"),
            remotePath = "C:/Users/alice/project",
            useSkillWireName = null,
        )
        val winReminder = winSnap.capabilities.reminderPrompt!!
        assertTrue("Windows reminder should include display path:\n$winReminder", winReminder.contains("`C:/Users/alice/project`"))
        assertTrue("Windows reminder should mention Windows path style:\n$winReminder", winReminder.contains("Windows"))
        assertTrue("Non-POSIX prefer line should use remote shell commands:\n$winReminder", winReminder.contains("remote shell commands"))
        assertFalse("Should not recommend use_skill when useSkillWireName is null:\n$winReminder", winReminder.contains("`use_skill`"))
        val winReadTool = winSnap.tools.first { it.workspaceIdentity!!.stableId == BuiltinToolIds.WORKSPACE_READ_FILE }
        assertTrue("Windows unscoped read tool may mention real path", winReadTool.description.contains("real absolute path"))

        // 2. Scoped mode: hides absolute remote path & honestly explains shell runs under SSH account
        val scopedSnap = createWorkspaceToolSnapshot(
            workspace = ws,
            workspaceRepository = null,
            loadWorkspace = { ws },
            exposedTargets = setOf("/tool_outputs"),
            filesScope = "subdir",
            remotePath = "/home/alice/secret-parent/project",
            useSkillWireName = null,
        )
        val scopedReminder = scopedSnap.capabilities.reminderPrompt!!
        assertFalse("Scoped reminder must NOT leak parent remote path:\n$scopedReminder", scopedReminder.contains("secret-parent"))
        assertTrue("Scoped reminder must state shell runs under remote SSH account:\n$scopedReminder", scopedReminder.contains("remote SSH account"))

        // 3. Virtual namespace conflict (`/workspace/sub` on remote host): must NOT guide real absolute path in file tools
        val conflictSnap = createWorkspaceToolSnapshot(
            workspace = ws,
            workspaceRepository = null,
            loadWorkspace = { ws },
            exposedTargets = setOf("/tool_outputs"),
            remotePath = "/workspace/sub",
            useSkillWireName = null,
        )
        val conflictReadTool = conflictSnap.tools.first { it.workspaceIdentity!!.stableId == BuiltinToolIds.WORKSPACE_READ_FILE }
        assertFalse("Conflicting remoteBase must not guide real absolute path in file tools", conflictReadTool.description.contains("real absolute path"))
    }

    @Test
    fun `legacy transformer skips AGENTS md when remote scope is unknown or invalid, and reads when proven`() = runBlocking {
        val ws = remoteWorkspace(id = "00000000-0000-0000-0000-000000000002")
        val readCalls = mutableListOf<Pair<String, String?>>()
        val transformer = WorkspaceReminderTransformer(
            loadWorkspace = { ws },
            rootfsEnvironment = { "" },
            readRemotePath = { "/home/alice/secret-root" },
        ) { _, path, scope ->
            readCalls += path to scope
            "AGENTS_BODY"
        }

        // Case A: workspaceCwdScoped == null (unknown) -> hide path AND skip AGENTS.md
        val unknownOut = transformer.transform(
            TransformerContext(
                context = FakeContext(File(".")),
                model = Model(),
                assistant = Assistant(workspaceId = Uuid.parse(ws.id)),
                settings = Settings(),
                workspaceCwd = null,
                workspaceCapabilities = null,
                workspaceCwdScoped = null,
            ),
            listOf(UIMessage.user("hi")),
        )
        val unknownSys = (unknownOut.first { it.role == MessageRole.SYSTEM }.parts.first() as UIMessagePart.Text).text
        assertFalse("Unknown scope must hide remotePath", unknownSys.contains("secret-root"))
        assertTrue("Unknown scope must skip automatic AGENTS.md reads", readCalls.isEmpty())

        // Case B: workspaceCwdScoped == true with invalid/empty cwd -> skip AGENTS.md
        transformer.transform(
            TransformerContext(
                context = FakeContext(File(".")),
                model = Model(),
                assistant = Assistant(workspaceId = Uuid.parse(ws.id)),
                settings = Settings(),
                workspaceCwd = "../escape",
                workspaceCapabilities = null,
                workspaceCwdScoped = true,
            ),
            listOf(UIMessage.user("hi")),
        )
        assertTrue("Invalid scoped cwd must skip AGENTS.md rather than widening", readCalls.isEmpty())

        // Case C: workspaceCwdScoped == true with valid cwd -> hide path AND read only scoped AGENTS.md (no /root/.agents)
        val scopedOut = transformer.transform(
            TransformerContext(
                context = FakeContext(File(".")),
                model = Model(),
                assistant = Assistant(workspaceId = Uuid.parse(ws.id)),
                settings = Settings(),
                workspaceCwd = "/workspace/sub",
                workspaceCapabilities = null,
                workspaceCwdScoped = true,
            ),
            listOf(UIMessage.user("hi")),
        )
        val scopedSys = (scopedOut.first { it.role == MessageRole.SYSTEM }.parts.first() as UIMessagePart.Text).text
        assertFalse("Scoped legacy path must hide remotePath", scopedSys.contains("secret-root"))
        assertEquals(listOf("/workspace/sub/AGENTS.md" to "sub"), readCalls)
        assertTrue("Scoped AGENTS.md content should be included", scopedSys.contains("AGENTS_BODY"))

        // Case D: workspaceCwdScoped == true with null cwd (default unconfined new conversation) -> shows remotePath & reads /workspace/AGENTS.md only
        readCalls.clear()
        val defaultNewOut = transformer.transform(
            TransformerContext(
                context = FakeContext(File(".")),
                model = Model(),
                assistant = Assistant(workspaceId = Uuid.parse(ws.id)),
                settings = Settings(),
                workspaceCwd = null,
                workspaceCapabilities = null,
                workspaceCwdScoped = true,
            ),
            listOf(UIMessage.user("hi")),
        )
        val defaultNewSys = (defaultNewOut.first { it.role == MessageRole.SYSTEM }.parts.first() as UIMessagePart.Text).text
        assertTrue("Default unconfined new conv (cwd=null, scoped=true) should include remotePath", defaultNewSys.contains("secret-root"))
        assertEquals(listOf("/workspace/AGENTS.md" to null), readCalls)
    }

    @Test
    fun `remote file snapshot encodes XML attributes and text including control chars and omits remote_path when scoped`() {
        val evilName = "a&b<c>\"d\u0001\u007F\nline2.txt"
        val entries = listOf(
            me.rerere.workspace.WorkspaceFileEntry(path = evilName, name = evilName, isDirectory = false, sizeBytes = 42, updatedAt = 0),
        )
        val remoteSnap = formatWorkspaceFileSnapshot(
            guestPath = "/workspace/dir&\"1\"",
            entries = entries,
            isRemote = true,
            remoteDisplayPath = "/home/user/a&b\"<c>",
        )
        assertTrue("path attr must be XML-escaped:\n$remoteSnap", remoteSnap.contains("path=\"/workspace/dir&amp;&quot;1&quot;\""))
        assertTrue("remote_path attr must be XML-escaped:\n$remoteSnap", remoteSnap.contains("remote_path=\"/home/user/a&amp;b&quot;&lt;c&gt;\""))
        assertTrue("entry name must be XML-escaped and control chars replaced:\n$remoteSnap", remoteSnap.contains("a&amp;b&lt;c&gt;\"d\uFFFD\uFFFD\uFFFDline2.txt  42 B"))
        assertFalse("raw control chars must not survive in remote snapshot", '\u0001' in remoteSnap || '\u007F' in remoteSnap)

        val scopedSnap = formatWorkspaceFileSnapshot(
            guestPath = "/workspace/sub",
            entries = entries,
            isRemote = true,
            remoteDisplayPath = null,
        )
        assertFalse("Scoped remote snapshot must omit remote_path attribute", scopedSnap.contains("remote_path="))
    }

    @Test
    fun `provider wire rename respects effectiveReminderOverrides without leaking parent overrides into child`() {
        val ws = remoteWorkspace(harnessMinimal = true)
        val unsafe = Class.forName("sun.misc.Unsafe")
        val instance = unsafe.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val dummyBashMgr = unsafe.getMethod("allocateInstance", Class::class.java)
            .invoke(instance, WorkspacePersistentBashSessionManager::class.java) as WorkspacePersistentBashSessionManager

        // Child snapshot built with emptyMap() overrides
        val childSlice = createWorkspaceToolSnapshot(
            workspace = ws,
            workspaceRepository = null,
            persistentBashSessionManager = dummyBashMgr,
            loadWorkspace = { ws },
            overrides = emptyMap(),
            placeholders = builtinToolPlaceholders(cwd = "/workspace/sub", workspaceName = ws.name),
            exposedTargets = setOf("/tool_outputs"),
            remotePath = "/home/alice/proj",
            useSkillWireName = null,
        )
        val childChatSnap = me.rerere.rikkihub.data.ai.tools.ChatToolSnapshot(
            tools = childSlice.tools,
            bindings = me.rerere.rikkihub.data.ai.tools.buildToolBindings(childSlice.tools),
            workspaceCapabilities = childSlice.capabilities,
        )
        val parentOverrides = mapOf(
            BuiltinToolIds.HARNESS_MINIMAL_REMINDER to ToolOverride(systemPrompt = "PARENT_LEAK_MARKER"),
        )
        val renamed = childChatSnap.withProviderWireToolRenames(
            provider = me.rerere.ai.provider.ProviderSetting.Devin(),
            overrides = parentOverrides,
        )
        val reminder = renamed.workspaceCapabilities!!.reminderPrompt!!
        assertTrue("Devin must rename bash to rikki_bash in child reminder:\n$reminder", reminder.contains("`rikki_bash`"))
        assertFalse("Parent override must NOT leak into child reminder during provider rename:\n$reminder", reminder.contains("PARENT_LEAK_MARKER"))
        assertFalse("Child tool description must not leak literal {{cwd_clause}}", renamed.tools.any { it.description.contains("{{cwd_clause}}") })
    }
}

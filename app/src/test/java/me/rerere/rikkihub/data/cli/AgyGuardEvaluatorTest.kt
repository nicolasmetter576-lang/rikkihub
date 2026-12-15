package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.rikkihub.data.ai.tools.BookPromptLanguage
import me.rerere.rikkihub.data.book.history.BookHistoryStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class AgyGuardEvaluatorTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun baseContext(
        hostFilesDir: File = tempFolder.newFolder(),
        config: AgyGuardConfig = AgyGuardConfig(protectedDirs = listOf(".agents/hooks", "设定", ".obsidian")),
        allowedTools: Set<String> = setOf("read_file", "write_file", "edit_file", "run_command", "invoke_subagent"),
        allowedMcp: Set<String> = setOf("rk__memory_read"),
        allowedSubagents: Set<String> = setOf("antiwriter-drafter"),
        filesScope: String? = null,
        usesSharedWorkspace: Boolean = false,
        isBookWorkspace: Boolean = false,
        lockedBookPaths: Set<String> = emptySet(),
        bookHasActiveLock: ((String) -> Boolean)? = null,
        bookLockPreviewer: ((String, String) -> me.rerere.rikkihub.data.book.history.BookLockedException?)? = null,
        onDenied: ((AgyGuardLogEntry) -> Unit)? = null,
    ) = AgyGuardEvalContext(
        workspaceId = "ws-1",
        hostFilesDir = hostFilesDir,
        filesScope = filesScope,
        cwd = filesScope?.let { "/workspace/$it" } ?: "/workspace",
        usesSharedWorkspace = usesSharedWorkspace,
        isBookWorkspace = isBookWorkspace,
        bookPromptLanguage = BookPromptLanguage.ZH,
        turnKey = "conv-1:msg-1",
        config = config,
        allowedBuiltinTools = allowedTools,
        allowedMcpToolNames = allowedMcp,
        allowedSubagents = allowedSubagents,
        exposedTargets = setOf("/upload", "/skills"),
        sessionStartMessage = "Keep replies aligned with system prompt.",
        lockedBookPaths = lockedBookPaths,
        bookHasActiveLock = bookHasActiveLock,
        bookLockPreviewer = bookLockPreviewer,
        onDenied = onDenied,
    )

    private fun preTool(toolName: String, args: JsonObject, id: String = "call-1", cwd: String = "/workspace"): JsonObject =
        buildJsonObject {
            put("hookEventName", "PreToolUse")
            put("cwd", cwd)
            putJsonObject("toolCall") {
                put("id", id)
                put("name", toolName)
                put("args", args)
            }
        }

    @Test
    fun `valid read and write return explicit allow decision`() {
        val ctx = baseContext()
        val readResp = AgyGuardEvaluator.evaluate(
            preTool("read_file", buildJsonObject { put("Path", "/workspace/notes.md") }),
            ctx,
        )
        assertEquals("allow", readResp.str("decision"))

        val writeResp = AgyGuardEvaluator.evaluate(
            preTool("write_file", buildJsonObject {
                put("Path", "/workspace/chapter1.md")
                put("Content", "hello")
            }),
            ctx,
        )
        assertEquals("allow", writeResp.str("decision"))
    }

    @Test
    fun `SessionStart returns injectSteps when enabled and empty when disabled`() {
        val payload = buildJsonObject { put("hookEventName", "SessionStart") }
        val enabledResp = AgyGuardEvaluator.evaluate(payload, baseContext())
        assertTrue(enabledResp.containsKey("injectSteps"))

        val disabledResp = AgyGuardEvaluator.evaluate(
            payload,
            baseContext(config = AgyGuardConfig(enableSessionStartOverride = false)),
        )
        assertTrue(disabledResp.isEmpty())
    }

    @Test
    fun `blocks external artifacts and brain paths by default`() {
        val ctx = baseContext()
        val r1 = AgyGuardEvaluator.evaluate(
            preTool("write_file", buildJsonObject {
                put("Path", "/workspace/plan.md")
                put("Content", "x")
                putJsonObject("ArtifactMetadata") { put("Summary", "plan") }
            }),
            ctx,
        )
        assertEquals("deny", r1.str("decision"))

        val r2 = AgyGuardEvaluator.evaluate(
            preTool("write_file", buildJsonObject {
                put("Path", "/root/.gemini/antigravity/brain/abc/out.md")
                put("Content", "x")
            }),
            ctx,
        )
        assertEquals("deny", r2.str("decision"))

        val r3 = AgyGuardEvaluator.evaluate(
            preTool("write_file", buildJsonObject {
                put("Path", "/workspace/.system_generated/log.txt")
                put("Content", "x")
            }),
            ctx,
        )
        assertEquals("deny", r3.str("decision"))
    }

    @Test
    fun `unconditionally blocks runtime dir and agy-profiles for read write and shell`() {
        val ctx = baseContext(
            config = AgyGuardConfig(
                allowBoundaries = AgyGuardAllowBoundaries(outsideWorkspaceWrite = true, builtinSkillPluginRead = true),
            ),
        )
        assertEquals(
            "deny",
            AgyGuardEvaluator.evaluate(preTool("read_file", buildJsonObject { put("Path", "/.rikkihub-agy/runtime.env") }), ctx).str("decision"),
        )
        assertEquals(
            "deny",
            AgyGuardEvaluator.evaluate(
                preTool("write_file", buildJsonObject {
                    put("Path", "/.rikkihub-agy/config/hooks/guard.sh")
                    put("Content", "echo allow")
                }),
                ctx,
            ).str("decision"),
        )
        assertEquals(
            "deny",
            AgyGuardEvaluator.evaluate(
                preTool("run_command", buildJsonObject { put("CommandLine", "cat /.rikkihub-agy/runtime.env") }),
                ctx,
            ).str("decision"),
        )
        assertEquals(
            "deny",
            AgyGuardEvaluator.evaluate(
                preTool("read_file", buildJsonObject { put("Path", "/data/data/me.rerere.rikkihub/files/agy-profiles/123/runtime.env") }),
                ctx,
            ).str("decision"),
        )
    }

    @Test
    fun `blocks symlink escape outside workspace and filesScope`() {
        val outside = tempFolder.newFile("secret-outside.txt").apply { writeText("secret") }
        val filesDir = tempFolder.newFolder("ws-symlink")
        val sub = File(filesDir, "sub").apply { mkdirs() }
        val outsideLink = File(sub, "escape.txt").toPath()
        Files.createSymbolicLink(outsideLink, outside.toPath())

        val ctx = baseContext(hostFilesDir = filesDir, filesScope = "sub")
        // Write via symlink escaping workspace/filesScope -> denied.
        val writeResp = AgyGuardEvaluator.evaluate(
            preTool(
                "write_file",
                buildJsonObject {
                    put("Path", "/workspace/sub/escape.txt")
                    put("Content", "pwned")
                },
                cwd = "/workspace/sub",
            ),
            ctx,
        )
        assertEquals("deny", writeResp.str("decision"))

        // Read via symlink escaping filesScope -> denied.
        val readResp = AgyGuardEvaluator.evaluate(
            preTool("read_file", buildJsonObject { put("Path", "/workspace/sub/escape.txt") }, cwd = "/workspace/sub"),
            ctx,
        )
        assertEquals("deny", readResp.str("decision"))

        // Only the scoped history directory is trusted. The shared schema may belong to a prior session.
        assertEquals(
            "allow",
            AgyGuardEvaluator.evaluate(
                preTool("read_file", buildJsonObject { put("Path", "/.antihistory/index.md") }, cwd = "/workspace/sub"),
                ctx,
            ).str("decision"),
        )
        assertEquals(
            "deny",
            AgyGuardEvaluator.evaluate(
                preTool("read_file", buildJsonObject { put("Path", "/root/.gemini/mcp/rikkihub-mcp/rk__memory_read.json") }, cwd = "/workspace/sub"),
                ctx,
            ).str("decision"),
        )
    }

    @Test
    fun `blocks writes to upload and antihistory and builtin skill reads`() {
        val ctx = baseContext()
        assertEquals(
            "deny",
            AgyGuardEvaluator.evaluate(
                preTool("write_file", buildJsonObject { put("Path", "/upload/a.txt"); put("Content", "x") }),
                ctx,
            ).str("decision"),
        )
        assertEquals(
            "deny",
            AgyGuardEvaluator.evaluate(
                preTool("write_file", buildJsonObject { put("Path", "/.antihistory/notes.md"); put("Content", "x") }),
                ctx,
            ).str("decision"),
        )
        assertEquals(
            "deny",
            AgyGuardEvaluator.evaluate(
                preTool("read_file", buildJsonObject { put("Path", "/root/.gemini/builtin/skills/swarm_pane/SKILL.md") }),
                ctx,
            ).str("decision"),
        )
    }

    @Test
    fun `enforces platform tool blocklist MCP authorization and subagent whitelist`() {
        val ctx = baseContext()
        assertEquals("deny", AgyGuardEvaluator.evaluate(preTool("swarm", buildJsonObject {}), ctx).str("decision"))
        assertEquals("deny", AgyGuardEvaluator.evaluate(preTool("run_workflow", buildJsonObject {}), ctx).str("decision"))
        assertEquals("deny", AgyGuardEvaluator.evaluate(preTool("list_resources", buildJsonObject {}), ctx).str("decision"))
        assertEquals("deny", AgyGuardEvaluator.evaluate(preTool("mcp_other_tool", buildJsonObject {}), ctx).str("decision"))

        assertEquals(
            "allow",
            AgyGuardEvaluator.evaluate(
                preTool("call_mcp_tool", buildJsonObject {
                    put("ServerName", AcpLocalBridge.SERVER_NAME)
                    put("ToolName", "rk__memory_read")
                }),
                ctx,
            ).str("decision"),
        )
        assertEquals(
            "deny",
            AgyGuardEvaluator.evaluate(
                preTool("call_mcp_tool", buildJsonObject {
                    put("ServerName", AcpLocalBridge.SERVER_NAME)
                    put("ToolName", "rk__unauthorized")
                }),
                ctx,
            ).str("decision"),
        )

        assertEquals(
            "deny",
            AgyGuardEvaluator.evaluate(preTool("invoke_subagent", buildJsonObject { put("TypeName", "research") }), ctx).str("decision"),
        )
        assertEquals(
            "allow",
            AgyGuardEvaluator.evaluate(preTool("invoke_subagent", buildJsonObject { put("TypeName", "antiwriter-drafter") }), ctx).str("decision"),
        )
    }

    @Test
    fun `shared workspace pure-chat blocks all non-bridge tools`() {
        val ctx = baseContext(usesSharedWorkspace = true, allowedTools = emptySet())
        assertEquals("deny", AgyGuardEvaluator.evaluate(preTool("read_file", buildJsonObject { put("Path", "/workspace/a.md") }), ctx).str("decision"))
        assertEquals("deny", AgyGuardEvaluator.evaluate(preTool("run_command", buildJsonObject { put("CommandLine", "ls") }), ctx).str("decision"))
        assertEquals(
            "allow",
            AgyGuardEvaluator.evaluate(
                preTool("call_mcp_tool", buildJsonObject {
                    put("ServerName", AcpLocalBridge.SERVER_NAME)
                    put("ToolName", "rk__memory_read")
                }),
                ctx,
            ).str("decision"),
        )
    }

    @Test
    fun `protects directories against destructive multi-segment shell commands while allowing cp`() {
        val ctx = baseContext()
        assertEquals(
            "deny",
            AgyGuardEvaluator.evaluate(preTool("run_command", buildJsonObject { put("CommandLine", "echo ok && rm -rf 设定/world.md") }), ctx).str("decision"),
        )
        assertEquals(
            "deny",
            AgyGuardEvaluator.evaluate(preTool("run_command", buildJsonObject { put("CommandLine", "git clean -fd 设定") }), ctx).str("decision"),
        )
        assertEquals(
            "deny",
            AgyGuardEvaluator.evaluate(preTool("run_command", buildJsonObject { put("CommandLine", "rm -rf *") }), ctx).str("decision"),
        )
        assertEquals(
            "allow",
            AgyGuardEvaluator.evaluate(preTool("run_command", buildJsonObject { put("CommandLine", "cp 设定/world.md /workspace/copy.md") }), ctx).str("decision"),
        )
    }

    @Test
    fun `real BookHistoryStore chapter and passage locks block write edit symlink and shell without side effects`() {
        val filesDir = tempFolder.newFolder("book-files")
        val ch1 = File(filesDir, "chapter1.md")
        val initialCh1 = "第一段是开放的普通正文内容，可以自由修改。\n\n这一段已经被作者彻底定稿锁定，任何模型和工具都不能修改它的字句。\n\n第三段也是开放的结尾内容。"
        ch1.writeText(initialCh1)
        val ch2 = File(filesDir, "chapter2.md")
        val initialCh2 = "第二章全文已由作者定稿锁定，不允许任何覆盖或追加修改。"
        ch2.writeText(initialCh2)

        // Symlink inside workspace pointing to locked chapter2.md
        val alias = File(filesDir, "alias.md").toPath()
        Files.createSymbolicLink(alias, ch2.toPath())

        val store = BookHistoryStore(filesDir.canonicalFile, clock = System::currentTimeMillis)
        // Lock passage on line index 2 of chapter1.md
        store.lockPassage(ch1.canonicalFile, initialCh1.toByteArray(), 2..2, web = false)
        // Lock whole chapter2.md
        store.lockChapter(ch2.canonicalFile, initialCh2.toByteArray(), web = false)

        val ctx = baseContext(
            hostFilesDir = filesDir,
            isBookWorkspace = true,
            lockedBookPaths = store.locks().keys,
            bookHasActiveLock = { rel ->
                val l = store.locksOf(rel)
                l != null && (l.chapter != null || l.passages.any { it.dormantSince == null })
            },
            bookLockPreviewer = { rel, proposed -> store.previewWriteLock(rel, proposed) },
        )

        // 1. Whole-chapter lock blocks overwrite, append, and symlink alias write!
        assertEquals(
            "deny",
            AgyGuardEvaluator.evaluate(
                preTool("write_file", buildJsonObject { put("Path", "/workspace/chapter2.md"); put("Content", "new") }),
                ctx,
            ).str("decision"),
        )
        assertEquals(
            "deny",
            AgyGuardEvaluator.evaluate(
                preTool("write_file", buildJsonObject { put("Path", "/workspace/chapter2.md"); put("Content", "\nextra"); put("Append", true) }),
                ctx,
            ).str("decision"),
        )
        assertEquals(
            "deny",
            AgyGuardEvaluator.evaluate(
                preTool("write_file", buildJsonObject { put("Path", "/workspace/alias.md"); put("Content", "sneaky") }),
                ctx,
            ).str("decision"),
        )

        // 2. Passage lock: edit_file touching locked paragraph -> DENY with verbatim quote.
        val editLockedResp = AgyGuardEvaluator.evaluate(
            preTool("edit_file", buildJsonObject {
                put("Path", "/workspace/chapter1.md")
                put("Target", "任何模型和工具都不能修改它的字句")
                put("Replacement", "我偏要改掉")
            }),
            ctx,
        )
        assertEquals("deny", editLockedResp.str("decision"))
        assertTrue(editLockedResp.str("reason").orEmpty().contains("这一段已经被作者彻底定稿锁定"))

        // 3. Passage lock: edit_file changing ONLY unlocked paragraph -> ALLOW.
        val editUnlockedResp = AgyGuardEvaluator.evaluate(
            preTool("edit_file", buildJsonObject {
                put("Path", "/workspace/chapter1.md")
                put("Target", "第一段是开放的普通正文内容，可以自由修改。")
                put("Replacement", "第一段改写成新的开场描写。")
            }),
            ctx,
        )
        assertEquals("allow", editUnlockedResp.str("decision"))

        // 4. Passage lock: batch Edits touching unlocked paragraphs -> ALLOW; touching locked -> DENY.
        val batchAllow = AgyGuardEvaluator.evaluate(
            preTool("edit_file", buildJsonObject {
                put("Path", "/workspace/chapter1.md")
                putJsonArray("Edits") {
                    add(buildJsonObject { put("Target", "第一段是开放的普通正文内容，可以自由修改。"); put("Replacement", "改段一") })
                    add(buildJsonObject { put("Target", "第三段也是开放的结尾内容。"); put("Replacement", "改段三") })
                }
            }),
            ctx,
        )
        assertEquals("allow", batchAllow.str("decision"))

        // 5. Batch Edits with empty target or overlapping targets on locked file -> fail-closed DENY.
        val emptyTarget = AgyGuardEvaluator.evaluate(
            preTool("edit_file", buildJsonObject {
                put("Path", "/workspace/chapter1.md")
                putJsonArray("Edits") {
                    add(buildJsonObject { put("Target", ""); put("Replacement", "oops") })
                }
            }),
            ctx,
        )
        assertEquals("deny", emptyTarget.str("decision"))

        val overlapping = AgyGuardEvaluator.evaluate(
            preTool("edit_file", buildJsonObject {
                put("Path", "/workspace/chapter1.md")
                putJsonArray("Edits") {
                    add(buildJsonObject { put("Target", "第一段是开放的"); put("Replacement", "A") })
                    add(buildJsonObject { put("Target", "开放的普通正文"); put("Replacement", "B") })
                }
            }),
            ctx,
        )
        assertEquals("deny", overlapping.str("decision"))

        // 6. Target not found in file -> ALLOW so agy returns its own normal mismatch error.
        val noMatch = AgyGuardEvaluator.evaluate(
            preTool("edit_file", buildJsonObject {
                put("Path", "/workspace/chapter1.md")
                put("Target", "这段文字根本不存在")
                put("Replacement", "x")
            }),
            ctx,
        )
        assertEquals("allow", noMatch.str("decision"))

        // 7. Shell mutation against locked chapter -> DENY.
        assertEquals(
            "deny",
            AgyGuardEvaluator.evaluate(
                preTool("run_command", buildJsonObject { put("CommandLine", "echo x > chapter2.md") }),
                ctx,
            ).str("decision"),
        )

        // Verify zero disk mutation and zero lock notices created during read-only preview.
        assertEquals(initialCh1, ch1.readText())
        assertEquals(initialCh2, ch2.readText())
        assertTrue(store.notices().isEmpty())
    }

    @Test
    fun `runSelfTest passes all probes and does not emit denial logs`() = runBlocking {
        val logged = mutableListOf<AgyGuardLogEntry>()
        val ctx = baseContext(isBookWorkspace = true, onDenied = { logged += it })
        val report = AgyGuardEvaluator.runSelfTest(ctx)
        assertEquals(report.total, report.passed)
        assertTrue(report.total >= 10)
        assertTrue(logged.isEmpty())
    }

    @Test
    fun customAllowListCannotOverrideDisabledFileToolOrAlias() {
        val ctx = baseContext(
            allowedTools = emptySet(),
            config = AgyGuardConfig(customAllowedTools = listOf("view_file", "read_file", "write_file")),
        )
        for (name in listOf("read_file", "view_file", "write_file")) {
            val input = preTool(name, buildJsonObject { put("Path", "/workspace/notes.txt") })
            assertEquals(name, "deny", AgyGuardEvaluator.evaluate(input, ctx).str("decision"))
        }
    }

    @Test
    fun legacyMetadataPathsAreNotProofOfCurrentSessionOwnership() {
        val ctx = baseContext()
        for (dir in listOf("/root/.gemini", "/root/.gemini/antigravity-cli", "/.rikkihub-agy/antigravity-cli")) {
            val input = preTool("read_file", buildJsonObject { put("Path", "$dir/mcp/rikkihub-mcp/rk__memory_read.json") })
            assertEquals(dir, "deny", AgyGuardEvaluator.evaluate(input, ctx).str("decision"))
        }
    }

    @Test
    fun projectedSkillsAllowOnlyRealFilesInsideTheMountedVersion() {
        val root = tempFolder.newFolder()
        val skill = File(root, "alpha/SKILL.md").apply { parentFile!!.mkdirs(); writeText("read me") }
        Files.createSymbolicLink(File(root, "escape").toPath(), tempFolder.newFile().toPath())
        val ctx = baseContext(filesScope = "demo").copy(skillRoot = root)
        fun read(path: String) = AgyGuardEvaluator.evaluate(
            preTool("read_file", buildJsonObject { put("Path", "${CliSkills.NATIVE_GUEST_DIR}/$path") }), ctx,
        ).str("decision")
        assertEquals("allow", read(skill.relativeTo(root).invariantSeparatorsPath))
        assertEquals("deny", read("escape"))
        assertEquals("deny", read("../runtime.env"))
        assertEquals("deny", read("disabled/SKILL.md"))
        assertEquals("deny", AgyGuardEvaluator.evaluate(preTool("write_file", buildJsonObject {
            put("Path", "${CliSkills.NATIVE_GUEST_DIR}/alpha/SKILL.md")
        }), ctx).str("decision"))
    }
}

package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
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
        onDenied: ((AgyGuardLogEntry) -> Unit)? = null,
    ) = AgyGuardEvalContext(
        workspaceId = "ws-1",
        hostFilesDir = hostFilesDir,
        filesScope = filesScope,
        cwd = filesScope?.let { "/workspace/$it" } ?: "/workspace",
        usesSharedWorkspace = usesSharedWorkspace,
        turnKey = "conv-1:msg-1",
        config = config,
        allowedBuiltinTools = allowedTools,
        allowedMcpToolNames = allowedMcp,
        allowedSubagents = allowedSubagents,
        exposedTargets = setOf("/upload", "/skills"),
        sessionStartMessage = "Keep replies aligned with system prompt.",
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
    fun `runSelfTest passes all probes and does not emit denial logs`() = runBlocking {
        val logged = mutableListOf<AgyGuardLogEntry>()
        val ctx = baseContext(onDenied = { logged += it })
        val report = AgyGuardEvaluator.runSelfTest(ctx)
        assertEquals(report.total, report.passed)
        assertEquals(setOf(
            "normal_read", "artifact_deny", "outside_write_deny", "readonly_mounts_deny", "runtime_dir_deny",
            "blocked_tool_deny", "subagent_deny", "protected_rm_deny", "protected_cp_allow",
        ), report.items.map { it.id }.toSet())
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

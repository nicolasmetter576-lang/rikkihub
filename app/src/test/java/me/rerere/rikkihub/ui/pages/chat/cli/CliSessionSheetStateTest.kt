package me.rerere.rikkihub.ui.pages.chat.cli

import me.rerere.rikkihub.data.cli.AcpChoice
import me.rerere.rikkihub.data.cli.AcpConfigOption
import me.rerere.rikkihub.data.cli.AcpRuntimeInfo
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliAgentCatalog
import me.rerere.rikkihub.data.cli.CliCatalogSnapshot
import me.rerere.rikkihub.data.cli.CliInput
import me.rerere.rikkihub.data.cli.ConversationCliSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CliSessionSheetStateTest {
    private val agyAgent = CliAgent(
        id = CliAgent.AGY,
        name = "Antigravity",
        executable = "agy",
        args = listOf("acp"),
        envVars = emptyList(),
        loginCommand = "agy login",
        installCommand = "curl -fsSL https://example.com | sh",
        builtIn = true,
    )

    private val droidAgent = CliAgent(
        id = CliAgent.DROID,
        name = "Droid",
        executable = "droid",
        args = listOf("acp"),
        envVars = emptyList(),
        loginCommand = "droid login",
        installCommand = "",
        builtIn = true,
    )

    @Test
    fun `defaultCliSheetModeForTarget splits option targets to QUICK and others to FULL`() {
        assertEquals(CliSheetMode.QUICK, defaultCliSheetModeForTarget(CliInput.Local.MODEL))
        assertEquals(CliSheetMode.QUICK, defaultCliSheetModeForTarget(CliInput.Local.MODE))
        assertEquals(CliSheetMode.QUICK, defaultCliSheetModeForTarget(CliInput.Local.EFFORT))

        assertEquals(CliSheetMode.FULL, defaultCliSheetModeForTarget(CliInput.Local.STATUS))
        assertEquals(CliSheetMode.FULL, defaultCliSheetModeForTarget(CliInput.Local.RESTART))
        assertEquals(CliSheetMode.FULL, defaultCliSheetModeForTarget(CliInput.Local.LOGIN))
        assertEquals(CliSheetMode.FULL, defaultCliSheetModeForTarget(null))
    }

    @Test
    fun `resolveEffectiveSheetMode falls back to FULL on all four abnormal conditions`() {
        val cli = ConversationCliSession(agentId = CliAgent.AGY)

        assertEquals(
            CliSheetMode.QUICK,
            resolveEffectiveSheetMode(CliSheetMode.QUICK, false, "ws-1", cli, agyAgent),
        )
        assertEquals(
            CliSheetMode.FULL,
            resolveEffectiveSheetMode(CliSheetMode.FULL, false, "ws-1", cli, agyAgent),
        )
        // 1. Remote workspace
        assertEquals(
            CliSheetMode.FULL,
            resolveEffectiveSheetMode(CliSheetMode.QUICK, true, "ws-1", cli, agyAgent),
        )
        // 2. Missing workspace
        assertEquals(
            CliSheetMode.FULL,
            resolveEffectiveSheetMode(CliSheetMode.QUICK, false, null, cli, agyAgent),
        )
        // 3. Ordinary chat (cli == null)
        assertEquals(
            CliSheetMode.FULL,
            resolveEffectiveSheetMode(CliSheetMode.QUICK, false, "ws-1", null, agyAgent),
        )
        // 4. Orphan deleted custom CLI (cli != null, selectedAgent == null)
        assertEquals(
            CliSheetMode.FULL,
            resolveEffectiveSheetMode(CliSheetMode.QUICK, false, "ws-1", cli.copy(agentId = "custom:deleted"), null),
        )
    }

    @Test
    fun `resolveCachedCatalogForSheet applies strict hostKey filtering only to option targets`() {
        val otherHostCatalog = CliAgentCatalog(
            agentId = CliAgent.AGY,
            hostKey = "ws-other",
            models = listOf(AcpChoice("gemini-2.5-pro", "Gemini 2.5 Pro")),
            updatedAtMillis = 100L,
        )
        val snapshot = CliCatalogSnapshot(entries = listOf(otherHostCatalog))

        assertNull(resolveCachedCatalogForSheet(snapshot, CliAgent.AGY, "ws-current", CliInput.Local.MODEL))
        assertNull(resolveCachedCatalogForSheet(snapshot, CliAgent.AGY, "ws-current", CliInput.Local.MODE))
        assertNull(resolveCachedCatalogForSheet(snapshot, CliAgent.AGY, "ws-current", CliInput.Local.EFFORT))

        assertEquals(otherHostCatalog, resolveCachedCatalogForSheet(snapshot, CliAgent.AGY, "ws-current", null))
        assertEquals(otherHostCatalog, resolveCachedCatalogForSheet(snapshot, CliAgent.AGY, "ws-current", CliInput.Local.STATUS))
        assertEquals(otherHostCatalog, resolveCachedCatalogForSheet(snapshot, CliAgent.AGY, "ws-current", CliInput.Local.RESTART))
        assertEquals(otherHostCatalog, resolveCachedCatalogForSheet(snapshot, CliAgent.AGY, "ws-current", CliInput.Local.LOGIN))
        assertEquals(otherHostCatalog, resolveCachedCatalogForSheet(snapshot, CliAgent.AGY, "ws-other", CliInput.Local.MODEL))
    }

    @Test
    fun `resolveCliSessionOptions projects live and cached configOptions with model iconKey resolution`() {
        val cli = ConversationCliSession(
            agentId = CliAgent.AGY,
            configValues = mapOf("model" to "MODEL_PLACEHOLDER_M37", "thought_level" to "high"),
        )
        val cached = CliAgentCatalog(
            agentId = CliAgent.AGY,
            hostKey = "ws-1",
            configOptions = listOf(
                AcpConfigOption(
                    id = "model",
                    name = "Model",
                    category = "model",
                    currentValue = "claude-sonnet-4",
                    options = listOf(
                        AcpChoice("MODEL_PLACEHOLDER_M37", "Gemini 3 Pro"),
                        AcpChoice("claude-sonnet-4", "Custom Sonnet"),
                    ),
                ),
                AcpConfigOption(
                    id = "thought_level",
                    name = "Thinking",
                    category = "thought_level",
                    currentValue = "medium",
                    options = listOf(
                        AcpChoice("medium", "Medium"),
                        AcpChoice("high", "High"),
                    ),
                ),
            ),
        )

        val cachedProj = resolveCliSessionOptions(
            cli = cli,
            liveRuntime = null,
            cachedCatalog = cached,
            target = CliInput.Local.MODEL,
            modelTitle = "Model",
            modeTitle = "Mode",
            fallbackAgentName = "Antigravity",
        )
        assertTrue(cachedProj.isCached)
        assertFalse(cachedProj.missingTarget)
        assertTrue(cachedProj.canSaveCurrentAsDefault)
        assertFalse(cachedProj.autoExpandSessionOptions)
        assertEquals("Gemini 3 Pro", cachedProj.summaryModelLabel)
        // Placeholder ID has no AI icon match, so iconKey falls back to display name
        assertEquals("Gemini 3 Pro", cachedProj.summaryModelIconKey)
        assertEquals("claude-sonnet-4", cachedProj.groups.first().choices[1].iconKey)
        assertEquals(listOf("High"), cachedProj.summaryOtherLabels)
        assertTrue(cachedProj.groups[0].matchesTarget)
        assertFalse(cachedProj.groups[1].matchesTarget)

        // Cached without any saved selection cannot save as default yet
        val unsavedCachedProj = resolveCliSessionOptions(
            cli = ConversationCliSession(agentId = CliAgent.AGY),
            liveRuntime = null,
            cachedCatalog = cached,
            target = null,
            modelTitle = "Model",
            modeTitle = "Mode",
        )
        assertFalse(unsavedCachedProj.canSaveCurrentAsDefault)

        // Live runtime overrides cached catalog
        val live = AcpRuntimeInfo(
            configOptions = listOf(
                AcpConfigOption(
                    id = "mode",
                    name = "Mode",
                    category = "mode",
                    currentValue = "agent",
                    options = listOf(AcpChoice("ask", "Ask"), AcpChoice("agent", "Agent")),
                ),
            ),
        )
        val liveProj = resolveCliSessionOptions(
            cli = cli,
            liveRuntime = live,
            cachedCatalog = cached,
            target = CliInput.Local.MODE,
            modelTitle = "Model",
            modeTitle = "Mode",
            fallbackAgentName = "Antigravity",
        )
        assertFalse(liveProj.isCached)
        assertTrue(liveProj.canSaveCurrentAsDefault)
        assertNull(liveProj.summaryModelLabel)
        // Without a model group, summary icon falls back to agent name
        assertEquals("Antigravity", liveProj.summaryModelIconKey)
        assertEquals(listOf("Agent"), liveProj.summaryOtherLabels)
    }

    @Test
    fun `resolveCliSessionOptions projects legacy models and modes`() {
        val cli = ConversationCliSession(agentId = CliAgent.DROID, modelId = "gpt-5", modeId = "plan")
        val cached = CliAgentCatalog(
            agentId = CliAgent.DROID,
            hostKey = "ws-1",
            models = listOf(AcpChoice("gpt-5", "GPT-5"), AcpChoice("claude-4", "Claude 4")),
            defaultModelId = "claude-4",
            modes = listOf(AcpChoice("code", "Code"), AcpChoice("plan", "Plan")),
            defaultModeId = "code",
        )
        val proj = resolveCliSessionOptions(
            cli = cli,
            liveRuntime = null,
            cachedCatalog = cached,
            target = CliInput.Local.MODE,
            modelTitle = "模型",
            modeTitle = "模式",
        )
        assertEquals(2, proj.groups.size)
        assertEquals(CliOptionKind.LEGACY_MODEL, proj.groups[0].kind)
        assertEquals("gpt-5", proj.groups[0].selectedId)
        assertEquals(CliOptionKind.LEGACY_MODE, proj.groups[1].kind)
        assertEquals("plan", proj.groups[1].selectedId)
        assertTrue(proj.groups[1].matchesTarget)
        assertFalse(proj.missingTarget)
        assertEquals("GPT-5", proj.summaryModelLabel)
        assertEquals(listOf("Plan"), proj.summaryOtherLabels)
    }

    @Test
    fun `resolveCliSessionOptions handles empty option groups safely without blank panel`() {
        val cli = ConversationCliSession(agentId = CliAgent.AGY, configValues = mapOf("model" to "x"))
        val emptyLive = AcpRuntimeInfo(
            configOptions = listOf(
                AcpConfigOption(id = "model", name = "Model", category = "model", currentValue = "", options = emptyList()),
            ),
        )
        val proj = resolveCliSessionOptions(
            cli = cli,
            liveRuntime = emptyLive,
            cachedCatalog = null,
            target = CliInput.Local.MODEL,
            modelTitle = "Model",
            modeTitle = "Mode",
        )
        assertTrue(proj.groups.isEmpty())
        assertFalse(proj.canSaveCurrentAsDefault)
        assertTrue(proj.autoExpandSessionOptions)
        assertTrue(proj.missingTarget)

        val emptyCached = CliAgentCatalog(
            agentId = CliAgent.AGY,
            hostKey = "ws-1",
            configOptions = listOf(
                AcpConfigOption(id = "effort", name = "Effort", category = "effort", currentValue = "", options = emptyList()),
            ),
        )
        val cachedProj = resolveCliSessionOptions(
            cli = cli,
            liveRuntime = null,
            cachedCatalog = emptyCached,
            target = null,
            modelTitle = "Model",
            modeTitle = "Mode",
        )
        assertTrue(cachedProj.groups.isEmpty())
        assertFalse(cachedProj.isCached)
        assertTrue(cachedProj.autoExpandSessionOptions)
    }

    @Test
    fun `effort target matches all four id or category keys and non-option targets never trigger missingTarget`() {
        val cli = ConversationCliSession(agentId = CliAgent.AGY)
        val keys = listOf("thought_level", "effort", "thinking", "reasoning_effort")

        for (key in keys) {
            val byCategory = AcpRuntimeInfo(
                configOptions = listOf(
                    AcpConfigOption(id = "opt", name = "Opt", category = key, currentValue = "high", options = listOf(AcpChoice("high", "High"))),
                ),
            )
            val p1 = resolveCliSessionOptions(cli, byCategory, null, CliInput.Local.EFFORT, "Model", "Mode")
            assertFalse("category=$key should match EFFORT", p1.missingTarget)
            assertTrue(p1.groups.single().matchesTarget)

            val byId = AcpRuntimeInfo(
                configOptions = listOf(
                    AcpConfigOption(id = key, name = "Opt", category = null, currentValue = "high", options = listOf(AcpChoice("high", "High"))),
                ),
            )
            val p2 = resolveCliSessionOptions(cli, byId, null, CliInput.Local.EFFORT, "Model", "Mode")
            assertFalse("id=$key should match EFFORT", p2.missingTarget)
            assertTrue(p2.groups.single().matchesTarget)
        }

        // Non-option targets (/restart, /status, /login, null) never set missingTarget even with empty groups
        for (target in listOf(CliInput.Local.RESTART, CliInput.Local.STATUS, CliInput.Local.LOGIN, null)) {
            val proj = resolveCliSessionOptions(cli, null, null, target, "Model", "Mode")
            assertFalse("target=$target must not trigger missingTarget", proj.missingTarget)
        }

        // Non-blank probeError forces autoExpand even when groups are populated
        val live = AcpRuntimeInfo(models = listOf(AcpChoice("m1", "Model 1")), currentModelId = "m1")
        val errored = resolveCliSessionOptions(cli, live, null, null, "Model", "Mode", probeError = "timeout")
        assertTrue(errored.autoExpandSessionOptions)
    }

    @Test
    fun `buildCliDefaultUpdate preserves legacy modelId and modeId in cached configOptions mode`() {
        val cachedWithConfigOpts = CliAgentCatalog(
            agentId = CliAgent.AGY,
            hostKey = "ws-1",
            configOptions = listOf(
                AcpConfigOption("model_opt", "Model", "model", "default", listOf(AcpChoice("gemini-3", "Gemini 3"))),
                AcpConfigOption("mode_opt", "Mode", "mode", "ask", listOf(AcpChoice("agent", "Agent"))),
                AcpConfigOption("thought_level", "Thinking", "thought_level", "medium", listOf(AcpChoice("high", "High"))),
            ),
        )
        // Legacy session carrying modelId/modeId alongside configValues
        val legacySession = ConversationCliSession(
            agentId = CliAgent.AGY,
            modelId = "gemini-3",
            modeId = "agent",
            configValues = mapOf("thought_level" to "high"),
        )
        val mapped = buildCliDefaultUpdate(legacySession, liveRuntime = null, cachedCatalog = cachedWithConfigOpts)
        assertNull(mapped.modelId)
        assertNull(mapped.modeId)
        assertEquals(
            mapOf("model_opt" to "gemini-3", "mode_opt" to "agent", "thought_level" to "high"),
            mapped.configValues,
        )

        // Live configOptions wins over cli fields
        val liveConfig = AcpRuntimeInfo(
            configOptions = listOf(
                AcpConfigOption("model", "Model", "model", "claude-opus-4", listOf(AcpChoice("claude-opus-4", "Claude Opus 4"))),
                AcpConfigOption("empty", "Empty", null, "", listOf(AcpChoice("a", "A"))),
            ),
        )
        val liveDraft = buildCliDefaultUpdate(legacySession, liveRuntime = liveConfig, cachedCatalog = cachedWithConfigOpts)
        assertNull(liveDraft.modelId)
        assertNull(liveDraft.modeId)
        assertEquals(mapOf("model" to "claude-opus-4"), liveDraft.configValues)

        // Live legacy models/modes
        val liveLegacy = AcpRuntimeInfo(
            models = listOf(AcpChoice("gpt-5", "GPT-5")),
            currentModelId = "gpt-5",
            modes = listOf(AcpChoice("code", "Code")),
            currentModeId = "code",
        )
        val legacyLiveDraft = buildCliDefaultUpdate(
            ConversationCliSession(agentId = CliAgent.DROID),
            liveRuntime = liveLegacy,
            cachedCatalog = null,
        )
        assertEquals("gpt-5", legacyLiveDraft.modelId)
        assertEquals("code", legacyLiveDraft.modeId)
    }

    @Test
    fun `resolveCockpitSubtitleParts stays honest across pure-chat, non-agy, ordinary, orphan, and local states`() {
        val agyCli = ConversationCliSession(agentId = CliAgent.AGY)
        val droidCli = ConversationCliSession(agentId = CliAgent.DROID)

        // Remote or missing workspace -> hidden
        assertEquals(
            emptyList<String>(),
            resolveCockpitSubtitleParts(true, "ws-1", false, "Novel", agyCli, agyAgent, "纯聊隔离", "原生对齐", "运行中"),
        )
        assertEquals(
            emptyList<String>(),
            resolveCockpitSubtitleParts(false, null, false, "Novel", agyCli, agyAgent, "纯聊隔离", "原生对齐", "运行中"),
        )

        // Pure chat + AGY -> includes 原生对齐 + status
        assertEquals(
            listOf("纯聊隔离", "原生对齐", "运行中"),
            resolveCockpitSubtitleParts(false, "shared", true, null, agyCli, agyAgent, "纯聊隔离", "原生对齐", "运行中"),
        )

        // Pure chat + non-AGY (Droid) -> never claims 原生对齐
        assertEquals(
            listOf("纯聊隔离", "空闲"),
            resolveCockpitSubtitleParts(false, "shared", true, null, droidCli, droidAgent, "纯聊隔离", "原生对齐", "空闲"),
        )

        // Pure chat + ordinary chat (cli == null) -> only 纯聊隔离
        assertEquals(
            listOf("纯聊隔离"),
            resolveCockpitSubtitleParts(false, "shared", true, null, null, null, "纯聊隔离", "原生对齐", "空闲"),
        )

        // Pure chat + orphan custom CLI (cli != null, selected == null) -> only 纯聊隔离
        assertEquals(
            listOf("纯聊隔离"),
            resolveCockpitSubtitleParts(false, "shared", true, null, agyCli.copy(agentId = "custom:gone"), null, "纯聊隔离", "原生对齐", "未启动"),
        )

        // Local workspace + AGY -> workspace name + status (no pure chat, no native tag in header)
        assertEquals(
            listOf("我的小说", "运行中"),
            resolveCockpitSubtitleParts(false, "ws-1", false, "我的小说", agyCli, agyAgent, "纯聊隔离", "原生对齐", "运行中"),
        )

        // Local workspace + ordinary chat -> only workspace name
        assertEquals(
            listOf("我的小说"),
            resolveCockpitSubtitleParts(false, "ws-1", false, "我的小说", null, null, "纯聊隔离", "原生对齐", null),
        )
    }
}

package me.rerere.rikkihub.data.datastore

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ccdisguise.ClaudeCodeDisguiseConfig
import me.rerere.ai.claudelife.CacheKeepAliveConfig
import me.rerere.ai.provider.CustomHeader
import me.rerere.rikkihub.data.ai.CompressionConfig
import me.rerere.rikkihub.data.ai.MemoryDreamConfig
import me.rerere.rikkihub.data.ai.ProviderSpendLimit
import me.rerere.rikkihub.data.ai.mcp.McpServerConfig
import me.rerere.rikkihub.data.ai.polish.PromptPolishConfig
import me.rerere.rikkihub.data.ai.qubagu.QubaguConfig
import me.rerere.rikkihub.data.ai.tools.ToolExecutionConfig
import me.rerere.rikkihub.data.ai.tools.ToolOverride
import me.rerere.rikkihub.data.ai.tuiqiao.TuiqiaoConfig
import me.rerere.rikkihub.data.ai.zaizao.ZaizaoConfig
import me.rerere.rikkihub.data.assistive.AssistiveBallConfig
import me.rerere.rikkihub.data.cli.CliAgentDefaultConfig
import me.rerere.rikkihub.data.cli.CliEnvOverride
import me.rerere.rikkihub.data.cli.CliHistoryPrompt
import me.rerere.rikkihub.data.cli.CustomCliAgentConfig
import me.rerere.rikkihub.data.model.Dice
import me.rerere.rikkihub.data.model.Lorebook
import me.rerere.rikkihub.data.model.QuickMessage
import me.rerere.rikkihub.data.model.Tag
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.sync.s3.S3Config
import me.rerere.rikkihub.ui.theme.CustomTheme
import me.rerere.search.SearchCommonOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

/**
 * Verifies S5 (`RawJsonMemo` full coverage across all JSON preference keys) and C-3
 * (`publishedSnapshots` 64-version CAS retention).
 */
class PreferencesStoreMemoCoverageTest {

    private suspend fun fixture(
        block: suspend (
            store: SettingsStore,
            dataStore: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>,
        ) -> Unit,
    ) {
        val root = Files.createTempDirectory("prefs-memo-coverage-").toFile()
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        val dataStore = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(root, "settings.preferences_pb") },
        )
        val runtime = MutationRuntime(File(root, "runtime"), File(root, "restore.marker"))
        val store = SettingsStore.forTesting(dataStore, runtime, scope)
        try {
            block(store, dataStore)
        } finally {
            job.cancelAndJoin()
            root.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun togglingBoolean100TimesDoesNotReDeserializeUnchangedJsonKeys() = runBlocking<Unit> {
        fixture { store, _ ->
            val modelId = Uuid.random()
            val deletedAssistantId = Uuid.random()
            val providerId = Uuid.random()
            store.update { current ->
                current.copy(
                    favoriteModels = listOf(modelId),
                    toolOverrides = mapOf("search" to ToolOverride(name = "Find", description = "Search web")),
                    deletedAssistantIds = setOf(deletedAssistantId),
                    assistantTags = listOf(Tag(id = Uuid.random(), name = "work")),
                    customThemes = listOf(CustomTheme(name = "Ocean")),
                    assistiveBall = AssistiveBallConfig(enabled = true),
                    displaySetting = DisplaySetting(userNickname = "Rriver", showLineNumbers = true),
                    networkSetting = NetworkSetting(userAgent = "RikkiTest/1.0"),
                    searchCommonOptions = SearchCommonOptions(resultSize = 15),
                    mcpServers = listOf(McpServerConfig.SseTransportServer(url = "https://example.invalid/sse")),
                    webDavConfig = WebDavConfig(url = "https://dav.example.invalid", username = "u"),
                    s3Config = S3Config(endpoint = "https://s3.example.invalid", bucket = "b1"),
                    uploadS3Config = S3Config(endpoint = "https://upload.example.invalid", bucket = "b2"),
                    lorebooks = listOf(Lorebook(name = "Book")),
                    quickMessages = listOf(QuickMessage(title = "Hi", content = "Hello")),
                    notePresets = listOf(QuickMessage(title = "Note", content = "Check this")),
                    dice = listOf(Dice(name = "d20")),
                    backupReminderConfig = BackupReminderConfig(enabled = true, intervalDays = 14),
                    ccDisguiseConfig = ClaudeCodeDisguiseConfig(autoUserId = "stable-user"),
                    cacheKeepAliveConfig = CacheKeepAliveConfig(enabled = true, intervalSeconds = 120),
                    toolExecution = ToolExecutionConfig(parallel = true, maxParallel = 4),
                    tuiqiao = TuiqiaoConfig(candidateCount = 5),
                    zaizao = ZaizaoConfig(includeAfter = false),
                    qubagu = QubaguConfig(enabled = true, merge = true),
                    promptPolish = PromptPolishConfig(includeContext = true),
                    memoryDream = MemoryDreamConfig(autoDream = false, idleMinutes = 20),
                    compression = CompressionConfig(triggerPercent = 75, keepRecent = 8),
                    providerSpendLimits = mapOf(providerId to ProviderSpendLimit(limit = 9.5, since = 1000L)),
                    customCliAgents = listOf(CustomCliAgentConfig(name = "Custom", executable = "cli")),
                    builtInCliEnvOverrides = listOf(CliEnvOverride(id = "agy", envVars = listOf(CustomHeader("FOO", "bar")))),
                    cliAgentDefaults = listOf(CliAgentDefaultConfig(id = "agy", modelId = "gemini")),
                    cliHistoryPrompt = CliHistoryPrompt(enabled = false, guide = "short"),
                )
            }

            // Warm every memo from the persisted Preferences snapshot (the write itself caches lastCommitted,
            // so one unrelated toggle forces decodeSettings() to populate every KeyJsonMemo from disk).
            store.update { it.copy(developerMode = !it.developerMode) }
            val baseline = store.settingsSnapshot()
            val countsBefore = store.jsonMemoDecodeCountsForTest()
            // Every populated key must have been decoded at least once.
            val unchangedKeys = listOf(
                SettingsStore.FAVORITE_MODELS,
                SettingsStore.TOOL_OVERRIDES,
                SettingsStore.DELETED_ASSISTANT_IDS,
                SettingsStore.ASSISTANT_TAGS,
                SettingsStore.CUSTOM_THEMES,
                SettingsStore.ASSISTIVE_BALL_CONFIG,
                SettingsStore.DISPLAY_SETTING,
                SettingsStore.NETWORK_SETTING,
                SettingsStore.SEARCH_SERVICES,
                SettingsStore.SEARCH_COMMON,
                SettingsStore.MCP_SERVERS,
                SettingsStore.WEBDAV_CONFIG,
                SettingsStore.S3_CONFIG,
                SettingsStore.UPLOAD_S3_CONFIG,
                SettingsStore.MEDIA_GENERATION_PROVIDERS,
                SettingsStore.TTS_PROVIDERS,
                SettingsStore.ASR_PROVIDERS,
                SettingsStore.LOREBOOKS,
                SettingsStore.PROVIDERS,
                SettingsStore.ASSISTANTS,
                SettingsStore.PROMPT_LIBRARY,
                SettingsStore.TAVERN_SETTINGS,
                SettingsStore.PROMPT_TEMPLATES,
                SettingsStore.APPEARANCE,
                SettingsStore.QUICK_MESSAGES,
                SettingsStore.NOTE_PRESETS,
                SettingsStore.DICE,
                SettingsStore.BACKUP_REMINDER_CONFIG,
                SettingsStore.CC_DISGUISE_CONFIG,
                SettingsStore.CACHE_KEEP_ALIVE_CONFIG,
                SettingsStore.TOOL_EXECUTION_CONFIG,
                SettingsStore.TUIQIAO_CONFIG,
                SettingsStore.ZAIZAO_CONFIG,
                SettingsStore.QUBAGU_CONFIG,
                SettingsStore.PROMPT_POLISH_CONFIG,
                SettingsStore.MEMORY_DREAM_CONFIG,
                SettingsStore.COMPRESSION_CONFIG,
                SettingsStore.PROVIDER_SPEND_LIMITS,
                SettingsStore.CUSTOM_CLI_AGENTS,
                SettingsStore.BUILT_IN_CLI_ENV_OVERRIDES,
                SettingsStore.CLI_AGENT_DEFAULTS,
                SettingsStore.CLI_HISTORY_PROMPT,
            )
            for (key in unchangedKeys) {
                assertTrue("expected key ${key.name} to be tracked", key.name in countsBefore)
                assertTrue("expected key ${key.name} to be decoded once during warmup", (countsBefore[key.name] ?: 0) >= 1)
            }

            // Toggle an unrelated boolean 100 consecutive times.
            repeat(100) {
                store.update { it.copy(developerMode = !it.developerMode) }
            }
            val after = store.settingsSnapshot()
            val countsAfter = store.jsonMemoDecodeCountsForTest()

            for (key in unchangedKeys) {
                assertEquals(
                    "JSON key ${key.name} must NOT re-deserialize during 100 unrelated boolean toggles",
                    countsBefore[key.name],
                    countsAfter[key.name],
                )
            }
            // Unchanged decoded instances remain pointer-identical across all 100 edits.
            assertSame(baseline.toolOverrides, after.toolOverrides)
            assertSame(baseline.mcpServers, after.mcpServers)
            assertSame(baseline.qubagu, after.qubagu)
            assertSame(baseline.quickMessages, after.quickMessages)
            assertSame(baseline.notePresets, after.notePresets)
            assertSame(baseline.dice, after.dice)
            assertSame(baseline.providerSpendLimits, after.providerSpendLimits)
            assertSame(baseline.displaySetting, after.displaySetting)
            assertSame(baseline.networkSetting, after.networkSetting)
            assertSame(baseline.compression, after.compression)
            assertSame(baseline.cliHistoryPrompt, after.cliHistoryPrompt)
        }
    }

    @Test(timeout = 20_000)
    fun corruptFallbackJsonKeyReturnsDefaultWithoutOverwritingCachedGoodEntry() = runBlocking<Unit> {
        fixture { store, dataStore ->
            val expectedQubagu = QubaguConfig(enabled = true, merge = true, mergeMaxChars = 640)
            store.update { it.copy(qubagu = expectedQubagu) }
            // Trigger one decode pass so qubaguMemo caches the persisted validRaw.
            store.update { it.copy(developerMode = !it.developerMode) }
            val loaded = store.settingsSnapshot()
            assertEquals(expectedQubagu, loaded.qubagu)

            val validRaw = checkNotNull(dataStore.data.first()[SettingsStore.QUBAGU_CONFIG])
            val decodesAfterGood = store.jsonMemoDecodeCountsForTest().getValue(SettingsStore.QUBAGU_CONFIG.name)

            // Inject corrupt JSON directly into DataStore and let both settingsFlow and snapshot observe it.
            dataStore.edit { it[SettingsStore.QUBAGU_CONFIG] = "{not-valid-json" }
            store.settingsFlow.first { it.qubagu == QubaguConfig() }
            val corruptRead = store.settingsSnapshot()
            assertEquals(
                "corrupt fallback key must return default, never stale previous value",
                QubaguConfig(),
                corruptRead.qubagu,
            )
            val decodesAfterCorrupt = store.jsonMemoDecodeCountsForTest().getValue(SettingsStore.QUBAGU_CONFIG.name)
            assertTrue(
                "corrupt JSON must attempt decode (not return stale cached good entry)",
                decodesAfterCorrupt > decodesAfterGood,
            )

            // Restore the exact prior valid raw JSON: cached good entry must still be intact (0 extra decodes).
            dataStore.edit { it[SettingsStore.QUBAGU_CONFIG] = validRaw }
            store.settingsFlow.first { it.qubagu == expectedQubagu }
            val restoredRead = store.settingsSnapshot()
            assertEquals(expectedQubagu, restoredRead.qubagu)
            assertSame(loaded.qubagu, restoredRead.qubagu)
            assertEquals(
                decodesAfterCorrupt,
                store.jsonMemoDecodeCountsForTest().getValue(SettingsStore.QUBAGU_CONFIG.name),
            )
        }
    }

    @Test(timeout = 20_000)
    fun removingJsonKeyClearsCachedReferenceAndTriggersFreshDecodeOnRestore() = runBlocking<Unit> {
        fixture { store, dataStore ->
            store.update {
                it.copy(
                    quickMessages = listOf(QuickMessage(title = "Saved", content = "Text")),
                    notePresets = listOf(QuickMessage(title = "Preset", content = "Body")),
                )
            }
            // Trigger one decode pass so quickMessagesMemo & notePresetsMemo populate from persisted Preferences.
            store.update { it.copy(developerMode = !it.developerMode) }
            val initial = store.settingsSnapshot()
            assertEquals(1, initial.quickMessages.size)
            assertEquals(1, initial.notePresets?.size)
            assertTrue(store.isJsonMemoCachedForTest(SettingsStore.QUICK_MESSAGES.name))
            assertTrue(store.isJsonMemoCachedForTest(SettingsStore.NOTE_PRESETS.name))

            val savedQuickRaw = checkNotNull(dataStore.data.first()[SettingsStore.QUICK_MESSAGES])
            val savedNoteRaw = checkNotNull(dataStore.data.first()[SettingsStore.NOTE_PRESETS])
            val quickDecodesBefore = store.jsonMemoDecodeCountsForTest().getValue(SettingsStore.QUICK_MESSAGES.name)
            val noteDecodesBefore = store.jsonMemoDecodeCountsForTest().getValue(SettingsStore.NOTE_PRESETS.name)

            // Removing the preference keys must drop the cached memo references.
            dataStore.edit {
                it.remove(SettingsStore.QUICK_MESSAGES)
                it.remove(SettingsStore.NOTE_PRESETS)
            }
            val removed = store.settingsSnapshot()
            assertTrue(removed.quickMessages.isEmpty())
            assertNull(removed.notePresets)
            assertFalse(store.isJsonMemoCachedForTest(SettingsStore.QUICK_MESSAGES.name))
            assertFalse(store.isJsonMemoCachedForTest(SettingsStore.NOTE_PRESETS.name))

            // Writing the exact same raw JSON back requires a fresh decode because the old reference was cleared.
            dataStore.edit {
                it[SettingsStore.QUICK_MESSAGES] = savedQuickRaw
                it[SettingsStore.NOTE_PRESETS] = savedNoteRaw
            }
            val restored = store.settingsSnapshot()
            assertEquals(1, restored.quickMessages.size)
            assertEquals(1, restored.notePresets?.size)
            assertTrue(store.isJsonMemoCachedForTest(SettingsStore.QUICK_MESSAGES.name))
            assertTrue(store.isJsonMemoCachedForTest(SettingsStore.NOTE_PRESETS.name))
            assertEquals(
                quickDecodesBefore + 1,
                store.jsonMemoDecodeCountsForTest().getValue(SettingsStore.QUICK_MESSAGES.name),
            )
            assertEquals(
                noteDecodesBefore + 1,
                store.jsonMemoDecodeCountsForTest().getValue(SettingsStore.NOTE_PRESETS.name),
            )
        }
    }

    @Test(timeout = 30_000)
    fun publishedSnapshotsRetains64VersionCasSemanticsAndRejectsEvictedOrStaleEpoch() = runBlocking<Unit> {
        fixture { store, _ ->
            // Seed initial snapshot and confirm a base 63 versions old is still retained (64 total in LinkedHashMap).
            val baseWithin64 = store.settingsSnapshot()
            repeat(63) {
                store.update { it.copy(developerMode = !it.developerMode) }
            }
            store.update(baseWithin64.copy(titlePrompt = "merged-within-64"))
            assertEquals("merged-within-64", store.settingsSnapshot().titlePrompt)

            // Now push a snapshot out past the 64-entry window (65th version) -> must throw MutationConflictException.
            val evictedBase = store.settingsSnapshot()
            repeat(64) {
                store.update { it.copy(developerMode = !it.developerMode) }
            }
            assertThrows(MutationConflictException::class.java) {
                runBlocking { store.update(evictedBase.copy(titlePrompt = "should-conflict")) }
            }
            assertEquals("merged-within-64", store.settingsSnapshot().titlePrompt)

            // Epoch replacement via import invalidates older snapshots even if revision count is small.
            val preImport = store.settingsSnapshot()
            store.replaceForImport(preImport.copy(titlePrompt = "imported-epoch"))
            assertThrows(MutationConflictException::class.java) {
                runBlocking { store.update(preImport.copy(ocrPrompt = "stale-epoch")) }
            }
            assertEquals("imported-epoch", store.settingsSnapshot().titlePrompt)
        }
    }
}

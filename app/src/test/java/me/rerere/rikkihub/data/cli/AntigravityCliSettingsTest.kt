package me.rerere.rikkihub.data.cli

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.withAssistantModel
import me.rerere.rikkihub.data.mutation.MutationRuntime
import kotlinx.coroutines.test.runTest
import me.rerere.ai.provider.CliEffortOption
import me.rerere.ai.provider.CliModelInfo
import me.rerere.ai.provider.CliVision
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.ProviderSetting.AntigravityCli
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.ai.TranslationHandler
import me.rerere.rikkihub.data.ai.transformers.OcrFailureException
import me.rerere.rikkihub.data.ai.transformers.checkedOcr
import me.rerere.rikkihub.data.ai.transformers.cliOcrKey
import me.rerere.rikkihub.data.ai.tuiqiao.TuiqiaoConfig
import me.rerere.rikkihub.data.datastore.DEFAULT_AUTO_MODEL_ID
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.isNotConfigured
import me.rerere.rikkihub.data.datastore.reconcileCliEfforts
import me.rerere.rikkihub.data.sync.portableCliSettings
import me.rerere.rikkihub.data.workspace.SharedRuntimeMeta
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds
import me.rerere.rikkihub.service.titleSelection
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import kotlin.uuid.Uuid

class AntigravityCliSettingsTest {
    @get:Rule val temp = TemporaryFolder()
    private val high = CliModelInfo(listOf(CliEffortOption("high", "高")), "high", CliVision.UNKNOWN, true)
    private val cli = AntigravityCli(hostId = "local-only", generation = "gen-local", sourceRevision = "login-change")
        .withCatalog(linkedMapOf("native" to ("Native" to high), "native-low" to ("Other" to CliModelInfo())))
    private val model = cli.models.first()
    private val settings = Settings(providers = listOf(cli), chatModelId = model.id, chatCliEffort = "high",
        titleModelId = model.id, titleCliEffort = "high", translateModeId = model.id, translateCliEffort = "low",
        tuiqiao = TuiqiaoConfig(defaultModelId = model.id, defaultCliEffort = "high"))

    @Test fun newInstallIsEmptyAndDoesNotReplaceOAuthOrAutoSelection() {
        val initial = Settings()
        assertTrue(initial.cliProvider().enabled)
        assertTrue(initial.cliProvider().models.isEmpty())
        assertTrue(initial.isNotConfigured())
        assertNotEquals(initial.providers.filterIsInstance<ProviderSetting.Antigravity>().single().id, initial.cliProvider().id)
        assertNotEquals(DEFAULT_AUTO_MODEL_ID, model.id)
        val runtime = AcpRuntimeInfo(
            configOptions = listOf(AcpConfigOption("family", "model", "model", "native", listOf(AcpChoice("native", "Native")))),
            models = listOf(AcpChoice("native-high", "H"), AcpChoice("native-low", "L")))
        assertEquals(listOf("native"), runtime.cliModels.map { it.id })
        assertEquals(2, runtime.copy(configOptions = emptyList()).cliModels.size)
    }

    @Test fun removedModelAndLostEffortKeepStableReferencesUntilUserSelectsDefault() {
        val updated = cli.withCatalog(mapOf("native" to ("Native 2" to CliModelInfo())))
        val after = settings.copy(providers = listOf(updated)).reconcileCliEfforts(settings)
        assertEquals(model.id, after.findModelById(model.id)?.id)
        assertEquals("high", after.titleCliEffort)
        assertEquals("思考档位已下架", updated.unavailableReason("native", after.titleCliEffort))
        assertEquals("型号已下架", updated.unavailableReason("native-low", null))
        assertNotNull(after.findModelById(cli.models.last().id))
        val fixed = after.copy(titleCliEffort = updated.resetUnavailableEffort("native", after.titleCliEffort)).reconcileCliEfforts(after)
        assertNull(updated.unavailableReason("native", fixed.titleCliEffort))
        assertEquals("high", fixed.chatCliEffort)
        assertEquals("low", fixed.translateCliEffort)
        assertNull(after.copy(chatModelId = cli.models.last().id).reconcileCliEfforts(after).chatCliEffort)
    }

    @Test fun backupKeepsUserSelectionsAndOrderButNoHostOrDiscovery() {
        val exported = settings.copy(builtInCliEnvOverrides = listOf(
            CliEnvOverride(CliAgent.AGY, listOf(CustomHeader("GEMINI_API_KEY", "private-key-placeholder"),
                CustomHeader("LANG", "zh_CN.UTF-8"))),
        )).portableCliSettings()
        assertEquals("LANG", exported.builtInCliEnvOverrides.single().envVars.single().name)
        val raw = JsonInstant.encodeToString(exported)
        for (secret in listOf("local-only","gen-local","login-change","private-key-placeholder","toolHandoff\":true")) assertFalse(secret, secret in raw)
        val restored = JsonInstant.decodeFromString<Settings>(raw)
        val provider = restored.cliProvider()
        assertTrue(provider.needsBinding)
        assertTrue(provider.catalog.isEmpty())
        assertNull(provider.hostId)
        assertEquals(cli.models.map { it.id }, provider.models.map { it.id })
        assertEquals(settings.titleModelId, restored.titleModelId)
        assertEquals(settings.translateCliEffort, restored.translateCliEffort)
        assertEquals(settings.tuiqiao, restored.tuiqiao)
        val shared = CliHost(WorkspaceRuntimeIds.SHARED_CLI_HOST_ID, true, true)
        val local = CliHost("local", true, false)
        assertEquals(shared.id, chooseCliHost(listOf(local, shared), false))
        assertEquals(local.id, chooseCliHost(listOf(shared.copy(hasLogin = false), local), false))
        assertEquals(shared.id, chooseCliHost(listOf(shared), true))
        assertNull(chooseCliHost(listOf(shared, local), true))
    }

    @Test fun titleSelectionSurvivesUnrelatedChangesButDetectsStaleSourceOrTemplate() {
        val selected = settings.copy(enableDeepSeekTitle = true, fastModelId = cli.models.last().id)
        assertEquals(model.id, selected.titleSelection()?.id)
        assertEquals(settings.titleSelection(), selected.titleSelection())
        assertNotEquals(selected.titleSelection(), selected.copy(titlePrompt = "edited").titleSelection())
        assertNotEquals(selected.titleSelection(), selected.copy(providers = listOf(cli.copy(sourceRevision = "other"))).titleSelection())
        assertNull(selected.copy(titleModelId = null).titleSelection())
    }

    @Test fun disabledSavedVisionAndExplicitlySelectedUnknownParentAreUsable() {
        val hidden = settings.copy(providers = listOf(cli.copy(enabled = false)))
        assertEquals(model.id, TranslationHandler.resolveScreenshotVisionModel(hidden).first.id)
        assertEquals(model.id, TranslationHandler.resolveScreenshotVisionModel(hidden.copy(translateVisionModelId = model.id)).first.id)
        val noVision = cli.copy(catalog = mapOf("native" to high.copy(vision = CliVision.UNSUPPORTED)))
        assertTrue(runCatching { TranslationHandler.resolveScreenshotVisionModel(settings.copy(providers = listOf(noVision))) }.isFailure)
    }

    @Test fun ocrIdentitySeparatesEveryInputAndZeroWritesOnBlankOrFailure() = runTest {
        fun key(bytes: ByteArray = byteArrayOf(1), id: Uuid = model.id, effort: String? = null,
                prompt: String = "read", source: AntigravityCli = cli) = cliOcrKey(bytes, id, effort, prompt, source)
        assertEquals(7, setOf(key(), key(byteArrayOf(2)), key(id = cli.models.last().id), key(effort = "low"),
            key(prompt = "other"), key(source = cli.copy(generation = "new")), key(source = cli.copy(sourceRevision = "next"))).size)
        val messages = listOf(UIMessage.user("keep me"))
        val cache = mutableMapOf<String, String>()
        for (action in listOf<suspend () -> String>({ " " }, { error("429") }, { throw CancellationException() })) {
            val failure = runCatching { cache[key()] = checkedOcr(messages, model.id, action) }.exceptionOrNull()
            assertTrue(failure is CancellationException || failure is OcrFailureException && failure.originalMessages === messages)
        }
        val failure = runCatching { checkedOcr(messages, model.id) { error("请登录 Antigravity CLI") } }.exceptionOrNull()
        assertEquals("图片识字未完成：请登录 Antigravity CLI", failure?.message)
        assertTrue(cache.isEmpty())
        cache[key()] = checkedOcr(messages, model.id) { "real" }
        assertEquals("real", cache[key()])
    }

    @Test fun pooledCleanupOnlyRemovesTheClosedChannelAndRefusesLinkedParents() {
        val profile = temp.newFolder("pool")
        val data = profile.resolve("antigravity-cli")
        listOf("conversations/a.pb", "conversations/b.pb", "brain/a/x", "brain/b/y").forEach {
            data.resolve(it).apply { parentFile.mkdirs(); writeText("material") }
        }
        assertTrue(clearCliSession(profile, "a"))
        assertFalse(data.resolve("conversations/a.pb").exists())
        assertFalse(data.resolve("brain/a").exists())
        assertTrue(data.resolve("conversations/b.pb").exists())
        assertTrue(data.resolve("brain/b/y").exists())
        val linked = temp.newFolder("linked")
        java.nio.file.Files.createSymbolicLink(linked.resolve("antigravity-cli").toPath(), data.toPath())
        assertFalse(clearCliSession(linked, "b"))
        assertTrue(data.resolve("brain/b/y").exists())
    }

    @Test fun preferencesRoundTripAndStaleUnrelatedSavePreserveEachSlot() = runBlocking {
        val root = temp.newFolder("store")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val data = PreferenceDataStoreFactory.create(scope = scope) { root.resolve("settings.preferences_pb") }
            val store = SettingsStore.forTesting(data, MutationRuntime(root.resolve("runtime"), root.resolve("restore")), scope)
            val stale = store.settingsSnapshot()
            val assistant = stale.assistants.first().id
            store.update { initial ->
                initial.copy(
                    providers = initial.providers.map { if (it is AntigravityCli) cli else it },
                    chatModelId = model.id, chatCliEffort = "high",
                    titleModelId = model.id, titleCliEffort = "high",
                    translateModeId = model.id, translateCliEffort = null,
                    tuiqiao = settings.tuiqiao,
                ).withAssistantModel(assistant, model.id, "high")
            }
            store.update(stale.copy(titlePrompt = "changed independently"))
            val saved = store.settingsSnapshot()
            assertEquals("changed independently", saved.titlePrompt)
            assertEquals("high", saved.chatCliEffort)
            assertEquals("high", saved.titleCliEffort)
            assertNull(saved.translateCliEffort)
            assertEquals(settings.tuiqiao, saved.tuiqiao)
            assertEquals("high", saved.assistants.single { it.id == assistant }.chatCliEffort)
            assertEquals(cli.catalog, saved.cliProvider().catalog)
            store.update { it.copy(titleModelId = null) }
            val reset = store.settingsSnapshot()
            assertNull(reset.titleModelId)
            assertNull(reset.titleCliEffort)
            assertEquals("high", reset.chatCliEffort)
        } finally { scope.cancel() }
    }

    @Test fun privateSweepDoesNotTouchLiveTasksOrLinkedLoginAndRecoversAfterCrash() {
        val root = temp.newFolder("no-backup")
        val real = temp.newFolder("login")
        val marker = real.resolve("auth").apply { writeText("outside") }
        val files = CliTaskFiles(root)
        val first = files.create()
        val other = files.create()
        first.resolve("image").writeText("sensitive")
        Files.createSymbolicLink(first.resolve("link").toPath(), real.toPath())
        files.sweep()
        assertTrue(first.isDirectory && other.isDirectory)
        files.release(first)
        assertTrue(!first.exists() && other.exists() && marker.isFile)
        CliTaskFiles(root).sweep()
        assertFalse(other.exists())
        assertTrue(marker.isFile)
    }

    @Test fun sharedRuntimeMetaReadWithoutPersistedFileRemainsStableAndTracksReplacement() {
        val base = temp.newFolder("runtimes")
        assertEquals(SharedRuntimeMeta.read(base).runtimeGeneration, SharedRuntimeMeta.read(base).runtimeGeneration)
        val shared = base.resolve("shared").apply { mkdirs() }
        val initial = SharedRuntimeMeta.read(base).runtimeGeneration
        assertEquals(initial, SharedRuntimeMeta.read(base).runtimeGeneration)
        shared.resolve(".rikkihub-agy").mkdirs()
        shared.setLastModified(shared.lastModified() + 10_000L)
        assertEquals(initial, SharedRuntimeMeta.read(base).runtimeGeneration)
        val trash = base.resolve("shared.trash")
        assertTrue(shared.renameTo(trash))
        base.resolve("shared").mkdirs()
        assertNotEquals(initial, SharedRuntimeMeta.read(base).runtimeGeneration)
        SharedRuntimeMeta.writeAtomic(base, SharedRuntimeMeta(runtimeGeneration = "explicit-gen"))
        assertEquals("explicit-gen", SharedRuntimeMeta.read(base).runtimeGeneration)
    }
}

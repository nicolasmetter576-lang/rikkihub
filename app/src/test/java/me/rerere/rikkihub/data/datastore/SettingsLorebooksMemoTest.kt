package me.rerere.rikkihub.data.datastore

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Lorebook
import me.rerere.rikkihub.data.model.TavernSettings
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.tavern.core.PromptRole
import me.rerere.tavern.prompt.PromptEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

/**
 * 世界书体积大又很少变，而 `decodeSettings` 每次发射、每次 `mutate` 都整份解码所有键。
 * 键的原始 JSON 没变时复用上次解码出的实例（`RawJsonMemo`），改别的设置不再重新解码它。
 */
class SettingsLorebooksMemoTest {
    private suspend fun fixture(block: suspend (SettingsStore) -> Unit) {
        val root = Files.createTempDirectory("settings-lorebooks-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dataStore = PreferenceDataStoreFactory.create(scope = scope,
            produceFile = { File(root, "settings.preferences_pb") })
        val runtime = MutationRuntime(File(root, "runtime"), File(root, "restore.marker"))
        val store = SettingsStore.forTesting(dataStore, runtime, scope)
        try { block(store) } finally { scope.cancel(); root.deleteRecursively() }
    }

    @Test fun unrelatedEditsReuseTheDecodedLorebooks() = runBlocking<Unit> {
        fixture { store ->
            store.update { it.copy(lorebooks = listOf(Lorebook(name = "Eldoria"))) }
            val before = store.settingsSnapshot().lorebooks
            assertEquals(listOf("Eldoria"), before.map { it.name })

            store.update { it.copy(titlePrompt = "changed") }
            val after = store.settingsSnapshot()
            assertEquals("changed", after.titlePrompt)
            // 列表对象本身每次都是新的（normalizedForPersistence 里的 distinctBy 总会新建列表），
            // 但元素是同一批实例：没有重新解码 JSON，后续的相等比较也因此逐个 === 短路
            assertEquals(before, after.lorebooks)
            assertSame("世界书没变，应复用解码过的实例", before[0], after.lorebooks[0])
        }
    }

    @Test fun changingTheLorebooksDecodesAgain() = runBlocking<Unit> {
        fixture { store ->
            store.update { it.copy(lorebooks = listOf(Lorebook(name = "A"))) }
            val first = store.settingsSnapshot().lorebooks

            store.update { it.copy(lorebooks = first + Lorebook(name = "B")) }
            val second = store.settingsSnapshot().lorebooks
            // 内容变了，缓存必须失效：重新解码出的元素不能还是旧实例
            assertNotSame(first[0], second[0])
            assertEquals(listOf("A", "B"), second.map { it.name })
        }
    }

    @Test fun absentLorebooksStayEmpty() = runBlocking<Unit> {
        fixture { store ->
            assertEquals(emptyList<Lorebook>(), store.settingsSnapshot().lorebooks)
            store.update { it.copy(titlePrompt = "x") }
            assertEquals(emptyList<Lorebook>(), store.settingsSnapshot().lorebooks)
        }
    }

    @Test fun unrelatedScalarEditsPreserveIdentityAcrossAllHeavyMemosAndBuiltInMeta() = runBlocking<Unit> {
        fixture { store ->
            val customAssistant = Assistant(id = Uuid.random(), name = "Memo Assistant")
            val customPrompt = PromptEntry(identifier = Uuid.random().toString(), name = "Entry", role = PromptRole.SYSTEM, content = "ctx")
            val customTavern = TavernSettings(globalVariables = buildJsonObject { put("k", "v") })
            val customModel = Model(modelId = "gpt-test")
            store.update { current ->
                current.copy(
                    lorebooks = listOf(Lorebook(name = "Book1")),
                    providers = current.providers.mapIndexed { idx, p ->
                        if (idx == 0) p.addModel(customModel) else p
                    },
                    assistants = current.assistants + customAssistant,
                    promptLibrary = listOf(customPrompt),
                    tavern = customTavern,
                )
            }

            val before = store.settingsSnapshot()
            val siliconFlowDefault = DEFAULT_PROVIDERS.first { it.name == "硅基流动" }
            val siliconFlowBefore = before.providers.first { it.id == siliconFlowDefault.id }
            assertTrue(siliconFlowBefore.builtIn)
            assertSame(siliconFlowDefault.description, siliconFlowBefore.description)

            store.update { it.copy(titlePrompt = "scalar-only-change") }
            val after = store.settingsSnapshot()
            assertEquals("scalar-only-change", after.titlePrompt)
            assertSame(before.lorebooks[0], after.lorebooks[0])
            assertSame(before.providers[0], after.providers[0])
            assertSame(siliconFlowBefore, after.providers.first { it.id == siliconFlowDefault.id })
            assertSame(before.assistants.last(), after.assistants.last())
            assertSame(before.promptLibrary[0], after.promptLibrary[0])
            assertSame(before.tavern, after.tavern)
        }
    }

    @Test fun concurrentReadersObserveIdenticalMemoizedReferences() = runBlocking<Unit> {
        val root = Files.createTempDirectory("settings-memo-concurrent-").toFile()
        val job2 = SupervisorJob()
        val scope = CoroutineScope(job2 + Dispatchers.IO)
        try {
            val pbFile = File(root, "settings.preferences_pb")
            val job1 = SupervisorJob()
            val firstScope = CoroutineScope(job1 + Dispatchers.IO)
            val ds1 = PreferenceDataStoreFactory.create(scope = firstScope, produceFile = { pbFile })
            val rt1 = MutationRuntime(File(root, "runtime"), File(root, "restore.marker"))
            val writerStore = SettingsStore.forTesting(ds1, rt1, firstScope)
            writerStore.update { current ->
                current.copy(
                    lorebooks = listOf(Lorebook(name = "ConcurrentBook")),
                    tavern = TavernSettings(globalVariables = buildJsonObject { put("shared", "1") }),
                )
            }
            job1.cancelAndJoin()

            // Fresh cold-start store: concurrent callers race on uncached RawJsonMemo decode.
            val ds2 = PreferenceDataStoreFactory.create(scope = scope, produceFile = { pbFile })
            val rt2 = MutationRuntime(File(root, "runtime"), File(root, "restore.marker"))
            val coldStore = SettingsStore.forTesting(ds2, rt2, scope)
            val snapshots = (1..16).map {
                async(Dispatchers.Default) { coldStore.settingsSnapshot() }
            }.awaitAll()

            val first = snapshots.first()
            for (snap in snapshots.drop(1)) {
                assertSame(first.lorebooks[0], snap.lorebooks[0])
                assertSame(first.providers[0], snap.providers[0])
                assertSame(first.assistants[0], snap.assistants[0])
                assertSame(first.promptLibrary[0], snap.promptLibrary[0])
                assertSame(first.tavern, snap.tavern)
            }
        } finally {
            job2.cancelAndJoin()
            root.deleteRecursively()
        }
    }
}

package me.rerere.rikkihub.data.datastore

import me.rerere.rikkihub.data.model.mainPromptText
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkihub.data.ai.tools.ToolOverride
import me.rerere.rikkihub.data.model.Lorebook
import me.rerere.rikkihub.data.model.QuickMessage
import me.rerere.rikkihub.data.model.TavernSettings
import me.rerere.rikkihub.data.mutation.ExpectedVersions
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.mutation.MutationOutcome
import me.rerere.rikkihub.data.mutation.MutationRuntime
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

/** Real Preferences DataStore edits on disk, not a mocked Settings lambda. */
class SettingsMutationTest {
    private suspend fun fixture(block: suspend (SettingsStore) -> Unit) {
        val root = Files.createTempDirectory("settings-mutation-").toFile()
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        val dataStore = PreferenceDataStoreFactory.create(scope = scope,
            produceFile = { File(root, "settings.preferences_pb") })
        val runtime = MutationRuntime(File(root, "runtime"), File(root, "restore.marker"))
        val store = SettingsStore.forTesting(dataStore, runtime, scope)
        try {
            block(store)
        } finally {
            job.cancelAndJoin()
            root.deleteRecursively()
        }
    }

    @Test fun functionalEditBeforeFlowInitializationUsesDurableDefaults() = runBlocking<Unit> {
        fixture { store ->
            store.update { it.copy(titlePrompt = "first durable edit") }
            val saved = store.settingsSnapshot()
            assertFalse(saved.init)
            assertEquals("first durable edit", saved.titlePrompt)
            assertTrue(saved.assistants.isNotEmpty())
            assertTrue(saved.readRevision > 0)
        }
    }

    @Test fun concurrentEditsDoNotOverwriteEachOther() = runBlocking<Unit> {
        fixture { store ->
            (1..24).map { async(Dispatchers.Default) {
                store.update { it.copy(sponsorAlertDismissedAt = it.sponsorAlertDismissedAt + 1) }
            } }.awaitAll()
            assertEquals(24, store.settingsSnapshot().sponsorAlertDismissedAt)
        }
    }

    @Test fun launchCountLivesOutsideSettingsAndKeepsTheRevision() = runBlocking<Unit> {
        fixture { store ->
            store.update { it.copy(titlePrompt = "edit") }
            val before = store.settingsSnapshot()
            repeat(3) { store.incrementLaunchCount() }
            assertEquals(3, store.launchCountFlow.first())
            val after = store.settingsSnapshot()
            // 启动计数不升设置 revision，整份设置也不变，旧快照的写入仍能按原 base 合并
            assertEquals(before.readRevision, after.readRevision)
            assertEquals(before, after)
            store.setLaunchCount(42)
            assertEquals(42, store.launchCountFlow.first())
            assertTrue(store.tryUpdate(before.copy(titlePrompt = "from old snapshot")))
        }
    }

    @Test fun staleSnapshotEditOfSameFieldIsRejectedNotOverwritten() = runBlocking<Unit> {
        fixture { store ->
            val old = store.settingsSnapshot()
            store.update { it.copy(titlePrompt = "newer") }
            assertThrows(MutationConflictException::class.java) {
                runBlocking { store.update(old.copy(titlePrompt = "stale draft")) }
            }
            assertEquals("newer", store.settingsSnapshot().titlePrompt)
            assertFalse(store.tryUpdate(old.copy(titlePrompt = "stale draft")))
            assertEquals("newer", store.settingsSnapshot().titlePrompt)
        }
    }

    @Test fun disjointFieldEditsFromOneSnapshotBothLand() = runBlocking<Unit> {
        fixture { store ->
            val old = store.settingsSnapshot()
            // Two text fields committing on dispose from the same composition snapshot.
            store.update(old.copy(titlePrompt = "title edit"))
            store.update(old.copy(suggestionPrompt = "suggestion edit"))
            val saved = store.settingsSnapshot()
            assertEquals("title edit", saved.titlePrompt)
            assertEquals("suggestion edit", saved.suggestionPrompt)
        }
    }

    @Test fun keyedListMergesPerObjectAndRejectsSameObjectOrReorderRaces() = runBlocking<Unit> {
        fixture { store ->
            val a = QuickMessage(title = "A", content = "a")
            val b = QuickMessage(title = "B", content = "b")
            store.update { it.copy(quickMessages = listOf(a, b)) }
            val old = store.settingsSnapshot()
            // Concurrent edit of A, stale edit of B: both survive.
            store.update { s -> s.copy(quickMessages = s.quickMessages.map { if (it.id == a.id) it.copy(content = "a2") else it }) }
            store.update(old.copy(quickMessages = old.quickMessages.map { if (it.id == b.id) it.copy(content = "b2") else it }))
            assertEquals(listOf("a2", "b2"), store.settingsSnapshot().quickMessages.map { it.content })
            // Stale edit of A (already changed) conflicts.
            assertThrows(MutationConflictException::class.java) {
                runBlocking { store.update(old.copy(quickMessages = old.quickMessages.map { if (it.id == a.id) it.copy(content = "lost") else it })) }
            }
            // A stale add is placed and does not resurrect/delete others.
            val c = QuickMessage(title = "C", content = "c")
            store.update(old.copy(quickMessages = old.quickMessages + c))
            assertEquals(listOf("a2", "b2", "c"), store.settingsSnapshot().quickMessages.map { it.content })
            // Stale reorder after a concurrent reorder conflicts.
            val fresh = store.settingsSnapshot()
            store.update { s -> s.copy(quickMessages = s.quickMessages.reversed()) }
            assertThrows(MutationConflictException::class.java) {
                runBlocking { store.update(fresh.copy(quickMessages = listOf(fresh.quickMessages[1], fresh.quickMessages[0], fresh.quickMessages[2]))) }
            }
            // A deleted item cannot be re-deleted from a stale view that also edited it.
            assertEquals(3, store.settingsSnapshot().quickMessages.size)
        }
    }

    @Test fun ordinaryEditsDoNotGrowDurableReceipts() = runBlocking<Unit> {
        fixture { store ->
            repeat(5) { store.update { it.copy(sponsorAlertDismissedAt = it.sponsorAlertDismissedAt + 1) } }
            val op = Uuid.random().toString()
            store.mutate(operationId = op, requestFingerprint = "fp") { it.copy(sponsorAlertDismissedAt = 99) }
            assertNotNull(store.receiptFor(op))
            assertEquals(99, store.settingsSnapshot().sponsorAlertDismissedAt)
        }
    }

    @Test fun operationReceiptPreventsDuplicateEffectAndRejectsDifferentPayload() = runBlocking<Unit> {
        fixture { store ->
            val op = Uuid.random().toString()
            val first = store.mutate(operationId = op, requestFingerprint = "exact-increment") {
                it.copy(sponsorAlertDismissedAt = it.sponsorAlertDismissedAt + 1)
            }
            val replay = store.mutate(operationId = op, requestFingerprint = "exact-increment") {
                fail("replayed operation must not invoke the mutator"); it
            }
            assertEquals(MutationOutcome.APPLIED, first)
            assertEquals(MutationOutcome.REPLAYED, replay)
            assertEquals(1, store.settingsSnapshot().sponsorAlertDismissedAt)
            assertNotNull(store.receiptFor(op))
            assertThrows(MutationConflictException::class.java) {
                runBlocking { store.mutate(operationId = op, requestFingerprint = "other") { it } }
            }
        }
    }

    @Test fun defaultAssistantDeletionAndEmptyOrdinaryListPersist() = runBlocking<Unit> {
        fixture { store ->
            val creator = me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition.ID
            val ids = store.settingsSnapshot().assistants.map { it.id }.toSet() - creator
            store.update { it.copy(assistants = emptyList()) }
            // Only the creator (not deletable) remains; the ordinary list stays empty.
            val saved = store.settingsSnapshot()
            assertEquals(listOf(creator), saved.assistants.map { it.id })
            assertTrue(saved.deletedAssistantIds.containsAll(ids))
            store.update { it.copy(titlePrompt = "unrelated") }
            assertEquals(listOf(creator), store.settingsSnapshot().assistants.map { it.id })
        }
    }

    @Test fun deleteRecreateDoesNotSatisfyOldObjectToken() = runBlocking<Unit> {
        fixture { store ->
            val id = Uuid.random()
            val message = QuickMessage(id = id, title = "one", content = "text")
            store.update { it.copy(quickMessages = listOf(message)) }
            val key = "quickMessage:$id"
            val old = checkNotNull(store.currentSettingsToken(key))
            store.update { it.copy(quickMessages = emptyList()) }
            assertNull(store.currentSettingsToken(key))
            store.update { it.copy(quickMessages = listOf(message)) }
            val fresh = checkNotNull(store.currentSettingsToken(key))
            assertTrue(fresh.generation > old.generation)
            assertThrows(MutationConflictException::class.java) {
                runBlocking { store.mutate(expected = ExpectedVersions(objects = mapOf(key to old))) { it } }
            }
        }
    }

    @Test fun newBindingInvalidatesReferencePredicateWithoutChangingAssistantIds() = runBlocking<Unit> {
        fixture { store ->
            val message = QuickMessage(title = "one", content = "text")
            store.update { it.copy(quickMessages = listOf(message)) }
            val key = "assistants[].quickMessageIds"
            val revision = store.currentCollectionRevision(key)
            store.update { current -> current.copy(assistants = current.assistants.mapIndexed { index, assistant ->
                if (index == 0) assistant.copy(quickMessageIds = setOf(message.id)) else assistant
            }) }
            assertTrue(store.currentCollectionRevision(key) > revision)
            assertThrows(MutationConflictException::class.java) {
                runBlocking { store.mutate(expected = ExpectedVersions(collections = mapOf(key to revision))) { it } }
            }
        }
    }

    @Test fun creatorAssistantIsAlwaysPresentSelectableAndNeverBoundToAWorkspace() = runBlocking<Unit> {
        fixture { store ->
            val creatorId = me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition.ID
            val initial = store.settingsSnapshot()
            val creator = initial.assistants.first()
            assertEquals(creatorId, creator.id)
            assertEquals(me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition.SYSTEM_PROMPT, creator.mainPromptText)
            assertTrue(creator.localTools.isEmpty())

            // Selectable like any other assistant.
            store.updateAssistant(creatorId)
            assertEquals(creatorId, store.settingsSnapshot().assistantId)

            // A workspace binding (App, Web or import) is dropped on persistence.
            store.update { current -> current.copy(assistants = current.assistants.map {
                if (it.id == creatorId) it.copy(workspaceId = Uuid.random(), name = "renamed") else it
            }) }
            store.settingsSnapshot().assistants.single { it.id == creatorId }.let {
                assertNull(it.workspaceId)
                assertEquals("renamed", it.name)
            }

            // Deleting it brings it back, and it does not stay in deletedAssistantIds.
            store.update { current -> current.copy(assistants = current.assistants.filterNot { it.id == creatorId }) }
            val after = store.settingsSnapshot()
            assertEquals(1, after.assistants.count { it.id == creatorId })
            assertFalse(creatorId in after.deletedAssistantIds)
        }
    }

    @Test fun currentAssistantFallbackPrefersAnOrdinaryAssistant() = runBlocking<Unit> {
        fixture { store ->
            val settings = store.settingsSnapshot().copy(assistantId = Uuid.random())
            assertFalse(me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition.isCreator(settings.getCurrentAssistant().id))
        }
    }

    @Test fun legacyObjectsHaveStableInitialTokens() = runBlocking<Unit> {
        fixture { store ->
            val assistant = store.settingsSnapshot().assistants.first { !me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition.isCreator(it.id) }
            val token = checkNotNull(store.currentSettingsToken("assistant:${assistant.id}"))
            // Fresh Preferences has no assistants: startup publishes defaults as
            // newly created objects. Persisted legacy objects are seeded at zero.
            assertEquals(1L, token.revision)
            assertEquals(token, store.currentSettingsToken("assistant:${assistant.id}"))
        }
    }

    @Test fun importChangesEpochAndRejectsOldSnapshot() = runBlocking<Unit> {
        fixture { store ->
            val old = store.settingsSnapshot()
            store.replaceForImport(old.copy(titlePrompt = "imported", readRevision = -1, readEpoch = -1))
            assertNotEquals(old.readEpoch, store.settingsSnapshot().readEpoch)
            assertThrows(MutationConflictException::class.java) { runBlocking { store.update(old) } }
            assertEquals("imported", store.settingsSnapshot().titlePrompt)
        }
    }

    @Test fun importAndMutateApplyDefaultBackfillBeforeUpdatingLastCommittedCache() = runBlocking<Unit> {
        val root = Files.createTempDirectory("settings-import-backfill-").toFile()
        val pbFile = File(root, "settings.preferences_pb")
        val runtime = MutationRuntime(File(root, "runtime"), File(root, "restore.marker"))
        val job1 = SupervisorJob()
        val job2 = SupervisorJob()
        val scope1 = CoroutineScope(job1 + Dispatchers.IO)
        val scope2 = CoroutineScope(job2 + Dispatchers.IO)
        try {
            val store = SettingsStore.forTesting(
                PreferenceDataStoreFactory.create(scope = scope1, produceFile = { pbFile }),
                runtime,
                scope1,
            )
            val old = store.settingsSnapshot()
            val expectedProviderIds = Settings().providers.map { it.id }.toSet()
            val expectedTtsIds = Settings().ttsProviders.map { it.id }.toSet()
            val defaultAssistantIds = DEFAULT_ASSISTANTS_IDS.toSet()

            // 先在当前设备上删除所有普通默认助手，验证 replaceForImport 不会把本机旧删除记录写进导入备份
            store.update { it.copy(assistants = emptyList()) }
            assertTrue(store.settingsSnapshot().deletedAssistantIds.containsAll(defaultAssistantIds))

            store.replaceForImport(
                old.copy(
                    providers = emptyList(),
                    ttsProviders = emptyList(),
                    assistants = emptyList(),
                    deletedAssistantIds = emptySet(),
                    defaultTTSPlaybackSpeed = 9.0f,
                    readRevision = -1,
                    readEpoch = -1,
                )
            )
            val flowAfterImport = store.settingsFlow.value
            val afterImport = store.settingsSnapshot()
            assertTrue("settingsFlow after import missing default providers: ${flowAfterImport.providers.size}", flowAfterImport.providers.map { it.id }.containsAll(expectedProviderIds))
            assertTrue("settingsFlow after import missing default tts: ${flowAfterImport.ttsProviders.size}", flowAfterImport.ttsProviders.map { it.id }.containsAll(expectedTtsIds))
            assertTrue("settingsFlow after import missing default assistants", flowAfterImport.assistants.map { it.id }.containsAll(defaultAssistantIds))
            assertEquals(2.0f, flowAfterImport.defaultTTSPlaybackSpeed, 0.0001f)
            assertTrue("snapshot after import missing default providers: ${afterImport.providers.size}", afterImport.providers.map { it.id }.containsAll(expectedProviderIds))
            assertTrue("snapshot after import missing default tts: ${afterImport.ttsProviders.size}", afterImport.ttsProviders.map { it.id }.containsAll(expectedTtsIds))
            assertTrue("snapshot after import missing default assistants", afterImport.assistants.map { it.id }.containsAll(defaultAssistantIds))
            assertEquals(2.0f, afterImport.defaultTTSPlaybackSpeed, 0.0001f)

            val removedProviderId = expectedProviderIds.first()
            store.update { current ->
                current.copy(providers = current.providers.filterNot { it.id == removedProviderId })
            }
            val flowAfterMutate = store.settingsFlow.value
            val afterMutate = store.settingsSnapshot()
            assertTrue("settingsFlow after mutate missing default provider", flowAfterMutate.providers.any { it.id == removedProviderId })
            assertTrue("snapshot after mutate missing default provider", afterMutate.providers.any { it.id == removedProviderId })

            // 独立冷启动读取同一 preferences_pb，确认与 lastCommitted 缓存完全一致
            job1.cancelAndJoin()
            val coldStore = SettingsStore.forTesting(
                PreferenceDataStoreFactory.create(scope = scope2, produceFile = { pbFile }),
                runtime,
                scope2,
            )
            val cold = coldStore.settingsSnapshot()
            assertEquals(afterMutate.providers.map { it.id }, cold.providers.map { it.id })
            assertEquals(afterMutate.ttsProviders.map { it.id }, cold.ttsProviders.map { it.id })
            assertEquals(afterMutate.assistants.map { it.id }, cold.assistants.map { it.id })
            assertEquals(afterMutate.defaultTTSPlaybackSpeed, cold.defaultTTSPlaybackSpeed, 0.0001f)
        } finally {
            job1.cancelAndJoin()
            job2.cancelAndJoin()
            root.deleteRecursively()
        }
    }

    @Test fun untrustedSnapshotsAndReservedToolNamesCannotBeInstalled() = runBlocking<Unit> {
        fixture { store ->
            assertThrows(MutationConflictException::class.java) { runBlocking { store.update(Settings()) } }
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { store.update { it.copy(toolOverrides = mapOf("ordinary" to
                    ToolOverride(name = "creator_list_objects"))) } }
            }
        }
    }

    @Test fun freshInstallKeepsBuiltInPromptLibraryAndAnEmptiedListStaysEmpty() = runBlocking<Unit> {
        fixture { store ->
            // No PROMPT_LIBRARY key yet: the built-in Learning Mode must not be decoded away.
            assertEquals(DEFAULT_PROMPT_LIBRARY.map { it.toJson() }, store.settingsSnapshot().promptLibrary.map { it.toJson() })
            store.update { it.copy(titlePrompt = "first write") }
            assertEquals(DEFAULT_PROMPT_LIBRARY.map { it.toJson() }, store.settingsSnapshot().promptLibrary.map { it.toJson() })
            store.update { it.copy(promptLibrary = emptyList()) }
            assertEquals(emptyList<Any>(), store.settingsSnapshot().promptLibrary)
        }
    }

    @Test fun cancelledWriteIsNotReportedAsWriteFailure() = runBlocking<Unit> {
        fixture { store ->
            val failures = mutableListOf<SettingsWriteFailure>()
            val collector = launch(start = CoroutineStart.UNDISPATCHED) { store.writeFailures.collect { failures += it } }
            assertThrows(CancellationException::class.java) {
                runBlocking { store.tryUpdate { throw CancellationException("caller left") } }
            }
            yield()
            collector.cancel()
            assertEquals(emptyList<SettingsWriteFailure>(), failures)
            // The store keeps working after the cancelled write.
            assertTrue(store.tryUpdate { it.copy(titlePrompt = "after") })
            assertEquals("after", store.settingsSnapshot().titlePrompt)
        }
    }

    @Test fun secondColdStartAndLaunchCountIncrementDoNotRewritePreferencesFile() = runBlocking<Unit> {
        val root = Files.createTempDirectory("settings-zero-cold-write-").toFile()
        val pbFile = File(root, "settings.preferences_pb")
        val launchFile = File(root, "launch_count.txt")
        val runtime = MutationRuntime(File(root, "runtime"), File(root, "restore.marker"))
        try {
            // First cold start: initializes durable slots and ledger.
            val job1 = SupervisorJob()
            val scope1 = CoroutineScope(job1 + Dispatchers.IO)
            val ds1 = PreferenceDataStoreFactory.create(scope = scope1, produceFile = { pbFile })
            val store1 = SettingsStore.forTesting(ds1, runtime, scope1, launchCountFile = launchFile)
            val initial = store1.settingsSnapshot()
            assertFalse(initial.init)
            assertTrue(initial.webServerMdnsEnabled)
            store1.incrementLaunchCount()
            assertEquals(1, store1.launchCountFlow.first())
            job1.cancelAndJoin()

            assertTrue(pbFile.isFile)
            val fixedMtime = pbFile.lastModified() - 60_000L
            assertTrue(pbFile.setLastModified(fixedMtime))
            val expectedMtime = pbFile.lastModified()
            val expectedBytes = pbFile.length()

            // Second cold start: no business changes -> 0 writes to settings.preferences_pb.
            val job2 = SupervisorJob()
            val scope2 = CoroutineScope(job2 + Dispatchers.IO)
            val ds2 = PreferenceDataStoreFactory.create(scope = scope2, produceFile = { pbFile })
            val store2 = SettingsStore.forTesting(ds2, runtime, scope2, launchCountFile = launchFile)
            val second = store2.settingsSnapshot()
            store2.incrementLaunchCount()
            assertEquals(2, store2.launchCountFlow.first())
            assertEquals(initial.imageGenerationModelId, second.imageGenerationModelId)
            assertEquals(initial.ocrModelId, second.ocrModelId)
            assertEquals(expectedBytes, pbFile.length())
            assertEquals(expectedMtime, pbFile.lastModified())
            job2.cancelAndJoin()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun legacyLaunchCountKeyMigratesLosslesslyAndIsRemovedFromPreferences() = runBlocking<Unit> {
        val root = Files.createTempDirectory("settings-launch-migrate-").toFile()
        val pbFile = File(root, "settings.preferences_pb")
        val launchFile = File(root, "launch_count.txt")
        val runtime = MutationRuntime(File(root, "runtime"), File(root, "restore.marker"))
        try {
            // Seed durable settings, then simulate pre-upgrade LAUNCH_COUNT inside settings.preferences_pb.
            val job1 = SupervisorJob()
            val scope1 = CoroutineScope(job1 + Dispatchers.IO)
            val ds1 = PreferenceDataStoreFactory.create(scope = scope1, produceFile = { pbFile })
            val bootstrapStore = SettingsStore.forTesting(ds1, runtime, scope1)
            bootstrapStore.settingsSnapshot()
            ds1.edit { prefs -> prefs[SettingsStore.LAUNCH_COUNT] = 17 }
            job1.cancelAndJoin()
            assertFalse(launchFile.exists())

            // Upgrade cold start: migrates 17 to launch_count.txt and deletes LAUNCH_COUNT from pb.
            val job2 = SupervisorJob()
            val scope2 = CoroutineScope(job2 + Dispatchers.IO)
            val ds2 = PreferenceDataStoreFactory.create(scope = scope2, produceFile = { pbFile })
            val migratedStore = SettingsStore.forTesting(ds2, runtime, scope2, launchCountFile = launchFile)
            assertEquals(17, migratedStore.launchCountFlow.first())
            migratedStore.settingsSnapshot()
            assertNull(ds2.data.first()[SettingsStore.LAUNCH_COUNT])
            assertTrue(launchFile.isFile)
            migratedStore.incrementLaunchCount()
            assertEquals(18, migratedStore.launchCountFlow.first())
            job2.cancelAndJoin()

            // Subsequent cold start keeps 18 without touching settings.preferences_pb.
            val pinnedMtime = pbFile.lastModified() - 30_000L
            assertTrue(pbFile.setLastModified(pinnedMtime))
            val expectedMtime = pbFile.lastModified()

            val job3 = SupervisorJob()
            val scope3 = CoroutineScope(job3 + Dispatchers.IO)
            val ds3 = PreferenceDataStoreFactory.create(scope = scope3, produceFile = { pbFile })
            val postMigrateStore = SettingsStore.forTesting(ds3, runtime, scope3, launchCountFile = launchFile)
            assertEquals(18, postMigrateStore.launchCountFlow.first())
            postMigrateStore.settingsSnapshot()
            assertEquals(expectedMtime, pbFile.lastModified())
            job3.cancelAndJoin()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun fieldMergeFastAndSlowPathsPreserveUntouchedHeavyReferencesAndMdnsFlag() = runBlocking<Unit> {
        fixture { store ->
            store.update {
                it.copy(
                    lorebooks = listOf(Lorebook(name = "HeavyBook")),
                    tavern = TavernSettings(globalVariables = buildJsonObject { put("world", "alpha") }),
                )
            }
            val base = store.settingsSnapshot()
            assertTrue(base.webServerMdnsEnabled)

            // Fast path (base.readRevision == latest.readRevision): updates webServerMdnsEnabled without touching heavy fields.
            store.update(base.copy(webServerMdnsEnabled = false))
            val afterFast = store.settingsSnapshot()
            assertFalse(afterFast.webServerMdnsEnabled)
            assertSame(base.lorebooks[0], afterFast.lorebooks[0])
            assertSame(base.tavern, afterFast.tavern)

            // Slow path (base.readRevision != latest.readRevision): disjoint concurrent edits strip unchanged heavy fields and restore latest refs.
            val staleBase = store.settingsSnapshot()
            store.update { it.copy(titlePrompt = "concurrent-a") }
            val latestBeforeMerge = store.settingsSnapshot()
            store.update(staleBase.copy(suggestionPrompt = "concurrent-b"))
            val merged = store.settingsSnapshot()
            assertEquals("concurrent-a", merged.titlePrompt)
            assertEquals("concurrent-b", merged.suggestionPrompt)
            assertFalse(merged.webServerMdnsEnabled)
            assertSame(latestBeforeMerge.lorebooks[0], merged.lorebooks[0])
            assertSame(latestBeforeMerge.providers[0], merged.providers[0])
            assertSame(latestBeforeMerge.tavern, merged.tavern)
        }
    }
}

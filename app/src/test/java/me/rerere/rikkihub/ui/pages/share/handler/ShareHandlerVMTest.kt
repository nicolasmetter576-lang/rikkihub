package me.rerere.rikkihub.ui.pages.share.handler

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.mutation.MutationDomain
import me.rerere.rikkihub.data.mutation.MutationFencedException
import me.rerere.rikkihub.data.mutation.MutationRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ShareHandlerVMTest {

    private class InterceptingDataStore(
        private val delegate: DataStore<Preferences>,
    ) : DataStore<Preferences> {
        @Volatile
        var interceptor: (suspend (proceed: suspend () -> Preferences) -> Preferences)? = null

        override val data: Flow<Preferences> get() = delegate.data

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val hook = interceptor
            return if (hook == null) {
                delegate.updateData(transform)
            } else {
                hook { delegate.updateData(transform) }
            }
        }
    }

    private class Fixture(
        val store: SettingsStore,
        val runtime: MutationRuntime,
        val dataStore: InterceptingDataStore,
        val alpha: Assistant,
        val beta: Assistant,
    )

    private suspend fun withFixture(block: suspend (Fixture) -> Unit) {
        val root = Files.createTempDirectory("share-handler-vm-").toFile()
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        val realDataStore = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(root, "settings.preferences_pb") },
        )
        val dataStore = InterceptingDataStore(realDataStore)
        val runtime = MutationRuntime(File(root, "mutation"), File(root, "restore.marker"))
        val store = SettingsStore.forTesting(dataStore, runtime, scope)
        val alpha = Assistant(id = Uuid.random(), name = "默认助手", enabled = true)
        val beta = Assistant(id = Uuid.random(), name = "翻译官", enabled = true)
        try {
            store.update { current ->
                current.copy(
                    assistants = listOf(alpha, beta),
                    assistantId = alpha.id,
                )
            }
            block(Fixture(store, runtime, dataStore, alpha, beta))
        } finally {
            job.cancelAndJoin()
            root.deleteRecursively()
        }
    }

    @Test
    fun u1_selectAssistantPersistsAndLocksSubsequentSwitches() = runBlocking<Unit> {
        withFixture { f ->
            val vm = ShareHandlerVM("shared text", f.store)
            val writeCount = AtomicInteger(0)
            f.dataStore.interceptor = { proceed ->
                writeCount.incrementAndGet()
                proceed()
            }

            assertTrue(vm.selectAssistant(f.beta.id, "翻译官"))
            assertEquals(1, writeCount.get())
            assertEquals(f.beta.id, f.store.settingsSnapshot().assistantId)
            assertNull(vm.uiState.value.switchingAssistantId)
            assertTrue(vm.uiState.value.switched)
            assertTrue(vm.uiState.value.busy)
            assertNull(vm.uiState.value.failure)

            assertFalse(vm.selectAssistant(f.alpha.id, "默认助手"))
            assertEquals(1, writeCount.get())
            assertEquals(f.beta.id, f.store.settingsSnapshot().assistantId)
            assertTrue(vm.uiState.value.switched)
            assertTrue(vm.uiState.value.busy)
            assertNull(vm.uiState.value.failure)
        }
    }

    @Test
    fun u2_storageIoFailureRecordsRetryableErrorAndRecoversOnRetry() = runBlocking<Unit> {
        withFixture { f ->
            val vm = ShareHandlerVM("shared text", f.store)
            f.dataStore.interceptor = { throw IOException("ENOSPC") }

            assertFalse(vm.selectAssistant(f.beta.id, "翻译官"))
            assertEquals(
                ShareSwitchFailure(f.beta.id, "翻译官", ShareSwitchErrorKind.STORAGE),
                vm.uiState.value.failure,
            )
            assertTrue(vm.uiState.value.failure!!.kind.retryable)
            assertNull(vm.uiState.value.switchingAssistantId)
            assertFalse(vm.uiState.value.switched)
            assertFalse(vm.uiState.value.busy)
            assertEquals(f.alpha.id, f.store.settingsSnapshot().assistantId)

            f.dataStore.interceptor = null
            assertTrue(vm.selectAssistant(f.beta.id, "翻译官"))
            assertNull(vm.uiState.value.failure)
            assertNull(vm.uiState.value.switchingAssistantId)
            assertTrue(vm.uiState.value.switched)
            assertTrue(vm.uiState.value.busy)
            assertEquals(f.beta.id, f.store.settingsSnapshot().assistantId)
        }
    }

    @Test
    fun u3_deletedAssistantRaceRecordsNonRetryableErrorAndSelectingOtherClearsFailure() = runBlocking<Unit> {
        withFixture { f ->
            val vm = ShareHandlerVM("shared text", f.store)
            f.store.update { current ->
                current.copy(assistants = current.assistants.filterNot { it.id == f.beta.id })
            }

            assertFalse(vm.selectAssistant(f.beta.id, "翻译官"))
            assertEquals(
                ShareSwitchFailure(f.beta.id, "翻译官", ShareSwitchErrorKind.ASSISTANT_DELETED),
                vm.uiState.value.failure,
            )
            assertFalse(vm.uiState.value.failure!!.kind.retryable)
            assertNull(vm.uiState.value.switchingAssistantId)
            assertFalse(vm.uiState.value.switched)
            assertFalse(vm.uiState.value.busy)

            assertTrue(vm.selectAssistant(f.alpha.id, "默认助手"))
            assertNull(vm.uiState.value.failure)
            assertTrue(vm.uiState.value.switched)
            assertEquals(f.alpha.id, f.store.settingsSnapshot().assistantId)
        }
    }

    @Test
    fun u4_nonDeletionIllegalArgumentExceptionRecordsRejectedWithoutMisclassifyingAsDeleted() = runBlocking<Unit> {
        withFixture { f ->
            val vm = ShareHandlerVM("shared text", f.store)
            assertTrue(f.store.settingsFlow.value.assistants.any { it.id == f.beta.id })
            f.dataStore.interceptor = { throw IllegalArgumentException("Policy rejected") }

            assertFalse(vm.selectAssistant(f.beta.id, "翻译官"))
            assertEquals(
                ShareSwitchFailure(f.beta.id, "翻译官", ShareSwitchErrorKind.REJECTED),
                vm.uiState.value.failure,
            )
            assertFalse(vm.uiState.value.failure!!.kind.retryable)
            assertNull(vm.uiState.value.switchingAssistantId)
            assertFalse(vm.uiState.value.switched)
            assertFalse(vm.uiState.value.busy)
            assertEquals(f.alpha.id, f.store.settingsSnapshot().assistantId)
        }
    }

    @Test
    fun u5_fencedAssistantIdRecordsBusyErrorAndRecoversAfterFenceLifted() = runBlocking<Unit> {
        withFixture { f ->
            val vm = ShareHandlerVM("shared text", f.store)
            val fenced = AtomicBoolean(true)
            f.runtime.installWriteAdmission { domain, keys, operationId, _ ->
                if (fenced.get() && domain == MutationDomain.SETTINGS && "setting:assistantId" in keys) {
                    throw MutationFencedException(domain, "setting:assistantId", operationId)
                }
            }

            assertFalse(vm.selectAssistant(f.beta.id, "翻译官"))
            assertEquals(
                ShareSwitchFailure(f.beta.id, "翻译官", ShareSwitchErrorKind.BUSY),
                vm.uiState.value.failure,
            )
            assertTrue(vm.uiState.value.failure!!.kind.retryable)
            assertNull(vm.uiState.value.switchingAssistantId)
            assertFalse(vm.uiState.value.switched)
            assertFalse(vm.uiState.value.busy)
            assertEquals(f.alpha.id, f.store.settingsSnapshot().assistantId)

            fenced.set(false)
            assertTrue(vm.selectAssistant(f.beta.id, "翻译官"))
            assertNull(vm.uiState.value.failure)
            assertTrue(vm.uiState.value.switched)
            assertEquals(f.beta.id, f.store.settingsSnapshot().assistantId)
        }
    }

    @Test
    fun u6_mutationConflictRecordsRetryableConflictError() = runBlocking<Unit> {
        withFixture { f ->
            val vm = ShareHandlerVM("shared text", f.store)
            f.dataStore.interceptor = { throw MutationConflictException("Settings changed") }

            assertFalse(vm.selectAssistant(f.beta.id, "翻译官"))
            assertEquals(
                ShareSwitchFailure(f.beta.id, "翻译官", ShareSwitchErrorKind.CONFLICT),
                vm.uiState.value.failure,
            )
            assertTrue(vm.uiState.value.failure!!.kind.retryable)
            assertNull(vm.uiState.value.switchingAssistantId)
            assertFalse(vm.uiState.value.switched)
            assertFalse(vm.uiState.value.busy)
            assertEquals(f.alpha.id, f.store.settingsSnapshot().assistantId)

            f.dataStore.interceptor = null
            assertTrue(vm.selectAssistant(f.beta.id, "翻译官"))
            assertNull(vm.uiState.value.failure)
            assertTrue(vm.uiState.value.switched)
            assertEquals(f.beta.id, f.store.settingsSnapshot().assistantId)
        }
    }

    @Test
    fun u7a_illegalStateExceptionFallsBackToUnavailableError() = runBlocking<Unit> {
        withFixture { f ->
            val vm = ShareHandlerVM("shared text", f.store)
            f.dataStore.interceptor = { throw IllegalStateException("Storage temporarily offline") }

            assertFalse(vm.selectAssistant(f.beta.id, "翻译官"))
            assertEquals(
                ShareSwitchFailure(f.beta.id, "翻译官", ShareSwitchErrorKind.UNAVAILABLE),
                vm.uiState.value.failure,
            )
            assertTrue(vm.uiState.value.failure!!.kind.retryable)
            assertNull(vm.uiState.value.switchingAssistantId)
            assertFalse(vm.uiState.value.switched)
            assertFalse(vm.uiState.value.busy)
            assertEquals(f.alpha.id, f.store.settingsSnapshot().assistantId)
        }
    }

    @Test
    fun u7b_cancellationDuringWriteRethrowsResetsBusyAndAllowsSubsequentSwitch() = runBlocking<Unit> {
        withFixture { f ->
            val vm = ShareHandlerVM("shared text", f.store)
            val enteredWrite = CompletableDeferred<Unit>()
            val neverResume = CompletableDeferred<Unit>()
            f.dataStore.interceptor = {
                enteredWrite.complete(Unit)
                neverResume.await()
                error("unreachable")
            }

            val caught = AtomicReference<Throwable?>(null)
            val switchJob = launch(Dispatchers.Default) {
                try {
                    vm.selectAssistant(f.beta.id, "翻译官")
                } catch (t: Throwable) {
                    caught.set(t)
                    throw t
                }
            }

            withTimeout(5_000) { enteredWrite.await() }
            assertEquals(f.beta.id, vm.uiState.value.switchingAssistantId)
            assertTrue(vm.uiState.value.busy)

            switchJob.cancel()
            withTimeout(5_000) { switchJob.join() }

            assertTrue(
                "Expected CancellationException to be rethrown, got: ${caught.get()}",
                caught.get() is CancellationException,
            )
            assertNull(vm.uiState.value.failure)
            assertNull(vm.uiState.value.switchingAssistantId)
            assertFalse(vm.uiState.value.switched)
            assertFalse(vm.uiState.value.busy)
            assertEquals(f.alpha.id, f.store.settingsSnapshot().assistantId)

            f.dataStore.interceptor = null
            assertTrue(vm.selectAssistant(f.beta.id, "翻译官"))
            assertNull(vm.uiState.value.failure)
            assertTrue(vm.uiState.value.switched)
            assertEquals(f.beta.id, f.store.settingsSnapshot().assistantId)
        }
    }

    @Test
    fun u8a_atomicSingleFlightRejectsConcurrentSwitchWithoutClearingInFlightState() = runBlocking<Unit> {
        withFixture { f ->
            val vm = ShareHandlerVM("shared text", f.store)
            val writeAttempts = AtomicInteger(0)
            val enteredWrite = CompletableDeferred<Unit>()
            val releaseWrite = CompletableDeferred<Unit>()
            f.dataStore.interceptor = { proceed ->
                writeAttempts.incrementAndGet()
                enteredWrite.complete(Unit)
                releaseWrite.await()
                proceed()
            }

            val firstSwitch = async(Dispatchers.Default) {
                vm.selectAssistant(f.beta.id, "翻译官")
            }

            withTimeout(5_000) { enteredWrite.await() }
            assertEquals(1, writeAttempts.get())
            assertEquals(f.beta.id, vm.uiState.value.switchingAssistantId)
            assertTrue(vm.uiState.value.busy)

            assertFalse(vm.selectAssistant(f.alpha.id, "默认助手"))
            assertFalse(vm.selectAssistant(f.beta.id, "翻译官"))
            assertEquals(1, writeAttempts.get())
            assertEquals(f.beta.id, vm.uiState.value.switchingAssistantId)
            assertTrue(vm.uiState.value.busy)
            assertFalse(vm.uiState.value.switched)
            assertNull(vm.uiState.value.failure)

            releaseWrite.complete(Unit)
            assertTrue(withTimeout(5_000) { firstSwitch.await() })
            assertEquals(1, writeAttempts.get())
            assertEquals(f.beta.id, f.store.settingsSnapshot().assistantId)
            assertNull(vm.uiState.value.switchingAssistantId)
            assertTrue(vm.uiState.value.switched)
            assertTrue(vm.uiState.value.busy)
            assertNull(vm.uiState.value.failure)
        }
    }

    @Test
    fun u8b_clearFailureResetsFailureState() = runBlocking<Unit> {
        withFixture { f ->
            val vm = ShareHandlerVM("shared text", f.store)
            f.dataStore.interceptor = { throw IOException("ENOSPC") }

            assertFalse(vm.selectAssistant(f.beta.id, "翻译官"))
            assertEquals(ShareSwitchErrorKind.STORAGE, vm.uiState.value.failure?.kind)

            vm.clearFailure()
            assertNull(vm.uiState.value.failure)
            assertNull(vm.uiState.value.switchingAssistantId)
            assertFalse(vm.uiState.value.switched)
            assertFalse(vm.uiState.value.busy)
        }
    }

    @Test
    fun u9a_settingsExposesStoreFlowDirectlyWithoutDummyFlash() = runBlocking<Unit> {
        withFixture { f ->
            val vm = ShareHandlerVM("shared payload", f.store)
            assertSame(f.store.settingsFlow, vm.settings)
            assertFalse(vm.settings.value.init)
            assertEquals(f.alpha.id, vm.settings.value.assistantId)
            assertEquals(
                listOf(
                    Triple(f.alpha.id, f.alpha.name, f.alpha.enabled),
                    Triple(f.beta.id, f.beta.name, f.beta.enabled),
                ),
                vm.settings.value.assistants.map { Triple(it.id, it.name, it.enabled) },
            )
            assertEquals("shared payload", vm.shareText)
        }

        val root = Files.createTempDirectory("share-handler-cold-").toFile()
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        val neverReady = CompletableDeferred<Preferences>()
        val pendingDataStore = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flow { emit(neverReady.await()) }
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                return neverReady.await()
            }
        }
        val runtime = MutationRuntime(File(root, "mutation"), File(root, "restore.marker"))
        val coldStore = SettingsStore.forTesting(pendingDataStore, runtime, scope)
        try {
            val coldVm = ShareHandlerVM("cold start", coldStore)
            assertSame(coldStore.settingsFlow, coldVm.settings)
            assertTrue(coldVm.settings.value.init)
            assertTrue(visibleShareAssistants(coldVm.settings.value).isEmpty())
        } finally {
            job.cancelAndJoin()
            root.deleteRecursively()
        }
    }

    @Test
    fun u9b_visibleShareAssistantsFiltersInitDisabledAndKeepsCurrent() {
        assertTrue(visibleShareAssistants(Settings.dummy()).isEmpty())

        val disabledCurrent = Assistant(id = Uuid.random(), name = "停用中的当前助手", enabled = false)
        val disabledOther = Assistant(id = Uuid.random(), name = "停用的其他助手", enabled = false)
        val enabledOther = Assistant(id = Uuid.random(), name = "启用的助手", enabled = true)

        val allDisabledDangling = Settings(
            init = false,
            assistantId = Uuid.random(),
            assistants = listOf(disabledCurrent, disabledOther),
        )
        assertTrue(visibleShareAssistants(allDisabledDangling).isEmpty())

        val mixedSettings = Settings(
            init = false,
            assistantId = disabledCurrent.id,
            assistants = listOf(disabledCurrent, disabledOther, enabledOther),
        )
        assertEquals(
            listOf(disabledCurrent, enabledOther),
            visibleShareAssistants(mixedSettings),
        )
    }
}

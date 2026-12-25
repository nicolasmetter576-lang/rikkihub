package me.rerere.rikkihub.ui.pages.setting

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.yield
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.ai.mcp.McpManager
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.SettingsWriteFailure
import me.rerere.rikkihub.data.mutation.MutationRuntime
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** 存储写满时，各种写设置的入口都要有且只有一处提示。 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingWriteFailureTest {
    private val root: File = Files.createTempDirectory("setting-write-failure-").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val appScope = AppScope()
    private val real = PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(root, "settings.preferences_pb") })
    @Volatile private var failure: Exception? = null
    private val store = SettingsStore.forTesting(
        object : DataStore<Preferences> {
            override val data = real.data
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                failure?.let { throw it }
                return real.updateData(transform)
            }
        },
        MutationRuntime(File(root, "mutation"), File(root, "restore.marker")),
        scope,
    )
    private val vm by lazy {
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val mcp = unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, McpManager::class.java) as McpManager
        SettingVM(store, mcp, appScope)
    }

    @Before fun main() = Dispatchers.setMain(Dispatchers.Default)

    @After fun cleanup() = runBlocking {
        appScope.coroutineContext.job.cancelAndJoin()
        scope.coroutineContext.job.cancelAndJoin()
        Dispatchers.resetMain()
        root.deleteRecursively()
        Unit
    }

    /** 跑完 [block] 和它派出去的写入，返回期间发布的提示 */
    private suspend fun CoroutineScope.reported(block: suspend () -> Unit): List<SettingsWriteFailure> {
        val seen = mutableListOf<SettingsWriteFailure>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { store.writeFailures.collect { seen += it } }
        block()
        appScope.coroutineContext.job.children.toList().joinAll()
        yield()
        collector.cancelAndJoin()
        return seen
    }

    @Test fun `a full disk returns false, says so once, and the next write works`() = runBlocking {
        val before = store.settingsSnapshot().titlePrompt
        failure = IOException("ENOSPC")
        var saved = true
        assertEquals(listOf(SettingsWriteFailure.STORAGE), reported { saved = store.tryUpdate { it.copy(titlePrompt = "lost") } })
        assertFalse(saved)
        assertEquals(before, store.settingsFlow.value.titlePrompt)

        failure = null
        assertEquals(emptyList<SettingsWriteFailure>(), reported { saved = store.tryUpdate { it.copy(titlePrompt = "kept") } })
        assertTrue(saved)
        assertEquals("kept", store.settingsSnapshot().titlePrompt)
    }

    @Test fun `callers that need the exception still get it, without a second message`() = runBlocking {
        store.settingsSnapshot()
        val full = IOException("ENOSPC")
        failure = full
        var thrown: Throwable? = null
        assertEquals(emptyList<SettingsWriteFailure>(), reported {
            thrown = runCatching { store.update { it.copy(titlePrompt = "lost") } }.exceptionOrNull()
        })
        assertEquals("ENOSPC", (thrown as IOException).message)
    }

    @Test fun `an unknown failure is not disguised as a storage problem`() = runBlocking {
        store.settingsSnapshot()
        failure = UnsupportedOperationException("bug")
        var thrown: Throwable? = null
        assertEquals(emptyList<SettingsWriteFailure>(), reported {
            thrown = runCatching { store.tryUpdate { it.copy(titlePrompt = "lost") } }.exceptionOrNull()
        })
        assertTrue(thrown is UnsupportedOperationException)
    }

    @Test fun `every settings page writer reports a full disk`() = runBlocking {
        store.settingsSnapshot()
        failure = IOException("ENOSPC")
        val writers = mapOf<String, () -> Unit>(
            "settings" to { vm.updateSettings { it.copy(titlePrompt = "lost") } },
            "ball" to { vm.updateAssistiveBall { it.copy(enabled = !it.enabled) } },
            "tuiqiao" to { vm.updateTuiqiao { it } },
            "zaizao" to { vm.updateZaizao { it } },
            "qubagu" to { vm.updateQubagu { it.copy(enabled = !it.enabled) } },
            "polish" to { vm.updatePromptPolish { it } },
            "compression" to { vm.updateCompression { it } },
            "dream" to { vm.updateMemoryDream { it } },
            "provider" to { vm.saveProvider { it } },
        )
        val expected = writers.mapValues { listOf(SettingsWriteFailure.STORAGE) }
        assertEquals(expected, writers.mapValues { (_, write) -> reported { write() } })
    }

    @Test fun `the icon panel shows its own message, so nothing is broadcast`() = runBlocking {
        store.settingsSnapshot()
        failure = IOException("ENOSPC")
        var thrown: Throwable? = null
        assertEquals(emptyList<SettingsWriteFailure>(), reported {
            thrown = runCatching { vm.updateIcon("icon", "image").await() }.exceptionOrNull()
        })
        assertEquals(SettingsWriteFailure.STORAGE, SettingsWriteFailure.of(thrown as Exception))
    }

    @Test fun `switching assistant on a full disk reports storage failure and keeps the previous assistant`() = runBlocking {
        val before = store.settingsSnapshot().assistantId
        val target = store.settingsSnapshot().assistants.first { it.id != before }.id
        failure = IOException("ENOSPC")
        var saved = true
        assertEquals(listOf(SettingsWriteFailure.STORAGE), reported { saved = store.tryUpdateAssistant(target) })
        assertFalse(saved)
        assertEquals(before, store.settingsFlow.value.assistantId)

        failure = null
        assertEquals(emptyList<SettingsWriteFailure>(), reported { saved = store.tryUpdateAssistant(target) })
        assertTrue(saved)
        assertEquals(target, store.settingsSnapshot().assistantId)
    }
}

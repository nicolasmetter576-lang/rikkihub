package me.rerere.rikkihub.data.ai

import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.rerere.ai.registry.ModelRegistry
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

class ModelsDevUpdaterTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @After
    fun tearDown() {
        ModelRegistry.installCatalog { null }
    }

    @Test
    fun `refreshIfDue skips loadInitial and network when throttle interval has not elapsed`() = runBlocking {
        val recentAttempt = System.currentTimeMillis() - 60_000L
        val prefValues = linkedMapOf<String, Any?>("last_attempt_at_ms" to recentAttempt)
        val loadInitialCalls = AtomicInteger(0)
        val clientCalls = AtomicInteger(0)
        ModelRegistry.installCatalog {
            loadInitialCalls.incrementAndGet()
            null
        }
        val updater = ModelsDevUpdater(fakeContext(tmp.newFolder(), prefValues)) {
            clientCalls.incrementAndGet()
            OkHttpClient()
        }

        val status = updater.refreshIfDue()

        assertEquals(0, loadInitialCalls.get())
        assertEquals(0, clientCalls.get())
        assertEquals(recentAttempt, prefValues["last_attempt_at_ms"])
        assertEquals(ModelsDevUpdater.Status(0L, 0, refreshing = false, failed = false), status)
    }

    @Test
    fun `refreshIfDue triggers lazy catalog load and records attempt when throttle interval elapsed`() = runBlocking {
        val staleAttempt = System.currentTimeMillis() - 5L * 60 * 60 * 1000
        val prefValues = linkedMapOf<String, Any?>("last_attempt_at_ms" to staleAttempt)
        val loadInitialCalls = AtomicInteger(0)
        val clientCalls = AtomicInteger(0)
        ModelRegistry.installCatalog {
            loadInitialCalls.incrementAndGet()
            null
        }
        val updater = ModelsDevUpdater(fakeContext(tmp.newFolder(), prefValues)) {
            clientCalls.incrementAndGet()
            throw CancellationException("stop before network")
        }

        val thrown = runCatching { updater.refreshIfDue() }.exceptionOrNull()

        assertTrue(thrown is CancellationException)
        assertEquals(1, loadInitialCalls.get())
        assertEquals(1, clientCalls.get())
        assertTrue((prefValues["last_attempt_at_ms"] as Long) > staleAttempt)
        assertFalse(updater.status.value.refreshing)
    }

    @Test
    fun `refreshIfDue triggers refresh when stored timestamp is ahead of current clock`() = runBlocking {
        val futureAttempt = System.currentTimeMillis() + 60_000L
        val prefValues = linkedMapOf<String, Any?>("last_attempt_at_ms" to futureAttempt)
        val loadInitialCalls = AtomicInteger(0)
        val clientCalls = AtomicInteger(0)
        ModelRegistry.installCatalog {
            loadInitialCalls.incrementAndGet()
            null
        }
        val updater = ModelsDevUpdater(fakeContext(tmp.newFolder(), prefValues)) {
            clientCalls.incrementAndGet()
            throw CancellationException("stop before network")
        }

        val thrown = runCatching { updater.refreshIfDue() }.exceptionOrNull()

        assertTrue(thrown is CancellationException)
        assertEquals(1, loadInitialCalls.get())
        assertEquals(1, clientCalls.get())
    }

    @Test
    fun `manual refresh bypasses automatic throttle without modifying last attempt timestamp`() = runBlocking {
        val recentAttempt = System.currentTimeMillis() - 10_000L
        val prefValues = linkedMapOf<String, Any?>("last_attempt_at_ms" to recentAttempt)
        val loadInitialCalls = AtomicInteger(0)
        val clientCalls = AtomicInteger(0)
        ModelRegistry.installCatalog {
            loadInitialCalls.incrementAndGet()
            null
        }
        val updater = ModelsDevUpdater(fakeContext(tmp.newFolder(), prefValues)) {
            clientCalls.incrementAndGet()
            throw CancellationException("stop before network")
        }

        val thrown = runCatching { updater.refresh() }.exceptionOrNull()

        assertTrue(thrown is CancellationException)
        assertEquals(1, loadInitialCalls.get())
        assertEquals(1, clientCalls.get())
        assertEquals(recentAttempt, prefValues["last_attempt_at_ms"])
        assertFalse(updater.status.value.refreshing)
    }

    private fun fakeContext(dir: File, prefsMap: MutableMap<String, Any?>): ContextWrapper {
        val prefs = fakeSharedPreferences(prefsMap)
        return object : ContextWrapper(null) {
            override fun getNoBackupFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }
    }

    private fun fakeSharedPreferences(values: MutableMap<String, Any?>): SharedPreferences {
        lateinit var editor: SharedPreferences.Editor
        editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { _, method, args ->
            when (method.name) {
                "putLong" -> {
                    values[args[0] as String] = args[1] as Long
                    editor
                }
                "remove" -> {
                    values.remove(args[0] as String)
                    editor
                }
                "clear" -> {
                    values.clear()
                    editor
                }
                "commit" -> true
                "apply" -> Unit
                else -> editor
            }
        } as SharedPreferences.Editor
        return Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getLong" -> (values[args[0] as String] as? Long) ?: (args[1] as Long)
                "contains" -> values.containsKey(args[0] as String)
                "getAll" -> HashMap(values)
                "edit" -> editor
                else -> null
            }
        } as SharedPreferences
    }
}

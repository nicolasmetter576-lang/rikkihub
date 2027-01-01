package me.rerere.rikkihub.data.ai

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.registry.ModelsDevCatalog
import me.rerere.common.http.await
import me.rerere.rikkihub.data.oauth.writeFileAtomically
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import java.io.File
import java.util.concurrent.TimeUnit

class ModelsDevUpdater(
    private val context: Context,
    createClient: () -> OkHttpClient,
) {
    @Serializable
    data class Status(val updatedAt: Long, val count: Int, val refreshing: Boolean, val failed: Boolean)

    private val client by lazy {
        createClient().newBuilder()
            .callTimeout(60, TimeUnit.SECONDS)
            .followSslRedirects(false)
            .build()
    }
    private val snapshot = File(context.noBackupFilesDir, "models_dev.json")
    private val state = MutableStateFlow(Status(0L, 0, refreshing = false, failed = false))
    val status = state.asStateFlow()
    private val updateLock = Mutex()

    // Invoked once by the registry's lazy loader, including on offline startup.
    internal fun loadInitial(): ModelsDevCatalog {
        val cached = if (snapshot.length() in 1L..MAX_CACHE_BYTES) {
            try {
                snapshot.inputStream().use(ModelsDevCatalog::decode)
                    .takeIf { it.size >= ModelsDevSnapshot.MIN_ENTRIES }
            } catch (error: Exception) {
                Log.w(TAG, "Ignoring unreadable model catalog", error)
                null
            }
        } else null
        val catalog = cached ?: context.assets.open("models_dev.json").use(ModelsDevCatalog::decode)
        state.value = Status(if (cached != null) snapshot.lastModified() else 0L, catalog.size, false, false)
        return catalog
    }

    internal suspend fun refreshIfDue() = refresh(automatic = true)

    suspend fun refresh(): Status = refresh(automatic = false)

    private fun isAutoRefreshDue(now: Long): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastAttemptAt = prefs.getLong(KEY_LAST_ATTEMPT_AT_MS, Long.MIN_VALUE)
        return lastAttemptAt == Long.MIN_VALUE ||
            now < lastAttemptAt ||
            now - lastAttemptAt >= AUTO_REFRESH_INTERVAL_MS
    }

    private suspend fun refresh(automatic: Boolean): Status = withContext(Dispatchers.IO) {
        if (automatic && !isAutoRefreshDue(System.currentTimeMillis())) {
            return@withContext state.value
        }
        if (!updateLock.tryLock()) return@withContext updateLock.withLock { state.value }
        try {
            if (automatic) {
                val now = System.currentTimeMillis()
                if (!isAutoRefreshDue(now)) return@withContext state.value
                // 失败也按本次尝试计入 4 小时节流，仍允许用户在设置中手动重试。
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putLong(KEY_LAST_ATTEMPT_AT_MS, now)
                    .apply()
            }
            // Resolve the old lazy loader before publishing a new catalog or changing its status.
            ModelRegistry.catalogSize
            state.value = state.value.copy(refreshing = true, failed = false)
            val request = Request.Builder().url("https://models.dev/api.json")
                .header("Accept", "application/json")
                .build()
            val compact = client.newCall(request).await().use { response ->
                check(response.code == 200) { "HTTP ${response.code}" }
                val body = response.body
                require(body.contentLength() <= MAX_DOWNLOAD_BYTES)
                val bounded = object : ForwardingSource(body.source()) {
                    private var total = 0L

                    override fun read(sink: Buffer, byteCount: Long): Long {
                        val read = super.read(sink, byteCount)
                        if (read > 0) {
                            total += read
                            require(total <= MAX_DOWNLOAD_BYTES) { "Catalog download too large" }
                        }
                        return read
                    }
                }
                bounded.buffer().inputStream().use(ModelsDevSnapshot::convert)
            }
            currentCoroutineContext().ensureActive()
            val bytes = compact.encodeToByteArray()
            require(bytes.size <= MAX_CACHE_BYTES)
            val catalog = ModelsDevCatalog.decode(compact)
            require(catalog.size >= ModelsDevSnapshot.MIN_ENTRIES)
            currentCoroutineContext().ensureActive()
            writeFileAtomically(snapshot, bytes)
            ModelRegistry.installCatalog { catalog }
            state.value = Status(snapshot.lastModified(), catalog.size, false, false)
        } catch (cancelled: CancellationException) {
            state.value = state.value.copy(refreshing = false)
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Keeping previous model catalog", error)
            state.value = state.value.copy(refreshing = false, failed = true)
        } finally {
            updateLock.unlock()
        }
        state.value
    }

    private companion object {
        const val TAG = "ModelsDevUpdater"
        const val PREFS_NAME = "models_dev"
        const val KEY_LAST_ATTEMPT_AT_MS = "last_attempt_at_ms"
        const val AUTO_REFRESH_INTERVAL_MS = 4L * 60 * 60 * 1000
        const val MAX_DOWNLOAD_BYTES = 32L * 1024 * 1024
        const val MAX_CACHE_BYTES = 16L * 1024 * 1024
    }
}

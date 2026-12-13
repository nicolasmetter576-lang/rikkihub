package me.rerere.rikkihub.data.ai

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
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

    internal suspend fun runUpdates() {
        ModelRegistry.catalogSize
        while (currentCoroutineContext().isActive) {
            val last = state.value.updatedAt
            val age = System.currentTimeMillis() - last
            if (last > 0 && age in 0L until UPDATE_INTERVAL) {
                delay(UPDATE_INTERVAL - age)
            } else if (refresh().failed) {
                delay(RETRY_INTERVAL)
            }
        }
    }

    suspend fun refresh(): Status = withContext(Dispatchers.IO) {
        // Resolve the old lazy loader before publishing a new catalog or changing its status.
        ModelRegistry.catalogSize
        if (!updateLock.tryLock()) return@withContext updateLock.withLock { state.value }
        try {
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
        const val UPDATE_INTERVAL = 24L * 60 * 60 * 1000
        const val RETRY_INTERVAL = 60L * 60 * 1000
        const val MAX_DOWNLOAD_BYTES = 32L * 1024 * 1024
        const val MAX_CACHE_BYTES = 16L * 1024 * 1024
    }
}

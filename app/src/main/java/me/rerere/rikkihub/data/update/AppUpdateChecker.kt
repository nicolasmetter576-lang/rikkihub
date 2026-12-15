package me.rerere.rikkihub.data.update

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.common.http.await
import me.rerere.rikkihub.BuildConfig
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import java.time.LocalDate
import java.util.concurrent.TimeUnit

data class ReleaseInfo(
    val tag: String,
    val url: String,
) {
    val displayVersion: String
        get() = if (tag.startsWith("v", ignoreCase = true)) tag else "v$tag"
}

sealed interface UpdateCheckStatus {
    data object Idle : UpdateCheckStatus
    data object Checking : UpdateCheckStatus
    data class Available(val release: ReleaseInfo) : UpdateCheckStatus
    data class UpToDate(val latestVersion: String? = null) : UpdateCheckStatus
    data object Failed : UpdateCheckStatus
}

/**
 * Checks GitHub for a newer stable release of Rikkihub.
 *
 * Probes `/releases/latest` redirect first (no GitHub API rate limit, tiny response), and falls
 * back to the GitHub Releases API if a proxy or intermediary hides the 3xx redirect.
 */
class AppUpdateChecker(
    createClient: () -> OkHttpClient,
    private val isAutoCheckEnabled: suspend () -> Boolean,
    private val readLastCheckedDay: () -> Long,
    private val writeLastCheckedDay: (Long) -> Unit,
    private val currentVersionProvider: () -> String = { BuildConfig.VERSION_NAME },
    private val todayEpochDay: () -> Long = { LocalDate.now().toEpochDay() },
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val releaseLatestUrl: String = DEFAULT_RELEASE_LATEST_URL,
    private val apiLatestUrl: String = DEFAULT_API_LATEST_URL,
    private val failureCooldownMillis: Long = DEFAULT_FAILURE_COOLDOWN_MS,
) {
    private val redirectClient by lazy {
        createClient().newBuilder()
            .callTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val apiClient by lazy {
        createClient().newBuilder()
            .callTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(false)
            .build()
    }

    private val checkLock = Mutex()
    private val _status = MutableStateFlow<UpdateCheckStatus>(UpdateCheckStatus.Idle)
    val status: StateFlow<UpdateCheckStatus> = _status.asStateFlow()

    private val _pendingPrompt = MutableStateFlow<ReleaseInfo?>(null)
    val pendingPrompt: StateFlow<ReleaseInfo?> = _pendingPrompt.asStateFlow()

    @Volatile
    private var lastFailedAtMillis: Long = Long.MIN_VALUE

    /**
     * Runs the automatic daily check when the user opens the app for the first time today.
     * Safe to call on every `ON_START`; deduplicates concurrent and same-day calls.
     */
    suspend fun checkIfDue(): Unit = withContext(Dispatchers.IO) {
        if (!checkLock.tryLock()) return@withContext
        try {
            if (!isAutoCheckEnabled()) return@withContext
            val today = todayEpochDay()
            if (readLastCheckedDay() == today) return@withContext
            val now = nowMillis()
            if (lastFailedAtMillis != Long.MIN_VALUE && now - lastFailedAtMillis < failureCooldownMillis) {
                return@withContext
            }

            val release = fetchLatestRelease()
            if (release == null) {
                lastFailedAtMillis = nowMillis()
                return@withContext
            }

            lastFailedAtMillis = Long.MIN_VALUE
            writeLastCheckedDay(today)
            if (isNewerVersion(release.tag, currentVersionProvider())) {
                _status.value = UpdateCheckStatus.Available(release)
                _pendingPrompt.value = release
            } else {
                _status.value = UpdateCheckStatus.UpToDate(release.displayVersion)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            lastFailedAtMillis = nowMillis()
            Log.w(TAG, "Automatic update check failed", error)
        } finally {
            checkLock.unlock()
        }
    }

    /** Manual check from About settings; ignores the daily throttle and reports failures visibly. */
    suspend fun checkNow(): UpdateCheckStatus = withContext(Dispatchers.IO) {
        checkLock.withLock {
            _status.value = UpdateCheckStatus.Checking
            try {
                val release = fetchLatestRelease()
                if (release == null) {
                    _status.value = UpdateCheckStatus.Failed
                    return@withLock _status.value
                }
                lastFailedAtMillis = Long.MIN_VALUE
                writeLastCheckedDay(todayEpochDay())
                val nextStatus = if (isNewerVersion(release.tag, currentVersionProvider())) {
                    UpdateCheckStatus.Available(release)
                } else {
                    UpdateCheckStatus.UpToDate(release.displayVersion)
                }
                _status.value = nextStatus
                nextStatus
            } catch (cancelled: CancellationException) {
                if (_status.value == UpdateCheckStatus.Checking) {
                    _status.value = UpdateCheckStatus.Idle
                }
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Manual update check failed", error)
                _status.value = UpdateCheckStatus.Failed
                UpdateCheckStatus.Failed
            }
        }
    }

    fun consumePrompt(release: ReleaseInfo) {
        _pendingPrompt.compareAndSet(release, null)
    }

    private suspend fun fetchLatestRelease(): ReleaseInfo? {
        val probeUrl = releaseLatestUrl.toHttpUrlOrNull() ?: return null
        fetchViaRedirect(probeUrl)?.let { return it }
        return fetchViaApi(probeUrl)
    }

    private suspend fun fetchViaRedirect(probeUrl: HttpUrl): ReleaseInfo? {
        val request = Request.Builder()
            .url(probeUrl)
            .get()
            .build()
        return try {
            redirectClient.newCall(request).await().use { response ->
                if (response.code !in 300..399) return null
                val location = response.header("Location")?.trim().orEmpty()
                if (location.isEmpty()) return null
                parseReleaseFromRedirect(probeUrl, location)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.d(TAG, "Redirect update probe failed; trying API fallback", error)
            null
        }
    }

    private suspend fun fetchViaApi(probeUrl: HttpUrl): ReleaseInfo? {
        val apiUrl = apiLatestUrl.toHttpUrlOrNull() ?: return null
        val request = Request.Builder()
            .url(apiUrl)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .get()
            .build()
        return try {
            apiClient.newCall(request).await().use { response ->
                if (response.code != 200) return null
                val body = response.body
                if (body.contentLength() > MAX_API_BYTES) return null
                val bounded = object : ForwardingSource(body.source()) {
                    private var total = 0L

                    override fun read(sink: Buffer, byteCount: Long): Long {
                        val read = super.read(sink, byteCount)
                        if (read > 0) {
                            total += read
                            require(total <= MAX_API_BYTES) { "Release metadata too large" }
                        }
                        return read
                    }
                }
                val text = bounded.buffer().use { it.readUtf8() }
                parseReleaseFromApiJson(probeUrl, text)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "GitHub API update fallback failed", error)
            null
        }
    }

    companion object {
        private const val TAG = "AppUpdateChecker"
        const val REPO_OWNER = "nicolasmetter576-lang"
        const val REPO_NAME = "rikkihub"
        const val DEFAULT_RELEASE_LATEST_URL = "https://github.com/$REPO_OWNER/$REPO_NAME/releases/latest"
        const val DEFAULT_API_LATEST_URL = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"
        private const val REQUEST_TIMEOUT_SECONDS = 15L
        private const val MAX_API_BYTES = 512L * 1024L
        private const val DEFAULT_FAILURE_COOLDOWN_MS = 30L * 60L * 1000L

        internal fun parseReleaseFromRedirect(probeUrl: HttpUrl, location: String): ReleaseInfo? {
            val resolved = probeUrl.resolve(location) ?: return null
            if (resolved.scheme != probeUrl.scheme) return null
            if (!resolved.host.equals(probeUrl.host, ignoreCase = true)) return null
            if (resolved.port != probeUrl.port) return null

            val expectedPrefix = expectedTagPathSegments(probeUrl) ?: return null
            val actualSegments = resolved.pathSegments
            if (actualSegments.size != expectedPrefix.size + 1) return null
            if (actualSegments.dropLast(1) != expectedPrefix) return null

            val tag = actualSegments.last().trim()
            if (parseVersion(tag) == null) return null
            val canonicalUrl = resolved.newBuilder()
                .query(null)
                .fragment(null)
                .build()
                .toString()
            return ReleaseInfo(tag = tag, url = canonicalUrl)
        }

        internal fun parseReleaseFromApiJson(probeUrl: HttpUrl, jsonText: String): ReleaseInfo? {
            val obj = runCatching { Json.parseToJsonElement(jsonText).jsonObject }.getOrNull() ?: return null
            if (obj["draft"]?.jsonPrimitive?.booleanOrNull == true) return null
            if (obj["prerelease"]?.jsonPrimitive?.booleanOrNull == true) return null
            val tag = obj["tag_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (parseVersion(tag) == null) return null
            val expectedPrefix = expectedTagPathSegments(probeUrl) ?: return null
            val canonicalUrl = probeUrl.newBuilder()
                .encodedPath("/")
                .apply {
                    expectedPrefix.forEach(::addPathSegment)
                    addPathSegment(tag)
                }
                .query(null)
                .fragment(null)
                .build()
                .toString()
            return ReleaseInfo(tag = tag, url = canonicalUrl)
        }

        private fun expectedTagPathSegments(probeUrl: HttpUrl): List<String>? {
            val segments = probeUrl.pathSegments.filter { it.isNotEmpty() }
            if (segments.size < 2 || segments.last() != "latest") return null
            return segments.dropLast(1) + "tag"
        }

        internal fun isNewerVersion(remoteRaw: String, currentRaw: String): Boolean {
            val remote = parseVersion(remoteRaw) ?: return false
            if (remote.isPreRelease) return false
            val current = parseVersion(currentRaw) ?: return false
            val len = maxOf(remote.parts.size, current.parts.size)
            for (i in 0 until len) {
                val r = remote.parts.getOrElse(i) { 0 }
                val c = current.parts.getOrElse(i) { 0 }
                if (r != c) return r > c
            }
            return current.isPreRelease
        }

        private data class ParsedVersion(val parts: List<Int>, val isPreRelease: Boolean)

        private fun parseVersion(raw: String): ParsedVersion? {
            var s = raw.trim()
            if (s.startsWith("v", ignoreCase = true)) s = s.substring(1)
            s = s.substringBefore('+')
            if (s.isEmpty()) return null
            val dashIndex = s.indexOf('-')
            val core = if (dashIndex >= 0) s.substring(0, dashIndex) else s
            val isPreRelease = dashIndex >= 0 && s.substring(dashIndex + 1).isNotBlank()
            if (dashIndex >= 0 && !isPreRelease) return null
            val rawParts = core.split('.')
            if (rawParts.size < 2) return null
            val parts = rawParts.map { segment ->
                if (segment.isEmpty() || !segment.all(Char::isDigit)) return null
                segment.toIntOrNull() ?: return null
            }
            return ParsedVersion(parts, isPreRelease)
        }
    }
}

package me.rerere.rikkihub.service

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkihub.BuildConfig
import me.rerere.rikkihub.data.cli.AgyPromptTemplate

internal object ContextMaintenance {
    private const val SKILL = "system_skills/cli-context-update/SKILL.md"
    private val mutex = Mutex()
    private lateinit var app: Context
    private lateinit var scope: CoroutineScope
    private val preferences: SharedPreferences
        get() = app.getSharedPreferences("context_maintenance", Context.MODE_PRIVATE)
    val lastCheck: Pair<Long, Int>?
        get() = preferences.let { prefs ->
            prefs.getLong("checkedAt", 0).takeIf { it > 0 }?.let { it to prefs.getInt("rebuilt", 0) }
        }
    @Volatile private var version: String? = null
    @Volatile private var conflictAt = 0L

    fun install(context: Context, appScope: CoroutineScope) {
        app = context.applicationContext
        scope = appScope
        scope.launch(Dispatchers.IO) {
            val prefs = preferences
            val installed = prefs.getString("build", null)
            if (installed != BuildConfig.VERSION_CODE) refresh()
        }
    }

    fun observed(value: String, mismatch: Boolean = false) {
        if (!::scope.isInitialized || value.isBlank()) return
        val now = System.currentTimeMillis()
        if (mismatch) {
            if (now - conflictAt in 0 until 3_600_000L) return
            conflictAt = now
        } else if (version == value) return
        version = value
        scope.launch(Dispatchers.IO) {
            if (mismatch || preferences.getString("cli", null) != value) refresh()
        }
    }

    suspend fun guide() = withContext(Dispatchers.IO) {
        app.assets.open(SKILL).bufferedReader().use { it.readText() }
    }

    fun status(): String = buildJsonObject {
        val prefs = preferences
        val cli = version ?: prefs.getString("cli", null)
        put("cliVersion", cli)
        put("knownVersion", cli != null && AgyPromptTemplate.supports(cli))
        put("managedProfileVerified", prefs.getBoolean("verified", false))
        put("profileVersion", AgyPromptTemplate.MANAGED_VERSION)
        put("checkedAt", prefs.getLong("checkedAt", 0))
        put("rebuilt", prefs.getInt("rebuilt", 0))
        put("method", "offline synthetic fixtures")
    }.toString()

    suspend fun refresh(): Int = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = version
            val count = try {
                check(AgyPromptTemplate.verifyManagedProfile())
                ContextJournal.recalibrate()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("ContextMaintenance", "Local context check failed", e)
                -1
            }
            preferences.edit {
                putLong("checkedAt", System.currentTimeMillis())
                putInt("rebuilt", count)
                putBoolean("verified", count >= 0)
                if (count >= 0) {
                    putString("build", BuildConfig.VERSION_CODE)
                    if (current != null) putString("cli", current)
                }
            }
            count
        }
    }
}

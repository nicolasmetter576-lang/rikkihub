package me.rerere.rikkihub.data.privilege

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

@Serializable
internal data class PrivilegeLocalConfig(
    val rootEnabled: Boolean = false,
    val accessibilitySelectionCapture: Boolean = true,
    val keepAliveForegroundService: Boolean = false,
    val rootKeepAliveEnabled: Boolean = false,
    val userStoppedAssistiveBall: Boolean = false,
    // A new permit invalidates any worker still holding the previous one.
    val watchdogToken: String? = null,
    val watchdogArmedAt: Long = 0L,
    val screenshotVisionPrivacyAccepted: Boolean = false,
) {
    val allowsWatchdog get() = rootEnabled && rootKeepAliveEnabled && !userStoppedAssistiveBall
}

internal class PrivilegeLocalStore(noBackupFilesDir: File) {
    constructor(context: Context) : this(context.noBackupFilesDir)

    internal val file = File(noBackupFilesDir, "privilege_local.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val current = MutableStateFlow(read())
    val state = current.asStateFlow()

    private fun read() = if (file.exists()) {
        runCatching { json.decodeFromString<PrivilegeLocalConfig>(file.readText()) }
            .getOrElse { PrivilegeLocalConfig() }
    } else PrivilegeLocalConfig()

    suspend fun update(transform: (PrivilegeLocalConfig) -> PrivilegeLocalConfig): Unit = withContext(Dispatchers.IO) {
        synchronized(this@PrivilegeLocalStore) {
            val requested = transform(current.value)
            val next = if (requested.allowsWatchdog) requested
            else requested.copy(watchdogToken = null, watchdogArmedAt = 0L)
            if (next != current.value) {
                val temp = File(file.parentFile, "${file.name}.tmp")
                try {
                    temp.outputStream().use {
                        it.write(json.encodeToString(next).encodeToByteArray())
                        it.fd.sync()
                    }
                    Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (e: IOException) {
                    temp.delete()
                    throw e
                }
                current.value = next
            }
        }
    }

    suspend fun setWatchdogArmed(armed: Boolean) = update {
        when {
            !armed -> it.copy(watchdogToken = null, watchdogArmedAt = 0L)
            it.watchdogToken != null || !it.allowsWatchdog -> it
            else -> it.copy(watchdogToken = UUID.randomUUID().toString(), watchdogArmedAt = System.currentTimeMillis())
        }
    }
}

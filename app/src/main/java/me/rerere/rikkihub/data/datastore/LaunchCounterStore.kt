package me.rerere.rikkihub.data.datastore

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * 独立于 `settings.preferences_pb` 的启动次数存储。
 *
 * 生产环境写入 `noBackupFilesDir/launch_count.txt`，避免每次冷启动改写主设置文件时间戳；
 * 测试默认传入 `file = null` 运行在纯内存态，迁移测试可显式传入临时文件。
 */
internal class LaunchCounterStore(private val file: File? = null) {
    private val mutex = Mutex()

    @Volatile
    var isSeeded: Boolean = false
        private set

    private val _count = MutableStateFlow(readExistingOrNull()?.also { isSeeded = true } ?: 0)
    val flow: StateFlow<Int> = _count.asStateFlow()

    suspend fun ensureSeeded(readLegacy: suspend () -> Int?) {
        if (isSeeded) return
        mutex.withLock {
            if (isSeeded) return@withLock
            val diskValue = readExistingOrNull()
            if (diskValue != null) {
                _count.value = diskValue
                isSeeded = true
                return@withLock
            }
            val legacy = readLegacy()
            val initial = legacy ?: 0
            _count.value = initial
            if (legacy != null && file != null) {
                writeToDisk(file, initial)
            }
            isSeeded = true
        }
    }

    suspend fun increment(readLegacy: suspend () -> Int? = { null }): Int {
        ensureSeeded(readLegacy)
        return mutex.withLock {
            val next = _count.value + 1
            if (file != null) writeToDisk(file, next)
            _count.value = next
            isSeeded = true
            next
        }
    }

    suspend fun set(count: Int) {
        mutex.withLock {
            if (file != null) writeToDisk(file, count)
            _count.value = count
            isSeeded = true
        }
    }

    private fun readExistingOrNull(): Int? {
        val target = file ?: return null
        if (!target.isFile) return null
        return runCatching {
            target.readText(StandardCharsets.UTF_8).trim().toIntOrNull()
        }.getOrNull()
    }

    private suspend fun writeToDisk(target: File, value: Int) = withContext(Dispatchers.IO) {
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory) {
            parent.mkdirs()
        }
        val tmp = File(parent ?: File("."), "${target.name}.tmp-${System.nanoTime()}")
        try {
            FileOutputStream(tmp).use { out ->
                out.write("$value\n".toByteArray(StandardCharsets.UTF_8))
                out.fd.sync()
            }
            try {
                Files.move(tmp.toPath(), target.toPath(), REPLACE_EXISTING, ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(tmp.toPath(), target.toPath(), REPLACE_EXISTING)
            }
        } finally {
            tmp.delete()
        }
    }

    companion object {
        const val FILE_NAME = "launch_count.txt"

        fun defaultFile(context: Context): File = File(context.noBackupFilesDir, FILE_NAME)
    }
}

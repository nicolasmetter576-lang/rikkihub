package me.rerere.rikkihub.ui.pages.translator

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.AppScope
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class TranslatorDraftStore internal constructor(
    dir: File,
    private val appScope: CoroutineScope,
    private val disk: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
) {
    private val file: File = File(dir, FILE_NAME)

    constructor(context: Context, appScope: AppScope) : this(
        dir = File(context.noBackupFilesDir, DIR_NAME),
        appScope = appScope,
    )

    suspend fun load(): String? = withContext(disk) {
        try {
            if (!file.isFile) return@withContext null
            file.readText(Charsets.UTF_8).takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read translator draft", e)
            null
        }
    }

    /** 经 AppScope 入队串行写盘/删盘；即使页面销毁取消 viewModelScope 也能安全落盘。 */
    fun saveAsync(text: String, onComplete: ((Boolean) -> Unit)? = null): Job = appScope.launch(disk) {
        val ok = writeOrDeleteBlocking(text)
        onComplete?.invoke(ok)
    }

    internal fun writeOrDeleteBlocking(text: String): Boolean {
        return try {
            if (text.isBlank()) {
                val deleted = !file.exists() || file.delete()
                if (!deleted) {
                    Log.w(TAG, "Failed to delete translator draft: $file")
                }
                file.parentFile?.takeIf { it.isDirectory && it.list()?.isEmpty() == true }?.delete()
                return deleted
            }
            val parent = file.parentFile ?: return false
            if (!parent.isDirectory && !parent.mkdirs()) {
                throw IOException("Translator draft dir unavailable: $parent")
            }
            var tmp: File? = null
            try {
                val created = File.createTempFile(".${file.name}-", ".tmp", parent)
                tmp = created
                FileOutputStream(created).use { out ->
                    out.write(text.toByteArray(Charsets.UTF_8))
                    out.fd.sync()
                }
                try {
                    Files.move(
                        created.toPath(),
                        file.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                } catch (_: Exception) {
                    // 部分文件系统不支持 ATOMIC_MOVE 或抛出 UnsupportedOperationException，降级普通替换
                    Files.move(
                        created.toPath(),
                        file.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }
            } finally {
                tmp?.let { if (it.exists()) it.delete() }
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to persist translator draft", e)
            false
        }
    }

    companion object {
        const val DIR_NAME = "translator-draft"
        private const val FILE_NAME = "source.txt"
        private const val TAG = "TranslatorDraftStore"
    }
}

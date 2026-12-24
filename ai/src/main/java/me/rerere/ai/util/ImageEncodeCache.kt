package me.rerere.ai.util

import org.slf4j.LoggerFactory
import java.io.File
import java.security.MessageDigest

private val logger = LoggerFactory.getLogger("ImageEncodeCache")

/**
 * 发送给模型前处理好的图片（JPEG、PNG 或 WebP 字节）的磁盘缓存，文件名统一用 .jpg。
 *
 * 历史图片在每轮请求、每次工具调用后都会重新构建请求体，没有缓存时每次都要全尺寸解码再 JPEG 编码。
 * key 包含原图路径、修改时间、大小和压缩参数，原图变化后自然换 key；旧条目按最近使用时间淘汰。
 * 由 [me.rerere.ai.provider.ProviderManager] 初始化缓存目录；未初始化时（例如单元测试）不缓存。
 */
object ImageEncodeCache {
    // 压缩逻辑变化时递增，让旧缓存失效
    private const val VERSION = 2
    internal const val MAX_TOTAL_BYTES = 128L * 1024 * 1024

    @Volatile
    private var dir: File? = null

    private var ledgerDir: File? = null
    private val sizesByName = HashMap<String, Long>()
    private var totalBytes: Long = 0L

    @Synchronized
    fun init(cacheDir: File) {
        val nextDir = cacheDir.resolve("encoded_images")
        dir = nextDir
        if (ledgerDir != nextDir) {
            ledgerDir = null
            sizesByName.clear()
            totalBytes = 0L
        }
    }

    @Synchronized
    internal fun resetForTesting() {
        dir = null
        ledgerDir = null
        sizesByName.clear()
        totalBytes = 0L
    }

    @Synchronized
    internal fun ledgerSnapshotForTesting(): Pair<Int, Long> = sizesByName.size to totalBytes

    internal fun get(key: String): File? {
        val file = fileOf(key) ?: return null
        if (!file.isFile || file.length() == 0L) {
            onMissingOrEmpty(file)
            return null
        }
        file.setLastModified(System.currentTimeMillis())
        return file
    }

    internal fun put(key: String, bytes: ByteArray, maxBytes: Long = MAX_TOTAL_BYTES) {
        val target = fileOf(key) ?: return
        runCatching {
            val parent = target.parentFile ?: return
            parent.mkdirs()
            // 先写临时文件再重命名，避免并发请求读到写了一半的缓存
            val temp = File.createTempFile("tmp_", ".part", parent)
            try {
                temp.writeBytes(bytes)
                if (!temp.renameTo(target)) {
                    target.delete()
                    check(temp.renameTo(target)) { "Failed to move cache file to $target" }
                }
            } finally {
                temp.delete()
            }
            recordPutAndTrim(parent, target.name, bytes.size.toLong(), maxBytes)
        }.onFailure {
            logger.warn("Failed to write encoded image cache", it)
        }
    }

    private fun fileOf(key: String): File? {
        val dir = dir ?: return null
        return dir.resolve("${sha256("$VERSION|$key")}.jpg")
    }

    @Synchronized
    private fun onMissingOrEmpty(file: File) {
        val parent = file.parentFile ?: return
        if (ledgerDir != parent) return
        val removed = sizesByName.remove(file.name) ?: return
        totalBytes = (totalBytes - removed).coerceAtLeast(0L)
    }

    @Synchronized
    private fun ensureLedgerLocked(dir: File) {
        if (ledgerDir == dir) return
        sizesByName.clear()
        var sum = 0L
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.extension == "jpg") {
                val len = f.length()
                sizesByName[f.name] = len
                sum += len
            }
        }
        totalBytes = sum
        ledgerDir = dir
    }

    @Synchronized
    private fun recordPutAndTrim(dir: File, fileName: String, newSize: Long, maxBytes: Long) {
        ensureLedgerLocked(dir)
        val oldSize = sizesByName.put(fileName, newSize) ?: 0L
        totalBytes = (totalBytes + newSize - oldSize).coerceAtLeast(0L)
        if (totalBytes <= maxBytes) return

        val files = dir.listFiles()?.filter { it.isFile && it.extension == "jpg" } ?: return
        sizesByName.clear()
        var total = 0L
        for (f in files) {
            val len = f.length()
            sizesByName[f.name] = len
            total += len
        }
        totalBytes = total
        if (total <= maxBytes) return

        // 先取一次修改时间再排序：get() 会并发刷新它，排序中途变化会让 TimSort 抛异常
        val byLastUsed = files.map { it to it.lastModified() }.sortedBy { it.second }
        for ((file, _) in byLastUsed) {
            if (total <= maxBytes) break
            val size = sizesByName[file.name] ?: file.length()
            if (file.delete()) {
                sizesByName.remove(file.name)
                total = (total - size).coerceAtLeast(0L)
            }
        }
        totalBytes = total
    }

    private fun sha256(input: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray())
            .toHexString()
}

package me.rerere.rikkihub.data.db.fts

import android.content.Context
import me.rerere.rikkihub.data.db.AppDatabase
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Collections
import java.util.WeakHashMap

object SimpleDictManager {

    private const val DICT_ASSET_DIR = "simple_dict"
    private const val VERSION_FILE = "version.txt"

    // 主词典已编入 libsimple。更新标记让升级时移除旧副本，回装旧版时也会重新解压完整词典。
    internal const val CURRENT_VERSION = 3

    private val LOCK = Any()

    @Volatile
    private var confirmedDictPath: String? = null

    private val databaseContexts = Collections.synchronizedMap(WeakHashMap<AppDatabase, Context>())

    @Volatile
    private var fallbackContext: Context? = null

    /** 纯路径计算，不触发任何磁盘 I/O 或解压。 */
    fun dictPath(context: Context): String = File(context.filesDir, DICT_ASSET_DIR).absolutePath

    internal fun bindDatabase(database: AppDatabase, context: Context) {
        val appContext = context.applicationContext ?: context
        databaseContexts[database] = appContext
        fallbackContext = appContext
    }

    internal fun ensureExtractedForDatabase(database: AppDatabase) {
        val context = databaseContexts[database] ?: fallbackContext ?: return
        ensureExtracted(context)
    }

    /**
     * 检查目标词典目录是否已就绪为 [CURRENT_VERSION]。
     * 一旦某路径在进程内确认就绪，后续调用走 `@Volatile` 零 I/O 快路径。
     */
    internal fun isReady(context: Context): Boolean {
        val targetPath = dictPath(context)
        if (confirmedDictPath == targetPath) return true
        return synchronized(LOCK) {
            if (confirmedDictPath == targetPath) return@synchronized true
            val versionFile = File(targetPath, VERSION_FILE)
            val ready = versionFile.isFile &&
                versionFile.readText().trim().toIntOrNull() == CURRENT_VERSION
            if (ready) confirmedDictPath = targetPath
            ready
        }
    }

    /**
     * 确保 `assets/simple_dict` 已按 [CURRENT_VERSION] 解压至 `files/simple_dict`，返回词典目录。
     * 已确认就绪时零 I/O 直接返回；首次安装或版本升级时在 [LOCK] 内串行原子替换，
     * 保证 `jieba_query` 绝不读到缺失或半替换中的目录。
     */
    fun ensureExtracted(context: Context): File {
        val targetPath = dictPath(context)
        if (confirmedDictPath == targetPath) return File(targetPath)
        return ensureExtractedTo(
            filesDir = context.filesDir,
            assetDir = DICT_ASSET_DIR,
            currentVersion = CURRENT_VERSION,
            assets = ContextDictAssetSource(context),
        )
    }

    fun extractDict(context: Context): File = ensureExtracted(context)

    internal fun ensureExtractedTo(
        filesDir: File,
        assetDir: String = DICT_ASSET_DIR,
        currentVersion: Int = CURRENT_VERSION,
        assets: DictAssetSource,
    ): File {
        val destDir = File(filesDir, assetDir)
        val targetPath = destDir.absolutePath
        if (currentVersion == CURRENT_VERSION && confirmedDictPath == targetPath) {
            return destDir
        }
        return synchronized(LOCK) {
            if (currentVersion == CURRENT_VERSION && confirmedDictPath == targetPath) {
                return@synchronized destDir
            }
            extractTo(filesDir, assetDir, currentVersion, assets).also { extracted ->
                if (currentVersion == CURRENT_VERSION) {
                    confirmedDictPath = extracted.absolutePath
                } else if (confirmedDictPath == extracted.absolutePath) {
                    confirmedDictPath = null
                }
            }
        }
    }

    internal fun resetCacheForTesting() {
        synchronized(LOCK) {
            confirmedDictPath = null
        }
    }

    /**
     * 核心解压逻辑（JVM 可测）：version 已是最新直接返回；否则解压进同目录的
     * 临时目录，最后写 version 作提交标记，然后原子 rename 替换目标。
     * rename 不可用时回退直拷。任何一步失败都不留下「版本已是最新但内容残缺」
     * 的假象——version.txt 永远最后写。
     */
    internal fun extractTo(
        filesDir: File,
        assetDir: String,
        currentVersion: Int,
        assets: DictAssetSource,
    ): File = synchronized(LOCK) {
        val destDir = File(filesDir, assetDir)
        val versionFile = File(destDir, VERSION_FILE)

        if (versionFile.isFile &&
            versionFile.readText().trim().toIntOrNull() == currentVersion
        ) {
            return destDir
        }

        val tmpDir = File(filesDir, ".$assetDir.tmp").apply {
            deleteRecursively()
            if (!mkdirs()) throw java.io.IOException("Cannot create $absolutePath")
        }
        try {
            copyAssetDir(assets, assetDir, tmpDir)
            // 提交标记最后写：崩溃/中断留下的目录没有最新 version，下次重解压
            File(tmpDir, VERSION_FILE).writeText(currentVersion.toString())
            destDir.deleteRecursively()
            val renamed = try {
                Files.move(
                    tmpDir.toPath(),
                    destDir.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                )
                true
            } catch (e: Exception) {
                false // 某些文件系统不支持 ATOMIC_MOVE，回退直拷
            }
            if (!renamed) {
                if (!destDir.mkdirs() && !destDir.isDirectory) {
                    throw java.io.IOException("Cannot create ${destDir.absolutePath}")
                }
                copyAssetDir(assets, assetDir, destDir)
                File(destDir, VERSION_FILE).writeText(currentVersion.toString())
            }
            destDir
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private fun copyAssetDir(assets: DictAssetSource, assetPath: String, destDir: File) {
        val children = assets.children(assetPath)
        for (name in children) {
            val childAsset = "$assetPath/$name"
            val destFile = File(destDir, name)
            val grandchildren = assets.children(childAsset)
            if (grandchildren.isNotEmpty()) {
                destFile.mkdirs()
                copyAssetDir(assets, childAsset, destFile)
            } else {
                assets.open(childAsset).use { input ->
                    destFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
            }
        }
    }
}

/** assets 的 JVM 可测抽象：list + open 两个原语即可撑起递归拷贝。 */
internal interface DictAssetSource {
    fun children(path: String): List<String>
    fun open(path: String): InputStream
}

private class ContextDictAssetSource(private val context: Context) : DictAssetSource {
    override fun children(path: String): List<String> =
        context.assets.list(path).orEmpty().toList()

    override fun open(path: String): InputStream = context.assets.open(path)
}

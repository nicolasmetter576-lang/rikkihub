package me.rerere.rikkihub.data.db.fts

import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal class MemoryDictAssets(
    private val files: Map<String, ByteArray>,
    private val openDelayMillis: Long = 0L,
) : DictAssetSource {
    override fun children(path: String): List<String> {
        val prefix = "$path/"
        return files.keys.asSequence()
            .filter { it.startsWith(prefix) }
            .map { it.removePrefix(prefix).substringBefore('/') }
            .distinct()
            .sorted()
            .toList()
    }

    override fun open(path: String): ByteArrayInputStream {
        if (openDelayMillis > 0) Thread.sleep(openDelayMillis)
        return ByteArrayInputStream(files.getValue(path))
    }
}

/**
 * 回归：DB onOpen 可能并发触发 extractDict；旧实现先 deleteRecursively 再拷，
 * 并发窗口里一方会删掉另一方刚建好的目录 → copyAssetDir ENOENT → fresh install 崩。
 * 现实现串行 + 临时目录 + 最后写 version，并发必须收敛。
 */
class SimpleDictManagerTest {
    @get:Rule val tmp = TemporaryFolder()

    @Before
    fun setUp() {
        SimpleDictManager.resetCacheForTesting()
    }

    @After
    fun tearDown() {
        SimpleDictManager.resetCacheForTesting()
    }

    private fun assets(
        openDelayMillis: Long = 0L,
        files: Map<String, ByteArray> = mapOf(
            "simple_dict/dict.txt" to "中文字典内容".toByteArray(),
            "simple_dict/sub/nested.bin" to byteArrayOf(1, 2, 3),
        ),
    ) = MemoryDictAssets(files, openDelayMillis)

    @Test
    fun `fresh extraction writes content then the version marker`() {
        val files = tmp.newFolder("files")
        val dest = SimpleDictManager.extractTo(files, "simple_dict", 1, assets())

        assertEquals("中文字典内容", dest.resolve("dict.txt").readText())
        assertEquals("1", dest.resolve("version.txt").readText())
        assertTrue(dest.resolve("sub/nested.bin").isFile)
        assertFalse(files.resolve(".simple_dict.tmp").exists())
    }

    @Test
    fun `current version short circuits without touching assets`() {
        val files = tmp.newFolder("files")
        val dest = SimpleDictManager.extractTo(files, "simple_dict", 1, assets())

        val empty = MemoryDictAssets(emptyMap())
        val again = SimpleDictManager.extractTo(files, "simple_dict", 1, empty)
        assertEquals(dest, again)
        assertEquals("中文字典内容", dest.resolve("dict.txt").readText())
    }

    @Test
    fun `stale or missing version reextracts and cleans tmp`() {
        val files = tmp.newFolder("files")
        val dest = SimpleDictManager.extractTo(files, "simple_dict", 1, assets())
        dest.resolve("version.txt").writeText("0")

        val upgraded = assets(files = mapOf("simple_dict/dict.txt" to "v2".toByteArray()))
        SimpleDictManager.extractTo(files, "simple_dict", 2, upgraded)

        assertEquals("v2", dest.resolve("dict.txt").readText())
        assertEquals("2", dest.resolve("version.txt").readText())
        assertFalse(files.resolve(".simple_dict.tmp").exists())
    }

    @Test
    fun `failed extraction leaves no version marker and tmp is cleaned`() {
        val files = tmp.newFolder("files")
        val failing = object : DictAssetSource {
            override fun children(path: String) = if (path == "simple_dict") listOf("dict.txt") else emptyList()
            override fun open(path: String): ByteArrayInputStream { throw java.io.IOException("boom") }
        }
        try {
            SimpleDictManager.extractTo(files, "simple_dict", 1, failing)
            org.junit.Assert.fail("expected IOException")
        } catch (e: java.io.IOException) {
            // expected
        }
        assertFalse(files.resolve("simple_dict/version.txt").exists())
        assertFalse(files.resolve(".simple_dict.tmp").exists())
        // 失败后重试必须能成功
        val dest = SimpleDictManager.extractTo(files, "simple_dict", 1, assets())
        assertEquals("中文字典内容", dest.resolve("dict.txt").readText())
    }

    @Test
    fun `concurrent extractions converge to a complete dict`() {
        val files = tmp.newFolder("files")
        val source = assets(openDelayMillis = 3) // 慢 IO 放大竞态窗口
        val threads = 8
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val jobs = (1..threads).map {
                pool.submit<File> {
                    start.await()
                    SimpleDictManager.extractTo(files, "simple_dict", 1, source)
                }
            }
            start.countDown()
            jobs.forEach { job ->
                val dir = job.get(20, TimeUnit.SECONDS)
                // 每个调用拿到的都必须是完整目录
                assertEquals("中文字典内容", dir.resolve("dict.txt").readText())
                assertTrue(dir.resolve("sub/nested.bin").isFile)
                assertEquals("1", dir.resolve("version.txt").readText())
            }
            assertFalse(files.resolve(".simple_dict.tmp").exists())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `existing dest dir is preserved when new extraction fails`() {
        val files = tmp.newFolder("files")
        val dest = SimpleDictManager.extractTo(files, "simple_dict", 1, assets())
        dest.resolve("version.txt").writeText("0") // 标记过期，但内容还是好的

        val failing = object : DictAssetSource {
            override fun children(path: String) = if (path == "simple_dict") listOf("dict.txt") else emptyList()
            override fun open(path: String): ByteArrayInputStream { throw java.io.IOException("boom") }
        }
        try {
            SimpleDictManager.extractTo(files, "simple_dict", 2, failing)
            org.junit.Assert.fail("expected IOException")
        } catch (e: java.io.IOException) {
            // expected
        }
        // 旧目录在解压完成前不能被删掉（区别于旧实现先 deleteRecursively）
        assertEquals("中文字典内容", dest.resolve("dict.txt").readText())
        assertFalse(files.resolve(".simple_dict.tmp").exists())
    }

    @Test
    fun `upgrade from v1 to CURRENT_VERSION wipes legacy pos_dict and oversized idf`() {
        assertEquals(2, SimpleDictManager.CURRENT_VERSION)
        val files = tmp.newFolder("files")
        val legacyV1 = assets(
            files = mapOf(
                "simple_dict/jieba.dict.utf8" to "词典 v1".toByteArray(),
                "simple_dict/idf.utf8" to "旧大词典\n".repeat(1000).toByteArray(),
                "simple_dict/pos_dict/prob_emit.utf8" to "dead".toByteArray(),
                "simple_dict/pos_dict/prob_trans.utf8" to "dead".toByteArray(),
            )
        )
        val v1Dir = SimpleDictManager.extractTo(files, "simple_dict", 1, legacyV1)
        assertTrue(v1Dir.resolve("pos_dict/prob_emit.utf8").isFile)
        assertEquals("1", v1Dir.resolve("version.txt").readText())

        val slimV2 = assets(
            files = mapOf(
                "simple_dict/jieba.dict.utf8" to "词典 v2".toByteArray(),
                "simple_dict/idf.utf8" to "劳动防护 13.900677652\n".toByteArray(),
            )
        )
        val v2Dir = SimpleDictManager.ensureExtractedTo(files, assets = slimV2)
        assertFalse("legacy pos_dict must be wiped on v2 upgrade", v2Dir.resolve("pos_dict").exists())
        assertEquals("2", v2Dir.resolve("version.txt").readText())
        assertEquals("劳动防护 13.900677652\n", v2Dir.resolve("idf.utf8").readText())

        // Subsequent ensureExtractedTo hits @Volatile fast-path with zero asset or version.txt reads
        val forbiddenAssets = object : DictAssetSource {
            override fun children(path: String): List<String> = error("should not touch assets on fast path")
            override fun open(path: String): ByteArrayInputStream = error("should not open assets on fast path")
        }
        assertEquals(v2Dir, SimpleDictManager.ensureExtractedTo(files, assets = forbiddenAssets))
    }

    @Test
    fun `packaged simple_dict assets remove pos_dict and keep valid non-empty single-line idf`() {
        val assetRoot = File("src/main/assets/simple_dict")
            .takeIf { it.isDirectory }
            ?: File("app/src/main/assets/simple_dict")
        assertTrue("simple_dict asset directory must exist", assetRoot.isDirectory)
        assertFalse("dead pos_dict must be removed", File(assetRoot, "pos_dict").exists())

        val idfFile = File(assetRoot, "idf.utf8")
        assertTrue("idf.utf8 must exist and never be 0-byte", idfFile.isFile && idfFile.length() > 0L)
        assertTrue("idf.utf8 should be slimmed stub (< 256B)", idfFile.length() < 256L)
        val nonBlankLines = idfFile.readLines(Charsets.UTF_8).filter { it.isNotBlank() }
        assertEquals(1, nonBlankLines.size)
        val parts = nonBlankLines.single().split(' ')
        assertEquals(2, parts.size)
        assertTrue(parts[0].isNotBlank())
        assertNotNull(parts[1].toDoubleOrNull())

        listOf("jieba.dict.utf8", "hmm_model.utf8", "user.dict.utf8", "stop_words.utf8").forEach { required ->
            val f = File(assetRoot, required)
            assertTrue("required dict $required must remain non-empty", f.isFile && f.length() > 0L)
        }
    }
}

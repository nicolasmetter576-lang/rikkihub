package me.rerere.rikkihub.ui.pages.translator

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.Collections
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslatorDraftStoreTest {

    private suspend fun withTempEnv(
        block: suspend (root: File, appScope: CoroutineScope, disk: CoroutineDispatcher) -> Unit,
    ) {
        val root = Files.createTempDirectory("translator-draft-store-").toFile()
        val job = SupervisorJob()
        val appScope = CoroutineScope(job + Dispatchers.IO)
        val disk = Dispatchers.IO.limitedParallelism(1)
        try {
            block(root, appScope, disk)
        } finally {
            job.cancelAndJoin()
            root.deleteRecursively()
        }
    }

    @Test
    fun d1_atomicRoundTripAndBlankDeletesFileAndEmptyParent() = runBlocking<Unit> {
        withTempEnv { root, appScope, disk ->
            val draftDir = File(root, TranslatorDraftStore.DIR_NAME)
            val sourceFile = File(draftDir, "source.txt")
            val store = TranslatorDraftStore(draftDir, appScope, disk)

            val richDraft = buildString(120_000) {
                append("首行中文草稿 🌍🚀✨👨‍👩‍👧‍👦\n")
                append("第二行 CRLF\r\n第三行含制表符\t与符号<>\"'&")
                repeat(2_000) { index ->
                    append("\n段落#").append(index).append("：保留完整 UTF-8 长文内容。")
                }
            }

            val savedOk = CompletableDeferred<Boolean>()
            store.saveAsync(richDraft) { savedOk.complete(it) }.join()
            assertTrue(withTimeout(5_000) { savedOk.await() })
            assertTrue(sourceFile.isFile)
            assertTrue(
                "No .tmp residue should remain after atomic move",
                draftDir.listFiles().orEmpty().none { it.name.endsWith(".tmp") },
            )

            // 模拟重启：新建实例从同一目录读回
            val freshStore = TranslatorDraftStore(draftDir, appScope, disk)
            assertEquals(richDraft, freshStore.load())

            // 空字符串删文件并删空父目录
            val emptyOk = CompletableDeferred<Boolean>()
            freshStore.saveAsync("") { emptyOk.complete(it) }.join()
            assertTrue(withTimeout(5_000) { emptyOk.await() })
            assertFalse(sourceFile.exists())
            assertFalse(draftDir.exists())
            assertNull(freshStore.load())

            // 重新写入后用纯空白清空，同样删文件并删空父目录
            val secondOk = CompletableDeferred<Boolean>()
            freshStore.saveAsync("再次写入草稿") { secondOk.complete(it) }.join()
            assertTrue(withTimeout(5_000) { secondOk.await() })
            assertEquals("再次写入草稿", freshStore.load())

            val blankOk = CompletableDeferred<Boolean>()
            freshStore.saveAsync("   \n\t ") { blankOk.complete(it) }.join()
            assertTrue(withTimeout(5_000) { blankOk.await() })
            assertFalse(sourceFile.exists())
            assertFalse(draftDir.exists())
            assertNull(freshStore.load())
        }
    }

    @Test
    fun d2_serialQueuePreservesOrderWithoutOutOfOrderOverwrite() = runBlocking<Unit> {
        withTempEnv { root, appScope, disk ->
            val draftDir = File(root, TranslatorDraftStore.DIR_NAME)
            val store = TranslatorDraftStore(draftDir, appScope, disk)

            val order = Collections.synchronizedList(mutableListOf<String>())
            val jobA = store.saveAsync("A") { ok -> if (ok) order.add("A") }
            val jobB = store.saveAsync("B") { ok -> if (ok) order.add("B") }

            // 不先 join，直接排队 load()，串行队列必须保证读到后入队的 B
            assertEquals("B", store.load())
            withTimeout(5_000) {
                jobA.join()
                jobB.join()
            }
            assertEquals(listOf("A", "B"), order.toList())

            // 前序大文本写入紧跟短文本 B，同样绝不可乱序反盖
            val heavyA = "大段草稿-A\n".repeat(15_000)
            val round2Order = Collections.synchronizedList(mutableListOf<String>())
            val heavyJob = store.saveAsync(heavyA) { ok -> if (ok) round2Order.add("heavyA") }
            val finalJob = store.saveAsync("B") { ok -> if (ok) round2Order.add("B") }

            assertEquals("B", store.load())
            withTimeout(5_000) {
                heavyJob.join()
                finalJob.join()
            }
            assertEquals(listOf("heavyA", "B"), round2Order.toList())
        }
    }

    @Test
    fun d3_diskReadAndWriteFailuresAreToleratedWithoutCorruptingExistingDraft() = runBlocking<Unit> {
        withTempEnv { root, appScope, disk ->
            // 1. 同名普通文件占位父目录：读返回 null，写回调 false 且不抛异常
            val blockedParent = File(root, "blocked-parent").apply { writeText("sentinel") }
            val blockedStore = TranslatorDraftStore(blockedParent, appScope, disk)

            assertNull(blockedStore.load())
            val blockedWriteOk = CompletableDeferred<Boolean>()
            blockedStore.saveAsync("无法落盘的草稿") { blockedWriteOk.complete(it) }.join()
            assertFalse(withTimeout(5_000) { blockedWriteOk.await() })
            assertTrue(blockedParent.isFile)
            assertEquals("sentinel", blockedParent.readText())

            // 2. 只读目录保护已有完好草稿 + 不可读文件读盘返回 null
            val roDir = File(root, "readonly-draft")
            val sourceFile = File(roDir, "source.txt")
            val roStore = TranslatorDraftStore(roDir, appScope, disk)
            val intactDraft = "原有完好草稿\n不可被失败写入破坏"

            val initOk = CompletableDeferred<Boolean>()
            roStore.saveAsync(intactDraft) { initOk.complete(it) }.join()
            assertTrue(withTimeout(5_000) { initOk.await() })
            assertEquals(intactDraft, roStore.load())

            try {
                Files.setPosixFilePermissions(
                    roDir.toPath(),
                    PosixFilePermissions.fromString("r-xr-xr-x"),
                )

                // 只读目录中写入新稿失败并回调 false，原有完好草稿不受损且无 .tmp 残留
                val overwriteOk = CompletableDeferred<Boolean>()
                roStore.saveAsync("覆盖失败的新稿") { overwriteOk.complete(it) }.join()
                assertFalse(withTimeout(5_000) { overwriteOk.await() })
                assertTrue(roDir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
                assertEquals(intactDraft, roStore.load())

                // 只读目录中清空删盘失败并回调 false，原稿完好
                val deleteOk = CompletableDeferred<Boolean>()
                roStore.saveAsync("") { deleteOk.complete(it) }.join()
                assertFalse(withTimeout(5_000) { deleteOk.await() })
                assertEquals(intactDraft, roStore.load())

                // 草稿文件本身不可读时 load() 吞掉 IOException 返回 null
                Files.setPosixFilePermissions(
                    sourceFile.toPath(),
                    PosixFilePermissions.fromString("---------"),
                )
                assertNull(roStore.load())
            } finally {
                runCatching {
                    Files.setPosixFilePermissions(
                        roDir.toPath(),
                        PosixFilePermissions.fromString("rwx------"),
                    )
                }
                runCatching {
                    if (sourceFile.exists()) {
                        Files.setPosixFilePermissions(
                            sourceFile.toPath(),
                            PosixFilePermissions.fromString("rw-------"),
                        )
                    }
                }
            }

            // 恢复权限后原有草稿依然完整可读
            assertEquals(intactDraft, roStore.load())
        }
    }
}

package me.rerere.workspace.sandbox

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

private val sandboxBlockingSteps: ExecutorService = Executors.newCachedThreadPool { runnable ->
    Thread(runnable, "sandbox-blocking-step").apply { isDaemon = true }
}

/**
 * 在后台线程执行阻塞步骤 [step]，当前线程可中断地等待结果。
 * 等待被中断时立即抛出 [InterruptedException]；后台步骤若最终成功则把结果交给 [onAbandoned] 清理，
 * 若最终失败则回调 [onAbandonedFailure]。
 */
internal fun <T> awaitInterruptibly(
    step: () -> T,
    onAbandoned: (T) -> Unit,
    onAbandonedFailure: (Throwable) -> Unit = {},
): T {
    if (Thread.interrupted()) throw InterruptedException()
    val future = CompletableFuture.supplyAsync({ step() }, sandboxBlockingSteps)
    try {
        return future.get()
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    } catch (e: InterruptedException) {
        future.whenComplete { result, error ->
            if (error == null) {
                runCatching { onAbandoned(result) }
            } else {
                val cause = (error as? java.util.concurrent.CompletionException)?.cause ?: error
                runCatching { onAbandonedFailure(cause) }
            }
        }
        throw e
    }
}

/** 当前线程已被中断时也要完成的收尾工作（如终止已创建但未落库的孤儿沙箱） */
internal fun <T> awaitUninterruptibly(step: () -> T): T =
    CompletableFuture.supplyAsync({ step() }, sandboxBlockingSteps).join()

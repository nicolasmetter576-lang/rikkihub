package me.rerere.rikkihub.claudelife

import android.os.SystemClock
import kotlinx.coroutines.delay
import me.rerere.ai.claudelife.WarmTicker

/** Android 生产实现：SystemClock.elapsedRealtime + kotlinx.coroutines.delay（单调、含深睡流逝时间）。 */
class SystemWarmTicker : WarmTicker {
    override fun nowMs(): Long = SystemClock.elapsedRealtime()

    override suspend fun delayMs(ms: Long) {
        if (ms > 0) delay(ms)
    }
}

/**
 * claudelife :app 侧生产时钟。
 *
 * 后台能力边界：delay 不持唤醒锁；前台精准，退后台进程存活时大概率继续，
 * 锁屏/doze 推迟（晚于计划 15 秒即结束任务），进程被杀即停。
 */
internal fun productionWarmTicker(): WarmTicker = SystemWarmTicker()

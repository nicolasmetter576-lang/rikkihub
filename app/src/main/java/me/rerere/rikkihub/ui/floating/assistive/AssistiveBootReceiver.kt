package me.rerere.rikkihub.ui.floating.assistive

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.privilege.ASSISTIVE_WATCHDOG_WAKE
import me.rerere.rikkihub.service.AssistiveKeepAliveCoordinator
import org.koin.core.context.GlobalContext

class AssistiveBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val koin = GlobalContext.get()
        val pending = goAsync()
        koin.get<AppScope>().launch {
            val coordinator = koin.get<AssistiveKeepAliveCoordinator>()
            val restoreRoot = try {
                withTimeoutOrNull(8_000) { coordinator.restoreAfterBoot() } == true
            } finally {
                pending.finish()
            }
            if (restoreRoot) coordinator.scheduleBootRootRecovery()
        }
    }
}

class AssistiveWatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ASSISTIVE_WATCHDOG_WAKE) return
        val token = intent.getStringExtra("watchdog_token") ?: return
        val koin = GlobalContext.get()
        val pending = goAsync()
        koin.get<AppScope>().launch {
            try {
                withTimeoutOrNull(8_000) { koin.get<AssistiveKeepAliveCoordinator>().watchdogWake(token) }
            } finally {
                pending.finish()
            }
        }
    }
}

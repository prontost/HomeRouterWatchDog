package ru.pront.routercontrol.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import ru.pront.routercontrol.BuildConfig

/**
 * Debug-приёмник удалённого дампа через Termux (`am broadcast ... DEBUG_DUMP`).
 * Локальных файлов не пишет: отправляет метку и последние зонды из памяти на бэкенд.
 */
class DebugDumpReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.DEBUG) return
        val recentCount = ProbeLogger.dumpRecent(200).size
        ProbeLogger.event(
            "debug_dump",
            mapOf(
                "version" to BuildConfig.VERSION_NAME,
                "sdk" to Build.VERSION.SDK_INT,
                "initError" to CrashReporter.lastInitError,
                "recent" to recentCount,
            ),
        )
        ProbeLogger.eventSync(
            "debug_dump_sync",
            mapOf("version" to BuildConfig.VERSION_NAME, "recent" to recentCount),
        )
    }
}

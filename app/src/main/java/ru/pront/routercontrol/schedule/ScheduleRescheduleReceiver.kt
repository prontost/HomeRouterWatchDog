package ru.pront.routercontrol.schedule

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import ru.pront.routercontrol.App

/**
 * Пересоздаёт будильники после перезагрузки телефона, смены времени/часового пояса
 * и обновления приложения. Использует `goAsync()`, так как чтение расписания из Room асинхронно.
 */
class ScheduleRescheduleReceiver : BroadcastReceiver() {
    /** Реагирует только на поддерживаемые системные события и пересчитывает будильники. */
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in SUPPORTED_ACTIONS) return
        val app = context.applicationContext as? App ?: return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                runCatching { app.container.scheduleManager.ensureInitialized() }
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        /** События, после которых будильники нужно пересчитать (загрузка, обновление, смена времени). */
        val SUPPORTED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED",
        )
    }
}

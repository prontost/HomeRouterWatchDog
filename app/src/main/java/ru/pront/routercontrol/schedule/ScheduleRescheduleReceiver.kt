package ru.pront.routercontrol.schedule

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Пересоздаёт будильники после перезагрузки телефона, смены времени/часового пояса и обновления приложения. */
class ScheduleRescheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in SUPPORTED_ACTIONS) return
        runCatching { ScheduleManager.ensureInitialized(context.applicationContext) }
    }

    private companion object {
        val SUPPORTED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED",
        )
    }
}

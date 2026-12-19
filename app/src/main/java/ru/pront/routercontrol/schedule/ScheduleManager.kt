package ru.pront.routercontrol.schedule

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import java.time.ZoneId

/** Планирование будильников расписания через AlarmManager. */
object ScheduleManager {
    const val ACTION_ALARM = "ru.pront.routercontrol.action.SCHEDULED_OPERATION"
    const val EXTRA_ACTION_ID = "action_id"

    /** Создаёт действия по умолчанию (если их ещё не было) и пересчитывает все будильники. */
    fun ensureInitialized(context: Context) {
        val app = context.applicationContext
        runCatching { ScheduleStore(app).ensureDefaults() }
        rescheduleAll(app)
    }

    fun add(context: Context, draft: ScheduleAction): ScheduleAction {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        val prepared = ScheduleTime.prepareAnchor(draft, now, ZoneId.systemDefault())
        val stored = ScheduleStore(app).add(prepared)
        scheduleAction(app, stored)
        return stored
    }

    fun remove(context: Context, id: Long) {
        val app = context.applicationContext
        ScheduleStore(app).remove(id)
        cancel(app, id)
    }

    fun rescheduleAll(context: Context) {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        for (action in ScheduleStore(app).all()) {
            val next = ScheduleTime.nextTrigger(now, action, zone)
            if (next != null) {
                scheduleAt(app, action.id, next)
            } else {
                cancel(app, action.id)
            }
        }
    }

    fun scheduleAction(context: Context, action: ScheduleAction) {
        val next = ScheduleTime.nextTrigger(System.currentTimeMillis(), action)
        if (next != null) {
            scheduleAt(context, action.id, next)
        } else {
            cancel(context, action.id)
        }
    }

    fun cancel(context: Context, id: Long) {
        val am = context.applicationContext.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(
            context.applicationContext,
            requestCode(id),
            alarmIntent(context.applicationContext, id),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        ) ?: return
        runCatching { am.cancel(pi) }
        pi.cancel()
    }

    fun canScheduleExactAlarms(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val am = context.applicationContext.getSystemService(AlarmManager::class.java) ?: return false
        return am.canScheduleExactAlarms()
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.applicationContext.getSystemService(PowerManager::class.java) ?: return false
        return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
    }

    private fun scheduleAt(context: Context, id: Long, triggerAtMillis: Long) {
        val app = context.applicationContext
        val am = app.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(
            app,
            requestCode(id),
            alarmIntent(app, id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        try {
            if (canScheduleExactAlarms(app)) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
            } else {
                // Без разрешения на точные будильники Android может немного задержать запуск.
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
            }
        } catch (e: SecurityException) {
            runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi) }
        }
    }

    private fun alarmIntent(context: Context, id: Long): Intent =
        Intent(context, ScheduleAlarmReceiver::class.java).apply {
            action = ACTION_ALARM
            data = Uri.parse("routercontrol://schedule/action/$id")
            putExtra(EXTRA_ACTION_ID, id)
        }

    private fun requestCode(id: Long): Int = (id xor (id ushr 32)).toInt()
}

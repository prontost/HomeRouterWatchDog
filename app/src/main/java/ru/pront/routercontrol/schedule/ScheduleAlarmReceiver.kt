package ru.pront.routercontrol.schedule

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import ru.pront.routercontrol.log.OperationLog

/** Получает срабатывание будильника и запускает foreground-службу выполнения действия. */
class ScheduleAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ScheduleManager.ACTION_ALARM) return
        val id = intent.getLongExtra(ScheduleManager.EXTRA_ACTION_ID, -1L)
        if (id <= 0L) return
        val app = context.applicationContext
        val action = ScheduleStore(app).find(id)
        if (action == null) {
            ScheduleManager.cancel(app, id)
            return
        }
        val serviceIntent = Intent(app, ScheduledOperationService::class.java)
            .putExtra(ScheduleManager.EXTRA_ACTION_ID, id)
        try {
            ContextCompat.startForegroundService(app, serviceIntent)
        } catch (e: Exception) {
            OperationLog.add(
                "Расписание: не удалось запустить действие (${e.javaClass.simpleName})"
            )
            // Чтобы цепочка повторов не прервалась, планируем следующий запуск.
            ScheduleManager.scheduleAction(app, action)
        }
    }
}

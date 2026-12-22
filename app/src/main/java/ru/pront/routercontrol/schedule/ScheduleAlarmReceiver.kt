package ru.pront.routercontrol.schedule

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import ru.pront.routercontrol.App
import ru.pront.routercontrol.log.OperationLog

/**
 * Получает срабатывание будильника и запускает foreground-службу выполнения действия.
 *
 * Поскольку расписание хранится в Room (асинхронно), используется `goAsync()`:
 * приёмник не завершается, пока не проверит действие и не запустит службу.
 */
class ScheduleAlarmReceiver : BroadcastReceiver() {
    /**
     * Проверяет, что действие ещё существует в Room, и запускает foreground-службу.
     * `goAsync()` удерживает приёмник, пока идёт асинхронная проверка и запуск службы.
     */
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ScheduleManager.ACTION_ALARM) return
        val id = intent.getLongExtra(ScheduleManager.EXTRA_ACTION_ID, -1L)
        if (id <= 0L) return
        val app = context.applicationContext as? App ?: return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val container = app.container
                val found = container.schedules.find(id)
                if (found == null) {
                    container.scheduleManager.cancel(id)
                    return@launch
                }
                // Повторяющееся действие перепланируем сразу при срабатывании, до запуска службы:
                // даже если процесс умрёт во время долгой операции, следующий запуск не потеряется.
                if (found.second.repeatMode != RepeatMode.ONCE) {
                    val firedAt = intent.getLongExtra(ScheduleManager.EXTRA_TRIGGER_AT, 0L)
                    container.scheduleManager.scheduleAfterFire(found.second, firedAt)
                }
                val serviceIntent = Intent(app, OperationService::class.java).apply {
                    action = OperationService.ACTION_SCHEDULED
                    putExtra(OperationService.EXTRA_ACTION_ID, id)
                }
                try {
                    ContextCompat.startForegroundService(app, serviceIntent)
                } catch (e: Exception) {
                    // Следующий будильник уже стоит; остаётся записать ошибку запуска в журнал.
                    OperationLog.add(
                        "Расписание: не удалось запустить действие (${e.javaClass.simpleName})",
                        found.first,
                    )
                }
            } finally {
                pending.finish()
            }
        }
    }
}

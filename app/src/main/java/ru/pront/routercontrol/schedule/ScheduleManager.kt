package ru.pront.routercontrol.schedule

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import ru.pront.routercontrol.data.repo.ProfileRepository
import ru.pront.routercontrol.data.repo.ScheduleRepository
import java.time.ZoneId

/**
 * Планирование будильников расписания через AlarmManager.
 *
 * Зачем класс, а не прежний объект:
 * - расписания теперь лежат в Room и привязаны к профилю, поэтому нужен доступ к репозиторию;
 * - операции с базой асинхронные, и методы стали `suspend`, чтобы не блокировать главный поток;
 * - правила планирования остались прежними: точный будильник при наличии разрешения, иначе
 *   отложенный; уникальный PendingIntent на каждое действие; пересчёт после boot/time/update.
 */
class ScheduleManager(
    context: Context,
    private val repository: ScheduleRepository,
    private val profiles: ProfileRepository,
) {
    /** Application-контекст для AlarmManager и PendingIntent. */
    private val app: Context = context.applicationContext

    /** Флаги «действия по умолчанию уже созданы» по каждому профилю. */
    private val seedPrefs = app.getSharedPreferences("schedule_seed", Context.MODE_PRIVATE)

    /**
     * Создаёт действия по умолчанию для активного профиля (если они ещё ни разу не создавались)
     * и пересчитывает все будильники. Вызывается при старте приложения и в onResume.
     */
    suspend fun ensureInitialized() {
        val active = profiles.active()
        if (active != null) ensureDefaults(active.id)
        rescheduleAll()
    }

    /** Первые два действия профиля: 06:00 включить и 22:00 выключить (ежедневно). */
    private suspend fun ensureDefaults(profileId: Long) {
        val key = "seeded_$profileId"
        if (seedPrefs.getBoolean(key, false)) return
        if (repository.count(profileId) == 0) {
            repository.add(
                profileId,
                ScheduleAction(
                    operation = ScheduleOperation.ENABLE,
                    hour = 6,
                    minute = 0,
                    repeatMode = RepeatMode.DAILY,
                ),
            )
            repository.add(
                profileId,
                ScheduleAction(
                    operation = ScheduleOperation.DISABLE,
                    hour = 22,
                    minute = 0,
                    repeatMode = RepeatMode.DAILY,
                ),
            )
        }
        seedPrefs.edit().putBoolean(key, true).apply()
    }

    /** Добавляет действие к профилю и ставит будильник. */
    suspend fun add(profileId: Long, draft: ScheduleAction): ScheduleAction {
        val prepared = ScheduleTime.prepareAnchor(draft, System.currentTimeMillis(), ZoneId.systemDefault())
        val stored = repository.add(profileId, prepared)
        scheduleAction(stored)
        return stored
    }

    /** Удаляет действие и отменяет его будильник. */
    suspend fun remove(id: Long) {
        repository.remove(id)
        cancel(id)
    }

    /** Пересчитывает будильники для всех действий всех профилей. */
    suspend fun rescheduleAll() {
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        for ((_, action) in repository.all()) {
            val next = ScheduleTime.nextTrigger(now, action, zone)
            if (next != null) scheduleAt(action.id, next) else cancel(action.id)
        }
    }

    /** Ставит (или снимает) будильник для одного действия. */
    fun scheduleAction(action: ScheduleAction) {
        val next = ScheduleTime.nextTrigger(System.currentTimeMillis(), action)
        if (next != null) scheduleAt(action.id, next) else cancel(action.id)
    }

    /**
     * Сразу перепланирует повторяющееся действие после срабатывания будильника.
     *
     * Зачем до запуска службы: если процесс умрёт/будет убит во время долгой операции,
     * следующий будильник уже стоит в AlarmManager и цепочка расписания не оборвётся.
     * Точка отсчёта — максимум из фактического срабатывания и текущего времени: будильник,
     * пришедший чуть раньше или с опозданием, не должен дать повторный запуск на то же время.
     */
    fun scheduleAfterFire(action: ScheduleAction, firedAtMillis: Long) {
        val effectiveNow = maxOf(System.currentTimeMillis(), firedAtMillis)
        val next = ScheduleTime.nextTrigger(effectiveNow, action, ZoneId.systemDefault())
        if (next != null) scheduleAt(action.id, next) else cancel(action.id)
    }

    /** Отменяет будильник действия. */
    fun cancel(id: Long) {
        val am = app.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(
            app,
            requestCode(id),
            alarmIntent(id),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        ) ?: return
        runCatching { am.cancel(pi) }
        pi.cancel()
    }

    /** Ставит будильник на конкретное время; при отсутствии разрешения — неточный. */
    private fun scheduleAt(id: Long, triggerAtMillis: Long) {
        val am = app.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(
            app,
            requestCode(id),
            alarmIntent(id, triggerAtMillis),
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

    /**
     * Intent, который получит `ScheduleAlarmReceiver` при срабатывании.
     * Время срабатывания кладём в extra, чтобы receiver корректно посчитал следующий запуск
     * (даже если будильник пришёл раньше или позже запланированного момента).
     */
    private fun alarmIntent(id: Long, triggerAtMillis: Long = 0L): Intent =
        Intent(app, ScheduleAlarmReceiver::class.java).apply {
            action = ACTION_ALARM
            data = Uri.parse("routercontrol://schedule/action/$id")
            putExtra(EXTRA_ACTION_ID, id)
            putExtra(EXTRA_TRIGGER_AT, triggerAtMillis)
        }

    /** Уникальный requestCode для PendingIntent: старшие и младшие 32 бита id. */
    private fun requestCode(id: Long): Int = (id xor (id ushr 32)).toInt()

    companion object {
        /** Action будильника, который принимает `ScheduleAlarmReceiver`. */
        const val ACTION_ALARM = "ru.pront.routercontrol.action.SCHEDULED_OPERATION"

        /** Ключ id действия расписания в Intent будильника. */
        const val EXTRA_ACTION_ID = "action_id"

        /** Момент, на который был поставлен сработавший будильник (epoch millis). */
        const val EXTRA_TRIGGER_AT = "trigger_at"

        /** Разрешены ли точные будильники (Android 12+ требует отдельного разрешения). */
        fun canScheduleExactAlarms(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
            val am = context.applicationContext.getSystemService(AlarmManager::class.java) ?: return false
            return am.canScheduleExactAlarms()
        }

        /** Отключена ли оптимизация батареи для приложения. */
        fun isIgnoringBatteryOptimizations(context: Context): Boolean {
            val pm = context.applicationContext.getSystemService(PowerManager::class.java) ?: return false
            return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
        }
    }
}

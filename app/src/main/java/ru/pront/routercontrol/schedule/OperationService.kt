package ru.pront.routercontrol.schedule

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.pront.routercontrol.App
import ru.pront.routercontrol.MainActivity
import ru.pront.routercontrol.R
import ru.pront.routercontrol.domain.InternetAction
import ru.pront.routercontrol.domain.OperationRequest
import ru.pront.routercontrol.domain.OperationSource
import ru.pront.routercontrol.log.OperationLog

/**
 * Foreground-служба выполнения операций — как ручных, так и плановых.
 *
 * Зачем объединять ручные и плановые действия в одной службе:
 * - операция теперь может ждать роутер без таймаута; если запускать её из ViewModel,
 *   закрытие экрана/смерть процесса оборвут ожидание. Foreground-служба живёт до конца
 *   действия (или до замены новым действием);
 * - любое новое действие (кнопка или будильник) приходит новым `onStartCommand` в ту же
 *   службу; координатор отменяет предыдущее действие и запускает новое;
 * - уведомление показывает текущий шаг, а после завершения служба останавливается.
 */
class OperationService : Service() {
    /** Собственный scope службы: отменяется в onDestroy, чтобы операции не текли после остановки. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Менеджер уведомлений для обновления прогресса операции. */
    private val notificationManager: NotificationManager? by lazy {
        getSystemService(NotificationManager::class.java)
    }

    /** Последний startId: старый завершившийся Job не должен останавливать службу с новым действием. */
    @Volatile
    private var latestStartId: Int = -1

    /** Job сбора прогресса для обновления уведомления. */
    private var notificationJob: Job? = null

    /** Служба не предоставляет bind-интерфейс: запускается только через startForegroundService. */
    override fun onBind(intent: Intent?): IBinder? = null

    /** Создаёт канал уведомлений и подписывает уведомление на текущий прогресс координатора. */
    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        // Пока служба жива, уведомление следует за текущим шагом координатора.
        notificationJob = scope.launch {
            getApp().container.coordinator.running.collect { running ->
                val text = running?.let { describe(running.request, it.progress?.title) }
                    ?: "Операция завершена"
                updateNotification(text)
            }
        }
    }

    /**
     * Принимает новый запуск (ручной или плановый): поднимает foreground-уведомление,
     * передаёт действие координатору и ждёт его завершения. Новый onStartCommand
     * отменяет предыдущее действие внутри координатора.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = getApp()
        val started = startForegroundSafe("Подготовка действия…")
        if (!started) {
            OperationLog.add("Система не разрешила фоновую службу для действия")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        latestStartId = startId

        scope.launch {
            try {
                val request = resolveRequest(app, intent)
                if (request == null) {
                    stopIfLatest(startId)
                    return@launch
                }
                val job = app.container.coordinator.start(request, scope)
                job.join()
                // Если это было плановое действие — перепланируем/удаляем его после завершения.
                finishScheduled(app, intent)
            } finally {
                stopIfLatest(startId)
            }
        }
        return START_NOT_STICKY
    }

    /** Останавливает сбор прогресса и отменяет корутины службы при уничтожении. */
    override fun onDestroy() {
        notificationJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    /** Достаёт приложение-контейнер. */
    private fun getApp(): App = application as App

    /**
     * Превращает Intent службы в [OperationRequest].
     *
     * Для ручного запуска профиль берётся из активного профиля; для планового — из действия
     * расписания (действие помнит свой профиль), а его подпись попадает в имя действия.
     */
    private suspend fun resolveRequest(app: App, intent: Intent?): OperationRequest? {
        val container = app.container
        return when (intent?.action) {
            ACTION_MANUAL -> {
                val enable = intent.getBooleanExtra(EXTRA_ENABLE, true)
                val profile = container.profiles.active()
                if (profile == null) {
                    OperationLog.add("Ручное действие не запущено: не выбран профиль роутера")
                    null
                } else {
                    OperationRequest(
                        action = if (enable) InternetAction.ENABLE else InternetAction.DISABLE,
                        source = OperationSource.MANUAL,
                        profileId = profile.id,
                    )
                }
            }
            ACTION_SCHEDULED -> {
                val actionId = intent.getLongExtra(EXTRA_ACTION_ID, -1L)
                val found = if (actionId > 0L) container.schedules.find(actionId) else null
                if (found == null) {
                    OperationLog.add("Расписание: действие не найдено, пропуск")
                    container.scheduleManager.rescheduleAll()
                    null
                } else {
                    val (profileId, action) = found
                    val label = ScheduleTime.formatTime(action.hour, action.minute)
                    OperationLog.add(
                        "Расписание: запуск действия «${ScheduleTime.describeAction(action)}»",
                        profileId,
                    )
                    OperationRequest(
                        action = if (action.operation == ScheduleOperation.ENABLE) {
                            InternetAction.ENABLE
                        } else {
                            InternetAction.DISABLE
                        },
                        source = OperationSource.SCHEDULE,
                        profileId = profileId,
                        scheduleLabel = label,
                    )
                }
            }
            else -> null
        }
    }

    /** После планового действия удаляет разовое или пересчитывает будильники повторяющегося. */
    private suspend fun finishScheduled(app: App, intent: Intent?) {
        if (intent?.action != ACTION_SCHEDULED) return
        val actionId = intent.getLongExtra(EXTRA_ACTION_ID, -1L)
        val found = if (actionId > 0L) app.container.schedules.find(actionId) else null
        val manager = app.container.scheduleManager
        if (found != null && found.second.repeatMode == RepeatMode.ONCE) {
            manager.remove(actionId)
        } else {
            // Даже при ошибке планируем следующий запуск, чтобы расписание не «умерло».
            manager.rescheduleAll()
        }
    }

    /** Останавливает службу, только если это последний пришедший запрос. */
    private suspend fun stopIfLatest(startId: Int) {
        if (startId != latestStartId) return
        withContext(Dispatchers.Main) {
            ServiceCompat.stopForeground(this@OperationService, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        }
    }

    /** Короткая строка уведомления: источник действия + текущий шаг. */
    private fun describe(request: OperationRequest, stepTitle: String?): String {
        val prefix = if (request.source == OperationSource.SCHEDULE) "Расписание" else "Операция"
        return if (stepTitle != null) "$prefix: $stepTitle" else "$prefix: ${request.action.title}"
    }

    /** Запуск foreground с защитой от исключений на разных версиях Android. */
    private fun startForegroundSafe(text: String): Boolean {
        return try {
            val notification = buildNotification(text)
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Обновляет текст уведомления, если пользователь не отключил уведомления приложения. */
    private fun updateNotification(text: String) {
        runCatching {
            if (notificationManager?.areNotificationsEnabled() == false) return
            notificationManager?.notify(NOTIFICATION_ID, buildNotification(text))
        }
    }

    /** Собирает низкоприоритетное ongoing-уведомление со ссылкой на главный экран. */
    private fun buildNotification(text: String): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("Управление интернетом")
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    /** Канал уведомлений службы (Android 8+). */
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Действия с интернетом",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Выполнение ручных и плановых действий с интернетом"
            setShowBadge(false)
        }
        notificationManager?.createNotificationChannel(channel)
    }

    companion object {
        /** Action ручного запуска из UI. */
        const val ACTION_MANUAL = "ru.pront.routercontrol.action.MANUAL_OPERATION"

        /** Action планового запуска из `ScheduleAlarmReceiver`. */
        const val ACTION_SCHEDULED = "ru.pront.routercontrol.action.SCHEDULED_OPERATION"

        /** true — включить интернет, false — выключить (для ручного запуска). */
        const val EXTRA_ENABLE = "enable"

        /** id действия расписания (для планового запуска). */
        const val EXTRA_ACTION_ID = "action_id"

        /** Канал уведомлений службы (важность LOW, без звука). */
        private const val CHANNEL_ID = "scheduled_operations"

        /** Постоянный id уведомления: одно уведомление на все операции. */
        private const val NOTIFICATION_ID = 4201
    }
}

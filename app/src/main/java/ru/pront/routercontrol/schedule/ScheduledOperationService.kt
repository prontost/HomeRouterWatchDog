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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import ru.pront.routercontrol.MainActivity
import ru.pront.routercontrol.R
import ru.pront.routercontrol.captcha.CaptchaAssets
import ru.pront.routercontrol.captcha.CaptchaSolver
import ru.pront.routercontrol.data.AppSettings
import ru.pront.routercontrol.domain.InternetSwitchUseCase
import ru.pront.routercontrol.domain.OperationGate
import ru.pront.routercontrol.domain.toUserMessage
import ru.pront.routercontrol.log.OperationLog
import ru.pront.routercontrol.net.WifiAutoConnect
import ru.pront.routercontrol.net.WifiNetworkBinder

/**
 * Foreground-служба, которая выполняет действие расписания: включает или выключает интернет
 * тем же сценарием, что и ручная операция. Работает при выключенном экране и закрытом приложении.
 */
class ScheduledOperationService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val notificationManager: NotificationManager? by lazy {
        getSystemService(NotificationManager::class.java)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val actionId = intent?.getLongExtra(ScheduleManager.EXTRA_ACTION_ID, -1L) ?: -1L
        if (actionId <= 0L) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val action = ScheduleStore(this).find(actionId)
        if (action == null) {
            ScheduleManager.rescheduleAll(this)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val started = startForegroundSafe(
            "Расписание: ${ScheduleTime.describeAction(action)}"
        )
        if (!started) {
            OperationLog.add("Расписание: система не разрешила фоновую службу")
            ScheduleManager.scheduleAction(this, action)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        scope.launch {
            try {
                runAction(action)
            } finally {
                withContext(Dispatchers.Main) {
                    ServiceCompat.stopForeground(this@ScheduledOperationService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf(startId)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun runAction(action: ScheduleAction) {
        val enable = action.operation == ScheduleOperation.ENABLE
        OperationLog.add(
            "Расписание: запуск действия «${ScheduleTime.describeAction(action)}»"
        )
        var completed = false
        try {
            OperationGate.mutex.withLock {
                OperationGate.setScheduledOperation(enable)
                try {
                    val settings = AppSettings(this)
                    val config = settings.config()
                    if (config.username.isBlank() || config.password.isBlank()) {
                        OperationLog.add("Расписание: пропущено — не указаны логин и пароль в настройках")
                        completed = true
                        return@withLock
                    }
                    val binder = WifiNetworkBinder(this)
                    val wifiAutoConnect = WifiAutoConnect(this)
                    val solver = CaptchaSolver(CaptchaAssets.load(assets))
                    val useCase = InternetSwitchUseCase(settings, binder, solver, wifiAutoConnect)
                    val result = runCatching {
                        useCase.execute(enable) { progress ->
                            updateNotification("Расписание: ${progress.title}")
                        }
                    }
                    result.onSuccess { status ->
                        val text = if (enable) {
                            "Интернет включён (режим ${status.modeLabel}, IP ${status.wanIp.ifEmpty { "—" }})"
                        } else {
                            "Интернет выключен (соединение с провайдером отсутствует)"
                        }
                        OperationLog.add("Расписание: готово — $text")
                        completed = true
                    }.onFailure { error ->
                        if (error is CancellationException) throw error
                        OperationLog.add("Расписание: ошибка — ${error.toUserMessage()}")
                    }
                } finally {
                    OperationGate.setScheduledOperation(null)
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            OperationLog.add("Расписание: ошибка — ${error.toUserMessage()}")
        } finally {
            val store = ScheduleStore(this)
            if (action.repeatMode == RepeatMode.ONCE) {
                store.remove(action.id)
                ScheduleManager.cancel(this, action.id)
            } else {
                // Даже при ошибке планируем следующий запуск, чтобы расписание не «умерло».
                ScheduleManager.rescheduleAll(this)
            }
            if (completed) {
                updateNotification("Расписание: действие выполнено")
            }
        }
    }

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

    private fun updateNotification(text: String) {
        runCatching {
            if (notificationManager?.areNotificationsEnabled() == false) return
            notificationManager?.notify(NOTIFICATION_ID, buildNotification(text))
        }
    }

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

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Действия по расписанию",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Выполнение включения и выключения интернета по расписанию"
            setShowBadge(false)
        }
        notificationManager?.createNotificationChannel(channel)
    }

    private companion object {
        const val CHANNEL_ID = "scheduled_operations"
        const val NOTIFICATION_ID = 4201
    }
}

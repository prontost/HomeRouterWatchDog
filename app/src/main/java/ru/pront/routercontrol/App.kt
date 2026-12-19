package ru.pront.routercontrol

import android.app.Application
import ru.pront.routercontrol.data.AppSettings
import ru.pront.routercontrol.log.OperationLog
import ru.pront.routercontrol.net.WifiAutoConnect
import ru.pront.routercontrol.schedule.ScheduleManager

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // Журнал операций переживает перезапуск процесса (включая плановые запуски в фоне).
        runCatching { OperationLog.attach(this) }
        // Восстанавливаем расписание: создаём действия по умолчанию и пересоздаём будильники.
        runCatching { ScheduleManager.ensureInitialized(this) }
        // Восстанавливаем Wi-Fi-предложение, если система его потеряла (например, после сброса настроек сети).
        runCatching {
            val config = AppSettings(this).config()
            if (config.wifiSsid.isNotBlank()) {
                WifiAutoConnect(this).ensureRegistered(config.wifiSsid, config.wifiPassword)
            }
        }
    }
}

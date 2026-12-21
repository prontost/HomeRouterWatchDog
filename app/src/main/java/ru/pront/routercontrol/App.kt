package ru.pront.routercontrol

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import ru.pront.routercontrol.data.AppContainer
import ru.pront.routercontrol.debug.ProbeLogger
import ru.pront.routercontrol.log.OperationLog

/**
 * Точка входа процесса.
 *
 * Порядок инициализации важен:
 * 1. Зонды (debug) — до всего остального, чтобы ловить события старта.
 * 2. Контейнер и миграция старых данных в Room/DataStore/Keystore.
 * 3. Журнал — после миграции, чтобы подхватить перенесённые записи.
 * 4. Фоновая часть: восстановление Wi-Fi-предложения и будильников расписания.
 */
class App : Application() {
    /** Контейнер зависимостей; создаётся один раз в onCreate. */
    lateinit var container: AppContainer
        private set

    /** Фоновый scope уровня процесса для инициализации, не блокирующей старт UI. */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Инициализация процесса: зонды → контейнер/миграция → журнал → фоновые задачи. */
    override fun onCreate() {
        super.onCreate()
        ProbeLogger.attach(this)
        container = AppContainer(this)
        container.initialize()
        OperationLog.attach(container.logs)

        // Восстанавливаем расписание и Wi-Fi-предложение в фоне: они не нужны для первого кадра.
        appScope.launch {
            runCatching { container.scheduleManager.ensureInitialized() }
            runCatching {
                val profile = container.profiles.active() ?: return@runCatching
                if (profile.wifiSsid.isNotBlank()) {
                    val credentials = container.profiles.credentials(profile.id)
                    container.wifiAutoConnect.ensureRegistered(profile.wifiSsid, credentials.wifiPassword)
                }
            }
        }
    }
}

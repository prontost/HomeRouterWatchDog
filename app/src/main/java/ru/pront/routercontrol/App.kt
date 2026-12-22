package ru.pront.routercontrol

import android.app.Application
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import ru.pront.routercontrol.data.AppContainer
import ru.pront.routercontrol.debug.CrashReporter
import ru.pront.routercontrol.debug.DebugBridge
import ru.pront.routercontrol.debug.DebugConfig
import ru.pront.routercontrol.debug.EarlyDiag
import ru.pront.routercontrol.debug.ProbeLogger
import ru.pront.routercontrol.log.OperationLog

/**
 * Точка входа процесса.
 *
 * Порядок инициализации важен:
 * 1. Обработчик падений (debug) и зонды — до всего остального, чтобы ловить события старта.
 * 2. Контейнер и миграция старых данных в Room/DataStore/Keystore.
 * 3. Журнал — после миграции, чтобы подхватить перенесённые записи.
 * 4. Фоновая часть: восстановление Wi-Fi-предложения и будильников расписания.
 */
class App : Application() {
    /** Контейнер зависимостей; создаётся один раз в onCreate. */
    lateinit var container: AppContainer
        private set

    /** Готов ли контейнер (для удалённой диагностики через debug-мост). */
    @Volatile
    var containerInitialized: Boolean = false
        private set

    /** Текст ошибки инициализации, если она была перехвачена без падения. */
    @Volatile
    var initError: String? = null
        private set

    /** Фоновый scope уровня процесса для инициализации, не блокирующей старт UI. */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Самый ранний обработчик: фиксируем факт привязки контекста и ставим перехват падений. */
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // Сначала читаем секретный runtime-флаг отладки: от него зависят все ранние метки.
        // runCatching обязателен: ошибка отладочной инициализации не должна ломать запуск.
        runCatching { DebugConfig.ensureInit(this) }
        EarlyDiag.append(this, "attachBaseContext_start")
        runCatching { CrashReporter.install(this) }
        runCatching { ProbeLogger.attach(this) }
        val httpOk = runCatching { ProbeLogger.eventSync("attach_base") }.getOrDefault(false)
        EarlyDiag.append(this, "attachBaseContext_done", "http=$httpOk")
    }

    /** Инициализация процесса: падения/зонды → контейнер/миграция → журнал → фоновые задачи. */
    override fun onCreate() {
        super.onCreate()
        runCatching { DebugConfig.ensureInit(this) }
        EarlyDiag.append(this, "app_onCreate_start")
        CrashReporter.install(this)
        ProbeLogger.attach(this)
        ProbeLogger.event("app_oncreate_start", mapOf("sdk" to Build.VERSION.SDK_INT))
        // В release-манифесте нет debug-провайдера, поэтому мост стартует и из App.
        runCatching { DebugBridge.start(this) }
        container = AppContainer(this)
        // Ошибка миграции/инициализации не должна ронять приложение: фиксируем её в зондах,
        // а UI сам покажет, что данных нет. При выключенном отладочном режиме ProbeLogger/CrashReporter — no-op.
        runCatching { container.initialize() }
            .onFailure {
                initError = it.stackTraceToString()
                CrashReporter.record("container.initialize", it)
            }
            .onSuccess { ProbeLogger.event("app_oncreate_initialized") }
        runCatching { OperationLog.attach(container.logs) }
            .onFailure { CrashReporter.record("OperationLog.attach", it) }
        containerInitialized = true
        EarlyDiag.append(this, "container_initialized", "error=${initError != null}")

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
            runCatching {
                EarlyDiag.append(this@App, "background_init_done")
                ProbeLogger.event("app_started")
            }
        }
    }
}

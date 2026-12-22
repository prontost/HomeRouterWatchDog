package ru.pront.routercontrol

import android.app.Application
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import ru.pront.routercontrol.data.AppContainer
import ru.pront.routercontrol.log.OperationLog

/**
 * Точка входа процесса.
 *
 * Порядок инициализации важен:
 * 1. В debug-варианте — ранняя инициализация отладки через [DiagHooks]; в release это no-op.
 * 2. Контейнер и миграция старых данных в Room/DataStore/Keystore.
 * 3. Журнал — после миграции, чтобы подхватить перенесённые записи.
 * 4. Фоновая часть: восстановление Wi-Fi-предложения и будильников расписания.
 */
class App : Application() {
    /** Контейнер зависимостей; создаётся один раз в onCreate. */
    lateinit var container: AppContainer
        private set

    /** Готов ли контейнер (используется отладочным мостом в debug-варианте). */
    @Volatile
    var containerInitialized: Boolean = false
        private set

    /** Текст ошибки инициализации, если она была перехвачена без падения. */
    @Volatile
    var initError: String? = null
        private set

    /** Фоновый scope уровня процесса для инициализации, не блокирующей старт UI. */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Самый ранний этап: в debug-варианте ставит перехват падений и зонды до onCreate. */
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        DiagHooks.onAttachBaseContext(this)
    }

    /** Инициализация процесса: диагностика → контейнер/миграция → журнал → фоновые задачи. */
    override fun onCreate() {
        super.onCreate()
        DiagHooks.onAppCreate(this)
        container = AppContainer(this)
        // Ошибка миграции/инициализации не должна ронять приложение: фиксируем её в зондах,
        // а UI сам покажет, что данных нет. В release DiagHooks — no-op.
        runCatching { container.initialize() }
            .onFailure {
                initError = it.stackTraceToString()
                DiagHooks.recordError(this, "container.initialize", it)
            }
            .onSuccess { DiagHooks.event("app_oncreate_initialized") }
        runCatching { OperationLog.attach(container.logs) }
            .onFailure { DiagHooks.recordError(this, "OperationLog.attach", it) }
        containerInitialized = true
        DiagHooks.early(this, "container_initialized", "error=${initError != null}")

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
                DiagHooks.early(this@App, "background_init_done")
                DiagHooks.event("app_started")
            }
        }
    }
}

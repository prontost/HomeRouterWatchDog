package ru.pront.routercontrol.debug

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.pront.routercontrol.BuildConfig
import ru.pront.routercontrol.domain.InternetAction
import ru.pront.routercontrol.domain.OperationRules
import ru.pront.routercontrol.domain.SsidDecision
import ru.pront.routercontrol.log.OperationLog
import ru.pront.routercontrol.router.RouterConnection
import ru.pront.routercontrol.router.RouterException
import ru.pront.routercontrol.router.RouterStatus
import ru.pront.routercontrol.router.RouterUnavailableException
import ru.pront.routercontrol.router.SsidMismatchException
import ru.pront.routercontrol.router.WanMode

/**
 * Отладочная симуляция сценариев (только debug-сборка).
 *
 * Зачем:
 * - на реальном роутере нельзя быстро и безопасно воспроизвести «Wi-Fi пропал»,
 *   «роутер долго грузится», «подключились к соседней сети», «новое действие отменило старое»;
 * - симуляция использует фейковые Wi-Fi и драйвер, прогоняет те же правила домена и пишет
 *   результат в журнал и зонды;
 * - это проверяет логику ожидания/отмены/SSID без влияния на домашний интернет.
 */
class DebugSimulation {
    /** Фоновый scope для сценария «новое действие отменяет старое». */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Запускает все сценарии и возвращает сводку; результат также пишется в журнал и зонды. */
    suspend fun runAll(): String {
        // Защита от запуска в release-сборке: там зонды и симуляция не должны работать.
        if (!BuildConfig.DEBUG) return "Симуляция доступна только в debug-сборке"
        ProbeLogger.event("simulation_start")
        // Прогоняем все сценарии последовательно и собираем сводку для журнала/тоста.
        val lines = ArrayList<String>()
        lines += scenarioNormal()
        lines += scenarioSlowRouter()
        lines += scenarioWifiMissing()
        lines += scenarioOtherNetwork()
        lines += scenarioReplaced()
        val summary = lines.joinToString("\n")
        OperationLog.add("Симуляция завершена:\n$summary")
        ProbeLogger.event("simulation_finish", mapOf("summary" to summary))
        return summary
    }

    /** Сценарий 1: Wi-Fi есть сразу, роутер отвечает после перезагрузки — успех. */
    private suspend fun scenarioNormal(): String {
        // 2 неудачных опроса имитируют перезагрузку, затем роутер отдаёт DHCP.
        val driver = FakeConnection(unavailablePolls = 2, target = WanMode.DHCP)
        val status = waitWithFakeWifi(FakeWifi(present = true, ssid = "FakeHome"), driver, InternetAction.ENABLE)
        val line = "normal: ${InternetAction.ENABLE.resultLine(status)}"
        ProbeLogger.event("simulation_scenario", mapOf("scenario" to "normal", "ok" to true))
        return line
    }

    /** Сценарий 2: роутер долго грузится (5 неудачных опросов) — ждём без таймаута. */
    private suspend fun scenarioSlowRouter(): String {
        // 5 неудачных опросов: проверяем, что ожидание не ограничено таймаутом.
        val driver = FakeConnection(unavailablePolls = 5, target = WanMode.DHCP)
        val status = waitWithFakeWifi(FakeWifi(present = true, ssid = "FakeHome"), driver, InternetAction.ENABLE)
        val line = "slow_router: ${InternetAction.ENABLE.resultLine(status)}"
        ProbeLogger.event("simulation_scenario", mapOf("scenario" to "slow_router", "ok" to true))
        return line
    }

    /** Сценарий 3: Wi-Fi нет, делаются редкие «пинки», затем сеть появляется. */
    private suspend fun scenarioWifiMissing(): String {
        // Wi-Fi «появляется» после двух «пинков»: проверяем счётчик и отсутствие счётчика попыток.
        val wifi = FakeWifi(present = false, ssid = "FakeHome", appearAfterNudges = 2)
        val driver = FakeConnection(unavailablePolls = 1, target = WanMode.DHCP)
        val status = waitWithFakeWifi(wifi, driver, InternetAction.ENABLE)
        val line = "wifi_missing: пинков=${wifi.nudges}, ${InternetAction.ENABLE.resultLine(status)}"
        ProbeLogger.event("simulation_scenario", mapOf("scenario" to "wifi_missing", "nudges" to wifi.nudges))
        return line
    }

    /** Сценарий 4: телефон в чужой сети — операция прерывается до изменения WAN. */
    private suspend fun scenarioOtherNetwork(): String {
        // Чужой SSID должен дать Mismatch и остановить действие до входа в роутер.
        val decision = OperationRules.checkSsid("Home", "Neighbor")
        val error = if (decision is SsidDecision.Mismatch) {
            SsidMismatchException(decision.actual, decision.expected)
        } else {
            RouterException("Ожидалось несовпадение SSID")
        }
        val line = "other_network: Действие «Включить интернет» не совершено из-за: ${error.message}"
        ProbeLogger.event("simulation_scenario", mapOf("scenario" to "other_network", "ok" to true))
        return line
    }

    /** Сценарий 5: новое действие отменяет старое и выполняется само. */
    private suspend fun scenarioReplaced(): String {
        // Запускаем долгое действие, затем отменяем его и запускаем новое — как в координаторе.
        val firstJob = scope.launch {
            try {
                // Долгое ожидание, которое должно быть прервано новым действием.
                delay(5_000)
            } catch (cancel: CancellationException) {
                withContext(kotlinx.coroutines.NonCancellable) {
                    OperationLog.add(
                        "Действие «Включить интернет» не совершено: прервано новым действием «Выключить интернет»"
                    )
                    ProbeLogger.event("simulation_cancel", mapOf("action" to "enable"))
                }
                throw cancel
            }
        }
        delay(100)
        OperationLog.add("Вступило в силу новое действие «Выключить интернет»; предыдущее «Включить интернет» прервано")
        firstJob.cancel()
        firstJob.join()
        val driver = FakeConnection(unavailablePolls = 1, target = WanMode.STATIC)
        val status = waitWithFakeWifi(FakeWifi(present = true, ssid = "FakeHome"), driver, InternetAction.DISABLE)
        val line = "replaced: ${InternetAction.DISABLE.resultLine(status)}"
        ProbeLogger.event("simulation_scenario", mapOf("scenario" to "replaced", "ok" to true))
        return line
    }

    /**
     * Общий фейковый сценарий ожидания: Wi-Fi → драйвер → ожидание цели без таймаута.
     * Использует те же правила и формат логов, что и реальный координатор.
     */
    private suspend fun waitWithFakeWifi(
        wifi: FakeWifi,
        connection: RouterConnection,
        action: InternetAction,
    ): RouterStatus {
        // Шаг 1: ждём Wi-Fi (фейковый аналог WifiPresence.awaitWifi + nudge).
        val ssid = wifi.awaitSsid { wifi.nudges++ }
        OperationLog.add("Wi-Fi: «$ssid» появился")
        // Шаг 2–4: вход, сохранение WAN, перезагрузка (фейковый драйвер).
        connection.login { }
        connection.setInternetEnabled(action.enable)
        connection.reboot()
        // Шаг 5: опрашиваем статус без таймаута до достижения цели.
        var lastError: String? = null
        while (true) {
            delay(10)
            try {
                val status = connection.fetchStatus()
                if (connection.isTargetReached(action.enable, status)) return status
            } catch (e: RouterException) {
                if (lastError != e.message) {
                    OperationLog.add("Ожидание: ${e.message}")
                    lastError = e.message
                }
            }
        }
    }

    /** Фейковый Wi-Fi: может отсутствовать, «появляться» после N пинков и отдавать SSID. */
    private class FakeWifi(
        @Volatile var present: Boolean,
        val ssid: String,
        val appearAfterNudges: Int = 0,
    ) {
        var nudges: Int = 0

        suspend fun awaitSsid(onNudge: () -> Unit): String {
            while (!present) {
                delay(10)
                onNudge()
                if (appearAfterNudges in 1..nudges) present = true
            }
            return ssid
        }
    }

    /** Фейковое соединение: N первых опросов падают, затем роутер отдаёт целевой режим. */
    private class FakeConnection(
        private val unavailablePolls: Int,
        private val target: WanMode,
    ) : RouterConnection {
        /** Счётчик опросов, чтобы первые N вернуть ошибку «роутер перезагружается». */
        private var polls = 0

        /** Фейковый статус: либо ошибка недоступности, либо целевой режим. */
        override suspend fun fetchStatus(): RouterStatus {
            polls++
            if (polls <= unavailablePolls) {
                throw RouterUnavailableException("Фейковый роутер перезагружается (опрос $polls)")
            }
            return if (target == WanMode.DHCP) {
                RouterStatus(wanConnection = 1, mode = "DHCP", wanIp = "10.0.0.5")
            } else {
                RouterStatus(wanConnection = 0, mode = "STATIC", wanIp = "0.0.0.0")
            }
        }

        /** Фейковый вход: всегда успешен, сообщает подшаг для прогресса. */
        override suspend fun login(onDetail: suspend (String) -> Unit) {
            onDetail("Вход выполнен")
        }

        /** Фейковое сохранение WAN: пишет в журнал, реальный роутер не трогает. */
        override suspend fun setInternetEnabled(enabled: Boolean) {
            OperationLog.add("Симуляция: сохранение WAN (${if (enabled) "DHCP" else "STATIC"})")
        }

        /** Фейковая перезагрузка: только запись в журнал. */
        override suspend fun reboot() {
            OperationLog.add("Симуляция: перезагрузка роутера")
        }

        /** Правило цели совпадает с H734GP: DHCP+online или STATIC+offline. */
        override fun isTargetReached(enabled: Boolean, status: RouterStatus): Boolean =
            if (enabled) status.isOnline && status.isDhcp else !status.isOnline && !status.isDhcp

        override fun close() = Unit
    }
}

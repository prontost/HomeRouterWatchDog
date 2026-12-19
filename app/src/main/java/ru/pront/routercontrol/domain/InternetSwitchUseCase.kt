package ru.pront.routercontrol.domain

import ru.pront.routercontrol.captcha.CaptchaSolver
import ru.pront.routercontrol.data.AppSettings
import ru.pront.routercontrol.log.OperationLog
import ru.pront.routercontrol.net.RouterClient
import ru.pront.routercontrol.net.RouterStatus
import ru.pront.routercontrol.net.WanMode
import ru.pront.routercontrol.net.WifiAutoConnect
import ru.pront.routercontrol.net.WifiNetworkBinder

data class OperationProgress(
    val step: Int,
    val totalSteps: Int,
    val title: String,
    val detail: String = "",
)

/**
 * Полный сценарий операции:
 * 1) проверка связи с роутером (first.asp) →
 * 2) вход (капча + логин/пароль) →
 * 3) сохранение режима WAN (formWanTcpipSetup) →
 * 4) перезагрузка (formReboot) →
 * 5) ожидание целевого состояния (опрос first.asp до настроенного таймаута, по умолчанию 240 с) →
 * 6) проверка результата.
 */
class InternetSwitchUseCase(
    private val settings: AppSettings,
    private val binder: WifiNetworkBinder,
    private val solver: CaptchaSolver,
    private val wifiAutoConnect: WifiAutoConnect,
) {
    suspend fun execute(
        enable: Boolean,
        onProgress: suspend (OperationProgress) -> Unit,
    ): RouterStatus {
        val config = settings.config()
        val target = if (enable) WanMode.DHCP else WanMode.STATIC

        OperationLog.add(if (enable) "Операция: включение интернета" else "Операция: выключение интернета")
        // На случай, если настройки Wi-Fi менялись, а приложение не перезапускалось.
        wifiAutoConnect.ensureRegistered(config.wifiSsid, config.wifiPassword)

        onProgress(OperationProgress(1, TOTAL_STEPS, "Проверка связи с роутером"))
        return binder.withWifi {
            val client = RouterClient(
                baseUrl = config.baseUrl,
                connectTimeoutSec = config.connectTimeoutSec,
                readTimeoutSec = config.readTimeoutSec,
                solver = solver,
                log = OperationLog::add,
                socketFactory = binder.socketFactory,
            )

            // 1. Роутер доступен по Wi-Fi?
            val before = client.fetchStatus()
            OperationLog.add(
                "Роутер на связи: режим ${before.modeLabel}, интернет ${if (before.isOnline) "есть" else "нет"}"
            )
            onProgress(
                OperationProgress(1, TOTAL_STEPS, "Проверка связи с роутером", "Роутер доступен")
            )

            // 2. Вход в веб-интерфейс.
            onProgress(OperationProgress(2, TOTAL_STEPS, "Вход в веб-интерфейс роутера"))
            client.login(config.username, config.password) { detail ->
                onProgress(OperationProgress(2, TOTAL_STEPS, "Вход в веб-интерфейс роутера", detail))
            }
            onProgress(OperationProgress(2, TOTAL_STEPS, "Вход в веб-интерфейс роутера", "Вход выполнен"))

            // 3. Сохранение режима WAN.
            onProgress(
                OperationProgress(
                    3, TOTAL_STEPS, "Сохранение настроек WAN",
                    if (enable) "Режим: автоматический (DHCP)" else "Режим: статический IP (без интернета)",
                )
            )
            client.saveWanMode(target)

            // 4. Перезагрузка — без неё настройки WAN не применяются.
            onProgress(OperationProgress(4, TOTAL_STEPS, "Перезагрузка роутера", "Отправка команды…"))
            client.reboot()

            // 5. Ожидание, пока роутер перезагрузится и перейдёт в целевое состояние.
            onProgress(
                OperationProgress(
                    5, TOTAL_STEPS, "Ожидание восстановления роутера",
                    "Это может занять до ${config.rebootTimeoutSec} с…",
                )
            )
            val finalStatus = client.waitForTarget(
                target = target,
                timeoutSec = config.rebootTimeoutSec,
                pollMs = config.pollIntervalMs,
                rebindWifi = {
                    // Если телефон отвалился от Wi-Fi во время перезагрузки, просим систему
                    // почаще искать сети: сохранённое предложение Wi-Fi подключится автоматически.
                    wifiAutoConnect.nudgeReconnect()
                    binder.rebindToCurrentWifi()
                },
            ) { elapsed, last ->
                val state = if (last == null) {
                    "роутер ещё не отвечает"
                } else {
                    "режим ${last.modeLabel}, интернет ${if (last.isOnline) "есть" else "нет"}"
                }
                onProgress(
                    OperationProgress(
                        5, TOTAL_STEPS, "Ожидание восстановления роутера", "Прошло $elapsed с: $state"
                    )
                )
            }

            // 6. Итоговая проверка.
            onProgress(
                OperationProgress(
                    6, TOTAL_STEPS, "Проверка результата",
                    "Режим ${finalStatus.modeLabel}, интернет ${if (finalStatus.isOnline) "есть" else "нет"}",
                )
            )
            finalStatus
        }
    }

    companion object {
        const val TOTAL_STEPS = 6
    }
}

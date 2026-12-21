package ru.pront.routercontrol.domain

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import ru.pront.routercontrol.data.db.RouterProfile
import ru.pront.routercontrol.data.repo.ProfileRepository
import ru.pront.routercontrol.debug.ProbeLogger
import ru.pront.routercontrol.log.OperationLog
import ru.pront.routercontrol.router.DriverContext
import ru.pront.routercontrol.router.HttpTrace
import ru.pront.routercontrol.router.RouterConnection
import ru.pront.routercontrol.router.RouterDriverRegistry
import ru.pront.routercontrol.router.RouterException
import ru.pront.routercontrol.router.RouterStatus
import ru.pront.routercontrol.router.SsidMismatchException
import ru.pront.routercontrol.wifi.WifiAutoConnect
import ru.pront.routercontrol.wifi.WifiPresence

/**
 * Координатор операций с интернетом.
 *
 * Ключевые правила (согласованы с оператором):
 * 1. **Новое действие отменяет старое.** Перед запуском нового ручного или планового действия
 *    текущая операция отменяется; её ожидания/HTTP-вызовы прерываются, мьютекс освобождается
 *    в `finally`, новое действие забирает его и выполняется. Отдельной кнопки «Отменить» нет.
 * 2. **Нет фиксированного таймаута восстановления.** Операция ждёт появления Wi-Fi и роутера
 *    в нужном состоянии до следующего действия или успеха.
 * 3. **Wi-Fi — по событию.** Основной механизм — `NetworkCallback` (`WifiPresence.awaitWifi`);
 *    раз в `wifiNudgeIntervalSec` делается редкий «пинок» сканированию. Счётчика попыток нет.
 * 4. **SSID проверяется до изменения WAN.** Подключение к чужой сети прерывает операцию;
 *    неизвестный SSID не блокирует, но журналируется.
 * 5. **HTTP-проверка внутри драйвера.** Координатор не знает про HTML/капчу H734GP;
 *    он лишь вызывает `fetchStatus/login/setInternetEnabled/reboot` через [RouterConnection].
 * 6. **Логи конкретные:** появление/пропажа Wi-Fi, метод/код/время HTTP-ответа, режим и
 *    `wan_connection`, причина, по которой действие не совершено, и факт замены действия.
 *
 * Состояние для UI отдаётся через [running], [progress] и [lastOutcome].
 */
class OperationCoordinator(
    context: Context,
    /** Репозиторий профилей: адрес, SSID, тайминги, зашифрованные секреты. */
    private val profiles: ProfileRepository,

    /** Реестр драйверов: превращает driverId профиля в реализацию протокола. */
    private val drivers: RouterDriverRegistry,

    /** Wi-Fi-присутствие: событие появления сети, SSID, привязанные сокеты. */
    private val wifiPresence: WifiPresence,

    /** Автоподключение и редкий «пинок» сканированию во время ожидания. */
    private val wifiAutoConnect: WifiAutoConnect,
) {
    /** Application-контекст (оставлен для будущих системных проверок и зондов). */
    private val appContext = context.applicationContext

    /** Единственный «шлагбаум»: одновременно выполняется только одна операция над роутером. */
    private val gate = Mutex()

    /** Блокировка для атомарной смены текущего действия. */
    private val lock = Any()

    /** Текущее действие (если есть). */
    private var active: ActiveOperation? = null

    /** Внутренний поток текущего действия; меняется атомарно при старте/завершении. */
    private val _running = MutableStateFlow<RunningOperation?>(null)

    /** Выполняющееся действие или null — наблюдается UI и службой. */
    val running: StateFlow<RunningOperation?> = _running.asStateFlow()

    /** Внутренний поток текущего шага сценария для прогресс-бара и уведомления. */
    private val _progress = MutableStateFlow<OperationProgress?>(null)

    /** Текущий шаг для уведомления службы. */
    val progress: StateFlow<OperationProgress?> = _progress.asStateFlow()

    /** Внутренний поток итога последнего завершённого действия. */
    private val _lastOutcome = MutableStateFlow<OperationOutcome?>(null)

    /** Итог последнего завершённого действия (успех/ошибка/отмена). */
    val lastOutcome: StateFlow<OperationOutcome?> = _lastOutcome.asStateFlow()

    /**
     * Запускает новое действие, отменяя предыдущее.
     *
     * @return Job нового действия; вызывающий (служба) может дождаться его завершения.
     */
    fun start(request: OperationRequest, scope: CoroutineScope): Job {
        val previous: ActiveOperation?
        synchronized(lock) {
            previous = active
            if (previous != null) previous.replacedBy = request.label
        }
        if (previous != null) {
            // Старое действие ещё не завершилось: явно сообщаем в журнал и зонды, что оно заменено.
            OperationLog.add(
                "Вступило в силу новое действие ${request.label}; предыдущее ${previous.request.label} прервано",
                request.profileId,
            )
            ProbeLogger.event(
                "action_replaced",
                mapOf(
                    "new" to request.label,
                    "previous" to previous.request.label,
                    "profileId" to request.profileId,
                ),
            )
            previous.job?.cancel()
        } else {
            OperationLog.add("Вступило в силу новое действие ${request.label}", request.profileId)
        }

        // Сразу показываем новое действие в UI, не дожидаясь, пока старое освободит шлагбаум.
        _running.value = RunningOperation(request)
        _progress.value = null

        val current = ActiveOperation(request)
        synchronized(lock) { active = current }
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            run(request, current)
        }
        current.job = job
        job.start()
        return job
    }

    /** Выполняет действие целиком под шлагбаумом. */
    private suspend fun run(request: OperationRequest, current: ActiveOperation) {
        try {
            gate.withLock {
                // Пока ждали шлагбаум, новое действие могло быть отменено ещё более новым.
                currentCoroutineContext().ensureActive()
                execute(request)
            }
        } catch (cancel: CancellationException) {
            // Отмена — штатный путь: сообщаем, что действие не совершено и почему.
            withContext(NonCancellable) {
                val reason = current.replacedBy?.let { "прервано новым действием $it" } ?: "отменено"
                val message = "Действие ${request.label} не совершено из-за: $reason"
                OperationLog.add(message, request.profileId)
                ProbeLogger.event(
                    "operation_cancelled",
                    mapOf("action" to request.label, "reason" to reason, "profileId" to request.profileId),
                )
                _lastOutcome.value = OperationOutcome(request, false, message)
            }
            throw cancel
        } catch (error: Throwable) {
            // Любая ошибка (нет SSID-совпадения, неверный пароль, сеть) — конкретная запись в журнал.
            withContext(NonCancellable) {
                val reason = error.toUserMessage()
                val message = "Действие ${request.label} не совершено из-за: $reason"
                OperationLog.add(message, request.profileId)
                ProbeLogger.event(
                    "operation_failed",
                    mapOf(
                        "action" to request.label,
                        "error" to reason,
                        "exception" to error.javaClass.simpleName,
                        "profileId" to request.profileId,
                    ),
                )
                _lastOutcome.value = OperationOutcome(request, false, message)
            }
        } finally {
            withContext(NonCancellable) {
                // Очищаем состояние только если это всё ещё наше действие: новое могло уже стартовать.
                if (_running.value?.request === request) {
                    _running.value = null
                    _progress.value = null
                }
                synchronized(lock) {
                    if (active === current) active = null
                }
            }
        }
    }

    /**
     * Полный сценарий операции:
     * 1) ожидание Wi-Fi + проверка SSID + проверка связи с роутером;
     * 2) вход в веб-интерфейс (капча — внутри драйвера);
     * 3) сохранение режима WAN;
     * 4) перезагрузка (если нужна драйверу);
    5) ожидание целевого состояния без таймаута (с heartbeat);
    6) итоговая проверка и запись результата.
     */
    private suspend fun execute(request: OperationRequest) {
        val profile = profiles.byId(request.profileId)
            ?: throw RouterException("Профиль роутера не найден (id=${request.profileId})")
        val credentials = profiles.credentials(profile.id)
        if (!credentials.hasLogin) {
            throw RouterException("не указаны логин и пароль роутера в настройках")
        }
        val driver = drivers.byId(profile.driverId)
            ?: throw RouterException("драйвер «${profile.driverId}» не найден")

        OperationLog.add("Действие ${request.label} начато (профиль «${profile.name}»)", profile.id)
        ProbeLogger.event(
            "operation_start",
            mapOf(
                "action" to request.action.name,
                "source" to request.source.name,
                "profileId" to profile.id,
                "baseUrl" to profile.baseUrl,
                "wifiSsid" to profile.wifiSsid,
            ),
        )

        // На случай, если настройки Wi-Fi менялись, а приложение не перезапускалось.
        wifiAutoConnect.ensureRegistered(profile.wifiSsid, credentials.wifiPassword)

        // Шаг 1а: ждём Wi-Fi (событие + редкий пинок).
        updateProgress(request, 1, "Ожидание Wi-Fi роутера")
        waitForWifi(profile)

        // Шаг 1б: проверяем, что это сеть именно этого роутера, а не соседняя.
        checkSsidBeforeChange(profile)

        // Шаг 1в: открываем соединение драйвера и читаем статус (HTTP-проверка внутри драйвера).
        updateProgress(request, 1, "Проверка связи с роутером")
        val connection = driver.open(
            DriverContext(
                profile = profile,
                credentials = credentials,
                socketFactory = wifiPresence.socketFactory,
                log = { message -> OperationLog.add(message, profile.id) },
                onHttp = { trace -> traceToProbe(trace, profile.id) },
            )
        )
        try {
            val before = connection.fetchStatus()
            OperationLog.add("Роутер на связи: ${before.concreteDescription()}", profile.id)
            ProbeLogger.event(
                "router_status",
                mapOf(
                    "phase" to "before",
                    "online" to before.isOnline,
                    "mode" to before.mode,
                    "wanConnection" to before.wanConnection,
                    "ip" to before.wanIp,
                ),
            )
            updateProgress(request, 1, "Проверка связи с роутером", "Роутер доступен")

            // Шаг 2: вход в веб-интерфейс.
            updateProgress(request, 2, "Вход в веб-интерфейс роутера")
            connection.login { detail ->
                updateProgress(request, 2, "Вход в веб-интерфейс роутера", detail)
            }
            updateProgress(request, 2, "Вход в веб-интерфейс роутера", "Вход выполнен")

            // Шаг 3: сохранение режима WAN (включение → DHCP, выключение → статический IP).
            updateProgress(
                request,
                3,
                "Сохранение настроек WAN",
                if (request.action.enable) "Режим: автоматический (DHCP)"
                else "Режим: статический IP (без интернета)",
            )
            connection.setInternetEnabled(request.action.enable)

            // Шаг 4: перезагрузка — без неё H734GP не применяет настройки WAN.
            updateProgress(request, 4, "Перезагрузка роутера", "Отправка команды…")
            connection.reboot()

            // Шаг 5: ждём целевое состояние без фиксированного таймаута.
            updateProgress(
                request,
                5,
                "Ожидание восстановления роутера",
                "Ждём роутер с нужным состоянием; новое действие прервёт ожидание",
            )
            val finalStatus = waitForTarget(profile, request, connection)

            // Шаг 6: итоговая проверка и конкретная запись результата.
            updateProgress(
                request,
                6,
                "Проверка результата",
                "Режим ${finalStatus.modeLabel}, интернет ${if (finalStatus.isOnline) "есть" else "нет"}",
            )
            val resultLine = request.action.resultLine(finalStatus)
            OperationLog.add(resultLine, profile.id)
            ProbeLogger.event(
                "operation_success",
                mapOf(
                    "action" to request.label,
                    "status" to finalStatus.concreteDescription(),
                    "profileId" to profile.id,
                ),
            )
            _lastOutcome.value = OperationOutcome(request, true, resultLine, finalStatus)
        } finally {
            connection.close()
        }
    }

    /**
     * Ожидание Wi-Fi до появления.
     *
     * Если сети нет, подписываемся на событие появления на `wifiNudgeIntervalSec` секунд;
     * по таймауту мягко «подталкиваем» сканирование и снова ждём. Счётчика попыток нет,
     * ожидание бесконечно до появления Wi-Fi или отмены новым действием.
     */
    private suspend fun waitForWifi(profile: RouterProfile) {
        val ssidLabel = profile.wifiSsid.ifEmpty { "сеть роутера" }
        if (wifiPresence.currentWifiNetwork() != null) {
            val actual = wifiPresence.currentSsid()
            OperationLog.add("Wi-Fi: «${actual ?: ssidLabel}» появился", profile.id)
            ProbeLogger.event("wifi_present", mapOf("ssid" to actual, "profileId" to profile.id))
            return
        }
        OperationLog.add("Wi-Fi: сети «$ssidLabel» нет, ждём появления", profile.id)
        ProbeLogger.event("wifi_waiting", mapOf("ssid" to ssidLabel, "profileId" to profile.id))
        val startedAt = SystemClock.elapsedRealtime()
        var lastHeartbeatAt = startedAt
        while (true) {
            currentCoroutineContext().ensureActive()
            val appeared = wifiPresence.awaitWifi(profile.wifiNudgeIntervalSec * 1_000L)
            if (appeared != null) {
                val actual = wifiPresence.currentSsid()
                OperationLog.add("Wi-Fi: «${actual ?: ssidLabel}» появился", profile.id)
                ProbeLogger.event("wifi_appeared", mapOf("ssid" to actual, "profileId" to profile.id))
                return
            }
            // Сеть так и не появилась за интервал ожидания — редкий пинок сканированию.
            wifiAutoConnect.nudgeReconnect()
            ProbeLogger.event("wifi_nudge", mapOf("profileId" to profile.id))
            // Heartbeat: пока Wi-Fi нет, раз в N минут подтверждаем, что ожидание живо.
            val now = SystemClock.elapsedRealtime()
            if (OperationRules.heartbeatDue(lastHeartbeatAt, now, profile.heartbeatMinutes)) {
                lastHeartbeatAt = now
                val elapsedMinutes = ((now - startedAt) / 60_000L).toInt()
                OperationLog.add(
                    OperationRules.heartbeatText(
                        elapsedMinutes,
                        "Wi-Fi «$ssidLabel» пока не появился",
                    ),
                    profile.id,
                )
                ProbeLogger.event(
                    "heartbeat",
                    mapOf("elapsedMinutes" to elapsedMinutes, "phase" to "wifi", "profileId" to profile.id),
                )
            }
        }
    }

    /**
     * Проверка SSID перед изменением WAN.
     *
     * Если телефон подключён к другой сети — бросаем [SsidMismatchException], операция
     * завершается до входа и сохранения настроек. Если SSID прочитать нельзя — один раз
     * пишем в журнал и продолжаем по HTTP-проверке.
     */
    private fun checkSsidBeforeChange(profile: RouterProfile) {
        when (val decision = OperationRules.checkSsid(profile.wifiSsid, wifiPresence.currentSsid())) {
            is SsidDecision.Skip, is SsidDecision.Match -> Unit
            is SsidDecision.Unknown -> {
                OperationLog.add(
                    "Wi-Fi: имя сети прочитать нельзя (нет разрешения на геолокацию) — проверка SSID пропущена",
                    profile.id,
                )
            }
            is SsidDecision.Mismatch -> throw SsidMismatchException(decision.actual, decision.expected)
        }
    }

    /**
     * Ожидание целевого состояния роутера без фиксированного таймаута.
     *
     * Каждый цикл:
     * - проверяет Wi-Fi (если пропал — ждёт событие появления, не опрашивая роутер);
     * - читает статус через драйвер и сравнивает с целевым;
     * - пишет изменения статуса и heartbeat раз в `heartbeatMinutes` (0 — выключено);
     * - спит `pollIntervalMs`.
     *
     * Выход — только достижение цели, ошибка драйвера выше или отмена новым действием.
     */
    private suspend fun waitForTarget(
        profile: RouterProfile,
        request: OperationRequest,
        connection: RouterConnection,
    ): RouterStatus {
        val startedAt = SystemClock.elapsedRealtime()
        var lastHeartbeatAt = startedAt
        var lastStatus: RouterStatus? = null
        var lastFailure: String? = null
        var wifiPresent = true
        val ssidLabel = profile.wifiSsid.ifEmpty { "сеть роутера" }

        while (true) {
            currentCoroutineContext().ensureActive()

            // Если Wi-Fi пропал — ждём его появления, не крутя HTTP-запросы в пустоту.
            val wifi = wifiPresence.currentWifiNetwork()
            if (wifi == null) {
                if (wifiPresent) {
                    OperationLog.add("Wi-Fi: «$ssidLabel» пропал — ждём восстановления", profile.id)
                    ProbeLogger.event("wifi_lost", mapOf("ssid" to ssidLabel, "profileId" to profile.id))
                    wifiPresent = false
                }
                val appeared = wifiPresence.awaitWifi(profile.wifiNudgeIntervalSec * 1_000L)
                if (appeared == null) {
                    wifiAutoConnect.nudgeReconnect()
                    ProbeLogger.event("wifi_nudge", mapOf("profileId" to profile.id))
                } else {
                    val actual = wifiPresence.currentSsid()
                    OperationLog.add("Wi-Fi: «${actual ?: ssidLabel}» появился", profile.id)
                    ProbeLogger.event("wifi_appeared", mapOf("ssid" to actual, "profileId" to profile.id))
                    wifiPresent = true
                }
                continue
            }
            if (!wifiPresent) {
                wifiPresent = true
                val actual = wifiPresence.currentSsid()
                OperationLog.add("Wi-Fi: «${actual ?: ssidLabel}» появился", profile.id)
            }

            // Опрос роутера. Ошибки связи — штатное состояние во время перезагрузки.
            try {
                val status = connection.fetchStatus()
                if (status != lastStatus) {
                    OperationLog.add("Роутер: ${status.concreteDescription()}", profile.id)
                    ProbeLogger.event(
                        "router_status",
                        mapOf(
                            "phase" to "wait",
                            "online" to status.isOnline,
                            "mode" to status.mode,
                            "wanConnection" to status.wanConnection,
                            "ip" to status.wanIp,
                        ),
                    )
                }
                lastStatus = status
                lastFailure = null
                if (connection.isTargetReached(request.action.enable, status)) {
                    OperationLog.add(
                        "Роутер в нужном состоянии: ${status.concreteDescription()}",
                        profile.id,
                    )
                    return status
                }
            } catch (e: RouterException) {
                // Не спамим одинаковой ошибкой: пишем только при изменении текста.
                if (lastFailure != e.message) {
                    OperationLog.add("Ожидание: ${e.message}", profile.id)
                    ProbeLogger.event(
                        "status_error",
                        mapOf("error" to e.message, "profileId" to profile.id),
                    )
                }
                lastFailure = e.message
            }

            // Heartbeat: раз в N минут показываем, что приложение живо и чего ждёт.
            val now = SystemClock.elapsedRealtime()
            if (OperationRules.heartbeatDue(lastHeartbeatAt, now, profile.heartbeatMinutes)) {
                lastHeartbeatAt = now
                val elapsedMinutes = ((now - startedAt) / 60_000L).toInt()
                val state = lastStatus?.let { "роутер: ${it.concreteDescription()}" }
                    ?: lastFailure?.let { "роутер пока не отвечает ($it)" }
                    ?: "роутер пока не отвечает"
                OperationLog.add(OperationRules.heartbeatText(elapsedMinutes, state), profile.id)
                ProbeLogger.event(
                    "heartbeat",
                    mapOf("elapsedMinutes" to elapsedMinutes, "profileId" to profile.id),
                )
            }

            // Пауза между опросами; отмена прерывает delay мгновенно.
            delay(profile.pollIntervalMs.toLong())
        }
    }

    /** Публикует прогресс шага, привязывая его к текущему действию. */
    private fun updateProgress(request: OperationRequest, step: Int, title: String, detail: String = "") {
        val progress = OperationProgress(step, TOTAL_STEPS, title, detail)
        // Если новое действие уже стартовало, старый прогресс не должен затирать его состояние.
        if (_running.value?.request === request) {
            _progress.value = progress
            _running.value = RunningOperation(request, progress)
        }
    }

    /** Дублирует HTTP-трассировку драйвера в зонды (без тел запросов и секретов). */
    private fun traceToProbe(trace: HttpTrace, profileId: Long) {
        ProbeLogger.event(
            "http",
            mapOf(
                "method" to trace.method,
                "path" to trace.path,
                "code" to trace.code,
                "durationMs" to trace.durationMs,
                "error" to trace.error,
                "profileId" to profileId,
            ),
        )
    }

    /** Внутреннее состояние запущенного действия: причина замены и Job для отмены. */
    private class ActiveOperation(val request: OperationRequest) {
        @Volatile
        var replacedBy: String? = null

        @Volatile
        var job: Job? = null
    }

    companion object {
        /** Число шагов сценария для прогресс-бара и уведомления. */
        const val TOTAL_STEPS = 6
    }
}

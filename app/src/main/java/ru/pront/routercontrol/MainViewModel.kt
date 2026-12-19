package ru.pront.routercontrol

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import ru.pront.routercontrol.captcha.CaptchaAssets
import ru.pront.routercontrol.captcha.CaptchaSolver
import ru.pront.routercontrol.data.AppSettings
import ru.pront.routercontrol.domain.InternetSwitchUseCase
import ru.pront.routercontrol.domain.OperationGate
import ru.pront.routercontrol.domain.OperationProgress
import ru.pront.routercontrol.domain.toUserMessage
import ru.pront.routercontrol.log.LogEntry
import ru.pront.routercontrol.log.OperationLog
import ru.pront.routercontrol.net.RouterClient
import ru.pront.routercontrol.net.RouterStatus
import ru.pront.routercontrol.net.WifiAutoConnect
import ru.pront.routercontrol.net.WifiNetworkBinder

data class OperationUi(
    val step: Int,
    val totalSteps: Int,
    val title: String,
    val detail: String,
    val isEnable: Boolean,
)

data class MainUiState(
    val status: RouterStatus? = null,
    val statusChecking: Boolean = false,
    val statusError: String? = null,
    val operation: OperationUi? = null,
    val scheduledRunning: Boolean? = null,
    val lastResult: String? = null,
    val lastResultOk: Boolean = false,
    val logs: List<LogEntry> = emptyList(),
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val settings = AppSettings(application)
    private val binder = WifiNetworkBinder(application)
    private val wifiAutoConnect = WifiAutoConnect(application)
    private val solver = CaptchaSolver(CaptchaAssets.load(application.assets))

    private val _state = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = combine(
        _state,
        OperationLog.lines,
        OperationGate.scheduledOperation,
    ) { state, logs, scheduled ->
        state.copy(logs = logs, scheduledRunning = scheduled)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = MainUiState(logs = OperationLog.lines.value),
    )

    private var statusJob: Job? = null
    private var operationJob: Job? = null

    init {
        // Пока плановая операция выполняется, старый статус не показываем;
        // после её завершения сразу уточняем фактическое состояние роутера.
        viewModelScope.launch {
            var wasScheduled = false
            OperationGate.scheduledOperation.collect { running ->
                if (running != null) {
                    wasScheduled = true
                    statusJob?.cancel()
                    _state.update {
                        it.copy(status = null, statusChecking = false, statusError = null)
                    }
                } else if (wasScheduled) {
                    wasScheduled = false
                    refreshStatus()
                }
            }
        }
    }

    fun isBusy(): Boolean =
        _state.value.operation != null || OperationGate.scheduledOperation.value != null

    fun hasCredentials(): Boolean {
        val config = settings.config()
        return config.username.isNotBlank() && config.password.isNotBlank()
    }

    /** Проверка состояния роутера по first.asp (без авторизации). */
    fun refreshStatus() {
        if (_state.value.operation != null || OperationGate.scheduledOperation.value != null) return
        if (statusJob?.isActive == true) return

        // Сразу убираем прежний статус: пока идёт проверка, он уже может быть неверным.
        _state.update { it.copy(status = null, statusChecking = true, statusError = null) }
        statusJob = viewModelScope.launch {
            val config = settings.config()
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    binder.withWifi {
                        val client = RouterClient(
                            baseUrl = config.baseUrl,
                            connectTimeoutSec = config.connectTimeoutSec,
                            readTimeoutSec = config.readTimeoutSec,
                            solver = solver,
                            log = {},
                            socketFactory = binder.socketFactory,
                        )
                        client.fetchStatus()
                    }
                }
            }
            result.onSuccess { status ->
                if (_state.value.operation != null || OperationGate.scheduledOperation.value != null) {
                    return@onSuccess
                }
                _state.update {
                    it.copy(status = status, statusChecking = false, statusError = null)
                }
                OperationLog.add(
                    "Статус: интернет ${if (status.isOnline) "есть" else "нет"}, режим ${status.modeLabel}"
                )
            }.onFailure { error ->
                if (error is CancellationException) throw error
                if (_state.value.operation != null || OperationGate.scheduledOperation.value != null) {
                    return@onFailure
                }
                val message = error.toUserMessage()
                _state.update {
                    it.copy(status = null, statusChecking = false, statusError = message)
                }
                OperationLog.add("Статус: роутер недоступен ($message)")
            }
        }
    }

    fun startOperation(enable: Boolean) {
        if (operationJob?.isActive == true || _state.value.operation != null) return
        if (!hasCredentials()) {
            _state.update {
                it.copy(lastResult = "Укажите логин и пароль в настройках", lastResultOk = false)
            }
            return
        }

        statusJob?.cancel()
        _state.update {
            it.copy(
                operation = OperationUi(
                    step = 1,
                    totalSteps = InternetSwitchUseCase.TOTAL_STEPS,
                    title = "Подготовка",
                    detail = "",
                    isEnable = enable,
                ),
                status = null,
                statusChecking = false,
                statusError = null,
                lastResult = null,
                lastResultOk = false,
            )
        }

        operationJob = viewModelScope.launch {
            try {
                OperationGate.mutex.withLock {
                    val useCase = InternetSwitchUseCase(settings, binder, solver, wifiAutoConnect)
                    val finalStatus = withContext(Dispatchers.IO) {
                        useCase.execute(enable) { progress: OperationProgress ->
                            _state.update { state ->
                                state.copy(
                                    operation = OperationUi(
                                        step = progress.step,
                                        totalSteps = progress.totalSteps,
                                        title = progress.title,
                                        detail = progress.detail,
                                        isEnable = enable,
                                    )
                                )
                            }
                        }
                    }
                    val resultText = if (enable) {
                        "Интернет включён (режим ${finalStatus.modeLabel}, IP ${finalStatus.wanIp.ifEmpty { "—" }})"
                    } else {
                        "Интернет выключен (соединение с провайдером отсутствует)"
                    }
                    _state.update {
                        it.copy(
                            operation = null,
                            status = finalStatus,
                            statusChecking = false,
                            statusError = null,
                            lastResult = resultText,
                            lastResultOk = true,
                        )
                    }
                    OperationLog.add("Готово: $resultText")
                }
            } catch (cancel: CancellationException) {
                _state.update { it.copy(operation = null) }
                OperationLog.add("Операция отменена")
                throw cancel
            } catch (error: Throwable) {
                val message = error.toUserMessage()
                _state.update {
                    it.copy(
                        operation = null,
                        status = null,
                        lastResult = message,
                        lastResultOk = false,
                    )
                }
                OperationLog.add("Ошибка: $message")
                // Показываем актуальное состояние роутера после неудачной операции.
                refreshStatus()
            }
        }
    }
}

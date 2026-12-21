package ru.pront.routercontrol

import android.app.Application
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.pront.routercontrol.data.db.RouterProfile
import ru.pront.routercontrol.domain.OperationSource
import ru.pront.routercontrol.domain.toUserMessage
import ru.pront.routercontrol.log.LogEntry
import ru.pront.routercontrol.log.OperationLog
import ru.pront.routercontrol.router.DriverContext
import ru.pront.routercontrol.router.NoWifiException
import ru.pront.routercontrol.router.RouterException
import ru.pront.routercontrol.router.RouterStatus
import ru.pront.routercontrol.schedule.OperationService

/**
 * Состояние выполнения действия для прогресс-карточки.
 *
 * @property step текущий шаг (1..totalSteps);
 * @property totalSteps общее число шагов сценария;
 * @property title название шага;
 * @property detail уточнение шага (например, «Распознавание капчи»);
 * @property isEnable true — включаем интернет, false — выключаем.
 */
data class OperationUi(
    val step: Int,
    val totalSteps: Int,
    val title: String,
    val detail: String,
    val isEnable: Boolean,
)

/**
 * Полное состояние главного экрана.
 *
 * @property profile активная карточка роутера;
 * @property status последний успешно прочитанный статус (null, если устарел);
 * @property statusChecking идёт ли сейчас read-only проверка статуса;
 * @property statusError текст ошибки последней проверки;
 * @property operation текущее ручное действие (если есть);
 * @property scheduledRunning текущее плановое действие: true — включение, false — выключение;
 * @property lastResult итог последнего завершённого действия;
 * @property lastResultOk был ли итог успешным;
 * @property logs отфильтрованный по активному профилю журнал.
 */
data class MainUiState(
    val profile: RouterProfile? = null,
    val status: RouterStatus? = null,
    val statusChecking: Boolean = false,
    val statusError: String? = null,
    val operation: OperationUi? = null,
    val scheduledRunning: Boolean? = null,
    val lastResult: String? = null,
    val lastResultOk: Boolean = false,
    val logs: List<LogEntry> = emptyList(),
)

/**
 * ViewModel главного экрана.
 *
 * Зачем такая структура:
 * - сам экран ничего не знает о Room/драйверах: он наблюдает [uiState];
 * - ручные действия запускаются через foreground-службу [OperationService], чтобы ожидание
 *   роутера без таймаута переживало закрытие экрана;
 * - состояние операции берётся из единого координатора, поэтому ручные и плановые действия
 *   отображаются одинаково и могут заменять друг друга;
 * - журнал фильтруется по активному профилю (свои записи + общеприложенческие).
 */
class MainViewModel(application: Application) : AndroidViewModel(application) {
    /** Общий контейнер приложения: профили, драйверы, Wi-Fi, координатор. */
    private val container = (application as App).container

    /** Координатор операций — единый источник состояния ручных и плановых действий. */
    private val coordinator = container.coordinator

    /** Внутренний изменяемый поток состояния экрана. */
    private val _state = MutableStateFlow(MainUiState())

    /** Публичное read-only состояние для Activity. */
    val uiState: StateFlow<MainUiState> = _state.asStateFlow()

    /** Текущая задача проверки статуса; новая проверка не запускается, пока жива старая. */
    private var statusJob: Job? = null

    /** Полный журнал из `OperationLog`; фильтруется по активному профилю при отдаче в UI. */
    private var logsCache: List<LogEntry> = emptyList()

    /** id активного профиля — для записей журнала и запуска операций. */
    private var activeProfileId: Long = 0L

    init {
        // Активный профиль: при смене перезагружаем фильтр журнала и сбрасываем старый статус.
        viewModelScope.launch {
            container.profiles.activeProfile.collect { profile ->
                activeProfileId = profile?.id ?: 0L
                _state.update {
                    it.copy(
                        profile = profile,
                        logs = OperationLog.visibleFor(activeProfileId, logsCache),
                    )
                }
            }
        }
        // Журнал: копим полный список, а в состояние отдаём отфильтрованный по профилю.
        viewModelScope.launch {
            OperationLog.lines.collect { all ->
                logsCache = all
                _state.update {
                    it.copy(logs = OperationLog.visibleFor(activeProfileId, all))
                }
            }
        }
        // Выполняющееся действие и его прогресс.
        viewModelScope.launch {
            coordinator.running.collect { running ->
                _state.update { state ->
                    val op = running?.let {
                        val progress = it.progress
                        OperationUi(
                            step = progress?.step ?: 1,
                            totalSteps = progress?.totalSteps ?: 6,
                            title = progress?.title ?: "Подготовка",
                            detail = progress?.detail.orEmpty(),
                            isEnable = it.request.action.enable,
                        )
                    }
                    val scheduled = running
                        ?.takeIf { it.request.source == OperationSource.SCHEDULE }
                        ?.request?.action?.enable
                    state.copy(operation = op, scheduledRunning = scheduled)
                }
            }
        }
        // Итог последнего действия (успех/ошибка/отмена).
        viewModelScope.launch {
            coordinator.lastOutcome.collect { outcome ->
                if (outcome == null) return@collect
                _state.update {
                    it.copy(
                        lastResult = outcome.message,
                        lastResultOk = outcome.success,
                        status = outcome.status ?: it.status,
                    )
                }
                // После завершения действия уточняем фактическое состояние роутера.
                if (coordinator.running.value == null) refreshStatus()
            }
        }
    }

    /** Идёт ли сейчас какое-либо действие (для блокировки обновления статуса). */
    fun isBusy(): Boolean = coordinator.running.value != null

    /** Есть ли у активного профиля логин и пароль для входа в роутер. */
    fun hasCredentials(): Boolean {
        val profile = _state.value.profile ?: return false
        return container.profiles.credentials(profile.id).hasLogin
    }

    /**
     * Проверка состояния роутера (read-only): через драйвер активного профиля.
     * Если Wi-Fi нет — сразу понятная ошибка, без ожидания.
     */
    fun refreshStatus() {
        if (coordinator.running.value != null) return
        if (statusJob?.isActive == true) return

        // Сразу убираем прежний статус: пока идёт проверка, он уже может быть неверным.
        _state.update { it.copy(status = null, statusChecking = true, statusError = null) }
        statusJob = viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val profile = container.profiles.active()
                        ?: throw RouterException("Профиль роутера не выбран")
                    if (container.wifiPresence.currentWifiNetwork() == null) throw NoWifiException()
                    val driver = container.drivers.byId(profile.driverId)
                        ?: throw RouterException("Драйвер «${profile.driverId}» не найден")
                    val credentials = container.profiles.credentials(profile.id)
                    val connection = driver.open(
                        DriverContext(
                            profile = profile,
                            credentials = credentials,
                            socketFactory = container.wifiPresence.socketFactory,
                            log = {},
                        )
                    )
                    try {
                        connection.fetchStatus()
                    } finally {
                        connection.close()
                    }
                }
            }
            result.onSuccess { status ->
                if (coordinator.running.value != null) return@onSuccess
                _state.update {
                    it.copy(status = status, statusChecking = false, statusError = null)
                }
                OperationLog.add(
                    "Статус: ${status.concreteDescription()}",
                    activeProfileId,
                )
            }.onFailure { error ->
                if (error is CancellationException) throw error
                if (coordinator.running.value != null) return@onFailure
                val message = error.toUserMessage()
                _state.update {
                    it.copy(status = null, statusChecking = false, statusError = message)
                }
                OperationLog.add("Статус: роутер недоступен ($message)", activeProfileId)
            }
        }
    }

    /**
     * Запускает ручное действие через foreground-службу.
     *
     * Если сейчас выполняется другое действие, координатор отменит его: любое новое действие
     * заменяет старое (отдельной кнопки «Отменить» нет).
     */
    fun startOperation(enable: Boolean) {
        if (!hasCredentials()) {
            _state.update {
                it.copy(lastResult = "Укажите логин и пароль в настройках", lastResultOk = false)
            }
            return
        }
        statusJob?.cancel()
        val app = getApplication<Application>()
        val intent = Intent(app, OperationService::class.java).apply {
            action = OperationService.ACTION_MANUAL
            putExtra(OperationService.EXTRA_ENABLE, enable)
        }
        ContextCompat.startForegroundService(app, intent)
    }
}

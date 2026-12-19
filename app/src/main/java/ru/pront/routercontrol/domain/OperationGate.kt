package ru.pront.routercontrol.domain

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex

/**
 * Общий «шлагбаум» для ручных и плановых операций: одновременно выполняется только одна операция
 * над роутером. [scheduledOperation] хранит тип действия (true — включение, false — выключение),
 * пока плановая операция выполняется, либо null.
 */
object OperationGate {
    val mutex = Mutex()

    private val _scheduledOperation = MutableStateFlow<Boolean?>(null)
    val scheduledOperation: StateFlow<Boolean?> = _scheduledOperation.asStateFlow()

    fun setScheduledOperation(enable: Boolean?) {
        _scheduledOperation.value = enable
    }
}

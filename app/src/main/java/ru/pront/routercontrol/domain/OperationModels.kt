package ru.pront.routercontrol.domain

import ru.pront.routercontrol.router.RouterStatus

/**
 * Действие с интернетом: включить или выключить.
 *
 * Зачем enum, а не Boolean:
 * - у действия есть человекочитаемое имя для журнала и уведомлений;
 * - невозможно перепутать смысл `true/false` на границе UI ↔ служба ↔ координатор.
 */
enum class InternetAction(val enable: Boolean, val title: String) {
    ENABLE(true, "Включить интернет"),
    DISABLE(false, "Выключить интернет");

    /** Конкретная строка итога для журнала (без абстрактного «целевое состояние»). */
    fun resultLine(status: RouterStatus): String =
        if (enable) "Интернет включён: ${status.concreteDescription()}"
        else "Интернет выключен: ${status.concreteDescription()}"
}

/** Источник запуска действия: ручная кнопка или расписание. */
enum class OperationSource { MANUAL, SCHEDULE }

/**
 * Запрос на выполнение действия.
 *
 * @property action что сделать с интернетом;
 * @property source откуда пришло действие (для журнала/зондов);
 * @property profileId карточка роутера, к которой относится действие;
 * @property scheduleLabel подпись расписания, например «06:00»; null для ручного запуска.
 */
data class OperationRequest(
    val action: InternetAction,
    val source: OperationSource,
    val profileId: Long,
    val scheduleLabel: String? = null,
) {
    /** Имя действия для журнала: «Включить интернет» или «Включить интернет» (06:00). */
    val label: String
        get() = if (scheduleLabel != null) "«${action.title}» ($scheduleLabel)" else "«${action.title}»"
}

/** Ход выполнения действия для прогресс-бара и уведомления. */
data class OperationProgress(
    val step: Int,
    val totalSteps: Int,
    val title: String,
    val detail: String = "",
)

/** Выполняющееся сейчас действие — отображается в UI и уведомлении. */
data class RunningOperation(
    val request: OperationRequest,
    val progress: OperationProgress? = null,
)

/** Итог последнего действия — показывается на главном экране. */
data class OperationOutcome(
    val request: OperationRequest,
    val success: Boolean,
    val message: String,
    val status: RouterStatus? = null,
)

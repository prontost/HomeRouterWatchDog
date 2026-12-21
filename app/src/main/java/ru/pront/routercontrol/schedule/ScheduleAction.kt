package ru.pront.routercontrol.schedule

/**
 * Действие, которое расписание выполняет с интернетом.
 *
 * Имена сохраняются в Room (`ScheduleActionEntity.operation`) и читаются миграцией,
 * поэтому переименование потребует миграции схемы.
 */
enum class ScheduleOperation {
    /** Включить интернет (WAN → DHCP). */
    ENABLE,

    /** Выключить интернет (WAN → статический IP). */
    DISABLE,
}

/**
 * Как часто повторять действие. Все режимы, кроме [ONCE], повторяются бесконечно.
 */
enum class RepeatMode {
    /** Каждый день в [ScheduleAction.hour]:[ScheduleAction.minute]. */
    DAILY,

    /** В выбранные дни недели ([ScheduleAction.daysOfWeek], 1=Пн..7=Вс). */
    WEEKLY,

    /** Каждые [ScheduleAction.intervalMinutes] минут от [ScheduleAction.anchorMillis]. */
    INTERVAL,

    /** Один раз в момент [ScheduleAction.anchorMillis]; после выполнения удаляется. */
    ONCE,
}

/**
 * Одно действие автоматизации.
 *
 * Для DAILY/WEEKLY используется локальное время [hour]:[minute].
 * Для ONCE в [anchorMillis] хранится единственный момент запуска.
 * Для INTERVAL [anchorMillis] — точка отсчёта, от которой отсчитываются интервалы
 * [intervalMinutes]; сама точка может быть в прошлом.
 */
data class ScheduleAction(
    val id: Long = 0L,
    val operation: ScheduleOperation,
    val hour: Int,
    val minute: Int,
    val repeatMode: RepeatMode = RepeatMode.DAILY,
    val daysOfWeek: Set<Int> = emptySet(),
    val intervalMinutes: Int = 60,
    val anchorMillis: Long = 0L,
)

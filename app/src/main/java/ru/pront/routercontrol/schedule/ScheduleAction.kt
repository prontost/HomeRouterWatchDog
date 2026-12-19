package ru.pront.routercontrol.schedule

/** Действие, которое расписание выполняет с интернетом. */
enum class ScheduleOperation { ENABLE, DISABLE }

/** Как часто повторять действие. Все режимы, кроме ONCE, повторяются бесконечно. */
enum class RepeatMode { DAILY, WEEKLY, INTERVAL, ONCE }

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

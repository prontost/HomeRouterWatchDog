package ru.pront.routercontrol.schedule

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Чистые вычисления времени для расписания (без Android API — удобно тестировать). */
object ScheduleTime {
    const val MIN_INTERVAL_MINUTES = 5
    const val MAX_INTERVAL_MINUTES = 43_200 // 30 суток

    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm")
    private val dateTimeFormat = DateTimeFormatter.ofPattern("dd.MM в HH:mm")

    /** Ближайший момент запуска действия строго после [afterMillis] или null, если запусков больше нет. */
    fun nextTrigger(
        afterMillis: Long,
        action: ScheduleAction,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long? {
        if (action.hour !in 0..23 || action.minute !in 0..59) return null
        val zdt = Instant.ofEpochMilli(afterMillis).atZone(zone)
        return when (action.repeatMode) {
            RepeatMode.DAILY -> nextDaily(afterMillis, zdt, action, zone)
            RepeatMode.WEEKLY -> nextWeekly(afterMillis, zdt, action, zone)
            RepeatMode.INTERVAL -> nextInterval(afterMillis, action)
            RepeatMode.ONCE -> action.anchorMillis.takeIf { it > afterMillis }
        }
    }

    /** Ближайший момент [hour]:[minute] строго после [afterMillis] (сегодня или завтра). */
    fun nextTimeOfDay(
        afterMillis: Long,
        hour: Int,
        minute: Int,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long? {
        if (hour !in 0..23 || minute !in 0..59) return null
        val date = Instant.ofEpochMilli(afterMillis).atZone(zone).toLocalDate()
        for (offset in 0L..2L) {
            val candidate = date.plusDays(offset).atTime(hour, minute).atZone(zone)
                .toInstant().toEpochMilli()
            if (candidate > afterMillis) return candidate
        }
        return null
    }

    /** Начало отсчёта для INTERVAL: сегодняшние [hour]:[minute] (могут быть уже в прошлом). */
    fun todayAtMillis(
        nowMillis: Long,
        hour: Int,
        minute: Int,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long {
        val date = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        return date.atTime(hour.coerceIn(0, 23), minute.coerceIn(0, 59))
            .atZone(zone).toInstant().toEpochMilli()
    }

    /** Заполняет anchorMillis для нового действия (для ONCE и INTERVAL). */
    fun prepareAnchor(
        action: ScheduleAction,
        nowMillis: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): ScheduleAction = when (action.repeatMode) {
        RepeatMode.ONCE -> action.copy(
            anchorMillis = nextTimeOfDay(nowMillis, action.hour, action.minute, zone) ?: 0L
        )
        RepeatMode.INTERVAL -> action.copy(
            anchorMillis = todayAtMillis(nowMillis, action.hour, action.minute, zone)
        )
        else -> action.copy(anchorMillis = 0L)
    }

    private fun nextDaily(
        afterMillis: Long,
        zdt: java.time.ZonedDateTime,
        action: ScheduleAction,
        zone: ZoneId,
    ): Long? {
        val date = zdt.toLocalDate()
        for (offset in 0L..2L) {
            val candidate = date.plusDays(offset).atTime(action.hour, action.minute)
                .atZone(zone).toInstant().toEpochMilli()
            if (candidate > afterMillis) return candidate
        }
        return null
    }

    private fun nextWeekly(
        afterMillis: Long,
        zdt: java.time.ZonedDateTime,
        action: ScheduleAction,
        zone: ZoneId,
    ): Long? {
        if (action.daysOfWeek.isEmpty()) return null
        val date = zdt.toLocalDate()
        for (offset in 0L..7L) {
            val day = date.plusDays(offset)
            if (day.dayOfWeek.value !in action.daysOfWeek) continue
            val candidate = day.atTime(action.hour, action.minute)
                .atZone(zone).toInstant().toEpochMilli()
            if (candidate > afterMillis) return candidate
        }
        return null
    }

    private fun nextInterval(afterMillis: Long, action: ScheduleAction): Long? {
        if (action.intervalMinutes <= 0) return null
        val step = action.intervalMinutes.coerceIn(MIN_INTERVAL_MINUTES, MAX_INTERVAL_MINUTES) * 60_000L
        val anchor = if (action.anchorMillis > 0L) action.anchorMillis else afterMillis
        if (anchor > afterMillis) return anchor
        val diff = afterMillis - anchor
        val index = diff / step + 1L
        return anchor + index * step
    }

    fun formatTime(hour: Int, minute: Int): String =
        String.format(java.util.Locale.ROOT, "%02d:%02d", hour, minute)

    fun intervalLabel(minutes: Int): String =
        if (minutes % 60 == 0) {
            val hours = minutes / 60
            "каждые $hours ${plural(hours, "час", "часа", "часов")}"
        } else {
            "каждые $minutes ${plural(minutes, "минуту", "минуты", "минут")}"
        }

    fun daysLabel(days: Set<Int>): String {
        if (days.isEmpty()) return "дни не выбраны"
        if (days.size == 7) return "Ежедневно"
        val names = listOf(1 to "Пн", 2 to "Вт", 3 to "Ср", 4 to "Чт", 5 to "Пт", 6 to "Сб", 7 to "Вс")
        return names.filter { it.first in days }.joinToString(", ") { it.second }
    }

    fun operationTitle(operation: ScheduleOperation): String =
        if (operation == ScheduleOperation.ENABLE) "Включить интернет" else "Выключить интернет"

    /** Короткая строка действия: «06:00 · Включить интернет» или «каждые 2 часа · Выключить интернет». */
    fun describeAction(action: ScheduleAction): String = when (action.repeatMode) {
        RepeatMode.INTERVAL ->
            "${intervalLabel(action.intervalMinutes)} · ${operationTitle(action.operation)}"
        else ->
            "${formatTime(action.hour, action.minute)} · ${operationTitle(action.operation)}"
    }

    fun describeRepeat(action: ScheduleAction): String = when (action.repeatMode) {
        RepeatMode.DAILY -> "Ежедневно"
        RepeatMode.WEEKLY -> daysLabel(action.daysOfWeek)
        RepeatMode.INTERVAL -> intervalLabel(action.intervalMinutes)
        RepeatMode.ONCE -> "Один раз"
    }

    fun formatNext(
        triggerMillis: Long,
        nowMillis: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val next = Instant.ofEpochMilli(triggerMillis).atZone(zone)
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        val time = next.format(timeFormat)
        return when (next.toLocalDate()) {
            today -> "сегодня в $time"
            today.plusDays(1) -> "завтра в $time"
            else -> next.format(dateTimeFormat)
        }
    }

    private fun plural(n: Int, one: String, few: String, many: String): String {
        val mod10 = n % 10
        val mod100 = n % 100
        return when {
            mod10 == 1 && mod100 != 11 -> one
            mod10 in 2..4 && mod100 !in 12..14 -> few
            else -> many
        }
    }
}

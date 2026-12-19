package ru.pront.routercontrol.schedule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

class ScheduleTimeTest {
    private val zone: ZoneId = ZoneOffset.UTC

    private fun millis(text: String): Long =
        LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun dailyNextTriggerTodayAndTomorrow() {
        val action = ScheduleAction(
            id = 1,
            operation = ScheduleOperation.ENABLE,
            hour = 6,
            minute = 0,
            repeatMode = RepeatMode.DAILY,
        )
        assertEquals(
            millis("2026-12-19T06:00:00"),
            ScheduleTime.nextTrigger(millis("2026-12-19T05:59:59"), action, zone),
        )
        assertEquals(
            millis("2026-12-20T06:00:00"),
            ScheduleTime.nextTrigger(millis("2026-12-19T06:00:00"), action, zone),
        )
        assertEquals(
            millis("2026-12-20T06:00:00"),
            ScheduleTime.nextTrigger(millis("2026-12-19T22:00:00"), action, zone),
        )
    }

    @Test
    fun weeklyNextTriggerSkipsUnselectedDays() {
        // 19.12.2026 — суббота; выбираем Пн/Ср/Пт.
        val action = ScheduleAction(
            id = 2,
            operation = ScheduleOperation.DISABLE,
            hour = 22,
            minute = 30,
            repeatMode = RepeatMode.WEEKLY,
            daysOfWeek = setOf(1, 3, 5),
        )
        assertEquals(
            millis("2026-12-21T22:30:00"),
            ScheduleTime.nextTrigger(millis("2026-12-19T10:00:00"), action, zone),
        )
        // В понедельник до времени запуска — тот же день.
        assertEquals(
            millis("2026-12-21T22:30:00"),
            ScheduleTime.nextTrigger(millis("2026-12-21T22:29:59"), action, zone),
        )
        // В понедельник после времени запуска — среда.
        assertEquals(
            millis("2026-12-23T22:30:00"),
            ScheduleTime.nextTrigger(millis("2026-12-21T22:30:00"), action, zone),
        )
    }

    @Test
    fun weeklyWithoutDaysHasNoTrigger() {
        val action = ScheduleAction(
            operation = ScheduleOperation.ENABLE,
            hour = 6,
            minute = 0,
            repeatMode = RepeatMode.WEEKLY,
            daysOfWeek = emptySet(),
        )
        assertNull(ScheduleTime.nextTrigger(millis("2026-12-19T10:00:00"), action, zone))
    }

    @Test
    fun intervalUsesAnchorAndStrictlyFutureMoments() {
        val action = ScheduleAction(
            operation = ScheduleOperation.ENABLE,
            hour = 10,
            minute = 0,
            repeatMode = RepeatMode.INTERVAL,
            intervalMinutes = 60,
            anchorMillis = millis("2026-12-19T10:00:00"),
        )
        assertEquals(
            millis("2026-12-19T11:00:00"),
            ScheduleTime.nextTrigger(millis("2026-12-19T10:10:00"), action, zone),
        )
        assertEquals(
            millis("2026-12-19T12:00:00"),
            ScheduleTime.nextTrigger(millis("2026-12-19T11:00:00"), action, zone),
        )
        val futureAnchor = action.copy(anchorMillis = millis("2026-12-20T10:00:00"))
        assertEquals(
            millis("2026-12-20T10:00:00"),
            ScheduleTime.nextTrigger(millis("2026-12-19T10:10:00"), futureAnchor, zone),
        )
    }

    @Test
    fun onceTriggersOnlyAtAnchor() {
        val anchor = millis("2026-12-19T18:00:00")
        val action = ScheduleAction(
            operation = ScheduleOperation.DISABLE,
            hour = 18,
            minute = 0,
            repeatMode = RepeatMode.ONCE,
            anchorMillis = anchor,
        )
        assertEquals(anchor, ScheduleTime.nextTrigger(millis("2026-12-19T17:00:00"), action, zone))
        assertNull(ScheduleTime.nextTrigger(anchor, action, zone))
        assertNull(ScheduleTime.nextTrigger(millis("2026-12-19T19:00:00"), action, zone))
    }

    @Test
    fun prepareAnchorForOnceAndInterval() {
        val now = millis("2026-12-19T10:00:00")
        val onceBefore = ScheduleAction(
            operation = ScheduleOperation.ENABLE,
            hour = 12,
            minute = 0,
            repeatMode = RepeatMode.ONCE,
        )
        assertEquals(
            millis("2026-12-19T12:00:00"),
            ScheduleTime.prepareAnchor(onceBefore, now, zone).anchorMillis,
        )
        val oncePast = onceBefore.copy(hour = 8)
        assertEquals(
            millis("2026-12-20T08:00:00"),
            ScheduleTime.prepareAnchor(oncePast, now, zone).anchorMillis,
        )
        val interval = ScheduleAction(
            operation = ScheduleOperation.DISABLE,
            hour = 6,
            minute = 0,
            repeatMode = RepeatMode.INTERVAL,
            intervalMinutes = 30,
        )
        // Точка отсчёта — сегодняшние 06:00 (уже в прошлом), следующий запуск — 10:30.
        val prepared = ScheduleTime.prepareAnchor(interval, now, zone)
        assertEquals(millis("2026-12-19T06:00:00"), prepared.anchorMillis)
        assertEquals(
            millis("2026-12-19T10:30:00"),
            ScheduleTime.nextTrigger(now, prepared, zone),
        )
    }

    @Test
    fun labelsAndNextFormatting() {
        assertEquals("каждые 2 часа", ScheduleTime.intervalLabel(120))
        assertEquals("каждые 45 минут", ScheduleTime.intervalLabel(45))
        assertEquals("каждые 5 минут", ScheduleTime.intervalLabel(5))
        assertEquals("каждые 11 часов", ScheduleTime.intervalLabel(660))
        assertEquals(
            "06:00 · Включить интернет",
            ScheduleTime.describeAction(
                ScheduleAction(operation = ScheduleOperation.ENABLE, hour = 6, minute = 0)
            ),
        )
        val now = millis("2026-12-19T10:00:00")
        assertEquals(
            "сегодня в 22:00",
            ScheduleTime.formatNext(millis("2026-12-19T22:00:00"), now, zone),
        )
        assertEquals(
            "завтра в 06:00",
            ScheduleTime.formatNext(millis("2026-12-20T06:00:00"), now, zone),
        )
        assertEquals(
            "25.12 в 06:00",
            ScheduleTime.formatNext(millis("2026-12-25T06:00:00"), now, zone),
        )
    }

    @Test
    fun storeSerializationRoundTrip() {
        val actions = listOf(
            ScheduleAction(
                id = 1,
                operation = ScheduleOperation.ENABLE,
                hour = 6,
                minute = 0,
                repeatMode = RepeatMode.DAILY,
            ),
            ScheduleAction(
                id = 2,
                operation = ScheduleOperation.DISABLE,
                hour = 22,
                minute = 15,
                repeatMode = RepeatMode.WEEKLY,
                daysOfWeek = setOf(1, 3, 7),
            ),
            ScheduleAction(
                id = 3,
                operation = ScheduleOperation.ENABLE,
                hour = 9,
                minute = 30,
                repeatMode = RepeatMode.INTERVAL,
                intervalMinutes = 90,
                anchorMillis = 123456789L,
            ),
        )
        val raw = ScheduleStore.serialize(actions)
        val parsed = ScheduleStore.parse(raw)
        assertEquals(actions, parsed)
        assertTrue(ScheduleStore.parse("[]").isEmpty())
        assertNotNull(ScheduleTime.nextTrigger(System.currentTimeMillis(), parsed[0]))
    }
}

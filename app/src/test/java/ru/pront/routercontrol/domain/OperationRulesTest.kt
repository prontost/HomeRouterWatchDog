package ru.pront.routercontrol.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM-тесты чистых правил домена: проверка SSID и heartbeat.
 * Они не требуют Android и проверяют именно те решения, которые принимает координатор.
 */
class OperationRulesTest {

    /** Пустой SSID в настройках отключает проверку. */
    @Test
    fun `empty configured ssid skips check`() {
        assertEquals(SsidDecision.Skip, OperationRules.checkSsid("", "Home"))
        assertEquals(SsidDecision.Skip, OperationRules.checkSsid("   ", null))
    }

    /** Неизвестный фактический SSID не блокирует операцию. */
    @Test
    fun `unknown actual ssid does not block`() {
        assertEquals(SsidDecision.Unknown, OperationRules.checkSsid("Home", null))
        assertEquals(SsidDecision.Unknown, OperationRules.checkSsid("Home", "<unknown ssid>"))
        assertEquals(SsidDecision.Unknown, OperationRules.checkSsid("Home", ""))
    }

    /** Совпадение SSID (с пробелами) пропускает операцию. */
    @Test
    fun `matching ssid passes`() {
        assertEquals(SsidDecision.Match, OperationRules.checkSsid("Home", "Home"))
        assertEquals(SsidDecision.Match, OperationRules.checkSsid(" Home ", "Home"))
    }

    /** Чужой SSID даёт Mismatch с обоими именами для журнала. */
    @Test
    fun `different ssid is a mismatch with both names`() {
        val decision = OperationRules.checkSsid("Home", "Neighbor")
        assertTrue(decision is SsidDecision.Mismatch)
        decision as SsidDecision.Mismatch
        assertEquals("Neighbor", decision.actual)
        assertEquals("Home", decision.expected)
    }

    /** Heartbeat с настройкой 0 не срабатывает никогда. */
    @Test
    fun `heartbeat is disabled at zero minutes`() {
        assertFalse(OperationRules.heartbeatDue(0L, 10_000_000L, 0))
    }

    /** Heartbeat срабатывает ровно через заданный интервал. */
    @Test
    fun `heartbeat fires after configured interval`() {
        val start = 1_000L
        val fiveMinutes = 5 * 60_000L
        assertFalse(OperationRules.heartbeatDue(start, start + fiveMinutes - 1, 5))
        assertTrue(OperationRules.heartbeatDue(start, start + fiveMinutes, 5))
    }

    /** Текст heartbeat содержит минуты и описание состояния. */
    @Test
    fun `heartbeat text contains elapsed minutes and state`() {
        assertEquals(
            "Ожидание (прошло 7 мин): роутер: режим STATIC, wan_connection=0, IP=—",
            OperationRules.heartbeatText(7, "роутер: режим STATIC, wan_connection=0, IP=—"),
        )
    }
}

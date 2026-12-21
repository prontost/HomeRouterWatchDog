package ru.pront.routercontrol.domain

/**
 * Результат проверки SSID перед изменением WAN.
 *
 * Вынесено в чистую функцию, чтобы правило можно было протестировать на JVM без Android.
 */
sealed class SsidDecision {
    /** В настройках профиля SSID не задан — проверять нечего. */
    data object Skip : SsidDecision()

    /** Прочитать фактический SSID нельзя (нет разрешения/система скрыла) — продолжаем, но пишем в журнал. */
    data object Unknown : SsidDecision()

    /** Телефон в нужной сети роутера. */
    data object Match : SsidDecision()

    /** Телефон в другой сети — операцию нужно прервать до входа и изменения WAN. */
    data class Mismatch(val actual: String, val expected: String) : SsidDecision()
}

/**
 * Чистые правила домена, не зависящие от Android.
 *
 * Зачем отдельный объект:
 * - их легко покрыть JVM-тестами;
 * - координатор не разрастается ветвлениями «если SSID пустой/неизвестный/другой»;
 * - поведение задокументировано в одном месте.
 */
object OperationRules {
    /**
     * Сравнивает настроенный SSID с фактическим.
     *
     * Логика:
     * - пусто в настройках → [SsidDecision.Skip] (автоподключение/проверка выключены);
     * - фактический неизвестен → [SsidDecision.Unknown] (не блокируем, но журналируем);
     * - совпадает → [SsidDecision.Match];
     * - не совпадает → [SsidDecision.Mismatch]: менять WAN на чужом роутере нельзя.
     */
    fun checkSsid(configured: String, actual: String?): SsidDecision {
        val expected = configured.trim()
        if (expected.isEmpty()) return SsidDecision.Skip
        val current = actual?.trim().orEmpty()
        if (current.isEmpty() || current.startsWith("<")) return SsidDecision.Unknown
        return if (current == expected) {
            SsidDecision.Match
        } else {
            SsidDecision.Mismatch(current, expected)
        }
    }

    /**
     * Пора ли писать heartbeat в журнал.
     *
     * @param lastHeartbeatAt время последней записи (монотонное, мс);
     * @param now текущее монотонное время, мс;
     * @param heartbeatMinutes настройка профиля, 0 — выключено.
     */
    fun heartbeatDue(lastHeartbeatAt: Long, now: Long, heartbeatMinutes: Int): Boolean {
        if (heartbeatMinutes <= 0) return false
        return now - lastHeartbeatAt >= heartbeatMinutes * 60_000L
    }

    /** Текст heartbeat-записи: сколько прошло минут и что известно о роутере. */
    fun heartbeatText(elapsedMinutes: Int, stateDescription: String): String =
        "Ожидание (прошло $elapsedMinutes мин): $stateDescription"
}

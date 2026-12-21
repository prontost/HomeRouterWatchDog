package ru.pront.routercontrol.router

/**
 * Режим WAN, который понимает веб-интерфейс H734GP (поле `wanType`).
 *
 * Вынесен в общую модель драйверов, потому что координатору операций важно только
 * «включён/выключен интернет», а конкретные имена режимов — деталь драйвера.
 */
enum class WanMode(val apiValue: String) {
    DHCP("autoIp"),
    STATIC("fixedIp"),
}

/**
 * Фактическое состояние роутера, прочитанное драйвером.
 *
 * Поля соответствуют тому, что реально отдаёт `first.asp` H734GP, но координатор
 * использует только [isOnline], [modeLabel], [wanConnection] и [wanIp] для журнала и UI.
 */
data class RouterStatus(
    val wanConnection: Int,
    val mode: String,
    val wanIp: String,
) {
    /** В JS страницы first.asp: if (wan_connection) link_status = "Connected". */
    val isOnline: Boolean get() = wanConnection != 0

    /** Режим DHCP/auto (интернет включён) или статический (интернет выключен). */
    val isDhcp: Boolean
        get() = mode.contains("dhcp", ignoreCase = true) || mode.contains("auto", ignoreCase = true)

    /** Человекочитаемое имя режима для журнала и UI. */
    val modeLabel: String get() = mode.ifEmpty { "—" }

    /** Конкретная строка состояния для журнала: режим, wan_connection и IP. */
    fun concreteDescription(): String =
        "режим $modeLabel, wan_connection=$wanConnection, IP=${wanIp.ifEmpty { "—" }}"
}

/** Базовая ошибка работы с роутером: сообщение уже пригодно для пользователя. */
open class RouterException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Роутер не отвечает по сети (таймаут, обрыв, недоступный адрес). */
class RouterUnavailableException(message: String, cause: Throwable? = null) : RouterException(message, cause)

/** Ошибка входа в веб-интерфейс; [blockedSeconds] > 0 — роутер временно заблокировал вход. */
class LoginException(message: String, val blockedSeconds: Int = 0) : RouterException(message)

/** Ошибка распознавания или загрузки капчи. */
class CaptchaException(message: String) : RouterException(message)

/** Нет подключения к Wi-Fi (используется проверкой статуса и понятными сообщениями). */
class NoWifiException : RouterException("Нет подключения к Wi-Fi. Подключитесь к сети роутера.")

/**
 * Телефон подключён к сети с другим именем, чем указано в настройках профиля.
 *
 * Это защита от изменения WAN на чужом/соседском роутере: операция прерывается до входа
 * и сохранения настроек, а в журнал пишется фактическое и ожидаемое имя сети.
 */
class SsidMismatchException(val actualSsid: String, val expectedSsid: String) :
    RouterException("Wi-Fi: подключено к «$actualSsid», в настройках «$expectedSsid» — не совпадает")

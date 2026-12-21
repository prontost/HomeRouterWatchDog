package ru.pront.routercontrol.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Карточка роутера — центральная сущность «конструктора».
 *
 * Зачем нужна отдельная таблица, а не плоские настройки приложения:
 * - приложение рассчитано на модель «одно приложение — один роутер», но внутри должно быть
 *   готово к появлению нескольких карточек (другой роутер, другой дом, другая модель);
 * - всё, что относится к конкретному роутеру (адрес, SSID, тайминги, heartbeat), живёт здесь,
 *   а общеприложенческим остаётся только идентификатор выбранной карточки;
 * - драйвер ([driverId]) отделяет протокол конкретной модели от оболочки: H734GP — первый драйвер.
 *
 * Секреты (логин/пароль роутера, пароль Wi-Fi) в этой таблице НЕ хранятся: только в Keystore,
 * см. `data/secrets/KeystoreSecretStore`.
 */
@Entity(tableName = "router_profiles")
data class RouterProfile(
    /** Первичный ключ. 0 означает «ещё не сохранена» — Room сам назначит id при вставке. */
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    /** Отображаемое имя карточки в выпадающем списке выбора роутера. */
    val name: String = DEFAULT_NAME,
    /** Идентификатор драйвера протокола. Сейчас поддерживается только `h734gp`. */
    val driverId: String = DEFAULT_DRIVER_ID,
    /** Базовый адрес веб-интерфейса без завершающего слэша. */
    val baseUrl: String = DEFAULT_BASE_URL,
    /** SSID сети роутера. Пустая строка — автоподключение и проверка SSID отключены. */
    val wifiSsid: String = "",
    /** Интервал опроса `first.asp` во время ожидания целевого состояния, миллисекунды. */
    val pollIntervalMs: Int = DEFAULT_POLL_INTERVAL_MS,
    /** Как часто «подталкивать» систему к сканированию Wi-Fi, пока сети нет, секунды. */
    val wifiNudgeIntervalSec: Int = DEFAULT_NUDGE_INTERVAL_SEC,
    /** Периодичность записи heartbeat в журнал, минуты. 0 — выключено. */
    val heartbeatMinutes: Int = DEFAULT_HEARTBEAT_MINUTES,
    /** Таймаут установки TCP-соединения с роутером, секунды. */
    val connectTimeoutSec: Int = DEFAULT_CONNECT_TIMEOUT_SEC,
    /** Таймаут чтения ответа роутера, секунды. */
    val readTimeoutSec: Int = DEFAULT_READ_TIMEOUT_SEC,
) {
    companion object {
        /** Имя карточки по умолчанию для первого запуска. */
        const val DEFAULT_NAME = "Домашний роутер"
        const val DEFAULT_DRIVER_ID = "h734gp"
        const val DEFAULT_BASE_URL = "http://192.168.35.1"
        const val DEFAULT_POLL_INTERVAL_MS = 2_000
        const val DEFAULT_NUDGE_INTERVAL_SEC = 15
        const val DEFAULT_HEARTBEAT_MINUTES = 5
        const val DEFAULT_CONNECT_TIMEOUT_SEC = 5
        const val DEFAULT_READ_TIMEOUT_SEC = 15

        /** Допустимые границы полей — используются и валидацией UI, и миграцией. */
        val POLL_INTERVAL_RANGE_MS = 500..10_000
        val NUDGE_INTERVAL_RANGE_SEC = 5..120
        val HEARTBEAT_RANGE_MIN = 0..60
        val CONNECT_TIMEOUT_RANGE_SEC = 2..30
        val READ_TIMEOUT_RANGE_SEC = 5..60
    }
}

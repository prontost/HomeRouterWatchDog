package ru.pront.routercontrol.router

import ru.pront.routercontrol.data.db.RouterProfile
import ru.pront.routercontrol.data.secrets.RouterCredentials
import java.io.Closeable
import javax.net.SocketFactory

/**
 * Драйвер модели роутера.
 *
 * Зачем интерфейс:
 * - оболочка приложения (координатор, расписание, UI) не знает про HTML, капчу и форму WAN;
 * - у каждой модели роутера свой драйвер: H734GP умеет переключать WAN и разгадывать капчу,
 *   другой роутер сможет использовать API или другой способ отключения интернета;
 * - капча и HTTP-проверка принадлежат драйверу, а не приложению: «тупая капча» H734GP
 *   не должна становиться общеприложенческой абстракцией.
 */
interface RouterDriver {
    /** Стабильный идентификатор драйвера, который хранится в карточке профиля. */
    val id: String

    /** Человекочитаемое имя для UI/журнала. */
    val displayName: String

    /** Создаёт соединение с конкретным роутером. Соединение живёт в рамках одной операции. */
    fun open(context: DriverContext): RouterConnection
}

/**
 * Соединение с одним роутером в рамках одной операции.
 *
 * Методы намеренно разделены по шагам сценария, чтобы координатор мог логировать прогресс,
 * ждать Wi-Fi между шагами и отменять операцию в любой точке.
 */
interface RouterConnection : Closeable {
    /** Читает фактическое состояние (HTTP GET /first.asp у H734GP). */
    suspend fun fetchStatus(): RouterStatus

    /** Выполняет вход в веб-интерфейс; [onDetail] сообщает подшаги для прогресса. */
    suspend fun login(onDetail: suspend (String) -> Unit)

    /** Применяет целевое состояние интернета (включить/выключить). */
    suspend fun setInternetEnabled(enabled: Boolean)

    /** Отправляет команду перезагрузки, если она нужна драйверу для применения настроек. */
    suspend fun reboot()

    /** Достигнуто ли целевое состояние по прочитанному статусу. */
    fun isTargetReached(enabled: Boolean, status: RouterStatus): Boolean
}

/**
 * Всё, что драйверу нужно знать о профиле и окружении.
 *
 * @property profile карточка роутера (адрес, тайминги, SSID);
 * @property credentials секреты, уже расшифрованные Keystore-хранилищем;
 * @property socketFactory фабрика сокетов, привязанная к Wi-Fi роутера;
 * @property log колбэк записи в журнал операций (без секретов);
 * @property onHttp трассировка каждого HTTP-запроса для зондов/журнала.
 */
data class DriverContext(
    val profile: RouterProfile,
    val credentials: RouterCredentials,
    val socketFactory: SocketFactory,
    val log: (String) -> Unit,
    val onHttp: (HttpTrace) -> Unit = {},
)

/**
 * Трассировка одного HTTP-запроса драйвера.
 *
 * Нужна, чтобы в журнал и зонды попадали метод, путь, код ответа и время — конкретно,
 * а не абстрактное «роутер отвечает». Тело запроса и заголовки с секретами не пишутся.
 */
data class HttpTrace(
    val method: String,
    val path: String,
    val code: Int?,
    val durationMs: Long,
    val error: String? = null,
) {
    /** Строка для журнала: «HTTP GET /first.asp → 200 за 42 мс» или ошибка. */
    fun describe(): String =
        if (code != null) "HTTP $method $path → $code за $durationMs мс"
        else "HTTP $method $path → ошибка за $durationMs мс (${error ?: "нет ответа"})"
}

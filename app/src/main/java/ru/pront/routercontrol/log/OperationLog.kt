package ru.pront.routercontrol.log

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import ru.pront.routercontrol.data.repo.LogRepository
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Одна запись журнала для UI.
 *
 * @property profileId профиль-владелец; 0 — общеприложенческая запись, видимая для всех.
 */
data class LogEntry(
    val time: String,
    val text: String,
    val profileId: Long = 0L,
)

/**
 * Журнал операций приложения.
 *
 * Зачем оставлен объект-фасад:
 * - журнал пишут координатор, драйвер, расписание, служба и UI — им удобно вызывать `add`;
 * - внутри запись асинхронно сохраняется в Room через [LogRepository], а в памяти лежит
 *   ограниченный хвост для мгновенного показа;
 * - журнал никогда не содержит логин, пароль, cookie и тела запросов — это контролируется
 *   на уровне вызовов, а секреты в него не передаются.
 */
object OperationLog {
    /** Формат времени в строке журнала (часы:минуты:секунды). */
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss")

    /** Внутренний изменяемый поток записей; обновляется синхронно при `add`. */
    private val _lines = MutableStateFlow<List<LogEntry>>(emptyList())

    /** Поток всех загруженных записей; UI фильтрует по активному профилю. */
    val lines: StateFlow<List<LogEntry>> = _lines.asStateFlow()

    /** Фоновый scope для записи в Room: журнал не должен тормозить операцию или UI. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Защищает список записей и ссылку на репозиторий от гонок между потоками. */
    private val lock = Any()

    /** Репозиторий Room; null до вызова `attach` (тогда журнал живёт только в памяти). */
    private var repository: LogRepository? = null

    /**
     * Подключает постоянное хранилище и загружает последние записи.
     * Вызывается один раз из `App.onCreate` после миграции; синхронная загрузка здесь
     * оправдана: она нужна до первого кадра UI и занимает миллисекунды.
     */
    fun attach(repo: LogRepository) {
        synchronized(lock) {
            if (repository != null) return
            repository = repo
            val loaded = runCatching { runBlocking { repo.latest(MAX_ENTRIES) } }.getOrDefault(emptyList())
            if (_lines.value.isEmpty()) {
                _lines.value = loaded.map { LogEntry(it.timeText, it.text, it.profileId) }
            }
        }
    }

    /**
     * Добавляет запись в журнал.
     *
     * @param text текст без секретов;
     * @param profileId владелец записи; 0 — общеприложенческая.
     */
    fun add(text: String, profileId: Long = 0L) {
        val now = System.currentTimeMillis()
        val timeText = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).format(timeFormat)
        val entry = LogEntry(timeText, text, profileId)
        synchronized(lock) {
            _lines.value = (_lines.value + entry).takeLast(MAX_ENTRIES)
        }
        val repo = repository ?: return
        // Запись в Room — в фоне: журнал не должен тормозить операцию или UI.
        scope.launch {
            runCatching { repo.insert(profileId, now, timeText, text) }
        }
    }

    /** Очищает журнал, видимый для профиля (его записи + общеприложенческие). */
    fun clear(profileId: Long) {
        synchronized(lock) {
            _lines.value = _lines.value.filterNot { it.profileId == profileId || it.profileId == 0L }
        }
        val repo = repository ?: return
        scope.launch { runCatching { repo.clearVisibleFor(profileId) } }
    }

    /** Записи, относящиеся к профилю: собственные + общеприложенческие. */
    fun visibleFor(profileId: Long, all: List<LogEntry>): List<LogEntry> =
        all.filter { it.profileId == profileId || it.profileId == 0L }

    private const val MAX_ENTRIES = 500
}

package ru.pront.routercontrol.debug

import android.content.Context
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import ru.pront.routercontrol.BuildConfig
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Отладочные зонды (только при включённом секретном отладочном режиме владельца).
 * Локальных файлов на телефоне не создают: события уходят в реальном времени на
 * настроенный в приложении бэкенд (VPS, Tailscale), где хранятся с ротацией не более
 * 1000 записей. Последние события также держатся в памяти процесса для команды `probe`
 * debug-моста.
 *
 * Адрес и токен берутся из [DebugConfig]: по умолчанию это зашитые в сборку
 * `BuildConfig.DEFAULT_PROBE_*`, а владелец может переопределить их в скрытом диалоге
 * (runtime, токен дополнительно шифруется Keystore) при переносе бэкенда на другой VPS.
 * При выключенном режиме все методы — no-op: секреты и диагностика не утекают.
 * В зонды никогда не попадают логины, пароли, cookie и тела запросов.
 */
object ProbeLogger {
    private const val TAG = "HRWD-Probe"
    private const val MAX_LINES_IN_MEMORY = 1_000
    private val JSON_MEDIA = "application/x-ndjson".toMediaType()
    private val TEXT_MEDIA = "text/plain".toMediaType()

    /**
     * Формат человекочитаемого времени в каждой строке зонда.
     * DateTimeFormatter неизменяемый и потокобезопасный (в отличие от SimpleDateFormat).
     */
    private val timeFormat: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)

    /** Защищает буфер в памяти от одновременной записи из разных потоков. */
    private val lock = Any()

    /** Флаг, что стартовые события уже отправлены (attach вызывается из нескольких мест). */
    @Volatile
    private var attached = false

    /** HTTP-клиент для асинхронной отправки строк на бэкенд. */
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .writeTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .build()
    }

    /** Быстрый клиент для синхронной отправки (boot/crash) — не должен задерживать старт. */
    private val syncClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(800, TimeUnit.MILLISECONDS)
            .writeTimeout(800, TimeUnit.MILLISECONDS)
            .readTimeout(800, TimeUnit.MILLISECONDS)
            .build()
    }

    /** Последние строки в памяти (для удалённого просмотра/отладки). */
    private val recent = ArrayDeque<String>()

    /** Корень URL бэкенда из runtime-настроек; пусто, если режим выключен или адрес не задан. */
    fun backendRoot(): String {
        val snapshot = DebugConfig.snapshot()
        return if (snapshot.enabled) snapshot.backendRoot else ""
    }

    /** Включает зонды; вызывается максимально рано (DiagInitProvider и App). */
    fun attach(context: Context) {
        DebugConfig.ensureInit(context)
        // Без включённого владельцем режима даже стартовые события не отправляем.
        if (!DebugConfig.isEnabled) return
        synchronized(lock) {
            if (attached) return
            attached = true
        }
        event("app_start", mapOf("version" to BuildConfig.VERSION_NAME))
        event("probe_attached", mapOf("backend" to backendRoot().isNotEmpty()))
    }

    /**
     * Перечитывает настройки после изменения секретного переключателя/адреса/токена:
     * сбрасывает флаг attach, чтобы при включении сразу отправить стартовые метки.
     */
    fun reconfigure(context: Context) {
        DebugConfig.ensureInit(context)
        val enabled = DebugConfig.isEnabled
        synchronized(lock) {
            attached = false
            // При возврате в обычный режим не держим в памяти и последние отладочные строки.
            if (!enabled) recent.clear()
        }
        if (enabled) attach(context)
    }

    /** Собирает JSON-строку события; время форматируется потокобезопасным DateTimeFormatter. */
    private fun makeJson(name: String, fields: Map<String, Any?>): String {
        val now = System.currentTimeMillis()
        val text = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).format(timeFormat)
        return JSONObject().apply {
            put("ts", now)
            put("time", text)
            put("event", name)
            for ((key, value) in fields) put(key, value ?: JSONObject.NULL)
        }.toString()
    }

    /** Записывает событие в память и отправляет на бэкенд (асинхронно, без файлов на телефоне). */
    fun event(name: String, fields: Map<String, Any?> = emptyMap()): String? {
        val snapshot = DebugConfig.snapshot()
        if (!snapshot.enabled) return null
        val json = makeJson(name, fields)
        synchronized(lock) {
            recent.addLast(json)
            while (recent.size > MAX_LINES_IN_MEMORY) recent.removeFirst()
        }
        Log.d(TAG, json)
        sendToVps(snapshot, json)
        return json
    }

    /**
     * Записывает событие в память и отправляет его синхронно (для критичных ранних меток:
     * старт провайдера, падение). Таймаут короткий, чтобы не задерживать запуск.
     */
    fun eventSync(name: String, fields: Map<String, Any?> = emptyMap()): Boolean {
        val snapshot = DebugConfig.snapshot()
        if (!snapshot.enabled) return false
        val json = makeJson(name, fields)
        synchronized(lock) {
            recent.addLast(json)
            while (recent.size > MAX_LINES_IN_MEMORY) recent.removeFirst()
        }
        Log.d(TAG, json)
        return postSync(snapshot, "/probe", json, JSON_MEDIA)
    }

    /** Синхронно отправляет отчёт о падении на `/crash`. */
    fun sendCrashSync(report: String): Boolean {
        val snapshot = DebugConfig.snapshot()
        if (!snapshot.enabled) return false
        return postSync(snapshot, "/crash", report, TEXT_MEDIA)
    }

    /** Последние строки зондов из памяти (для удалённого dump через мост). */
    fun dumpRecent(limit: Int = 200): List<String> =
        synchronized(lock) { recent.toList().takeLast(limit) }

    /** Адрес бэкенда по пути или пусто, если режим выключен либо адрес/токен не заданы. */
    private fun urlFor(snapshot: DebugConfig.Snapshot, path: String): String {
        if (!snapshot.active) return ""
        return snapshot.backendRoot + path
    }

    private fun postSync(
        snapshot: DebugConfig.Snapshot,
        path: String,
        body: String,
        media: okhttp3.MediaType,
    ): Boolean {
        val url = urlFor(snapshot, path)
        if (url.isEmpty()) return false
        return runCatching {
            val request = Request.Builder()
                .url(url)
                .header("X-Hrwd-Token", snapshot.token)
                .post(body.toRequestBody(media))
                .build()
            // Сетевой вызов нельзя делать в главном потоке (NetworkOnMainThreadException),
            // поэтому выполняем его в отдельном потоке и коротко ждём завершения.
            var ok = false
            val worker = Thread({
                ok = runCatching {
                    syncClient.newCall(request).execute().use { it.isSuccessful }
                }.getOrDefault(false)
            }, "hrwd-probe-sync")
            worker.start()
            worker.join(1800)
            ok
        }.getOrDefault(false)
    }

    /** Очищает буфер зондов в памяти (файлов на телефоне нет). */
    fun clear() {
        synchronized(lock) { recent.clear() }
    }

    /** Асинхронно отправляет строку на бэкенд, если режим активен и адрес/токен заданы. */
    private fun sendToVps(snapshot: DebugConfig.Snapshot, line: String) {
        val url = urlFor(snapshot, "/probe")
        if (url.isEmpty()) return
        runCatching {
            val request = Request.Builder()
                .url(url)
                .header("X-Hrwd-Token", snapshot.token)
                .post(line.toRequestBody(JSON_MEDIA))
                .build()
            httpClient.newCall(request).enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    // Бэкенд недоступен (Tailscale выключен) — событие остаётся в памяти.
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    response.close()
                }
            })
        }
    }
}

package ru.pront.routercontrol.debug

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import ru.pront.routercontrol.BuildConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Отладочные зонды (только debug-сборка).
 *
 * Зачем нужны:
 * - на реальных телефонах нет стабильного adb; зонды позволяют увидеть, что происходит
 *   в приложении, по файлу или по сети;
 * - каждое событие пишется одной JSON-строкой (JSONL) в `Android/data/.../files/probes/probe.log`;
 * - если при сборке задан `PROBE_ENDPOINT` (VPS по Tailscale), строка дублируется HTTP POST-ом;
 * - файл можно отправить вручную кнопкой «Экспорт зондов» через системное «Поделиться».
 *
 * В release-сборке все методы — no-op: секреты и диагностика не утекают в продакшен.
 * В зонды никогда не попадают логины, пароли, cookie и тела запросов.
 */
object ProbeLogger {
    private const val TAG = "HRWD-Probe"
    private const val FILE_NAME = "probe.log"
    private const val MAX_FILE_BYTES = 1_000_000L
    private const val MAX_LINES_IN_MEMORY = 2_000
    /** Формат человекочитаемого времени в каждой строке зонда. */
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)

    /** Защищает буфер и файл от одновременной записи из разных потоков. */
    private val lock = Any()

    /** Application-контекст для пути к файлу; null, пока `attach` не вызван. */
    private var appContext: Context? = null

    /** HTTP-клиент для отправки строк на VPS; создаётся один раз в `attach`. */
    private var httpClient: OkHttpClient? = null

    /** Последние строки в памяти (для быстрого просмотра/отладки без чтения файла). */
    private val recent = ArrayDeque<String>()

    /** Включает зонды; вызывается один раз из `App.onCreate`. В release ничего не делает. */
    fun attach(context: Context) {
        if (!BuildConfig.DEBUG) return
        synchronized(lock) {
            if (appContext != null) return
            appContext = context.applicationContext
            httpClient = OkHttpClient.Builder()
                .connectTimeout(2, TimeUnit.SECONDS)
                .writeTimeout(2, TimeUnit.SECONDS)
                .readTimeout(2, TimeUnit.SECONDS)
                .build()
        }
        event("app_start", mapOf("version" to BuildConfig.VERSION_NAME))
    }

    /**
     * Записывает событие: имя + произвольные поля.
     * Поля не должны содержать секреты — это ответственность вызывающего кода.
     */
    fun event(name: String, fields: Map<String, Any?> = emptyMap()) {
        if (!BuildConfig.DEBUG) return
        val now = System.currentTimeMillis()
        val json = JSONObject().apply {
            put("ts", now)
            put("time", timeFormat.format(Date(now)))
            put("event", name)
            for ((key, value) in fields) put(key, value ?: JSONObject.NULL)
        }.toString()

        synchronized(lock) {
            recent.addLast(json)
            while (recent.size > MAX_LINES_IN_MEMORY) recent.removeFirst()
            val ctx = appContext ?: return
            runCatching { appendToFile(ctx, json) }
            Log.d(TAG, json)
            sendToVps(json)
        }
    }

    /** Файл зондов (может ещё не существовать). */
    fun probeFile(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "probes/$FILE_NAME")

    /** Возвращает содержимое файла зондов или пустую строку. */
    fun readFile(context: Context): String =
        runCatching { probeFile(context).takeIf { it.exists() }?.readText().orEmpty() }.getOrDefault("")

    /** Очищает файл зондов (перед новым сценарием проверки). */
    fun clear(context: Context) {
        synchronized(lock) {
            recent.clear()
            runCatching { probeFile(context).delete() }
        }
    }

    /**
     * Открывает системный диалог «Поделиться» для файла зондов.
     * Нужен, когда Tailscale/интернет недоступны и файл надо забрать вручную.
     */
    fun share(context: Context) {
        if (!BuildConfig.DEBUG) return
        val file = probeFile(context)
        if (!file.exists()) {
            file.parentFile?.mkdirs()
            file.writeText("")
        }
        val uri: Uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.probes",
            file,
        )
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "HomeRouterWatchDog probes")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Отправить зонды"))
    }

    /** Дописывает JSON-строку в файл; при превышении лимита файл пересоздаётся. */
    private fun appendToFile(context: Context, line: String) {
        val file = probeFile(context)
        file.parentFile?.mkdirs()
        if (file.exists() && file.length() > MAX_FILE_BYTES) {
            file.writeText("")
        }
        file.appendText(line + "\n")
    }

    /** Асинхронно отправляет строку на VPS, если адрес задан при сборке. */
    private fun sendToVps(line: String) {
        val endpoint = BuildConfig.PROBE_ENDPOINT
        if (endpoint.isBlank()) return
        val client = httpClient ?: return
        runCatching {
            val request = Request.Builder()
                .url(endpoint)
                .post(line.toRequestBody("application/x-ndjson".toMediaType()))
                .build()
            client.newCall(request).enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    // VPS может быть недоступен (Tailscale выключен) — зонд остаётся в файле.
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    response.close()
                }
            })
        }
    }
}

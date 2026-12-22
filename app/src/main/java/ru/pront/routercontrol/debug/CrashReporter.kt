package ru.pront.routercontrol.debug

import android.content.Context
import android.os.Build
import ru.pront.routercontrol.BuildConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Перехват необработанных исключений в debug-сборке.
 *
 * Отчёт синхронно отправляется на отладочный бэкенд `/crash` (реальный времени, без локальных
 * файлов на телефоне); бэкенд хранит отчёты с ротацией до 1000 записей. В release — no-op.
 */
object CrashReporter {
    /** Последняя ошибка инициализации (для диагностики через мост), если была перехвачена без падения. */
    @Volatile
    var lastInitError: String? = null
        private set

    private var installed = false

    /** Устанавливает обработчик; вызывается максимально рано (ContentProvider + App.onCreate). */
    fun install(context: Context) {
        if (!BuildConfig.DEBUG) return
        synchronized(this) {
            if (installed) return
            installed = true
        }
        val app = runCatching { context.applicationContext }.getOrNull() ?: context
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { writeCrashReport(app, thread.name, error) }
            // Передаём управление системному обработчику, чтобы Android показал обычный диалог.
            previous?.uncaughtException(thread, error)
        }
    }

    /** Фиксирует перехваченную ошибку инициализации, не роняя процесс. */
    fun record(stage: String, error: Throwable) {
        if (!BuildConfig.DEBUG) return
        val text = "$stage: ${error.javaClass.name}: ${error.message}\n${error.stackTraceToString()}"
        lastInitError = text
        ProbeLogger.event("error", mapOf("stage" to stage, "error" to error.javaClass.name, "message" to error.message))
    }

    /** Синхронно отправляет отчёт о падении на бэкенд (успеть до смерти процесса). */
    fun writeCrashReport(context: Context, threadName: String, error: Throwable) {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT).format(Date())
        val report = buildString {
            appendLine("time=$time")
            appendLine("version=${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("sdk=${Build.VERSION.SDK_INT}")
            appendLine("device=${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("thread=$threadName")
            appendLine(error.stackTraceToString())
            if (lastInitError != null) {
                appendLine("---init_error---")
                appendLine(lastInitError)
            }
            appendLine("---probe---")
            append(ProbeLogger.dumpRecent(200).joinToString("\n"))
        }
        runCatching { ProbeLogger.sendCrashSync(report) }
    }
}

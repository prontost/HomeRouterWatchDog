package ru.pront.routercontrol.debug

import android.content.Context
import android.os.Build
import ru.pront.routercontrol.BuildConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Перехват необработанных исключений при включённом отладочном режиме владельца.
 *
 * Отчёт синхронно отправляется на настроенный в приложении бэкенд `/crash` (реальное время,
 * без локальных файлов на телефоне); бэкенд хранит отчёты с ротацией до 1000 записей.
 * При выключенном режиме обработчик лишь передаёт исключение системному обработчику.
 */
object CrashReporter {
    /** Последняя ошибка инициализации (для диагностики через мост), если была перехвачена без падения. */
    @Volatile
    var lastInitError: String? = null
        private set

    /** Установлен ли обработчик в этом процессе. */
    @Volatile
    private var installed = false

    /** Наш обработчик и предыдущий системный — чтобы вернуть последний при выходе из отладки. */
    private var handler: Thread.UncaughtExceptionHandler? = null
    private var previousHandler: Thread.UncaughtExceptionHandler? = null

    /** Устанавливает обработчик; вызывается максимально рано, только если режим включён. */
    fun install(context: Context) {
        runCatching { DebugConfig.ensureInit(context) }
        if (!DebugConfig.isEnabled) return
        val app = runCatching { context.applicationContext }.getOrNull() ?: context
        synchronized(this) {
            if (installed) return
            installed = true
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            previousHandler = previous
            val wrapper = Thread.UncaughtExceptionHandler { thread, error ->
                // Режим мог быть выключен уже после установки обработчика — тогда ничего не шлём.
                if (DebugConfig.isEnabled) {
                    runCatching { writeCrashReport(app, thread.name, error) }
                }
                // Передаём управление системному обработчику, чтобы Android показал обычный диалог.
                previous?.uncaughtException(thread, error)
            }
            handler = wrapper
            Thread.setDefaultUncaughtExceptionHandler(wrapper)
        }
    }

    /** Возвращает обычный системный обработчик падений при выходе из отладочного режима. */
    fun uninstall() {
        synchronized(this) {
            if (!installed) return
            installed = false
            val wrapper = handler
            val previous = previousHandler
            handler = null
            previousHandler = null
            // Снимаем только свой обработчик: чужой, поставленный позже, не трогаем.
            if (wrapper != null && Thread.getDefaultUncaughtExceptionHandler() === wrapper) {
                Thread.setDefaultUncaughtExceptionHandler(previous)
            }
        }
    }

    /** Фиксирует перехваченную ошибку инициализации, не роняя процесс. */
    fun record(stage: String, error: Throwable) {
        if (!DebugConfig.isEnabled) return
        val text = "$stage: ${error.javaClass.name}: ${error.message}\n${error.stackTraceToString()}"
        lastInitError = text
        ProbeLogger.event("error", mapOf("stage" to stage, "error" to error.javaClass.name, "message" to error.message))
    }

    /** Синхронно отправляет отчёт о падении на бэкенд (успеть до смерти процесса). */
    fun writeCrashReport(context: Context, threadName: String, error: Throwable) {
        DebugConfig.ensureInit(context)
        if (!DebugConfig.isEnabled) return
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

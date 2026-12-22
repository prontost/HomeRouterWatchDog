package ru.pront.routercontrol

import android.content.Context
import android.content.DialogInterface
import android.os.Build
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import ru.pront.routercontrol.databinding.ActivityMainBinding
import ru.pront.routercontrol.databinding.ActivitySettingsBinding
import ru.pront.routercontrol.databinding.DialogDebugConfigBinding
import ru.pront.routercontrol.debug.CrashReporter
import ru.pront.routercontrol.debug.DebugBridge
import ru.pront.routercontrol.debug.DebugConfig
import ru.pront.routercontrol.debug.DebugSimulation
import ru.pront.routercontrol.debug.EarlyDiag
import ru.pront.routercontrol.debug.ProbeLogger

/**
 * Debug-вариант хуков диагностики (только `src/debug`): скрытые настройки, панель
 * симуляции/выхода и ранняя инициализация зондов. В release-сборке этот файл не участвует.
 */
object DiagHooks {
    /** Счётчик нажатий по заголовку настроек для скрытого доступа владельца. */
    private var secretTapCount = 0

    /** Момент первого нажатия текущей серии (elapsedRealtime), чтобы жест не срабатывал случайно. */
    private var secretTapWindowStart = 0L

    /** Отладочная симуляция сценариев (создаётся один раз на процесс). */
    private val simulation = DebugSimulation()

    /** Самый ранний этап: читаем runtime-флаг, ставим перехват падений и зонды. */
    fun onAttachBaseContext(app: App) {
        runCatching { DebugConfig.ensureInit(app) }
        EarlyDiag.append(app, "attachBaseContext_start")
        runCatching { CrashReporter.install(app) }
        runCatching { ProbeLogger.attach(app) }
        val httpOk = runCatching { ProbeLogger.eventSync("attach_base") }.getOrDefault(false)
        EarlyDiag.append(app, "attachBaseContext_done", "http=$httpOk")
    }

    /** Инициализация процесса: зонды, обработчик падений и запуск debug-моста. */
    fun onAppCreate(app: App) {
        runCatching { DebugConfig.ensureInit(app) }
        EarlyDiag.append(app, "app_onCreate_start")
        runCatching { CrashReporter.install(app) }
        ProbeLogger.attach(app)
        ProbeLogger.event("app_oncreate_start", mapOf("sdk" to Build.VERSION.SDK_INT))
        runCatching { DebugBridge.start(app) }
    }

    /** Отправляет сверхраннюю метку, если отладочный режим включён. */
    fun early(context: Context, tag: String, fields: String = "") {
        EarlyDiag.append(context, tag, fields)
    }

    /** Отправляет событие зондов, если отладочный режим включён. */
    fun event(name: String, fields: Map<String, Any?> = emptyMap()) {
        ProbeLogger.event(name, fields)
    }

    /** Фиксирует перехваченную ошибку, не роняя процесс (только при включённой отладке). */
    fun recordError(context: Context, stage: String, error: Throwable) {
        runCatching { DebugConfig.ensureInit(context) }
        CrashReporter.record(stage, error)
    }

    // ------------------------------------------------------------- main screen

    /** Добавляет на главный экран отладочную панель и подключает её кнопки. */
    fun onMainCreate(activity: MainActivity, binding: ActivityMainBinding) {
        val panel = LayoutInflater.from(activity)
            .inflate(R.layout.view_debug_panel, binding.mainContent, false)
        // Панель ставим перед нижней подписью с адресом роутера.
        val insertIndex = (binding.mainContent.childCount - 1).coerceAtLeast(0)
        binding.mainContent.addView(panel, insertIndex)
        panel.findViewById<View>(R.id.btnSimulate).setOnClickListener {
            if (DebugConfig.isEnabled) {
                runSimulation(activity)
            } else {
                renderDebugPanel(binding)
            }
        }
        panel.findViewById<View>(R.id.btnExitDebugMode).setOnClickListener {
            exitDebugMode(activity, binding)
        }
        renderDebugPanel(binding)
    }

    /** При возврате на экран перепроверяет видимость отладочной панели. */
    fun onMainResume(activity: MainActivity, binding: ActivityMainBinding) {
        renderDebugPanel(binding)
    }

    /** Показывает/скрывает отладочную панель по runtime-флагу секретного режима владельца. */
    private fun renderDebugPanel(binding: ActivityMainBinding) {
        val enabled = DebugConfig.isEnabled
        binding.root.findViewById<View>(R.id.debugPanel)?.visibility =
            if (enabled) View.VISIBLE else View.GONE
    }

    /** Запускает отладочную симуляцию сценариев и показывает сводку в журнале/тосте. */
    private fun runSimulation(activity: MainActivity) {
        Toast.makeText(activity, "Симуляция запущена…", Toast.LENGTH_SHORT).show()
        activity.lifecycleScope.launch {
            val summary = simulation.runAll()
            Toast.makeText(activity, summary.take(400), Toast.LENGTH_LONG).show()
        }
    }

    /** Выключает отладочный режим, останавливает мост/зонды/перехват падений и скрывает панель. */
    private fun exitDebugMode(activity: MainActivity, binding: ActivityMainBinding) {
        val app = activity.applicationContext
        DebugConfig.clear(app)
        DebugBridge.stop()
        ProbeLogger.reconfigure(app)
        CrashReporter.uninstall()
        renderDebugPanel(binding)
        Toast.makeText(activity, "Обычный режим включён", Toast.LENGTH_SHORT).show()
    }

    // ------------------------------------------------------------- settings

    /** Подключает скрытый жест владельца на экране настроек (7 нажатий по заголовку). */
    fun onSettingsCreate(activity: SettingsActivity, binding: ActivitySettingsBinding) {
        binding.tvSettingsTitle.setOnClickListener { onSecretTitleTap(activity) }
    }

    /**
     * Считает нажатия по заголовку настроек. Семь нажатий за 5 секунд — секретный жест
     * владельца; открывает служебный диалог отладочного режима.
     */
    private fun onSecretTitleTap(activity: SettingsActivity) {
        val now = SystemClock.elapsedRealtime()
        if (secretTapCount == 0 || now - secretTapWindowStart > SECRET_TAP_WINDOW_MS) {
            secretTapWindowStart = now
            secretTapCount = 0
        }
        secretTapCount++
        if (secretTapCount >= SECRET_TAPS_REQUIRED) {
            secretTapCount = 0
            showDebugConfigDialog(activity)
        }
    }

    /**
     * Служебный диалог владельца: переключатель режима, адрес и токен бэкенда.
     * Значения по умолчанию уже подставлены из сборки; после сохранения настройки
     * применяются к работающему процессу без перезапуска.
     */
    private fun showDebugConfigDialog(activity: SettingsActivity) {
        val snapshot = DebugConfig.snapshot()
        val dialogBinding = DialogDebugConfigBinding.inflate(activity.layoutInflater)
        dialogBinding.switchDebugEnabled.isChecked = snapshot.enabled
        dialogBinding.etDebugEndpoint.setText(snapshot.backendRoot)
        dialogBinding.etDebugToken.setText(snapshot.token)
        dialogBinding.tvDebugInfo.text =
            "Версия ${BuildConfig.VERSION_NAME}. Адрес и токен по умолчанию уже подставлены; " +
                "пользовательские значения токена шифруются Android Keystore; локальных " +
                "отладочных файлов на телефоне нет."

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle("Отладочный режим")
            .setView(dialogBinding.root)
            .setPositiveButton("Сохранить", null)
            .setNegativeButton("Отмена", null)
            .setNeutralButton("Стереть", null)
            .create()

        // Явная кнопка возврата: выключает отладку, стирает адрес/токен и останавливает мост/зонды.
        dialogBinding.btnExitDebugMode.setOnClickListener {
            DebugConfig.clear(activity.applicationContext)
            applyDebugConfigChange(activity, enabled = false)
            Toast.makeText(activity, "Обычный режим включён: отладка остановлена", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }

        dialog.setOnShowListener {
            // «Сохранить»: валидируем поля, пишем конфигурацию и применяем её вживую.
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val enabled = dialogBinding.switchDebugEnabled.isChecked
                val endpoint = dialogBinding.etDebugEndpoint.text?.toString().orEmpty()
                val token = dialogBinding.etDebugToken.text?.toString().orEmpty()
                dialogBinding.tilDebugEndpoint.error = null
                dialogBinding.tilDebugToken.error = null

                val error = DebugConfig.validate(enabled, endpoint, token)
                if (error != null) {
                    when {
                        error.contains("адрес", ignoreCase = true) ->
                            dialogBinding.tilDebugEndpoint.error = error
                        error.contains("токен", ignoreCase = true) ->
                            dialogBinding.tilDebugToken.error = error
                        else -> Toast.makeText(activity, error, Toast.LENGTH_LONG).show()
                    }
                    return@setOnClickListener
                }
                if (!DebugConfig.save(activity.applicationContext, enabled, endpoint, token)) {
                    Toast.makeText(
                        activity,
                        "Не удалось зашифровать токен в Android Keystore — настройки не сохранены",
                        Toast.LENGTH_LONG,
                    ).show()
                    return@setOnClickListener
                }
                applyDebugConfigChange(activity, enabled)
                Toast.makeText(
                    activity,
                    if (enabled) "Отладочный режим включён" else "Отладочный режим выключен",
                    Toast.LENGTH_SHORT,
                ).show()
                dialog.dismiss()
            }

            // «Стереть»: полностью удаляем адрес/токен и выключаем режим.
            dialog.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
                DebugConfig.clear(activity.applicationContext)
                applyDebugConfigChange(activity, enabled = false)
                Toast.makeText(activity, "Настройки отладки стёрты", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    /** Применяет изменение отладочного режима к текущему процессу без перезапуска. */
    private fun applyDebugConfigChange(activity: SettingsActivity, enabled: Boolean) {
        val app = activity.applicationContext
        if (enabled) {
            CrashReporter.install(app)
            ProbeLogger.reconfigure(app)
            DebugBridge.start(app)
        } else {
            DebugBridge.stop()
            ProbeLogger.reconfigure(app)
            CrashReporter.uninstall()
        }
    }

    private const val SECRET_TAPS_REQUIRED = 7
    private const val SECRET_TAP_WINDOW_MS = 5_000L
}

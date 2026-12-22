package ru.pront.routercontrol

import android.Manifest
import android.app.TimePickerDialog
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.launch
import ru.pront.routercontrol.databinding.ActivityMainBinding
import ru.pront.routercontrol.debug.CrashReporter
import ru.pront.routercontrol.debug.DebugBridge
import ru.pront.routercontrol.debug.DebugConfig
import ru.pront.routercontrol.debug.EarlyDiag
import ru.pront.routercontrol.debug.ProbeLogger
import ru.pront.routercontrol.log.OperationLog
import ru.pront.routercontrol.schedule.RepeatMode
import ru.pront.routercontrol.schedule.ScheduleAction
import ru.pront.routercontrol.schedule.ScheduleManager
import ru.pront.routercontrol.schedule.ScheduleOperation
import ru.pront.routercontrol.schedule.ScheduleTime
import java.time.ZoneId

/**
 * Главный экран приложения.
 *
 * Отвечает только за отображение состояния из [MainViewModel] и запуск действий:
 * подтверждение ручных операций, добавление/удаление расписания, очистка журнала,
 * переход в настройки и отладочные кнопки (только при включённом отладочном режиме владельца).
 * Вся бизнес-логика находится в координаторе и репозиториях.
 */
class MainActivity : AppCompatActivity() {
    /** Привязка к XML-разметке главного экрана (ViewBinding). */
    private lateinit var binding: ActivityMainBinding

    /** ViewModel хранит состояние экрана и переживает поворот/пересоздание Activity. */
    private val viewModel: MainViewModel by viewModels()

    /** Доступ к общему контейнеру приложения (репозитории, планировщик, симуляция). */
    private val container get() = (application as App).container

    /** Число строк журнала на прошлом кадре — чтобы прокручивать список только при изменении. */
    private var lastLogCount = -1

    /** Запрос разрешения на уведомления (Android 13+); результат обрабатывается системой. */
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    /** Создаёт экран, подключает кнопки и начинает наблюдать за состоянием ViewModel. */
    override fun onCreate(savedInstanceState: Bundle?) {
        EarlyDiag.append(this, "main_onCreate_start")
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Навигация и основные кнопки: настройки, обновление статуса, очистка журнала.
        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.btnRefresh.setOnClickListener { viewModel.refreshStatus() }
        binding.btnClearLog.setOnClickListener {
            // Очищаем журнал активного профиля; id берём из состояния ViewModel.
            OperationLog.clear(viewModel.uiState.value.profile?.id ?: 0L)
        }
        // Ручные действия и расписание: оба пути ведут в OperationService → OperationCoordinator.
        binding.btnEnable.setOnClickListener { confirmAndStart(enable = true) }
        binding.btnDisable.setOnClickListener { confirmAndStart(enable = false) }
        binding.btnAddSchedule.setOnClickListener { showAddScheduleDialog() }
        binding.btnSchedulePermissions.setOnClickListener { openSchedulePermissionSettings() }

        // Отладочная панель видна только при включённом секретном режиме владельца.
        renderDebugPanel()

        EarlyDiag.append(this, "main_onCreate_done")
        // Подписка на состояние ViewModel: перерисовываем экран только пока Activity видима.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { render(it) }
            }
        }
    }

    /**
     * При возврате на экран перепроверяем расписание (оно могло измениться в настройках)
     * и фактический статус роутера: старые данные после паузы могут быть неверны.
     */
    override fun onResume() {
        super.onResume()
        // Возвращаясь из настроек, перечитываем видимость отладочной панели (режим могли включить).
        renderDebugPanel()
        lifecycleScope.launch {
            runCatching { container.scheduleManager.ensureInitialized() }
            renderSchedule()
        }
        viewModel.refreshStatus()
    }

    /** Показывает/скрывает отладочную панель по runtime-флагу секретного режима владельца. */
    private fun renderDebugPanel() {
        val enabled = DebugConfig.isEnabled
        binding.debugPanel.visibility = if (enabled) View.VISIBLE else View.GONE
        binding.btnSimulate.setOnClickListener {
            if (DebugConfig.isEnabled) runSimulation() else renderDebugPanel()
        }
        // Явный возврат из отладочного режима в обычный: панель видна только пока режим включён.
        binding.btnExitDebugMode.setOnClickListener { exitDebugMode() }
    }

    /** Выключает отладочный режим, останавливает мост/зонды/перехват падений и скрывает панель. */
    private fun exitDebugMode() {
        val app = applicationContext
        DebugConfig.clear(app)
        DebugBridge.stop()
        ProbeLogger.reconfigure(app)
        CrashReporter.uninstall()
        renderDebugPanel()
        Toast.makeText(this, "Обычный режим включён", Toast.LENGTH_SHORT).show()
    }

    // ------------------------------------------------------------- main screen

    /** Диалог подтверждения перед ручным действием (защита от случайного отключения). */
    private fun confirmAndStart(enable: Boolean) {
        if (!viewModel.hasCredentials()) {
            Toast.makeText(this, "Сначала укажите логин и пароль в настройках", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, SettingsActivity::class.java))
            return
        }

        // Текст подтверждения честно предупреждает, что роутер перезагрузится и интернет
        // пропадёт на 1–2 минуты (особенно важно для «Выключить»).
        val title = if (enable) "Включить интернет?" else "Выключить интернет?"
        val message = if (enable) {
            "Приложение войдёт в роутер, сохранит автоматический режим (DHCP), перезагрузит роутер " +
                "и дождётся появления интернета. Это может занять около 1–2 минут."
        } else {
            "Приложение войдёт в роутер, сохранит статический режим без интернета, перезагрузит роутер " +
                "и проверит отключение. Wi-Fi и веб-интерфейс роутера останутся доступны, " +
                "интернет пропадёт примерно на 1–2 минуты."
        }

        // «Отмена» ничего не запускает; «Продолжить» передаёт действие во ViewModel/службу.
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Продолжить") { _, _ -> viewModel.startOperation(enable) }
            .show()
    }

    /** Отрисовывает состояние главного экрана: статус, прогресс, итог, журнал. */
    private fun render(state: MainUiState) {
        // Определяем, идёт ли сейчас действие (ручное или плановое), чтобы выбрать
        // отображение статуса «уточняется» и запретить параллельную проверку статуса.
        val manualOperation = state.operation
        val scheduledOperation = state.scheduledRunning
        val busy = manualOperation != null || scheduledOperation != null

        // Не даём экрану погаснуть, пока идёт операция.
        if (busy) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        // Кнопки действий остаются активными и во время операции: новое действие заменит старое.
        binding.btnEnable.isEnabled = true
        binding.btnDisable.isEnabled = true
        binding.btnEnable.alpha = 1f
        binding.btnDisable.alpha = 1f
        binding.btnRefresh.isEnabled = !busy && !state.statusChecking
        binding.btnRefresh.text = if (state.statusChecking) "Проверка…" else "Обновить"

        // Лампа и состояние. Старый статус не показываем, если сейчас его нельзя подтвердить.
        // Главный блок «лампа + статус»: показываем только то, что подтверждено сейчас.
        val status = state.status
        when {
            manualOperation != null -> {
                setLamp(R.color.amber)
                binding.tvStatusTitle.text = "Статус уточняется…"
                binding.tvStatusDetail.text =
                    "Идёт операция: ${if (manualOperation.isEnable) "включение" else "выключение"} интернета"
            }
            scheduledOperation != null -> {
                setLamp(R.color.amber)
                binding.tvStatusTitle.text = "Статус уточняется…"
                binding.tvStatusDetail.text =
                    "Идёт действие по расписанию: ${if (scheduledOperation) "включение" else "выключение"} интернета"
            }
            status != null && status.isOnline -> {
                setLamp(R.color.green)
                binding.tvStatusTitle.text = "Интернет подключён"
                binding.tvStatusDetail.text =
                    "Режим: ${status.modeLabel} · IP: ${status.wanIp.ifEmpty { "—" }}"
            }
            status != null -> {
                setLamp(R.color.red)
                binding.tvStatusTitle.text = "Интернет отключён"
                binding.tvStatusDetail.text =
                    "Режим: ${status.modeLabel} · соединение с провайдером отсутствует"
            }
            state.statusChecking -> {
                setLamp(R.color.amber)
                binding.tvStatusTitle.text = "Проверка состояния…"
                binding.tvStatusDetail.text = "Запрос к роутеру ${state.profile?.baseUrl.orEmpty()}"
            }
            state.statusError != null -> {
                setLamp(R.color.gray)
                binding.tvStatusTitle.text = "Роутер недоступен"
                binding.tvStatusDetail.text = state.statusError
            }
            else -> {
                setLamp(R.color.gray)
                binding.tvStatusTitle.text = "Статус неизвестен"
                binding.tvStatusDetail.text = "Нажмите «Обновить», чтобы проверить состояние роутера"
            }
        }

        // Итог последней операции: цвет фона/текста зависит от успеха.
        val result = state.lastResult
        if (result == null) {
            binding.tvLastResult.visibility = View.GONE
        } else {
            binding.tvLastResult.visibility = View.VISIBLE
            binding.tvLastResult.text = result
            val resultColor = ContextCompat.getColor(
                this,
                if (state.lastResultOk) R.color.result_ok_text else R.color.result_err_text,
            )
            binding.tvLastResult.setTextColor(resultColor)
            val padding = (10 * resources.displayMetrics.density).toInt()
            binding.tvLastResult.setPadding(padding, padding, padding, padding)
            binding.tvLastResult.background = GradientDrawable().apply {
                cornerRadius = 10f * resources.displayMetrics.density
                setColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (state.lastResultOk) R.color.result_ok_bg else R.color.result_err_bg,
                    )
                )
            }
        }

        // Ход ручной операции: карточка прогресса с шагом и уточнением.
        if (manualOperation == null) {
            binding.cardProgress.visibility = View.GONE
        } else {
            binding.cardProgress.visibility = View.VISIBLE
            val mode = if (manualOperation.isEnable) "включение" else "выключение"
            binding.tvProgressStep.text =
                "Шаг ${manualOperation.step} из ${manualOperation.totalSteps} · $mode"
            binding.tvProgressDetail.text = if (manualOperation.detail.isBlank()) {
                manualOperation.title
            } else {
                "${manualOperation.title} — ${manualOperation.detail}"
            }
            binding.progressBar.max = manualOperation.totalSteps
            binding.progressBar.progress = manualOperation.step
        }

        // Журнал: обновляем текст только при изменении и прокручиваем вниз при новых строках.
        val logText = if (state.logs.isEmpty()) {
            "Пока пусто"
        } else {
            state.logs.joinToString("\n") { "${it.time}  ${it.text}" }
        }
        if (binding.tvLog.text.toString() != logText) {
            binding.tvLog.text = logText
        }
        if (state.logs.size != lastLogCount) {
            lastLogCount = state.logs.size
            binding.logScroll.post { binding.logScroll.fullScroll(View.FOCUS_DOWN) }
        }

        // Подпись внизу: имя активного профиля и адрес его роутера.
        val profile = state.profile
        binding.tvRouterInfo.text = if (profile != null) {
            "Роутер: ${profile.name} · ${profile.baseUrl}"
        } else {
            "Роутер не выбран"
        }
    }

    /** Красит индикатор-лампу в заданный цвет. */
    private fun setLamp(colorRes: Int) {
        ViewCompat.setBackgroundTintList(
            binding.lamp,
            ColorStateList.valueOf(ContextCompat.getColor(this, colorRes)),
        )
    }

    // -------------------------------------------------------------- schedule UI

    /** Перечитывает действия активного профиля из Room и перерисовывает список. */
    private suspend fun renderSchedule() {
        // Берём действия только активного профиля: у другого роутера своё расписание.
        val profileId = container.profiles.active()?.id ?: return
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val actions = container.schedules.forProfile(profileId)
        // Сортируем по ближайшему запуску; действия без будущего запуска — в конец.
        val ordered = actions
            .map { it to ScheduleTime.nextTrigger(now, it, zone) }
            .sortedWith(
                compareBy<Pair<ScheduleAction, Long?>> { it.second ?: Long.MAX_VALUE }
                    .thenBy { it.first.id }
            )

        binding.scheduleList.removeAllViews()
        binding.tvScheduleEmpty.visibility = if (actions.isEmpty()) View.VISIBLE else View.GONE

        // Каждая строка списка — отдельный View из item_schedule с кнопкой удаления.
        for ((action, next) in ordered) {
            val row = layoutInflater.inflate(R.layout.item_schedule, binding.scheduleList, false)
            row.findViewById<TextView>(R.id.tvScheduleMain).text = ScheduleTime.describeAction(action)
            val nextText = if (next != null) {
                "следующий запуск: ${ScheduleTime.formatNext(next, now, zone)}"
            } else {
                "следующий запуск не запланирован"
            }
            row.findViewById<TextView>(R.id.tvScheduleSub).text =
                "${ScheduleTime.describeRepeat(action)} · $nextText"
            row.findViewById<View>(R.id.btnDeleteSchedule).setOnClickListener {
                lifecycleScope.launch {
                    container.scheduleManager.remove(action.id)
                    renderSchedule()
                    Toast.makeText(this@MainActivity, "Действие удалено", Toast.LENGTH_SHORT).show()
                }
            }
            binding.scheduleList.addView(row)
        }
        renderSchedulePermissions()
    }

    /** Показывает подсказки про точные будильники и экономию батареи. */
    private fun renderSchedulePermissions() {
        // Приоритет подсказок: сначала точные будильники (Android 12+), затем экономия батареи.
        val exactOk = ScheduleManager.canScheduleExactAlarms(this)
        val batteryOk = ScheduleManager.isIgnoringBatteryOptimizations(this)
        when {
            !exactOk -> {
                binding.tvScheduleHint.visibility = View.VISIBLE
                binding.tvScheduleHint.text =
                    "Точные будильники не разрешены: Android может задержать запуск в 06:00 или 22:00."
                binding.btnSchedulePermissions.visibility = View.VISIBLE
                binding.btnSchedulePermissions.text = "Разрешить точный запуск"
            }
            !batteryOk -> {
                binding.tvScheduleHint.visibility = View.VISIBLE
                binding.tvScheduleHint.text =
                    "Экономия батареи может задерживать фоновые действия расписания."
                binding.btnSchedulePermissions.visibility = View.VISIBLE
                binding.btnSchedulePermissions.text = "Отключить экономию батареи"
            }
            else -> {
                binding.tvScheduleHint.visibility = View.GONE
                binding.btnSchedulePermissions.visibility = View.GONE
            }
        }
    }

    /** Открывает системные настройки точных будильников или оптимизации батареи. */
    private fun openSchedulePermissionSettings() {
        // Сначала пытаемся открыть точные настройки Android 12+; при отказе — общие настройки.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !ScheduleManager.canScheduleExactAlarms(this)
        ) {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                        Uri.parse("package:$packageName"),
                    )
                )
                return
            } catch (_: Exception) {
                openAppDetailsSettings()
                return
            }
        }
        if (!ScheduleManager.isIgnoringBatteryOptimizations(this)) {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName"),
                    )
                )
                return
            } catch (_: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    return
                } catch (_: Exception) {
                    openAppDetailsSettings()
                }
            }
        }
    }

    /** Открывает карточку приложения в системных настройках. */
    private fun openAppDetailsSettings() {
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName"),
                )
            )
        }
    }

    /** Запрашивает разрешение на уведомления (Android 13+) при добавлении расписания. */
    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /** Диалог добавления действия расписания (повторяет прежний UX без изменений). */
    private fun showAddScheduleDialog() {
        // Разметка диалога и ссылки на элементы управления.
        val view = layoutInflater.inflate(R.layout.dialog_schedule_action, null)
        val rgOperation = view.findViewById<RadioGroup>(R.id.rgOperation)
        val rowTime = view.findViewById<View>(R.id.rowScheduleTime)
        val tvTimeLabel = view.findViewById<TextView>(R.id.tvTimeLabel)
        val btnPickTime = view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnPickTime)
        val etRepeat = view.findViewById<MaterialAutoCompleteTextView>(R.id.etRepeat)
        val rowWeekdays = view.findViewById<View>(R.id.rowWeekdays)
        val cgDays = view.findViewById<com.google.android.material.chip.ChipGroup>(R.id.cgDays)
        val tilInterval = view.findViewById<TextInputLayout>(R.id.tilInterval)
        val etInterval = view.findViewById<TextInputEditText>(R.id.etInterval)

        // Локальное состояние диалога: время по умолчанию зависит от операции (06:00/22:00),
        // пока пользователь сам не изменил время.
        var hour = 6
        var minute = 0
        var timeTouched = false
        var repeatIndex = 0

        /** Обновляет кнопку выбора времени после изменения часа/минуты. */
        fun renderTime() {
            btnPickTime.text = ScheduleTime.formatTime(hour, minute)
        }

        /** Показывает только поля, относящиеся к выбранной периодичности. */
        fun updateFieldVisibility() {
            rowTime.visibility = View.VISIBLE
            rowWeekdays.visibility = if (repeatIndex == 1) View.VISIBLE else View.GONE
            tilInterval.visibility = if (repeatIndex == 2) View.VISIBLE else View.GONE
            tvTimeLabel.text = when (repeatIndex) {
                1 -> "Время действия"
                2 -> "Время отсчёта интервала"
                3 -> "Время разового запуска"
                else -> "Время действия"
            }
        }

        renderTime()

        // При смене операции меняем время по умолчанию, если пользователь его не трогал.
        rgOperation.setOnCheckedChangeListener { _, checkedId ->
            if (!timeTouched) {
                if (checkedId == R.id.rbDisable) {
                    hour = 22
                    minute = 0
                } else {
                    hour = 6
                    minute = 0
                }
                renderTime()
            }
        }

        // Системный диалог выбора времени; после выбора помечаем время как изменённое вручную.
        btnPickTime.setOnClickListener {
            TimePickerDialog(
                this,
                { _, pickedHour, pickedMinute ->
                    hour = pickedHour
                    minute = pickedMinute
                    timeTouched = true
                    renderTime()
                },
                hour,
                minute,
                true,
            ).show()
        }

        // Выпадающий список периодичности; позиция соответствует порядку RepeatMode в валидации.
        val repeatOptions = listOf("Ежедневно", "По дням недели", "Каждые N минут", "Один раз")
        etRepeat.setAdapter(
            ArrayAdapter(this, android.R.layout.simple_list_item_1, repeatOptions)
        )
        etRepeat.setText(repeatOptions[0], false)
        etRepeat.setOnClickListener { etRepeat.showDropDown() }
        etRepeat.setOnItemClickListener { _, _, position, _ ->
            repeatIndex = position
            updateFieldVisibility()
        }

        // Чипы дней недели: по умолчанию отмечены будни (Пн–Пт).
        val daySpecs = listOf(
            1 to "Пн", 2 to "Вт", 3 to "Ср", 4 to "Чт", 5 to "Пт", 6 to "Сб", 7 to "Вс"
        )
        val dayChips = ArrayList<Pair<Int, Chip>>()
        for ((day, label) in daySpecs) {
            val chip = Chip(this).apply {
                text = label
                isCheckable = true
                isChecked = day in 1..5
                textSize = 12f
            }
            cgDays.addView(chip)
            dayChips.add(day to chip)
        }

        updateFieldVisibility()

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Новое действие")
            .setView(view)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Добавить", null)
            .create()

        // Валидация выполняется по нажатию «Добавить», чтобы диалог не закрывался при ошибке.
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                tilInterval.error = null
                val operation = if (rgOperation.checkedRadioButtonId == R.id.rbDisable) {
                    ScheduleOperation.DISABLE
                } else {
                    ScheduleOperation.ENABLE
                }
                // Преобразуем выбранный пункт списка в режим повтора.
                val repeatMode = when (repeatIndex) {
                    0 -> RepeatMode.DAILY
                    1 -> RepeatMode.WEEKLY
                    2 -> RepeatMode.INTERVAL
                    else -> RepeatMode.ONCE
                }
                // Для WEEKLY нужен хотя бы один день; для INTERVAL — корректное число минут.
                var days = emptySet<Int>()
                if (repeatMode == RepeatMode.WEEKLY) {
                    days = dayChips.filter { it.second.isChecked }.map { it.first }.toSet()
                    if (days.isEmpty()) {
                        Toast.makeText(
                            this,
                            "Выберите хотя бы один день недели",
                            Toast.LENGTH_SHORT,
                        ).show()
                        return@setOnClickListener
                    }
                }
                var interval = 60
                if (repeatMode == RepeatMode.INTERVAL) {
                    val parsed = etInterval.text?.toString()?.trim()?.toIntOrNull()
                    if (parsed == null ||
                        parsed !in ScheduleTime.MIN_INTERVAL_MINUTES..ScheduleTime.MAX_INTERVAL_MINUTES
                    ) {
                        tilInterval.error =
                            "Введите от ${ScheduleTime.MIN_INTERVAL_MINUTES} до ${ScheduleTime.MAX_INTERVAL_MINUTES} минут"
                        return@setOnClickListener
                    }
                    interval = parsed
                }

                // Сохраняем действие в Room и ставим будильник через ScheduleManager.
                lifecycleScope.launch {
                    val profileId = container.profiles.active()?.id ?: return@launch
                    val created = container.scheduleManager.add(
                        profileId,
                        ScheduleAction(
                            operation = operation,
                            hour = hour,
                            minute = minute,
                            repeatMode = repeatMode,
                            daysOfWeek = days,
                            intervalMinutes = interval,
                        ),
                    )
                    renderSchedule()
                    dialog.dismiss()
                    Toast.makeText(
                        this@MainActivity,
                        "Добавлено: ${ScheduleTime.describeAction(created)}",
                        Toast.LENGTH_SHORT,
                    ).show()
                    maybeRequestNotificationPermission()
                }
            }
        }
        dialog.show()
    }

    // ------------------------------------------------------------- debug tools

    /** Запускает отладочную симуляцию сценариев и показывает сводку в журнале/тосте. */
    private fun runSimulation() {
        // Симуляция не трогает реальный роутер и выполняется в фоне; итог показываем тостом.
        Toast.makeText(this, "Симуляция запущена…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val summary = container.simulation.runAll()
            Toast.makeText(this@MainActivity, summary.take(400), Toast.LENGTH_LONG).show()
        }
    }
}

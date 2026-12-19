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
import ru.pront.routercontrol.data.AppSettings
import ru.pront.routercontrol.databinding.ActivityMainBinding
import ru.pront.routercontrol.log.OperationLog
import ru.pront.routercontrol.schedule.RepeatMode
import ru.pront.routercontrol.schedule.ScheduleAction
import ru.pront.routercontrol.schedule.ScheduleManager
import ru.pront.routercontrol.schedule.ScheduleOperation
import ru.pront.routercontrol.schedule.ScheduleStore
import ru.pront.routercontrol.schedule.ScheduleTime
import java.time.ZoneId

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private val viewModel: MainViewModel by viewModels()
    private var lastLogCount = -1

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.btnRefresh.setOnClickListener { viewModel.refreshStatus() }
        binding.btnClearLog.setOnClickListener { OperationLog.clear() }
        binding.btnEnable.setOnClickListener { confirmAndStart(enable = true) }
        binding.btnDisable.setOnClickListener { confirmAndStart(enable = false) }
        binding.btnAddSchedule.setOnClickListener { showAddScheduleDialog() }
        binding.btnSchedulePermissions.setOnClickListener { openSchedulePermissionSettings() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { render(it) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        runCatching { ScheduleManager.ensureInitialized(this) }
        renderSchedule()
        viewModel.refreshStatus()
    }

    // ------------------------------------------------------------- main screen

    private fun confirmAndStart(enable: Boolean) {
        if (viewModel.isBusy()) return
        if (!viewModel.hasCredentials()) {
            Toast.makeText(this, "Сначала укажите логин и пароль в настройках", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, SettingsActivity::class.java))
            return
        }

        val title = if (enable) "Включить интернет?" else "Выключить интернет?"
        val message = if (enable) {
            "Приложение войдёт в роутер, сохранит автоматический режим (DHCP), перезагрузит роутер " +
                "и дождётся появления интернета. Это может занять около 1–2 минут."
        } else {
            "Приложение войдёт в роутер, сохранит статический режим без интернета, перезагрузит роутер " +
                "и проверит отключение. Wi-Fi и веб-интерфейс роутера останутся доступны, " +
                "интернет пропадёт примерно на 1–2 минуты."
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Продолжить") { _, _ -> viewModel.startOperation(enable) }
            .show()
    }

    private fun render(state: MainUiState) {
        val manualOperation = state.operation
        val scheduledOperation = state.scheduledRunning
        val busy = manualOperation != null || scheduledOperation != null

        // Не даём экрану погаснуть, пока идёт операция (перезагрузка роутера занимает до 2 минут).
        if (busy) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        binding.btnEnable.isEnabled = !busy
        binding.btnDisable.isEnabled = !busy
        binding.btnEnable.alpha = if (busy) 0.45f else 1f
        binding.btnDisable.alpha = if (busy) 0.45f else 1f
        binding.btnRefresh.isEnabled = !busy && !state.statusChecking
        binding.btnRefresh.text = if (state.statusChecking) "Проверка…" else "Обновить"

        // Лампа и состояние. Старый статус никогда не показываем, если сейчас его нельзя подтвердить.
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
                binding.tvStatusDetail.text = "Запрос к роутеру ${AppSettings(this).config().baseUrl}"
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

        // Итог последней операции.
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

        // Ход ручной операции.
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

        // Журнал.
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

        binding.tvRouterInfo.text = "Роутер: ${AppSettings(this).config().baseUrl}"
    }

    private fun setLamp(colorRes: Int) {
        ViewCompat.setBackgroundTintList(
            binding.lamp,
            ColorStateList.valueOf(ContextCompat.getColor(this, colorRes)),
        )
    }

    // -------------------------------------------------------------- schedule UI

    private fun renderSchedule() {
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val actions = ScheduleStore(this).all()
        val ordered = actions
            .map { it to ScheduleTime.nextTrigger(now, it, zone) }
            .sortedWith(
                compareBy<Pair<ScheduleAction, Long?>> { it.second ?: Long.MAX_VALUE }
                    .thenBy { it.first.id }
            )

        binding.scheduleList.removeAllViews()
        binding.tvScheduleEmpty.visibility = if (actions.isEmpty()) View.VISIBLE else View.GONE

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
                ScheduleManager.remove(this, action.id)
                renderSchedule()
                Toast.makeText(this, "Действие удалено", Toast.LENGTH_SHORT).show()
            }
            binding.scheduleList.addView(row)
        }
        renderSchedulePermissions()
    }

    private fun renderSchedulePermissions() {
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

    private fun openSchedulePermissionSettings() {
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

    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun showAddScheduleDialog() {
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

        var hour = 6
        var minute = 0
        var timeTouched = false
        var repeatIndex = 0

        fun renderTime() {
            btnPickTime.text = ScheduleTime.formatTime(hour, minute)
        }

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

        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                tilInterval.error = null
                val operation = if (rgOperation.checkedRadioButtonId == R.id.rbDisable) {
                    ScheduleOperation.DISABLE
                } else {
                    ScheduleOperation.ENABLE
                }
                val repeatMode = when (repeatIndex) {
                    0 -> RepeatMode.DAILY
                    1 -> RepeatMode.WEEKLY
                    2 -> RepeatMode.INTERVAL
                    else -> RepeatMode.ONCE
                }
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

                val created = ScheduleManager.add(
                    this,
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
                    this,
                    "Добавлено: ${ScheduleTime.describeAction(created)}",
                    Toast.LENGTH_SHORT,
                ).show()
                maybeRequestNotificationPermission()
            }
        }
        dialog.show()
    }
}

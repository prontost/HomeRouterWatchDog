package ru.pront.routercontrol

import android.Manifest
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.widget.ArrayAdapter
import android.widget.ListPopupWindow
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import ru.pront.routercontrol.data.db.RouterProfile
import ru.pront.routercontrol.data.secrets.RouterCredentials
import ru.pront.routercontrol.databinding.ActivitySettingsBinding
import ru.pront.routercontrol.databinding.DialogDebugConfigBinding
import ru.pront.routercontrol.debug.CrashReporter
import ru.pront.routercontrol.debug.DebugBridge
import ru.pront.routercontrol.debug.DebugConfig
import ru.pront.routercontrol.debug.EarlyDiag
import ru.pront.routercontrol.debug.ProbeLogger
import ru.pront.routercontrol.wifi.WifiAutoConnect
import java.net.URI

/**
 * Экран настроек.
 *
 * Главное отличие от прежней версии: настройки принадлежат выбранному профилю роутера.
 * Сверху — выпадающий список карточек (сейчас в нём одна), ниже — поля этой карточки:
 * адрес, логин/пароль, SSID/пароль Wi-Fi, heartbeat, интервалы опроса и «пинка».
 * Общеприложенческим остаётся только выбор активного профиля (сохраняется в DataStore).
 *
 * Пароль роутера и пароль Wi-Fi при сохранении уходят в Keystore-хранилище и никогда
 * не пишутся в журнал/зонды. При сохранении Wi-Fi-сети обновляется системное предложение
 * автоподключения (`WifiAutoConnect.sync`).
 *
 * Скрытый жест владельца (7 нажатий по заголовку «Настройки» в течение 5 секунд) открывает
 * служебный диалог отладочного режима: включение, runtime-адрес и токен бэкенда. Это
 * позволяет перенести отладочный сервер на другой VPS и прописать новый адрес без пересборки.
 */
class SettingsActivity : AppCompatActivity() {
    /** Привязка к XML-разметке экрана настроек. */
    private lateinit var binding: ActivitySettingsBinding

    /** Общий контейнер приложения: профили, секреты, Wi-Fi-предложения. */
    private val container get() = (application as App).container

    /** Элементы выпадающего списка SSID: новые сети дописываются в конец, без пересортировки. */
    private val ssidItems = ArrayList<String>()

    /** Адаптер выпадающего списка SSID найденных сетей. */
    private val ssidAdapter: ArrayAdapter<String> by lazy {
        ArrayAdapter(this, android.R.layout.simple_list_item_1, ssidItems)
    }

    /** Собственный выпадающий список SSID: не закрывается и не прыгает при добавлении сетей. */
    private var ssidPopup: ListPopupWindow? = null

    /** Показывать ли список по мере поступления результатов текущего цикла поиска. */
    private var listOpenForScan = false

    /** Адаптер списка карточек роутеров. */
    private val profileAdapter: ArrayAdapter<String> by lazy {
        ArrayAdapter(this, android.R.layout.simple_list_item_1, ArrayList())
    }

    /** Активная задача поиска Wi-Fi сетей; отменяется при уходе с экрана. */
    private var scanJob: Job? = null

    /** Загруженные карточки роутеров — источник выпадающего списка. */
    private var profiles: List<RouterProfile> = emptyList()

    /** id карточки, поля которой сейчас редактируются. */
    private var selectedProfileId: Long = 0L

    /** Действие, которое нужно выполнить после выдачи разрешений Wi-Fi. */
    private enum class WifiPermissionAction { FILL_CURRENT, SCAN }

    /** Отложенное действие после системного запроса разрешений. */
    private var pendingWifiAction: WifiPermissionAction? = null

    /** Счётчик нажатий по заголовку для скрытого доступа к отладочному режиму владельца. */
    private var secretTapCount = 0

    /** Момент первого нажатия текущей серии (elapsedRealtime), чтобы жест не срабатывал случайно. */
    private var secretTapWindowStart = 0L

    /**
     * Запрос разрешений для чтения текущего SSID и сканирования сетей.
     * На Android 13+ запрашиваем NEARBY_WIFI_DEVICES вместе с геолокацией: первое нужно
     * для Wi-Fi API (SSID/предложения), второе — для startScan/getScanResults.
     */
    private val wifiPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val action = pendingWifiAction
        pendingWifiAction = null
        when (action) {
            WifiPermissionAction.FILL_CURRENT -> {
                if (hasSsidPermission()) {
                    fillCurrentSsid()
                } else {
                    updateScanStatus(
                        "Не выдано разрешение на доступ к Wi-Fi. Без него Android не показывает имя " +
                            "текущей сети — введите имя сети вручную."
                    )
                }
            }
            WifiPermissionAction.SCAN -> {
                if (hasScanPermissions()) {
                    startWifiScan()
                } else {
                    updateScanStatus(
                        "Не выданы разрешения на геолокацию и/или доступ к устройствам поблизости. " +
                            "Без них Android не показывает список Wi-Fi сетей — введите имя сети вручную."
                    )
                }
            }
            null -> Unit
        }
    }

    /** Создаёт экран настроек, настраивает выпадающие списки и загружает карточки. */
    override fun onCreate(savedInstanceState: Bundle?) {
        EarlyDiag.append(this, "settings_onCreate_start")
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ProbeLogger.event("settings_open", mapOf("sdk" to Build.VERSION.SDK_INT))

        // Список SSID открывается по нажатию на поле; наполняется только по кнопке обновления.
        binding.etWifiSsid.setOnClickListener { toggleSsidPopup() }
        binding.etProfile.setAdapter(profileAdapter)
        binding.etProfile.setOnClickListener { binding.etProfile.showDropDown() }
        // Выбор другой карточки переключает поля формы на её значения.
        binding.etProfile.setOnItemClickListener { _, _, position, _ ->
            profiles.getOrNull(position)?.let { selectProfile(it) }
        }

        // Скрытый жест владельца: 7 быстрых нажатий по заголовку открывают отладочные настройки.
        binding.tvSettingsTitle.setOnClickListener { onSecretTitleTap() }

        // Обновление списка сетей — только по кнопке со значком; сохранение — основное действие.
        binding.btnScanWifi.setOnClickListener {
            listOpenForScan = true
            requestWifiScan()
        }
        binding.btnSave.setOnClickListener { save() }

        loadProfiles()
    }

    /** Отменяет незавершённый поиск сетей и закрывает список, чтобы не держать окно после выхода. */
    override fun onDestroy() {
        scanJob?.cancel()
        ssidPopup?.dismiss()
        ssidPopup = null
        super.onDestroy()
    }

    /** Загружает карточки из Room и показывает поля активного профиля. */
    private fun loadProfiles() {
        // Room-запросы выполняем в корутине; результат заполняет адаптер и выбирает активную карточку.
        lifecycleScope.launch {
            profiles = container.database.profileDao().all()
            profileAdapter.clear()
            profileAdapter.addAll(profiles.map { it.name })
            profileAdapter.notifyDataSetChanged()
            val active = container.profiles.active() ?: profiles.firstOrNull()
            if (active != null) {
                selectProfile(active)
                autofillCurrentSsidIfEmpty(active)
            }
        }
    }

    /**
     * Подставляет SSID текущей Wi-Fi-сети, если в карточке он ещё не сохранён.
     * Пользователю остаётся только ввести пароль Wi-Fi — список сетей для этого не нужен.
     */
    private fun autofillCurrentSsidIfEmpty(profile: RouterProfile) {
        if (profile.wifiSsid.isNotBlank()) return
        if (!hasSsidPermission()) {
            updateScanStatus(
                "Имя Wi-Fi можно подставить автоматически — разрешите доступ к устройствам поблизости " +
                    "(или геолокации на старых Android)."
            )
            requestWifiPermissions(WifiPermissionAction.FILL_CURRENT)
            return
        }
        fillCurrentSsid()
    }

    /**
     * Читает SSID сети, к которой телефон подключён прямо сейчас, и вписывает его в поле.
     * Возвращает true, если имя удалось подставить.
     */
    @Suppress("DEPRECATION")
    private fun fillCurrentSsid(): Boolean {
        val wifiManager = getSystemService(WifiManager::class.java)
        val info = runCatching { wifiManager?.connectionInfo }.getOrNull()
        val raw = info?.ssid
        val ssid = raw?.trim('"')?.takeIf { it.isNotBlank() && !it.startsWith("<") }
        ProbeLogger.event(
            "settings_current_ssid",
            mapOf("ssid" to ssid, "permission" to hasSsidPermission()),
        )
        if (ssid == null) {
            updateScanStatus(
                "Не удалось определить текущую сеть Wi-Fi. Нажмите кнопку обновления рядом с полем, " +
                    "чтобы выбрать сеть из списка, или введите имя вручную."
            )
            return false
        }
        binding.etWifiSsid.setText(ssid)
        binding.tilWifiSsid.error = null
        updateScanStatus(
            "Подставлена текущая сеть «$ssid». Введите пароль Wi-Fi и сохраните настройки."
        )
        return true
    }

    /** Запускает системный запрос разрешений, запоминая, что делать после ответа. */
    private fun requestWifiPermissions(action: WifiPermissionAction) {
        pendingWifiAction = action
        val permissions = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions += Manifest.permission.NEARBY_WIFI_DEVICES
        }
        permissions += Manifest.permission.ACCESS_FINE_LOCATION
        permissions += Manifest.permission.ACCESS_COARSE_LOCATION
        wifiPermissionLauncher.launch(permissions.toTypedArray())
    }

    /** Заполняет поля выбранной карточкой и её секретами. */
    private fun selectProfile(profile: RouterProfile) {
        // Заполняем поля карточкой и расшифрованными секретами из Keystore.
        selectedProfileId = profile.id
        binding.etProfile.setText(profile.name, false)
        binding.etUrl.setText(profile.baseUrl)
        binding.etWifiSsid.setText(profile.wifiSsid)
        binding.etHeartbeat.setText(profile.heartbeatMinutes.toString())
        binding.etPoll.setText((profile.pollIntervalMs / 1000).coerceAtLeast(1).toString())
        binding.etNudge.setText(profile.wifiNudgeIntervalSec.toString())
        val credentials = container.profiles.credentials(profile.id)
        binding.etLogin.setText(credentials.username)
        binding.etPassword.setText(credentials.password)
        binding.etWifiPassword.setText(credentials.wifiPassword)
    }

    // ------------------------------------------------------ скрытый отладочный режим

    /**
     * Считает нажатия по заголовку настроек. Семь нажатий за 5 секунд — секретный жест
     * владельца; обычный пользователь не видит никаких кнопок отладки.
     */
    private fun onSecretTitleTap() {
        val now = SystemClock.elapsedRealtime()
        // Серия нажатий сбрасывается, если пауза между ними больше окна жеста.
        if (secretTapCount == 0 || now - secretTapWindowStart > SECRET_TAP_WINDOW_MS) {
            secretTapWindowStart = now
            secretTapCount = 0
        }
        secretTapCount++
        // При достижении порога открываем служебный диалог и сбрасываем счётчик.
        if (secretTapCount >= SECRET_TAPS_REQUIRED) {
            secretTapCount = 0
            showDebugConfigDialog()
        }
    }

    /**
     * Служебный диалог владельца: переключатель отладочного режима, адрес и токен бэкенда.
     * При сохранении настройки сразу применяются к работающему процессу (без пересборки):
     * включаются/выключаются зонды, перехват падений и debug-мост, а мост подхватывает
     * новый адрес/токен на следующей итерации.
     */
    private fun showDebugConfigDialog() {
        val snapshot = DebugConfig.snapshot()
        val dialogBinding = DialogDebugConfigBinding.inflate(layoutInflater)
        dialogBinding.switchDebugEnabled.isChecked = snapshot.enabled
        dialogBinding.etDebugEndpoint.setText(snapshot.backendRoot)
        dialogBinding.etDebugToken.setText(snapshot.token)
        dialogBinding.tvDebugInfo.text =
            "Версия ${BuildConfig.VERSION_NAME}. Адрес и токен по умолчанию уже подставлены; " +
                "пользовательские значения токена шифруются Android Keystore; локальных " +
                "отладочных файлов на телефоне нет."

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Отладочный режим")
            .setView(dialogBinding.root)
            .setPositiveButton("Сохранить", null)
            .setNegativeButton("Отмена", null)
            .setNeutralButton("Стереть", null)
            .create()

        // Явная кнопка возврата: выключает отладку, стирает адрес/токен и останавливает мост/зонды.
        dialogBinding.btnExitDebugMode.setOnClickListener {
            DebugConfig.clear(applicationContext)
            applyDebugConfigChange(enabled = false)
            Toast.makeText(this, "Обычный режим включён: отладка остановлена", Toast.LENGTH_SHORT).show()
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

                // Ошибку валидации показываем под соответствующим полем, диалог не закрываем.
                val error = DebugConfig.validate(enabled, endpoint, token)
                if (error != null) {
                    when {
                        error.contains("адрес", ignoreCase = true) ->
                            dialogBinding.tilDebugEndpoint.error = error
                        error.contains("токен", ignoreCase = true) ->
                            dialogBinding.tilDebugToken.error = error
                        else -> Toast.makeText(this, error, Toast.LENGTH_LONG).show()
                    }
                    return@setOnClickListener
                }
                // Если Keystore не смог зашифровать токен, не сохраняем полупустую конфигурацию.
                if (!DebugConfig.save(applicationContext, enabled, endpoint, token)) {
                    Toast.makeText(
                        this,
                        "Не удалось зашифровать токен в Android Keystore — настройки не сохранены",
                        Toast.LENGTH_LONG,
                    ).show()
                    return@setOnClickListener
                }
                applyDebugConfigChange(enabled)
                Toast.makeText(
                    this,
                    if (enabled) "Отладочный режим включён" else "Отладочный режим выключен",
                    Toast.LENGTH_SHORT,
                ).show()
                dialog.dismiss()
            }

            // «Стереть»: полностью удаляем адрес/токен и выключаем режим.
            dialog.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
                DebugConfig.clear(applicationContext)
                applyDebugConfigChange(enabled = false)
                Toast.makeText(this, "Настройки отладки стёрты", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    /** Применяет изменение отладочного режима к текущему процессу без перезапуска. */
    private fun applyDebugConfigChange(enabled: Boolean) {
        val app = applicationContext
        if (enabled) {
            // Ставим обработчик падений (если ещё не стоял), шлём стартовые метки и поднимаем мост.
            CrashReporter.install(app)
            ProbeLogger.reconfigure(app)
            DebugBridge.start(app)
        } else {
            // Возврат в обычный режим: немедленно останавливаем мост, чистим зонды и снимаем
            // перехват падений, чтобы приложение вело себя как обычная сборка без отладки.
            DebugBridge.stop()
            ProbeLogger.reconfigure(app)
            CrashReporter.uninstall()
        }
    }

    // ------------------------------------------------------------ Wi-Fi scan

    /** Запрашивает разрешения (если нужно) и запускает поиск сетей по кнопке обновления. */
    private fun requestWifiScan() {
        // Перед сканированием сбрасываем старую ошибку и проверяем оба разрешения:
        // геолокацию (startScan/getScanResults) и NEARBY_WIFI_DEVICES на Android 13+.
        binding.tilWifiSsid.error = null
        if (hasScanPermissions()) {
            startWifiScan()
        } else {
            updateScanStatus(
                "Для поиска сетей нужно разрешение на геолокацию (выберите «При использовании» и «Точно») " +
                    "и доступ к устройствам поблизости на Android 13+. Приложение использует их только " +
                    "для Wi-Fi."
            )
            requestWifiPermissions(WifiPermissionAction.SCAN)
        }
    }

    /** Запускает сканирование и 10 секунд динамически дополняет список новыми сетями. */
    private fun startWifiScan() {
        // Отменяем предыдущий поиск и проверяем доступность Wi-Fi и геолокации.
        scanJob?.cancel()
        val wifiManager = getSystemService(WifiManager::class.java)
        ProbeLogger.event(
            "wifi_scan_start",
            mapOf(
                "wifiManager" to (wifiManager != null),
                "wifiEnabled" to (wifiManager?.isWifiEnabled == true),
                "locationEnabled" to isLocationEnabled(),
            ),
        )
        if (wifiManager == null) {
            updateScanStatus("Не удалось получить доступ к Wi-Fi.")
            listOpenForScan = false
            return
        }
        if (!wifiManager.isWifiEnabled) {
            updateScanStatus("Wi-Fi выключен. Включите Wi-Fi и повторите поиск или введите имя сети вручную.")
            listOpenForScan = false
            return
        }
        if (!isLocationEnabled()) {
            updateScanStatus("Геолокация выключена — Android не отдаёт список Wi-Fi сетей.")
            listOpenForScan = false
            MaterialAlertDialogBuilder(this)
                .setTitle("Включить геолокацию?")
                .setMessage(
                    "Для поиска ближайших Wi-Fi сетей в Android должна быть включена геолокация. " +
                        "Приложение не определяет ваше местоположение и никуда его не передаёт."
                )
                .setNegativeButton("Ввести вручную", null)
                .setPositiveButton("Открыть настройки") { _, _ ->
                    runCatching {
                        startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                    }
                }
                .show()
            return
        }

        // Запускаем сканирование; на Android 10+ система может ограничить частоту.
        val started = try {
            @Suppress("DEPRECATION")
            wifiManager.startScan()
        } catch (e: SecurityException) {
            updateScanStatus("Нет разрешения на поиск Wi-Fi сетей. Введите имя сети вручную.")
            listOpenForScan = false
            return
        }

        // Если в списке уже есть сети, показываем его сразу, чтобы новые дописывались на глазах.
        if (listOpenForScan && ssidItems.isNotEmpty()) {
            showSsidPopup()
        }

        // Опрашиваем scanResults 10 секунд: новые сети дописываются в конец списка.
        scanJob = lifecycleScope.launch {
            updateScanStatus("Поиск Wi-Fi сетей… (10 с)")
            val deadline = SystemClock.elapsedRealtime() + SCAN_WAIT_MS
            var found: List<ScanResult> = emptyList()
            do {
                delay(SCAN_POLL_MS)
                val results = runCatching { wifiManager.scanResults }.getOrNull().orEmpty()
                if (results.isNotEmpty()) {
                    found = results
                    applyScanResults(results)
                }
            } while (SystemClock.elapsedRealtime() < deadline)

            if (found.isEmpty()) {
                updateScanStatus(
                    when {
                        ssidItems.isNotEmpty() ->
                            "Новых сетей не найдено. В списке уже ${ssidItems.size} — нажмите на поле SSID, чтобы выбрать."
                        started ->
                            "Сети не найдены. Убедитесь, что Wi-Fi включён, или введите имя сети вручную."
                        else ->
                            "Android сейчас ограничил поиск сетей. Подождите немного и повторите или введите имя вручную."
                    }
                )
            } else {
                updateScanStatus(
                    "В списке сетей: ${ssidItems.size}. Выберите нужную из выпадающего списка или введите имя вручную."
                )
                if (listOpenForScan && ssidItems.isNotEmpty()) {
                    showSsidPopup()
                }
            }
            listOpenForScan = false
        }
    }

    /**
     * Дописывает в выпадающий список только новые сети (которых в нём ещё нет).
     * Уже показанные строки не удаляются и не пересортировываются, чтобы список не «прыгал»
     * под пальцем; при этом ListPopupWindow не закрывается при обновлении адаптера.
     */
    @Suppress("DEPRECATION")
    private fun applyScanResults(results: List<ScanResult>) {
        val found = results
            .asSequence()
            .filter { !it.SSID.isNullOrBlank() }
            .sortedByDescending { it.level }
            .map { it.SSID }
            .distinct()
            .toList()
        if (found.isEmpty()) return
        val added = found.filter { it !in ssidItems }
        if (added.isEmpty()) return
        ssidItems.addAll(added)
        ssidAdapter.notifyDataSetChanged()
        ProbeLogger.event(
            "wifi_scan_results",
            mapOf("count" to ssidItems.size, "added" to added.size),
        )
        if (listOpenForScan) showSsidPopup()
    }

    // ------------------------------------------------------- SSID dropdown

    /** Открывает/закрывает выпадающий список найденных сетей по нажатию на поле SSID. */
    private fun toggleSsidPopup() {
        if (ssidPopup?.isShowing == true) {
            ssidPopup?.dismiss()
            listOpenForScan = false
            return
        }
        if (ssidAdapter.count == 0) {
            updateScanStatus(
                "Список сетей пуст. Нажмите кнопку обновления рядом с полем, чтобы найти сети, " +
                    "или введите имя вручную."
            )
            return
        }
        showSsidPopup()
    }

    /** Показывает список найденных сетей под полем SSID, не закрывая его при обновлении. */
    private fun showSsidPopup() {
        if (ssidAdapter.count == 0 || isFinishing || isDestroyed) return
        val popup = ssidPopup ?: ListPopupWindow(this).apply {
            anchorView = binding.etWifiSsid
            // Немодальный список: можно нажимать кнопку обновления, пока список открыт.
            isModal = false
            setAdapter(ssidAdapter)
            height = ListPopupWindow.WRAP_CONTENT
            setBackgroundDrawable(getDrawable(R.drawable.bg_dropdown_list))
            setOnItemClickListener { _, _, position, _ ->
                val ssid = ssidAdapter.getItem(position) ?: return@setOnItemClickListener
                binding.etWifiSsid.setText(ssid)
                binding.etWifiSsid.setSelection(ssid.length)
                binding.tilWifiSsid.error = null
                updateScanStatus("Выбрана сеть «$ssid». Введите пароль Wi-Fi и сохраните настройки.")
                listOpenForScan = false
                dismissSsidPopup()
            }
            setOnDismissListener {
                if (ssidPopup?.isShowing != true) listOpenForScan = false
            }
        }.also { ssidPopup = it }
        popup.anchorView = binding.etWifiSsid
        popup.width = binding.etWifiSsid.width.takeIf { it > 0 } ?: ListPopupWindow.WRAP_CONTENT
        if (!popup.isShowing) popup.show()
    }

    /** Закрывает выпадающий список SSID, если он открыт. */
    private fun dismissSsidPopup() {
        ssidPopup?.dismiss()
    }

    /** Показывает статус поиска сетей под кнопкой. */
    private fun updateScanStatus(text: String) {
        binding.tvWifiScanStatus.text = text
    }

    /** Выдано ли разрешение на точную геолокацию (нужно Android для списка Wi-Fi). */
    private fun hasFineLocation(): Boolean =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Выдан ли доступ к устройствам поблизости (требуется Android 13+ для Wi-Fi API). */
    private fun hasNearbyWifi(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED

    /** Достаточно ли разрешений, чтобы прочитать SSID текущей сети. */
    private fun hasSsidPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            hasNearbyWifi()
        } else {
            hasFineLocation()
        }

    /** Достаточно ли разрешений для startScan/getScanResults. */
    private fun hasScanPermissions(): Boolean = hasFineLocation() && hasNearbyWifi()

    /** Включена ли геолокация в системе. */
    private fun isLocationEnabled(): Boolean {
        val lm = getSystemService(LocationManager::class.java) ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lm.isLocationEnabled
        } else {
            @Suppress("DEPRECATION")
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                @Suppress("DEPRECATION")
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
    }

    // ------------------------------------------------------------------ save

    /** Валидирует поля и сохраняет карточку профиля вместе с секретами и Wi-Fi-предложением. */
    private fun save() {
        // Сбрасываем ошибки всех полей перед новой валидацией.
        binding.tilUrl.error = null
        binding.tilLogin.error = null
        binding.tilPassword.error = null
        binding.tilWifiSsid.error = null
        binding.tilWifiPassword.error = null
        binding.tilHeartbeat.error = null
        binding.tilPoll.error = null
        binding.tilNudge.error = null

        // Проверяем адрес роутера: только http/https и непустой хост.
        val url = binding.etUrl.text?.toString()?.trim()?.trimEnd('/').orEmpty()
        if (!isValidUrl(url)) {
            binding.tilUrl.error = "Адрес должен начинаться с http:// или https:// и содержать хост"
            return
        }

        // Логин и пароль обязательны для входа в веб-интерфейс роутера.
        val login = binding.etLogin.text?.toString()?.trim().orEmpty()
        if (login.isEmpty()) {
            binding.tilLogin.error = "Введите логин"
            return
        }

        val password = binding.etPassword.text?.toString().orEmpty()
        if (password.isEmpty()) {
            binding.tilPassword.error = "Введите пароль"
            return
        }

        // Wi-Fi необязателен, но если задан — проверяем SSID и пароль по правилам WPA2.
        val wifiSsid = binding.etWifiSsid.text?.toString()?.trim().orEmpty()
        val wifiPassword = binding.etWifiPassword.text?.toString().orEmpty()
        if (wifiSsid.isEmpty() && wifiPassword.isNotEmpty()) {
            binding.tilWifiSsid.error = "Укажите имя Wi-Fi сети или очистите пароль Wi-Fi"
            return
        }
        if (wifiSsid.isNotEmpty()) {
            val wifiError = WifiAutoConnect.validate(wifiSsid, wifiPassword)
            if (wifiError != null) {
                if (wifiError.contains("имя", ignoreCase = true)) {
                    binding.tilWifiSsid.error = wifiError
                } else {
                    binding.tilWifiPassword.error = wifiError
                }
                return
            }
        }

        // Heartbeat 0..60 минут (0 — выключен), интервал опроса 1..10 с, «пинок» 5..120 с.
        val heartbeat = binding.etHeartbeat.text?.toString()?.trim()?.toIntOrNull()
        if (heartbeat == null || heartbeat !in RouterProfile.HEARTBEAT_RANGE_MIN) {
            binding.tilHeartbeat.error = "Введите число от 0 до 60 (0 — выключено)"
            return
        }

        val pollSec = binding.etPoll.text?.toString()?.trim()?.toIntOrNull()
        if (pollSec == null || pollSec !in 1..10) {
            binding.tilPoll.error = "Введите число от 1 до 10"
            return
        }

        val nudgeSec = binding.etNudge.text?.toString()?.trim()?.toIntOrNull()
        if (nudgeSec == null || nudgeSec !in RouterProfile.NUDGE_INTERVAL_RANGE_SEC) {
            binding.tilNudge.error = "Введите число от 5 до 120"
            return
        }

        // Собираем обновлённую карточку: сохраняем id и driverId, меняем только поля формы.
        val current = profiles.firstOrNull { it.id == selectedProfileId } ?: RouterProfile()
        val updated = current.copy(
            baseUrl = url,
            wifiSsid = wifiSsid,
            pollIntervalMs = pollSec * 1000,
            wifiNudgeIntervalSec = nudgeSec,
            heartbeatMinutes = heartbeat,
        )
        val credentials = RouterCredentials(
            username = login,
            password = password,
            wifiPassword = wifiPassword,
        )

        // Сохраняем профиль и секреты, делаем карточку активной и синхронизируем Wi-Fi-предложение.
        ProbeLogger.event(
            "settings_save",
            mapOf(
                "profileId" to selectedProfileId,
                "wifiSsid" to wifiSsid,
                "hasWifiPassword" to wifiPassword.isNotEmpty(),
                "heartbeat" to heartbeat,
                "pollSec" to pollSec,
                "nudgeSec" to nudgeSec,
            ),
        )
        lifecycleScope.launch {
            val saved = container.profiles.save(updated, credentials)
            container.profiles.setActive(saved.id)

            // Результат sync показываем пользователю: автоподключение может быть недоступно.
            when (val result = container.wifiAutoConnect.sync(wifiSsid, wifiPassword)) {
                is WifiAutoConnect.Result.Ok -> {
                    Toast.makeText(
                        this@SettingsActivity,
                        "Настройки сохранены. Wi-Fi «$wifiSsid» добавлена для автоподключения.",
                        Toast.LENGTH_LONG,
                    ).show()
                    finish()
                }
                is WifiAutoConnect.Result.NotConfigured -> {
                    Toast.makeText(
                        this@SettingsActivity,
                        "Настройки сохранены. Автоподключение к Wi-Fi отключено.",
                        Toast.LENGTH_LONG,
                    ).show()
                    finish()
                }
                is WifiAutoConnect.Result.Unsupported -> {
                    Toast.makeText(
                        this@SettingsActivity,
                        "Настройки сохранены. Автоподключение к Wi-Fi работает только на Android 10 и новее.",
                        Toast.LENGTH_LONG,
                    ).show()
                    finish()
                }
                is WifiAutoConnect.Result.Error -> {
                    MaterialAlertDialogBuilder(this@SettingsActivity)
                        .setTitle("Wi-Fi автоподключение не настроено")
                        .setMessage(
                            "Остальные настройки сохранены.\n\n${result.message}\n\n" +
                                "Можно повторить сохранение или указать другую сеть."
                        )
                        .setPositiveButton("Понятно", null)
                        .show()
                }
            }
        }
    }

    /** Проверяет, что адрес — http(s) URL с хостом. */
    private fun isValidUrl(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase()
        return (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
    }

    private companion object {
        /** Сколько ждём появления результатов сканирования (система отдаёт их не мгновенно). */
        const val SCAN_WAIT_MS = 10_000L

        /** Как часто опрашиваем `scanResults`, пока идёт ожидание. */
        const val SCAN_POLL_MS = 1_000L

        /** Сколько быстрых нажатий по заголовку открывают скрытый отладочный режим владельца. */
        const val SECRET_TAPS_REQUIRED = 7

        /** Окно, в которое должны уложиться нажатия секретного жеста. */
        const val SECRET_TAP_WINDOW_MS = 5_000L
    }
}

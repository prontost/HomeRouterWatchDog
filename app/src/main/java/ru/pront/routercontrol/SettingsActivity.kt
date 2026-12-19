package ru.pront.routercontrol

import android.Manifest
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
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import ru.pront.routercontrol.data.AppSettings
import ru.pront.routercontrol.databinding.ActivitySettingsBinding
import ru.pront.routercontrol.net.WifiAutoConnect
import java.net.URI

class SettingsActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySettingsBinding
    private val ssidAdapter: ArrayAdapter<String> by lazy {
        ArrayAdapter(this, android.R.layout.simple_list_item_1, ArrayList())
    }
    private var scanJob: Job? = null

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (hasFineLocation()) {
            startWifiScan()
        } else {
            updateScanStatus(
                "Разрешение на геолокацию не выдано. Без него Android не показывает список Wi-Fi сетей — " +
                    "введите имя сети вручную."
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val settings = AppSettings(this)
        val config = settings.config()
        binding.etUrl.setText(config.baseUrl)
        binding.etLogin.setText(config.username)
        binding.etPassword.setText(config.password)
        binding.etWifiSsid.setText(config.wifiSsid)
        binding.etWifiPassword.setText(config.wifiPassword)
        binding.etTimeout.setText(config.rebootTimeoutSec.toString())
        binding.etPoll.setText((config.pollIntervalMs / 1000).coerceAtLeast(1).toString())

        binding.etWifiSsid.setAdapter(ssidAdapter)
        binding.etWifiSsid.setOnClickListener {
            if (ssidAdapter.count > 0) binding.etWifiSsid.showDropDown()
        }

        binding.btnScanWifi.setOnClickListener { requestWifiScan() }
        binding.btnSave.setOnClickListener { save(settings) }
    }

    override fun onDestroy() {
        scanJob?.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------ Wi-Fi scan

    private fun requestWifiScan() {
        binding.tilWifiSsid.error = null
        if (hasFineLocation()) {
            startWifiScan()
        } else {
            updateScanStatus(
                "Для поиска сетей нужно разрешение на геолокацию (выберите «При использовании» и «Точно»). " +
                    "Приложение использует его только для показа списка Wi-Fi."
            )
            locationPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                )
            )
        }
    }

    private fun startWifiScan() {
        scanJob?.cancel()
        val wifiManager = getSystemService(WifiManager::class.java)
        if (wifiManager == null) {
            updateScanStatus("Не удалось получить доступ к Wi-Fi.")
            return
        }
        if (!wifiManager.isWifiEnabled) {
            updateScanStatus("Wi-Fi выключен. Включите Wi-Fi и повторите поиск или введите имя сети вручную.")
            return
        }
        if (!isLocationEnabled()) {
            updateScanStatus("Геолокация выключена — Android не отдаёт список Wi-Fi сетей.")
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

        val started = try {
            @Suppress("DEPRECATION")
            wifiManager.startScan()
        } catch (e: SecurityException) {
            updateScanStatus("Нет разрешения на поиск Wi-Fi сетей. Введите имя сети вручную.")
            return
        }

        scanJob = lifecycleScope.launch {
            updateScanStatus("Поиск Wi-Fi сетей…")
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
                    if (started) {
                        "Сети не найдены. Убедитесь, что Wi-Fi включён, или введите имя сети вручную."
                    } else {
                        "Android сейчас ограничил поиск сетей. Подождите немного и повторите или введите имя вручную."
                    }
                )
            } else {
                val count = found.map { it.SSID }.filter { it.isNotBlank() }.distinct().size
                updateScanStatus(
                    "Найдено сетей: $count. Выберите нужную из списка (нажмите на поле «Имя Wi-Fi сети») " +
                        "или введите имя вручную."
                )
            }
        }
    }

    private fun applyScanResults(results: List<ScanResult>) {
        val ssids = results
            .asSequence()
            .filter { !it.SSID.isNullOrBlank() }
            .sortedByDescending { it.level }
            .map { it.SSID }
            .distinct()
            .toList()
        if (ssids.isEmpty()) return
        val saved = runCatching { AppSettings(this).config().wifiSsid }.getOrDefault("")
        val ordered = if (saved.isNotBlank() && saved in ssids) {
            listOf(saved) + ssids.filter { it != saved }
        } else {
            ssids
        }
        ssidAdapter.clear()
        ssidAdapter.addAll(ordered)
        ssidAdapter.notifyDataSetChanged()
        if (binding.etWifiSsid.text.isNullOrBlank() && binding.etWifiSsid.hasFocus()) {
            binding.etWifiSsid.showDropDown()
        }
    }

    private fun updateScanStatus(text: String) {
        binding.tvWifiScanStatus.text = text
    }

    private fun hasFineLocation(): Boolean =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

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

    private fun save(settings: AppSettings) {
        binding.tilUrl.error = null
        binding.tilLogin.error = null
        binding.tilPassword.error = null
        binding.tilWifiSsid.error = null
        binding.tilWifiPassword.error = null
        binding.tilTimeout.error = null
        binding.tilPoll.error = null

        val url = binding.etUrl.text?.toString()?.trim()?.trimEnd('/').orEmpty()
        if (!isValidUrl(url)) {
            binding.tilUrl.error = "Адрес должен начинаться с http:// или https:// и содержать хост"
            return
        }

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

        val timeoutSec = binding.etTimeout.text?.toString()?.trim()?.toIntOrNull()
        if (timeoutSec == null || timeoutSec !in 30..600) {
            binding.tilTimeout.error = "Введите число от 30 до 600"
            return
        }

        val pollSec = binding.etPoll.text?.toString()?.trim()?.toIntOrNull()
        if (pollSec == null || pollSec !in 1..10) {
            binding.tilPoll.error = "Введите число от 1 до 10"
            return
        }

        settings.save(
            baseUrl = url,
            username = login,
            password = password,
            wifiSsid = wifiSsid,
            wifiPassword = wifiPassword,
            rebootTimeoutSec = timeoutSec,
            pollIntervalSec = pollSec,
        )

        when (val result = WifiAutoConnect(this).sync(wifiSsid, wifiPassword)) {
            is WifiAutoConnect.Result.Ok -> {
                Toast.makeText(
                    this,
                    "Настройки сохранены. Wi-Fi «$wifiSsid» добавлена для автоподключения.",
                    Toast.LENGTH_LONG,
                ).show()
                finish()
            }
            is WifiAutoConnect.Result.NotConfigured -> {
                Toast.makeText(
                    this,
                    "Настройки сохранены. Автоподключение к Wi-Fi отключено.",
                    Toast.LENGTH_LONG,
                ).show()
                finish()
            }
            is WifiAutoConnect.Result.Unsupported -> {
                Toast.makeText(
                    this,
                    "Настройки сохранены. Автоподключение к Wi-Fi работает только на Android 10 и новее.",
                    Toast.LENGTH_LONG,
                ).show()
                finish()
            }
            is WifiAutoConnect.Result.Error -> {
                MaterialAlertDialogBuilder(this)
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

    private fun isValidUrl(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase()
        return (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
    }

    private companion object {
        const val SCAN_WAIT_MS = 6_000L
        const val SCAN_POLL_MS = 800L
    }
}

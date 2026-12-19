package ru.pront.routercontrol.data

import android.content.Context

data class RouterConfig(
    val baseUrl: String = DEFAULT_URL,
    val username: String = "",
    val password: String = "",
    val wifiSsid: String = "",
    val wifiPassword: String = "",
    val rebootTimeoutSec: Int = DEFAULT_REBOOT_TIMEOUT_SEC,
    val pollIntervalMs: Int = DEFAULT_POLL_INTERVAL_MS,
    val connectTimeoutSec: Int = DEFAULT_CONNECT_TIMEOUT_SEC,
    val readTimeoutSec: Int = DEFAULT_READ_TIMEOUT_SEC,
) {
    companion object {
        const val DEFAULT_URL = "http://192.168.35.1"
        const val DEFAULT_REBOOT_TIMEOUT_SEC = 240
        const val DEFAULT_POLL_INTERVAL_MS = 2000
        const val DEFAULT_CONNECT_TIMEOUT_SEC = 5
        const val DEFAULT_READ_TIMEOUT_SEC = 15
    }
}

class AppSettings(
    context: Context,
    private val secrets: SecretStore = SharedPrefsSecretStore(context),
) {
    private val prefs = context.applicationContext
        .getSharedPreferences("router_settings", Context.MODE_PRIVATE)

    fun config(): RouterConfig {
        val url = prefs.getString(KEY_URL, RouterConfig.DEFAULT_URL)
            ?.trim().orEmpty().ifEmpty { RouterConfig.DEFAULT_URL }.trimEnd('/')
        return RouterConfig(
            baseUrl = url,
            username = secrets.username(),
            password = secrets.password(),
            wifiSsid = prefs.getString(KEY_WIFI_SSID, "").orEmpty().trim(),
            wifiPassword = secrets.wifiPassword(),
            rebootTimeoutSec = prefs.getInt(KEY_REBOOT_TIMEOUT, RouterConfig.DEFAULT_REBOOT_TIMEOUT_SEC)
                .coerceIn(30, 600),
            pollIntervalMs = prefs.getInt(KEY_POLL_INTERVAL, RouterConfig.DEFAULT_POLL_INTERVAL_MS)
                .coerceIn(500, 10_000),
            connectTimeoutSec = prefs.getInt(KEY_CONNECT_TIMEOUT, RouterConfig.DEFAULT_CONNECT_TIMEOUT_SEC)
                .coerceIn(2, 30),
            readTimeoutSec = prefs.getInt(KEY_READ_TIMEOUT, RouterConfig.DEFAULT_READ_TIMEOUT_SEC)
                .coerceIn(5, 60),
        )
    }

    fun save(
        baseUrl: String,
        username: String,
        password: String,
        wifiSsid: String,
        wifiPassword: String,
        rebootTimeoutSec: Int,
        pollIntervalSec: Int,
    ) {
        prefs.edit()
            .putString(KEY_URL, baseUrl.trim().trimEnd('/'))
            .putString(KEY_WIFI_SSID, wifiSsid.trim())
            .putInt(KEY_REBOOT_TIMEOUT, rebootTimeoutSec)
            .putInt(KEY_POLL_INTERVAL, pollIntervalSec * 1000)
            .apply()
        secrets.save(username, password, wifiPassword)
    }

    private companion object {
        const val KEY_URL = "base_url"
        const val KEY_WIFI_SSID = "wifi_ssid"
        const val KEY_REBOOT_TIMEOUT = "reboot_timeout_sec"
        const val KEY_POLL_INTERVAL = "poll_interval_ms"
        const val KEY_CONNECT_TIMEOUT = "connect_timeout_sec"
        const val KEY_READ_TIMEOUT = "read_timeout_sec"
    }
}

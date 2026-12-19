package ru.pront.routercontrol.data

import android.content.Context

/**
 * Хранилище секретов приложения: учётные данные роутера и пароль Wi-Fi.
 *
 * MVP: обычные SharedPreferences приложения (резервное копирование отключено в манифесте).
 * Позже реализацию можно заменить на EncryptedSharedPreferences/Keystore без изменения остального кода.
 */
interface SecretStore {
    fun username(): String
    fun password(): String
    fun wifiPassword(): String
    fun save(username: String, password: String, wifiPassword: String)
}

class SharedPrefsSecretStore(context: Context) : SecretStore {
    private val prefs = context.applicationContext
        .getSharedPreferences("router_secrets", Context.MODE_PRIVATE)

    override fun username(): String = prefs.getString(KEY_USERNAME, "").orEmpty()

    override fun password(): String = prefs.getString(KEY_PASSWORD, "").orEmpty()

    override fun wifiPassword(): String = prefs.getString(KEY_WIFI_PASSWORD, "").orEmpty()

    override fun save(username: String, password: String, wifiPassword: String) {
        prefs.edit()
            .putString(KEY_USERNAME, username)
            .putString(KEY_PASSWORD, password)
            .putString(KEY_WIFI_PASSWORD, wifiPassword)
            .apply()
    }

    private companion object {
        const val KEY_USERNAME = "username"
        const val KEY_PASSWORD = "password"
        const val KEY_WIFI_PASSWORD = "wifi_password"
    }
}

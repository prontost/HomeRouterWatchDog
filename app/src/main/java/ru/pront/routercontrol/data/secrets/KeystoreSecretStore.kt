package ru.pront.routercontrol.data.secrets

import android.content.Context

/**
 * Шифрование секретов профиля через Android Keystore (AES-256/GCM).
 *
 * Как работает:
 * 1. В системном Keystore создаётся один долгоживущий AES-ключ приложения (`KEY_ALIAS`).
 *    Сам ключ никогда не покидает Keystore — наружу доступен только объект-дескриптор.
 * 2. Каждое значение шифруется отдельно через [KeystoreCipher] (12-байтный IV + ciphertext + tag).
 * 3. В SharedPreferences лежит только Base64 от `IV + ciphertext`; без Keystore это бесполезно.
 * 4. При чтении значение расшифровывается; любая ошибка (сброс Keystore, смена устройства)
 *    трактуется как «секрета нет», чтобы приложение не падало, а попросило ввести данные заново.
 *
 * Почему не EncryptedSharedPreferences: лишняя зависимость и тот же Keystore внутри; здесь
 * достаточно явной и понятной схемы, которую видно целиком.
 */
class KeystoreSecretStore(context: Context) : SecretStore {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Общий шифровальщик Keystore; alias сохранён прежним, чтобы старые секреты читались. */
    private val cipher = KeystoreCipher(KEY_ALIAS)

    /** Читает и расшифровывает три поля профиля; при ошибке Keystore вернёт пустые строки. */
    override fun load(profileId: Long): RouterCredentials = RouterCredentials(
        username = cipher.decrypt(read(profileId, KEY_USERNAME)),
        password = cipher.decrypt(read(profileId, KEY_PASSWORD)),
        wifiPassword = cipher.decrypt(read(profileId, KEY_WIFI_PASSWORD)),
    )

    /** Шифрует и сохраняет все три поля профиля одной операцией SharedPreferences. */
    override fun save(profileId: Long, credentials: RouterCredentials) {
        // Пишем все три поля одной транзакцией SharedPreferences: частично сохранённых
        // секретов быть не должно.
        prefs.edit()
            .putString(key(profileId, KEY_USERNAME), cipher.encrypt(credentials.username))
            .putString(key(profileId, KEY_PASSWORD), cipher.encrypt(credentials.password))
            .putString(key(profileId, KEY_WIFI_PASSWORD), cipher.encrypt(credentials.wifiPassword))
            .apply()
    }

    /** Удаляет сохранённые секреты профиля (используется при удалении карточки). */
    override fun delete(profileId: Long) {
        prefs.edit()
            .remove(key(profileId, KEY_USERNAME))
            .remove(key(profileId, KEY_PASSWORD))
            .remove(key(profileId, KEY_WIFI_PASSWORD))
            .apply()
    }

    /** Читает сохранённую Base64-строку; null означает «значения нет». */
    private fun read(profileId: Long, field: String): String? =
        prefs.getString(key(profileId, field), null)

    /** Уникальный ключ поля в SharedPreferences: профиль + имя поля. */
    private fun key(profileId: Long, field: String): String = "p${profileId}_$field"

    private companion object {
        const val KEY_ALIAS = "home_router_watchdog_secrets_v1"
        const val PREFS_NAME = "router_secrets_v2"
        const val KEY_USERNAME = "username"
        const val KEY_PASSWORD = "password"
        const val KEY_WIFI_PASSWORD = "wifi_password"
    }
}

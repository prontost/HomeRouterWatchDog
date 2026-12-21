package ru.pront.routercontrol.data.secrets

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Шифрование секретов через Android Keystore (AES-256/GCM).
 *
 * Как работает:
 * 1. В системном Keystore создаётся один долгоживущий AES-ключ приложения (alias ниже).
 *    Сам ключ никогда не покидает Keystore — наружу доступен только объект-дескриптор.
 * 2. Каждое значение шифруется отдельно: 12-байтный случайный IV + ciphertext + tag.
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

    /** Читает и расшифровывает три поля профиля; при ошибке Keystore вернёт пустые строки. */
    override fun load(profileId: Long): RouterCredentials = RouterCredentials(
        username = decrypt(read(profileId, KEY_USERNAME)),
        password = decrypt(read(profileId, KEY_PASSWORD)),
        wifiPassword = decrypt(read(profileId, KEY_WIFI_PASSWORD)),
    )

    /** Шифрует и сохраняет все три поля профиля одной операцией SharedPreferences. */
    override fun save(profileId: Long, credentials: RouterCredentials) {
        // Пишем все три поля одной транзакцией SharedPreferences: частично сохранённых
        // секретов быть не должно.
        prefs.edit()
            .putString(key(profileId, KEY_USERNAME), encrypt(credentials.username))
            .putString(key(profileId, KEY_PASSWORD), encrypt(credentials.password))
            .putString(key(profileId, KEY_WIFI_PASSWORD), encrypt(credentials.wifiPassword))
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

    /** Шифрует строку и кодирует результат в Base64 (IV + ciphertext + tag). */
    private fun encrypt(value: String): String {
        if (value.isEmpty()) return ""
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
            val packed = cipher.iv + encrypted
            Base64.encodeToString(packed, Base64.NO_WRAP)
        }.getOrDefault("")
    }

    /** Расшифровывает Base64-строку; пустая строка или ошибка → пустое значение. */
    private fun decrypt(packed: String?): String {
        if (packed.isNullOrEmpty()) return ""
        return runCatching {
            val bytes = Base64.decode(packed, Base64.NO_WRAP)
            // Первые 12 байт — IV, остальное — ciphertext с тегом GCM.
            val iv = bytes.copyOfRange(0, IV_SIZE)
            val ciphertext = bytes.copyOfRange(IV_SIZE, bytes.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        }.getOrDefault("")
    }

    /**
     * Возвращает ключ приложения, создавая его при первом обращении.
     *
     * Синхронизация нужна, потому что настройки могут читаться из нескольких потоков
     * (UI и foreground-служба).
     */
    @Synchronized
    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_SIZE_BITS)
                // Ключ не требует разблокировки экрана: приложение работает по расписанию ночью.
                .setUserAuthenticationRequired(false)
                .build()
        )
        return generator.generateKey()
    }

    /** Уникальный ключ поля в SharedPreferences: профиль + имя поля. */
    private fun key(profileId: Long, field: String): String = "p${profileId}_$field"

    private companion object {
        /** Системное хранилище ключей Android. */
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "home_router_watchdog_secrets_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_SIZE_BITS = 256
        const val IV_SIZE = 12
        const val TAG_BITS = 128
        const val PREFS_NAME = "router_secrets_v2"
        const val KEY_USERNAME = "username"
        const val KEY_PASSWORD = "password"
        const val KEY_WIFI_PASSWORD = "wifi_password"
    }
}

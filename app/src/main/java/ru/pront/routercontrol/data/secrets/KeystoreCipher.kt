package ru.pront.routercontrol.data.secrets

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Шифрование строк ключом Android Keystore (AES-256/GCM) с заданным alias.
 *
 * Зачем отдельный класс:
 * - одинаковый проверенный алгоритм нужен и секретам роутера, и токену отладочного
 *   бэкенда, но у них должны быть разные ключи Keystore (разные alias);
 * - ключ генерируется один раз и не покидает Keystore; в SharedPreferences пишется только
 *   Base64 от `IV + ciphertext + tag`;
 * - пустая строка шифруется как пустая; ошибка шифрования/расшифровки трактуется как
 *   отсутствие значения, чтобы приложение не падало при сбросе Keystore.
 */
class KeystoreCipher(private val keyAlias: String) {
    /** Шифрует UTF-8 строку; пустая строка остаётся пустой. При ошибке вернёт пустую строку. */
    fun encrypt(value: String): String {
        if (value.isEmpty()) return ""
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
            val packed = cipher.iv + encrypted
            Base64.encodeToString(packed, Base64.NO_WRAP)
        }.getOrDefault("")
    }

    /** Расшифровывает Base64-строку; пустое значение или ошибка → пустая строка. */
    fun decrypt(packed: String?): String {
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
        (keyStore.getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                keyAlias,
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

    private companion object {
        /** Системное хранилище ключей Android. */
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_SIZE_BITS = 256
        const val IV_SIZE = 12
        const val TAG_BITS = 128
    }
}

package ru.pront.routercontrol.wifi

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build
import android.os.SystemClock
import java.security.MessageDigest

/**
 * Автоподключение телефона к Wi-Fi роутера через Wi-Fi Network Suggestions (Android 10+).
 *
 * Приложение не может само включить Wi-Fi или принудительно выбрать сеть, но может
 * «предложить» системе сеть роутера с паролем. Система сама переподключается к ней,
 * когда точка доступа появляется в эфире (например, после перезагрузки роутера).
 *
 * Пароль Wi-Fi хранится только в SecretStore; здесь сохраняется лишь его SHA-256-отпечаток,
 * чтобы не пересоздавать предложение при каждом сохранении настроек.
 */
class WifiAutoConnect(context: Context) {
    /** Application-контекст: автоподключение живёт дольше Activity. */
    private val app = context.applicationContext

    /** Менеджер Wi-Fi: добавление/удаление предложений и запуск сканирования. */
    private val wifiManager: WifiManager? = app.getSystemService(WifiManager::class.java)

    /** SharedPreferences только с SHA-256-отпечатком предложения (не с паролем). */
    private val prefs = app.getSharedPreferences("wifi_auto_connect", Context.MODE_PRIVATE)

    /** Монотонное время последнего «пинка» сканированию (throttle 8 секунд). */
    private var lastScanNudgeAt = 0L

    /**
     * Итог синхронизации предложения Wi-Fi с системой.
     * Возвращается в UI настроек, чтобы показать пользователю, что именно произошло.
     */
    sealed class Result {
        /** Сеть добавлена (или уже была добавлена) как рекомендуемая. */
        data object Ok : Result()

        /** Автоподключение отключено: имя сети не задано, старое предложение удалено. */
        data object NotConfigured : Result()

        /** На Android ниже 10 API предложений сетей нет. */
        data object Unsupported : Result()

        data class Error(val message: String) : Result()
    }

    /**
     * Приводит системные предложения Wi-Fi в соответствие с настройками приложения.
     * Если SSID пустой — удаляет ранее добавленные приложением предложения.
     */
    fun sync(ssidRaw: String, password: String): Result {
        // До Android 10 API предложений сетей нет — честно сообщаем UI.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return Result.Unsupported
        val manager = wifiManager ?: return Result.Error("Не удалось получить доступ к Wi-Fi")
        val ssid = ssidRaw.trim()
        // Пустой SSID означает «автоподключение выключено»: удаляем старые предложения,
        // чтобы приложение не тянуло телефон в прежнюю сеть.
        if (ssid.isEmpty()) {
            val removed = runCatching { removeAll(manager) }
            prefs.edit().remove(KEY_FINGERPRINT).apply()
            return if (removed.isSuccess) {
                Result.NotConfigured
            } else {
                Result.Error("Не удалось удалить прежнюю Wi-Fi сеть из системы")
            }
        }
        // Валидируем до обращения к системе: понятная ошибка важнее кода статуса.
        val validation = validate(ssid, password)
        if (validation != null) return Result.Error(validation)

        // Отпечаток нужен, чтобы не пересоздавать предложение, если ничего не изменилось:
        // на Android 11+ это лишнее системное уведомление/подтверждение.
        val fingerprint = fingerprint(ssid, password)
        return try {
            val existing = currentSuggestions(manager)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                existing.size == 1 &&
                existing[0].ssid == ssid &&
                prefs.getString(KEY_FINGERPRINT, null) == fingerprint
            ) {
                return Result.Ok
            }
            // Старые предложения удаляем перед добавлением нового, чтобы не копить сети.
            if (existing.isNotEmpty()) remove(manager, existing)

            val suggestion = buildSuggestion(ssid, password)
            val status = manager.addNetworkSuggestions(listOf(suggestion))
            // Коды статуса переводим в конкретные подсказки, что пользователю сделать.
            when (status) {
                WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS -> {
                    prefs.edit().putString(KEY_FINGERPRINT, fingerprint).apply()
                    Result.Ok
                }
                WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_APP_DISALLOWED ->
                    Result.Error(
                        "Система запретила приложению предлагать Wi-Fi сети. Разрешите «Управление Wi-Fi» " +
                            "в настройках приложения (Специальный доступ → Управление Wi-Fi)."
                    )
                WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_INVALID ->
                    Result.Error("Система отклонила параметры Wi-Fi сети. Проверьте имя сети и пароль.")
                WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_RESTRICTED_BY_ADMIN ->
                    Result.Error("Добавление Wi-Fi сетей запрещено администратором устройства.")
                WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_EXCEEDS_MAX_PER_APP ->
                    Result.Error("Система не разрешает приложению добавить ещё одну Wi-Fi сеть.")
                else ->
                    Result.Error("Не удалось добавить Wi-Fi сеть для автоподключения (код $status).")
            }
        } catch (e: SecurityException) {
            Result.Error("Нет разрешения изменять настройки Wi-Fi на устройстве.")
        } catch (e: Exception) {
            Result.Error("Не удалось добавить Wi-Fi сеть: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    /** Тихо восстанавливает предложение сети, если система его потеряла (например, после сброса настроек сети). */
    fun ensureRegistered(ssid: String, password: String) {
        if (ssid.isBlank()) return
        runCatching { sync(ssid, password) }
    }

    /**
     * Подталкивает систему к поиску сетей во время ожидания перезагрузки роутера.
     * Работает только если пользователь уже выдал разрешение на геолокацию (нужно Android для сканирования)
     * и включена геолокация; иначе молча ничего не делает — система сканирует сама по своему расписанию.
     */
    @Suppress("DEPRECATION")
    fun nudgeReconnect() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val manager = wifiManager ?: return
        val now = SystemClock.elapsedRealtime()
        if (now - lastScanNudgeAt < SCAN_NUDGE_INTERVAL_MS) return
        lastScanNudgeAt = now
        try {
            if (!manager.isWifiEnabled) return
            if (ContextCompatCheck.hasFineLocation(app).not()) return
            if (!isLocationEnabled()) return
            manager.startScan()
        } catch (_: Exception) {
            // Планировщик сканирования может быть ограничен системой — это не ошибка операции.
        }
    }

    /** Создаёт системное предложение WPA2-сети; на Android 11+ разрешает авто-подключение. */
    private fun buildSuggestion(ssid: String, password: String): WifiNetworkSuggestion {
        val builder = WifiNetworkSuggestion.Builder()
            .setSsid(ssid)
            .setWpa2Passphrase(password)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setIsInitialAutojoinEnabled(true)
            builder.setCredentialSharedWithUser(true)
        }
        return builder.build()
    }

    /**
     * Список предложений, добавленных этим приложением.
     * На Android 10 метод `networkSuggestions` отсутствует — возвращаем пустой список.
     */
    private fun currentSuggestions(manager: WifiManager): List<WifiNetworkSuggestion> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { manager.networkSuggestions }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

    /** Удаляет все ранее добавленные приложением предложения Wi-Fi. */
    private fun removeAll(manager: WifiManager) {
        remove(manager, currentSuggestions(manager))
    }

    /** Удаляет конкретные предложения; на Android 13+ с задержкой (linger), чтобы не рвать сессию. */
    private fun remove(manager: WifiManager, existing: List<WifiNetworkSuggestion>) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.removeNetworkSuggestions(existing, WifiManager.ACTION_REMOVE_SUGGESTION_LINGER)
        } else {
            manager.removeNetworkSuggestions(existing)
        }
    }

    /** Включена ли геолокация в системе — без неё Android не даёт сканировать Wi-Fi. */
    private fun isLocationEnabled(): Boolean {
        val lm = app.getSystemService(LocationManager::class.java) ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lm.isLocationEnabled
        } else {
            @Suppress("DEPRECATION")
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                @Suppress("DEPRECATION")
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
    }

    /**
     * SHA-256 от SSID и пароля: в SharedPreferences попадает только отпечаток,
     * а сам пароль Wi-Fi хранится в зашифрованном SecretStore.
     */
    private fun fingerprint(ssid: String, password: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("v1\u0000$ssid\u0000$password".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** Минимальная длина WPA2-пароля. */
        const val MIN_PASSWORD_LENGTH = 8

        /** Максимальная длина WPA2-пароля. */
        const val MAX_PASSWORD_LENGTH = 63

        /** Не чаще одного «пинка» сканированию в 8 секунд, чтобы не расходовать батарею. */
        private const val SCAN_NUDGE_INTERVAL_MS = 8_000L

        /** Ключ отпечатка в SharedPreferences `wifi_auto_connect`. */
        private const val KEY_FINGERPRINT = "suggestion_fingerprint"

        /** Возвращает текст ошибки для имени/пароля Wi-Fi или null, если всё корректно. */
        fun validate(ssid: String, password: String): String? {
            if (ssid.isEmpty()) return "Введите имя Wi-Fi сети"
            if (ssid.toByteArray(Charsets.UTF_8).size > 32) {
                return "Имя Wi-Fi сети не должно быть длиннее 32 байт"
            }
            if (password.length !in MIN_PASSWORD_LENGTH..MAX_PASSWORD_LENGTH) {
                return "Пароль Wi-Fi должен быть от $MIN_PASSWORD_LENGTH до $MAX_PASSWORD_LENGTH символов"
            }
            if (password.any { it.code !in 32..126 }) {
                return "Пароль Wi-Fi может содержать только латинские буквы, цифры и символы ASCII"
            }
            return null
        }
    }
}

/**
 * Небольшая обёртка, чтобы не тянуть ContextCompat в этот файл ради одной проверки.
 * Возвращает true, только если пользователь выдал точную геолокацию.
 */
private object ContextCompatCheck {
    fun hasFineLocation(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
}

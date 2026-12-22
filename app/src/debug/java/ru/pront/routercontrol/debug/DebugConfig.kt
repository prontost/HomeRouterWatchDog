package ru.pront.routercontrol.debug

import android.content.Context
import ru.pront.routercontrol.BuildConfig
import ru.pront.routercontrol.data.secrets.KeystoreCipher
import java.net.URI

/**
 * Runtime-настройки отладочного режима (секретный переключатель владельца).
 *
 * Как устроены значения по умолчанию:
 * - адрес и токен отладочного бэкенда зашиты в сборку через `BuildConfig.DEFAULT_PROBE_*`
 *   (Gradle берёт их из `/root/hrwd/runtime.env` и `/root/hrwd/token` на VPS или из
 *   `-PhrwdDefault*`/`HRWD_DEFAULT_*`), поэтому владельцу не нужно вводить их вручную;
 * - в скрытом диалоге настроек значения можно переопределить (runtime, без пересборки)
 *   при переносе бэкенда на другой VPS; переопределение хранится в SharedPreferences;
 * - если сохранённое значение совпадает с текущим дефолтом, переопределение не хранится,
 *   поэтому после установки новой сборки с новыми дефолтами приложение подхватит их сразу;
 * - по умолчанию режим выключен, поэтому обычная установка ничего никуда не отправляет;
 * - токен в SharedPreferences хранится только зашифрованным ключом Android Keystore
 *   (alias `KEY_ALIAS`);
 * - флаг включения и адрес читаются синхронно, чтобы ранняя инициализация процесса
 *   (ContentProvider/Application.attachBaseContext) успела решить, включать ли диагностику.
 *
 * Доступ к изменению этих настроек есть только через скрытый жест на экране настроек
 * (7 нажатий по заголовку), см. `SettingsActivity`.
 */
object DebugConfig {
    /** Снимок конфигурации: удобно читать один раз на событие/итерацию моста. */
    data class Snapshot(
        /** Включён ли отладочный режим владельцем. */
        val enabled: Boolean,
        /** Корень бэкенда без `/probe` и завершающего слэша; пусто — не настроен. */
        val backendRoot: String,
        /** Токен заголовка X-Hrwd-Token; пусто — не настроен. */
        val token: String,
    ) {
        /** Можно ли реально отправлять данные: режим включён и заданы адрес с токеном. */
        val active: Boolean get() = enabled && backendRoot.isNotBlank() && token.isNotBlank()
    }

    /** Файл SharedPreferences: флаг, нормализованный адрес и зашифрованный токен. */
    private const val PREFS_NAME = "hrwd_debug_config"

    /** Ключи файла настроек отладки. */
    private const val KEY_ENABLED = "enabled"
    private const val KEY_ENDPOINT = "endpoint"
    private const val KEY_TOKEN = "token_enc"

    /** Alias ключа Keystore для токена (отдельный от ключа секретов роутера). */
    private const val KEY_ALIAS = "home_router_watchdog_debug_v1"

    /** Блокировка инициализации/сохранения; чтение идёт из volatile-снимка. */
    private val lock = Any()

    /** Адрес бэкенда по умолчанию из сборки (нормализованный корень; пусто — не задан). */
    private val defaultRoot: String = normalizeRoot(BuildConfig.DEFAULT_PROBE_ENDPOINT)

    /** Токен бэкенда по умолчанию из сборки (пусто — не задан). */
    private val defaultToken: String = BuildConfig.DEFAULT_PROBE_TOKEN.trim()

    /** Application-контекст после первой инициализации. */
    @Volatile
    private var appContext: Context? = null

    /** Текущий снимок настроек; volatile, чтобы читаться из фоновых потоков без блокировки. */
    @Volatile
    private var current = Snapshot(false, defaultRoot, defaultToken)

    /** Шифровальщик токена; создаётся при инициализации. */
    @Volatile
    private var cipher: KeystoreCipher? = null

    /**
     * Инициализирует настройки один раз за процесс; можно вызывать сколько угодно раз.
     *
     * Важно: init вызывается в `App.attachBaseContext`, где `applicationContext` ещё может
     * быть null (Application создаётся системой до присвоения LoadedApk.mApplication).
     * Поэтому контекст берём с безопасным fallback на переданный, а любые ошибки
     * SharedPreferences/Keystore не должны ронять запуск — режим просто останется выключенным.
     */
    fun init(context: Context) {
        if (appContext != null) return
        synchronized(lock) {
            if (appContext != null) return
            val app = runCatching { context.applicationContext }.getOrNull() ?: context
            val prefs = runCatching {
                app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            }.getOrNull() ?: return
            val crypto = KeystoreCipher(KEY_ALIAS)
            val enabled = runCatching { prefs.getBoolean(KEY_ENABLED, false) }.getOrDefault(false)
            val storedEndpoint = runCatching { prefs.getString(KEY_ENDPOINT, "").orEmpty() }.getOrDefault("")
            val storedToken = runCatching { prefs.getString(KEY_TOKEN, null) }.getOrNull()
            val normalizedStoredRoot = normalizeRoot(storedEndpoint)
            val decryptedStoredToken = if (storedToken.isNullOrEmpty()) "" else crypto.decrypt(storedToken)
            // Значение из SharedPreferences применяем только если оно реально отличается от
            // дефолта сборки; совпадающее/пустое отдаём дефолту (и чистим старый override).
            val endpointUsesDefault = normalizedStoredRoot.isBlank() ||
                (defaultRoot.isNotBlank() && normalizedStoredRoot == defaultRoot)
            val tokenUsesDefault = decryptedStoredToken.isBlank() ||
                (defaultToken.isNotBlank() && decryptedStoredToken == defaultToken)
            val backendRoot = if (endpointUsesDefault) defaultRoot else normalizedStoredRoot
            val token = if (tokenUsesDefault) defaultToken else decryptedStoredToken
            if ((endpointUsesDefault && storedEndpoint.isNotBlank()) ||
                (tokenUsesDefault && !storedToken.isNullOrBlank())
            ) {
                // Чистим только совпавшие/битые override-ключи, не трогая флаг enabled.
                runCatching {
                    prefs.edit().apply {
                        if (endpointUsesDefault) remove(KEY_ENDPOINT)
                        if (tokenUsesDefault) remove(KEY_TOKEN)
                    }.apply()
                }
            }
            appContext = app
            cipher = crypto
            current = Snapshot(
                enabled = enabled,
                backendRoot = backendRoot,
                token = token,
            )
        }
    }

    /** Гарантирует инициализацию перед чтением/записью (например, из нового процесса приемника). */
    fun ensureInit(context: Context) {
        if (appContext == null) init(context)
    }

    /** Текущий снимок настроек (потокобезопасен за счёт volatile). */
    fun snapshot(): Snapshot = current

    /** Включён ли отладочный режим (без требования заданного адреса/токена). */
    val isEnabled: Boolean get() = current.enabled

    /**
     * Нормализует адрес бэкенда: убирает пробелы, завершающие слэши и суффикс `/probe`.
     * Внутри хранится именно корень, к которому всегда добавляются `/probe`, `/commands` и т.д.
     */
    fun normalizeRoot(raw: String): String {
        var value = raw.trim()
        while (value.endsWith("/")) value = value.dropLast(1)
        if (value.endsWith("/probe", ignoreCase = true)) {
            value = value.dropLast("/probe".length)
        }
        while (value.endsWith("/")) value = value.dropLast(1)
        return value
    }

    /**
     * Проверяет поля перед сохранением.
     * Возвращает текст ошибки для UI или null, если данные корректны.
     */
    fun validate(enabled: Boolean, endpointRaw: String, tokenRaw: String): String? {
        val root = normalizeRoot(endpointRaw)
        if (enabled) {
            if (root.isBlank()) return "Укажите адрес отладочного бэкенда"
            if (tokenRaw.trim().isEmpty()) return "Укажите токен отладочного бэкенда"
        }
        // Непустой адрес проверяем всегда, чтобы не сохранить заведомо битую строку.
        if (root.isNotBlank() && !isValidHttpUrl(root)) {
            return "Адрес должен начинаться с http:// или https:// и содержать хост"
        }
        return null
    }

    /**
     * Сохраняет настройки и сразу обновляет снимок в памяти.
     * Возвращает false, если не удалось зашифровать непустой токен (тогда ничего не меняем).
     */
    fun save(context: Context, enabled: Boolean, endpointRaw: String, tokenRaw: String): Boolean {
        ensureInit(context)
        val app = runCatching { context.applicationContext }.getOrNull() ?: context
        val root = normalizeRoot(endpointRaw)
        val token = tokenRaw.trim()
        val keepDefaultEndpoint = root.isEmpty() || (defaultRoot.isNotBlank() && root == defaultRoot)
        val keepDefaultToken = token.isEmpty() || (defaultToken.isNotBlank() && token == defaultToken)
        val crypto = cipher ?: KeystoreCipher(KEY_ALIAS).also { cipher = it }
        // Шифруем только пользовательское переопределение; дефолтный токен уже в сборке.
        // Делаем это до записи, чтобы при сбое Keystore не остаться с пустым токеном.
        val encrypted = if (keepDefaultToken) "" else crypto.encrypt(token)
        if (!keepDefaultToken && encrypted.isEmpty()) return false

        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply {
                // Совпадающие с дефолтом значения не сохраняем: после обновления APK с новым
                // адресом/токеном приложение автоматически возьмёт новые значения по умолчанию.
                if (keepDefaultEndpoint) remove(KEY_ENDPOINT) else putString(KEY_ENDPOINT, root)
                if (keepDefaultToken) remove(KEY_TOKEN) else putString(KEY_TOKEN, encrypted)
            }
            .apply()
        current = Snapshot(
            enabled = enabled,
            backendRoot = if (keepDefaultEndpoint) defaultRoot else root,
            token = if (keepDefaultToken) defaultToken else token,
        )
        return true
    }

    /** Полностью стирает настройки отладки и выключает режим. */
    fun clear(context: Context) {
        ensureInit(context)
        val app = runCatching { context.applicationContext }.getOrNull() ?: context
        runCatching {
            app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .apply()
        }
        current = Snapshot(false, defaultRoot, defaultToken)
    }

    /** Проверяет, что строка — http/https URL с непустым хостом. */
    private fun isValidHttpUrl(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase()
        return (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
    }
}

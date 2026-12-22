package ru.pront.routercontrol.debug

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Build
import ru.pront.routercontrol.BuildConfig

/**
 * Debug-провайдер ранней инициализации: создаётся системой до `App.onCreate`,
 * поэтому настройки отладки, обработчик падений, зонды и debug-мост успевают
 * включиться до основного кода, если владелец включил отладочный режим.
 * Синхронно отправляет метку `provider_init` на бэкенд; локальные файлы не создаются.
 */
class DiagInitProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        val ctx = context ?: return true
        // Сначала читаем runtime-настройки отладки (флаг/адрес/токен из SharedPreferences+Keystore).
        runCatching { DebugConfig.ensureInit(ctx) }
        EarlyDiag.append(ctx, "provider_onCreate")
        runCatching { CrashReporter.install(ctx) }
        runCatching { ProbeLogger.attach(ctx) }
        val delivered = runCatching {
            ProbeLogger.eventSync(
                "provider_init",
                mapOf(
                    "sdk" to Build.VERSION.SDK_INT,
                    "version" to BuildConfig.VERSION_NAME,
                    "backend" to ProbeLogger.backendRoot(),
                ),
            )
        }.getOrDefault(false)
        if (!delivered) {
            // Если синхронная отправка в provider не прошла, мост всё равно стартует и повторит канал.
            ProbeLogger.event("provider_init_async_fallback")
        }
        runCatching { DebugBridge.start(ctx) }
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}

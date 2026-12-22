package ru.pront.routercontrol

import android.content.Context
import ru.pront.routercontrol.databinding.ActivityMainBinding
import ru.pront.routercontrol.databinding.ActivitySettingsBinding

/**
 * Release-вариант хуков диагностики: всё отключено.
 *
 * В release-APK нет отладочного пакета, адреса/токена бэкенда, скрытого диалога,
 * симуляции и раннего перехвата падений. Методы остаются пустыми, чтобы общий код
 * ui/контейнера компилировался без ветвлений по типу сборки.
 */
@Suppress("UNUSED_PARAMETER")
object DiagHooks {
    fun onAttachBaseContext(app: App) = Unit

    fun onAppCreate(app: App) = Unit

    fun early(context: Context, tag: String, fields: String = "") = Unit

    fun event(name: String, fields: Map<String, Any?> = emptyMap()) = Unit

    fun recordError(context: Context, stage: String, error: Throwable) = Unit

    fun onMainCreate(activity: MainActivity, binding: ActivityMainBinding) = Unit

    fun onMainResume(activity: MainActivity, binding: ActivityMainBinding) = Unit

    fun onSettingsCreate(activity: SettingsActivity, binding: ActivitySettingsBinding) = Unit
}

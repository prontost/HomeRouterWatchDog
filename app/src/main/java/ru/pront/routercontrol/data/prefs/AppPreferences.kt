package ru.pront.routercontrol.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** Единственный DataStore приложения: общеприложенческие настройки. */
private val Context.appDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "app_preferences",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * Общеприложенческие настройки.
 *
 * Здесь намеренно хранится только выбранный профиль роутера: всё остальное (адрес, SSID,
 * тайминги, heartbeat) принадлежит карточке роутера и лежит в Room. Это разделение —
 * ключевая часть «конструктора»: оболочка не обрастает настройками конкретной модели.
 */
class AppPreferences(context: Context) {
    private val dataStore = context.applicationContext.appDataStore

    /** Наблюдаемый идентификатор активного профиля; null — профиль ещё не выбран. */
    val activeProfileId: Flow<Long?> = dataStore.data.map { it[KEY_ACTIVE_PROFILE] }

    /** Разовая выборка активного профиля (для фоновых служб и миграции). */
    suspend fun activeProfileIdOnce(): Long? = activeProfileId.first()

    /** Запоминает выбранный профиль. */
    suspend fun setActiveProfileId(id: Long) {
        dataStore.edit { it[KEY_ACTIVE_PROFILE] = id }
    }

    private companion object {
        /** Единственный ключ DataStore: id выбранной карточки роутера. */
        val KEY_ACTIVE_PROFILE = longPreferencesKey("active_profile_id")
    }
}

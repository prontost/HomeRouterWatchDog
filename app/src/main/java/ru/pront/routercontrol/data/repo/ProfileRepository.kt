package ru.pront.routercontrol.data.repo

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import ru.pront.routercontrol.data.db.RouterProfile
import ru.pront.routercontrol.data.db.RouterProfileDao
import ru.pront.routercontrol.data.prefs.AppPreferences
import ru.pront.routercontrol.data.secrets.RouterCredentials
import ru.pront.routercontrol.data.secrets.SecretStore

/**
 * Репозиторий карточек роутеров и активного профиля.
 *
 * Зачем отдельный слой:
 * - UI и сервисы работают с доменными объектами, не зная про Room и DataStore;
 * - правила «активный профиль всегда существует» и «секреты сохраняются вместе с профилем»
 *   собраны в одном месте, а не размазаны по экранам;
 * - при появлении второго роутера достаточно добавить карточку в таблицу, оболочка не меняется.
 */
class ProfileRepository(
    private val dao: RouterProfileDao,
    private val secrets: SecretStore,
    private val prefs: AppPreferences,
) {
    /** Наблюдаемый список карточек для выпадающего списка выбора роутера. */
    val profiles: Flow<List<RouterProfile>> = dao.observeAll()

    /** Наблюдаемый активный профиль: id из DataStore → карточка из Room. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val activeProfile: Flow<RouterProfile?> = prefs.activeProfileId.flatMapLatest { id ->
        if (id == null) flowOf(null) else dao.observeById(id)
    }

    /**
     * Гарантирует наличие хотя бы одной карточки и корректный активный профиль.
     * Вызывается при старте приложения после миграции.
     */
    suspend fun ensureInitialized(): RouterProfile {
        if (dao.count() == 0) {
            val id = dao.insert(RouterProfile())
            prefs.setActiveProfileId(id)
        }
        val activeId = prefs.activeProfileIdOnce()
        val active = activeId?.let { dao.byId(it) }
        if (active != null) return active
        // Активный профиль мог ссылаться на удалённую карточку — выбираем первую доступную.
        val fallback = dao.all().first()
        prefs.setActiveProfileId(fallback.id)
        return fallback
    }

    /** Разовая выборка активного профиля (сервисы, проверка статуса). */
    suspend fun active(): RouterProfile? {
        val id = prefs.activeProfileIdOnce() ?: return null
        return dao.byId(id)
    }

    /** Разовая выборка карточки по id (действие расписания помнит свой профиль). */
    suspend fun byId(id: Long): RouterProfile? = dao.byId(id)

    /** Секреты профиля из защищённого хранилища. */
    fun credentials(profileId: Long): RouterCredentials = secrets.load(profileId)

    /** Делает карточку активной (выбор в выпадающем списке). */
    suspend fun setActive(profileId: Long) {
        prefs.setActiveProfileId(profileId)
    }

    /**
     * Сохраняет карточку и её секреты.
     * Новая карточка (id == 0) вставляется, существующая обновляется без потери расписания.
     */
    suspend fun save(profile: RouterProfile, credentials: RouterCredentials): RouterProfile {
        val normalized = profile.copy(
            name = profile.name.trim().ifEmpty { RouterProfile.DEFAULT_NAME },
            baseUrl = profile.baseUrl.trim().trimEnd('/'),
            wifiSsid = profile.wifiSsid.trim(),
        )
        val saved = if (normalized.id == 0L) {
            val newId = dao.insert(normalized)
            normalized.copy(id = newId)
        } else {
            dao.update(normalized)
            normalized
        }
        secrets.save(saved.id, credentials)
        return saved
    }
}

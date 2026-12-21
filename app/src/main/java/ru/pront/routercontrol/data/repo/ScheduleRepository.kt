package ru.pront.routercontrol.data.repo

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import ru.pront.routercontrol.data.db.ScheduleActionEntity
import ru.pront.routercontrol.data.db.ScheduleDao
import ru.pront.routercontrol.schedule.RepeatMode
import ru.pront.routercontrol.schedule.ScheduleAction
import ru.pront.routercontrol.schedule.ScheduleOperation

/**
 * Репозиторий расписаний: переводит доменные `ScheduleAction` в строки Room и обратно.
 *
 * Зачем маппинг здесь, а не в UI:
 * - формат хранения (CSV дней недели, строковые enum-имена) — деталь базы, UI о нём не знает;
 * - битые значения из старой миграции безопасно приводятся к допустимым диапазонам.
 */
class ScheduleRepository(private val dao: ScheduleDao) {
    /** Наблюдаемый список действий профиля. */
    fun observe(profileId: Long): Flow<List<ScheduleAction>> =
        dao.observeForProfile(profileId).map { rows -> rows.map { it.toDomain() } }

    /** Разовый список действий профиля. */
    suspend fun forProfile(profileId: Long): List<ScheduleAction> =
        dao.forProfile(profileId).map { it.toDomain() }

    /** Все действия всех профилей — для пересчёта будильников. */
    suspend fun all(): List<Pair<Long, ScheduleAction>> =
        dao.all().map { entityToProfileId(it) to it.toDomain() }

    /** Действие по id вместе с id профиля-владельца. */
    suspend fun find(id: Long): Pair<Long, ScheduleAction>? =
        dao.byId(id)?.let { entityToProfileId(it) to it.toDomain() }

    /** Сколько действий уже есть у профиля (чтобы один раз создать значения по умолчанию). */
    suspend fun count(profileId: Long): Int = dao.countForProfile(profileId)

    /** Добавляет действие к профилю; возвращает сохранённое действие с назначенным id. */
    suspend fun add(profileId: Long, action: ScheduleAction): ScheduleAction {
        val entity = action.toEntity(profileId, id = 0L)
        val newId = dao.insert(entity)
        return action.copy(id = newId)
    }

    /** Удаляет действие по id. */
    suspend fun remove(id: Long) {
        dao.deleteById(id)
    }

    /** Преобразование доменного действия в строку базы; id=0 — новая запись. */
    private fun ScheduleAction.toEntity(profileId: Long, id: Long): ScheduleActionEntity =
        ScheduleActionEntity(
            id = id,
            profileId = profileId,
            operation = operation.name,
            hour = hour.coerceIn(0, 23),
            minute = minute.coerceIn(0, 59),
            repeatMode = repeatMode.name,
            daysOfWeek = daysOfWeek.sorted().joinToString(","),
            intervalMinutes = intervalMinutes,
            anchorMillis = anchorMillis,
        )

    /** Профиль-владелец строки. */
    private fun entityToProfileId(entity: ScheduleActionEntity): Long = entity.profileId

    /** Преобразование строки базы в доменное действие с защитой от некорректных значений. */
    private fun ScheduleActionEntity.toDomain(): ScheduleAction {
        val operation = runCatching { ScheduleOperation.valueOf(this.operation) }
            .getOrDefault(ScheduleOperation.ENABLE)
        val repeat = runCatching { RepeatMode.valueOf(this.repeatMode) }
            .getOrDefault(RepeatMode.DAILY)
        val days = daysOfWeek.split(',')
            .mapNotNull { it.trim().toIntOrNull() }
            .filter { it in 1..7 }
            .toSet()
        return ScheduleAction(
            id = id,
            operation = operation,
            hour = hour.coerceIn(0, 23),
            minute = minute.coerceIn(0, 59),
            repeatMode = repeat,
            daysOfWeek = days,
            intervalMinutes = intervalMinutes.coerceIn(
                ru.pront.routercontrol.schedule.ScheduleTime.MIN_INTERVAL_MINUTES,
                ru.pront.routercontrol.schedule.ScheduleTime.MAX_INTERVAL_MINUTES,
            ),
            anchorMillis = anchorMillis,
        )
    }
}

package ru.pront.routercontrol.data.repo

import ru.pront.routercontrol.data.db.OperationLogDao
import ru.pront.routercontrol.data.db.OperationLogEntity

/**
 * Репозиторий журнала операций.
 *
 * Зачем отдельный слой:
 * - `OperationLog` остаётся удобной точкой входа для всего кода (add/clear), но не знает SQL;
 * - здесь же живёт ограничение размера журнала, чтобы база не росла бесконечно.
 */
class LogRepository(private val dao: OperationLogDao) {
    /** Последние записи в хронологическом порядке (старые сверху). */
    suspend fun latest(limit: Int = MAX_ROWS): List<OperationLogEntity> =
        dao.latest(limit).reversed()

    /** Добавляет запись и подрезает хвост до [MAX_ROWS]. */
    suspend fun insert(profileId: Long, timeMillis: Long, timeText: String, text: String) {
        dao.insert(
            OperationLogEntity(
                profileId = profileId,
                timeMillis = timeMillis,
                timeText = timeText,
                text = text,
            )
        )
        dao.prune(MAX_ROWS)
    }

    /** Очищает журнал, видимый для профиля (его записи + общеприложенческие). */
    suspend fun clearVisibleFor(profileId: Long) {
        dao.clearVisibleFor(profileId)
    }

    companion object {
        /** Сколько последних записей храним в базе (старые подрезаются после вставки). */
        const val MAX_ROWS = 1_000
    }
}

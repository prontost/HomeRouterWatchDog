package ru.pront.routercontrol.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/**
 * DAO карточек роутеров.
 *
 * Разделение `insert`/`update` вместо `REPLACE` важно: `REPLACE` в SQLite — это DELETE+INSERT,
 * а значит каскадно удалил бы расписание профиля при каждом сохранении настроек.
 */
@Dao
interface RouterProfileDao {
    /** Наблюдаемый список всех карточек — источник для выпадающего списка выбора роутера. */
    @Query("SELECT * FROM router_profiles ORDER BY id")
    fun observeAll(): Flow<List<RouterProfile>>

    /** Наблюдение одной карточки по id (активный профиль). */
    @Query("SELECT * FROM router_profiles WHERE id = :id")
    fun observeById(id: Long): Flow<RouterProfile?>

    /** Разовая выборка всех карточек (фоновые операции, сервисы). */
    @Query("SELECT * FROM router_profiles ORDER BY id")
    suspend fun all(): List<RouterProfile>

    /** Разовая выборка одной карточки. */
    @Query("SELECT * FROM router_profiles WHERE id = :id")
    suspend fun byId(id: Long): RouterProfile?

    /** Количество карточек — нужно для первичного заполнения и миграции. */
    @Query("SELECT COUNT(*) FROM router_profiles")
    suspend fun count(): Int

    /** Вставка новой карточки; возвращает назначенный Room id. */
    @Insert
    suspend fun insert(profile: RouterProfile): Long

    /** Обновление существующей карточки по первичному ключу. */
    @Update
    suspend fun update(profile: RouterProfile)

    /** Удаление карточки (её расписание удалится каскадом). */
    @Query("DELETE FROM router_profiles WHERE id = :id")
    suspend fun deleteById(id: Long)
}

/**
 * DAO действий расписания.
 *
 * Все операции чтения/записи привязаны к profileId, чтобы расписание одного роутера
 * не смешивалось с расписанием другого.
 */
@Dao
interface ScheduleDao {
    /** Наблюдаемый список действий профиля для главного экрана. */
    @Query("SELECT * FROM schedule_actions WHERE profileId = :profileId ORDER BY id")
    fun observeForProfile(profileId: Long): Flow<List<ScheduleActionEntity>>

    /** Все действия профиля разово. */
    @Query("SELECT * FROM schedule_actions WHERE profileId = :profileId ORDER BY id")
    suspend fun forProfile(profileId: Long): List<ScheduleActionEntity>

    /** Все действия всех профилей — для пересчёта будильников при старте/загрузке. */
    @Query("SELECT * FROM schedule_actions ORDER BY id")
    suspend fun all(): List<ScheduleActionEntity>

    /** Поиск действия по id (сработавший будильник). */
    @Query("SELECT * FROM schedule_actions WHERE id = :id")
    suspend fun byId(id: Long): ScheduleActionEntity?

    /** Количество действий профиля — нужно, чтобы не подсовывать значения по умолчанию повторно. */
    @Query("SELECT COUNT(*) FROM schedule_actions WHERE profileId = :profileId")
    suspend fun countForProfile(profileId: Long): Int

    /** Вставка действия; возвращает id. */
    @Insert
    suspend fun insert(action: ScheduleActionEntity): Long

    /** Удаление действия по id. */
    @Query("DELETE FROM schedule_actions WHERE id = :id")
    suspend fun deleteById(id: Long)
}

/**
 * DAO журнала операций.
 *
 * Храним ограниченный хвост: журнал нужен для диагностики последних событий, а не как архив.
 */
@Dao
interface OperationLogDao {
    /** Последние записи в хронологическом порядке (старые сверху, новые снизу). */
    @Query("SELECT * FROM operation_logs ORDER BY id DESC LIMIT :limit")
    suspend fun latest(limit: Int): List<OperationLogEntity>

    /** Вставка одной записи. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(entry: OperationLogEntity)

    /** Очистка записей конкретного профиля (кнопка «Очистить»). */
    @Query("DELETE FROM operation_logs WHERE profileId = :profileId")
    suspend fun clearProfile(profileId: Long)

    /** Очистка всех записей профиля и общеприложенческих. */
    @Query("DELETE FROM operation_logs WHERE profileId = :profileId OR profileId = 0")
    suspend fun clearVisibleFor(profileId: Long)

    /** Удаляет всё, кроме последних [keep] записей (подрезка хвоста журнала). */
    @Query(
        "DELETE FROM operation_logs WHERE id NOT IN " +
            "(SELECT id FROM operation_logs ORDER BY id DESC LIMIT :keep)"
    )
    suspend fun prune(keep: Int)
}

package ru.pront.routercontrol.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Действие расписания, привязанное к карточке роутера.
 *
 * Зачем отдельная таблица:
 * - расписание относится к конкретному роутеру, а не к приложению целиком;
 * - при удалении карточки профиля её действия удаляются каскадно, чтобы не осталось «висячих»
 *   будильников, которые некуда выполнять;
 * - поля повторяют доменную модель `schedule.ScheduleAction`, но хранятся в Room, а не в JSON
 *   внутри SharedPreferences — это даёт нормальные запросы и транзакции.
 */
@Entity(
    tableName = "schedule_actions",
    foreignKeys = [
        ForeignKey(
            entity = RouterProfile::class,
            parentColumns = ["id"],
            childColumns = ["profileId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("profileId")],
)
data class ScheduleActionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    /** Владелец действия. */
    val profileId: Long,
    /** `ENABLE` или `DISABLE` — что сделать с интернетом. */
    val operation: String,
    /** Час локального времени 0..23 (для DAILY/WEEKLY/ONCE и точки отсчёта INTERVAL). */
    val hour: Int,
    /** Минута локального времени 0..59. */
    val minute: Int,
    /** `DAILY`, `WEEKLY`, `INTERVAL`, `ONCE`. */
    val repeatMode: String,
    /** Дни недели 1..7 через запятую; пустая строка — не используются. */
    val daysOfWeek: String,
    /** Интервал повторения в минутах (только для INTERVAL). */
    val intervalMinutes: Int,
    /** Точка отсчёта/единственный момент запуска в epoch millis (для INTERVAL/ONCE). */
    val anchorMillis: Long,
)

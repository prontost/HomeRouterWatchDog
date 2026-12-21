package ru.pront.routercontrol.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Строка журнала операций.
 *
 * Зачем в Room, а не в JSON-строке SharedPreferences:
 * - журнал фильтруется по профилю (каждая карточка роутера видит свои записи);
 * - легко ограничивать хвост выборки и удалять старые записи SQL-запросом;
 * - запись не теряется при аварийном завершении процесса так же легко, как JSON-блоб.
 *
 * Секреты сюда не попадают никогда: это проверяется на уровне всех вызовов `OperationLog.add`.
 */
@Entity(tableName = "operation_logs", indices = [Index("profileId")])
data class OperationLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    /** Профиль, к которому относится запись; 0 — общеприложенческая запись (видна везде). */
    val profileId: Long,
    /** Время события в epoch millis — для сортировки и очистки. */
    val timeMillis: Long,
    /** Время события в формате HH:mm:ss, уже готовое для показа в UI. */
    val timeText: String,
    /** Текст записи без секретов. */
    val text: String,
)

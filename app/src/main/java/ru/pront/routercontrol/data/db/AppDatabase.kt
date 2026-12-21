package ru.pront.routercontrol.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

/**
 * Единая база данных приложения.
 *
 * Зачем Room:
 * - профили роутеров, расписания и журнал — это связанные сущности, которым нужны транзакции,
 *   каскадное удаление и фильтрация по profileId;
 * - схема версионируется, что важно для будущего мультироутерного «конструктора».
 *
 * Миграция со старых SharedPreferences выполняется один раз в `LegacyMigration` до первого
 * обращения к данным; версия схемы 1 — стартовая для новой архитектуры.
 */
@Database(
    entities = [RouterProfile::class, ScheduleActionEntity::class, OperationLogEntity::class],
    version = 1,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
    /** Доступ к карточкам роутеров. */
    abstract fun profileDao(): RouterProfileDao

    /** Доступ к действиям расписания. */
    abstract fun scheduleDao(): ScheduleDao

    /** Доступ к журналу операций. */
    abstract fun logDao(): OperationLogDao

    companion object {
        /** Имя файла базы во внутреннем хранилище приложения. */
        private const val DB_NAME = "router_control.db"

        /** Создаёт (или открывает) базу. Один экземпляр на процесс — создаётся в `AppContainer`. */
        fun create(context: Context): AppDatabase =
            Room.databaseBuilder(context.applicationContext, AppDatabase::class.java, DB_NAME)
                // Пока схема стартовая; при изменении полей здесь появится реальная миграция.
                .fallbackToDestructiveMigration()
                .build()
    }
}

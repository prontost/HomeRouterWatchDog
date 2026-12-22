package ru.pront.routercontrol.data

import android.content.Context
import kotlinx.coroutines.runBlocking
import ru.pront.routercontrol.data.db.AppDatabase
import ru.pront.routercontrol.data.migration.LegacyMigration
import ru.pront.routercontrol.data.prefs.AppPreferences
import ru.pront.routercontrol.data.repo.LogRepository
import ru.pront.routercontrol.data.repo.ProfileRepository
import ru.pront.routercontrol.data.repo.ScheduleRepository
import ru.pront.routercontrol.data.secrets.KeystoreSecretStore
import ru.pront.routercontrol.data.secrets.SecretStore
import ru.pront.routercontrol.debug.DebugSimulation
import ru.pront.routercontrol.domain.OperationCoordinator
import ru.pront.routercontrol.router.RouterDriverRegistry
import ru.pront.routercontrol.schedule.ScheduleManager
import ru.pront.routercontrol.wifi.WifiAutoConnect
import ru.pront.routercontrol.wifi.WifiPresence

/**
 * Ручной контейнер зависимостей приложения.
 *
 * Зачем без Hilt/Dagger:
 * - зависимостей немного, и все они создаются один раз на процесс;
 * - ручной контейнер прозрачен, не требует kapt/аннотаций и не раздувает APK;
 * - при росте проекта контейнер легко заменить на DI-фреймворк, не меняя конструкторы классов.
 *
 * Создаётся в `App.onCreate`, доступен через `(application as App).container`.
 */
class AppContainer(context: Context) {
    /** Application-контекст: контейнер живёт столько же, сколько процесс. */
    private val app = context.applicationContext

    /** База данных Room: профили, расписания, журнал. */
    val database: AppDatabase = AppDatabase.create(app)

    /** Общеприложенческие настройки (DataStore): только activeProfileId. */
    val preferences = AppPreferences(app)

    /** Шифрованное хранилище секретов (Android Keystore). */
    val secrets: SecretStore = KeystoreSecretStore(app)

    /** Карточки роутеров и активный профиль. */
    val profiles = ProfileRepository(database.profileDao(), secrets, preferences)

    /** Расписания профилей. */
    val schedules = ScheduleRepository(database.scheduleDao())

    /** Журнал операций. */
    val logs = LogRepository(database.logDao())

    /** Реестр драйверов роутеров (сейчас H734GP). */
    val drivers = RouterDriverRegistry(app)

    /** Wi-Fi: событие появления сети, SSID, привязанные сокеты. */
    val wifiPresence = WifiPresence(app)

    /** Автоподключение через WifiNetworkSuggestion и «пинок» сканированию. */
    val wifiAutoConnect = WifiAutoConnect(app)

    /** Координатор операций: отмена, ожидание без таймаута, логи. */
    val coordinator = OperationCoordinator(
        context = app,
        profiles = profiles,
        drivers = drivers,
        wifiPresence = wifiPresence,
        wifiAutoConnect = wifiAutoConnect,
    )

    /** Планировщик расписания (AlarmManager). */
    val scheduleManager = ScheduleManager(app, schedules, profiles)

    /** Отладочная симуляция сценариев (только при включённом отладочном режиме владельца). */
    val simulation = DebugSimulation()

    /**
     * Одноразовая миграция старых SharedPreferences в Room/DataStore/Keystore и гарантия
     * существования активного профиля. Вызывается до первого обращения UI к данным.
     */
    fun initialize() {
        runBlocking {
            LegacyMigration(app, database, preferences, secrets).run()
            profiles.ensureInitialized()
        }
    }
}

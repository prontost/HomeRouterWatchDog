package ru.pront.routercontrol.data.migration

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import ru.pront.routercontrol.data.db.AppDatabase
import ru.pront.routercontrol.data.db.OperationLogEntity
import ru.pront.routercontrol.data.db.RouterProfile
import ru.pront.routercontrol.data.db.ScheduleActionEntity
import ru.pront.routercontrol.data.prefs.AppPreferences
import ru.pront.routercontrol.data.secrets.RouterCredentials
import ru.pront.routercontrol.data.secrets.SecretStore
import ru.pront.routercontrol.schedule.RepeatMode
import ru.pront.routercontrol.schedule.ScheduleOperation
import ru.pront.routercontrol.schedule.ScheduleTime

/**
 * Одноразовая миграция данных старой версии приложения в новую архитектуру.
 *
 * Что и куда переносится:
 * - `router_settings` → карточка `RouterProfile` в Room (адрес, SSID, интервалы; старый таймаут
 *   перезагрузки намеренно отбрасывается — в новой версии его нет);
 * - `router_secrets` → `KeystoreSecretStore` (шифруется; после проверки, что зашифрованные
 *   значения читаются обратно, старый plaintext-файл удаляется с устройства);
 * - `router_schedule` → таблица `schedule_actions` с привязкой к первому профилю;
 * - `operation_log` → таблица `operation_logs` с привязкой к первому профилю.
 *
 * Флаг в отдельном SharedPreferences гарантирует, что миграция выполняется ровно один раз
 * и не перезатирает данные, если пользователь вернётся к старой версии и обратно.
 */
class LegacyMigration(
    context: Context,
    private val db: AppDatabase,
    private val appPrefs: AppPreferences,
    private val secrets: SecretStore,
) {
    private val app = context.applicationContext
    private val migrationPrefs: SharedPreferences =
        app.getSharedPreferences(MIGRATION_PREFS, Context.MODE_PRIVATE)

    /** Выполняет миграцию, если она ещё не выполнялась, и гарантирует наличие профиля. */
    suspend fun run() {
        // Флаг в SharedPreferences гарантирует однократность: повторный запуск не дублирует данные.
        val alreadyMigrated = migrationPrefs.getBoolean(KEY_DONE, false)
        if (!alreadyMigrated) {
            migrateIfNeeded()
            migrationPrefs.edit().putBoolean(KEY_DONE, true).commit()
        } else {
            // Для установок, мигрированных прежней версией: убираем оставшийся plaintext-секрет.
            cleanupLegacySecretsIfSafe()
        }
        ensureDefaultProfile()
    }

    /**
     * Удаляет старый plaintext-файл `router_secrets`, если миграция уже завершена и в базе
     * есть карточка: приложение давно использует только зашифрованное хранилище Keystore.
     */
    private suspend fun cleanupLegacySecretsIfSafe() {
        if (db.profileDao().count() == 0) return
        val legacy = app.getSharedPreferences(OLD_SECRETS, Context.MODE_PRIVATE)
        if (legacy.all.isNotEmpty()) {
            app.deleteSharedPreferences(OLD_SECRETS)
        }
    }

    /** Переносит старые настройки, если в базе ещё нет ни одной карточки. */
    private suspend fun migrateIfNeeded() {
        // Если карточки уже есть, миграция не нужна (например, чистая установка v2).
        if (db.profileDao().count() > 0) return

        val settings = app.getSharedPreferences(OLD_SETTINGS, Context.MODE_PRIVATE)
        val oldSecrets = app.getSharedPreferences(OLD_SECRETS, Context.MODE_PRIVATE)
        val schedule = app.getSharedPreferences(OLD_SCHEDULE, Context.MODE_PRIVATE)
        val log = app.getSharedPreferences(OLD_LOG, Context.MODE_PRIVATE)

        // Читаем старые настройки с защитой от пустых/битых значений и старых диапазонов.
        val baseUrl = settings.getString("base_url", RouterProfile.DEFAULT_BASE_URL)
            ?.trim().orEmpty().ifEmpty { RouterProfile.DEFAULT_BASE_URL }.trimEnd('/')
        val wifiSsid = settings.getString("wifi_ssid", "").orEmpty().trim()
        val pollIntervalMs = settings.getInt("poll_interval_ms", RouterProfile.DEFAULT_POLL_INTERVAL_MS)
            .coerceIn(RouterProfile.POLL_INTERVAL_RANGE_MS)
        val connectTimeoutSec = settings.getInt("connect_timeout_sec", RouterProfile.DEFAULT_CONNECT_TIMEOUT_SEC)
            .coerceIn(RouterProfile.CONNECT_TIMEOUT_RANGE_SEC)
        val readTimeoutSec = settings.getInt("read_timeout_sec", RouterProfile.DEFAULT_READ_TIMEOUT_SEC)
            .coerceIn(RouterProfile.READ_TIMEOUT_RANGE_SEC)

        // Создаём первую карточку роутера и делаем её активной.
        val profileId = db.profileDao().insert(
            RouterProfile(
                name = "Домашний H734GP",
                driverId = RouterProfile.DEFAULT_DRIVER_ID,
                baseUrl = baseUrl,
                wifiSsid = wifiSsid,
                pollIntervalMs = pollIntervalMs,
                wifiNudgeIntervalSec = RouterProfile.DEFAULT_NUDGE_INTERVAL_SEC,
                heartbeatMinutes = RouterProfile.DEFAULT_HEARTBEAT_MINUTES,
                connectTimeoutSec = connectTimeoutSec,
                readTimeoutSec = readTimeoutSec,
            )
        )
        appPrefs.setActiveProfileId(profileId)

        // Секреты переносим в Keystore и сразу проверяем обратное чтение: только если
        // зашифрованная копия совпадает с исходной, удаляем plaintext-файл с устройства.
        val oldCredentials = RouterCredentials(
            username = oldSecrets.getString("username", "").orEmpty(),
            password = oldSecrets.getString("password", "").orEmpty(),
            wifiPassword = oldSecrets.getString("wifi_password", "").orEmpty(),
        )
        secrets.save(profileId, oldCredentials)
        if (secrets.load(profileId) == oldCredentials) {
            app.deleteSharedPreferences(OLD_SECRETS)
        }

        // Переносим расписание и журнал, привязывая их к созданной карточке.
        migrateSchedule(schedule, profileId)
        migrateLog(log, profileId)
    }

    /** Если карточек нет вообще (чистая установка), создаёт одну карточку H734GP по умолчанию. */
    private suspend fun ensureDefaultProfile() {
        if (db.profileDao().count() > 0) return
        val id = db.profileDao().insert(RouterProfile())
        appPrefs.setActiveProfileId(id)
    }

    /** Переносит JSON-массив старых действий расписания. */
    private suspend fun migrateSchedule(prefs: SharedPreferences, profileId: Long) {
        // Старое расписание — JSON-массив; при отсутствии/поломке просто пропускаем.
        val raw = prefs.getString("actions_json", null) ?: return
        if (raw.isBlank()) return
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return
        // Каждый элемент переносим в строку schedule_actions с привязкой к profileId.
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val operation = runCatching {
                ScheduleOperation.valueOf(obj.optString("operation"))
            }.getOrNull() ?: continue
            val repeat = runCatching {
                RepeatMode.valueOf(obj.optString("repeat", RepeatMode.DAILY.name))
            }.getOrDefault(RepeatMode.DAILY)
            // Дни недели в Room хранятся CSV-строкой 1..7.
            val days = obj.optJSONArray("days")
            val daysCsv = buildString {
                if (days != null) {
                    for (j in 0 until days.length()) {
                        val day = days.optInt(j, -1)
                        if (day in 1..7) {
                            if (isNotEmpty()) append(',')
                            append(day)
                        }
                    }
                }
            }
            db.scheduleDao().insert(
                ScheduleActionEntity(
                    profileId = profileId,
                    operation = operation.name,
                    hour = obj.optInt("hour", 0).coerceIn(0, 23),
                    minute = obj.optInt("minute", 0).coerceIn(0, 59),
                    repeatMode = repeat.name,
                    daysOfWeek = daysCsv,
                    intervalMinutes = obj.optInt("interval", 60).coerceIn(
                        ScheduleTime.MIN_INTERVAL_MINUTES,
                        ScheduleTime.MAX_INTERVAL_MINUTES,
                    ),
                    anchorMillis = obj.optLong("anchor", 0L),
                )
            )
        }
    }

    /** Переносит JSON-массив старых записей журнала. */
    private suspend fun migrateLog(prefs: SharedPreferences, profileId: Long) {
        // Старый журнал — JSON-массив {t: "HH:mm:ss", m: "текст"}.
        val raw = prefs.getString("entries_json", null) ?: return
        if (raw.isBlank()) return
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return
        // Переносим записи в operation_logs; timeMillis неизвестен — оставляем 0.
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val text = obj.optString("m")
            if (text.isEmpty()) continue
            val timeText = obj.optString("t")
            db.logDao().insert(
                OperationLogEntity(
                    profileId = profileId,
                    timeMillis = 0L,
                    timeText = timeText,
                    text = text,
                )
            )
        }
    }

    private companion object {
        /** Файл SharedPreferences с флагом завершённой миграции. */
        const val MIGRATION_PREFS = "app_migration"
        const val KEY_DONE = "legacy_migration_v2_done"
        const val OLD_SETTINGS = "router_settings"
        const val OLD_SECRETS = "router_secrets"
        const val OLD_SCHEDULE = "router_schedule"
        const val OLD_LOG = "operation_log"
    }
}

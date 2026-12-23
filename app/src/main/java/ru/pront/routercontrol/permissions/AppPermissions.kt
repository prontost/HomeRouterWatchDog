package ru.pront.routercontrol.permissions

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import ru.pront.routercontrol.schedule.ScheduleManager

/**
 * Централизованный план разрешений и системных настроек приложения.
 *
 * Зачем отдельный объект:
 * - раньше разрешения запрашивались в разных местах (уведомления — при добавлении расписания,
 *   Wi-Fi — в настройках, точные будильники/батарея — кнопкой в карточке расписания), из-за
 *   чего первое использование могло начаться без части необходимых доступов;
 * - теперь единый список шагов проверяется при входе на главный экран и перед запуском
 *   действий, а UI лишь показывает понятные пояснения и открывает системные экраны;
 * - чистый расчёт [missingSteps] не зависит от Android API и покрыт JVM-тестом.
 */
object AppPermissions {
    /** Минимальный API, на котором точные будильники требуют отдельного разрешения. */
    const val API_EXACT_ALARMS = 31

    /** API 33+, где появились runtime-разрешения на уведомления и Wi-Fi рядом. */
    const val API_WIFI_RUNTIME = 33

    /**
     * Этапы выдачи разрешений в порядке, в котором их удобно проходить пользователю.
     * Runtime-разрешения запрашиваются одним системным диалогом, остальные открывают
     * соответствующие системные экраны настроек.
     */
    enum class Step {
        /** Геолокация и (на Android 13+) устройства поблизости и уведомления. */
        RUNTIME,

        /** Точные будильники для расписания (Android 12+). */
        EXACT_ALARMS,

        /** Исключение приложения из оптимизации батареи, чтобы фон не задерживался. */
        BATTERY_OPTIMIZATION,

        /** Системная геолокация включена — без неё Android не отдаёт список Wi-Fi. */
        LOCATION_SERVICES,
    }

    /**
     * Снимок состояния всех нужных разрешений и переключателей.
     * Поля-флаги на старых API считаются уже выполненными, если таких разрешений там нет.
     */
    data class Snapshot(
        val sdkInt: Int,
        val fineLocation: Boolean,
        val coarseLocation: Boolean,
        val nearbyWifi: Boolean,
        val notifications: Boolean,
        val exactAlarms: Boolean,
        val ignoringBatteryOptimizations: Boolean,
        val locationEnabled: Boolean,
    )

    /**
     * Читает фактическое состояние разрешений и системных настроек устройства.
     * Использует только штатные проверки Android и [ScheduleManager], без обходных флагов.
     */
    fun snapshot(context: Context): Snapshot {
        // Работаем с application-контекстом: проверка не зависит от конкретной Activity.
        val app = context.applicationContext
        val sdk = Build.VERSION.SDK_INT
        // Локальная функция избавляет от повторов проверки runtime-разрешений.
        fun granted(permission: String): Boolean =
            app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        return Snapshot(
            sdkInt = sdk,
            fineLocation = granted(Manifest.permission.ACCESS_FINE_LOCATION),
            coarseLocation = granted(Manifest.permission.ACCESS_COARSE_LOCATION),
            // На Android 13+ доступ к Wi-Fi закрыт отдельным runtime-разрешением.
            nearbyWifi = sdk < API_WIFI_RUNTIME ||
                granted(Manifest.permission.NEARBY_WIFI_DEVICES),
            // До Android 13 уведомления не требуют runtime-разрешения.
            notifications = sdk < API_WIFI_RUNTIME ||
                granted(Manifest.permission.POST_NOTIFICATIONS),
            exactAlarms = ScheduleManager.canScheduleExactAlarms(app),
            ignoringBatteryOptimizations = ScheduleManager.isIgnoringBatteryOptimizations(app),
            locationEnabled = isLocationEnabled(app),
        )
    }

    /**
     * Список недостающих runtime-разрешений для текущего состояния.
     * Возвращаются именно строки Manifest-разрешений, чтобы передать их в системный запрос.
     */
    fun missingRuntimePermissions(state: Snapshot): List<String> = buildList {
        // Точная геолокация нужна для сканирования Wi-Fi; приблизительная запрашивается
        // вместе с ней, чтобы Android не оставил группу частично выданной.
        if (!state.fineLocation) add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (!state.coarseLocation) add(Manifest.permission.ACCESS_COARSE_LOCATION)
        // На Android 13+ добавляем доступ к Wi-Fi рядом и уведомления о ходе операций.
        if (state.sdkInt >= API_WIFI_RUNTIME && !state.nearbyWifi) {
            add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }
        if (state.sdkInt >= API_WIFI_RUNTIME && !state.notifications) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /**
     * Полный упорядоченный план недостающих шагов.
     * Сначала runtime-диалог, затем специальные доступы, затем системный переключатель
     * геолокации; на Android 11 шаг точных будильников автоматически пропускается.
     */
    fun missingSteps(state: Snapshot): List<Step> = buildList {
        if (missingRuntimePermissions(state).isNotEmpty()) add(Step.RUNTIME)
        if (state.sdkInt >= API_EXACT_ALARMS && !state.exactAlarms) add(Step.EXACT_ALARMS)
        if (!state.ignoringBatteryOptimizations) add(Step.BATTERY_OPTIMIZATION)
        if (!state.locationEnabled) add(Step.LOCATION_SERVICES)
    }

    /** Все ли необходимые разрешения и переключатели уже выданы. */
    fun isComplete(context: Context): Boolean = missingSteps(snapshot(context)).isEmpty()

    /**
     * Короткие подписи для баннера на главном экране и диалогов.
     * Пользователь видит, чего именно не хватает, а не общее «нужны разрешения».
     */
    fun missingLabels(state: Snapshot): List<String> = buildList {
        if (!state.fineLocation || !state.coarseLocation) {
            add("геолокация — список Wi-Fi и имя сети")
        }
        if (state.sdkInt >= API_WIFI_RUNTIME && !state.nearbyWifi) {
            add("устройства поблизости — доступ к Wi-Fi")
        }
        if (state.sdkInt >= API_WIFI_RUNTIME && !state.notifications) {
            add("уведомления — ход операций")
        }
        if (state.sdkInt >= API_EXACT_ALARMS && !state.exactAlarms) {
            add("точные будильники — запуск расписания вовремя")
        }
        if (!state.ignoringBatteryOptimizations) {
            add("работа в фоне — без экономии батареи")
        }
        if (!state.locationEnabled) add("включённая геолокация — поиск Wi-Fi")
    }

    /**
     * Подробные пояснения для системного запроса runtime-разрешений.
     * Список строится по фактически недостающим разрешениям, поэтому на A30 и S23+
     * тексты отличаются только тем, что действительно требуется на этом API.
     */
    fun runtimeDescriptions(state: Snapshot): List<String> = buildList {
        if (!state.fineLocation || !state.coarseLocation) {
            add(
                "геолокация («При использовании» и «Точно») — список Wi-Fi и имя текущей сети"
            )
        }
        if (state.sdkInt >= API_WIFI_RUNTIME && !state.nearbyWifi) {
            add("устройства поблизости — доступ к Wi-Fi на Android 13+")
        }
        if (state.sdkInt >= API_WIFI_RUNTIME && !state.notifications) {
            add("уведомления — ход выполнения операций")
        }
    }

    /** Включена ли геолокация в системе — без неё Android не возвращает список Wi-Fi сетей. */
    private fun isLocationEnabled(context: Context): Boolean {
        val lm = context.getSystemService(LocationManager::class.java) ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lm.isLocationEnabled
        } else {
            // На Android 8 проверяем хотя бы один из системных провайдеров.
            @Suppress("DEPRECATION")
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                @Suppress("DEPRECATION")
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
    }
}

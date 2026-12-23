package ru.pront.routercontrol.permissions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM-тесты плана разрешений: порядок шагов и различия между Android 11 (API 30)
 * и Android 13+ (API 33+). Проверяют, что мастер не требует несуществующих
 * разрешений на старых версиях и пропускает уже выданные доступы.
 */
class AppPermissionsTest {
    /** Снимок «всё выдано» для заданного API, от которого тесты меняют нужные поля. */
    private fun complete(sdkInt: Int) = AppPermissions.Snapshot(
        sdkInt = sdkInt,
        fineLocation = true,
        coarseLocation = true,
        nearbyWifi = true,
        notifications = true,
        exactAlarms = true,
        ignoringBatteryOptimizations = true,
        locationEnabled = true,
    )

    /** При полностью выданных разрешениях список шагов пуст на обоих целевых API. */
    @Test
    fun completeStateHasNoSteps() {
        assertTrue(AppPermissions.missingSteps(complete(30)).isEmpty())
        assertTrue(AppPermissions.missingSteps(complete(36)).isEmpty())
    }

    /** Android 11: достаточно runtime-геолокации; точные будильники не требуются. */
    @Test
    fun android11SkipsExactAlarmStep() {
        val state = complete(30).copy(
            fineLocation = false,
            coarseLocation = false,
            exactAlarms = false,
        )
        assertEquals(
            listOf(AppPermissions.Step.RUNTIME),
            AppPermissions.missingSteps(state),
        )
    }

    /** Android 12+: без точных будильников шаг появляется сразу после runtime-доступа. */
    @Test
    fun android12RequiresExactAlarmStep() {
        val state = complete(31).copy(exactAlarms = false)
        assertEquals(
            listOf(AppPermissions.Step.EXACT_ALARMS),
            AppPermissions.missingSteps(state),
        )
        assertEquals(
            listOf(AppPermissions.Step.RUNTIME, AppPermissions.Step.EXACT_ALARMS),
            AppPermissions.missingSteps(state.copy(fineLocation = false)),
        )
    }

    /** Android 13+: уведомления и Wi-Fi рядом входят в общий runtime-запрос, а батарея и геолокация — после. */
    @Test
    fun android13RuntimeRequestIncludesNearbyAndNotifications() {
        val state = complete(33).copy(
            nearbyWifi = false,
            notifications = false,
            ignoringBatteryOptimizations = false,
            locationEnabled = false,
        )
        val runtime = AppPermissions.missingRuntimePermissions(state)
        assertEquals(2, runtime.size)
        assertTrue(runtime.any { it.endsWith("NEARBY_WIFI_DEVICES") })
        assertTrue(runtime.any { it.endsWith("POST_NOTIFICATIONS") })
        assertEquals(
            listOf(
                AppPermissions.Step.RUNTIME,
                AppPermissions.Step.BATTERY_OPTIMIZATION,
                AppPermissions.Step.LOCATION_SERVICES,
            ),
            AppPermissions.missingSteps(state),
        )
    }
}

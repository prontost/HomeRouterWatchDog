package ru.pront.routercontrol.router

import android.content.Context
import ru.pront.routercontrol.router.h734gp.H734GpDriver

/**
 * Реестр драйверов роутеров.
 *
 * Зачем нужен:
 * - карточка профиля хранит только строковый `driverId`; реестр превращает его в реализацию;
 * - при добавлении новой модели достаточно зарегистрировать драйвер здесь — UI, координатор
 *   и расписание не меняются;
 * - сейчас драйвер один (H734GP), но интерфейс выбора уже работает с реестром.
 */
class RouterDriverRegistry(context: Context) {
    /** Application-контекст для доступа к assets драйверов. */
    private val app = context.applicationContext

    /** Все известные драйверы. Список пополняется по мере поддержки новых моделей. */
    private val drivers: List<RouterDriver> = listOf(H734GpDriver(app.assets))

    /** Находит драйвер по id; null — профиль ссылается на неизвестный драйвер. */
    fun byId(id: String): RouterDriver? = drivers.firstOrNull { it.id == id }

    /** Список драйверов для UI/диагностики. */
    fun all(): List<RouterDriver> = drivers
}

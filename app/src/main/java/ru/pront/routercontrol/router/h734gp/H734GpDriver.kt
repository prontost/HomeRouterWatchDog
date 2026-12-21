package ru.pront.routercontrol.router.h734gp

import android.content.res.AssetManager
import ru.pront.routercontrol.router.DriverContext
import ru.pront.routercontrol.router.RouterConnection
import ru.pront.routercontrol.router.RouterDriver
import ru.pront.routercontrol.router.h734gp.captcha.CaptchaAssets
import ru.pront.routercontrol.router.h734gp.captcha.CaptchaSolver

/**
 * Драйвер роутера SK Broadband H734GP (прошивка 1.10.01).
 *
 * Почему капча и её шаблоны принадлежат драйверу:
 * - у другой модели роутера капчи может не быть вовсе или она будет другой;
 * - шаблоны `captcha_templates.json` (29 глифов, 152 проверенных образца) — часть протокола
 *   именно этой модели, а не общеприложенческая функция;
 * - драйвер лениво загружает шаблоны один раз за процесс и переиспользует распознаватель.
 */
class H734GpDriver(private val assets: AssetManager) : RouterDriver {
    /** Идентификатор драйвера для `RouterProfile.driverId`. */
    override val id: String = ID

    /** Имя модели для журнала и диагностики. */
    override val displayName: String = "SK Broadband H734GP"

    /** Ленивая инициализация: шаблоны читаются только при первом реальном обращении к роутеру. */
    private val solver: CaptchaSolver by lazy {
        CaptchaSolver(CaptchaAssets.load(assets))
    }

    /** Создаёт соединение для конкретного профиля; сокет-фабрика приходит из контекста. */
    override fun open(context: DriverContext): RouterConnection = H734GpConnection(context, solver)

    companion object {
        /** Идентификатор, который хранится в `RouterProfile.driverId`. */
        const val ID = "h734gp"
    }
}

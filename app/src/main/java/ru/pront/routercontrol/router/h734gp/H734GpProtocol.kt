package ru.pront.routercontrol.router.h734gp

import ru.pront.routercontrol.router.RouterStatus
import ru.pront.routercontrol.router.WanMode

// Протокол веб-интерфейса H734GP: разбор HTML и тело формы WAN.
// Модели состояния и исключения живут в router/RouterModels.kt, чтобы координатор
// операций не зависел от конкретной модели роутера.

/**
 * Разбор HTML веб-интерфейса H734GP. Без Android API — тестируется на JVM.
 */
object RouterHtml {
    // Регулярные выражения вынесены в поля объекта: компилируются один раз,
    // а не на каждый разбор страницы роутера.
    /** Все теги `<input ...>` (имя/значение атрибутов разбираются отдельно). */
    private val INPUT_TAG = Regex("<input\\b[^>]*>", RegexOption.IGNORE_CASE)

    /** Атрибут тега: поддерживает двойные/одинарные кавычки и некавыченные значения. */
    private val ATTR = Regex(
        "([a-zA-Z_:][-a-zA-Z0-9_:.]*)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'=<>`]+))"
    )

    /** Признак отключённого поля (атрибут disabled без значения или со значением). */
    private val DISABLED_ATTR = Regex("(^|\\s)disabled(\\s|=|/|$)", RegexOption.IGNORE_CASE)

    /** Форма входа `formLogin` целиком — из неё берутся скрытые поля. */
    private val LOGIN_FORM = Regex(
        "<form\\b[^>]*name\\s*=\\s*[\"']?formLogin[\"']?[^>]*>([\\s\\S]*?)</form>",
        RegexOption.IGNORE_CASE,
    )

    /** Переменная `wan_connection` в JS-блоке first.asp. */
    private val WAN_CONNECTION = Regex("var\\s+wan_connection\\s*=\\s*(\\d+)")

    /** Токен капчи в JS-строке captcha.asp. */
    private val CAPTCHA_TOKEN = Regex(
        "captcha_token[\\s\\S]{0,400}?value\\s*=\\s*[`'\"]([0-9A-Fa-f]{16,64})[`'\"]"
    )

    /** Запасной поиск 20-символьного hex-токена, если JS-обёртка изменилась. */
    private val TOKEN_FALLBACK = Regex("\\b[0-9A-F]{20}\\b")

    /** Поля, которые браузер отправляет в зашифрованном виде или отдельно — их пропускаем. */
    private val SKIP_LOGIN_FIELDS = setOf(
        "id", "passwd", "captcha_code",
        "enc_id", "enc_pwd", "enc_captcha_code", "captcha_token",
    )

    /** Типы input, которые браузер не отправляет как текстовые поля формы. */
    private val UNSUPPORTED_INPUT_TYPES = setOf(
        "submit", "button", "reset", "image", "file", "checkbox", "radio",
    )

    /** Разбирает атрибуты одного тега в карту «имя в нижнем регистре → значение». */
    private fun attrs(tag: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        for (m in ATTR.findAll(tag)) {
            val name = m.groupValues[1].lowercase()
            val value = m.groupValues[2].ifEmpty { m.groupValues[3].ifEmpty { m.groupValues[4] } }
            map[name] = value
        }
        return map
    }

    /**
     * Поля формы formLogin, которые браузер отправляет на /goform/formLogin как есть
     * (скрытые/readonly поля страницы). Видимые id/passwd/captcha_code JS отключает и
     * вместо них отправляет enc_id/enc_pwd/enc_captcha_code — их добавляет H734GpConnection.
     */
    fun parseLoginBaseFields(html: String): List<Pair<String, String>>? {
        val form = LOGIN_FORM.find(html) ?: return null
        val body = form.groupValues[1]
        val out = ArrayList<Pair<String, String>>()
        for (m in INPUT_TAG.findAll(body)) {
            val tag = m.value
            val a = attrs(tag)
            val name = a["name"]?.trim().orEmpty()
            if (name.isEmpty()) continue
            if (name in SKIP_LOGIN_FIELDS) continue
            if (DISABLED_ATTR.containsMatchIn(tag)) continue
            val type = (a["type"] ?: "text").lowercase()
            if (type in UNSUPPORTED_INPUT_TYPES) continue
            val value = a["value"]?.trim() ?: ""
            out.add(name to value)
        }
        return out
    }

    /** Значение первого <input name=...> на странице (например, mode или wan_ip). */
    fun findInputValue(html: String, name: String): String? {
        for (m in INPUT_TAG.findAll(html)) {
            val a = attrs(m.value)
            if (a["name"]?.trim().equals(name, ignoreCase = true)) {
                return a["value"]?.trim() ?: ""
            }
        }
        return null
    }

    /**
     * Состояние роутера по странице first.asp (доступна без авторизации).
     * Возвращает null, если страница не похожа на first.asp.
     */
    fun parseStatus(html: String): RouterStatus? {
        val wan = WAN_CONNECTION.find(html)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val mode = findInputValue(html, "mode").orEmpty()
        val wanIp = findInputValue(html, "wan_ip").orEmpty()
        return RouterStatus(wanConnection = wan, mode = mode, wanIp = wanIp)
    }

    /** Токен капчи из страницы /captcha.asp (JS в iframe кладёт его в captcha_token родителя). */
    fun parseCaptchaToken(captchaAspHtml: String): String? {
        CAPTCHA_TOKEN.find(captchaAspHtml)?.let { return it.groupValues[1] }
        TOKEN_FALLBACK.find(captchaAspHtml)?.let { return it.value }
        return null
    }
}

/**
 * Тело POST /goform/formWanTcpipSetup, снятое с реального сохранения формы H734GP (fw 1.10.01).
 * Меняется только wanType: autoIp (интернет включён) / fixedIp (интернет выключен).
 * save_only = "저장" в EUC-KR (%C0%FA%C0%E5) — как отправляет сам роутер.
 */
fun buildWanSetupBody(target: WanMode): String = buildString {
    append("wanType=").append(target.apiValue)
    append("&hostName=H734GP%2FNAT%2FNA")
    append("&wan_ip=172.2.1.1")
    append("&wan_mask=255.255.255.0")
    append("&wan_gateway=172.2.1.254")
    append("&jumboMtuSize=9000")
    append("&dhcpMtuSize=1500")
    append("&fixedIpMtuSize=1500")
    append("&dnsMode=dnsManual")
    append("&dns2=")
    append("&cmd=save_only")
    append("&submit-url=%2Ftcpipwan.asp")
    append("&save_only=%C0%FA%C0%E5")
}

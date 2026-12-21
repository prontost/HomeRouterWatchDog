package ru.pront.routercontrol.router.h734gp

import android.graphics.BitmapFactory
import android.util.Base64
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import ru.pront.routercontrol.router.CaptchaException
import ru.pront.routercontrol.router.DriverContext
import ru.pront.routercontrol.router.HttpTrace
import ru.pront.routercontrol.router.LoginException
import ru.pront.routercontrol.router.RouterConnection
import ru.pront.routercontrol.router.RouterException
import ru.pront.routercontrol.router.RouterStatus
import ru.pront.routercontrol.router.RouterUnavailableException
import ru.pront.routercontrol.router.WanMode
import ru.pront.routercontrol.router.h734gp.captcha.CaptchaSolution
import ru.pront.routercontrol.router.h734gp.captcha.CaptchaSolver
import java.io.IOException
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * HTTP-соединение с веб-интерфейсом H734GP (SK Broadband, прошивка 1.10.01).
 *
 * Зачем класс:
 * - инкапсулирует весь протокол конкретного роутера: first.asp, вход с капчей, форму WAN,
 *   перезагрузку; снаружи виден только интерфейс [RouterConnection];
 * - капча распознаётся здесь же: `CaptchaSolver` передаётся только этим драйвером,
 *   общеприложенческого распознавателя нет;
 * - каждый запрос трассируется ([HttpTrace]) для журнала и зондов: метод, путь, код, время;
 * - сессия роутера живёт ~10 минут, поэтому вход выполняется заново перед каждой операцией.
 *
 * Сокеты создаются фабрикой из [DriverContext], привязанной к Wi-Fi роутера, чтобы запросы
 * к 192.168.35.1 шли через Wi-Fi даже при отсутствии интернета в этой сети.
 */
class H734GpConnection(
    private val context: DriverContext,
    private val solver: CaptchaSolver,
) : RouterConnection {
    private val base: String = context.profile.baseUrl.trim().trimEnd('/')
    private val cookieJar = MemoryCookieJar()
    private var lastTrace: HttpTrace? = null

    /** Основной клиент: используется для входа, формы WAN и загрузки страниц. */
    private val client: OkHttpClient = OkHttpClient.Builder()
        .socketFactory(context.socketFactory)
        .cookieJar(cookieJar)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(context.profile.connectTimeoutSec.toLong(), TimeUnit.SECONDS)
        .readTimeout(context.profile.readTimeoutSec.toLong(), TimeUnit.SECONDS)
        .writeTimeout(WRITE_TIMEOUT_SEC.toLong(), TimeUnit.SECONDS)
        // Встроенный веб-сервер роутера (webs/2.5.0, HTTP/1.0) иногда обрывает соединение;
        // разрешаем OkHttp повторить запрос на новом соединении.
        .retryOnConnectionFailure(true)
        .build()

    /** Короткий общий таймаут для опроса first.asp, чтобы одна попытка не «съедала» ожидание. */
    private val statusClient: OkHttpClient = client.newBuilder()
        .callTimeout(STATUS_CALL_TIMEOUT_SEC.toLong(), TimeUnit.SECONDS)
        .build()

    /** Перезагрузка может оборвать соединение — не ждём ответ дольше 8 секунд. */
    private val rebootClient: OkHttpClient = client.newBuilder()
        .callTimeout(REBOOT_CALL_TIMEOUT_SEC.toLong(), TimeUnit.SECONDS)
        .build()

    init {
        requireNotNull(base.toHttpUrlOrNull()) { "Некорректный адрес роутера: $base" }
    }

    // ---------------------------------------------------------------- status

    /**
     * GET /first.asp — доступен без авторизации и содержит режим/состояние соединения.
     * Время ответа и код пишутся в журнал одной конкретной строкой.
     */
    override suspend fun fetchStatus(): RouterStatus {
        // Короткий callTimeout защищает ожидание: одна неудачная попытка не блокирует цикл.
        val response = try {
            execute(statusClient, request("/first.asp").build(), "/first.asp")
        } catch (e: IOException) {
            throw RouterUnavailableException(connectionErrorText(), e)
        }
        response.use { r ->
            // Любой не-2xx ответ трактуем как недоступность для ожидания/статуса.
            if (!r.isSuccessful) throw RouterUnavailableException("Роутер ответил HTTP ${r.code}")
            val html = decodeEucKr(r.body?.bytes() ?: ByteArray(0))
            val status = RouterHtml.parseStatus(html)
                ?: throw RouterUnavailableException("Не удалось разобрать ответ роутера")
            context.log("Роутер отвечает: ${lastTrace?.describe() ?: "HTTP GET /first.asp"}")
            return status
        }
    }

    // ----------------------------------------------------------------- login

    /**
     * Вход в веб-интерфейс: first.asp (поля формы) → captcha.asp (токен) →
     * captcha.bmp (картинка, распознаём локально) → POST /goform/formLogin.
     * До 3 попыток; при неудаче с капчей запрашивается новая.
     */
    override suspend fun login(onDetail: suspend (String) -> Unit) {
        // Чистим куки прошлой сессии: роутер живёт с новой сессией после перезагрузки.
        cookieJar.clear()
        var lastFailure = "Не удалось войти в веб-интерфейс роутера"

        // До трёх попыток: при неудачном распознавании капчи берём новую картинку.
        for (attempt in 1..MAX_LOGIN_ATTEMPTS) {
            // 1. Страница входа: скрытые поля формы и текущее состояние WAN.
            onDetail("Загрузка страницы входа")
            val firstHtml = getPage("/first.asp")
            val baseFields = RouterHtml.parseLoginBaseFields(firstHtml)
                ?: throw LoginException("На странице входа не найдена форма входа")
            val current = RouterHtml.parseStatus(firstHtml)
            val linkStatus = if (current == null || current.isOnline) "Connected" else "Disconnected"

            // 2. Токен капчи и картинка BMP (запрос с dummy, чтобы не получить кэш).
            onDetail("Получение капчи")
            val captchaHtml = getPage("/captcha.asp")
            val token = RouterHtml.parseCaptchaToken(captchaHtml)
                ?: throw CaptchaException("Не удалось получить токен капчи")
            val image = getBytes("/captcha/captcha.bmp?dummy=${System.currentTimeMillis()}")

            // 3. Локальное распознавание; при неудаче — новая капча без отправки пароля.
            onDetail("Распознавание капчи")
            val answer = recognizeCaptcha(image)
            if (answer == null) {
                lastFailure = "Не удалось распознать капчу"
                context.log("Капча не распознана (попытка $attempt из $MAX_LOGIN_ATTEMPTS), запрашиваю новую")
                delay(RETRY_PAUSE_MS)
                continue
            }

            // 4. Отправка формы: базовые поля + Base64 логина/пароля/капчи + токен.
            onDetail("Отправка логина и пароля")
            val form = FormBody.Builder()
            for ((name, value) in baseFields) {
                form.add(name, if (name == "link_status") linkStatus else value)
            }
            form.add("enc_id", btoa(context.credentials.username))
            form.add("enc_pwd", btoa(context.credentials.password))
            form.add("enc_captcha_code", btoa(answer.lowercase()))
            form.add("captcha_token", token)

            val loginRequest = request("/goform/formLogin")
                .post(form.build())
                .header("Origin", base)
                .header("Referer", url("/first.asp"))
                .build()
            // Сетевой сбой на входе лечится одной повторной попыткой того же запроса.
            val response = try {
                val firstTry = runCatching { execute(client, loginRequest, "/goform/formLogin") }
                firstTry.getOrElse { error ->
                    if (error !is IOException) throw error
                    context.log("Сбой сети при входе (${error.javaClass.simpleName}: ${error.message.orEmpty()}), повторяю запрос")
                    delay(RETRY_PAUSE_MS)
                    execute(client, loginRequest, "/goform/formLogin")
                }
            } catch (e: IOException) {
                context.log("Сбой сети при входе (${e.javaClass.simpleName}: ${e.message.orEmpty()})")
                throw RouterUnavailableException("Связь с роутером прервалась при входе", e)
            }

            // Успешный вход H734GP отмечает редиректом на home.asp.
            response.use { r ->
                val location = r.header("Location").orEmpty()
                if (r.code in 300..399 && location.contains("home.asp", ignoreCase = true)) {
                    context.log("Вход выполнен (сессия роутера открыта)")
                    return
                }
                // 200 с формой входа — отказ (неверный пароль/капча) или временная блокировка.
                if (r.code in 200..299) {
                    val html = decodeEucKr(r.body?.bytes() ?: ByteArray(0))
                    if (html.contains("formLogin")) {
                        val blocked = parseBlockedSeconds(r.headers("Set-Cookie"))
                        if (blocked > 0) {
                            throw LoginException(
                                "Слишком много неудачных попыток входа. Повторите через $blocked с.",
                                blocked,
                            )
                        }
                        lastFailure = "Роутер отклонил вход: неверный логин, пароль или капча"
                    } else {
                        lastFailure = "Неожиданный ответ роутера при входе (HTTP ${r.code})"
                    }
                } else {
                    lastFailure = "Неожиданный ответ роутера при входе (HTTP ${r.code})"
                }
                context.log("Вход не выполнен, попытка $attempt из $MAX_LOGIN_ATTEMPTS: HTTP ${r.code}")
            }
            if (attempt < MAX_LOGIN_ATTEMPTS) delay(RETRY_PAUSE_MS)
        }
        throw LoginException(lastFailure)
    }

    // -------------------------------------------------------------- wan setup

    /**
     * Сохраняет режим WAN (изменения применятся после перезагрузки):
     * включение → DHCP (`autoIp`), выключение → статический IP (`fixedIp`).
     */
    override suspend fun setInternetEnabled(enabled: Boolean) {
        // Включение = DHCP (autoIp), выключение = статический IP (fixedIp).
        val target = if (enabled) WanMode.DHCP else WanMode.STATIC
        // Убеждаемся, что сессия жива и страница настроек WAN действительно открылась.
        val page = getPage("/tcpipwan.asp")
        if (!page.contains("formWanTcpipSetup")) {
            throw LoginException("Сессия роутера истекла. Повторите операцию.")
        }

        // Отправляем точное тело формы, снятое с реального роутера (см. buildWanSetupBody).
        val body = buildWanSetupBody(target).toRequestBody(FORM_MEDIA_TYPE)
        val response = try {
            execute(
                client,
                request("/goform/formWanTcpipSetup")
                    .post(body)
                    .header("Origin", base)
                    .header("Referer", url("/tcpipwan.asp"))
                    .build(),
                "/goform/formWanTcpipSetup",
            )
        } catch (e: IOException) {
            throw RouterUnavailableException("Связь с роутером прервалась при сохранении настроек", e)
        }

        // Успех — редирект обратно на tcpipwan.asp; иначе разбираем причину отказа.
        response.use { r ->
            if (r.code in 300..399) {
                val location = r.header("Location").orEmpty()
                if (location.contains("tcpipwan.asp", ignoreCase = true)) {
                    context.log("Настройки WAN сохранены: wanType=${target.apiValue}")
                    return
                }
                throw RouterException(
                    "Роутер перенаправил на неожиданную страницу: ${location.ifEmpty { "без адреса" }}"
                )
            }
            if (r.code in 200..299) {
                val html = decodeEucKr(r.body?.bytes() ?: ByteArray(0))
                if (html.contains("formLogin")) {
                    throw LoginException("Сессия роутера истекла. Повторите операцию.")
                }
                throw RouterException("Роутер не принял настройки (HTTP ${r.code})")
            }
            throw RouterException("Ошибка сохранения настроек: HTTP ${r.code}")
        }
    }

    // ------------------------------------------------------------------ reboot

    /** GET /goform/formReboot — перезагрузка роутера (применяет сохранённый режим WAN). */
    override suspend fun reboot() {
        // Команда перезагрузки не ждёт полного ответа: роутер может оборвать соединение.
        context.log("Отправка команды перезагрузки роутера")
        try {
            val response = execute(
                rebootClient,
                request("/goform/formReboot")
                    .header("Referer", url("/reboot.html"))
                    .build(),
                "/goform/formReboot",
            )
            // 2xx/3xx считаем принятой командой; форма входа в теле — истёкшая сессия.
            response.use { r ->
                if (r.code in 200..299) {
                    val html = decodeEucKr(r.body?.bytes() ?: ByteArray(0))
                    if (html.contains("formLogin")) {
                        throw LoginException("Сессия роутера истекла перед перезагрузкой")
                    }
                    context.log("Роутер принял команду перезагрузки (HTTP ${r.code})")
                } else if (r.code in 300..399) {
                    context.log("Роутер принял команду перезагрузки (HTTP ${r.code})")
                } else {
                    throw RouterException("Роутер отклонил перезагрузку (HTTP ${r.code})")
                }
            }
        } catch (e: IOException) {
            // Соединение может оборваться, если роутер начал перезагрузку, не дослав ответ.
            context.log("Связь с роутером прервалась при перезагрузке — ожидаемо, ждём восстановления")
        }
    }

    // -------------------------------------------------------------- target

    /**
     * Целевое состояние H734GP:
     * - включение — интернет есть (режим DHCP и wan_connection != 0);
     * - выключение — интернета нет (режим не DHCP и wan_connection == 0).
     */
    override fun isTargetReached(enabled: Boolean, status: RouterStatus): Boolean =
        if (enabled) status.isOnline && status.isDhcp else !status.isOnline && !status.isDhcp

    /** Освобождает ресурсы HTTP-клиента после завершения операции. */
    override fun close() {
        runCatching { client.dispatcher.executorService.shutdown() }
        runCatching { client.connectionPool.evictAll() }
    }

    // ---------------------------------------------------------------- helpers

    /** Склеивает базовый адрес и путь запроса. */
    private fun url(path: String): String = base + path

    /** Создаёт заготовку GET-запроса с браузерными заголовками, как у мобильного Chrome. */
    private fun request(path: String): Request.Builder = Request.Builder()
        .url(url(path))
        .header("User-Agent", USER_AGENT)
        .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .header("Accept-Language", "ru,en;q=0.9")

    /** Единый текст ошибки недоступности роутера для журнала и UI. */
    private fun connectionErrorText(): String = "Роутер не отвечает по адресу $base"

    /**
     * Обёртка вокруг OkHttp-вызова: измеряет время, сообщает трассировку в [DriverContext]
     * и сохраняет её как последнюю (для строки «Роутер отвечает: ...»).
     */
    private suspend fun execute(client: OkHttpClient, request: Request, path: String): Response {
        // Замеряем время запроса и пишем трассировку в журнал/зонды (без тел и секретов).
        val startedAt = System.nanoTime()
        return try {
            val response = client.newCall(request).await()
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
            val trace = HttpTrace(request.method, path, response.code, elapsedMs)
            lastTrace = trace
            context.onHttp(trace)
            response
        } catch (e: IOException) {
            // Сетевые ошибки тоже трассируем: по ним видно, на каком шаге пропал роутер.
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
            val trace = HttpTrace(
                method = request.method,
                path = path,
                code = null,
                durationMs = elapsedMs,
                error = "${e.javaClass.simpleName}: ${e.message.orEmpty()}",
            )
            lastTrace = trace
            context.onHttp(trace)
            throw e
        }
    }

    /** GET страницы с проверкой кода ответа. */
    private suspend fun getPage(path: String): String {
        // GET HTML-страницы: сетевая ошибка превращается в понятную RouterUnavailableException.
        val response = try {
            execute(client, request(path).build(), path)
        } catch (e: IOException) {
            throw RouterUnavailableException(connectionErrorText(), e)
        }
        response.use { r ->
            if (!r.isSuccessful) throw RouterException("Роутер ответил HTTP ${r.code} на запрос $path")
            return decodeEucKr(r.body?.bytes() ?: ByteArray(0))
        }
    }

    /** GET бинарного ресурса (картинки капчи). */
    private suspend fun getBytes(path: String): ByteArray {
        // GET картинки капчи: ошибка сети/HTTP даёт CaptchaException, чтобы запросить новую.
        val response = try {
            execute(
                client,
                request(path).header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
                    .header("Referer", url("/captcha.asp"))
                    .build(),
                path,
            )
        } catch (e: IOException) {
            throw RouterUnavailableException("Не удалось загрузить капчу: нет связи с роутером", e)
        }
        response.use { r ->
            if (!r.isSuccessful) throw CaptchaException("Не удалось загрузить капчу (HTTP ${r.code})")
            return r.body?.bytes() ?: throw CaptchaException("Пустой ответ с картинкой капчи")
        }
    }

    /** Декодирует BMP капчи в Bitmap и отдаёт пиксели локальному распознавателю. */
    private fun recognizeCaptcha(imageBytes: ByteArray): String? {
        // BMP декодируется в Bitmap; пиксели передаются шаблонному распознавателю драйвера.
        val bitmap = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size) ?: return null
        return try {
            val w = bitmap.width
            val h = bitmap.height
            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            // Результат распознавания: строка для формы либо причина для журнала.
            when (val solution = solver.solve(w, h, pixels)) {
                is CaptchaSolution.Success -> solution.text
                is CaptchaSolution.Failure -> {
                    context.log("Капча: ${solution.reason}")
                    null
                }
            }
        } finally {
            bitmap.recycle()
        }
    }

    /** Ищет cookie блокировки входа `loginBlockedRemain` и возвращает число секунд. */
    private fun parseBlockedSeconds(setCookies: List<String>): Int {
        // Ищем cookie loginBlockedRemain=NN и возвращаем NN секунд блокировки.
        for (header in setCookies) {
            if (header.startsWith(BLOCK_COOKIE, ignoreCase = true)) {
                val value = header.substringAfter('=', "").substringBefore(';').trim().toIntOrNull()
                if (value != null && value > 0) return value
            }
        }
        return 0
    }

    /** Страницы H734GP в EUC-KR; при отсутствии кодировки в JVM-окружении — UTF-8. */
    private fun decodeEucKr(bytes: ByteArray): String = String(bytes, EUC_KR)

    /** Эмуляция браузерной `btoa`: Base64 от UTF-8 строки без переносов. */
    private fun btoa(value: String): String =
        Base64.encodeToString(value.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

    /** Куки текущей сессии роутера в памяти; на диск не сохраняются. */
    private class MemoryCookieJar : CookieJar {
        /** Куки текущей сессии; синхронизированы, т.к. OkHttp может вызывать из разных потоков. */
        private val cookies = ArrayList<Cookie>()

        /** Сохраняет новые куки, заменяя прежние с тем же именем/доменом/путём. */
        @Synchronized
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            for (c in cookies) {
                this.cookies.removeAll { it.name == c.name && it.domain == c.domain && it.path == c.path }
                this.cookies.add(c)
            }
        }

        /** Отдаёт подходящие куки для запроса, предварительно удаляя истёкшие. */
        @Synchronized
        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val now = System.currentTimeMillis()
            cookies.removeAll { it.expiresAt < now }
            return cookies.filter { it.matches(url) }
        }

        /** Очищает куки перед новым входом. */
        @Synchronized
        fun clear() {
            cookies.clear()
        }
    }

    private companion object {
        /** Сколько раз пытаемся войти с новой капчей, прежде чем сдаться. */
        const val MAX_LOGIN_ATTEMPTS = 3
        const val RETRY_PAUSE_MS = 400L
        const val WRITE_TIMEOUT_SEC = 15
        const val STATUS_CALL_TIMEOUT_SEC = 6
        const val REBOOT_CALL_TIMEOUT_SEC = 8
        const val BLOCK_COOKIE = "loginBlockedRemain"

        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 11; SM-A305N) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/124.0.0.0 Mobile Safari/537.36"

        val FORM_MEDIA_TYPE = "application/x-www-form-urlencoded".toMediaType()

        val EUC_KR: Charset = runCatching { Charset.forName("EUC-KR") }.getOrDefault(Charsets.UTF_8)
    }
}

/** OkHttp Call → suspend. При отмене корутины запрос немедленно отменяется. */
private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    // При отмене корутины (новое действие) запрос к роутеру немедленно отменяется.
    cont.invokeOnCancellation {
        runCatching { cancel() }
    }
    // Асинхронный вызов OkHttp с пробросом результата/ошибки в корутину.
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) cont.resumeWithException(e)
        }

        // Если корутина уже отменена, тело ответа закрываем, чтобы не течь соединениями.
        override fun onResponse(call: Call, response: Response) {
            if (cont.isActive) cont.resume(response) else response.close()
        }
    })
}

package ru.pront.routercontrol.net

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
import ru.pront.routercontrol.captcha.CaptchaSolution
import ru.pront.routercontrol.captcha.CaptchaSolver
import java.io.IOException
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * HTTP-клиент веб-интерфейса роутера H734GP (SK Broadband, прошивка 1.10.01).
 *
 * Сессия роутера живёт ~10 минут, поэтому вход выполняется заново перед каждой операцией.
 * Все запросы идут в рамках процесса, привязанного к Wi-Fi (см. WifiNetworkBinder).
 */
class RouterClient(
    baseUrl: String,
    connectTimeoutSec: Int,
    readTimeoutSec: Int,
    private val solver: CaptchaSolver,
    private val log: (String) -> Unit,
    socketFactory: SocketFactory = SocketFactory.getDefault(),
) {
    private val base: String = baseUrl.trim().trimEnd('/')
    private val cookieJar = MemoryCookieJar()

    private val client: OkHttpClient = OkHttpClient.Builder()
        .socketFactory(socketFactory)
        .cookieJar(cookieJar)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(connectTimeoutSec.toLong(), TimeUnit.SECONDS)
        .readTimeout(readTimeoutSec.toLong(), TimeUnit.SECONDS)
        .writeTimeout(WRITE_TIMEOUT_SEC.toLong(), TimeUnit.SECONDS)
        // Встроенный веб-сервер роутера (webs/2.5.0, HTTP/1.0) иногда обрывает соединение;
        // разрешаем OkHttp повторить запрос на новом соединении.
        .retryOnConnectionFailure(true)
        .build()

    /** Короткий общий таймаут для опроса first.asp, чтобы одна попытка не съедала весь лимит ожидания. */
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

    private fun url(path: String): String = base + path

    private fun request(path: String): Request.Builder = Request.Builder()
        .url(url(path))
        .header("User-Agent", USER_AGENT)
        .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .header("Accept-Language", "ru,en;q=0.9")

    // ---------------------------------------------------------------- status

    /** GET /first.asp — доступен без авторизации и содержит режим/состояние соединения. */
    suspend fun fetchStatus(): RouterStatus {
        val response = try {
            statusClient.newCall(request("/first.asp").build()).await()
        } catch (e: IOException) {
            throw RouterUnavailableException(connectionErrorText(), e)
        }
        response.use { r ->
            if (!r.isSuccessful) throw RouterUnavailableException("Роутер ответил HTTP ${r.code}")
            val html = decodeEucKr(r.body?.bytes() ?: ByteArray(0))
            return RouterHtml.parseStatus(html)
                ?: throw RouterUnavailableException("Не удалось разобрать ответ роутера")
        }
    }

    // ----------------------------------------------------------------- login

    /**
     * Вход в веб-интерфейс: first.asp (поля формы) → captcha.asp (токен) →
     * captcha.bmp (картинка, распознаём локально) → POST /goform/formLogin.
     * До 3 попыток; при неудаче с капчей запрашивается новая.
     */
    suspend fun login(username: String, password: String, onDetail: suspend (String) -> Unit) {
        cookieJar.clear()
        var lastFailure = "Не удалось войти в веб-интерфейс роутера"

        for (attempt in 1..MAX_LOGIN_ATTEMPTS) {
            onDetail("Загрузка страницы входа")
            val firstHtml = getPage("/first.asp")
            val baseFields = RouterHtml.parseLoginBaseFields(firstHtml)
                ?: throw LoginException("На странице входа не найдена форма входа")
            val current = RouterHtml.parseStatus(firstHtml)
            val linkStatus = if (current == null || current.isOnline) "Connected" else "Disconnected"

            onDetail("Получение капчи")
            val captchaHtml = getPage("/captcha.asp")
            val token = RouterHtml.parseCaptchaToken(captchaHtml)
                ?: throw CaptchaException("Не удалось получить токен капчи")
            val image = getBytes("/captcha/captcha.bmp?dummy=${System.currentTimeMillis()}")

            onDetail("Распознавание капчи")
            val answer = recognizeCaptcha(image)
            if (answer == null) {
                lastFailure = "Не удалось распознать капчу"
                log("Капча не распознана (попытка $attempt из $MAX_LOGIN_ATTEMPTS), запрашиваю новую")
                delay(RETRY_PAUSE_MS)
                continue
            }

            onDetail("Отправка логина и пароля")
            val form = FormBody.Builder()
            for ((name, value) in baseFields) {
                form.add(name, if (name == "link_status") linkStatus else value)
            }
            form.add("enc_id", btoa(username))
            form.add("enc_pwd", btoa(password))
            form.add("enc_captcha_code", btoa(answer.lowercase()))
            form.add("captcha_token", token)

            val loginRequest = request("/goform/formLogin")
                .post(form.build())
                .header("Origin", base)
                .header("Referer", url("/first.asp"))
                .build()
            val response = try {
                val firstTry = runCatching { client.newCall(loginRequest).await() }
                firstTry.getOrElse { error ->
                    if (error !is IOException) throw error
                    log("Сбой сети при входе (${error.javaClass.simpleName}: ${error.message.orEmpty()}), повторяю запрос")
                    delay(RETRY_PAUSE_MS)
                    client.newCall(loginRequest).await()
                }
            } catch (e: IOException) {
                log("Сбой сети при входе (${e.javaClass.simpleName}: ${e.message.orEmpty()})")
                throw RouterUnavailableException("Связь с роутером прервалась при входе", e)
            }

            response.use { r ->
                val location = r.header("Location").orEmpty()
                if (r.code in 300..399 && location.contains("home.asp", ignoreCase = true)) {
                    log("Вход выполнен (сессия роутера открыта)")
                    return
                }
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
                log("Вход не выполнен, попытка $attempt из $MAX_LOGIN_ATTEMPTS: HTTP ${r.code}")
            }
            if (attempt < MAX_LOGIN_ATTEMPTS) delay(RETRY_PAUSE_MS)
        }
        throw LoginException(lastFailure)
    }

    // -------------------------------------------------------------- wan setup

    /**
     * POST /goform/formWanTcpipSetup: сохраняет режим WAN (изменения применятся после перезагрузки).
     * Успех: 302 → /tcpipwan.asp.
     */
    suspend fun saveWanMode(target: WanMode) {
        // Убеждаемся, что сессия жива и страница настроек WAN действительно открылась.
        val page = getPage("/tcpipwan.asp")
        if (!page.contains("formWanTcpipSetup")) {
            throw LoginException("Сессия роутера истекла. Повторите операцию.")
        }

        val body = buildWanSetupBody(target).toRequestBody(FORM_MEDIA_TYPE)
        val response = try {
            client.newCall(
                request("/goform/formWanTcpipSetup")
                    .post(body)
                    .header("Origin", base)
                    .header("Referer", url("/tcpipwan.asp"))
                    .build()
            ).await()
        } catch (e: IOException) {
            throw RouterUnavailableException("Связь с роутером прервалась при сохранении настроек", e)
        }

        response.use { r ->
            if (r.code in 300..399) {
                val location = r.header("Location").orEmpty()
                if (location.contains("tcpipwan.asp", ignoreCase = true)) {
                    log("Настройки WAN сохранены (режим: ${target.apiValue})")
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
    suspend fun reboot() {
        log("Отправка команды перезагрузки роутера")
        try {
            val response = rebootClient.newCall(
                request("/goform/formReboot")
                    .header("Referer", url("/reboot.html"))
                    .build()
            ).await()
            response.use { r ->
                if (r.code in 200..299) {
                    val html = decodeEucKr(r.body?.bytes() ?: ByteArray(0))
                    if (html.contains("formLogin")) {
                        throw LoginException("Сессия роутера истекла перед перезагрузкой")
                    }
                    log("Роутер принял команду перезагрузки (HTTP ${r.code})")
                } else if (r.code in 300..399) {
                    log("Роутер принял команду перезагрузки (HTTP ${r.code})")
                } else {
                    throw RouterException("Роутер отклонил перезагрузку (HTTP ${r.code})")
                }
            }
        } catch (e: IOException) {
            // Соединение может оборваться, если роутер начал перезагрузку, не дослав ответ.
            log("Связь с роутером прервалась при перезагрузке — ожидаемо, ждём восстановления")
        }
    }

    // -------------------------------------------------------------- wait state

    /**
     * Опрос first.asp до достижения целевого состояния или истечения таймаута.
     * Целевое состояние: DHCP — интернет есть (режим DHCP, wan_connection != 0);
     * статический IP — интернет отсутствует (wan_connection == 0).
     */
    suspend fun waitForTarget(
        target: WanMode,
        timeoutSec: Int,
        pollMs: Int,
        rebindWifi: () -> Unit,
        onWait: suspend (elapsedSec: Int, lastStatus: RouterStatus?) -> Unit,
    ): RouterStatus {
        val startedAt = System.currentTimeMillis()
        val deadline = startedAt + timeoutSec * 1000L
        var lastStatus: RouterStatus? = null
        var lastFailure: String? = null

        while (true) {
            val now = System.currentTimeMillis()
            if (now >= deadline) break
            try {
                // Во время перезагрузки Wi-Fi может отвалиться и переподключиться уже другим Network.
                rebindWifi()
                val status = fetchStatus()
                lastStatus = status
                lastFailure = null
                if (isTargetReached(target, status)) {
                    log("Роутер в нужном состоянии: режим ${status.modeLabel}, интернет ${if (status.isOnline) "есть" else "нет"}")
                    return status
                }
            } catch (e: RouterException) {
                lastFailure = e.message
            }

            val elapsed = ((System.currentTimeMillis() - startedAt) / 1000L).toInt()
            onWait(elapsed, lastStatus)

            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) break
            delay(minOf(pollMs.toLong(), remaining))
        }

        val last = lastStatus
        throw RouterException(
            if (last != null) {
                "Роутер не перешёл в нужное состояние за $timeoutSec с " +
                    "(режим: ${last.modeLabel}, интернет: ${if (last.isOnline) "есть" else "нет"})"
            } else {
                "Роутер не вернулся в сеть за $timeoutSec с" +
                    (lastFailure?.let { ": $it" } ?: "") +
                    ". Если настройки уже применились, подключитесь к Wi-Fi роутера и нажмите «Обновить»."
            }
        )
    }

    private fun isTargetReached(target: WanMode, status: RouterStatus): Boolean = when (target) {
        WanMode.DHCP -> status.isOnline && status.isDhcp
        WanMode.STATIC -> !status.isOnline && !status.isDhcp
    }

    // ---------------------------------------------------------------- helpers

    private fun connectionErrorText(): String = "Роутер не отвечает по адресу $base"

    private suspend fun getPage(path: String): String {
        val response = try {
            client.newCall(request(path).build()).await()
        } catch (e: IOException) {
            throw RouterUnavailableException(connectionErrorText(), e)
        }
        response.use { r ->
            if (!r.isSuccessful) throw RouterException("Роутер ответил HTTP ${r.code} на запрос $path")
            return decodeEucKr(r.body?.bytes() ?: ByteArray(0))
        }
    }

    private suspend fun getBytes(path: String): ByteArray {
        val response = try {
            client.newCall(
                request(path).header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
                    .header("Referer", url("/captcha.asp"))
                    .build()
            ).await()
        } catch (e: IOException) {
            throw RouterUnavailableException("Не удалось загрузить капчу: нет связи с роутером", e)
        }
        response.use { r ->
            if (!r.isSuccessful) throw CaptchaException("Не удалось загрузить капчу (HTTP ${r.code})")
            return r.body?.bytes() ?: throw CaptchaException("Пустой ответ с картинкой капчи")
        }
    }

    private fun recognizeCaptcha(imageBytes: ByteArray): String? {
        val bitmap = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size) ?: return null
        return try {
            val w = bitmap.width
            val h = bitmap.height
            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            when (val solution = solver.solve(w, h, pixels)) {
                is CaptchaSolution.Success -> solution.text
                is CaptchaSolution.Failure -> {
                    log("Капча: ${solution.reason}")
                    null
                }
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun parseBlockedSeconds(setCookies: List<String>): Int {
        for (header in setCookies) {
            if (header.startsWith(BLOCK_COOKIE, ignoreCase = true)) {
                val value = header.substringAfter('=', "").substringBefore(';').trim().toIntOrNull()
                if (value != null && value > 0) return value
            }
        }
        return 0
    }

    private fun decodeEucKr(bytes: ByteArray): String = String(bytes, EUC_KR)

    private fun btoa(value: String): String =
        Base64.encodeToString(value.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

    private class MemoryCookieJar : CookieJar {
        private val cookies = ArrayList<Cookie>()

        @Synchronized
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            for (c in cookies) {
                this.cookies.removeAll { it.name == c.name && it.domain == c.domain && it.path == c.path }
                this.cookies.add(c)
            }
        }

        @Synchronized
        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val now = System.currentTimeMillis()
            cookies.removeAll { it.expiresAt < now }
            return cookies.filter { it.matches(url) }
        }

        @Synchronized
        fun clear() {
            cookies.clear()
        }
    }

    private companion object {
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

/** OkHttp Call → suspend. При отмене корутины запрос отменяется. */
private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation {
        runCatching { cancel() }
    }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            if (cont.isActive) cont.resume(response) else response.close()
        }
    })
}

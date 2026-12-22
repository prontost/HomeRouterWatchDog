package ru.pront.routercontrol.debug

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import ru.pront.routercontrol.App
import ru.pront.routercontrol.BuildConfig
import ru.pront.routercontrol.MainActivity
import ru.pront.routercontrol.SettingsActivity
import java.util.concurrent.TimeUnit

/**
 * Debug-мост к бэкенду оператора: «отладочный режим adb» по HTTP через Tailscale.
 *
 * Пока процесс жив, в фоне опрашивает `/commands` (long-poll) и выполняет команды:
 * `ping`, `state`, `probe`, `diag_test`, `open_main`, `open_settings`, `clear_probe`,
 * `crash_test`. Результат отправляется на `/result`. Если приложение падает до старта
 * моста, отчёт уходит через [CrashReporter] синхронно на `/crash`.
 *
 * Работает только при включённом секретном отладочном режиме владельца и заданных
 * runtime-адресе/токене ([DebugConfig]); при выключенном режиме не делает сетевых запросов.
 */
object DebugBridge {
    private const val TAG = "hrwd-debug-bridge"
    private val JSON_MEDIA = "application/json".toMediaType()

    /** Защищает запуск/остановку фонового потока моста. */
    private val lock = Any()

    /** Активный поток опроса команд; null — мост остановлен или ещё не запускался. */
    private var worker: Thread? = null

    /** Текущий long-poll запрос, чтобы остановить мост сразу при выходе в обычный режим. */
    @Volatile
    private var currentCall: Call? = null

    /** Признак явной остановки: запрещает потоку автоматически перезапускаться в finally. */
    @Volatile
    private var stopRequested = false

    /** Application-контекст для выполнения команд (открыть Activity, собрать состояние). */
    @Volatile
    private var appContext: Context? = null

    /**
     * Запускает фоновый поток моста, если отладочный режим включён и заданы адрес с токеном.
     * Вызывается из ранней инициализации, App и после сохранения настроек в скрытом меню.
     */
    fun start(context: Context) {
        DebugConfig.ensureInit(context)
        if (!DebugConfig.snapshot().active) return
        val app = runCatching { context.applicationContext }.getOrNull() ?: context
        synchronized(lock) {
            stopRequested = false
            if (worker?.isAlive == true) return
            appContext = app
            worker = Thread({ loop(app) }, TAG).apply {
                isDaemon = true
                start()
            }
        }
        ProbeLogger.event("bridge_started", mapOf("client" to "android"))
    }

    /**
     * Немедленно останавливает мост: отменяет текущий long-poll и будит поток.
     * Используется при выключении отладочного режима (возврат в обычный режим).
     */
    fun stop() {
        val thread: Thread?
        val call: Call?
        synchronized(lock) {
            stopRequested = true
            thread = worker
            call = currentCall
        }
        runCatching { call?.cancel() }
        thread?.interrupt()
    }

    /**
     * Цикл long-poll `/commands`. На каждой итерации перечитывает [DebugConfig], поэтому
     * смена адреса/токена в скрытом меню применяется без перезапуска процесса и пересборки.
     * Когда режим выключают или адрес очищают, поток завершается.
     */
    private fun loop(context: Context) {
        val client = OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
        try {
            while (true) {
                val snapshot = DebugConfig.snapshot()
                if (!snapshot.active || stopRequested) break
                try {
                    val request = Request.Builder()
                        .url("${snapshot.backendRoot}/commands?client=android&wait=6")
                        .header("X-Hrwd-Token", snapshot.token)
                        .get()
                        .build()
                    val call = client.newCall(request)
                    currentCall = call
                    try {
                        call.execute().use { response ->
                            if (response.isSuccessful) {
                                val body = response.body?.string().orEmpty()
                                // Пока шёл long-poll, владелец мог выключить режим или сменить бэкенд:
                                // команду выполняем и результат отправляем только по актуальным настройкам.
                                val latest = DebugConfig.snapshot()
                                if (latest.active && !stopRequested) {
                                    val commands = JSONObject(body).optJSONArray("commands")
                                    if (commands != null) {
                                        for (i in 0 until commands.length()) {
                                            val cmd = commands.optJSONObject(i) ?: continue
                                            handleCommand(client, latest, cmd)
                                        }
                                    }
                                }
                            }
                        }
                    } finally {
                        if (currentCall === call) currentCall = null
                    }
                } catch (_: Throwable) {
                    // Бэкенд недоступен или запрос отменён при выходе из отладки — проверим флаг ниже.
                }
                if (stopRequested) break
                try {
                    Thread.sleep(500)
                } catch (_: InterruptedException) {
                    break
                }
            }
        } finally {
            val self = Thread.currentThread()
            val restart = synchronized(lock) {
                if (worker === self) worker = null
                // Если настройки поменяли в момент выхода (выключили и снова включили),
                // перезапускаем поток только при явном разрешении и активной конфигурации.
                !stopRequested && DebugConfig.snapshot().active
            }
            if (restart) start(context)
        }
    }

    private fun handleCommand(client: OkHttpClient, snapshot: DebugConfig.Snapshot, cmd: JSONObject) {
        val id = cmd.optLong("id")
        val name = cmd.optString("cmd")
        val args = cmd.optJSONObject("args") ?: JSONObject()
        val result = JSONObject()
        result.put("id", id)
        result.put("cmd", name)
        try {
            val value: Any? = when (name) {
                "ping" -> JSONObject().put("pong", true).put("version", BuildConfig.VERSION_NAME)
                "state" -> collectState()
                "probe" -> {
                    val limit = args.optInt("limit", 200)
                    JSONArray().apply { ProbeLogger.dumpRecent(limit).forEach { put(it) } }
                }
                "diag_test" -> {
                    val ok = ProbeLogger.eventSync(
                        "diag_test",
                        mapOf("at" to System.currentTimeMillis()),
                    )
                    JSONObject().put("sent", ok)
                }
                "open_main" -> startActivity(MainActivity::class.java)
                "open_settings" -> startActivity(SettingsActivity::class.java)
                "clear_probe" -> {
                    ProbeLogger.clear()
                    JSONObject().put("cleared", true)
                }
                "crash_test" -> {
                    // Падение в фоновом потоке через 300 мс — проверка доставки crash-отчёта.
                    Thread {
                        Thread.sleep(300)
                        throw RuntimeException("HRWD deliberate crash_test")
                    }.start()
                    JSONObject().put("scheduled", true)
                }
                else -> JSONObject().put("error", "unknown command: $name")
            }
            result.put("ok", true)
            result.put("result", value ?: JSONObject.NULL)
        } catch (e: Throwable) {
            result.put("ok", false)
            result.put("error", "${e.javaClass.name}: ${e.message}")
            result.put("stack", e.stackTraceToString().take(4000))
        }
        runCatching {
            val request = Request.Builder()
                .url("${snapshot.backendRoot}/result")
                .header("X-Hrwd-Token", snapshot.token)
                .post(result.toString().toRequestBody(JSON_MEDIA))
                .build()
            client.newCall(request).execute().use { it.close() }
        }
    }

    private fun requireContext(): Context = appContext ?: throw IllegalStateException("no context")

    private fun startActivity(clazz: Class<out Activity>): JSONObject {
        val ctx = requireContext()
        val intent = Intent(ctx, clazz).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(intent)
        return JSONObject().put("started", clazz.simpleName)
    }

    /** Снимок состояния приложения (без секретов): инициализация, БД, разрешения, сеть/Wi-Fi. */
    private fun collectState(): JSONObject {
        val ctx = requireContext()
        val out = JSONObject()
        out.put("version", BuildConfig.VERSION_NAME)
        out.put("versionCode", BuildConfig.VERSION_CODE)
        out.put("sdk", Build.VERSION.SDK_INT)
        out.put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
        out.put("initError", (ctx as? App)?.initError ?: CrashReporter.lastInitError)
        out.put("containerInitialized", (ctx as? App)?.containerInitialized == true)
        out.put("permissions", JSONObject().apply {
            put("fineLocation", granted(ctx, Manifest.permission.ACCESS_FINE_LOCATION))
            put("coarseLocation", granted(ctx, Manifest.permission.ACCESS_COARSE_LOCATION))
            put("nearbyWifi", granted(ctx, Manifest.permission.NEARBY_WIFI_DEVICES))
            put("notifications", granted(ctx, Manifest.permission.POST_NOTIFICATIONS))
        })
        runCatching {
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            val active = cm?.activeNetwork
            val caps = active?.let { cm.getNetworkCapabilities(it) }
            out.put("network", JSONObject().apply {
                put("hasNetwork", caps != null)
                put("wifi", caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true)
                put("cellular", caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true)
                put("vpn", caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true)
                put("internet", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true)
                put("validated", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
            })
        }.onFailure { out.put("networkError", it.toString()) }
        runCatching {
            val wm = ctx.getSystemService(WifiManager::class.java)
            out.put("wifi", JSONObject().apply {
                put("enabled", wm?.isWifiEnabled)
                @Suppress("DEPRECATION")
                put("ssid", wm?.connectionInfo?.ssid)
            })
        }.onFailure { out.put("wifiError", it.toString()) }
        val app = ctx as? App
        if (app != null && app.containerInitialized) {
            runCatching {
                val data = runBlocking {
                    val container = app.container
                    val profiles = container.database.profileDao().all()
                    val active = container.profiles.active()
                    JSONObject().apply {
                        put("profiles", profiles.size)
                        put("activeProfile", active?.let { p ->
                            val credentials = container.profiles.credentials(p.id)
                            JSONObject().apply {
                                put("id", p.id)
                                put("name", p.name)
                                put("driverId", p.driverId)
                                put("baseUrl", p.baseUrl)
                                put("wifiSsid", p.wifiSsid)
                                put("heartbeatMinutes", p.heartbeatMinutes)
                                put("pollIntervalMs", p.pollIntervalMs)
                                put("wifiNudgeIntervalSec", p.wifiNudgeIntervalSec)
                                put("hasLogin", credentials.username.isNotBlank() && credentials.password.isNotBlank())
                                put("hasWifiPassword", credentials.wifiPassword.isNotBlank())
                                put("schedules", container.schedules.forProfile(p.id).size)
                            }
                        } ?: JSONObject.NULL)
                    }
                }
                out.put("data", data)
            }.onFailure { out.put("dataError", it.stackTraceToString().take(4000)) }
        }
        return out
    }

    private fun granted(context: Context, permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
}

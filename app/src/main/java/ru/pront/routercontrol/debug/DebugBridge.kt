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
 * Только debug-сборка и только при заданном PROBE_ENDPOINT; в release не компилируется в логику.
 */
object DebugBridge {
    private const val TAG = "hrwd-debug-bridge"
    private val JSON_MEDIA = "application/json".toMediaType()

    @Volatile
    private var started = false
    private var appContext: Context? = null

    /** Запускает фоновый поток моста (однократно на процесс). */
    fun start(context: Context) {
        if (!BuildConfig.DEBUG) return
        if (ProbeLogger.backendRoot().isEmpty()) return
        synchronized(this) {
            if (started) return
            started = true
            appContext = context.applicationContext
        }
        Thread({ loop() }, TAG).apply {
            isDaemon = true
            start()
        }
        ProbeLogger.event("bridge_started", mapOf("client" to "android"))
    }

    private fun loop() {
        val root = ProbeLogger.backendRoot()
        if (root.isEmpty()) return
        val client = OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
        while (true) {
            try {
                val request = Request.Builder()
                    .url("$root/commands?client=android&wait=8")
                    .header("X-Hrwd-Token", BuildConfig.PROBE_TOKEN)
                    .get()
                    .build()
                client.newCall(request).execute().use { response ->
                    if (response.isSuccessful) {
                        val body = response.body?.string().orEmpty()
                        val commands = JSONObject(body).optJSONArray("commands")
                        if (commands != null) {
                            for (i in 0 until commands.length()) {
                                val cmd = commands.optJSONObject(i) ?: continue
                                handleCommand(client, root, cmd)
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
                // Бэкенд недоступен — повторим чуть позже.
            }
            try {
                Thread.sleep(500)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun handleCommand(client: OkHttpClient, root: String, cmd: JSONObject) {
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
                .url("$root/result")
                .header("X-Hrwd-Token", BuildConfig.PROBE_TOKEN)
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

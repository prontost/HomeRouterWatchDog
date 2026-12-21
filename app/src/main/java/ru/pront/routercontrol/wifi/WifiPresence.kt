package ru.pront.routercontrol.wifi

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory
import kotlin.coroutines.resume

/**
 * Наличие Wi-Fi и привязка сокетов к Wi-Fi-сети роутера.
 *
 * Зачем класс:
 * - заменяет прежний `WifiNetworkBinder`, который при отсутствии Wi-Fi сразу бросал ошибку;
 * - умеет ждать появления Wi-Fi по событию `NetworkCallback`, а не бесконечным опросом;
 * - даёт фабрику сокетов, которая для каждого нового сокета берёт актуальную Wi-Fi-сеть:
 *   запросы к 192.168.35.1 идут через Wi-Fi, даже когда интернета в этой сети нет
 *   и система считает её «без интернета»;
 * - отдаёт текущий SSID, чтобы координатор мог обнаружить подключение к чужой сети.
 *
 * Гарантировать подключение к конкретной сети Android не может (Doze, ограничения фонового
 * сканирования, приоритет сохранённых сетей). Здесь делается максимум возможного: событие
 * появления Wi-Fi + редкий «пинок» сканированию со стороны `WifiAutoConnect`.
 */
class WifiPresence(context: Context) {
    /** Application-контекст: сервисы системы живут дольше Activity. */
    private val app = context.applicationContext

    /** Менеджер сетей: текущие сети, capabilities, NetworkCallback. */
    private val connectivityManager: ConnectivityManager? =
        app.getSystemService(ConnectivityManager::class.java)

    /** Менеджер Wi-Fi: чтение SSID текущего подключения. */
    private val wifiManager: WifiManager? = app.getSystemService(WifiManager::class.java)

    /** Фабрика сокетов, каждый новый сокет привязывается к актуальной Wi-Fi-сети. */
    val socketFactory: SocketFactory = WifiBoundSocketFactory()

    /** Текущая Wi-Fi-сеть или null, если телефон сейчас не в Wi-Fi. */
    fun currentWifiNetwork(): Network? {
        val cm = connectivityManager ?: return null
        val wifiNetworks = @Suppress("DEPRECATION") cm.allNetworks.filter { isWifi(cm, it) }
        if (wifiNetworks.isEmpty()) return null
        // Предпочитаем Wi-Fi с признаком интернета (когда он есть), иначе берём любой Wi-Fi:
        // сеть роутера с выключенным интернетом тоже валидна.
        return wifiNetworks.firstOrNull { network ->
            cm.getNetworkCapabilities(network)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        } ?: wifiNetworks.first()
    }

    /**
     * Имя сети, к которой подключён телефон, или null, если его нельзя прочитать
     * (нет разрешения на геолокацию, Wi-Fi выключен, система вернула `<unknown ssid>`).
     */
    @Suppress("DEPRECATION")
    fun currentSsid(): String? {
        val info = runCatching { wifiManager?.connectionInfo }.getOrNull() ?: return null
        val raw = info.ssid ?: return null
        if (raw.isEmpty() || raw.startsWith("<")) return null
        return raw.trim('"')
    }

    /**
     * Ждёт появления любой Wi-Fi-сети не дольше [timeoutMs] миллисекунд.
     *
     * Возвращает сеть сразу, если она уже есть. Если сети нет — подписывается на
     * `NetworkCallback` и просыпается по `onAvailable`/`onCapabilitiesChanged`. По таймауту
     * возвращает null: это не ошибка, а сигнал координатору «пора мягко подтолкнуть скан».
     */
    suspend fun awaitWifi(timeoutMs: Long): Network? {
        currentWifiNetwork()?.let { return it }
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val cm = connectivityManager
                if (cm == null) {
                    cont.resume(null)
                    return@suspendCancellableCoroutine
                }
                val finished = AtomicBoolean(false)
                lateinit var callback: ConnectivityManager.NetworkCallback
                fun finish(network: Network?) {
                    if (!finished.compareAndSet(false, true)) return
                    runCatching { cm.unregisterNetworkCallback(callback) }
                    if (cont.isActive) cont.resume(network)
                }
                callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        if (isWifi(cm, network)) finish(network)
                    }

                    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) finish(network)
                    }
                }
                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build()
                try {
                    cm.registerNetworkCallback(request, callback)
                } catch (e: Exception) {
                    finish(null)
                    return@suspendCancellableCoroutine
                }
                cont.invokeOnCancellation { runCatching { cm.unregisterNetworkCallback(callback) } }
                // Повторная проверка после регистрации: сеть могла появиться в промежутке
                // между первой проверкой и подпиской на callback.
                currentWifiNetwork()?.let { finish(it) }
            }
        }
    }

    /** Проверяет, что сеть — Wi-Fi. */
    private fun isWifi(cm: ConnectivityManager, network: Network): Boolean =
        cm.getNetworkCapabilities(network)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true

    /**
     * SocketFactory, который для каждого сокета берёт текущую Wi-Fi-сеть.
     *
     * Почему так, а не `bindProcessToNetwork`: сокеты через `Network.getSocketFactory()`
     * работают даже когда система считает Wi-Fi «без интернета» и отказывает в привязке
     * процесса; к тому же привязка автоматически следует за переподключением к новому Network.
     */
    private inner class WifiBoundSocketFactory : SocketFactory() {
        private fun networkFactory(): SocketFactory =
            currentWifiNetwork()?.socketFactory
                ?: throw SocketException("Нет подключения к Wi-Fi")

        override fun createSocket(): Socket = networkFactory().createSocket()

        override fun createSocket(host: String?, port: Int): Socket =
            networkFactory().createSocket(host, port)

        override fun createSocket(
            host: String?,
            port: Int,
            localHost: InetAddress?,
            localPort: Int,
        ): Socket = networkFactory().createSocket(host, port, localHost, localPort)

        override fun createSocket(host: InetAddress?, port: Int): Socket =
            networkFactory().createSocket(host, port)

        override fun createSocket(
            address: InetAddress?,
            port: Int,
            localAddress: InetAddress?,
            localPort: Int,
        ): Socket = networkFactory().createSocket(address, port, localAddress, localPort)
    }
}

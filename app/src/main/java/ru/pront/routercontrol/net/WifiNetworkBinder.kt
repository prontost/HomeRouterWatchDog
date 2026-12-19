package ru.pront.routercontrol.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import javax.net.SocketFactory

/**
 * Привязывает сетевые запросы процесса к Wi-Fi сети роутера.
 *
 * Это нужно, чтобы запросы к 192.168.35.1 шли через Wi-Fi, даже когда интернета в этой сети нет
 * (после «выключения интернета» роутер остаётся доступен по Wi-Fi, а мобильный интернет
 * или другая сеть не должны перехватывать маршрут).
 *
 * Основной механизм — сокеты, создаваемые через Network.getSocketFactory() выбранной Wi-Fi сети
 * (работает, даже если система считает Wi-Fi без интернета и отказывает в bindProcessToNetwork).
 * Привязка процесса остаётся как вспомогательная.
 */
class WifiNetworkBinder(context: Context) {
    private val connectivityManager: ConnectivityManager? =
        context.applicationContext.getSystemService(ConnectivityManager::class.java)

    /** Фабрика сокетов, каждый новый сокет привязывается к актуальной Wi-Fi сети. */
    val socketFactory: SocketFactory = WifiBoundSocketFactory()

    /** Привязывает процесс к текущей Wi-Fi сети; возвращает предыдущую привязку для восстановления. */
    fun bindCurrent(): Network? {
        val cm = connectivityManager
            ?: throw RouterException("Не удалось получить доступ к сетевому менеджеру устройства")
        val wifi = findWifiNetwork(cm) ?: throw NoWifiException()
        val previous = cm.boundNetworkForProcess
        runCatching { cm.bindProcessToNetwork(wifi) }
        return previous
    }

    /**
     * Перепривязывает процесс к актуальной Wi-Fi сети. Нужно во время ожидания перезагрузки:
     * роутер может пропасть и переподключиться уже как новый Network, и старая привязка станет недействительной.
     */
    fun rebindToCurrentWifi() {
        val cm = connectivityManager
            ?: throw RouterException("Не удалось получить доступ к сетевому менеджеру устройства")
        val wifi = findWifiNetwork(cm) ?: throw NoWifiException()
        runCatching { cm.bindProcessToNetwork(wifi) }
    }

    fun restore(previous: Network?) {
        runCatching { connectivityManager?.bindProcessToNetwork(previous) }
    }

    suspend fun <T> withWifi(block: suspend () -> T): T {
        val previous = bindCurrent()
        return try {
            block()
        } finally {
            restore(previous)
        }
    }

    private fun currentWifiNetwork(): Network? {
        val cm = connectivityManager ?: return null
        return findWifiNetwork(cm)
    }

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

    @Suppress("DEPRECATION")
    private fun findWifiNetwork(cm: ConnectivityManager): Network? {
        val wifiNetworks = cm.allNetworks.filter { network ->
            cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
        // Предпочитаем Wi-Fi с признаком интернета (когда он есть), иначе берём любой Wi-Fi.
        return wifiNetworks.firstOrNull { network ->
            cm.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        } ?: wifiNetworks.firstOrNull()
    }
}

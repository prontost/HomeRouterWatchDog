package ru.pront.routercontrol.domain

import ru.pront.routercontrol.net.NoWifiException
import ru.pront.routercontrol.net.RouterException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** Понятное пользователю сообщение об ошибке (без секретов и внутренних деталей запросов). */
fun Throwable.toUserMessage(): String {
    if (hasCause { it is SocketException && it.isVpnBindDenied() }) {
        return "Система не разрешила приложению обратиться к Wi-Fi роутера. Обычно это активный VPN " +
            "(например, Tailscale) — отключите VPN и повторите."
    }
    return when (this) {
        is NoWifiException -> message ?: "Нет подключения к Wi-Fi"
        is RouterException -> message ?: "Ошибка при работе с роутером"
        is UnknownHostException -> "Не удалось найти адрес роутера"
        is SocketTimeoutException -> "Роутер не ответил вовремя (превышен таймаут)"
        is ConnectException -> "Не удалось подключиться к роутеру. Проверьте Wi-Fi и адрес роутера."
        is IOException -> "Сетевая ошибка: ${message ?: "нет связи с роутером"}"
        else -> message ?: "Неизвестная ошибка"
    }
}

private fun SocketException.isVpnBindDenied(): Boolean {
    val text = message.orEmpty()
    return text.contains("EPERM") || text.contains("Operation not permitted")
}

private fun Throwable.hasCause(predicate: (Throwable) -> Boolean): Boolean {
    val seen = HashSet<Throwable>()
    var current: Throwable? = this
    while (current != null && seen.add(current)) {
        if (predicate(current)) return true
        current = current.cause
    }
    return false
}

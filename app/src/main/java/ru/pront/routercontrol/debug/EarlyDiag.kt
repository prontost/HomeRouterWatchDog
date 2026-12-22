package ru.pront.routercontrol.debug

import android.content.Context

/**
 * Сверхранние метки жизненного цикла (только при включённом отладочном режиме владельца).
 *
 * Никаких файлов на телефоне не создаёт: каждая метка уходит событием `early` на
 * настроенный отладочный бэкенд в реальном времени (там хранится с ротацией до 1000 записей).
 */
object EarlyDiag {
    /** Отправляет раннюю метку на бэкенд, не блокируя вызывающий поток. */
    @Suppress("UNUSED_PARAMETER")
    fun append(context: Context, tag: String, fields: String = "") {
        if (!DebugConfig.isEnabled) return
        ProbeLogger.event("early", mapOf("tag" to tag, "fields" to fields))
    }
}

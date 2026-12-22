package ru.pront.routercontrol.debug

import android.content.Context
import ru.pront.routercontrol.BuildConfig

/**
 * Сверхранние метки жизненного цикла (только debug-сборка).
 *
 * Никаких файлов на телефоне не создаёт: каждая метка уходит событием `early` на
 * отладочный бэкенд в реальном времени (там хранится с ротацией до 1000 записей).
 */
object EarlyDiag {
    /** Отправляет раннюю метку на бэкенд, не блокируя вызывающий поток. */
    @Suppress("UNUSED_PARAMETER")
    fun append(context: Context, tag: String, fields: String = "") {
        if (!BuildConfig.DEBUG) return
        ProbeLogger.event("early", mapOf("tag" to tag, "fields" to fields))
    }
}

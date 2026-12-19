package ru.pront.routercontrol.log

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalTime
import java.time.format.DateTimeFormatter

data class LogEntry(val time: String, val text: String)

/**
 * Кольцевой журнал операций. Никогда не содержит логин, пароль, cookie и тело запросов.
 * После [attach] сохраняется локально, чтобы журнал плановых операций был виден и после
 * перезапуска приложения.
 */
object OperationLog {
    private const val MAX_ENTRIES = 200
    private const val PREFS_NAME = "operation_log"
    private const val KEY_ENTRIES = "entries_json"
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss")

    private val _lines = MutableStateFlow<List<LogEntry>>(emptyList())
    val lines: StateFlow<List<LogEntry>> = _lines.asStateFlow()

    private val lock = Any()
    private var prefs: SharedPreferences? = null

    fun attach(context: Context) {
        synchronized(lock) {
            if (prefs != null) return
            val p = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs = p
            val saved = p.getString(KEY_ENTRIES, null)
            if (!saved.isNullOrBlank()) {
                runCatching { parse(saved) }.getOrNull()?.let { loaded ->
                    if (_lines.value.isEmpty()) _lines.value = loaded.takeLast(MAX_ENTRIES)
                }
            }
        }
    }

    fun add(text: String) {
        synchronized(lock) {
            val entry = LogEntry(LocalTime.now().format(timeFormat), text)
            _lines.value = (_lines.value + entry).takeLast(MAX_ENTRIES)
            persistLocked()
        }
    }

    fun clear() {
        synchronized(lock) {
            _lines.value = emptyList()
            persistLocked()
        }
    }

    private fun persistLocked() {
        val p = prefs ?: return
        runCatching {
            val array = JSONArray()
            for (entry in _lines.value) {
                val obj = JSONObject()
                obj.put("t", entry.time)
                obj.put("m", entry.text)
                array.put(obj)
            }
            p.edit().putString(KEY_ENTRIES, array.toString()).apply()
        }
    }

    private fun parse(raw: String): List<LogEntry> {
        val array = JSONArray(raw)
        val result = ArrayList<LogEntry>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val time = obj.optString("t")
            val text = obj.optString("m")
            if (text.isNotEmpty()) result.add(LogEntry(time, text))
        }
        return result
    }
}

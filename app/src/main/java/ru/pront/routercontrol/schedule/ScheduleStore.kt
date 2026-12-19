package ru.pront.routercontrol.schedule

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import ru.pront.routercontrol.log.OperationLog

/**
 * Локальное хранилище действий расписания (SharedPreferences + JSON).
 * При первом запуске создаёт два действия по умолчанию: включение в 06:00 и выключение в 22:00.
 */
class ScheduleStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun ensureDefaults() {
        if (prefs.contains(KEY_ACTIONS)) return
        save(
            listOf(
                ScheduleAction(
                    id = 1L,
                    operation = ScheduleOperation.ENABLE,
                    hour = 6,
                    minute = 0,
                    repeatMode = RepeatMode.DAILY,
                ),
                ScheduleAction(
                    id = 2L,
                    operation = ScheduleOperation.DISABLE,
                    hour = 22,
                    minute = 0,
                    repeatMode = RepeatMode.DAILY,
                ),
            )
        )
    }

    fun all(): List<ScheduleAction> {
        val raw = prefs.getString(KEY_ACTIONS, null) ?: return emptyList()
        return parse(raw)
    }

    fun find(id: Long): ScheduleAction? = all().firstOrNull { it.id == id }

    fun add(action: ScheduleAction): ScheduleAction {
        val current = all()
        val nextId = maxOf(current.maxOfOrNull { it.id } ?: 0L, System.currentTimeMillis() % 1_000_000L) + 1L
        val stored = action.copy(id = nextId)
        save(current + stored)
        return stored
    }

    fun remove(id: Long): Boolean {
        val current = all()
        val updated = current.filterNot { it.id == id }
        if (updated.size == current.size) return false
        save(updated)
        return true
    }

    private fun save(actions: List<ScheduleAction>) {
        prefs.edit().putString(KEY_ACTIONS, serialize(actions)).apply()
    }

    companion object {
        private const val PREFS_NAME = "router_schedule"
        private const val KEY_ACTIONS = "actions_json"

        internal fun serialize(actions: List<ScheduleAction>): String {
            val array = JSONArray()
            for (action in actions) {
                val obj = JSONObject()
                obj.put("id", action.id)
                obj.put("operation", action.operation.name)
                obj.put("hour", action.hour)
                obj.put("minute", action.minute)
                obj.put("repeat", action.repeatMode.name)
                obj.put("days", JSONArray(action.daysOfWeek.sorted()))
                obj.put("interval", action.intervalMinutes)
                obj.put("anchor", action.anchorMillis)
                array.put(obj)
            }
            return array.toString()
        }

        internal fun parse(raw: String): List<ScheduleAction> {
            if (raw.isBlank()) return emptyList()
            return try {
                val array = JSONArray(raw)
                val result = ArrayList<ScheduleAction>(array.length())
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val operation = runCatching {
                        ScheduleOperation.valueOf(obj.optString("operation"))
                    }.getOrNull() ?: continue
                    val repeat = runCatching {
                        RepeatMode.valueOf(obj.optString("repeat", RepeatMode.DAILY.name))
                    }.getOrDefault(RepeatMode.DAILY)
                    val days = HashSet<Int>()
                    val daysArray = obj.optJSONArray("days")
                    if (daysArray != null) {
                        for (j in 0 until daysArray.length()) {
                            val day = daysArray.optInt(j, -1)
                            if (day in 1..7) days.add(day)
                        }
                    }
                    result.add(
                        ScheduleAction(
                            id = obj.optLong("id", 0L),
                            operation = operation,
                            hour = obj.optInt("hour", 0).coerceIn(0, 23),
                            minute = obj.optInt("minute", 0).coerceIn(0, 59),
                            repeatMode = repeat,
                            daysOfWeek = days,
                            intervalMinutes = obj.optInt("interval", 60)
                                .coerceIn(ScheduleTime.MIN_INTERVAL_MINUTES, ScheduleTime.MAX_INTERVAL_MINUTES),
                            anchorMillis = obj.optLong("anchor", 0L),
                        )
                    )
                }
                result
            } catch (e: Exception) {
                OperationLog.add("Расписание: не удалось прочитать сохранённые действия")
                emptyList()
            }
        }
    }
}

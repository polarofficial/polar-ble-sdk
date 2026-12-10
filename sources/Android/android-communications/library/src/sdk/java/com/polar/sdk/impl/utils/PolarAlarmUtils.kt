// Copyright © 2026 Polar Electro Oy. All rights reserved.
package com.polar.sdk.impl.utils

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.polar.sdk.api.errors.PolarInvalidArgument
import com.polar.sdk.api.model.alarm.PolarAlarm
import com.polar.sdk.api.model.alarm.PolarAlarmConfig
import com.polar.sdk.api.model.alarm.PolarAlarmRepeat
import java.time.DayOfWeek
import java.time.LocalTime

/**
 * Builds ALARM.API requests and parses its `alarms_changed` event.
 */
internal object PolarAlarmUtils {

    const val ALARM_API_PATH = "/REST/ALARM.API"
    const val ALARMS_CHANGED_EVENT = "alarms_changed"

    const val UNSUBSCRIBE_PATH = "$ALARM_API_PATH?cmd=unsubscribe&event=$ALARMS_CHANGED_EVENT"

    const val SUBSCRIBE_PATH =
        "$ALARM_API_PATH?cmd=subscribe&event=$ALARMS_CHANGED_EVENT&resend=1&details=[ids,on,times,repeats]"

    private const val REPEAT_ONCE = -1
    private const val REPEAT_DAILY = -2
    private const val MAX_REPEAT_DAYS = 6
    private const val MAX_ALARM_ID = 99

    fun addAlarmPath(alarm: PolarAlarmConfig): String =
        postPath("add_alarm", alarmParams(alarm))

    fun editAlarmPath(id: Int, alarm: PolarAlarmConfig): String {
        requireValidId(id)
        return postPath("edit_alarm", "id=$id,${alarmParams(alarm)}")
    }

    fun removeAlarmPath(id: Int): String {
        requireValidId(id)
        return postPath("remove_alarm", "id=$id")
    }

    private fun postPath(endpoint: String, params: String): String =
        "$ALARM_API_PATH?cmd=post&endpoint=$endpoint&params=[$params]"

    private fun requireValidId(id: Int) {
        if (id !in 0..MAX_ALARM_ID) throw PolarInvalidArgument("Alarm id must be 0 to $MAX_ALARM_ID: $id")
    }

    private fun alarmParams(alarm: PolarAlarmConfig): String =
        "on=${if (alarm.enabled) 1 else 0},time=${encodeTime(alarm.time)},repeat=${encodeRepeat(alarm.repeat)}"

    private fun encodeTime(time: LocalTime): String =
        "${time.hour}:${time.minute.toString().padStart(2, '0')}"

    private fun encodeRepeat(repeat: PolarAlarmRepeat): String = when (repeat) {
        PolarAlarmRepeat.Once -> "[$REPEAT_ONCE]"
        PolarAlarmRepeat.Daily -> "[$REPEAT_DAILY]"
        is PolarAlarmRepeat.Days -> {
            if (repeat.days.isEmpty() || repeat.days.size > MAX_REPEAT_DAYS) {
                throw PolarInvalidArgument("Alarm repeat days must have 1 to $MAX_REPEAT_DAYS days, use Daily for all days")
            }
            repeat.days.map { it.toApiDay() }.sorted().joinToString(",", "[", "]")
        }
    }

    // The API counts days from Monday = 0.
    private fun DayOfWeek.toApiDay(): Int = value - 1

    /**
     * Parses an `alarms_changed` event.
     *
     * @return the alarms, or null if [json] is not a valid `alarms_changed` event
     */
    fun parseAlarmsChanged(json: String): List<PolarAlarm>? {
        val root = runCatching { JsonParser().parse(json) }.getOrNull() ?: return null
        val details = root.takeIf { it.isJsonObject }?.asJsonObject?.get(ALARMS_CHANGED_EVENT)
            ?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val ids = details.get("ids")?.asArrayOrNull() ?: return null
        val enabled = details.get("on")?.asArrayOrNull() ?: return null
        val times = details.get("times")?.asArrayOrNull() ?: return null
        val repeats = details.get("repeats")?.asArrayOrNull() ?: return null
        if (listOf(enabled, times, repeats).any { it.size() != ids.size() }) return null

        return runCatching {
            List(ids.size()) { i ->
                PolarAlarm(
                    id = ids[i].asInt,
                    enabled = enabled[i].asInt == 1,
                    time = parseTime(times[i].asString),
                    repeat = parseRepeat(repeats[i].asJsonArray)
                )
            }
        }.getOrNull()
    }

    private fun JsonElement.asArrayOrNull(): JsonArray? = if (isJsonArray) asJsonArray else null

    private fun parseTime(time: String): LocalTime {
        val parts = time.split(":")
        require(parts.size == 2) { "Invalid alarm time: $time" }
        return LocalTime.of(parts[0].toInt(), parts[1].toInt())
    }

    private fun parseRepeat(repeat: JsonArray): PolarAlarmRepeat {
        val values = repeat.map { it.asInt }
        require(values.isNotEmpty()) { "Alarm repeat is empty" }
        if (values.size == 1 && values[0] == REPEAT_ONCE) return PolarAlarmRepeat.Once
        if (values.size == 1 && values[0] == REPEAT_DAILY) return PolarAlarmRepeat.Daily
        val days = values.map { DayOfWeek.of(it + 1) }.toSet()
        // All seven days is a daily alarm, which is the only form that can be written back.
        return if (days.size == DayOfWeek.values().size) PolarAlarmRepeat.Daily else PolarAlarmRepeat.Days(days)
    }
}

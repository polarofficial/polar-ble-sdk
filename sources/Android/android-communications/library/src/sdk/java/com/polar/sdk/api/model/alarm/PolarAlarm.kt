// Copyright © 2026 Polar Electro Oy. All rights reserved.
package com.polar.sdk.api.model.alarm

import java.time.DayOfWeek
import java.time.LocalTime

/**
 * Maximum number of alarms a device can store.
 */
const val POLAR_ALARM_MAX_COUNT = 15

/**
 * When an alarm repeats.
 */
sealed class PolarAlarmRepeat {
    /** The alarm occurs once. The device removes it after it has occurred. */
    object Once : PolarAlarmRepeat() {
        override fun toString(): String = "Once"
    }

    /** The alarm occurs every day. */
    object Daily : PolarAlarmRepeat() {
        override fun toString(): String = "Daily"
    }

    /**
     * The alarm occurs on the given days of the week.
     *
     * @property days 1 to 6 different days. Use [Daily] for all seven days.
     */
    data class Days(val days: Set<DayOfWeek>) : PolarAlarmRepeat()
}

/**
 * Alarm settings that a client gives the device when it adds or edits an alarm.
 *
 * @property enabled true when the alarm is on.
 * @property time local time of the alarm with minute resolution. Seconds are ignored.
 * @property repeat when the alarm repeats.
 */
data class PolarAlarmConfig(
    val enabled: Boolean,
    val time: LocalTime,
    val repeat: PolarAlarmRepeat
)

/**
 * Alarm stored in the device.
 *
 * @property id identifier that the device gave to the alarm. It is unique among the stored alarms.
 * @property enabled true when the alarm is on.
 * @property time local time of the alarm with minute resolution.
 * @property repeat when the alarm repeats.
 */
data class PolarAlarm(
    val id: Int,
    val enabled: Boolean,
    val time: LocalTime,
    val repeat: PolarAlarmRepeat
)

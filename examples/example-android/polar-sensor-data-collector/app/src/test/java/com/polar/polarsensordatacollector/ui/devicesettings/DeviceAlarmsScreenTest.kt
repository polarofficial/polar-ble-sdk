package com.polar.polarsensordatacollector.ui.devicesettings

import com.polar.sdk.api.model.alarm.PolarAlarmConfig
import com.polar.sdk.api.model.alarm.PolarAlarmRepeat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalTime

class DeviceAlarmsScreenTest {

    @Test
    fun `alarmConfigOf builds a once alarm`() {
        // Act
        val config = alarmConfigOf(true, 7, 5, AlarmRepeatKind.ONCE, setOf(DayOfWeek.MONDAY))

        // Assert
        assertEquals(PolarAlarmConfig(true, LocalTime.of(7, 5), PolarAlarmRepeat.Once), config)
    }

    @Test
    fun `alarmConfigOf builds a disabled daily alarm`() {
        // Act
        val config = alarmConfigOf(false, 23, 59, AlarmRepeatKind.DAILY, emptySet())

        // Assert
        assertEquals(PolarAlarmConfig(false, LocalTime.of(23, 59), PolarAlarmRepeat.Daily), config)
    }

    @Test
    fun `alarmConfigOf builds an alarm for the selected days`() {
        // Arrange
        val days = setOf(DayOfWeek.MONDAY, DayOfWeek.FRIDAY)

        // Act
        val config = alarmConfigOf(true, 6, 30, AlarmRepeatKind.DAYS, days)

        // Assert
        assertEquals(PolarAlarmConfig(true, LocalTime.of(6, 30), PolarAlarmRepeat.Days(days)), config)
    }

    @Test
    fun `alarmConfigOf returns null when selected days repeat has no days`() {
        // Act
        val config = alarmConfigOf(true, 6, 30, AlarmRepeatKind.DAYS, emptySet())

        // Assert
        assertNull(config)
    }
}

// Copyright © 2026 Polar Electro Oy. All rights reserved.
package com.polar.sdk.impl.utils

import com.polar.sdk.api.errors.PolarInvalidArgument
import com.polar.sdk.api.model.alarm.PolarAlarm
import com.polar.sdk.api.model.alarm.PolarAlarmConfig
import com.polar.sdk.api.model.alarm.PolarAlarmRepeat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalTime

internal class PolarAlarmUtilsTest {

    private fun event(ids: String, on: String, times: String, repeats: String) =
        """{"service":"ALARM.API","priority":1,"alarms_changed":{"ids":$ids,"on":$on,"times":$times,"repeats":$repeats}}"""

    @Test
    fun `addAlarmPath encodes time without leading hour zero for once alarm at five minutes past seven`() {
        // Arrange
        val config = PolarAlarmConfig(true, LocalTime.of(7, 5), PolarAlarmRepeat.Once)

        // Act
        val path = PolarAlarmUtils.addAlarmPath(config)

        // Assert
        assertEquals("/REST/ALARM.API?cmd=post&endpoint=add_alarm&params=[on=1,time=7:05,repeat=[-1]]", path)
    }

    @Test
    fun `editAlarmPath encodes id disabled and daily for disabled daily alarm`() {
        // Arrange
        val config = PolarAlarmConfig(false, LocalTime.of(23, 30), PolarAlarmRepeat.Daily)

        // Act
        val path = PolarAlarmUtils.editAlarmPath(3, config)

        // Assert
        assertEquals("/REST/ALARM.API?cmd=post&endpoint=edit_alarm&params=[id=3,on=0,time=23:30,repeat=[-2]]", path)
    }

    @Test
    fun `addAlarmPath encodes sorted days from monday as zero for selected days`() {
        // Arrange
        val repeat = PolarAlarmRepeat.Days(setOf(DayOfWeek.SUNDAY, DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY))
        val config = PolarAlarmConfig(true, LocalTime.of(6, 0), repeat)

        // Act
        val path = PolarAlarmUtils.addAlarmPath(config)

        // Assert
        assertEquals("/REST/ALARM.API?cmd=post&endpoint=add_alarm&params=[on=1,time=6:00,repeat=[0,2,6]]", path)
    }

    @Test(expected = PolarInvalidArgument::class)
    fun `addAlarmPath throws invalid argument when days are empty`() {
        // Arrange
        val config = PolarAlarmConfig(true, LocalTime.of(6, 0), PolarAlarmRepeat.Days(emptySet()))

        // Act
        PolarAlarmUtils.addAlarmPath(config)
    }

    @Test(expected = PolarInvalidArgument::class)
    fun `addAlarmPath throws invalid argument when all seven days are given`() {
        // Arrange
        val config = PolarAlarmConfig(true, LocalTime.of(6, 0), PolarAlarmRepeat.Days(DayOfWeek.values().toSet()))

        // Act
        PolarAlarmUtils.addAlarmPath(config)
    }

    @Test
    fun `removeAlarmPath encodes id for valid id`() {
        // Arrange
        val id = 12

        // Act
        val path = PolarAlarmUtils.removeAlarmPath(id)

        // Assert
        assertEquals("/REST/ALARM.API?cmd=post&endpoint=remove_alarm&params=[id=12]", path)
    }

    @Test
    fun `removeAlarmPath encodes id for highest valid id`() {
        // Arrange
        val id = 99

        // Act
        val path = PolarAlarmUtils.removeAlarmPath(id)

        // Assert
        assertEquals("/REST/ALARM.API?cmd=post&endpoint=remove_alarm&params=[id=99]", path)
    }

    @Test(expected = PolarInvalidArgument::class)
    fun `removeAlarmPath throws invalid argument for id above range`() {
        // Arrange
        val id = 100

        // Act
        PolarAlarmUtils.removeAlarmPath(id)
    }

    @Test(expected = PolarInvalidArgument::class)
    fun `removeAlarmPath throws invalid argument for negative id`() {
        // Arrange
        val id = -1

        // Act
        PolarAlarmUtils.removeAlarmPath(id)
    }

    @Test(expected = PolarInvalidArgument::class)
    fun `editAlarmPath throws invalid argument for negative id`() {
        // Arrange
        val config = PolarAlarmConfig(true, LocalTime.of(6, 0), PolarAlarmRepeat.Once)

        // Act
        PolarAlarmUtils.editAlarmPath(-1, config)
    }

    @Test
    fun `parseAlarmsChanged returns once alarm for repeat minus one`() {
        // Arrange
        val json = event("[0]", "[1]", """["7:30"]""", "[[-1]]")

        // Act
        val alarms = PolarAlarmUtils.parseAlarmsChanged(json)

        // Assert
        assertEquals(listOf(PolarAlarm(0, true, LocalTime.of(7, 30), PolarAlarmRepeat.Once)), alarms)
    }

    @Test
    fun `parseAlarmsChanged returns disabled daily alarm for repeat minus two and on zero`() {
        // Arrange
        val json = event("[1]", "[0]", """["23:05"]""", "[[-2]]")

        // Act
        val alarms = PolarAlarmUtils.parseAlarmsChanged(json)

        // Assert
        assertEquals(listOf(PolarAlarm(1, false, LocalTime.of(23, 5), PolarAlarmRepeat.Daily)), alarms)
    }

    @Test
    fun `parseAlarmsChanged returns days for repeat with weekday numbers`() {
        // Arrange
        val json = event("[2]", "[1]", """["0:00"]""", "[[0,6]]")

        // Act
        val alarms = PolarAlarmUtils.parseAlarmsChanged(json)

        // Assert
        val days = PolarAlarmRepeat.Days(setOf(DayOfWeek.MONDAY, DayOfWeek.SUNDAY))
        assertEquals(listOf(PolarAlarm(2, true, LocalTime.of(0, 0), days)), alarms)
    }

    @Test
    fun `parseAlarmsChanged returns daily alarm when all seven days are listed`() {
        // Arrange
        val json = event("[5]", "[1]", """["6:00"]""", "[[0,1,2,3,4,5,6]]")

        // Act
        val alarms = PolarAlarmUtils.parseAlarmsChanged(json)!!

        // Assert
        assertEquals(PolarAlarmRepeat.Daily, alarms.single().repeat)
    }

    @Test
    fun `editAlarmPath accepts parsed alarm when all seven days were listed`() {
        // Arrange
        val alarm = PolarAlarmUtils.parseAlarmsChanged(event("[5]", "[1]", """["6:00"]""", "[[0,1,2,3,4,5,6]]"))!!.single()
        val config = PolarAlarmConfig(alarm.enabled, alarm.time, alarm.repeat)

        // Act
        val path = PolarAlarmUtils.editAlarmPath(alarm.id, config)

        // Assert
        assertEquals("/REST/ALARM.API?cmd=post&endpoint=edit_alarm&params=[id=5,on=1,time=6:00,repeat=[-2]]", path)
    }

    @Test
    fun `parseAlarmsChanged returns empty list for event without alarms`() {
        // Arrange
        val json = event("[]", "[]", "[]", "[]")

        // Act
        val alarms = PolarAlarmUtils.parseAlarmsChanged(json)

        // Assert
        assertEquals(emptyList<PolarAlarm>(), alarms)
    }

    @Test
    fun `parseAlarmsChanged returns null when not json`() {
        // Arrange
        val json = "not json"

        // Act
        val alarms = PolarAlarmUtils.parseAlarmsChanged(json)

        // Assert
        assertNull(alarms)
    }

    @Test
    fun `parseAlarmsChanged returns null when json array`() {
        // Arrange
        val json = "[]"

        // Act
        val alarms = PolarAlarmUtils.parseAlarmsChanged(json)

        // Assert
        assertNull(alarms)
    }

    @Test
    fun `parseAlarmsChanged returns null when alarms changed not object`() {
        // Arrange
        val json = """{"alarms_changed":1}"""

        // Act
        val alarms = PolarAlarmUtils.parseAlarmsChanged(json)

        // Assert
        assertNull(alarms)
    }

    @Test
    fun `parseAlarmsChanged returns null when ids missing`() {
        // Arrange
        val json = """{"alarms_changed":{"on":[],"times":[],"repeats":[]}}"""

        // Act
        val alarms = PolarAlarmUtils.parseAlarmsChanged(json)

        // Assert
        assertNull(alarms)
    }

    @Test
    fun `parseAlarmsChanged returns null when on missing`() {
        // Arrange
        val json = """{"alarms_changed":{"ids":[],"times":[],"repeats":[]}}"""

        // Act
        val alarms = PolarAlarmUtils.parseAlarmsChanged(json)

        // Assert
        assertNull(alarms)
    }

    @Test
    fun `parseAlarmsChanged returns null when times missing`() {
        // Arrange
        val json = """{"alarms_changed":{"ids":[],"on":[],"repeats":[]}}"""

        // Act
        val alarms = PolarAlarmUtils.parseAlarmsChanged(json)

        // Assert
        assertNull(alarms)
    }

    @Test
    fun `parseAlarmsChanged returns null when repeats missing`() {
        // Arrange
        val json = """{"alarms_changed":{"ids":[],"on":[],"times":[]}}"""

        // Act
        val alarms = PolarAlarmUtils.parseAlarmsChanged(json)

        // Assert
        assertNull(alarms)
    }

    @Test
    fun `parseAlarmsChanged returns null when ids not array`() {
        // Arrange
        val json = """{"alarms_changed":{"ids":1,"on":[],"times":[],"repeats":[]}}"""

        // Act
        val alarms = PolarAlarmUtils.parseAlarmsChanged(json)

        // Assert
        assertNull(alarms)
    }

    @Test
    fun `parseAlarmsChanged returns null when array lengths differ`() {
        // Arrange
        val json = event("[0,1]", "[1]", """["7:30","8:00"]""", "[[-1],[-1]]")

        // Act
        val alarms = PolarAlarmUtils.parseAlarmsChanged(json)

        // Assert
        assertNull(alarms)
    }

    @Test
    fun `parseAlarmsChanged returns null when time has no minutes`() {
        // Arrange
        val json = event("[0]", "[1]", """["7"]""", "[[-1]]")

        // Act
        val alarms = PolarAlarmUtils.parseAlarmsChanged(json)

        // Assert
        assertNull(alarms)
    }

    @Test
    fun `parseAlarmsChanged returns null when time is out of range`() {
        // Arrange
        val json = event("[0]", "[1]", """["25:00"]""", "[[-1]]")

        // Act
        val alarms = PolarAlarmUtils.parseAlarmsChanged(json)

        // Assert
        assertNull(alarms)
    }

    @Test
    fun `parseAlarmsChanged returns null when repeat is empty`() {
        // Arrange
        val json = event("[0]", "[1]", """["7:30"]""", "[[]]")

        // Act
        val alarms = PolarAlarmUtils.parseAlarmsChanged(json)

        // Assert
        assertNull(alarms)
    }

    @Test
    fun `parseAlarmsChanged returns null when repeat day is out of range`() {
        // Arrange
        val json = event("[0]", "[1]", """["7:30"]""", "[[7]]")

        // Act
        val alarms = PolarAlarmUtils.parseAlarmsChanged(json)

        // Assert
        assertNull(alarms)
    }

    @Test
    fun `parseAlarmsChanged returns null when repeat is not nested`() {
        // Arrange
        val json = event("[0]", "[1]", """["7:30"]""", "[-1]")

        // Act
        val alarms = PolarAlarmUtils.parseAlarmsChanged(json)

        // Assert
        assertNull(alarms)
    }

    @Test
    fun `parseAlarmsChanged returns null when id is not number`() {
        // Arrange
        val json = event("[\"x\"]", "[1]", """["7:30"]""", "[[-1]]")

        // Act
        val alarms = PolarAlarmUtils.parseAlarmsChanged(json)

        // Assert
        assertNull(alarms)
    }
}

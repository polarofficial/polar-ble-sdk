// Copyright © 2026 Polar Electro Oy. All rights reserved.
package com.polar.sdk.impl

import com.polar.androidcommunications.api.ble.BleDeviceListener
import com.polar.androidcommunications.api.ble.model.BleDeviceSession
import com.polar.androidcommunications.api.ble.model.gatt.client.psftp.BlePsFtpClient
import com.polar.androidcommunications.api.ble.model.gatt.client.psftp.BlePsFtpUtils
import com.polar.sdk.api.errors.PolarBleSdkInternalException
import com.polar.sdk.api.errors.PolarDeviceDisconnected
import com.polar.sdk.api.errors.PolarInvalidArgument
import com.polar.sdk.api.errors.PolarOperationNotSupported
import com.polar.sdk.api.errors.PolarServiceNotAvailable
import com.polar.sdk.api.errors.PolarTimeoutException
import com.polar.sdk.api.model.alarm.PolarAlarm
import com.polar.sdk.api.model.alarm.PolarAlarmConfig
import com.polar.sdk.api.model.alarm.PolarAlarmRepeat
import com.polar.sdk.impl.utils.PolarAlarmUtils
import com.polar.sdk.impl.utils.PolarFileUtils
import com.polar.sdk.impl.utils.PolarServiceClientUtils
import com.polar.sdk.impl.utils.receiveRestApiEvents
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.awaitCancellation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import protocol.PftpError.PbPFtpError
import java.time.LocalTime

@OptIn(ExperimentalCoroutinesApi::class)
internal class PolarAlarmApiImplTest {

    private val deviceId = "A1B2C3"
    private val config = PolarAlarmConfig(true, LocalTime.of(7, 30), PolarAlarmRepeat.Daily)
    private val servicesWithAlarm = """{"services":{"alarm":"/REST/ALARM.API","sleep":"/REST/SLEEP.API"}}"""
    private val servicesWithoutAlarm = """{"services":{"sleep":"/REST/SLEEP.API"}}"""

    private lateinit var listener: BleDeviceListener
    private lateinit var client: BlePsFtpClient
    private lateinit var session: BleDeviceSession
    private lateinit var events: MutableSharedFlow<List<String>>
    private lateinit var api: PolarAlarmApiImpl
    private var subscribeCount = 0
    private lateinit var sessionStates: MutableSharedFlow<androidx.core.util.Pair<BleDeviceSession, BleDeviceSession.DeviceSessionState>>

    private fun event(vararg times: String): String {
        val ids = times.indices.joinToString(",", "[", "]")
        val on = times.joinToString(",", "[", "]") { "1" }
        val t = times.joinToString(",", "[", "]") { "\"$it\"" }
        val r = times.joinToString(",", "[", "]") { "[-2]" }
        return """{"service":"ALARM.API","alarms_changed":{"ids":$ids,"on":$on,"times":$t,"repeats":$r}}"""
    }

    private fun alarm(id: Int, h: Int, m: Int) = PolarAlarm(id, true, LocalTime.of(h, m), PolarAlarmRepeat.Daily)

    @Before
    fun setUp() {
        listener = mockk(relaxed = true)
        client = mockk(relaxed = true)
        session = mockk(relaxed = true)
        events = MutableSharedFlow(extraBufferCapacity = 16)
        subscribeCount = 0
        sessionStates = MutableSharedFlow(extraBufferCapacity = 16)
        every { listener.monitorDeviceSessionState() } returns sessionStates
        every { session.fetchClient(BlePsFtpUtils.RFC77_PFTP_SERVICE) } returns client

        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPsFtpClientReady(deviceId, any()) } returns session

        mockkObject(PolarFileUtils)
        coEvery { PolarFileUtils.getFile(deviceId, "/REST/SERVICE.API", any(), any()) } returns servicesWithAlarm.toByteArray()
        coEvery { PolarFileUtils.pFtpWriteOperation(any(), any(), any(), any(), any()) } returns Unit

        mockkStatic("com.polar.sdk.impl.utils.PolarDeviceRestApiUtilsKt")
        every { client.receiveRestApiEvents(any(), any(), any()) } answers {
            val onSubscribed = thirdArg<suspend () -> Unit>()
            kotlinx.coroutines.flow.flow {
                events.onSubscription { subscribeCount++; onSubscribed() }.collect { emit(it) }
            }
        }

        api = PolarAlarmApiImpl(listener)
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `addAlarm writes add request for daily alarm`() = runTest {
        // Act
        api.addAlarm(deviceId, config)

        // Assert
        coVerify { PolarFileUtils.pFtpWriteOperation(
            deviceId, listener, any(), "/REST/ALARM.API?cmd=post&endpoint=add_alarm&params=[on=1,time=7:30,repeat=[-2]]", any()
        ) }
    }

    @Test
    fun `editAlarm writes edit request for given id`() = runTest {
        // Act
        api.editAlarm(deviceId, 4, config)

        // Assert
        coVerify { PolarFileUtils.pFtpWriteOperation(
            deviceId, listener, any(), "/REST/ALARM.API?cmd=post&endpoint=edit_alarm&params=[id=4,on=1,time=7:30,repeat=[-2]]", any()
        ) }
    }

    @Test
    fun `removeAlarm writes remove request for given id`() = runTest {
        // Act
        api.removeAlarm(deviceId, 4)

        // Assert
        coVerify { PolarFileUtils.pFtpWriteOperation(
            deviceId, listener, any(), "/REST/ALARM.API?cmd=post&endpoint=remove_alarm&params=[id=4]", any()
        ) }
    }

    @Test
    fun `addAlarm throws invalid argument when device rejects parameters`() = runTest {
        // Arrange
        coEvery { PolarFileUtils.pFtpWriteOperation(any(), any(), any(), any(), any()) } throws
            BlePsFtpUtils.PftpResponseError("rejected", PbPFtpError.INVALID_PARAMETER.number)

        // Act
        val thrown = runCatching { api.addAlarm(deviceId, config) }.exceptionOrNull()

        // Assert
        assertTrue(thrown is PolarInvalidArgument)
    }

    @Test
    fun `removeAlarm passes on device error when device is busy`() = runTest {
        // Arrange
        val error = BlePsFtpUtils.PftpResponseError("busy", PbPFtpError.SYSTEM_BUSY.number)
        coEvery { PolarFileUtils.pFtpWriteOperation(any(), any(), any(), any(), any()) } throws error

        // Act
        val thrown = runCatching { api.removeAlarm(deviceId, 1) }.exceptionOrNull()

        // Assert
        assertEquals(error, thrown)
    }

    @Test
    fun `addAlarm throws operation not supported when device has no alarm service`() = runTest {
        // Arrange
        coEvery { PolarFileUtils.getFile(deviceId, "/REST/SERVICE.API", any(), any()) } returns servicesWithoutAlarm.toByteArray()

        // Act
        val thrown = runCatching { api.addAlarm(deviceId, config) }.exceptionOrNull()

        // Assert
        assertTrue(thrown is PolarOperationNotSupported)
    }

    @Test
    fun `getAlarms throws operation not supported when device has no alarm service`() = runTest {
        // Arrange
        coEvery { PolarFileUtils.getFile(deviceId, "/REST/SERVICE.API", any(), any()) } returns servicesWithoutAlarm.toByteArray()

        // Act
        val thrown = runCatching { api.getAlarms(deviceId) }.exceptionOrNull()

        // Assert
        assertTrue(thrown is PolarOperationNotSupported)
    }

    @Test
    fun `observeAlarms throws operation not supported when device has no alarm service`() = runTest {
        // Arrange
        coEvery { PolarFileUtils.getFile(deviceId, "/REST/SERVICE.API", any(), any()) } returns servicesWithoutAlarm.toByteArray()

        // Act
        val thrown = runCatching { api.observeAlarms(deviceId).toList() }.exceptionOrNull()

        // Assert
        assertTrue(thrown is PolarOperationNotSupported)
    }

    @Test
    fun `removeAlarm passes on error when service discovery read fails`() = runTest {
        // Arrange
        val failure = RuntimeException("system busy")
        coEvery { PolarFileUtils.getFile(deviceId, "/REST/SERVICE.API", any(), any()) } throws failure

        // Act
        val thrown = runCatching { api.removeAlarm(deviceId, 1) }.exceptionOrNull()

        // Assert
        assertEquals(failure, thrown)
    }

    @Test
    fun `addAlarm throws internal exception when service discovery content is not json`() = runTest {
        // Arrange
        coEvery { PolarFileUtils.getFile(deviceId, "/REST/SERVICE.API", any(), any()) } returns "nope".toByteArray()

        // Act
        val thrown = runCatching { api.addAlarm(deviceId, config) }.exceptionOrNull()

        // Assert
        assertTrue(thrown is PolarBleSdkInternalException)
    }

    @Test
    fun `addAlarm throws internal exception when service discovery content is empty`() = runTest {
        // Arrange
        coEvery { PolarFileUtils.getFile(deviceId, "/REST/SERVICE.API", any(), any()) } returns ByteArray(0)

        // Act
        val thrown = runCatching { api.addAlarm(deviceId, config) }.exceptionOrNull()

        // Assert
        assertTrue(thrown is PolarBleSdkInternalException)
    }

    @Test
    fun `getAlarms throws service not available when pftp client is missing`() = runTest {
        // Arrange
        every { session.fetchClient(BlePsFtpUtils.RFC77_PFTP_SERVICE) } returns null

        // Act
        val thrown = runCatching { api.getAlarms(deviceId) }.exceptionOrNull()

        // Assert
        assertTrue(thrown is PolarServiceNotAvailable)
    }

    @Test
    fun `getAlarms returns alarms of first event when device sends event`() = runTest {
        // Arrange
        val result = async { api.getAlarms(deviceId) }
        runCurrent()

        // Act
        events.emit(listOf(event("7:30")))
        val alarms = result.await()

        // Assert
        assertEquals(listOf(alarm(0, 7, 30)), alarms)
    }

    @Test
    fun `getAlarms unsubscribes and then subscribes with shared request when called`() = runTest {
        // Arrange
        val sentPaths = mutableListOf<String>()
        coEvery { PolarFileUtils.pFtpWriteOperation(any(), any(), any(), capture(sentPaths), any()) } returns Unit
        val result = async { api.getAlarms(deviceId) }

        // Act
        runCurrent()
        events.emit(listOf(event("7:30")))
        result.await()

        // Assert
        assertEquals(listOf(PolarAlarmUtils.UNSUBSCRIBE_PATH, PolarAlarmUtils.SUBSCRIBE_PATH), sentPaths)
    }

    @Test
    fun `getAlarms subscribes when device rejects the unsubscribe`() = runTest {
        // Arrange
        val sentPaths = mutableListOf<String>()
        coEvery { PolarFileUtils.pFtpWriteOperation(any(), any(), any(), capture(sentPaths), any()) } coAnswers {
            if (sentPaths.last() == PolarAlarmUtils.UNSUBSCRIBE_PATH) {
                throw BlePsFtpUtils.PftpResponseError("rejected", PbPFtpError.INVALID_PARAMETER.number)
            }
        }
        val result = async { api.getAlarms(deviceId) }

        // Act
        runCurrent()
        events.emit(listOf(event("7:30")))

        // Assert
        assertEquals(listOf(alarm(0, 7, 30)), result.await())
        assertEquals(listOf(PolarAlarmUtils.UNSUBSCRIBE_PATH, PolarAlarmUtils.SUBSCRIBE_PATH), sentPaths)
    }

    @Test
    fun `getAlarms returns empty list when device has no alarms`() = runTest {
        // Arrange
        val result = async { api.getAlarms(deviceId) }
        runCurrent()

        // Act
        events.emit(listOf(event()))
        val alarms = result.await()

        // Assert
        assertEquals(emptyList<PolarAlarm>(), alarms)
    }

    @Test
    fun `getAlarms returns last valid event of batch when batch has invalid events`() = runTest {
        // Arrange
        val result = async { api.getAlarms(deviceId) }
        runCurrent()

        // Act
        events.emit(listOf("garbage"))
        events.emit(listOf(event("6:00"), event("6:00", "7:00"), "garbage"))
        val alarms = result.await()

        // Assert
        assertEquals(listOf(alarm(0, 6, 0), alarm(1, 7, 0)), alarms)
    }

    @Test
    fun `getAlarms throws timeout when no event arrives`() = runTest {
        // Arrange
        val result = async { runCatching { api.getAlarms(deviceId, 1000) } }

        // Act
        advanceTimeBy(1001)
        advanceUntilIdle()

        // Assert
        assertTrue(result.await().exceptionOrNull() is PolarTimeoutException)
    }

    @Test
    fun `getAlarms throws timeout when service discovery read does not finish`() = runTest {
        // Arrange
        coEvery { PolarFileUtils.getFile(deviceId, "/REST/SERVICE.API", any(), any()) } coAnswers { awaitCancellation() }
        val result = async { runCatching { api.getAlarms(deviceId, 1000) } }

        // Act
        advanceTimeBy(1001)
        advanceUntilIdle()

        // Assert
        assertTrue(result.await().exceptionOrNull() is PolarTimeoutException)
    }

    @Test
    fun `getAlarms throws device disconnected when session leaves open state`() = runTest {
        // Arrange
        val result = async { runCatching { api.getAlarms(deviceId) } }
        runCurrent()

        // Act
        sessionStates.emit(androidx.core.util.Pair(session, BleDeviceSession.DeviceSessionState.SESSION_OPEN_PARK))

        // Assert
        assertTrue(result.await().exceptionOrNull() is PolarDeviceDisconnected)
    }

    @Test
    fun `observeAlarms emits changed lists when device sends events`() = runTest {
        // Arrange
        val received = mutableListOf<List<PolarAlarm>>()
        val job = launch { api.observeAlarms(deviceId).toList(received) }
        runCurrent()

        // Act
        events.emit(listOf(event("7:30")))
        events.emit(listOf(event("7:30", "8:00")))
        runCurrent()
        job.cancel()

        // Assert
        assertEquals(listOf(listOf(alarm(0, 7, 30)), listOf(alarm(0, 7, 30), alarm(1, 8, 0))), received)
    }

    @Test
    fun `observeAlarms completes when notification flow completes`() = runTest {
        // Arrange
        every { client.receiveRestApiEvents(any(), any(), any()) } returns flowOf(listOf(event("7:30")))

        // Act
        val result = api.observeAlarms(deviceId).toList()

        // Assert
        assertEquals(listOf(listOf(alarm(0, 7, 30))), result)
    }

    @Test
    fun `observeAlarms skips repeated list when another subscriber causes resend`() = runTest {
        // Arrange
        val received = mutableListOf<List<PolarAlarm>>()
        val job = launch { api.observeAlarms(deviceId).toList(received) }
        runCurrent()

        // Act
        events.emit(listOf(event("7:30")))
        events.emit(listOf(event("7:30")))
        runCurrent()
        job.cancel()

        // Assert
        assertEquals(listOf(listOf(alarm(0, 7, 30))), received)
    }

    @Test
    fun `observeAlarms keeps emitting when get alarms finishes during observe`() = runTest {
        // Arrange
        val received = mutableListOf<List<PolarAlarm>>()
        val observer = launch { api.observeAlarms(deviceId).toList(received) }
        runCurrent()
        val get = async { api.getAlarms(deviceId) }
        runCurrent()
        events.emit(listOf(event("7:30")))
        get.await()

        // Act
        events.emit(listOf(event("8:00")))
        runCurrent()

        // Assert
        assertEquals(listOf(listOf(alarm(0, 7, 30)), listOf(alarm(0, 8, 0))), received)
        assertTrue(observer.isActive)
        observer.cancel()
    }

    @Test
    fun `observeAlarms throws device disconnected when session closes`() = runTest {
        // Arrange
        val result = async { runCatching { api.observeAlarms(deviceId).toList() } }
        runCurrent()

        // Act
        sessionStates.emit(androidx.core.util.Pair(session, BleDeviceSession.DeviceSessionState.SESSION_CLOSED))

        // Assert
        assertTrue(result.await().exceptionOrNull() is PolarDeviceDisconnected)
    }

    @Test
    fun `observeAlarms keeps observing when other session closes`() = runTest {
        // Arrange
        val result = async { runCatching { api.observeAlarms(deviceId).toList() } }
        runCurrent()

        // Act
        sessionStates.emit(androidx.core.util.Pair(mockk(relaxed = true), BleDeviceSession.DeviceSessionState.SESSION_CLOSED))
        runCurrent()

        // Assert
        assertTrue(result.isActive)
        result.cancel()
    }

    @Test
    fun `observeAlarms keeps observing when session reports open`() = runTest {
        // Arrange
        val result = async { runCatching { api.observeAlarms(deviceId).toList() } }
        runCurrent()

        // Act
        sessionStates.emit(androidx.core.util.Pair(session, BleDeviceSession.DeviceSessionState.SESSION_OPEN))
        runCurrent()

        // Assert
        assertTrue(result.isActive)
        result.cancel()
    }

    @Test
    fun `addAlarm reads service discovery once when session stays the same`() = runTest {
        // Act
        api.addAlarm(deviceId, config)
        api.editAlarm(deviceId, 4, config)
        api.removeAlarm(deviceId, 4)

        // Assert
        coVerify(exactly = 1) { PolarFileUtils.getFile(deviceId, "/REST/SERVICE.API", any(), any()) }
    }

    @Test
    fun `addAlarm reads service discovery again when session changes`() = runTest {
        // Arrange
        api.addAlarm(deviceId, config)
        every { PolarServiceClientUtils.sessionPsFtpClientReady(deviceId, any()) } returns mockk(relaxed = true)

        // Act
        api.addAlarm(deviceId, config)

        // Assert
        coVerify(exactly = 2) { PolarFileUtils.getFile(deviceId, "/REST/SERVICE.API", any(), any()) }
    }

    @Test
    fun `addAlarm reads service discovery again when previous check found no alarm service`() = runTest {
        // Arrange
        coEvery { PolarFileUtils.getFile(deviceId, "/REST/SERVICE.API", any(), any()) } returns servicesWithoutAlarm.toByteArray()
        runCatching { api.addAlarm(deviceId, config) }
        coEvery { PolarFileUtils.getFile(deviceId, "/REST/SERVICE.API", any(), any()) } returns servicesWithAlarm.toByteArray()

        // Act
        api.addAlarm(deviceId, config)

        // Assert
        coVerify(exactly = 2) { PolarFileUtils.getFile(deviceId, "/REST/SERVICE.API", any(), any()) }
    }
}

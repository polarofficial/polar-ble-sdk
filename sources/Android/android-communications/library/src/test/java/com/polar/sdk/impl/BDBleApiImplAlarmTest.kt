// Copyright © 2026 Polar Electro Oy. All rights reserved.
package com.polar.sdk.impl

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanFilter
import android.content.Context
import android.content.IntentFilter
import android.os.ParcelUuid
import com.polar.androidcommunications.api.ble.BleDeviceListener
import com.polar.androidcommunications.api.ble.model.BleDeviceSession
import com.polar.androidcommunications.api.ble.model.gatt.BleGattBase
import com.polar.androidcommunications.api.ble.model.gatt.client.psftp.BlePsFtpClient
import com.polar.androidcommunications.api.ble.model.gatt.client.psftp.BlePsFtpUtils
import com.polar.androidcommunications.enpoints.ble.bluedroid.host.BDScanCallback
import com.polar.sdk.api.PolarAlarmApi
import com.polar.sdk.api.PolarBleApi
import com.polar.sdk.api.PolarBleApi.PolarBleSdkFeature
import com.polar.sdk.api.errors.PolarOperationNotSupported
import com.polar.sdk.api.errors.PolarServiceNotAvailable
import com.polar.sdk.api.model.alarm.PolarAlarm
import com.polar.sdk.api.model.alarm.PolarAlarmConfig
import com.polar.sdk.api.model.alarm.PolarAlarmRepeat
import com.polar.sdk.impl.utils.PolarServiceClientUtils
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalTime
import java.util.UUID
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * Covers the alarm wiring inside [BDBleApiImpl]: delegation of the public [PolarAlarmApi][com.polar.sdk.api.PolarAlarmApi]
 * methods to [PolarAlarmApiImpl], the GATT client required by [PolarBleSdkFeature.FEATURE_POLAR_ALARM] and its
 * availability checks.
 */
class BDBleApiImplAlarmTest {

    private val deviceId = "12345678"
    private val config = PolarAlarmConfig(enabled = true, time = LocalTime.of(7, 30), repeat = PolarAlarmRepeat.Daily)
    private lateinit var context: Context

    @Before
    fun setUp() {
        BDBleApiImpl.clearInstance()
        Dispatchers.setMain(UnconfinedTestDispatcher())

        mockkStatic(ParcelUuid::class)
        every { ParcelUuid.fromString(any()) } returns mockk(relaxed = true)

        mockkConstructor(IntentFilter::class)
        every { anyConstructed<IntentFilter>().addAction(any()) } just runs

        mockkConstructor(ScanFilter.Builder::class)
        every { anyConstructed<ScanFilter.Builder>().setServiceUuid(any()) } answers { self as ScanFilter.Builder }
        every { anyConstructed<ScanFilter.Builder>().setServiceUuid(null) } answers { self as ScanFilter.Builder }
        every { anyConstructed<ScanFilter.Builder>().setManufacturerData(any(), any()) } answers { self as ScanFilter.Builder }
        every { anyConstructed<ScanFilter.Builder>().build() } returns mockk(relaxed = true)

        mockkConstructor(BDScanCallback::class)
        every { anyConstructed<BDScanCallback>().powerOn() } just runs
        every { anyConstructed<BDScanCallback>().powerOff() } just runs

        val bluetoothManager = mockk<BluetoothManager>(relaxed = true)
        every { bluetoothManager.adapter } returns mockk<BluetoothAdapter>(relaxed = true)

        context = mockk(relaxed = true)
        every { context.applicationContext } returns context
        every { context.getSystemService(Context.BLUETOOTH_SERVICE) } returns bluetoothManager
        every { context.registerReceiver(any(), any<IntentFilter>()) } returns null

        mockkConstructor(PolarAlarmApiImpl::class)
        mockkObject(PolarServiceClientUtils)
    }

    @After
    fun tearDown() {
        BDBleApiImpl.clearInstance()
        Dispatchers.resetMain()
        unmockkAll()
    }

    private fun alarmApi() = BDBleApiImpl.getInstance(context, setOf(PolarBleSdkFeature.FEATURE_POLAR_ALARM))

    @Test
    fun `getAlarms returns alarms of implementation when called`() = runTest {
        // Arrange
        val alarms = listOf(PolarAlarm(id = 3, enabled = true, time = LocalTime.of(7, 30), repeat = PolarAlarmRepeat.Once))
        coEvery { anyConstructed<PolarAlarmApiImpl>().getAlarms(deviceId, 5000L) } returns alarms
        val api = alarmApi()

        // Act
        val result = api.getAlarms(deviceId, 5000L)

        // Assert
        assertEquals(alarms, result)
    }

    @Test
    fun `observeAlarms returns flow of implementation when called`() = runTest {
        // Arrange
        val alarms = listOf(PolarAlarm(id = 3, enabled = true, time = LocalTime.of(7, 30), repeat = PolarAlarmRepeat.Once))
        every { anyConstructed<PolarAlarmApiImpl>().observeAlarms(deviceId) } returns flowOf(alarms)
        val api = alarmApi()

        // Act
        val result = api.observeAlarms(deviceId).first()

        // Assert
        assertEquals(alarms, result)
    }

    @Test
    fun `addAlarm delegates to implementation when called`() = runTest {
        // Arrange
        coEvery { anyConstructed<PolarAlarmApiImpl>().addAlarm(deviceId, config) } just runs
        val api = alarmApi()

        // Act
        api.addAlarm(deviceId, config)

        // Assert
        coVerify(exactly = 1) { anyConstructed<PolarAlarmApiImpl>().addAlarm(deviceId, config) }
    }

    @Test
    fun `editAlarm delegates to implementation when called`() = runTest {
        // Arrange
        coEvery { anyConstructed<PolarAlarmApiImpl>().editAlarm(deviceId, 3, config) } just runs
        val api = alarmApi()

        // Act
        api.editAlarm(deviceId, 3, config)

        // Assert
        coVerify(exactly = 1) { anyConstructed<PolarAlarmApiImpl>().editAlarm(deviceId, 3, config) }
    }

    @Test
    fun `removeAlarm delegates to implementation when called`() = runTest {
        // Arrange
        coEvery { anyConstructed<PolarAlarmApiImpl>().removeAlarm(deviceId, 3) } just runs
        val api = alarmApi()

        // Act
        api.removeAlarm(deviceId, 3)

        // Assert
        coVerify(exactly = 1) { anyConstructed<PolarAlarmApiImpl>().removeAlarm(deviceId, 3) }
    }

    @Test
    fun `getAlarms returns alarms of implementation when implementation suspends`() = runTest {
        // Arrange
        val alarms = listOf(PolarAlarm(id = 3, enabled = true, time = LocalTime.of(7, 30), repeat = PolarAlarmRepeat.Once))
        coEvery { anyConstructed<PolarAlarmApiImpl>().getAlarms(deviceId, 5000L) } coAnswers { delay(1); alarms }
        val api = alarmApi()

        // Act
        val result = api.getAlarms(deviceId, 5000L)

        // Assert
        assertEquals(alarms, result)
    }

    @Test
    fun `addAlarm delegates to implementation when implementation suspends`() = runTest {
        // Arrange
        coEvery { anyConstructed<PolarAlarmApiImpl>().addAlarm(deviceId, config) } coAnswers { delay(1) }
        val api = alarmApi()

        // Act
        api.addAlarm(deviceId, config)

        // Assert
        coVerify(exactly = 1) { anyConstructed<PolarAlarmApiImpl>().addAlarm(deviceId, config) }
    }

    @Test
    fun `editAlarm delegates to implementation when implementation suspends`() = runTest {
        // Arrange
        coEvery { anyConstructed<PolarAlarmApiImpl>().editAlarm(deviceId, 3, config) } coAnswers { delay(1) }
        val api = alarmApi()

        // Act
        api.editAlarm(deviceId, 3, config)

        // Assert
        coVerify(exactly = 1) { anyConstructed<PolarAlarmApiImpl>().editAlarm(deviceId, 3, config) }
    }

    @Test
    fun `removeAlarm delegates to implementation when implementation suspends`() = runTest {
        // Arrange
        coEvery { anyConstructed<PolarAlarmApiImpl>().removeAlarm(deviceId, 3) } coAnswers { delay(1) }
        val api = alarmApi()

        // Act
        api.removeAlarm(deviceId, 3)

        // Assert
        coVerify(exactly = 1) { anyConstructed<PolarAlarmApiImpl>().removeAlarm(deviceId, 3) }
    }

    @Test
    fun `getInstance requires only psftp client with alarm feature`() {
        // Arrange
        val api = alarmApi()

        // Act
        val listener = api.javaClass.getDeclaredField("listener").also { it.isAccessible = true }.get(api) as BleDeviceListener
        val factory = BleDeviceListener::class.java.getDeclaredField("factory").also { it.isAccessible = true }.get(listener)
        val clients = factory.javaClass.getDeclaredField("classesRemote").also { it.isAccessible = true }.get(factory)

        // Assert
        @Suppress("UNCHECKED_CAST")
        assertEquals(setOf<Class<out BleGattBase>>(BlePsFtpClient::class.java), clients as Set<Class<out BleGattBase>>)
    }

    @Test
    fun `isFeatureReady returns true when psftp client is ready for alarm feature`() {
        // Arrange
        val api = alarmApi()
        every { PolarServiceClientUtils.sessionPsFtpClientReady(deviceId, any()) } returns mockk(relaxed = true)

        // Act
        val result = api.isFeatureReady(deviceId, PolarBleSdkFeature.FEATURE_POLAR_ALARM)

        // Assert
        assertTrue(result)
    }

    @Test
    fun `isFeatureReady returns false when psftp service is not available for alarm feature`() {
        // Arrange
        val api = alarmApi()
        every { PolarServiceClientUtils.sessionPsFtpClientReady(deviceId, any()) } throws PolarServiceNotAvailable()

        // Act
        val result = api.isFeatureReady(deviceId, PolarBleSdkFeature.FEATURE_POLAR_ALARM)

        // Assert
        assertFalse(result)
    }

    @Test
    fun `checkAndReportFeatureReadiness reports available when psftp service is discovered for alarm feature`() = runTest {
        // Arrange
        val api = alarmApi()
        val session = mockk<BleDeviceSession>(relaxed = true)
        every { session.polarDeviceId } returns deviceId
        every { session.fetchClient(BlePsFtpUtils.RFC77_PFTP_SERVICE) } returns mockk<BlePsFtpClient>(relaxed = true)

        // Act
        val result = checkFeature(api, session, listOf(BlePsFtpUtils.RFC77_PFTP_SERVICE))

        // Assert
        assertEquals(Pair(PolarBleSdkFeature.FEATURE_POLAR_ALARM, true), result)
    }

    @Test
    fun `checkAndReportFeatureReadiness reports unavailable when psftp service is not discovered for alarm feature`() = runTest {
        // Arrange
        val api = alarmApi()
        val session = mockk<BleDeviceSession>(relaxed = true)
        every { session.polarDeviceId } returns deviceId

        // Act
        val result = checkFeature(api, session, emptyList())

        // Assert
        assertEquals(Pair(PolarBleSdkFeature.FEATURE_POLAR_ALARM, false), result)
    }

    @Test
    fun `getAlarms throws operation not supported when alarm api uses interface defaults`() = runTest {
        // Arrange
        val api = object : PolarAlarmApi {}

        // Act
        val thrown = runCatching { api.getAlarms(deviceId) }.exceptionOrNull()

        // Assert
        assertTrue(thrown is PolarOperationNotSupported)
    }

    @Test
    fun `observeAlarms throws operation not supported when alarm api uses interface defaults`() = runTest {
        // Arrange
        val api = object : PolarAlarmApi {}

        // Act
        val thrown = runCatching { api.observeAlarms(deviceId).first() }.exceptionOrNull()

        // Assert
        assertTrue(thrown is PolarOperationNotSupported)
    }

    @Test
    fun `addAlarm throws operation not supported when alarm api uses interface defaults`() = runTest {
        // Arrange
        val api = object : PolarAlarmApi {}

        // Act
        val thrown = runCatching { api.addAlarm(deviceId, config) }.exceptionOrNull()

        // Assert
        assertTrue(thrown is PolarOperationNotSupported)
    }

    @Test
    fun `editAlarm throws operation not supported when alarm api uses interface defaults`() = runTest {
        // Arrange
        val api = object : PolarAlarmApi {}

        // Act
        val thrown = runCatching { api.editAlarm(deviceId, 3, config) }.exceptionOrNull()

        // Assert
        assertTrue(thrown is PolarOperationNotSupported)
    }

    @Test
    fun `removeAlarm throws operation not supported when alarm api uses interface defaults`() = runTest {
        // Arrange
        val api = object : PolarAlarmApi {}

        // Act
        val thrown = runCatching { api.removeAlarm(deviceId, 3) }.exceptionOrNull()

        // Assert
        assertTrue(thrown is PolarOperationNotSupported)
    }

    @Test
    fun `toString returns once for once repeat`() {
        // Arrange
        val repeat = PolarAlarmRepeat.Once

        // Act
        val text = repeat.toString()

        // Assert
        assertEquals("Once", text)
    }

    @Test
    fun `toString returns daily for daily repeat`() {
        // Arrange
        val repeat = PolarAlarmRepeat.Daily

        // Act
        val text = repeat.toString()

        // Assert
        assertEquals("Daily", text)
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun checkFeature(
        api: BDBleApiImpl,
        session: BleDeviceSession,
        services: List<UUID>
    ): Pair<PolarBleApi.PolarBleSdkFeature, Boolean> {
        val method = BDBleApiImpl::class.java.declaredMethods.first { it.name == "checkAndReportFeatureReadiness" }
            .also { it.isAccessible = true }
        return suspendCoroutine { continuation ->
            val result = method.invoke(api, session, services, PolarBleSdkFeature.FEATURE_POLAR_ALARM, continuation)
            if (result !== COROUTINE_SUSPENDED) {
                continuation.resume(result as Pair<PolarBleApi.PolarBleSdkFeature, Boolean>)
            }
        }
    }
}

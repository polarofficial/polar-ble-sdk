package com.polar.sdk.impl

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanFilter
import android.content.Context
import android.content.IntentFilter
import android.os.ParcelUuid
import com.polar.androidcommunications.api.ble.model.BleDeviceSession
import com.polar.androidcommunications.api.ble.model.advertisement.BleAdvertisementContent
import com.polar.androidcommunications.api.ble.model.gatt.client.BlePfcClient
import com.polar.androidcommunications.api.ble.model.gatt.client.BlePfcClient.Companion.PFC_SERVICE
import com.polar.androidcommunications.api.ble.model.gatt.client.psftp.BlePsFtpClient
import com.polar.androidcommunications.api.ble.model.gatt.client.psftp.BlePsFtpUtils
import com.polar.androidcommunications.api.ble.model.polar.BlePolarDeviceCapabilitiesUtility
import com.polar.androidcommunications.enpoints.ble.bluedroid.host.BDScanCallback
import com.polar.sdk.api.PolarBleApi
import com.polar.sdk.api.PolarBleSdkOptions
import com.polar.sdk.api.PolarBleApiDefaultImpl
import com.polar.androidcommunications.api.ble.exceptions.BleDisconnected
import com.polar.sdk.api.errors.PolarBleSdkInstanceException
import com.polar.sdk.api.errors.PolarOperationNotSupported
import com.polar.sdk.api.errors.PolarSecurityModeException
import com.polar.sdk.api.errors.PolarSecurityModeException.Reason
import com.polar.sdk.api.errors.PolarServiceNotAvailable
import com.polar.sdk.api.model.CheckFirmwareUpdateStatus
import com.polar.sdk.api.model.FirmwareUpdateStatus
import com.polar.sdk.impl.utils.PolarBackupManager
import com.polar.sdk.impl.utils.PolarServiceClientUtils
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkConstructor
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert
import org.junit.Before
import org.junit.Test
import protocol.PftpNotification
import protocol.PftpRequest
import protocol.PftpResponse
import protocol.PftpError.PbPFtpError
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDateTime
import java.time.LocalDate
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import com.polar.androidcommunications.api.ble.BleDeviceListener
import com.polar.androidcommunications.api.ble.exceptions.BleControlPointCommandError
import com.polar.androidcommunications.api.ble.exceptions.BleInvalidMtu
import com.polar.androidcommunications.api.ble.model.gatt.client.BleBattClient
import com.polar.androidcommunications.api.ble.model.gatt.client.BleBattClient.Companion.BATTERY_SERVICE
import com.polar.androidcommunications.api.ble.model.gatt.client.BleHrClient
import com.polar.androidcommunications.http.client.RetrofitClient
import com.polar.androidcommunications.http.fwu.FirmwareUpdateApi
import com.polar.androidcommunications.http.fwu.FirmwareUpdateResponse
import com.polar.androidcommunications.http.fwu.FirmwareUpdateResponseHardwareVersion
import com.polar.androidcommunications.api.ble.model.gatt.client.BleHrClient.Companion.HR_SERVICE
import com.polar.androidcommunications.api.ble.model.gatt.client.ChargeState
import com.polar.androidcommunications.api.ble.model.gatt.client.pmd.BlePMDClient
import com.polar.androidcommunications.api.ble.model.gatt.client.pmd.PmdControlPointResponse.PmdControlPointResponseCode
import com.polar.androidcommunications.api.ble.model.gatt.client.pmd.PmdSdkMode
import com.polar.sdk.api.PolarBleApi.PolarDeviceDataType
import com.polar.sdk.api.PolarH10OfflineExerciseApi
import fi.polar.remote.representation.protobuf.Types.PbDate
import fi.polar.remote.representation.protobuf.Types.PbTime
import fi.polar.remote.representation.protobuf.Types.PbSystemDateTime
import fi.polar.remote.representation.protobuf.ExerciseSamples.PbExerciseSamples
import fi.polar.remote.representation.protobuf.Device
import fi.polar.remote.representation.protobuf.Structures
import fi.polar.remote.representation.protobuf.UserDeviceSettings
import fi.polar.remote.representation.protobuf.UserDeviceSettings.PbUserDeviceSettings
import fi.polar.remote.representation.protobuf.UserIds
import io.mockk.verify
import io.mockk.coVerify
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.ResponseBody
import retrofit2.Response
import retrofit2.Retrofit
import com.polar.sdk.impl.utils.PolarFileUtils
import com.polar.sdk.impl.utils.PolarActivityUtils
import com.polar.sdk.api.model.LedConfig
import com.polar.sdk.api.errors.PolarInvalidArgument
import com.polar.sdk.api.PolarBleApiCallbackProvider
import com.polar.sdk.api.RestApiEventPayload
import com.polar.sdk.api.model.PolarSensorSetting
import com.polar.androidcommunications.api.ble.model.gatt.client.pmd.PmdMeasurementType
import com.polar.androidcommunications.api.ble.model.gatt.client.pmd.errors.BleOnlineStreamClosed
import kotlinx.coroutines.CancellationException
import com.polar.sdk.impl.utils.PolarNightlyRechargeUtils
import com.polar.sdk.api.model.PolarExerciseEntry
import com.polar.sdk.api.errors.PolarBleSdkInternalException
import com.polar.sdk.api.errors.PolarSdkConcurrentApiCallException

class BDBleApiImplTest {

    private companion object {
        const val HR_DEVICE_ID = "E123456F"
    }

    private lateinit var context: Context

    @Before
    fun setUp() {
        BDBleApiImpl.clearInstance()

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

        val bluetoothAdapter = mockk<BluetoothAdapter>(relaxed = true)
        val bluetoothManager = mockk<BluetoothManager>(relaxed = true)
        every { bluetoothManager.adapter } returns bluetoothAdapter

        context = mockk(relaxed = true)
        every { context.applicationContext } returns context
        every { context.getSystemService(Context.BLUETOOTH_SERVICE) } returns bluetoothManager
        every { context.registerReceiver(any(), any<IntentFilter>()) } returns null
    }

    @Test
    fun `getInstance copies options and rejects conflicting options`() {
        // Arrange
        val features = setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_HR)
        val options = PolarBleSdkOptions().apply { automaticallySubscribeToHrNotifications = false }
        val api = BDBleApiImpl.getInstance(context, features, options)

        // Act
        options.automaticallySubscribeToHrNotifications = true
        val sameOptions = PolarBleSdkOptions().apply { automaticallySubscribeToHrNotifications = false }

        // Assert
        Assert.assertSame(api, BDBleApiImpl.getInstance(context, features, sameOptions))
        Assert.assertThrows(PolarBleSdkInstanceException::class.java) {
            BDBleApiImpl.getInstance(context, features, options)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `setupDevice does not automatically observe HR when opted out`() = runBlocking {
        // Arrange
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val options = PolarBleSdkOptions().apply { automaticallySubscribeToHrNotifications = false }
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_HR), options)
        val session = mockk<BleDeviceSession>(relaxed = true)
        val hrClient = mockk<BleHrClient>(relaxed = true)
        val disabled = CompletableDeferred<Unit>()
        every { session.polarDeviceId } returns "E123456F"
        every { session.address } returns "01:02:03:04:05:06"
        every { session.fetchClient(HR_SERVICE) } returns hrClient
        every { session.monitorServicesDiscovered(any()) } returns CompletableDeferred(listOf(HR_SERVICE))
        coEvery { hrClient.disableHrNotificationsIfIdle() } coAnswers { disabled.complete(Unit); Unit }
        coEvery { hrClient.clientReady(any()) } just runs

        try {
            // Act
            val setup = BDBleApiImpl::class.java.getDeclaredMethod("setupDevice", BleDeviceSession::class.java)
            setup.isAccessible = true
            setup.invoke(api, session)
            withTimeout(5_000) { disabled.await() }

            // Assert
            verify(exactly = 0) { hrClient.observeHrNotifications(any()) }
        } finally {
            api.shutDown()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `defaultImplementation with options returns the options instance`() {
        // Arrange
        val features = setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_HR)
        val options = PolarBleSdkOptions().apply { automaticallySubscribeToHrNotifications = false }

        // Act
        val api = PolarBleApiDefaultImpl.defaultImplementation(context, features, options)

        // Assert
        Assert.assertSame(api, BDBleApiImpl.getInstance(context, features, options))
        Assert.assertThrows(PolarBleSdkInstanceException::class.java) {
            PolarBleApiDefaultImpl.defaultImplementation(context, features)
        }
    }

    @Test
    fun `startHrStreaming uses automatic notifications by default`() = runTest {
        // Arrange
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_HR))
        val hrClient = mockHrClientConnection(HR_DEVICE_ID)
        every { hrClient.observeHrNotifications(true) } returns flowOf(hrNotification(72))

        try {
            // Act
            val samples = api.startHrStreaming(HR_DEVICE_ID).toList()

            // Assert
            Assert.assertEquals(72, samples.single().samples.single().hr)
            verify(exactly = 0) { hrClient.observeHrNotificationsOnDemand() }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `startHrStreaming uses on-demand notifications when automatic HR is disabled`() = runTest {
        // Arrange
        val options = PolarBleSdkOptions().apply { automaticallySubscribeToHrNotifications = false }
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_HR), options)
        val hrClient = mockHrClientConnection(HR_DEVICE_ID)
        every { hrClient.observeHrNotificationsOnDemand() } returns flowOf(hrNotification(64))

        try {
            // Act
            val samples = api.startHrStreaming(HR_DEVICE_ID).toList()

            // Assert
            Assert.assertEquals(64, samples.single().samples.single().hr)
            verify(exactly = 0) { hrClient.observeHrNotifications(any()) }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `stopHrStreaming stops automatic notifications by default`() = runTest {
        // Arrange
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_HR))
        val hrClient = mockHrClientConnection(HR_DEVICE_ID)
        every { hrClient.stopObserveHrNotifications(true) } returns Result.success(Unit)

        try {
            // Act
            api.stopHrStreaming(HR_DEVICE_ID)

            // Assert
            verify(exactly = 1) { hrClient.stopObserveHrNotifications(true) }
            coVerify(exactly = 0) { hrClient.stopHrNotificationsOnDemand() }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `stopHrStreaming stops on-demand notifications when automatic HR is disabled`() = runTest {
        // Arrange
        val options = PolarBleSdkOptions().apply { automaticallySubscribeToHrNotifications = false }
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_HR), options)
        val hrClient = mockHrClientConnection(HR_DEVICE_ID)
        coEvery { hrClient.stopHrNotificationsOnDemand() } just runs

        try {
            // Act
            api.stopHrStreaming(HR_DEVICE_ID)

            // Assert
            coVerify(exactly = 1) { hrClient.stopHrNotificationsOnDemand() }
            verify(exactly = 0) { hrClient.stopObserveHrNotifications(any()) }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `setupDevice keeps other services running when HR disable fails`() {
        assertOtherServicesRunWhenHrDisableThrows(BleDisconnected())
    }

    @Test
    fun `setupDevice keeps other services running when HR disable is cancelled`() {
        assertOtherServicesRunWhenHrDisableThrows(CancellationException("HR disable cancelled"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun assertOtherServicesRunWhenHrDisableThrows(error: Throwable) = runBlocking {
        // Arrange
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val options = PolarBleSdkOptions().apply { automaticallySubscribeToHrNotifications = false }
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_HR), options)
        val callback = mockk<PolarBleApiCallbackProvider>(relaxed = true)
        api.setApiCallback(callback)
        val session = mockk<BleDeviceSession>(relaxed = true)
        val hrClient = mockk<BleHrClient>(relaxed = true)
        val battClient = mockk<BleBattClient>(relaxed = true)
        val disableFailed = CompletableDeferred<Unit>()
        val levelReceived = CompletableDeferred<Unit>()
        every { session.polarDeviceId } returns HR_DEVICE_ID
        every { session.address } returns "01:02:03:04:05:06"
        every { session.fetchClient(HR_SERVICE) } returns hrClient
        every { session.fetchClient(BATTERY_SERVICE) } returns battClient
        every { session.monitorServicesDiscovered(any()) } returns CompletableDeferred(listOf(HR_SERVICE, BATTERY_SERVICE))
        coEvery { hrClient.disableHrNotificationsIfIdle() } coAnswers { disableFailed.complete(Unit); throw error }
        every { battClient.monitorBatteryStatus(true) } returns flow { disableFailed.await(); emit(80) }
        every { battClient.monitorChargingStatus(true) } returns emptyFlow()
        every { battClient.monitorPowerSourcesState(true) } returns emptyFlow()
        every { callback.batteryLevelReceived(HR_DEVICE_ID, 80) } answers { levelReceived.complete(Unit); Unit }

        try {
            // Act
            val setup = BDBleApiImpl::class.java.getDeclaredMethod("setupDevice", BleDeviceSession::class.java)
            setup.isAccessible = true
            setup.invoke(api, session)
            withTimeout(5_000) { levelReceived.await() }

            // Assert
            coVerify(exactly = 1) { hrClient.disableHrNotificationsIfIdle() }
            verify(exactly = 1) { callback.batteryLevelReceived(HR_DEVICE_ID, 80) }
        } finally {
            api.shutDown()
            Dispatchers.resetMain()
        }
    }

    private fun mockHrClientConnection(deviceId: String): BleHrClient {
        val client = mockk<BleHrClient>()
        val session = mockk<BleDeviceSession>()
        every { session.fetchClient(HR_SERVICE) } returns client
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionServiceReady(deviceId, HR_SERVICE, any()) } returns session
        return client
    }

    private fun hrNotification(hr: Int) = BleHrClient.HrNotificationData(
        hr, sensorContact = true, energy = 0, rrs = emptyList(), rrsMs = emptyList(),
        sensorContactSupported = true, rrPresent = false
    )

    @Test
    fun `concurrent guarded suspend call throws concurrent api exception`() = runTest {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(
            context,
            setOf(
                PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER,
                PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL,
                PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_SLEEP_DATA
            )
        )
        val (client, _) = mockPsFtpConnection(deviceId)
        initCapabilityForFirmwareTest("polar", BlePolarDeviceCapabilitiesUtility.FileSystemType.POLAR_FILE_SYSTEM_V2, false)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        coEvery { client.request(any()) } coAnswers {
            started.complete(Unit)
            release.await()
            ByteArrayOutputStream()
        }

        try {
            val first = launch { api.getLogConfig(deviceId) }
            started.await()

            val thrown = Assert.assertThrows(PolarSdkConcurrentApiCallException::class.java) {
                runBlocking { api.getSleep(deviceId, LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 2)) }
            }
            Assert.assertTrue(thrown.message!!.contains("getSleep"))

            release.complete(Unit)
            first.join()
        } finally {
            resetCapabilityUtilityState()
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `guard releases after suspend failure allowing next call`() = runTest {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(
            context,
            setOf(
                PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER,
                PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL
            )
        )
        val (client, _) = mockPsFtpConnection(deviceId)
        initCapabilityForFirmwareTest("polar", BlePolarDeviceCapabilitiesUtility.FileSystemType.POLAR_FILE_SYSTEM_V2, false)
        var first = true
        coEvery { client.request(any()) } coAnswers {
            if (first) {
                first = false
                throw RuntimeException("boom")
            }
            ByteArrayOutputStream()
        }

        try {
            Assert.assertThrows(RuntimeException::class.java) {
                runBlocking { api.getLogConfig(deviceId) }
            }
            api.getLogConfig(deviceId)
        } finally {
            resetCapabilityUtilityState()
            unmockkObject(PolarServiceClientUtils)
        }
    }

    private fun concurrentCallRejected(
        firstIdentifier: String,
        secondIdentifier: String,
        configureLookup: () -> Unit
    ) = runTest {
        val api = BDBleApiImpl.getInstance(
            context,
            setOf(
                PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER,
                PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL,
                PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_SLEEP_DATA
            )
        )
        val (client, _) = mockPsFtpConnection(firstIdentifier)
        configureLookup()
        initCapabilityForFirmwareTest("polar", BlePolarDeviceCapabilitiesUtility.FileSystemType.POLAR_FILE_SYSTEM_V2, false)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { client.request(any()) } coAnswers {
            started.complete(Unit)
            release.await()
            ByteArrayOutputStream()
        }

        try {
            val first = launch { api.getLogConfig(firstIdentifier) }
            started.await()

            Assert.assertThrows(PolarSdkConcurrentApiCallException::class.java) {
                runBlocking { api.getSleep(secondIdentifier, LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 2)) }
            }

            release.complete(Unit)
            first.join()
        } finally {
            resetCapabilityUtilityState()
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `guard rejects second call when device id and bt address resolve to the same session`() {
        // Arrange
        val deviceId = "E123456F"
        val address = "00:11:22:33:44:55"
        val resolved = mockk<BleDeviceSession>()
        every { resolved.address } returns address

        // Act & Assert
        concurrentCallRejected(deviceId, address) {
            every { PolarServiceClientUtils.fetchSession(any(), any()) } returns resolved
        }
    }

    @Test
    fun `guard rejects second call when session lookup throws and identifiers match after normalizing`() {
        // Arrange
        val deviceId = "E123456F"

        // Act & Assert
        concurrentCallRejected(deviceId, deviceId.lowercase()) {
            every { PolarServiceClientUtils.fetchSession(any(), any()) } throws RuntimeException("lookup failed")
        }
    }

    @After
    fun tearDown() {
        BDBleApiImpl.clearInstance()
        unmockkStatic(ParcelUuid::class)
        unmockkConstructor(IntentFilter::class)
        unmockkConstructor(ScanFilter.Builder::class)
        unmockkConstructor(BDScanCallback::class)
    }

    @Test
    fun `connectToDevice resolves known device by ID without waiting for advertisements`() = runTest {
        val (api, listener) = mockConnectionListener()
        api.javaClass.getDeclaredField("apiScope").also { it.isAccessible = true }.set(api, this)
        val target = mockConnectionSession("12345678", "AA:BB:CC:00:00:01")
        val other = mockConnectionSession("87654321", "AA:BB:CC:00:00:02")
        every { listener.deviceSessions() } returns emptySet()
        every { listener.search(true) } returns flowOf(other, target)

        api.connectToDevice("12345678")
        testScheduler.advanceUntilIdle()

        verify(exactly = 1) { listener.search(true) }
        verify(exactly = 0) { listener.search(false) }
        verify(exactly = 1) { listener.openSessionDirect(target) }
        verify(exactly = 0) { listener.openSessionDirect(other) }
    }

    @Test
    fun `connectToDevice resolves known device by MAC without advertisements`() = runTest {
        val (api, listener) = mockConnectionListener()
        api.javaClass.getDeclaredField("apiScope").also { it.isAccessible = true }.set(api, this)
        val target = mockConnectionSession("12345678", "AA:BB:CC:00:00:01")
        every { listener.deviceSessions() } returns emptySet()
        every { listener.search(true) } returns flowOf(target)

        api.connectToDevice("AA:BB:CC:00:00:01")
        testScheduler.advanceUntilIdle()

        verify(exactly = 1) { listener.openSessionDirect(target) }
    }

    @Test
    fun `connectToDevice still waits for scan result when target is not known`() = runTest {
        val (api, listener) = mockConnectionListener()
        api.javaClass.getDeclaredField("apiScope").also { it.isAccessible = true }.set(api, this)
        val results = MutableSharedFlow<BleDeviceSession>()
        val target = mockConnectionSession("12345678", "AA:BB:CC:00:00:01")
        every { listener.deviceSessions() } returns emptySet()
        every { listener.search(true) } returns results

        api.connectToDevice("12345678")
        testScheduler.advanceUntilIdle()
        verify(exactly = 0) { listener.openSessionDirect(any()) }
        results.emit(target)
        testScheduler.advanceUntilIdle()

        verify(exactly = 1) { listener.openSessionDirect(target) }
    }

    @Test
    fun `connectToDevice opens existing parked session only once`() = runTest {
        val (api, listener) = mockConnectionListener()
        api.javaClass.getDeclaredField("apiScope").also { it.isAccessible = true }.set(api, this)
        val target = mockConnectionSession("12345678", "AA:BB:CC:00:00:01")
        every { target.sessionState } returns BleDeviceSession.DeviceSessionState.SESSION_OPEN_PARK
        every { listener.deviceSessions() } returns setOf(target)

        api.connectToDevice("12345678")
        testScheduler.advanceUntilIdle()

        verify(exactly = 1) { listener.openSessionDirect(target) }
        verify(exactly = 0) { listener.search(any()) }
    }

    @Test
    fun `autoConnectToDevice connects when the window ends even without further advertisements`() = runTest {
        val (api, listener) = mockConnectionListener()
        api.javaClass.getDeclaredField("apiScope").also { it.isAccessible = true }.set(api, this)
        val target = mockConnectionSession("12345678", "AA:BB:CC:00:00:01")
        every { target.medianRssi } returns -50
        every { target.isConnectableAdvertisement } returns true
        val results = MutableSharedFlow<BleDeviceSession>()
        every { listener.search(false) } returns results

        val call = launch { api.autoConnectToDevice(-60, null, 2, java.util.concurrent.TimeUnit.SECONDS, null) }
        testScheduler.runCurrent()
        results.emit(target)
        // Only one advertisement: the old implementation waited for another one to end the window.
        testScheduler.advanceTimeBy(2_001)
        testScheduler.runCurrent()

        Assert.assertTrue(call.isCompleted)
        verify(exactly = 1) { listener.openSessionDirect(target) }
    }

    @Test
    fun `autoConnectToDevice is superseded by a newer call so searches do not pile up`() = runTest {
        val (api, listener) = mockConnectionListener()
        api.javaClass.getDeclaredField("apiScope").also { it.isAccessible = true }.set(api, this)
        val target = mockConnectionSession("12345678", "AA:BB:CC:00:00:01")
        every { target.medianRssi } returns -50
        every { target.isConnectableAdvertisement } returns true
        val results = MutableSharedFlow<BleDeviceSession>()
        every { listener.search(false) } returns results

        val first = launch { api.autoConnectToDevice(-60, null, 2, java.util.concurrent.TimeUnit.SECONDS, null) }
        testScheduler.runCurrent()
        Assert.assertEquals(1, results.subscriptionCount.value)
        val second = launch { api.autoConnectToDevice(-60, null, 2, java.util.concurrent.TimeUnit.SECONDS, null) }
        testScheduler.runCurrent()

        // The first search ended without connecting; only one search collector is left.
        Assert.assertTrue(first.isCompleted)
        Assert.assertFalse(second.isCompleted)
        Assert.assertEquals(1, results.subscriptionCount.value)

        results.emit(target)
        testScheduler.advanceTimeBy(2_001)
        testScheduler.runCurrent()

        Assert.assertTrue(second.isCompleted)
        Assert.assertEquals(0, results.subscriptionCount.value)
        verify(exactly = 1) { listener.openSessionDirect(target) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `setupDevice delivers each automatic HR notification once`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            // Arrange
            val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_HR))
            api.javaClass.getDeclaredField("apiScope").also { it.isAccessible = true }.set(api, this)
            val callback = mockk<PolarBleApiCallbackProvider>(relaxed = true)
            api.setApiCallback(callback)
            val hrClient = mockk<BleHrClient>(relaxed = true)
            every { hrClient.observeHrNotifications(any()) } returns flowOf(hrNotification(60))
            coEvery { hrClient.clientReady(any()) } just runs
            val session = mockConnectionSession("12345678", "AA:BB:CC:00:00:01")
            every { session.sessionState } returns BleDeviceSession.DeviceSessionState.SESSION_OPEN
            every { session.fetchClient(HR_SERVICE) } returns hrClient
            every { session.monitorServicesDiscovered(any()) } returns CompletableDeferred(listOf(HR_SERVICE))

            // Act
            BDBleApiImpl::class.java.getDeclaredMethod("setupDevice", BleDeviceSession::class.java)
                .also { it.isAccessible = true }
                .invoke(api, session)
            testScheduler.advanceUntilIdle()

            // Assert
            verify(exactly = 1) { hrClient.observeHrNotifications(any()) }
            verify(exactly = 1) { callback.hrNotificationReceived("12345678", any()) }
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun mockConnectionListener(): Pair<BDBleApiImpl, BleDeviceListener> {
        val api = BDBleApiImpl.getInstance(context, emptySet())
        val listener = mockk<BleDeviceListener>(relaxed = true)
        every { listener.monitorDeviceSessionState() } returns emptyFlow()
        api.javaClass.getDeclaredField("listener").also { it.isAccessible = true }.set(api, listener)
        return Pair(api, listener)
    }

    private fun mockConnectionSession(deviceId: String, address: String): BleDeviceSession {
        val session = mockk<BleDeviceSession>(relaxed = true)
        val content = BleAdvertisementContent().apply { processName("Polar 360 $deviceId") }
        every { session.advertisementContent } returns content
        every { session.polarDeviceId } returns deviceId
        every { session.address } returns address
        every { session.sessionState } returns BleDeviceSession.DeviceSessionState.SESSION_CLOSED
        return session
    }

    @Test
    fun `searchForDevice uses nearby results and applies the requested name prefix`() = runTest {
        val (api, listener) = mockConnectionListener()
        val target = mockConnectionSession("12345678", "AA:BB:CC:00:00:01")
        every { target.sessionState } returns BleDeviceSession.DeviceSessionState.SESSION_OPENING
        val custom = mockConnectionSession("87654321", "AA:BB:CC:00:00:02")
        custom.advertisementContent.apply {
            advertisementDeviceNamePrefix = "Custom"
            processName("Custom 360 87654321")
        }
        every { listener.searchForNearbyDevices() } returns flowOf(target, custom)

        Assert.assertEquals(listOf("12345678", "87654321"), api.searchForDevice().toList().map { it.deviceId })
        Assert.assertEquals(listOf("12345678"), api.searchForDevice("Polar 360").toList().map { it.deviceId })
        Assert.assertTrue(api.searchForDevice("Polar H10").toList().isEmpty())
        verify(exactly = 0) { listener.search(any()) }
    }

    @Test
    fun `searchForDevice with the default listener fallback does not fetch known devices`() = runTest {
        val (api, listener) = mockConnectionListener()
        val target = mockConnectionSession("12345678", "AA:BB:CC:00:00:01")
        every { listener.searchForNearbyDevices() } answers { callOriginal() }
        every { listener.search(false) } returns flowOf(target)

        Assert.assertEquals(listOf("12345678"), api.searchForDevice().toList().map { it.deviceId })
        verify(exactly = 0) { listener.search(true) }
    }

    private fun mockPfcConnection(deviceId: String): Pair<BlePfcClient, BleDeviceSession> {
        val pfcClient = mockk<BlePfcClient>()
        val session = mockk<BleDeviceSession>()
        val advContent = mockk<BleAdvertisementContent>()

        every { session.advertisementContent } returns advContent
        every { session.advertisementContent.polarDeviceId } returns deviceId
        every { session.sessionState } returns BleDeviceSession.DeviceSessionState.SESSION_OPEN
        every { session.fetchClient(PFC_SERVICE) } returns pfcClient

        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPsPfcClientReady(deviceId, any()) } returns session

        return Pair(pfcClient, session)
    }

    private fun mockPsFtpConnection(deviceId: String): Pair<BlePsFtpClient, BleDeviceSession> {
        val client = mockk<BlePsFtpClient>()
        val session = mockk<BleDeviceSession>()
        val advContent = mockk<BleAdvertisementContent>()

        every { session.advertisementContent } returns advContent
        every { session.advertisementContent.polarDeviceId } returns deviceId
        every { session.polarDeviceType } returns "H10"
        every { session.sessionState } returns BleDeviceSession.DeviceSessionState.SESSION_OPEN
        every { session.fetchClient(BlePsFtpUtils.RFC77_PFTP_SERVICE) } returns client
        every { client.isServiceDiscovered } returns true
        every { client.getNotificationAtomicInteger(any()) } returns AtomicInteger(0)
        every { session.markExpectedDeviceCommandDisconnect(any(), any(), any()) } just runs

        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPsFtpClientReady(deviceId, any()) } returns session

        return Pair(client, session)
    }

    private fun resetCapabilityUtilityState() {
        val initializedField = BlePolarDeviceCapabilitiesUtility::class.java.getDeclaredField("initialized")
        initializedField.isAccessible = true
        initializedField.setBoolean(null, false)
    }

    /**
     * Builds a valid [PbUserDeviceSettings] proto with the minimum required fields
     * so it can be returned as a mock PFTP response without triggering parse errors.
     */
    private fun buildValidUserDeviceSettingsBytes(): ByteArrayOutputStream {
        val pbDate = PbDate.newBuilder().setYear(2024).setMonth(1).setDay(1).build()
        val pbTime = PbTime.newBuilder().setHour(0).setMinute(0).setSeconds(0).build()
        val pbSystemDateTime = PbSystemDateTime.newBuilder()
            .setDate(pbDate).setTime(pbTime).setTrusted(false).build()
        val settings = PbUserDeviceSettings.newBuilder()
            .setGeneralSettings(UserDeviceSettings.PbUserDeviceGeneralSettings.getDefaultInstance())
            .setLastModified(pbSystemDateTime)
            .build()
        val baos = ByteArrayOutputStream()
        settings.writeTo(baos)
        return baos
    }

    private fun createFirmwareZip(vararg files: Pair<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        val zos = ZipOutputStream(baos)
        for ((name, data) in files) {
            zos.putNextEntry(ZipEntry(name))
            zos.write(data)
            zos.closeEntry()
        }
        zos.close()
        return baos.toByteArray()
    }

    private fun initCapabilityForFirmwareTest(
        deviceType: String,
        fileSystemType: BlePolarDeviceCapabilitiesUtility.FileSystemType,
        isDeviceSensor: Boolean
    ) {
        val fsTypeStr = when (fileSystemType) {
            BlePolarDeviceCapabilitiesUtility.FileSystemType.H10_FILE_SYSTEM -> "H10_FILE_SYSTEM"
            BlePolarDeviceCapabilitiesUtility.FileSystemType.POLAR_FILE_SYSTEM_V2 -> "POLAR_FILE_SYSTEM_V2"
            else -> "UNKNOWN_FILE_SYSTEM"
        }
        val config = BlePolarDeviceCapabilitiesUtility.DeviceCapabilitiesConfig(
            version = "test",
            devices = mapOf(
                deviceType.lowercase() to BlePolarDeviceCapabilitiesUtility.DeviceCapabilities(
                    recordingSupported = fileSystemType == BlePolarDeviceCapabilitiesUtility.FileSystemType.H10_FILE_SYSTEM,
                    fileSystemType = fsTypeStr,
                    isDeviceSensor = isDeviceSensor
                )
            ),
            defaults = BlePolarDeviceCapabilitiesUtility.DefaultsSection(
                recordingSupported = false,
                fileSystemType = "POLAR_FILE_SYSTEM_V2",
                isDeviceSensor = false
            )
        )
        val outerClass = BlePolarDeviceCapabilitiesUtility::class.java
        outerClass.getDeclaredField("initialized").also { it.isAccessible = true }.setBoolean(null, true)
        outerClass.getDeclaredField("config").also { it.isAccessible = true }.set(null, config)
    }

    private fun mockFirmwareConnection(
        deviceId: String,
        deviceType: String
    ): Pair<BlePsFtpClient, BleDeviceSession> {
        val (client, session) = mockPsFtpConnection(deviceId)
        every { session.polarDeviceType } returns deviceType
        every {
            PolarServiceClientUtils.sessionPsPfcClientReady(deviceId, any())
        } throws PolarServiceNotAvailable()
        return Pair(client, session)
    }

    @Test
    fun `device initiated stream stop does not send redundant stop command`() = runTest {
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING))
        val (client, session) = mockPmdClientConnection(deviceId)
        val stopped = BleOnlineStreamClosed("Stop command from device")
        coEvery { client.startMeasurement(any(), any(), any(), any()) } returns Unit
        every { client.monitorAccNotifications(any()) } returns flow {
            throw CancellationException("Channel closed due to error", stopped)
        }

        try {
            val error = runCatching {
                api.startAccStreaming(deviceId, PolarSensorSetting(emptyMap())).toList()
            }.exceptionOrNull()
            Assert.assertNotNull(error)
            Assert.assertTrue(generateSequence(error) { it.cause }.any { it === stopped })
            coVerify(exactly = 0) { client.stopMeasurement(any()) }
            verify(exactly = 0) { session.sessionState }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `regular stream cancellation still sends stop command`() = runTest {
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING))
        val (client, session) = mockPmdClientConnection(deviceId)
        every { session.sessionState } returns BleDeviceSession.DeviceSessionState.SESSION_OPEN
        every { session.address } returns deviceId
        coEvery { client.startMeasurement(any(), any(), any(), any()) } returns Unit
        coEvery { client.stopMeasurement(any()) } returns Unit
        every { client.monitorAccNotifications(any()) } returns flow {
            throw CancellationException("Cancelled by caller")
        }

        try {
            runCatching { api.startAccStreaming(deviceId, PolarSensorSetting(emptyMap())).toList() }
            coVerify(timeout = 3000, exactly = 1) { client.stopMeasurement(PmdMeasurementType.ACC) }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    // ── mockPmdClientConnection helper ────────────────────────────────────────
    private fun mockPmdClientConnection(deviceId: String): Pair<BlePMDClient, BleDeviceSession> {
        val client = mockk<BlePMDClient>()
        val session = mockk<BleDeviceSession>()
        every { session.fetchClient(BlePMDClient.PMD_SERVICE) } returns client
        every { client.isServiceDiscovered } returns true

        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPmdClientReady(deviceId, any()) } returns session

        return Pair(client, session)
    }

    @Test
    fun `updateFirmware throws when device session is not found`() {
        // Arrange
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPsFtpClientReady(deviceId, any()) } throws PolarServiceNotAvailable()

        try {
            // Act & Assert
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.updateFirmware(deviceId, "file:///nonexistent.zip").toList() }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun singletonInstanceForPolarBleSDK() {
        // Arrange
        val polarBleApiDefaultInstance =
            BDBleApiImpl.getInstance(
                context,
                setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_DEVICE_INFO)
            )

        // Act
        val polarBleApiSecondInstance =
            BDBleApiImpl.getInstance(
                context,
                setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_DEVICE_INFO)
            )

        // Assert
        Assert.assertEquals(polarBleApiDefaultInstance, polarBleApiSecondInstance)
    }

    @Test
    fun singletonInstanceNotPossibleIfDifferentFeaturesRequired() {

        // Arrange
        BDBleApiImpl.getInstance(
            context,
            setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_DEVICE_INFO)
        )

        // Act && Assert
        Assert.assertThrows(PolarBleSdkInstanceException::class.java) {
            BDBleApiImpl.getInstance(
                context,
                setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER)
            )
        }
    }

    @Test
    fun `setLocalTime sends different UTC and local time values for non-UTC timezone`() = runTest {
        // Arrange
        val deviceId = "E123456F"
        val localDateTime = LocalDateTime.of(2024, 3, 15, 12, 0, 0)

        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER))
        val (client, session) = mockPsFtpConnection(deviceId)

        val originalTz = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("GMT+02:00"))

        val capturedQueryIds = mutableListOf<Int>()
        val capturedQueryParams = mutableListOf<ByteArray?>()
        coEvery { client.query(capture(capturedQueryIds), captureNullable(capturedQueryParams)) } returns ByteArrayOutputStream()

        try {
            // Act
            api.setLocalTime(deviceId, localDateTime)
        } finally {
            TimeZone.setDefault(originalTz)
            unmockkObject(PolarServiceClientUtils)
        }

        // Assert – two queries were sent: SET_SYSTEM_TIME and SET_LOCAL_TIME
        val systemTimeIndex = capturedQueryIds.indexOf(PftpRequest.PbPFtpQuery.SET_SYSTEM_TIME_VALUE)
        val localTimeIndex = capturedQueryIds.indexOf(PftpRequest.PbPFtpQuery.SET_LOCAL_TIME_VALUE)
        Assert.assertTrue("SET_SYSTEM_TIME_VALUE query was not sent", systemTimeIndex >= 0)
        Assert.assertTrue("SET_LOCAL_TIME_VALUE query was not sent", localTimeIndex >= 0)

        val systemTimeParams = PftpRequest.PbPFtpSetSystemTimeParams.parseFrom(capturedQueryParams[systemTimeIndex])
        val localTimeParams = PftpRequest.PbPFtpSetLocalTimeParams.parseFrom(capturedQueryParams[localTimeIndex])

        // Local time stays at 12:00, UTC is 10:00 (GMT+2 offset)
        Assert.assertEquals("Local time hour should be preserved", 12, localTimeParams.time.hour)
        Assert.assertEquals("System/UTC time hour should be 2 hours behind local (GMT+2)", 10, systemTimeParams.time.hour)
        Assert.assertNotEquals(
            "Local time and UTC system time must differ for a non-UTC timezone",
            localTimeParams.time.hour,
            systemTimeParams.time.hour
        )
        Assert.assertTrue("System time must be marked as trusted", systemTimeParams.trusted)
    }

    @Test
    fun `setLocalTime throws when SET_LOCAL_TIME_VALUE query fails`() = runTest {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER))
        val (client, _) = mockPsFtpConnection(deviceId)
        coEvery { client.query(PftpRequest.PbPFtpQuery.SET_SYSTEM_TIME_VALUE, any()) } returns ByteArrayOutputStream()
        coEvery { client.query(PftpRequest.PbPFtpQuery.SET_LOCAL_TIME_VALUE, any()) } throws RuntimeException("connection lost")
        try {
            Assert.assertThrows(RuntimeException::class.java) {
                runBlocking { api.setLocalTime(deviceId, LocalDateTime.of(2024, 1, 1, 12, 0, 0)) }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `setLocalTime still completes when SET_SYSTEM_TIME_VALUE query fails`() = runTest {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER))
        val (client, _) = mockPsFtpConnection(deviceId)
        coEvery { client.query(PftpRequest.PbPFtpQuery.SET_SYSTEM_TIME_VALUE, any()) } throws RuntimeException("system time not supported")
        coEvery { client.query(PftpRequest.PbPFtpQuery.SET_LOCAL_TIME_VALUE, any()) } returns ByteArrayOutputStream()
        try {
            // Should not throw — setSystemTime errors are intentionally swallowed
            api.setLocalTime(deviceId, LocalDateTime.of(2024, 1, 1, 12, 0, 0))
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `getSensorInitiatedSecurityMode returns true when device payload byte is 1`() = runTest {
        // Arrange
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FEATURES_CONFIGURATION_SERVICE))
        val (pfcClient, _) = mockPfcConnection(deviceId)

        // data[0]=responseCode, data[1]=opCode, data[2]=status, data[3]=payload[0]=1 (enabled)
        val response = BlePfcClient.PfcResponse(
            byteArrayOf(0x02, BlePfcClient.PfcMessage.PFC_REQUEST_SENSOR_INITIATED_SECURITY_MODE.numVal.toByte(), 0x01, 0x01)
        )
        coEvery { pfcClient.sendControlPointCommand(BlePfcClient.PfcMessage.PFC_REQUEST_SENSOR_INITIATED_SECURITY_MODE, 0) } returns response

        try {
            // Act
            val result = api.getSensorInitiatedSecurityMode(deviceId)

            // Assert
            Assert.assertTrue("Expected getSensorInitiatedSecurityMode to return true when payload byte is 1", result)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `getSensorInitiatedSecurityMode returns false when device payload byte is 0`() = runTest {
        // Arrange
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FEATURES_CONFIGURATION_SERVICE))
        val (pfcClient, _) = mockPfcConnection(deviceId)

        // data[3]=payload[0]=0 (disabled)
        val response = BlePfcClient.PfcResponse(
            byteArrayOf(0x02, BlePfcClient.PfcMessage.PFC_REQUEST_SENSOR_INITIATED_SECURITY_MODE.numVal.toByte(), 0x01, 0x00)
        )
        coEvery { pfcClient.sendControlPointCommand(BlePfcClient.PfcMessage.PFC_REQUEST_SENSOR_INITIATED_SECURITY_MODE, 0) } returns response

        try {
            // Act
            val result = api.getSensorInitiatedSecurityMode(deviceId)

            // Assert
            Assert.assertFalse("Expected getSensorInitiatedSecurityMode to return false when payload byte is 0", result)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `getSensorInitiatedSecurityMode returns false when device response has no payload`() = runTest {
        // Arrange
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FEATURES_CONFIGURATION_SERVICE))
        val (pfcClient, _) = mockPfcConnection(deviceId)

        // Only 3 bytes → no payload (payload remains null)
        val response = BlePfcClient.PfcResponse(
            byteArrayOf(0x02, BlePfcClient.PfcMessage.PFC_REQUEST_SENSOR_INITIATED_SECURITY_MODE.numVal.toByte(), 0x01)
        )
        coEvery { pfcClient.sendControlPointCommand(BlePfcClient.PfcMessage.PFC_REQUEST_SENSOR_INITIATED_SECURITY_MODE, 0) } returns response

        try {
            // Act
            val result = api.getSensorInitiatedSecurityMode(deviceId)

            // Assert
            Assert.assertFalse("Expected getSensorInitiatedSecurityMode to return false when payload is absent", result)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `setSensorInitiatedSecurityMode enable=true completes successfully when device responds with status 1`() = runTest {
        // Arrange
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FEATURES_CONFIGURATION_SERVICE))
        val (pfcClient, _) = mockPfcConnection(deviceId)

        // data[0]=responseCode, data[1]=opCode, data[2]=status(1=success)
        val successResponse = BlePfcClient.PfcResponse(
            byteArrayOf(0x02, BlePfcClient.PfcMessage.PFC_CONFIGURE_SENSOR_INITIATED_SECURITY_MODE.numVal.toByte(), 0x01)
        )
        coEvery { pfcClient.sendControlPointCommand(BlePfcClient.PfcMessage.PFC_CONFIGURE_SENSOR_INITIATED_SECURITY_MODE, 1) } returns successResponse

        try {
            // Act & Assert – should complete without throwing
            api.setSensorInitiatedSecurityMode(deviceId, enable = true)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `setSensorInitiatedSecurityMode enable=false completes successfully when device responds with status 1`() = runTest {
        // Arrange
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FEATURES_CONFIGURATION_SERVICE))
        val (pfcClient, _) = mockPfcConnection(deviceId)

        val successResponse = BlePfcClient.PfcResponse(
            byteArrayOf(0x02, BlePfcClient.PfcMessage.PFC_CONFIGURE_SENSOR_INITIATED_SECURITY_MODE.numVal.toByte(), 0x01)
        )
        coEvery { pfcClient.sendControlPointCommand(BlePfcClient.PfcMessage.PFC_CONFIGURE_SENSOR_INITIATED_SECURITY_MODE, 0) } returns successResponse

        try {
            // Act & Assert – should complete without throwing
            api.setSensorInitiatedSecurityMode(deviceId, enable = false)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `setSensorInitiatedSecurityMode throws PolarOperationNotSupported when device responds with status other than 1`() = runTest {
        // Arrange
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FEATURES_CONFIGURATION_SERVICE))
        val (pfcClient, _) = mockPfcConnection(deviceId)

        // status = 0x00 means not supported
        val failResponse = BlePfcClient.PfcResponse(
            byteArrayOf(0x02, BlePfcClient.PfcMessage.PFC_CONFIGURE_SENSOR_INITIATED_SECURITY_MODE.numVal.toByte(), 0x00)
        )
        coEvery { pfcClient.sendControlPointCommand(BlePfcClient.PfcMessage.PFC_CONFIGURE_SENSOR_INITIATED_SECURITY_MODE, any<Int>()) } returns failResponse

        try {
            // Act & Assert
            Assert.assertThrows(PolarOperationNotSupported::class.java) {
                runBlocking {
                    api.setSensorInitiatedSecurityMode(deviceId, enable = true)
                }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `setHibernateMode sends RESET notification with hibernate=true sleep=true doFactoryDefaults=false`() = runTest {
        // Arrange
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockPsFtpConnection(deviceId)

        val capturedNotificationIds = mutableListOf<Int>()
        val capturedNotificationParams = mutableListOf<ByteArray?>()
        coEvery {
            client.sendNotification(capture(capturedNotificationIds), captureNullable(capturedNotificationParams))
        } just runs

        try {
            // Act
            api.setHibernateMode(deviceId)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }

        // Assert
        Assert.assertEquals("Expected exactly one notification", 1, capturedNotificationIds.size)
        Assert.assertEquals(
            "Expected RESET notification",
            PftpNotification.PbPFtpHostToDevNotification.RESET.ordinal,
            capturedNotificationIds[0]
        )

        val params = PftpNotification.PbPFtpFactoryResetParams.parseFrom(capturedNotificationParams[0])
        Assert.assertTrue("hibernate should be true", params.hibernate)
        Assert.assertTrue("sleep should be true to initiate low-power mode", params.sleep)
        Assert.assertFalse("doFactoryDefaults should be false", params.doFactoryDefaults)
    }

    @Test
    fun `setHibernateMode does not trigger factory defaults and sets hibernate flag`() = runTest {
        // Arrange
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockPsFtpConnection(deviceId)

        val capturedParams = mutableListOf<ByteArray?>()
        coEvery {
            client.sendNotification(any(), captureNullable(capturedParams))
        } just runs

        try {
            // Act
            api.setHibernateMode(deviceId)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }

        val params = PftpNotification.PbPFtpFactoryResetParams.parseFrom(capturedParams[0])
        Assert.assertFalse("Hibernate mode must not trigger factory defaults", params.doFactoryDefaults)
        Assert.assertTrue("Hibernate flag must be set to true", params.hibernate)
    }

    @Test
    fun `doFactoryReset preserves pairing and marks expected disconnect reason`() = runTest {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, session) = mockPsFtpConnection(deviceId)
        coEvery { client.sendNotification(any(), any()) } just runs

        try {
            api.doFactoryReset(deviceId, preservePairingInformation = true)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }

        verify(exactly = 1) {
            session.markExpectedDeviceCommandDisconnect(BleDeviceSession.DeviceCommand.FACTORY_RESET, preservesPairing = true)
        }
    }

    @Test
    fun `doFactoryReset without preserving pairing marks expected disconnect reason`() = runTest {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, session) = mockPsFtpConnection(deviceId)
        coEvery { client.sendNotification(any(), any()) } just runs

        try {
            api.doFactoryReset(deviceId)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }

        verify(exactly = 1) {
            session.markExpectedDeviceCommandDisconnect(BleDeviceSession.DeviceCommand.FACTORY_RESET, preservesPairing = false)
        }
    }

    @Test
    fun `doRestart marks expected disconnect reason`() = runTest {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, session) = mockPsFtpConnection(deviceId)
        coEvery { client.sendNotification(any(), any()) } just runs

        try {
            api.doRestart(deviceId)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }

        verify(exactly = 1) {
            session.markExpectedDeviceCommandDisconnect(BleDeviceSession.DeviceCommand.RESTART, preservesPairing = true)
        }
    }

    @Test
    fun `setWareHouseSleep marks expected disconnect reason`() = runTest {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, session) = mockPsFtpConnection(deviceId)
        coEvery { client.sendNotification(any(), any()) } just runs

        try {
            api.setWareHouseSleep(deviceId)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }

        verify(exactly = 1) {
            session.markExpectedDeviceCommandDisconnect(BleDeviceSession.DeviceCommand.WAREHOUSE_SLEEP, preservesPairing = false)
        }
    }

    @Test
    fun `setHibernateMode marks expected disconnect reason`() = runTest {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, session) = mockPsFtpConnection(deviceId)
        coEvery { client.sendNotification(any(), any()) } just runs

        try {
            api.setHibernateMode(deviceId)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }

        verify(exactly = 1) {
            session.markExpectedDeviceCommandDisconnect(BleDeviceSession.DeviceCommand.HIBERNATE, preservesPairing = true)
        }
    }

    @Test
    fun `turnDeviceOff marks expected disconnect reason`() = runTest {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, session) = mockPsFtpConnection(deviceId)
        coEvery { client.sendNotification(any(), any()) } just runs

        try {
            api.turnDeviceOff(deviceId)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }

        verify(exactly = 1) {
            session.markExpectedDeviceCommandDisconnect(BleDeviceSession.DeviceCommand.TURN_OFF, preservesPairing = true)
        }
    }

    @Test
    fun `doRestart swallows BleDisconnected after marking expected disconnect`() = runTest {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, session) = mockPsFtpConnection(deviceId)
        every { session.markExpectedDeviceCommandDisconnect(any(), any(), any()) } just runs
        coEvery { client.sendNotification(any(), any()) } throws com.polar.androidcommunications.api.ble.exceptions.BleDisconnected()

        try {
            // Should not throw - the disconnect racing the write's own completion is expected.
            api.doRestart(deviceId)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }

        verify(exactly = 1) {
            session.markExpectedDeviceCommandDisconnect(BleDeviceSession.DeviceCommand.RESTART, preservesPairing = true)
        }
    }

    @Test
    fun `updateFirmware emits FwUpdateNotAvailable when zip contains no firmware files`() = runTest {
        // Arrange — zip holds only readme.txt which parseFirmwareZip skips
        val deviceId = "A1B2C3D4"
        val deviceType = "H10"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockFirmwareConnection(deviceId, deviceType)
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.H10_FILE_SYSTEM, isDeviceSensor = true)

        val zipBytes = createFirmwareZip("readme.txt" to "This is the readme.".toByteArray())
        val tmpFile = File.createTempFile("fw_empty_", ".zip").also { it.writeBytes(zipBytes); it.deleteOnExit() }
        val fileUrl = "file://${tmpFile.absolutePath}"

        coEvery { client.query(any(), any()) } returns ByteArrayOutputStream()
        coEvery { client.sendNotification(any(), any()) } just runs

        try {
            // Act
            val results = api.updateFirmware(deviceId, fileUrl).toList()

            // Assert — firmware files absent → FwUpdateNotAvailable before any write
            val notAvailable = results.filterIsInstance<FirmwareUpdateStatus.FwUpdateNotAvailable>()
            Assert.assertEquals(1, notAvailable.size)
            Assert.assertTrue(notAvailable[0].details.contains("firmware files were not available", ignoreCase = true))
        } finally {
            unmockkObject(PolarServiceClientUtils)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `updateFirmware emits FwUpdateCompletedSuccessfully for H10 sensor device`() = runTest {
        // Arrange
        val deviceId = "A1B2C3D4"
        val deviceType = "H10"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockFirmwareConnection(deviceId, deviceType)
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.H10_FILE_SYSTEM, isDeviceSensor = true)

        val firmwareBytes = ByteArray(256) { it.toByte() }
        val zipBytes = createFirmwareZip("SYSUPDAT.IMG" to firmwareBytes)
        val tmpFile = File.createTempFile("fw_h10_", ".zip").also { it.writeBytes(zipBytes); it.deleteOnExit() }
        val fileUrl = "file://${tmpFile.absolutePath}"

        coEvery { client.query(any(), any()) } returns ByteArrayOutputStream()
        coEvery { client.sendNotification(any(), any()) } just runs
        every { client.write(any(), any()) } returns flowOf(firmwareBytes.size.toLong())

        try {
            // Act
            val results = api.updateFirmware(deviceId, fileUrl).toList()

            // Assert — last status is success; no backup/restore emitted (H10 path)
            val success = results.filterIsInstance<FirmwareUpdateStatus.FwUpdateCompletedSuccessfully>()
            Assert.assertEquals(1, success.size)
            val backupItems = results.filterIsInstance<FirmwareUpdateStatus.PreparingDeviceForFwUpdate>()
                .filter { it.details.contains("backup", ignoreCase = true) }
            Assert.assertEquals(0, backupItems.size)
        } finally {
            unmockkObject(PolarServiceClientUtils)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `updateFirmware emits FwUpdateFailed when PFTP write throws for H10 device`() = runTest {
        // Arrange
        val deviceId = "A1B2C3D4"
        val deviceType = "H10"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockFirmwareConnection(deviceId, deviceType)
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.H10_FILE_SYSTEM, isDeviceSensor = true)

        val firmwareBytes = ByteArray(128) { it.toByte() }
        val zipBytes = createFirmwareZip("firmware.bin" to firmwareBytes)
        val tmpFile = File.createTempFile("fw_fail_", ".zip").also { it.writeBytes(zipBytes); it.deleteOnExit() }
        val fileUrl = "file://${tmpFile.absolutePath}"

        coEvery { client.query(any(), any()) } returns ByteArrayOutputStream()
        coEvery { client.sendNotification(any(), any()) } just runs
        every { client.write(any(), any()) } returns flow { throw RuntimeException("Simulated write failure") }

        try {
            // Act
            val results = api.updateFirmware(deviceId, fileUrl).toList()

            // Assert — error during write → FwUpdateFailed
            val failed = results.filterIsInstance<FirmwareUpdateStatus.FwUpdateFailed>()
            Assert.assertEquals(1, failed.size)
            Assert.assertTrue(failed[0].details.contains("error", ignoreCase = true))
        } finally {
            unmockkObject(PolarServiceClientUtils)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `updateFirmware emits FwUpdateFailed when PREPARE_FIRMWARE_UPDATE query throws`() = runTest {
        // Arrange
        val deviceId = "A1B2C3D4"
        val deviceType = "H10"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockFirmwareConnection(deviceId, deviceType)
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.H10_FILE_SYSTEM, isDeviceSensor = true)

        val firmwareBytes = ByteArray(64) { it.toByte() }
        val zipBytes = createFirmwareZip("firmware.bin" to firmwareBytes)
        val tmpFile = File.createTempFile("fw_query_fail_", ".zip").also { it.writeBytes(zipBytes); it.deleteOnExit() }
        val fileUrl = "file://${tmpFile.absolutePath}"

        coEvery { client.query(PftpRequest.PbPFtpQuery.PREPARE_FIRMWARE_UPDATE_VALUE, any()) } throws RuntimeException("prepare query failed")
        coEvery { client.sendNotification(any(), any()) } just runs

        try {
            // Act
            val results = api.updateFirmware(deviceId, fileUrl).toList()

            // Assert — PREPARE_FIRMWARE_UPDATE query error → FwUpdateFailed
            val failed = results.filterIsInstance<FirmwareUpdateStatus.FwUpdateFailed>()
            Assert.assertEquals(1, failed.size)
            Assert.assertTrue(failed[0].details.contains("error", ignoreCase = true))
        } finally {
            unmockkObject(PolarServiceClientUtils)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `updateFirmware emits FwUpdateCompletedSuccessfully for V2 non-sensor device with backup and restore`() = runTest {
        // Arrange
        val deviceId = "A1B2C3D4"
        val deviceType = "Ignite3"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockFirmwareConnection(deviceId, deviceType)
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.POLAR_FILE_SYSTEM_V2, isDeviceSensor = false)

        val firmwareBytes = ByteArray(256) { it.toByte() }
        val zipBytes = createFirmwareZip("firmware.bin" to firmwareBytes)
        val tmpFile = File.createTempFile("fw_v2_", ".zip").also { it.writeBytes(zipBytes); it.deleteOnExit() }
        val fileUrl = "file://${tmpFile.absolutePath}"

        coEvery { client.query(any(), any()) } returns ByteArrayOutputStream()
        coEvery { client.sendNotification(any(), any()) } just runs
        every { client.write(any(), any()) } returns flowOf(firmwareBytes.size.toLong())

        mockkConstructor(PolarBackupManager::class)
        coEvery { anyConstructed<PolarBackupManager>().backupDevice() } returns listOf()
        coEvery { anyConstructed<PolarBackupManager>().restoreBackup(any(), any(), anyNullable()) } just runs

        try {
            // Act
            val results = api.updateFirmware(deviceId, fileUrl).toList()

            // Assert — last status is success; backup step was attempted (V2 path)
            val success = results.filterIsInstance<FirmwareUpdateStatus.FwUpdateCompletedSuccessfully>()
            Assert.assertEquals(1, success.size)
            val backupItems = results.filterIsInstance<FirmwareUpdateStatus.PreparingDeviceForFwUpdate>()
                .filter { it.details.contains("backing", ignoreCase = true) }
            Assert.assertEquals(1, backupItems.size)
        } finally {
            unmockkObject(PolarServiceClientUtils)
            unmockkConstructor(PolarBackupManager::class)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `firmware cleanup marks sync incomplete and terminates`() = runTest {
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockPsFtpConnection(deviceId)
        val notifications = mutableListOf<Int>()
        val parameters = mutableListOf<ByteArray>()
        coEvery { client.sendNotification(any(), any()) } answers {
            notifications.add(firstArg())
            secondArg<ByteArray?>()?.let { parameters.add(it) }
        }
        try {
            api.cleanupFirmwareUpdateSession(deviceId)
            Assert.assertEquals(listOf(
                PftpNotification.PbPFtpHostToDevNotification.STOP_SYNC_VALUE,
                PftpNotification.PbPFtpHostToDevNotification.TERMINATE_SESSION_VALUE
            ), notifications)
            val stopSync = PftpNotification.PbPFtpStopSyncParams.parseFrom(parameters.single())
            Assert.assertTrue(stopSync.hasCompleted())
            Assert.assertFalse(stopSync.completed)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `firmware cleanup attempts termination even if stop sync fails`() = runTest {
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockPsFtpConnection(deviceId)
        coEvery { client.sendNotification(any(), any()) } throws RuntimeException("cleanup failed")
        try {
            api.cleanupFirmwareUpdateSession(deviceId)
            coVerify(exactly = 1) { client.sendNotification(PftpNotification.PbPFtpHostToDevNotification.STOP_SYNC_VALUE, any()) }
            coVerify(exactly = 1) { client.sendNotification(PftpNotification.PbPFtpHostToDevNotification.TERMINATE_SESSION_VALUE, null) }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `firmware cleanup tolerates unavailable session`() = runTest {
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPsFtpClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            api.cleanupFirmwareUpdateSession(deviceId)
            verify(exactly = 1) { PolarServiceClientUtils.sessionPsFtpClientReady(deviceId, any()) }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `updateFirmware reports restored backup when finalization fails`() = runTest {
        val deviceId = "A1B2C3D4"
        val deviceType = "Ignite3"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockFirmwareConnection(deviceId, deviceType)
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.POLAR_FILE_SYSTEM_V2, false)
        val tmpFile = File.createTempFile("fw_restored_", ".zip").also {
            it.writeBytes(createFirmwareZip("firmware.bin" to byteArrayOf(1, 2, 3)))
        }
        coEvery { client.query(any(), any()) } returns ByteArrayOutputStream()
        coEvery { client.query(PftpRequest.PbPFtpQuery.SET_LOCAL_TIME_VALUE, any()) } throws RuntimeException("time failed")
        coEvery { client.sendNotification(any(), any()) } just runs
        every { client.write(any(), any()) } returns flowOf(3L)
        mockkConstructor(PolarBackupManager::class)
        coEvery { anyConstructed<PolarBackupManager>().backupDevice() } returns listOf(
            PolarBackupManager.BackupFileData(byteArrayOf(1), "/U/0/", "USERID.BPB")
        )
        coEvery { anyConstructed<PolarBackupManager>().restoreBackup(any(), any(), anyNullable()) } just runs
        try {
            val failure = api.updateFirmware(deviceId, "file://${tmpFile.absolutePath}").toList().last() as FirmwareUpdateStatus.FwUpdateFailed
            Assert.assertTrue(failure.details.contains("backup restored"))
            Assert.assertFalse(failure.details.contains("backup not restored"))
            Assert.assertTrue(failure.details.contains("time failed"))
            coVerify(exactly = 1) { anyConstructed<PolarBackupManager>().restoreBackup(any(), any(), anyNullable()) }
        } finally {
            tmpFile.delete()
            unmockkObject(PolarServiceClientUtils)
            unmockkConstructor(PolarBackupManager::class)
            resetCapabilityUtilityState()
        }
    }

    private fun assertFirmwareRecovery(cancelRecovery: Boolean) = runBlocking {
        val deviceId = "A1B2C3D4"
        val deviceType = "Ignite3"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockFirmwareConnection(deviceId, deviceType)
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.POLAR_FILE_SYSTEM_V2, false)
        val tmpFile = File.createTempFile("fw_recovery_", ".zip").also {
            it.writeBytes(createFirmwareZip("firmware.bin" to byteArrayOf(1, 2, 3)))
        }
        coEvery { client.query(any(), any()) } returns ByteArrayOutputStream()
        coEvery { client.sendNotification(any(), any()) } just runs
        every { client.write(any(), any()) } returns flow { throw IllegalStateException("write failed") }
        mockkConstructor(PolarBackupManager::class)
        coEvery { anyConstructed<PolarBackupManager>().backupDevice() } returns listOf(
            PolarBackupManager.BackupFileData(byteArrayOf(1), "/U/0/", "USERID.BPB")
        )
        if (cancelRecovery) {
            coEvery { anyConstructed<PolarBackupManager>().restoreBackup(any(), any(), anyNullable()) } throws CancellationException("cancel recovery")
        } else {
            coEvery { anyConstructed<PolarBackupManager>().restoreBackup(any(), any(), anyNullable()) } just runs
        }
        try {
            if (cancelRecovery) {
                Assert.assertThrows(CancellationException::class.java) {
                    runBlocking { api.updateFirmware(deviceId, "file://${tmpFile.absolutePath}").toList() }
                }
            } else {
                val failure = api.updateFirmware(deviceId, "file://${tmpFile.absolutePath}").toList().last() as FirmwareUpdateStatus.FwUpdateFailed
                Assert.assertTrue(failure.details.contains("backup restored"))
                Assert.assertTrue(failure.details.contains("write failed"))
            }
            coVerify(exactly = 1) { anyConstructed<PolarBackupManager>().restoreBackup(any(), any(), anyNullable()) }
            coVerify { client.sendNotification(PftpNotification.PbPFtpHostToDevNotification.TERMINATE_SESSION_VALUE, null) }
        } finally {
            tmpFile.delete()
            unmockkObject(PolarServiceClientUtils)
            unmockkConstructor(PolarBackupManager::class)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `updateFirmware reports successful recovery after write failure`() = assertFirmwareRecovery(false)

    @Test
    fun `updateFirmware propagates recovery cancellation and cleans up`() = assertFirmwareRecovery(true)

    private fun assertMultiConnectionRestored(failRestore: Boolean) = runBlocking {
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, session) = mockFirmwareConnection(deviceId, "H10")
        initCapabilityForFirmwareTest("H10", BlePolarDeviceCapabilitiesUtility.FileSystemType.H10_FILE_SYSTEM, true)
        val pfc = mockk<BlePfcClient>()
        every { session.fetchClient(PFC_SERVICE) } returns pfc
        every { PolarServiceClientUtils.sessionPsPfcClientReady(deviceId, any()) } returns session
        val request = BlePfcClient.PfcMessage.PFC_REQUEST_MULTI_CONNECTION_SETTING
        val configure = BlePfcClient.PfcMessage.PFC_CONFIGURE_MULTI_CONNECTION_SETTING
        coEvery { pfc.sendControlPointCommand(request, null as ByteArray?) } returns
            BlePfcClient.PfcResponse(byteArrayOf(2, request.numVal.toByte(), 1, 1))
        coEvery { pfc.sendControlPointCommand(configure, any<Int>()) } answers {
            if (secondArg<Int>() == 1 && failRestore) throw IllegalStateException("restore mode failed")
            BlePfcClient.PfcResponse(byteArrayOf(2, configure.numVal.toByte(), 1))
        }
        coEvery { client.query(any(), any()) } returns ByteArrayOutputStream()
        coEvery { client.sendNotification(any(), any()) } just runs
        try {
            val failure = api.updateFirmware(deviceId, "file:///nonexistent-firmware-test.zip").toList().last() as FirmwareUpdateStatus.FwUpdateFailed
            Assert.assertTrue(failure.details.contains("error"))
            coVerify(exactly = 1) { pfc.sendControlPointCommand(configure, 0) }
            coVerify(exactly = 1) { pfc.sendControlPointCommand(configure, 1) }
        } finally {
            unmockkObject(PolarServiceClientUtils)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `updateFirmware restores multi connection after failure`() = assertMultiConnectionRestored(false)

    @Test
    fun `updateFirmware preserves failure when restoring multi connection fails`() = assertMultiConnectionRestored(true)

    @Test
    fun `updateFirmware propagates cancellation reading multi connection mode`() = runTest {
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockFirmwareConnection(deviceId, "H10")
        initCapabilityForFirmwareTest("H10", BlePolarDeviceCapabilitiesUtility.FileSystemType.H10_FILE_SYSTEM, true)
        every { PolarServiceClientUtils.sessionPsPfcClientReady(deviceId, any()) } throws CancellationException("cancel mode")
        coEvery { client.query(any(), any()) } returns ByteArrayOutputStream()
        coEvery { client.sendNotification(any(), any()) } just runs
        try {
            Assert.assertThrows(CancellationException::class.java) {
                runBlocking { api.updateFirmware(deviceId, "file:///unused.zip").toList() }
            }
            coVerify { client.sendNotification(PftpNotification.PbPFtpHostToDevNotification.TERMINATE_SESSION_VALUE, null) }
        } finally {
            unmockkObject(PolarServiceClientUtils)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `updateFirmware checks availability for blank url`() = runTest {
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockFirmwareConnection(deviceId, "H10")
        initCapabilityForFirmwareTest("H10", BlePolarDeviceCapabilitiesUtility.FileSystemType.H10_FILE_SYSTEM, true)
        coEvery { client.query(any(), any()) } returns ByteArrayOutputStream()
        coEvery { client.sendNotification(any(), any()) } just runs
        val firmwareInfo = Device.PbDeviceInfo.newBuilder()
            .setModelName("H10")
            .setHardwareCode("HW123")
            .setDeviceVersion(Structures.PbVersion.newBuilder().setMajor(1).setMinor(2).setPatch(0).build())
            .build()
        coEvery { client.request(any()) } returns ByteArrayOutputStream().apply { firmwareInfo.writeTo(this) }
        val retrofit = mockk<Retrofit>()
        val firmwareApi = mockk<FirmwareUpdateApi>()
        mockkObject(RetrofitClient.Companion)
        every { RetrofitClient.createRetrofitInstance() } returns retrofit
        every { retrofit.create(FirmwareUpdateApi::class.java) } returns firmwareApi
        coEvery { firmwareApi.checkFirmwareUpdate(any()) } returns Response.success<FirmwareUpdateResponse>(204, null)
        try {
            val status = api.updateFirmware(deviceId, "").toList().last()
            Assert.assertTrue(status is FirmwareUpdateStatus.FwUpdateNotAvailable)
            coVerify(atLeast = 1) { client.request(any()) }
            coVerify(exactly = 1) { firmwareApi.checkFirmwareUpdate(any()) }
        } finally {
            unmockkObject(PolarServiceClientUtils)
            unmockkObject(RetrofitClient.Companion)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `updateFirmware aborts before reset when backup is cancelled`() = runTest {
        val deviceId = "A1B2C3D4"
        val deviceType = "Ignite3"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockFirmwareConnection(deviceId, deviceType)
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.POLAR_FILE_SYSTEM_V2, false)
        val tmpFile = File.createTempFile("fw_cancel_", ".zip").also {
            it.writeBytes(createFirmwareZip("firmware.bin" to byteArrayOf(1)))
        }
        coEvery { client.query(any(), any()) } returns ByteArrayOutputStream()
        coEvery { client.sendNotification(any(), any()) } just runs
        mockkConstructor(PolarBackupManager::class)
        coEvery { anyConstructed<PolarBackupManager>().backupDevice() } throws CancellationException("backup cancelled")
        try {
            Assert.assertThrows(CancellationException::class.java) {
                runBlocking { api.updateFirmware(deviceId, "file://${tmpFile.absolutePath}").toList() }
            }
            coVerify(exactly = 0) { client.sendNotification(PftpNotification.PbPFtpHostToDevNotification.RESET.ordinal, any()) }
            coVerify { client.sendNotification(PftpNotification.PbPFtpHostToDevNotification.TERMINATE_SESSION_VALUE, null) }
        } finally {
            tmpFile.delete()
            unmockkObject(PolarServiceClientUtils)
            unmockkConstructor(PolarBackupManager::class)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `updateFirmware reports failed restore once and cleans up incomplete sync`() = runTest {
        val deviceId = "A1B2C3D4"
        val deviceType = "Ignite3"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockFirmwareConnection(deviceId, deviceType)
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.POLAR_FILE_SYSTEM_V2, isDeviceSensor = false)
        val tmpFile = File.createTempFile("fw_restore_fail_", ".zip").also {
            it.writeBytes(createFirmwareZip("firmware.bin" to byteArrayOf(1, 2, 3)))
        }
        coEvery { client.query(any(), any()) } returns ByteArrayOutputStream()
        coEvery { client.sendNotification(any(), any()) } just runs
        every { client.write(any(), any()) } returns flowOf(3L)
        mockkConstructor(PolarBackupManager::class)
        coEvery { anyConstructed<PolarBackupManager>().backupDevice() } returns listOf(
            PolarBackupManager.BackupFileData(byteArrayOf(1), "/U/0/", "USERID.BPB")
        )
        coEvery { anyConstructed<PolarBackupManager>().restoreBackup(any(), any(), anyNullable()) } throws RuntimeException("restore verification failed")

        try {
            val results = api.updateFirmware(deviceId, "file://${tmpFile.absolutePath}").toList()
            Assert.assertTrue(results.last() is FirmwareUpdateStatus.FwUpdateFailed)
            Assert.assertTrue(results.last().details.contains("restore verification failed"))
            Assert.assertFalse(results.any { it is FirmwareUpdateStatus.FwUpdateCompletedSuccessfully })
            coVerify(exactly = 1) { anyConstructed<PolarBackupManager>().restoreBackup(any(), any(), anyNullable()) }
            coVerify(exactly = 1) {
                client.sendNotification(PftpNotification.PbPFtpHostToDevNotification.STOP_SYNC_VALUE, match {
                    !PftpNotification.PbPFtpStopSyncParams.parseFrom(it).completed
                })
            }
            coVerify(exactly = 1) { client.sendNotification(PftpNotification.PbPFtpHostToDevNotification.TERMINATE_SESSION_VALUE, null) }
        } finally {
            tmpFile.delete()
            unmockkObject(PolarServiceClientUtils)
            unmockkConstructor(PolarBackupManager::class)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `updateFirmware preserves original write error when backup recovery and cleanup fail`() = runTest {
        val deviceId = "A1B2C3D4"
        val deviceType = "Ignite3"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockFirmwareConnection(deviceId, deviceType)
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.POLAR_FILE_SYSTEM_V2, isDeviceSensor = false)
        val tmpFile = File.createTempFile("fw_recovery_fail_", ".zip").also {
            it.writeBytes(createFirmwareZip("firmware.bin" to byteArrayOf(1, 2, 3)))
        }
        coEvery { client.query(any(), any()) } returns ByteArrayOutputStream()
        coEvery { client.sendNotification(any(), any()) } just runs
        coEvery { client.sendNotification(PftpNotification.PbPFtpHostToDevNotification.STOP_SYNC_VALUE, any()) } throws RuntimeException("cleanup failed")
        every { client.write(any(), any()) } returns flow { throw RuntimeException("original write error") }
        mockkConstructor(PolarBackupManager::class)
        coEvery { anyConstructed<PolarBackupManager>().backupDevice() } returns listOf(
            PolarBackupManager.BackupFileData(byteArrayOf(1), "/U/0/", "USERID.BPB")
        )
        coEvery { anyConstructed<PolarBackupManager>().restoreBackup(any(), any(), anyNullable()) } throws RuntimeException("recovery error")
        try {
            val results = api.updateFirmware(deviceId, "file://${tmpFile.absolutePath}").toList()
            val failure = results.last() as FirmwareUpdateStatus.FwUpdateFailed
            Assert.assertTrue(failure.details.contains("original write error"))
            Assert.assertFalse(failure.details.contains("backup restored,"))
            coVerify(exactly = 1) { anyConstructed<PolarBackupManager>().restoreBackup(any(), any(), anyNullable()) }
            coVerify(exactly = 1) { client.sendNotification(PftpNotification.PbPFtpHostToDevNotification.TERMINATE_SESSION_VALUE, null) }
        } finally {
            tmpFile.delete()
            unmockkObject(PolarServiceClientUtils)
            unmockkConstructor(PolarBackupManager::class)
            resetCapabilityUtilityState()
        }
    }

    // ── deleteDeviceDateFolders ───────────────────────────────────────────────

    @Test
    fun `deleteDeviceDateFolders throws PolarServiceNotAvailable when session not found`() {
        // Arrange
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPsFtpClientReady(deviceId, any()) } throws PolarServiceNotAvailable()

        try {
            // Act & Assert
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.deleteDeviceDateFolders(deviceId, LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 2)) }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `deleteDeviceDateFolders does nothing when both dates are null`() = runTest {
        // Arrange
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockPsFtpConnection(deviceId)
        coEvery { client.request(any()) } returns ByteArrayOutputStream()

        try {
            // Act — no exception expected
            api.deleteDeviceDateFolders(deviceId, fromDate = null, toDate = null)

            // Assert — no REMOVE request sent
            io.mockk.coVerify(exactly = 0) { client.request(any()) }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `deleteDeviceDateFolders does nothing when only fromDate is provided`() = runTest {
        // Arrange
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockPsFtpConnection(deviceId)
        coEvery { client.request(any()) } returns ByteArrayOutputStream()

        try {
            // Act
            api.deleteDeviceDateFolders(deviceId, fromDate = LocalDate.of(2024, 6, 1), toDate = null)

            // Assert — condition requires both dates non-null
            io.mockk.coVerify(exactly = 0) { client.request(any()) }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `deleteDeviceDateFolders returns early when toDate is before fromDate`() = runTest {
        // Arrange
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockPsFtpConnection(deviceId)
        coEvery { client.request(any()) } returns ByteArrayOutputStream()

        try {
            // Act — toDate (Jan 1) is before fromDate (Jan 5)
            api.deleteDeviceDateFolders(deviceId, fromDate = LocalDate.of(2024, 1, 5), toDate = LocalDate.of(2024, 1, 1))

            // Assert — invalid range → early return, no REMOVE
            io.mockk.coVerify(exactly = 0) { client.request(any()) }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `deleteDeviceDateFolders sends one REMOVE when fromDate equals toDate`() = runTest {
        // Arrange
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockPsFtpConnection(deviceId)
        val capturedRequests = mutableListOf<ByteArray>()
        coEvery { client.request(capture(capturedRequests)) } returns ByteArrayOutputStream()

        try {
            // Act
            val date = LocalDate.of(2024, 6, 15)
            api.deleteDeviceDateFolders(deviceId, fromDate = date, toDate = date)

            // Assert — exactly one REMOVE for /U/0/20240615
            Assert.assertEquals(1, capturedRequests.size)
            val op = PftpRequest.PbPFtpOperation.parseFrom(capturedRequests[0])
            Assert.assertEquals(PftpRequest.PbPFtpOperation.Command.REMOVE, op.command)
            Assert.assertEquals("/U/0/20240615", op.path)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `deleteDeviceDateFolders sends REMOVE for each date in range`() = runTest {
        // Arrange
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockPsFtpConnection(deviceId)
        val capturedRequests = mutableListOf<ByteArray>()
        coEvery { client.request(capture(capturedRequests)) } returns ByteArrayOutputStream()

        try {
            // Act — 3-day range: Jan 1 to Jan 3
            api.deleteDeviceDateFolders(
                deviceId,
                fromDate = LocalDate.of(2024, 1, 1),
                toDate = LocalDate.of(2024, 1, 3)
            )

            // Assert — one REMOVE per day, in order
            Assert.assertEquals(3, capturedRequests.size)
            val paths = capturedRequests.map { PftpRequest.PbPFtpOperation.parseFrom(it).path }
            Assert.assertEquals(listOf("/U/0/20240101", "/U/0/20240102", "/U/0/20240103"), paths)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `deleteDeviceDateFolders ignores NO_SUCH_FILE_OR_DIRECTORY and continues`() = runTest {
        // Arrange
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockPsFtpConnection(deviceId)
        val capturedRequests = mutableListOf<ByteArray>()
        val noSuchFileMsg = "PFTP error ${PbPFtpError.NO_SUCH_FILE_OR_DIRECTORY.number}"
        coEvery { client.request(capture(capturedRequests)) } throws RuntimeException(noSuchFileMsg)

        try {
            // Act — should complete without throwing despite error on every date
            api.deleteDeviceDateFolders(
                deviceId,
                fromDate = LocalDate.of(2024, 2, 1),
                toDate = LocalDate.of(2024, 2, 2)
            )

            // Assert — both dates were attempted
            Assert.assertEquals(2, capturedRequests.size)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `deleteDeviceDateFolders rethrows unexpected errors`() = runTest {
        // Arrange
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockPsFtpConnection(deviceId)
        coEvery { client.request(any()) } throws RuntimeException("Connection lost")

        try {
            // Act & Assert
            Assert.assertThrows(RuntimeException::class.java) {
                runBlocking {
                    api.deleteDeviceDateFolders(
                        deviceId,
                        fromDate = LocalDate.of(2024, 3, 1),
                        toDate = LocalDate.of(2024, 3, 1)
                    )
                }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `setSecurityMode distinguishes device statuses from unexpected response headers`() = runTest {
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FEATURES_CONFIGURATION_SERVICE))
        val (client, _) = mockPfcConnection(deviceId)
        val command = BlePfcClient.PfcMessage.PFC_CONFIGURE_SECURITY_MODE
        val opcode = command.numVal.toByte()
        val responseCode = BlePfcClient.RESPONSE_CODE
        val notSupported = BlePfcClient.ERROR_NOT_SUPPORTED

        fun reply(code: Byte, echoedOpcode: Byte, status: Byte) {
            coEvery { client.sendControlPointCommand(command, 1) } returns
                BlePfcClient.PfcResponse(byteArrayOf(code, echoedOpcode, status))
        }

        suspend fun assertSecurityModeError(reason: Reason, statusCode: Int?) {
            try {
                api.setSecurityMode(deviceId, secure = true)
                Assert.fail("Expected security mode error: $reason")
            } catch (error: PolarSecurityModeException) {
                Assert.assertEquals(reason, error.reason)
                Assert.assertEquals(statusCode, error.statusCode)
            }
        }

        try {
            reply(responseCode, opcode, BlePfcClient.SUCCESS)
            api.setSecurityMode(deviceId, secure = true)

            reply(responseCode, opcode, notSupported)
            Assert.assertThrows(PolarOperationNotSupported::class.java) {
                runBlocking { api.setSecurityMode(deviceId, secure = true) }
            }

            val statuses = mapOf(
                BlePfcClient.ERROR_INVALID_PARAMETER to Reason.INVALID_PARAMETER,
                BlePfcClient.ERROR_OPERATION_FAILED to Reason.OPERATION_FAILED,
                BlePfcClient.ERROR_NOT_ALLOWED to Reason.NOT_ALLOWED,
                0xFE.toByte() to Reason.UNKNOWN_STATUS
            )
            for ((status, reason) in statuses) {
                reply(responseCode, opcode, status)
                assertSecurityModeError(reason, status.toInt() and 0xFF)
            }

            reply(0, opcode, notSupported)
            assertSecurityModeError(Reason.UNEXPECTED_RESPONSE_CODE, null)

            reply(responseCode, BlePfcClient.PfcMessage.PFC_REQUEST_SECURITY_MODE.numVal.toByte(), notSupported)
            assertSecurityModeError(Reason.UNEXPECTED_OPCODE, null)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    // ── setMultiBLEConnectionMode ─────────────────────────────────────────────

    @Test
    fun `setMultiBLEConnectionMode throws PolarServiceNotAvailable when PFC session not found`() {
        // Arrange
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPsPfcClientReady(deviceId, any()) } throws PolarServiceNotAvailable()

        try {
            // Act & Assert
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.setMultiBLEConnectionMode(deviceId, enable = true) }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `setMultiBLEConnectionMode sends value 1 and completes when enabling and status is 1`() = runTest {
        // Arrange
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (pfcClient, _) = mockPfcConnection(deviceId)
        val capturedValues = mutableListOf<Int>()
        val successResponse = BlePfcClient.PfcResponse(
            byteArrayOf(0x02, BlePfcClient.PfcMessage.PFC_CONFIGURE_MULTI_CONNECTION_SETTING.numVal.toByte(), 0x01)
        )
        coEvery {
            pfcClient.sendControlPointCommand(BlePfcClient.PfcMessage.PFC_CONFIGURE_MULTI_CONNECTION_SETTING, capture(capturedValues))
        } returns successResponse

        try {
            // Act — no exception expected
            api.setMultiBLEConnectionMode(deviceId, enable = true)

            // Assert — command value 1 sent for enabling
            Assert.assertEquals(1, capturedValues.size)
            Assert.assertEquals(1, capturedValues[0])
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `setMultiBLEConnectionMode sends value 0 and completes when disabling and status is 1`() = runTest {
        // Arrange
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (pfcClient, _) = mockPfcConnection(deviceId)
        val capturedValues = mutableListOf<Int>()
        val successResponse = BlePfcClient.PfcResponse(
            byteArrayOf(0x02, BlePfcClient.PfcMessage.PFC_CONFIGURE_MULTI_CONNECTION_SETTING.numVal.toByte(), 0x01)
        )
        coEvery {
            pfcClient.sendControlPointCommand(BlePfcClient.PfcMessage.PFC_CONFIGURE_MULTI_CONNECTION_SETTING, capture(capturedValues))
        } returns successResponse

        try {
            // Act — no exception expected
            api.setMultiBLEConnectionMode(deviceId, enable = false)

            // Assert — command value 0 sent for disabling
            Assert.assertEquals(1, capturedValues.size)
            Assert.assertEquals(0, capturedValues[0])
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `setMultiBLEConnectionMode throws PolarOperationNotSupported when response status is not 1`() = runTest {
        // Arrange
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (pfcClient, _) = mockPfcConnection(deviceId)
        val failureResponse = BlePfcClient.PfcResponse(
            byteArrayOf(0x02, BlePfcClient.PfcMessage.PFC_CONFIGURE_MULTI_CONNECTION_SETTING.numVal.toByte(), 0x00)
        )
        coEvery {
            pfcClient.sendControlPointCommand(BlePfcClient.PfcMessage.PFC_CONFIGURE_MULTI_CONNECTION_SETTING, any<Int>())
        } returns failureResponse

        try {
            // Act & Assert
            Assert.assertThrows(PolarOperationNotSupported::class.java) {
                runBlocking { api.setMultiBLEConnectionMode(deviceId, enable = true) }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    // ── getMultiBLEConnectionMode ─────────────────────────────────────────────

    @Test
    fun `getMultiBLEConnectionMode throws PolarServiceNotAvailable when PFC session not found`() {
        // Arrange
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPsPfcClientReady(deviceId, any()) } throws PolarServiceNotAvailable()

        try {
            // Act & Assert
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.getMultiBLEConnectionMode(deviceId) }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `getMultiBLEConnectionMode returns true when payload byte is 1`() = runTest {
        // Arrange
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (pfcClient, _) = mockPfcConnection(deviceId)
        // data[3] = 0x01 → payload[0] = 1 → returns true
        val response = BlePfcClient.PfcResponse(
            byteArrayOf(0x02, BlePfcClient.PfcMessage.PFC_REQUEST_MULTI_CONNECTION_SETTING.numVal.toByte(), 0x01, 0x01)
        )
        coEvery {
            pfcClient.sendControlPointCommand(BlePfcClient.PfcMessage.PFC_REQUEST_MULTI_CONNECTION_SETTING, null as ByteArray?)
        } returns response

        try {
            // Act
            val result = api.getMultiBLEConnectionMode(deviceId)

            // Assert
            Assert.assertTrue(result)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `getMultiBLEConnectionMode returns false when payload byte is 0`() = runTest {
        // Arrange
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (pfcClient, _) = mockPfcConnection(deviceId)
        // data[3] = 0x00 → payload[0] = 0 → returns false
        val response = BlePfcClient.PfcResponse(
            byteArrayOf(0x02, BlePfcClient.PfcMessage.PFC_REQUEST_MULTI_CONNECTION_SETTING.numVal.toByte(), 0x01, 0x00)
        )
        coEvery {
            pfcClient.sendControlPointCommand(BlePfcClient.PfcMessage.PFC_REQUEST_MULTI_CONNECTION_SETTING, null as ByteArray?)
        } returns response

        try {
            // Act
            val result = api.getMultiBLEConnectionMode(deviceId)

            // Assert
            Assert.assertFalse(result)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `getMultiBLEConnectionMode returns false when payload is absent`() = runTest {
        // Arrange
        val deviceId = "A1B2C3D4"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (pfcClient, _) = mockPfcConnection(deviceId)
        // 3-byte response → payload is null → null?.get(0) → null → null == 1 → false
        val response = BlePfcClient.PfcResponse(
            byteArrayOf(0x02, BlePfcClient.PfcMessage.PFC_REQUEST_MULTI_CONNECTION_SETTING.numVal.toByte(), 0x01)
        )
        coEvery {
            pfcClient.sendControlPointCommand(BlePfcClient.PfcMessage.PFC_REQUEST_MULTI_CONNECTION_SETTING, null as ByteArray?)
        } returns response

        try {
            // Act
            val result = api.getMultiBLEConnectionMode(deviceId)

            // Assert
            Assert.assertFalse(result)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `setWarehouseSleep sends RESET notification with sleep=true and doFactoryDefaults=true`() = runTest {
        // Arrange
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockPsFtpConnection(deviceId)
        val capturedIds = mutableListOf<Int>()
        val capturedParams = mutableListOf<ByteArray?>()
        coEvery { client.sendNotification(capture(capturedIds), captureNullable(capturedParams)) } just runs

        try {
            // Act
            api.setWarehouseSleep(deviceId)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }

        // Assert
        Assert.assertEquals(1, capturedIds.size)
        Assert.assertEquals(PftpNotification.PbPFtpHostToDevNotification.RESET.ordinal, capturedIds[0])
        val params = PftpNotification.PbPFtpFactoryResetParams.parseFrom(capturedParams[0])
        Assert.assertTrue("sleep should be true", params.sleep)
        Assert.assertTrue("doFactoryDefaults should be true", params.doFactoryDefaults)
    }

    @Test
    fun `turnDeviceOff sends RESET notification with sleep=true and doFactoryDefaults=false`() = runTest {
        // Arrange
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockPsFtpConnection(deviceId)
        val capturedIds = mutableListOf<Int>()
        val capturedParams = mutableListOf<ByteArray?>()
        coEvery { client.sendNotification(capture(capturedIds), captureNullable(capturedParams)) } just runs

        try {
            // Act
            api.turnDeviceOff(deviceId)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }

        // Assert
        Assert.assertEquals(PftpNotification.PbPFtpHostToDevNotification.RESET.ordinal, capturedIds[0])
        val params = PftpNotification.PbPFtpFactoryResetParams.parseFrom(capturedParams[0])
        Assert.assertTrue("sleep should be true", params.sleep)
        Assert.assertFalse("doFactoryDefaults should be false", params.doFactoryDefaults)
    }

    @Test
    fun `getDiskSpace returns PolarDiskSpaceData parsed from proto response`() = runTest {
        // Arrange
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER))
        val (client, _) = mockPsFtpConnection(deviceId)
        val proto = PftpResponse.PbPFtpDiskSpaceResult.newBuilder()
            .setFragmentSize(512)
            .setTotalFragments(100)
            .setFreeFragments(50)
            .build()
        val bos = ByteArrayOutputStream().apply { write(proto.toByteArray()) }
        coEvery { client.query(PftpRequest.PbPFtpQuery.GET_DISK_SPACE_VALUE, null) } returns bos

        try {
            // Act
            val result = api.getDiskSpace(deviceId)

            // Assert
            Assert.assertEquals(512L * 100L, result.totalSpace)
            Assert.assertEquals(512L * 50L, result.freeSpace)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `getLocalTime returns LocalDateTime parsed from GET_LOCAL_TIME_VALUE response`() = runTest {
        // Arrange
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_TIME_SETUP))
        val (client, _) = mockPsFtpConnection(deviceId)
        val proto = PftpRequest.PbPFtpSetLocalTimeParams.newBuilder()
            .setDate(PbDate.newBuilder().setYear(2024).setMonth(6).setDay(15).build())
            .setTime(PbTime.newBuilder().setHour(10).setMinute(30).setSeconds(45).setMillis(0).build())
            .setTzOffset(0)
            .build()
        val bos = ByteArrayOutputStream().apply { write(proto.toByteArray()) }
        coEvery { client.query(PftpRequest.PbPFtpQuery.GET_LOCAL_TIME_VALUE, null) } returns bos

        try {
            // Act
            val result = api.getLocalTime(deviceId)

            // Assert
            Assert.assertEquals(2024, result.year)
            Assert.assertEquals(6, result.monthValue)
            Assert.assertEquals(15, result.dayOfMonth)
            Assert.assertEquals(10, result.hour)
            Assert.assertEquals(30, result.minute)
            Assert.assertEquals(45, result.second)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `getLocalTimeWithZone returns ZonedDateTime with correct timezone offset`() = runTest {
        // Arrange
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_TIME_SETUP))
        val (client, _) = mockPsFtpConnection(deviceId)
        // tzOffset = 120 minutes = UTC+2
        val proto = PftpRequest.PbPFtpSetLocalTimeParams.newBuilder()
            .setDate(PbDate.newBuilder().setYear(2024).setMonth(3).setDay(20).build())
            .setTime(PbTime.newBuilder().setHour(12).setMinute(0).setSeconds(0).setMillis(0).build())
            .setTzOffset(120)
            .build()
        val bos = ByteArrayOutputStream().apply { write(proto.toByteArray()) }
        coEvery { client.query(PftpRequest.PbPFtpQuery.GET_LOCAL_TIME_VALUE, null) } returns bos

        try {
            // Act
            val result = api.getLocalTimeWithZone(deviceId)

            // Assert
            Assert.assertEquals(2024, result.year)
            Assert.assertEquals(3, result.monthValue)
            Assert.assertEquals(20, result.dayOfMonth)
            Assert.assertEquals(12, result.hour)
            Assert.assertEquals(120 * 60, result.offset.totalSeconds)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `setDaylightSavingTime sends SET_LOCAL_TIME_VALUE query`() = runTest {
        // Arrange
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_TIME_SETUP))
        val (client, _) = mockPsFtpConnection(deviceId)
        val capturedIds = mutableListOf<Int>()
        coEvery { client.query(capture(capturedIds), any()) } returns ByteArrayOutputStream()

        try {
            // Act
            api.setDaylightSavingTime(deviceId)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }

        // Assert
        Assert.assertTrue(
            "Expected SET_LOCAL_TIME_VALUE query",
            capturedIds.contains(PftpRequest.PbPFtpQuery.SET_LOCAL_TIME_VALUE)
        )
    }

    @Test
    fun `setDaylightSavingTime throws when SET_LOCAL_TIME_VALUE query fails`() = runTest {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_TIME_SETUP))
        val (client, _) = mockPsFtpConnection(deviceId)
        coEvery { client.query(any(), any()) } throws RuntimeException("query failed")
        try {
            Assert.assertThrows(RuntimeException::class.java) {
                runBlocking { api.setDaylightSavingTime(deviceId) }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `isFtuDone returns true when master identifier is set in UserIdentifier file`() = runTest {
        // Arrange
        val deviceId = "E123456F"
        val deviceType = "ignite3"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER))
        val (client, session) = mockPsFtpConnection(deviceId)
        every { session.polarDeviceType } returns deviceType
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.POLAR_FILE_SYSTEM_V2, false)

        val userIdProto = UserIds.PbUserIdentifier.newBuilder().setMasterIdentifier(12345L).build()
        val bos = ByteArrayOutputStream().apply { write(userIdProto.toByteArray()) }
        coEvery { client.request(any()) } returns bos

        try {
            // Act
            val result = api.isFtuDone(deviceId)

            // Assert
            Assert.assertTrue("isFtuDone should return true when masterIdentifier is set", result)
        } finally {
            unmockkObject(PolarServiceClientUtils)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `isFtuDone returns false when master identifier is not set in UserIdentifier file`() = runTest {
        // Arrange
        val deviceId = "E123456F"
        val deviceType = "ignite3"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER))
        val (client, session) = mockPsFtpConnection(deviceId)
        every { session.polarDeviceType } returns deviceType
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.POLAR_FILE_SYSTEM_V2, false)

        val userIdProto = UserIds.PbUserIdentifier.newBuilder().build()
        val bos = ByteArrayOutputStream().apply { write(userIdProto.toByteArray()) }
        coEvery { client.request(any()) } returns bos

        try {
            // Act
            val result = api.isFtuDone(deviceId)

            // Assert
            Assert.assertFalse("isFtuDone should return false when masterIdentifier is not set", result)
        } finally {
            unmockkObject(PolarServiceClientUtils)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `setMtu calls setPreferredMtu on listener with given value`() {
        // Arrange
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_DEVICE_INFO))
        val mockListener = mockk<BleDeviceListener>(relaxed = true)
        val listenerField = BDBleApiImpl::class.java.getDeclaredField("listener")
        listenerField.isAccessible = true
        listenerField.set(api, mockListener)

        // Act
        api.setMtu(185)

        // Assert
        verify { mockListener.setPreferredMtu(185) }
    }

    @Test
    fun `setMtu swallows BleInvalidMtu and does not rethrow`() {
        // Arrange
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_DEVICE_INFO))
        val mockListener = mockk<BleDeviceListener>()
        every { mockListener.setPreferredMtu(any()) } throws BleInvalidMtu()
        val listenerField = BDBleApiImpl::class.java.getDeclaredField("listener")
        listenerField.isAccessible = true
        listenerField.set(api, mockListener)

        // Act & Assert — should not throw
        api.setMtu(-1)
    }

    @Test
    fun `startRecording delegates to psftp client`() = runTest {
        val deviceId = "E123456F"
        val deviceType = "H10"
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.H10_FILE_SYSTEM, true)
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_H10_EXERCISE_RECORDING))
        val (client, _) = mockPsFtpConnection(deviceId)
        coEvery { client.query(any(), any()) } returns ByteArrayOutputStream()

        try {
            api.startRecording(deviceId, "exercise-1", PolarH10OfflineExerciseApi.RecordingInterval.INTERVAL_1S, PolarH10OfflineExerciseApi.SampleType.HR)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }

        coVerify { client.query(PftpRequest.PbPFtpQuery.REQUEST_START_RECORDING_VALUE, any()) }
    }

    @Test
    fun `stopRecording delegates to psftp client`() = runTest {
        val deviceId = "E123456F"
        val deviceType = "H10"
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.H10_FILE_SYSTEM, true)
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_H10_EXERCISE_RECORDING))
        val (client, _) = mockPsFtpConnection(deviceId)
        coEvery { client.query(any(), any()) } returns ByteArrayOutputStream()

        try {
            api.stopRecording(deviceId)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }

        coVerify { client.query(PftpRequest.PbPFtpQuery.REQUEST_STOP_RECORDING_VALUE, any()) }
    }

    @Test
    fun `requestRecordingStatus returns parsed status`() = runTest {
        val deviceId = "E123456F"
        val deviceType = "H10"
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.H10_FILE_SYSTEM, true)
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_H10_EXERCISE_RECORDING))
        val (client, session) = mockPsFtpConnection(deviceId)
        every { session.polarDeviceType } returns deviceType
        val response = PftpResponse.PbRequestRecordingStatusResult.newBuilder()
            .setRecordingOn(true)
            .setSampleDataIdentifier("entry-1")
            .build()
        coEvery { client.query(any(), any()) } returns ByteArrayOutputStream().apply { response.writeTo(this) }

        try {
            val status = api.requestRecordingStatus(deviceId)
            Assert.assertEquals(true, status.ongoing)
            Assert.assertEquals("entry-1", status.entryId)
            Assert.assertEquals(true, status.supported)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `requestRecordingStatus returns unsupported when device reports NOT_IMPLEMENTED (201)`() = runTest {
        val deviceId = "E123456F"
        val deviceType = "H10"
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.H10_FILE_SYSTEM, true)
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_H10_EXERCISE_RECORDING))
        val (client, session) = mockPsFtpConnection(deviceId)
        every { session.polarDeviceType } returns deviceType
        coEvery { client.query(any(), any()) } throws BlePsFtpUtils.PftpResponseError(
            "Device does not support recording status",
            PbPFtpError.NOT_IMPLEMENTED.number
        )

        try {
            val status = api.requestRecordingStatus(deviceId)
            Assert.assertFalse(status.ongoing)
            Assert.assertEquals("", status.entryId)
            Assert.assertFalse(status.supported)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `fetchExercise returns parsed exercise data`() = runTest {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_H10_EXERCISE_RECORDING))
        val (client, _) = mockPsFtpConnection(deviceId)
        val entry = PolarExerciseEntry("/exercise/session1/SAMPLES.BPB", LocalDateTime.now(), "SAMPLES.BPB")
        val response = PbExerciseSamples.newBuilder()
            .setRecordingInterval(fi.polar.remote.representation.protobuf.Types.PbDuration.newBuilder().setSeconds(5).build())
            .addHeartRateSamples(61)
            .build()
        coEvery { client.request(any()) } returns ByteArrayOutputStream().apply { response.writeTo(this) }

        try {
            val data = api.fetchExercise(deviceId, entry)
            Assert.assertEquals(5, data.recordingInterval)
            Assert.assertEquals(listOf(61), data.hrSamples)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `enableSDKMode calls startSDKMode on PMD client`() = runTest {
        // Arrange
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_SDK_MODE))
        val (client, _) = mockPmdClientConnection(deviceId)
        coEvery { client.startSDKMode() } just runs

        try {
            // Act
            api.enableSDKMode(deviceId)

            // Assert
            io.mockk.coVerify { client.startSDKMode() }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `enableSDKMode silently returns when PMD client reports ERROR_ALREADY_IN_STATE`() = runTest {
        // Arrange
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_SDK_MODE))
        val (client, _) = mockPmdClientConnection(deviceId)
        coEvery { client.startSDKMode() } throws BleControlPointCommandError(
            "already in state",
            PmdControlPointResponseCode.ERROR_ALREADY_IN_STATE
        )

        try {
            // Act & Assert — should not rethrow ERROR_ALREADY_IN_STATE
            api.enableSDKMode(deviceId)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `disableSDKMode calls stopSDKMode on PMD client`() = runTest {
        // Arrange
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_SDK_MODE))
        val (client, _) = mockPmdClientConnection(deviceId)
        coEvery { client.stopSDKMode() } just runs

        try {
            // Act
            api.disableSDKMode(deviceId)

            // Assert
            io.mockk.coVerify { client.stopSDKMode() }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `isSDKModeEnabled returns true when PMD client reports ENABLED`() = runTest {
        // Arrange
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_SDK_MODE))
        val (client, _) = mockPmdClientConnection(deviceId)
        coEvery { client.isSdkModeEnabled() } returns PmdSdkMode.ENABLED

        try {
            // Act
            val result = api.isSDKModeEnabled(deviceId)

            // Assert
            Assert.assertTrue("isSDKModeEnabled should return true when PmdSdkMode is ENABLED", result)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `isSDKModeEnabled returns false when PMD client reports DISABLED`() = runTest {
        // Arrange
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_SDK_MODE))
        val (client, _) = mockPmdClientConnection(deviceId)
        coEvery { client.isSdkModeEnabled() } returns PmdSdkMode.DISABLED

        try {
            // Act
            val result = api.isSDKModeEnabled(deviceId)

            // Assert
            Assert.assertFalse("isSDKModeEnabled should return false when PmdSdkMode is DISABLED", result)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `getBatteryLevel returns battery percentage from BleBattClient`() {
        // Arrange
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_BATTERY_INFO))
        val (_, session) = mockPsFtpConnection(deviceId)
        val bleBattClient = mockk<BleBattClient>()
        every { session.fetchClient(BATTERY_SERVICE) } returns bleBattClient
        every { bleBattClient.getBatteryLevel() } returns 85

        try {
            // Act
            val result = api.getBatteryLevel(deviceId)

            // Assert
            Assert.assertEquals(85, result)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `getChargerState returns ChargeState from BleBattClient`() {
        // Arrange
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_BATTERY_INFO))
        val (_, session) = mockPsFtpConnection(deviceId)
        val bleBattClient = mockk<BleBattClient>()
        every { session.fetchClient(BATTERY_SERVICE) } returns bleBattClient
        every { bleBattClient.getChargerStatus() } returns ChargeState.CHARGING

        try {
            // Act
            val result = api.getChargerState(deviceId)

            // Assert
            Assert.assertEquals(ChargeState.CHARGING, result)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `getAvailableHRServiceDataTypes returns HR data type when service is discovered`() = runTest {
        // Arrange
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_HR))
        val bleHrClient = mockk<BleHrClient>()
        val session = mockk<BleDeviceSession>()
        every { session.fetchClient(HR_SERVICE) } returns bleHrClient
        every { bleHrClient.isServiceDiscovered } returns true

        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionServiceReady(deviceId, HR_SERVICE, any()) } returns session

        try {
            // Act
            val result = api.getAvailableHRServiceDataTypes(deviceId)

            // Assert
            Assert.assertTrue("Should contain PolarDeviceDataType.HR", result.contains(PolarDeviceDataType.HR))
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `getAvailableHRServiceDataTypes returns empty set when HR client is null`() = runTest {
        // Arrange
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_HR))
        val session = mockk<BleDeviceSession>()
        every { session.fetchClient(HR_SERVICE) } returns null

        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionServiceReady(deviceId, HR_SERVICE, any()) } returns session

        try {
            // Act
            val result = api.getAvailableHRServiceDataTypes(deviceId)

            // Assert
            Assert.assertTrue("Should return empty set when HR client is null", result.isEmpty())
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `readFile delegates to PolarFileUtils and returns ByteArray`() = runTest {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER))
        mockkObject(PolarFileUtils)
        coEvery { PolarFileUtils.readFile(deviceId, "/test.bin", any(), any()) } returns byteArrayOf(0x01, 0x02, 0x03)
        try {
            val result = api.readFile(deviceId, "/test.bin")
            Assert.assertArrayEquals(byteArrayOf(0x01, 0x02, 0x03), result)
        } finally {
            unmockkObject(PolarFileUtils)
        }
    }

    @Test
    fun `readFile propagates PolarServiceNotAvailable from PolarFileUtils`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER))
        mockkObject(PolarFileUtils)
        coEvery { PolarFileUtils.readFile(deviceId, any(), any(), any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.readFile(deviceId, "/test.bin") }
            }
        } finally {
            unmockkObject(PolarFileUtils)
        }
    }

    @Test
    fun `writeFile delegates to PolarFileUtils and completes without error`() = runTest {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER))
        mockkObject(PolarFileUtils)
        coEvery { PolarFileUtils.writeFile(deviceId, "/test.bin", any(), any(), any()) } just runs
        try {
            api.writeFile(deviceId, "/test.bin", byteArrayOf(0x01))
        } finally {
            unmockkObject(PolarFileUtils)
        }
    }

    @Test
    fun `writeFile propagates PolarServiceNotAvailable from PolarFileUtils`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER))
        mockkObject(PolarFileUtils)
        coEvery { PolarFileUtils.writeFile(deviceId, any(), any(), any(), any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.writeFile(deviceId, "/test.bin", byteArrayOf()) }
            }
        } finally {
            unmockkObject(PolarFileUtils)
        }
    }

    @Test
    fun `deleteFileOrDirectory delegates to PolarFileUtils and completes without error`() = runTest {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER))
        mockkObject(PolarFileUtils)
        coEvery { PolarFileUtils.removeFileOrDirectory(deviceId, "/test/", any(), any()) } just runs
        try {
            api.deleteFileOrDirectory(deviceId, "/test/")
        } finally {
            unmockkObject(PolarFileUtils)
        }
    }

    @Test
    fun `deleteFileOrDirectory propagates PolarServiceNotAvailable from PolarFileUtils`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER))
        mockkObject(PolarFileUtils)
        coEvery { PolarFileUtils.removeFileOrDirectory(deviceId, any(), any(), any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.deleteFileOrDirectory(deviceId, "/test/") }
            }
        } finally {
            unmockkObject(PolarFileUtils)
        }
    }

    @Test
    fun `getFileList delegates to PolarFileUtils and returns list of paths`() = runTest {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER))
        mockkObject(PolarFileUtils)
        val expectedPaths = listOf("/U/0/file1.BPB", "/U/0/file2.BPB")
        coEvery { PolarFileUtils.getFileList(deviceId, "/U/0/", true, any(), any()) } returns expectedPaths
        try {
            val result = api.getFileList(deviceId, "/U/0/", true)
            Assert.assertEquals(expectedPaths, result)
        } finally {
            unmockkObject(PolarFileUtils)
        }
    }

    @Test
    fun `getFileList propagates PolarServiceNotAvailable from PolarFileUtils`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER))
        mockkObject(PolarFileUtils)
        coEvery { PolarFileUtils.getFileList(deviceId, any(), any(), any(), any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.getFileList(deviceId, "/U/0/", false) }
            }
        } finally {
            unmockkObject(PolarFileUtils)
        }
    }

    @Test
    fun `createFolder delegates to PolarFileUtils and completes without error`() = runTest {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER))
        mockkObject(PolarFileUtils)
        coEvery { PolarFileUtils.createFolder(deviceId, "/U/0/custom/", any(), any()) } just runs
        try {
            api.createFolder(deviceId, "/U/0/custom/")
        } finally {
            unmockkObject(PolarFileUtils)
        }
    }

    @Test
    fun `createFolder propagates PolarServiceNotAvailable from PolarFileUtils`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER))
        mockkObject(PolarFileUtils)
        coEvery { PolarFileUtils.createFolder(deviceId, any(), any(), any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.createFolder(deviceId, "/U/0/custom/") }
            }
        } finally {
            unmockkObject(PolarFileUtils)
        }
    }

    @Test
    fun `getUserDeviceSettings returns default settings when device responds with empty proto`() = runTest {
        val deviceId = "E123456F"
        val deviceType = "ignite3"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, session) = mockPsFtpConnection(deviceId)
        every { session.polarDeviceType } returns deviceType
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.POLAR_FILE_SYSTEM_V2, false)
        coEvery { client.request(any()) } returns buildValidUserDeviceSettingsBytes()
        try {
            val result = api.getUserDeviceSettings(deviceId)
            Assert.assertNotNull(result)
        } finally {
            unmockkObject(PolarServiceClientUtils)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `getUserDeviceSettings throws PolarServiceNotAvailable when session not found`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPsFtpClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.getUserDeviceSettings(deviceId) }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `setUserDeviceLocation completes without error when device responds successfully`() = runTest {
        val deviceId = "E123456F"
        val deviceType = "ignite3"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, session) = mockPsFtpConnection(deviceId)
        every { session.polarDeviceType } returns deviceType
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.POLAR_FILE_SYSTEM_V2, false)
        coEvery { client.request(any()) } returns buildValidUserDeviceSettingsBytes()
        every { client.write(any(), any()) } returns flowOf(1L)
        try {
            api.setUserDeviceLocation(deviceId, 1)
        } finally {
            unmockkObject(PolarServiceClientUtils)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `setUserDeviceLocation throws PolarServiceNotAvailable when session not found`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPsFtpClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.setUserDeviceLocation(deviceId, 1) }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Suppress("DEPRECATION")
    @Test
    fun `setUserDeviceSettings throws when write fails`() = runTest {
        val deviceId = "E123456F"
        val deviceType = "ignite3"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, session) = mockPsFtpConnection(deviceId)
        every { session.polarDeviceType } returns deviceType
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.POLAR_FILE_SYSTEM_V2, false)
        every { client.write(any(), any()) } returns flow { throw RuntimeException("write failed") }
        try {
            Assert.assertThrows(RuntimeException::class.java) {
                runBlocking { api.setUserDeviceSettings(deviceId, com.polar.sdk.api.model.PolarUserDeviceSettings()) }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `setUsbConnectionMode completes without error when enabling USB mode`() = runTest {
        val deviceId = "E123456F"
        val deviceType = "ignite3"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, session) = mockPsFtpConnection(deviceId)
        every { session.polarDeviceType } returns deviceType
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.POLAR_FILE_SYSTEM_V2, false)
        coEvery { client.request(any()) } returns buildValidUserDeviceSettingsBytes()
        every { client.write(any(), any()) } returns flowOf(1L)
        try {
            api.setUsbConnectionMode(deviceId, enabled = true)
        } finally {
            unmockkObject(PolarServiceClientUtils)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `setUsbConnectionMode completes without error when disabling USB mode`() = runTest {
        val deviceId = "E123456F"
        val deviceType = "ignite3"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, session) = mockPsFtpConnection(deviceId)
        every { session.polarDeviceType } returns deviceType
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.POLAR_FILE_SYSTEM_V2, false)
        coEvery { client.request(any()) } returns buildValidUserDeviceSettingsBytes()
        every { client.write(any(), any()) } returns flowOf(1L)
        try {
            api.setUsbConnectionMode(deviceId, enabled = false)
        } finally {
            unmockkObject(PolarServiceClientUtils)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `setUsbConnectionMode throws PolarServiceNotAvailable when session not found`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPsFtpClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.setUsbConnectionMode(deviceId, enabled = false) }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `setTelemetryEnabled completes without error when enabling telemetry`() = runTest {
        val deviceId = "E123456F"
        val deviceType = "ignite3"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, session) = mockPsFtpConnection(deviceId)
        every { session.polarDeviceType } returns deviceType
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.POLAR_FILE_SYSTEM_V2, false)
        coEvery { client.request(any()) } returns buildValidUserDeviceSettingsBytes()
        every { client.write(any(), any()) } returns flowOf(1L)
        try {
            api.setTelemetryEnabled(deviceId, enabled = true)
        } finally {
            unmockkObject(PolarServiceClientUtils)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `setTelemetryEnabled completes without error when disabling telemetry`() = runTest {
        val deviceId = "E123456F"
        val deviceType = "ignite3"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, session) = mockPsFtpConnection(deviceId)
        every { session.polarDeviceType } returns deviceType
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.POLAR_FILE_SYSTEM_V2, false)
        coEvery { client.request(any()) } returns buildValidUserDeviceSettingsBytes()
        every { client.write(any(), any()) } returns flowOf(1L)
        try {
            api.setTelemetryEnabled(deviceId, enabled = false)
        } finally {
            unmockkObject(PolarServiceClientUtils)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `setTelemetryEnabled throws PolarServiceNotAvailable when session not found`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPsFtpClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.setTelemetryEnabled(deviceId, enabled = true) }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `setLedConfig writes LED config to device via PFTP`() = runTest {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_LED_ANIMATION))
        val (client, _) = mockPsFtpConnection(deviceId)
        every { client.write(any(), any()) } returns flowOf(1L)
        try {
            api.setLedConfig(deviceId, LedConfig(sdkModeLedEnabled = true, ppiModeLedEnabled = false))
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `setLedConfig sends disable bytes when both LEDs are disabled`() = runTest {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_LED_ANIMATION))
        val (client, _) = mockPsFtpConnection(deviceId)
        every { client.write(any(), any()) } returns flowOf(1L)
        try {
            api.setLedConfig(deviceId, LedConfig(sdkModeLedEnabled = false, ppiModeLedEnabled = false))
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `setLedConfig throws PolarServiceNotAvailable when session not found`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_LED_ANIMATION))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPsFtpClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.setLedConfig(deviceId, LedConfig()) }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `setLedConfig throws when write fails`() = runTest {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_LED_ANIMATION))
        val (client, _) = mockPsFtpConnection(deviceId)
        every { client.write(any(), any()) } returns flow { throw RuntimeException("write failed") }
        try {
            Assert.assertThrows(RuntimeException::class.java) {
                runBlocking { api.setLedConfig(deviceId, LedConfig(sdkModeLedEnabled = true, ppiModeLedEnabled = true)) }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `shutDown does not throw and allows new instance creation`() {
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_DEVICE_INFO))
        api.shutDown()
        val api2 = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_DEVICE_INFO))
        Assert.assertNotNull(api2)
    }

    @Test
    fun `cleanup does not throw when called on active instance`() {
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_DEVICE_INFO))
        api.cleanup()
    }

    @Test
    fun `setPolarFilter enable=true does not throw`() {
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_DEVICE_INFO))
        api.setPolarFilter(true)
    }

    @Test
    fun `setPolarFilter enable=false does not throw`() {
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_DEVICE_INFO))
        api.setPolarFilter(false)
    }

    @Test
    fun `isFeatureReady returns false when device session not connected for ONLINE_STREAMING`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING))
        val result = api.isFeatureReady(deviceId, PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING)
        Assert.assertFalse(result)
    }

    @Test
    fun `isFeatureReady returns false for HR feature when device session not connected`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_HR))
        val result = api.isFeatureReady(deviceId, PolarBleApi.PolarBleSdkFeature.FEATURE_HR)
        Assert.assertFalse(result)
    }

    @Test
    fun `isFeatureReady uses on demand HR readiness for HR and online streaming when opted out`() {
        // Arrange
        val options = PolarBleSdkOptions().apply { automaticallySubscribeToHrNotifications = false }
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_HR), options)
        val session = mockk<BleDeviceSession>()
        mockkObject(PolarServiceClientUtils)
        try {
            every { PolarServiceClientUtils.sessionHrClientReady(HR_DEVICE_ID, any(), false) } returns session
            every { PolarServiceClientUtils.sessionPmdClientReady(HR_DEVICE_ID, any()) } returns session

            // Act
            val hrReady = api.isFeatureReady(HR_DEVICE_ID, PolarBleApi.PolarBleSdkFeature.FEATURE_HR)
            val onlineReady = api.isFeatureReady(HR_DEVICE_ID, PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING)

            // Assert
            Assert.assertTrue(hrReady)
            Assert.assertTrue(onlineReady)
            verify(exactly = 2) { PolarServiceClientUtils.sessionHrClientReady(HR_DEVICE_ID, any(), false) }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `isFeatureReady requires enabled HR notifications in automatic mode`() {
        // Arrange
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_HR))
        mockkObject(PolarServiceClientUtils)
        try {
            every { PolarServiceClientUtils.sessionHrClientReady(HR_DEVICE_ID, any(), true) } throws com.polar.sdk.api.errors.PolarNotificationNotEnabled()

            // Act
            val ready = api.isFeatureReady(HR_DEVICE_ID, PolarBleApi.PolarBleSdkFeature.FEATURE_HR)

            // Assert
            Assert.assertFalse(ready)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `setApiCallback registers callback and fires current BLE power state`() {
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_DEVICE_INFO))
        val callback = mockk<PolarBleApiCallbackProvider>(relaxed = true)
        api.setApiCallback(callback)
        verify(exactly = 1) { callback.blePowerStateChanged(any()) }
    }

    @Test
    fun `disconnect mapping preserves terminal pairing recovery actions`() {
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_DEVICE_INFO))
        val session = object : BleDeviceSession() {
            fun setStatus(status: Int) {
                disconnectStatus = status
            }

            override val isNonConnectableAdvertisement: Boolean = false
            override val address: String? = "AA:BB:CC:00:00:01"
            override suspend fun authenticate() = Unit
            override val isAuthenticated: Boolean = false
            override fun monitorServicesDiscovered(checkConnection: Boolean): kotlinx.coroutines.Deferred<List<java.util.UUID>> =
                kotlinx.coroutines.CompletableDeferred(emptyList())
            override fun clearGattCache(): Boolean = true
            override fun readRssiValue(): kotlinx.coroutines.Deferred<Int> = kotlinx.coroutines.CompletableDeferred(-70)
            override fun getIndicatesPairingProblem(): Triple<Boolean, Int, Boolean> = Triple(false, -1, false)
            override val bluetoothDevice: android.bluetooth.BluetoothDevice? = null
        }
        session.setStatus(22)
        session.advertisementContent = BleAdvertisementContent()
        session.markDisconnect(BleDeviceSession.DisconnectReason.PAIRING_INFORMATION_REMOVED, 22)

        val mapDisconnectInfo = BDBleApiImpl::class.java
            .getDeclaredMethod("mapDisconnectInfo", BleDeviceSession::class.java, com.polar.sdk.api.PolarBleRecoveryAction::class.java)
            .apply { isAccessible = true }

        session.markDisconnect(BleDeviceSession.DisconnectReason.PAIRING_INFORMATION_REMOVED, 22)
        val removedPairingInfo = mapDisconnectInfo.invoke(api, session, null) as com.polar.sdk.api.PolarBleDisconnectInfo
        Assert.assertEquals(com.polar.sdk.api.PolarBleDisconnectReason.PAIRING_INFORMATION_REMOVED, removedPairingInfo.reason)
        Assert.assertEquals(com.polar.sdk.api.PolarBleRecoveryAction.REMOVE_PAIRING_AND_PAIR_AGAIN, removedPairingInfo.recoveryAction)
        Assert.assertEquals(22, removedPairingInfo.gattStatus)

        session.markDisconnect(BleDeviceSession.DisconnectReason.PAIRING_NEGOTIATION_FAILED, 22)
        val negotiationInfo = mapDisconnectInfo.invoke(api, session, null) as com.polar.sdk.api.PolarBleDisconnectInfo
        Assert.assertEquals(com.polar.sdk.api.PolarBleDisconnectReason.PAIRING_NEGOTIATION_FAILED, negotiationInfo.reason)
        Assert.assertEquals(com.polar.sdk.api.PolarBleRecoveryAction.RETRY_PAIRING, negotiationInfo.recoveryAction)
        Assert.assertEquals(22, negotiationInfo.gattStatus)

        session.markDisconnect(BleDeviceSession.DisconnectReason.PEER_TERMINATED, 22)
        val peerTerminatedInfo = mapDisconnectInfo.invoke(api, session, null) as com.polar.sdk.api.PolarBleDisconnectInfo
        Assert.assertEquals(com.polar.sdk.api.PolarBleDisconnectReason.PEER_TERMINATED, peerTerminatedInfo.reason)
        Assert.assertEquals(com.polar.sdk.api.PolarBleRecoveryAction.NONE, peerTerminatedInfo.recoveryAction)
        Assert.assertEquals(22, peerTerminatedInfo.gattStatus)

        val commandMappings = listOf(
            CommandMapping(BleDeviceSession.DeviceCommand.RESTART, true, com.polar.sdk.api.PolarBleDeviceCommand.RESTART, com.polar.sdk.api.PolarBleRecoveryAction.NONE),
            CommandMapping(BleDeviceSession.DeviceCommand.FACTORY_RESET, true, com.polar.sdk.api.PolarBleDeviceCommand.FACTORY_RESET, com.polar.sdk.api.PolarBleRecoveryAction.NONE),
            CommandMapping(BleDeviceSession.DeviceCommand.FACTORY_RESET, false, com.polar.sdk.api.PolarBleDeviceCommand.FACTORY_RESET, com.polar.sdk.api.PolarBleRecoveryAction.REMOVE_PAIRING_AND_PAIR_AGAIN),
            CommandMapping(BleDeviceSession.DeviceCommand.WAREHOUSE_SLEEP, false, com.polar.sdk.api.PolarBleDeviceCommand.WAREHOUSE_SLEEP, com.polar.sdk.api.PolarBleRecoveryAction.REMOVE_PAIRING_AND_PAIR_AGAIN),
            CommandMapping(BleDeviceSession.DeviceCommand.HIBERNATE, true, com.polar.sdk.api.PolarBleDeviceCommand.HIBERNATE, com.polar.sdk.api.PolarBleRecoveryAction.NONE),
            CommandMapping(BleDeviceSession.DeviceCommand.TURN_OFF, true, com.polar.sdk.api.PolarBleDeviceCommand.TURN_OFF, com.polar.sdk.api.PolarBleRecoveryAction.NONE)
        )
        commandMappings.forEach { mapping ->
            session.clearDisconnectReason()
            session.markExpectedDeviceCommandDisconnect(mapping.command, preservesPairing = mapping.preservesPairing)
            // The caller derives the override from the pairing-problem check; mirror that here.
            val overrideAction = if (mapping.preservesPairing) null else com.polar.sdk.api.PolarBleRecoveryAction.REMOVE_PAIRING_AND_PAIR_AGAIN
            val deviceCommandInfo = mapDisconnectInfo.invoke(api, session, overrideAction) as com.polar.sdk.api.PolarBleDisconnectInfo

            Assert.assertEquals(com.polar.sdk.api.PolarBleDisconnectReason.DEVICE_COMMAND, deviceCommandInfo.reason)
            Assert.assertEquals(mapping.expectedRecoveryAction, deviceCommandInfo.recoveryAction)
            Assert.assertNull(deviceCommandInfo.gattStatus)
            Assert.assertEquals(mapping.expectedCommand, deviceCommandInfo.deviceCommand)
        }
    }

    private data class CommandMapping(
        val command: BleDeviceSession.DeviceCommand,
        val preservesPairing: Boolean,
        val expectedCommand: com.polar.sdk.api.PolarBleDeviceCommand,
        val expectedRecoveryAction: com.polar.sdk.api.PolarBleRecoveryAction
    )

    @Test
    fun `disconnect mapping reports removed pairing when checkIfDeviceDisconnectedDueRemovedPairing detects it, overriding the disconnect reason`() {
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_DEVICE_INFO))
        val identifier = "E3F33B27"
        val session = mockk<BleDeviceSession>()
        every { session.disconnectStatus } returns 19
        every { session.polarDeviceId } returns identifier
        // CONNECTION_LOST normally maps to RecoveryAction.NONE; this proves the removed-pairing
        // check takes priority over the plain disconnectReason mapping.
        every { session.disconnectReason } returns BleDeviceSession.DisconnectReason.CONNECTION_LOST

        val listener = mockk<BleDeviceListener>(relaxed = true)
        every { listener.getIndicatesPairingProblem(identifier) } returns Pair(true, 19)
        BDBleApiImpl::class.java.getDeclaredField("listener").also { it.isAccessible = true }.set(api, listener)

        val mapDisconnectInfo = BDBleApiImpl::class.java
            .getDeclaredMethod("mapDisconnectInfo", BleDeviceSession::class.java, com.polar.sdk.api.PolarBleRecoveryAction::class.java)
            .apply { isAccessible = true }

        val info = mapDisconnectInfo.invoke(api, session, null) as com.polar.sdk.api.PolarBleDisconnectInfo

        Assert.assertEquals(com.polar.sdk.api.PolarBleDisconnectReason.PAIRING_INFORMATION_REMOVED, info.reason)
        Assert.assertEquals(com.polar.sdk.api.PolarBleRecoveryAction.REMOVE_PAIRING_AND_PAIR_AGAIN, info.recoveryAction)
        // gattStatus always comes from session.disconnectStatus, not from the pairing-problem check.
        Assert.assertEquals(19, info.gattStatus)
        verify(exactly = 1) { listener.getIndicatesPairingProblem(identifier) }
    }

    @Test
    fun `disconnect mapping falls back to disconnect-reason mapping when checkIfDeviceDisconnectedDueRemovedPairing reports no pairing problem`() {
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_DEVICE_INFO))
        val identifier = "E3F33B27"
        val session = mockk<BleDeviceSession>()
        every { session.disconnectStatus } returns 8
        every { session.polarDeviceId } returns identifier
        every { session.disconnectReason } returns BleDeviceSession.DisconnectReason.CONNECTION_LOST

        val listener = mockk<BleDeviceListener>(relaxed = true)
        every { listener.getIndicatesPairingProblem(identifier) } returns Pair(false, -1)
        BDBleApiImpl::class.java.getDeclaredField("listener").also { it.isAccessible = true }.set(api, listener)

        val mapDisconnectInfo = BDBleApiImpl::class.java
            .getDeclaredMethod("mapDisconnectInfo", BleDeviceSession::class.java, com.polar.sdk.api.PolarBleRecoveryAction::class.java)
            .apply { isAccessible = true }

        val info = mapDisconnectInfo.invoke(api, session, null) as com.polar.sdk.api.PolarBleDisconnectInfo

        Assert.assertEquals(com.polar.sdk.api.PolarBleDisconnectReason.CONNECTION_LOST, info.reason)
        Assert.assertEquals(com.polar.sdk.api.PolarBleRecoveryAction.NONE, info.recoveryAction)
        Assert.assertEquals(8, info.gattStatus)
    }

    @Test
    fun `getDeviceName returns empty string when session not found`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_DEVICE_INFO))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.fetchSession(deviceId, any()) } returns null
        try {
            val result = api.getDeviceName(deviceId)
            Assert.assertEquals("", result)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `getDeviceName returns device name from session`() {
        val deviceId = "E123456F"
        val expectedName = "Polar H10"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_DEVICE_INFO))
        val session = mockk<BleDeviceSession>()
        every { session.name } returns expectedName
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.fetchSession(deviceId, any()) } returns session
        try {
            val result = api.getDeviceName(deviceId)
            Assert.assertEquals(expectedName, result)
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `startEcgStreaming throws PolarServiceNotAvailable when PMD session missing`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPmdClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.startEcgStreaming(deviceId, PolarSensorSetting(emptyMap())).take(1).toList() }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `startAccStreaming throws PolarServiceNotAvailable when PMD session missing`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPmdClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.startAccStreaming(deviceId, PolarSensorSetting(emptyMap())).take(1).toList() }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `startPpgStreaming throws PolarServiceNotAvailable when PMD session missing`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPmdClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.startPpgStreaming(deviceId, PolarSensorSetting(emptyMap())).take(1).toList() }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `startPpiStreaming throws PolarServiceNotAvailable when PMD session missing`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPmdClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.startPpiStreaming(deviceId).take(1).toList() }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `startMagnetometerStreaming throws PolarServiceNotAvailable when PMD session missing`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPmdClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.startMagnetometerStreaming(deviceId, PolarSensorSetting(emptyMap())).take(1).toList() }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `startGyroStreaming throws PolarServiceNotAvailable when PMD session missing`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPmdClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.startGyroStreaming(deviceId, PolarSensorSetting(emptyMap())).take(1).toList() }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `startPressureStreaming throws PolarServiceNotAvailable when PMD session missing`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPmdClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.startPressureStreaming(deviceId, PolarSensorSetting(emptyMap())).take(1).toList() }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    // ── startLocationStreaming ────────────────────────────────────────────────

    @Test
    fun `startLocationStreaming throws PolarServiceNotAvailable when PMD session missing`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPmdClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.startLocationStreaming(deviceId, PolarSensorSetting(emptyMap())).take(1).toList() }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `startTemperatureStreaming throws PolarServiceNotAvailable when PMD session missing`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPmdClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.startTemperatureStreaming(deviceId, PolarSensorSetting(emptyMap())).take(1).toList() }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `stopStreaming throws PolarServiceNotAvailable when PMD session missing`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPmdClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                api.stopStreaming(deviceId, PmdMeasurementType.ECG)
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `startListenForPolarHrBroadcasts throws PolarBleSdkInstanceException when listener is null after shutDown`() {
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_HR))
        api.shutDown()
        Assert.assertThrows(PolarBleSdkInstanceException::class.java) {
            runBlocking { api.startListenForPolarHrBroadcasts(null).take(1).toList() }
        }
    }

    @Test
    fun `observeDeviceToHostNotifications throws PolarServiceNotAvailable when session missing`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPsFtpClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.observeDeviceToHostNotifications(deviceId).take(1).toList() }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `receiveRestApiEvents throws PolarServiceNotAvailable when session missing`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPsFtpClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking {
                    api.receiveRestApiEvents(deviceId) { _ -> object : RestApiEventPayload() {} }.take(1).toList()
                }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `getNightlyRecharge throws PolarInvalidArgument when toDate is before fromDate`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_SLEEP_DATA))
        Assert.assertThrows(PolarInvalidArgument::class.java) {
            runBlocking {
                api.getNightlyRecharge(deviceId, fromDate = LocalDate.of(2024, 3, 15), toDate = LocalDate.of(2024, 3, 10))
            }
        }
    }

    @Test
    fun `getNightlyRecharge throws PolarServiceNotAvailable when session not found`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_SLEEP_DATA))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPsFtpClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.getNightlyRecharge(deviceId, LocalDate.of(2024, 3, 1), LocalDate.of(2024, 3, 7)) }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `getNightlyRecharge delegates to PolarNightlyRechargeUtils and filters nulls`() = runTest {
        val deviceId = "E123456F"
        val date = LocalDate.of(2024, 3, 1)
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_SLEEP_DATA))
        val (client, _) = mockPsFtpConnection(deviceId)
        mockkObject(PolarNightlyRechargeUtils)
        coEvery { PolarNightlyRechargeUtils.readNightlyRechargeData(client, date) } returns null
        try {
            val result = api.getNightlyRecharge(deviceId, date, date)
            Assert.assertEquals(0, result.size)
        } finally {
            unmockkObject(PolarServiceClientUtils)
            unmockkObject(PolarNightlyRechargeUtils)
        }
    }

    @Test
    fun `getDailySummaryData throws PolarInvalidArgument when toDate is before fromDate`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ACTIVITY_DATA))
        Assert.assertThrows(PolarInvalidArgument::class.java) {
            runBlocking {
                api.getDailySummaryData(deviceId, fromDate = LocalDate.of(2024, 3, 15), toDate = LocalDate.of(2024, 3, 10))
            }
        }
    }

    @Test
    fun `getDailySummaryData throws PolarServiceNotAvailable when session not found`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ACTIVITY_DATA))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPsFtpClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.getDailySummaryData(deviceId, LocalDate.of(2024, 3, 1), LocalDate.of(2024, 3, 7)) }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `getDailySummaryData delegates to PolarActivityUtils and filters nulls`() = runTest {
        val deviceId = "E123456F"
        val date = LocalDate.of(2024, 3, 1)
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ACTIVITY_DATA))
        val (client, _) = mockPsFtpConnection(deviceId)
        mockkObject(PolarActivityUtils)
        coEvery { PolarActivityUtils.readDailySummaryDataFromDayDirectory(client, date) } returns null
        try {
            val result = api.getDailySummaryData(deviceId, date, date)
            Assert.assertEquals(0, result.size)
        } finally {
            unmockkObject(PolarServiceClientUtils)
            unmockkObject(PolarActivityUtils)
        }
    }

    @Test
    fun `checkFirmwareUpdate throws PolarServiceNotAvailable when session not found`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FIRMWARE_UPDATE))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPsFtpClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.checkFirmwareUpdate(deviceId).toList() }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `custom firmware check does not change the production default`() = runTest {
        val deviceId = "A1B2C3D4"
        val api: PolarBleApi = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FIRMWARE_UPDATE))
        val (client, _) = mockFirmwareConnection(deviceId, "ignite3")
        val firmwareInfo = Device.PbDeviceInfo.newBuilder()
            .setModelName("ignite3")
            .setHardwareCode("HW123")
            .setDeviceVersion(Structures.PbVersion.newBuilder().setMajor(1).setMinor(2).setPatch(0).build())
            .build()
        coEvery { client.request(any()) } returns ByteArrayOutputStream().apply { firmwareInfo.writeTo(this) }

        val requestUrls = mutableListOf<String>()
        val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requestUrls.add(request.url.toString())
            okhttp3.Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(204).message("No Content").body(ResponseBody.create(null, ByteArray(0))).build()
        }.build()
        val defaultRetrofit = RetrofitClient.createRetrofitInstance().newBuilder().client(httpClient).build()
        mockkObject(RetrofitClient.Companion)
        try {
            every { RetrofitClient.createRetrofitInstance() } returns defaultRetrofit
            every { RetrofitClient.createRetrofitInstance(any()) } answers { callOriginal().newBuilder().client(httpClient).build() }

            Assert.assertTrue(api.checkFirmwareUpdate(deviceId).toList().single() is CheckFirmwareUpdateStatus.CheckFwUpdateNotAvailable)
            for (invalidUrl in listOf("", "not a URL", "http://fma.example.com", "https://user@fma.example.com", "https://fma.example.com/?q=1", "https://fma.example.com/#fragment")) {
                Assert.assertThrows(IllegalArgumentException::class.java) { api.checkFirmwareUpdate(deviceId, invalidUrl) }
                Assert.assertThrows(IllegalArgumentException::class.java) { api.updateFirmwareWithFma(deviceId, invalidUrl) }
            }
            Assert.assertTrue(api.checkFirmwareUpdate(deviceId, "https://fma.example.com/staging").toList().single() is CheckFirmwareUpdateStatus.CheckFwUpdateNotAvailable)
            Assert.assertTrue(api.checkFirmwareUpdate(deviceId).toList().single() is CheckFirmwareUpdateStatus.CheckFwUpdateNotAvailable)

            Assert.assertEquals(listOf(
                "https://firmware-management.polar.com/api/v1/firmware-update/check",
                "https://fma.example.com/staging/api/v1/firmware-update/check",
                "https://firmware-management.polar.com/api/v1/firmware-update/check"
            ), requestUrls)
        } finally {
            unmockkObject(PolarServiceClientUtils)
            unmockkObject(RetrofitClient.Companion)
        }
    }

    @Test
    fun `custom FMA update discovers the package and direct package update skips discovery`() = runTest {
        val deviceId = "A1B2C3D4"
        val deviceType = "H10"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FIRMWARE_UPDATE))
        val (client, _) = mockFirmwareConnection(deviceId, deviceType)
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.H10_FILE_SYSTEM, isDeviceSensor = true)
        val firmwareInfo = Device.PbDeviceInfo.newBuilder()
            .setModelName(deviceType)
            .setHardwareCode("HW123")
            .setDeviceVersion(Structures.PbVersion.newBuilder().setMajor(1).setMinor(2).setPatch(0).build())
            .build()
        coEvery { client.request(any()) } returns ByteArrayOutputStream().apply { firmwareInfo.writeTo(this) }
        coEvery { client.query(any(), any()) } returns ByteArrayOutputStream()
        coEvery { client.sendNotification(any(), any()) } just runs
        val firmware = ByteArray(256) { it.toByte() }
        every { client.write(any(), any()) } returns flowOf(firmware.size.toLong())
        val zipBytes = createFirmwareZip("SYSUPDAT.IMG" to firmware)

        val discoveryUrl = "https://fma.example.com/staging/api/v1/firmware-update/check"
        val discoveredPackageUrl = "https://packages.example.com/discovered.zip"
        val directPackageUrl = "https://packages.example.com/direct.zip"
        val requests = mutableListOf<Pair<String, String>>()
        val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val url = request.url.toString()
            requests.add(request.method to url)
            val body = when (url) {
                discoveryUrl -> """{"version":"1.3.0","fileUrl":"$discoveredPackageUrl","hardwareVersions":[]}""".toByteArray()
                discoveredPackageUrl, directPackageUrl -> zipBytes
                else -> error("Unexpected request: $url")
            }
            okhttp3.Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(ResponseBody.create(null, body)).build()
        }.build()
        val defaultRetrofit = RetrofitClient.createRetrofitInstance().newBuilder().client(httpClient).build()
        mockkObject(RetrofitClient.Companion)
        try {
            every { RetrofitClient.createRetrofitInstance() } returns defaultRetrofit
            every { RetrofitClient.createRetrofitInstance(any()) } answers { callOriginal().newBuilder().client(httpClient).build() }

            Assert.assertTrue(api.updateFirmwareWithFma(deviceId, "https://fma.example.com/staging").toList().last() is FirmwareUpdateStatus.FwUpdateCompletedSuccessfully)
            Assert.assertTrue(api.updateFirmware(deviceId, directPackageUrl).toList().last() is FirmwareUpdateStatus.FwUpdateCompletedSuccessfully)
            Assert.assertEquals(listOf("POST" to discoveryUrl, "GET" to discoveredPackageUrl, "GET" to directPackageUrl), requests)
        } finally {
            unmockkObject(PolarServiceClientUtils)
            unmockkObject(RetrofitClient.Companion)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `checkFirmwareUpdate returns mandatory update status when API marks the firmware as required`() = runTest {
        val deviceId = "A1B2C3D4"
        val deviceType = "ignite3"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FIRMWARE_UPDATE))
        val (client, _) = mockFirmwareConnection(deviceId, deviceType)
        val firmwareInfo = Device.PbDeviceInfo.newBuilder()
            .setModelName(deviceType)
            .setHardwareCode("HW123")
            .setDeviceVersion(Structures.PbVersion.newBuilder().setMajor(1).setMinor(2).setPatch(0).build())
            .build()
        coEvery { client.request(any()) } returns ByteArrayOutputStream().apply { firmwareInfo.writeTo(this) }

        val retrofit = mockk<Retrofit>(relaxed = true)
        val firmwareUpdateApi = mockk<FirmwareUpdateApi>()
        mockkObject(RetrofitClient.Companion)
        every { RetrofitClient.createRetrofitInstance() } returns retrofit
        every { retrofit.create(FirmwareUpdateApi::class.java) } returns firmwareUpdateApi
        coEvery { firmwareUpdateApi.checkFirmwareUpdate(any()) } returns Response.success(
            FirmwareUpdateResponse(
                version = "1.3.0",
                fileUrl = "https://example.com/firmware.zip",
                hardwareVersions = listOf(
                    FirmwareUpdateResponseHardwareVersion(
                        expired = false,
                        mandatory = true,
                        hardwareCode = "HW123"
                    )
                )
            )
        )

        try {
            val status = api.checkFirmwareUpdate(deviceId).toList().single()
            val available = status as CheckFirmwareUpdateStatus.CheckFwUpdateAvailable
            Assert.assertEquals("1.3.0", available.version)
            Assert.assertTrue(available.mandatoryUpdate)
        } finally {
            unmockkObject(PolarServiceClientUtils)
            unmockkObject(RetrofitClient.Companion)
        }
    }

    @Test
    fun `checkFirmwareUpdate returns non-mandatory update flag when API marks the firmware as optional`() = runTest {
        val deviceId = "A1B2C3D4"
        val deviceType = "ignite3"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FIRMWARE_UPDATE))
        val (client, _) = mockFirmwareConnection(deviceId, deviceType)
        val firmwareInfo = Device.PbDeviceInfo.newBuilder()
            .setModelName(deviceType)
            .setHardwareCode("HW456")
            .setDeviceVersion(Structures.PbVersion.newBuilder().setMajor(1).setMinor(2).setPatch(0).build())
            .build()
        coEvery { client.request(any()) } returns ByteArrayOutputStream().apply { firmwareInfo.writeTo(this) }

        val retrofit = mockk<Retrofit>(relaxed = true)
        val firmwareUpdateApi = mockk<FirmwareUpdateApi>()
        mockkObject(RetrofitClient.Companion)
        every { RetrofitClient.createRetrofitInstance() } returns retrofit
        every { retrofit.create(FirmwareUpdateApi::class.java) } returns firmwareUpdateApi
        coEvery { firmwareUpdateApi.checkFirmwareUpdate(any()) } returns Response.success(
            FirmwareUpdateResponse(
                version = "1.3.0",
                fileUrl = "https://example.com/firmware.zip",
                hardwareVersions = listOf(
                    FirmwareUpdateResponseHardwareVersion(
                        expired = false,
                        mandatory = false,
                        hardwareCode = "HW456"
                    )
                )
            )
        )

        try {
            val status = api.checkFirmwareUpdate(deviceId).toList().single()
            val available = status as CheckFirmwareUpdateStatus.CheckFwUpdateAvailable
            Assert.assertEquals("1.3.0", available.version)
            Assert.assertFalse(available.mandatoryUpdate)
        } finally {
            unmockkObject(PolarServiceClientUtils)
            unmockkObject(RetrofitClient.Companion)
        }
    }

    @Test
    fun `deleteStoredDeviceData throws PolarServiceNotAvailable when session not found`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPsFtpClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking {
                    api.deleteStoredDeviceData(deviceId, PolarBleApi.PolarStoredDataType.SDLOGS, null)
                }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `deleteStoredDeviceData completes without error when listFiles returns empty flow for SDLOGS`() = runTest {
        val deviceId = "E123456F"
        val deviceType = "ignite3"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (_, session) = mockPsFtpConnection(deviceId)
        every { session.polarDeviceType } returns deviceType
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.POLAR_FILE_SYSTEM_V2, false)
        mockkObject(PolarFileUtils)
        every { PolarFileUtils.listFiles(any(), any(), any(), any(), any()) } returns flowOf()
        try {
            api.deleteStoredDeviceData(deviceId, PolarBleApi.PolarStoredDataType.SDLOGS, null)
        } finally {
            unmockkObject(PolarServiceClientUtils)
            unmockkObject(PolarFileUtils)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `deleteStoredDeviceData recovers unreadable AUTOS files but throws on failed downloads`() = runTest {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, _) = mockPsFtpConnection(deviceId)
        initCapabilityForFirmwareTest("H10", BlePolarDeviceCapabilitiesUtility.FileSystemType.POLAR_FILE_SYSTEM_V2, false)
        val folder = "/U/0/AUTOS/"
        val cutoff = LocalDate.of(2026, 2, 28)
        fun samples(month: Int, day: Int): ByteArray =
            fi.polar.remote.representation.protobuf.AutomaticSamples.PbAutomaticSampleSessions.newBuilder()
                .setDay(PbDate.newBuilder().setYear(2026).setMonth(month).setDay(day)).build().toByteArray()
        val names = (0..4).map { "AUTOS00$it.BPB" } + "UNRELATED.BPB"
        val files = names.zip(listOf(byteArrayOf(0x0A, 0x02, 0x08), byteArrayOf(), samples(2, 30), samples(3, 1), samples(2, 28), byteArrayOf())).toMap()
        val listing = PftpResponse.PbPFtpDirectory.newBuilder().apply {
            for (name in names) addEntries(PftpResponse.PbPFtpEntry.newBuilder().setName(name).setSize(10))
        }.build().toByteArray()
        val removed = mutableListOf<String>()
        val downloaded = mutableListOf<String>()
        val transferError = IllegalStateException("Transfer failed")
        var failDownload = false
        coEvery { client.request(any()) } coAnswers {
            val request = PftpRequest.PbPFtpOperation.parseFrom(firstArg<ByteArray>())
            val data = when {
                request.command == PftpRequest.PbPFtpOperation.Command.REMOVE -> {
                    removed.add(request.path)
                    byteArrayOf()
                }
                request.path == folder -> listing
                else -> {
                    downloaded.add(request.path)
                    if (failDownload) throw transferError
                    files.getValue(request.path.removePrefix(folder))
                }
            }
            ByteArrayOutputStream().apply { write(data) }
        }
        try {
            api.deleteStoredDeviceData(deviceId, PolarBleApi.PolarStoredDataType.AUTO_SAMPLE, cutoff)
            Assert.assertEquals(names.take(5).map { folder + it }, downloaded)
            Assert.assertEquals(listOf(0, 1, 2, 4).map { folder + names[it] }, removed)

            removed.clear()
            downloaded.clear()
            failDownload = true
            val error = Assert.assertThrows(Exception::class.java) {
                runBlocking { api.deleteStoredDeviceData(deviceId, PolarBleApi.PolarStoredDataType.AUTO_SAMPLE, cutoff) }
            }
            Assert.assertSame(transferError, error.cause)
            Assert.assertEquals(listOf(folder + names.first()), downloaded)
            Assert.assertTrue(removed.isEmpty())
        } finally {
            unmockkObject(PolarServiceClientUtils)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `deleteTelemetryData completes without error when listFiles returns empty flow`() = runTest {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        mockkObject(PolarFileUtils)
        every { PolarFileUtils.listFiles(any(), any(), any(), any(), any()) } returns flowOf()
        try {
            api.deleteTelemetryData(deviceId)
        } finally {
            unmockkObject(PolarFileUtils)
        }
    }

    @Test
    fun `getUserPhysicalConfiguration throws PolarServiceNotAvailable when session not found`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_FILE_TRANSFER))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPsFtpClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.getUserPhysicalConfiguration(deviceId) }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `setAutomaticOHRMeasurementEnabled throws PolarServiceNotAvailable when session not found`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPsFtpClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.setAutomaticOHRMeasurementEnabled(deviceId, true) }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `setAutomaticOHRMeasurementEnabled completes without error when device responds successfully`() = runTest {
        val deviceId = "E123456F"
        val deviceType = "ignite3"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, session) = mockPsFtpConnection(deviceId)
        every { session.polarDeviceType } returns deviceType
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.POLAR_FILE_SYSTEM_V2, false)
        coEvery { client.request(any()) } returns buildValidUserDeviceSettingsBytes()
        every { client.write(any(), any()) } returns flowOf(1L)
        try {
            api.setAutomaticOHRMeasurementEnabled(deviceId, enabled = true)
        } finally {
            unmockkObject(PolarServiceClientUtils)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `setAutomaticOHRMeasurementEnabled with disabled=false completes without error`() = runTest {
        val deviceId = "E123456F"
        val deviceType = "ignite3"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, session) = mockPsFtpConnection(deviceId)
        every { session.polarDeviceType } returns deviceType
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.POLAR_FILE_SYSTEM_V2, false)
        coEvery { client.request(any()) } returns buildValidUserDeviceSettingsBytes()
        every { client.write(any(), any()) } returns flowOf(1L)
        try {
            api.setAutomaticOHRMeasurementEnabled(deviceId, enabled = false)
        } finally {
            unmockkObject(PolarServiceClientUtils)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `setAutomaticTrainingDetectionSettings throws PolarServiceNotAvailable when session not found`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPsFtpClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.setAutomaticTrainingDetectionSettings(deviceId, true, 2, 60) }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `setAutomaticTrainingDetectionSettings completes without error when device responds successfully`() = runTest {
        val deviceId = "E123456F"
        val deviceType = "ignite3"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_DEVICE_CONTROL))
        val (client, session) = mockPsFtpConnection(deviceId)
        every { session.polarDeviceType } returns deviceType
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.POLAR_FILE_SYSTEM_V2, false)
        coEvery { client.request(any()) } returns buildValidUserDeviceSettingsBytes()
        every { client.write(any(), any()) } returns flowOf(1L)
        try {
            api.setAutomaticTrainingDetectionSettings(deviceId, mode = true, sensitivity = 2, minimumDuration = 60)
        } finally {
            unmockkObject(PolarServiceClientUtils)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `observeSleepRecordingState throws PolarServiceNotAvailable when session not found`() = runTest {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_SLEEP_DATA))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.fetchSession(deviceId, any()) } returns null
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.observeSleepRecordingState(deviceId).take(1).toList() }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `observeSleepRecordingState throws PolarServiceNotAvailable when device does not support activity data`() = runTest {
        val deviceId = "E123456F"
        val deviceType = "h10"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_SLEEP_DATA))
        val session = mockk<BleDeviceSession>()
        every { session.polarDeviceType } returns deviceType
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.fetchSession(deviceId, any()) } returns session
        val config = BlePolarDeviceCapabilitiesUtility.DeviceCapabilitiesConfig(
            version = "test",
            devices = mapOf(deviceType to BlePolarDeviceCapabilitiesUtility.DeviceCapabilities(activityDataSupported = false)),
            defaults = BlePolarDeviceCapabilitiesUtility.DefaultsSection(activityDataSupported = false)
        )
        BlePolarDeviceCapabilitiesUtility::class.java.getDeclaredField("initialized").also { it.isAccessible = true }.setBoolean(null, true)
        BlePolarDeviceCapabilitiesUtility::class.java.getDeclaredField("config").also { it.isAccessible = true }.set(null, config)
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.observeSleepRecordingState(deviceId).take(1).toList() }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `listExercises throws PolarServiceNotAvailable when session not found`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_H10_EXERCISE_RECORDING))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPsFtpClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.listExercises(deviceId).take(1).toList() }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `removeExercise throws PolarBleSdkInternalException for V2 filesystem device`() {
        val deviceId = "E123456F"
        val deviceType = "ignite3"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_H10_EXERCISE_RECORDING))
        val (_, session) = mockPsFtpConnection(deviceId)
        every { session.polarDeviceType } returns deviceType
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.POLAR_FILE_SYSTEM_V2, false)
        val entry = PolarExerciseEntry("/U/0/20240101/E/000001/SAMPLES.BPB", LocalDateTime.of(2024, 1, 1, 0, 0), "2024010100000")
        try {
            Assert.assertThrows(PolarBleSdkInternalException::class.java) {
                runBlocking { api.removeExercise(deviceId, entry) }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `removeExercise sends REMOVE request for H10 filesystem device`() = runTest {
        val deviceId = "E123456F"
        val deviceType = "H10"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_H10_EXERCISE_RECORDING))
        val (client, session) = mockPsFtpConnection(deviceId)
        every { session.polarDeviceType } returns deviceType
        initCapabilityForFirmwareTest(deviceType, BlePolarDeviceCapabilitiesUtility.FileSystemType.H10_FILE_SYSTEM, true)
        val capturedRequests = mutableListOf<ByteArray>()
        coEvery { client.request(capture(capturedRequests)) } returns ByteArrayOutputStream()
        val entryPath = "/00/SAMPLES.BPB"
        val entry = PolarExerciseEntry(entryPath, LocalDateTime.of(2024, 1, 1, 0, 0), "2024010100000")
        try {
            api.removeExercise(deviceId, entry)
            Assert.assertEquals(1, capturedRequests.size)
            val op = PftpRequest.PbPFtpOperation.parseFrom(capturedRequests[0])
            Assert.assertEquals(PftpRequest.PbPFtpOperation.Command.REMOVE, op.command)
            Assert.assertEquals(entryPath, op.path)
        } finally {
            unmockkObject(PolarServiceClientUtils)
            resetCapabilityUtilityState()
        }
    }

    @Test
    fun `getSpo2TestData throws PolarServiceNotAvailable when session not found`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_SPO2_TEST_DATA))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPsFtpClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.getSpo2TestData(deviceId, LocalDate.of(2024, 3, 1), LocalDate.of(2024, 3, 7)) }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `getOfflineRecordingStatus throws PolarServiceNotAvailable when PMD session not found`() {
        val deviceId = "E123456F"
        val api = BDBleApiImpl.getInstance(context, setOf(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_OFFLINE_RECORDING))
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.sessionPmdClientReady(deviceId, any()) } throws PolarServiceNotAvailable()
        try {
            Assert.assertThrows(PolarServiceNotAvailable::class.java) {
                runBlocking { api.getOfflineRecordingStatus(deviceId) }
            }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }

    @Test
    fun `prepareFirmwareUpdate_retriesQuery_whenDeviceRepliesTryAgain`() = runTest {
        // Arrange
        val api = BDBleApiImpl.getInstance(context, emptySet())
        val client = mockk<BlePsFtpClient>()
        var calls = 0
        coEvery { client.query(any(), any()) } answers {
            calls++
            if (calls < 3) throw BlePsFtpUtils.PftpResponseError("Request failed", 2)
            ByteArrayOutputStream()
        }

        // Act
        api.prepareFirmwareUpdate(client, "SYSUPDAT.IMG", maxAttempts = 5, retryDelayMs = 10L)

        // Assert
        Assert.assertEquals(3, calls)
    }

    @Test
    fun `prepareFirmwareUpdate_throwsError_whenTryAgainAttemptsExhausted`() = runTest {
        // Arrange
        val api = BDBleApiImpl.getInstance(context, emptySet())
        val client = mockk<BlePsFtpClient>()
        var calls = 0
        coEvery { client.query(any(), any()) } answers {
            calls++
            throw BlePsFtpUtils.PftpResponseError("Request failed", 2)
        }

        // Act
        val error = runCatching { api.prepareFirmwareUpdate(client, "SYSUPDAT.IMG", maxAttempts = 3, retryDelayMs = 10L) }.exceptionOrNull()

        // Assert
        Assert.assertTrue(error is BlePsFtpUtils.PftpResponseError)
        Assert.assertEquals(3, calls)
    }

    @Test
    fun `prepareFirmwareUpdate_doesNotRetry_whenErrorIsNotTryAgain`() = runTest {
        // Arrange
        val api = BDBleApiImpl.getInstance(context, emptySet())
        val client = mockk<BlePsFtpClient>()
        var calls = 0
        coEvery { client.query(any(), any()) } answers {
            calls++
            throw IllegalStateException("fail")
        }

        // Act
        val error = runCatching { api.prepareFirmwareUpdate(client, "SYSUPDAT.IMG", maxAttempts = 5, retryDelayMs = 10L) }.exceptionOrNull()

        // Assert
        Assert.assertTrue(error is IllegalStateException)
        Assert.assertEquals(1, calls)
    }

    @Test
    fun `prepareFirmwareUpdate_rethrowsCancellation_whenQueryIsCancelled`() = runTest {
        // Arrange
        val api = BDBleApiImpl.getInstance(context, emptySet())
        val client = mockk<BlePsFtpClient>()
        var calls = 0
        coEvery { client.query(any(), any()) } answers {
            calls++
            throw CancellationException("cancelled")
        }

        // Act
        val error = runCatching { api.prepareFirmwareUpdate(client, "SYSUPDAT.IMG", maxAttempts = 5, retryDelayMs = 10L) }.exceptionOrNull()

        // Assert
        Assert.assertTrue(error is CancellationException)
        Assert.assertEquals(1, calls)
    }

    @Test
    fun `writeFirmwareToDevice_throwsInterrupted_whenDisconnectedBeforeAllBytesWritten`() = runTest {
        // Arrange
        val api = BDBleApiImpl.getInstance(context, emptySet())
        val client = mockk<BlePsFtpClient>()
        coEvery { client.query(any(), any()) } returns ByteArrayOutputStream()
        every { client.write(any(), any()) } returns flow {
            emit(50L)
            throw BleDisconnected()
        }

        // Act
        val error = runCatching {
            api.writeFirmwareToDevice(mockk(relaxed = true), client, listOf("SYSUPDAT.IMG" to ByteArray(100)))
        }.exceptionOrNull()

        // Assert
        Assert.assertTrue(error is BDBleApiImpl.FirmwareWriteInterruptedException)
    }

    @Test
    fun `writeFirmwareToDevice_rethrowsDisconnect_whenAllBytesWritten`() = runTest {
        // Arrange
        val api = BDBleApiImpl.getInstance(context, emptySet())
        val client = mockk<BlePsFtpClient>()
        coEvery { client.query(any(), any()) } returns ByteArrayOutputStream()
        every { client.write(any(), any()) } returns flow {
            emit(100L)
            throw BleDisconnected()
        }

        // Act
        val error = runCatching {
            api.writeFirmwareToDevice(mockk(relaxed = true), client, listOf("SYSUPDAT.IMG" to ByteArray(100)))
        }.exceptionOrNull()

        // Assert
        Assert.assertTrue(error is BleDisconnected)
    }

    @Test
    fun `waitDeviceSessionWithPftpToOpen_reopensConnection_whenSessionIsClosed`() = runTest {
        // Arrange
        val (api, listener) = mockConnectionListener()
        val session = mockConnectionSession("12345678", "AA:BB:CC:00:00:01")
        mockkObject(PolarServiceClientUtils)
        every { PolarServiceClientUtils.fetchSession(any(), any()) } returns session
        var calls = 0
        every { PolarServiceClientUtils.sessionPsFtpClientReady(any(), any()) } answers {
            if (++calls == 1) throw PolarServiceNotAvailable()
            mockk(relaxed = true)
        }

        try {
            // Act
            api.waitDeviceSessionWithPftpToOpen("12345678", 60L, pollIntervalMs = 1L)

            // Assert
            verify(exactly = 1) { listener.openSessionDirect(session) }
        } finally {
            unmockkObject(PolarServiceClientUtils)
        }
    }
}

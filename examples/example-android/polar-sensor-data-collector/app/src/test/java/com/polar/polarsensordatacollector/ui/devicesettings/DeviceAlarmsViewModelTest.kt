package com.polar.polarsensordatacollector.ui.devicesettings

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import com.polar.polarsensordatacollector.R
import com.polar.polarsensordatacollector.repository.PolarDeviceRepository
import com.polar.polarsensordatacollector.repository.PolarDeviceRepository.SdkFeaturesReadyEvent
import com.polar.polarsensordatacollector.repository.ResultOfRequest
import com.polar.polarsensordatacollector.ui.landing.ONLINE_OFFLINE_KEY_DEVICE_ID
import com.polar.polarsensordatacollector.ui.utils.MessageUiState
import com.polar.sdk.api.PolarBleApi.PolarBleSdkFeature
import com.polar.sdk.api.errors.PolarDeviceDisconnected
import com.polar.sdk.api.errors.PolarDeviceNotConnected
import com.polar.sdk.api.errors.PolarDeviceNotFound
import com.polar.sdk.api.errors.PolarOperationNotSupported
import com.polar.sdk.api.errors.PolarServiceNotAvailable
import com.polar.sdk.api.model.alarm.POLAR_ALARM_MAX_COUNT
import com.polar.sdk.api.model.alarm.PolarAlarm
import com.polar.sdk.api.model.alarm.PolarAlarmConfig
import com.polar.sdk.api.model.alarm.PolarAlarmRepeat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalTime

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
internal class DeviceAlarmsViewModelTest {

    private val deviceId = "A1B2C3"
    private val config = PolarAlarmConfig(enabled = true, time = LocalTime.of(7, 30), repeat = PolarAlarmRepeat.Daily)
    private val application: Application = ApplicationProvider.getApplicationContext()
    private val repository = mockk<PolarDeviceRepository>()
    private val featuresReady = MutableStateFlow(SdkFeaturesReadyEvent())
    private val alarmEvents = MutableSharedFlow<List<PolarAlarm>>()

    private fun alarm(id: Int, hour: Int = 7) = PolarAlarm(id, true, LocalTime.of(hour, 0), PolarAlarmRepeat.Once)

    private fun viewModel(state: Map<String, Any?> = mapOf(ONLINE_OFFLINE_KEY_DEVICE_ID to deviceId)) =
        DeviceAlarmsViewModel(repository, SavedStateHandle(state), application)

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        every { repository.sdkFeaturesReady } returns featuresReady
        every { repository.observeAlarms(deviceId) } returns alarmEvents
        coEvery { repository.isAlarmApiAvailable(deviceId) } returns true
        coEvery { repository.addAlarm(deviceId, config) } returns ResultOfRequest.Success()
        coEvery { repository.editAlarm(deviceId, 3, config) } returns ResultOfRequest.Success()
        coEvery { repository.removeAlarm(deviceId, 3) } returns ResultOfRequest.Success()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `init throws when identifier is missing from saved state`() {
        // Act
        val thrown = runCatching { viewModel(emptyMap()) }.exceptionOrNull()

        // Assert
        assertTrue(thrown is Exception)
    }

    @Test
    fun `alarmsAvailable is false when no features are ready`() {
        // Arrange
        val viewModel = viewModel()

        // Assert
        assertFalse(viewModel.alarmsAvailable.value)
    }

    @Test
    fun `alarmsAvailable is true when alarm feature is ready and device lists alarm service`() {
        // Arrange
        val viewModel = viewModel()

        // Act
        featuresReady.value = SdkFeaturesReadyEvent(deviceId, listOf(PolarBleSdkFeature.FEATURE_POLAR_ALARM))

        // Assert
        assertTrue(viewModel.alarmsAvailable.value)
    }

    @Test
    fun `alarmsAvailable is false when device does not list alarm service`() {
        // Arrange
        coEvery { repository.isAlarmApiAvailable(deviceId) } returns false
        val viewModel = viewModel()

        // Act
        featuresReady.value = SdkFeaturesReadyEvent(deviceId, listOf(PolarBleSdkFeature.FEATURE_POLAR_ALARM))

        // Assert
        assertFalse(viewModel.alarmsAvailable.value)
    }

    @Test
    fun `alarmsAvailable is false when alarm feature is not ready`() {
        // Arrange
        val viewModel = viewModel()

        // Act
        featuresReady.value = SdkFeaturesReadyEvent(deviceId, listOf(PolarBleSdkFeature.FEATURE_POLAR_SLEEP_DATA))

        // Assert
        assertFalse(viewModel.alarmsAvailable.value)
    }

    @Test
    fun `alarmsAvailable ignores features of another device`() {
        // Arrange
        val viewModel = viewModel()

        // Act
        featuresReady.value = SdkFeaturesReadyEvent("OTHER", listOf(PolarBleSdkFeature.FEATURE_POLAR_ALARM))

        // Assert
        assertFalse(viewModel.alarmsAvailable.value)
    }

    @Test
    fun `alarmsAvailable becomes false when alarm feature is no longer ready`() {
        // Arrange
        val viewModel = viewModel()
        featuresReady.value = SdkFeaturesReadyEvent(deviceId, listOf(PolarBleSdkFeature.FEATURE_POLAR_ALARM))

        // Act
        featuresReady.value = SdkFeaturesReadyEvent(deviceId, emptyList())

        // Assert
        assertFalse(viewModel.alarmsAvailable.value)
    }

    @Test
    fun `uiState is not observing and cannot add when observing has not started`() {
        // Arrange
        val viewModel = viewModel()

        // Assert
        assertEquals(DeviceAlarmsUiState(), viewModel.uiState.value)
        assertFalse(viewModel.uiState.value.canAdd)
    }

    @Test
    fun `startObservingAlarms marks state observing and not loaded when no alarms have arrived`() {
        // Arrange
        val viewModel = viewModel()

        // Act
        viewModel.startObservingAlarms()

        // Assert
        assertEquals(DeviceAlarmsUiState(isObserving = true), viewModel.uiState.value)
        assertFalse(viewModel.uiState.value.canAdd)
    }

    @Test
    fun `startObservingAlarms is loaded and can add when no event arrives within the wait`() = runTest {
        // Arrange
        val viewModel = viewModel()
        viewModel.startObservingAlarms()

        // Act
        advanceTimeBy(3_001)

        // Assert
        assertEquals(DeviceAlarmsUiState(emptyList(), isObserving = true, isLoaded = true), viewModel.uiState.value)
        assertTrue(viewModel.uiState.value.canAdd)
    }

    @Test
    fun `startObservingAlarms is not loaded when the wait has not passed`() = runTest {
        // Arrange
        val viewModel = viewModel()
        viewModel.startObservingAlarms()

        // Act
        advanceTimeBy(2_999)

        // Assert
        assertFalse(viewModel.uiState.value.isLoaded)
    }

    @Test
    fun `startObservingAlarms keeps event alarms when the wait passes after the event`() = runTest {
        // Arrange
        val viewModel = viewModel()
        viewModel.startObservingAlarms()
        alarmEvents.emit(listOf(alarm(1)))

        // Act
        advanceTimeBy(3_001)

        // Assert
        assertEquals(listOf(alarm(1)), viewModel.uiState.value.alarms)
    }

    @Test
    fun `startObservingAlarms does not load when observing fails`() = runTest {
        // Arrange
        every { repository.observeAlarms(deviceId) } returns flow { throw PolarOperationNotSupported() }
        val viewModel = viewModel()
        viewModel.startObservingAlarms()

        // Act
        advanceTimeBy(3_001)

        // Assert
        assertEquals(DeviceAlarmsUiState(), viewModel.uiState.value)
    }

    @Test
    fun `startObservingAlarms shows alarms of device when alarm list arrives`() = runTest {
        // Arrange
        val viewModel = viewModel()
        viewModel.startObservingAlarms()

        // Act
        alarmEvents.emit(listOf(alarm(0), alarm(1)))

        // Assert
        assertEquals(DeviceAlarmsUiState(listOf(alarm(0), alarm(1)), isObserving = true, isLoaded = true), viewModel.uiState.value)
        assertTrue(viewModel.uiState.value.canAdd)
    }

    @Test
    fun `startObservingAlarms follows changes when device sends a new alarm list`() = runTest {
        // Arrange
        val viewModel = viewModel()
        viewModel.startObservingAlarms()
        alarmEvents.emit(listOf(alarm(0)))

        // Act
        alarmEvents.emit(emptyList())

        // Assert
        assertEquals(DeviceAlarmsUiState(emptyList(), isObserving = true, isLoaded = true), viewModel.uiState.value)
    }

    @Test
    fun `canAdd is false when device has maximum number of alarms`() = runTest {
        // Arrange
        val viewModel = viewModel()
        viewModel.startObservingAlarms()

        // Act
        alarmEvents.emit((0 until POLAR_ALARM_MAX_COUNT).map { alarm(it) })

        // Assert
        assertFalse(viewModel.uiState.value.canAdd)
    }

    @Test
    fun `canAdd is false when a modification is in progress`() = runTest {
        // Arrange
        val viewModel = viewModel()
        viewModel.startObservingAlarms()
        alarmEvents.emit(emptyList())
        val pending = CompletableDeferred<ResultOfRequest<Nothing>>()
        coEvery { repository.addAlarm(deviceId, config) } coAnswers { pending.await() }

        // Act
        viewModel.addAlarm(config)

        // Assert
        assertTrue(viewModel.uiState.value.isBusy)
        assertFalse(viewModel.uiState.value.canAdd)
        pending.complete(ResultOfRequest.Success())
        assertFalse(viewModel.uiState.value.isBusy)
        assertTrue(viewModel.uiState.value.canAdd)
    }

    @Test
    fun `startObservingAlarms resets state when it is started again`() = runTest {
        // Arrange
        val viewModel = viewModel()
        viewModel.startObservingAlarms()
        alarmEvents.emit(listOf(alarm(0)))

        // Act
        viewModel.startObservingAlarms()

        // Assert
        assertEquals(DeviceAlarmsUiState(isObserving = true), viewModel.uiState.value)
    }

    @Test
    fun `startObservingAlarms observes only once when it is started again`() = runTest {
        // Arrange
        val viewModel = viewModel()
        viewModel.startObservingAlarms()
        viewModel.startObservingAlarms()

        // Act
        alarmEvents.emit(listOf(alarm(2)))

        // Assert
        assertEquals(1, alarmEvents.subscriptionCount.value)
        assertEquals(listOf(alarm(2)), viewModel.uiState.value.alarms)
    }

    @Test
    fun `stopObservingAlarms resets state and stops collecting when observing`() = runTest {
        // Arrange
        val viewModel = viewModel()
        viewModel.startObservingAlarms()
        alarmEvents.emit(listOf(alarm(0)))

        // Act
        viewModel.stopObservingAlarms()
        alarmEvents.emit(listOf(alarm(1)))

        // Assert
        assertEquals(DeviceAlarmsUiState(), viewModel.uiState.value)
        assertEquals(0, alarmEvents.subscriptionCount.value)
    }

    @Test
    fun `onCleared stops collecting when observing`() = runTest {
        // Arrange
        val viewModel = viewModel()
        viewModel.startObservingAlarms()

        // Act
        DeviceAlarmsViewModel::class.java.getDeclaredMethod("onCleared").also { it.isAccessible = true }.invoke(viewModel)

        // Assert
        assertEquals(0, alarmEvents.subscriptionCount.value)
    }

    @Test
    fun `startObservingAlarms shows error and resets state when observing fails`() = runTest {
        // Arrange
        every { repository.observeAlarms(deviceId) } returns flow { throw PolarOperationNotSupported() }
        val viewModel = viewModel()
        val errors = collectErrors(viewModel)

        // Act
        viewModel.startObservingAlarms()

        // Assert
        assertEquals(DeviceAlarmsUiState(), viewModel.uiState.value)
        assertError(R.string.device_alarms_observe_failed, R.string.device_alarms_not_supported, errors.single())
    }

    @Test
    fun `startObservingAlarms shows error message of exception when observing fails with other exception`() = runTest {
        // Arrange
        every { repository.observeAlarms(deviceId) } returns flow { throw IllegalStateException("broken") }
        val viewModel = viewModel()
        val errors = collectErrors(viewModel)

        // Act
        viewModel.startObservingAlarms()

        // Assert
        assertEquals("broken", errors.single().description)
    }

    @Test
    fun `addAlarm sends alarm to device when called`() = runTest {
        // Arrange
        val viewModel = viewModel()
        val errors = collectErrors(viewModel)

        // Act
        viewModel.addAlarm(config)

        // Assert
        coVerify(exactly = 1) { repository.addAlarm(deviceId, config) }
        assertTrue(errors.isEmpty())
        assertFalse(viewModel.uiState.value.isBusy)
    }

    @Test
    fun `editAlarm sends alarm id and settings to device when called`() = runTest {
        // Arrange
        val viewModel = viewModel()
        val errors = collectErrors(viewModel)

        // Act
        viewModel.editAlarm(3, config)

        // Assert
        coVerify(exactly = 1) { repository.editAlarm(deviceId, 3, config) }
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `removeAlarm sends alarm id to device when called`() = runTest {
        // Arrange
        val viewModel = viewModel()
        val errors = collectErrors(viewModel)

        // Act
        viewModel.removeAlarm(3)

        // Assert
        coVerify(exactly = 1) { repository.removeAlarm(deviceId, 3) }
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `addAlarm shows add failed error when device request fails`() = runTest {
        // Arrange
        coEvery { repository.addAlarm(deviceId, config) } returns ResultOfRequest.Failure("rejected", null)
        val viewModel = viewModel()
        val errors = collectErrors(viewModel)

        // Act
        viewModel.addAlarm(config)

        // Assert
        assertEquals(application.getString(R.string.device_alarms_add_failed), errors.single().header)
        assertEquals("rejected", errors.single().description)
        assertFalse(viewModel.uiState.value.isBusy)
    }

    @Test
    fun `editAlarm shows edit failed error when device request fails`() = runTest {
        // Arrange
        coEvery { repository.editAlarm(deviceId, 3, config) } returns ResultOfRequest.Failure("rejected", null)
        val viewModel = viewModel()
        val errors = collectErrors(viewModel)

        // Act
        viewModel.editAlarm(3, config)

        // Assert
        assertEquals(application.getString(R.string.device_alarms_edit_failed), errors.single().header)
    }

    @Test
    fun `removeAlarm shows remove failed error when device request fails`() = runTest {
        // Arrange
        coEvery { repository.removeAlarm(deviceId, 3) } returns ResultOfRequest.Failure("rejected", null)
        val viewModel = viewModel()
        val errors = collectErrors(viewModel)

        // Act
        viewModel.removeAlarm(3)

        // Assert
        assertEquals(application.getString(R.string.device_alarms_remove_failed), errors.single().header)
    }

    @Test
    fun `addAlarm describes operation not supported when device has no alarm support`() =
        verifyDescription(PolarOperationNotSupported(), application.getString(R.string.device_alarms_not_supported))

    @Test
    fun `addAlarm describes service not found when psftp service is not available`() =
        verifyDescription(PolarServiceNotAvailable(), application.getString(R.string.user_device_settings_service_not_found))

    @Test
    fun `addAlarm describes session not found when device is not found`() =
        verifyDescription(PolarDeviceNotFound(), application.getString(R.string.user_device_settings_device_session_not_found))

    @Test
    fun `addAlarm describes not connected when device is not connected`() =
        verifyDescription(PolarDeviceNotConnected(), application.getString(R.string.user_device_settings_device_not_connected))

    @Test
    fun `addAlarm describes not connected when device is disconnected`() =
        verifyDescription(PolarDeviceDisconnected(), application.getString(R.string.user_device_settings_device_not_connected))

    @Test
    fun `addAlarm describes message of exception when error is not a known sdk error`() =
        verifyDescription(IllegalArgumentException("bad time"), "bad time")

    @Test
    fun `addAlarm describes result message when exception has no message`() =
        verifyDescription(IllegalArgumentException(), "failure message")

    @Test
    fun `addAlarm describes result message when failure has no exception`() =
        verifyDescription(null, "failure message")

    private fun verifyDescription(error: Throwable?, expected: String) = runTest {
        // Arrange
        coEvery { repository.addAlarm(deviceId, config) } returns ResultOfRequest.Failure("failure message", error)
        val viewModel = viewModel()
        val errors = collectErrors(viewModel)

        // Act
        viewModel.addAlarm(config)

        // Assert
        assertEquals(expected, errors.single().description)
    }

    private fun TestScope.collectErrors(viewModel: DeviceAlarmsViewModel): List<MessageUiState> {
        val errors = mutableListOf<MessageUiState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiShowError.toList(errors) }
        return errors
    }

    private fun assertError(header: Int, description: Int, error: MessageUiState) {
        assertEquals(application.getString(header), error.header)
        assertEquals(application.getString(description), error.description)
    }
}

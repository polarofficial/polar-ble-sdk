package com.polar.polarsensordatacollector.ui.landing

import android.os.Bundle
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.NavController
import androidx.navigation.NavDirections
import androidx.navigation.Navigation
import com.polar.androidcommunications.api.ble.model.gatt.client.ChargeState
import com.polar.polarsensordatacollector.R
import com.polar.polarsensordatacollector.testutil.HiltTestSupport
import com.polar.sdk.api.PolarBleApi.PolarBleSdkFeature
import com.polar.sdk.api.PolarBleApi.PolarDeviceDataType
import com.polar.sdk.api.PolarBleApiCallbackProvider
import com.polar.sdk.impl.BDBleApiImpl
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class OfflineRecFragmentTest {

    class ParentFragment : Fragment() {
        override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
            FrameLayout(requireContext()).apply { id = CONTAINER_ID }
    }

    private val deviceId = "dev1"
    private val callback = slot<PolarBleApiCallbackProvider>()
    private val navController = mockk<NavController>(relaxed = true)
    private lateinit var api: BDBleApiImpl

    @Before
    fun setUp() {
        api = HiltTestSupport.install()
        every { api.setApiCallback(capture(callback)) } returns Unit
        coEvery { api.getOfflineRecordingStatus(deviceId) } returns emptyList()
    }

    @After
    fun tearDown() {
        HiltTestSupport.uninstall()
    }

    private fun launch(vararg types: PolarDeviceDataType): OfflineRecFragment {
        val parent = ParentFragment()
        HiltTestSupport.host(parent)
        val child = OfflineRecFragment()
        child.arguments = Bundle().apply { putString(ONLINE_OFFLINE_KEY_DEVICE_ID, deviceId) }
        parent.childFragmentManager.beginTransaction().add(CONTAINER_ID, child).commitNow()
        HiltTestSupport.awaitUntil { child.view != null }
        Navigation.setViewNavController(child.requireView(), navController)
        coEvery { api.getAvailableOfflineRecordingDataTypes(deviceId) } returns types.toSet()
        callback.captured.bleSdkFeaturesReadiness(
            deviceId,
            listOf(PolarBleSdkFeature.FEATURE_POLAR_OFFLINE_RECORDING),
            emptyList()
        )
        return child
    }

    private fun View.section(id: Int): View = findViewById(id)

    private fun View.startStop(sectionId: Int): Button =
        section(sectionId).findViewById(R.id.offline_recording_controls_start_stop_button)

    private fun View.startSelected(): Button = findViewById(R.id.offline_recording_button)

    private fun awaitEnabled(fragment: OfflineRecFragment) {
        HiltTestSupport.awaitUntil {
            fragment.requireView().startSelected().isEnabled &&
                fragment.requireView().startSelected().text == fragment.getString(R.string.start_selected)
        }
    }

    @Test
    fun `sections show only available types when offline types are received`() {
        // Act
        val fragment = launch(PolarDeviceDataType.HR, PolarDeviceDataType.ACC)

        // Assert
        val root = fragment.requireView()
        HiltTestSupport.awaitUntil { root.section(R.id.hr_status_and_settings).visibility == View.VISIBLE }
        assertEquals(View.VISIBLE, root.section(R.id.acc_status_and_settings).visibility)
        assertEquals(View.GONE, root.section(R.id.ecg_status_and_settings).visibility)
        assertEquals("HR", root.section(R.id.hr_status_and_settings).findViewById<TextView>(R.id.offline_recording_controls_header).text)
        assertEquals(
            View.GONE,
            root.section(R.id.hr_status_and_settings).findViewById<Button>(R.id.offline_recording_controls_settings_button).visibility
        )
    }

    @Test
    fun `start selected button is disabled when status is fetching`() {
        // Act
        val fragment = launch()

        // Assert
        val button = fragment.requireView().startSelected()
        assertFalse(button.isEnabled)
    }

    @Test
    fun `start button starts recording when feature start is clicked`() {
        // Arrange
        val fragment = launch(PolarDeviceDataType.HR)
        awaitEnabled(fragment)

        // Act
        fragment.requireView().startStop(R.id.hr_status_and_settings).performClick()

        // Assert
        HiltTestSupport.awaitUntil {
            runCatching { coVerify { api.startOfflineRecording(deviceId, PolarDeviceDataType.HR, null, any()) } }.isSuccess
        }
    }

    @Test
    fun `start stop button shows stop when feature is recording`() {
        // Arrange
        coEvery { api.getOfflineRecordingStatus(deviceId) } returns listOf(PolarDeviceDataType.HR)

        // Act
        val fragment = launch(PolarDeviceDataType.HR)
        awaitEnabled(fragment)

        // Assert
        val root = fragment.requireView()
        assertEquals(fragment.getString(R.string.stop_uppercase), root.startStop(R.id.hr_status_and_settings).text)
        val checkBox = root.section(R.id.hr_status_and_settings).findViewById<CheckBox>(R.id.offline_recording_controls_select_check_box)
        assertTrue(checkBox.isChecked)
        assertFalse(checkBox.isEnabled)
    }

    @Test
    fun `refresh retains button labels until current status is available`() {
        // Arrange
        coEvery { api.getOfflineRecordingStatus(deviceId) } returns listOf(PolarDeviceDataType.HR)
        val fragment = launch(PolarDeviceDataType.HR)
        awaitEnabled(fragment)
        val manager = fragment.requireParentFragment().childFragmentManager
        manager.beginTransaction().setMaxLifecycle(fragment, Lifecycle.State.STARTED).commitNow()

        val requestStarted = CompletableDeferred<Unit>()
        val finishRequest = CompletableDeferred<Unit>()
        coEvery { api.getOfflineRecordingStatus(deviceId) } coAnswers {
            requestStarted.complete(Unit)
            finishRequest.await()
            emptyList()
        }
        // Act
        manager.beginTransaction().setMaxLifecycle(fragment, Lifecycle.State.RESUMED).commitNow()
        HiltTestSupport.awaitUntil { requestStarted.isCompleted && !fragment.requireView().startSelected().isEnabled }

        fun assertRefreshing(root: View) {
            assertEquals(fragment.getString(R.string.start_selected), root.startSelected().text)
            assertFalse(root.startSelected().isEnabled)
            assertEquals(fragment.getString(R.string.stop_uppercase), root.startStop(R.id.hr_status_and_settings).text)
            assertFalse(root.startStop(R.id.hr_status_and_settings).isEnabled)
            val checkBox = root.section(R.id.hr_status_and_settings).findViewById<CheckBox>(R.id.offline_recording_controls_select_check_box)
            assertTrue(checkBox.isChecked)
            assertFalse(checkBox.isEnabled)
        }

        // Assert
        assertRefreshing(fragment.requireView())
        manager.beginTransaction().detach(fragment).commitNow()
        manager.beginTransaction().attach(fragment).commitNow()
        HiltTestSupport.awaitUntil {
            fragment.view != null &&
                fragment.requireView().startStop(R.id.hr_status_and_settings).text == fragment.getString(R.string.stop_uppercase) &&
                !fragment.requireView().startSelected().isEnabled
        }
        assertRefreshing(fragment.requireView())

        finishRequest.complete(Unit)
        HiltTestSupport.awaitUntil {
            val root = fragment.requireView()
            root.startSelected().isEnabled && root.startStop(R.id.hr_status_and_settings).text == fragment.getString(R.string.start_uppercase)
        }
    }

    @Test
    fun `recreated tab keeps settings and start selected disabled until resume refresh finishes`() {
        // Arrange
        val fragment = launch(PolarDeviceDataType.ACC)
        awaitEnabled(fragment)
        val manager = fragment.requireParentFragment().childFragmentManager
        // Act and Assert
        manager.beginTransaction().setMaxLifecycle(fragment, Lifecycle.State.STARTED).commitNow()
        assertFalse(fragment.requireView().startSelected().isEnabled)
        assertFalse(fragment.requireView().section(R.id.acc_status_and_settings)
            .findViewById<Button>(R.id.offline_recording_controls_settings_button).isEnabled)
        manager.beginTransaction().detach(fragment).commitNow()
        manager.beginTransaction().attach(fragment).commitNow()

        val root = fragment.requireView()
        val settings = root.section(R.id.acc_status_and_settings)
            .findViewById<Button>(R.id.offline_recording_controls_settings_button)
        assertFalse(root.startSelected().isEnabled)
        assertFalse(settings.isEnabled)
        HiltTestSupport.awaitUntil { root.startSelected().text == fragment.getString(R.string.start_selected) }
        assertFalse(root.startSelected().isEnabled)
        assertFalse(settings.isEnabled)

        val requestStarted = CompletableDeferred<Unit>()
        val finishRequest = CompletableDeferred<Unit>()
        coEvery { api.getOfflineRecordingStatus(deviceId) } coAnswers {
            requestStarted.complete(Unit)
            finishRequest.await()
            emptyList()
        }
        manager.beginTransaction().setMaxLifecycle(fragment, Lifecycle.State.RESUMED).commitNow()
        assertFalse(root.startSelected().isEnabled)
        assertFalse(settings.isEnabled)
        HiltTestSupport.awaitUntil { requestStarted.isCompleted }
        assertFalse(root.startSelected().isEnabled)
        assertFalse(settings.isEnabled)

        finishRequest.complete(Unit)
        awaitEnabled(fragment)
        assertTrue(settings.isEnabled)
    }

    @Test
    fun `charger refresh keeps controls stable and guards actions until status is current`() {
        // Arrange
        val fragment = launch(PolarDeviceDataType.HR, PolarDeviceDataType.ACC)
        awaitEnabled(fragment)
        val viewModel = ViewModelProvider(
            fragment.requireParentFragment().viewModelStore,
            fragment.defaultViewModelProviderFactory,
            fragment.defaultViewModelCreationExtras
        ).get("OfflineRecordingViewModel_$deviceId", OfflineRecordingViewModel::class.java)
        val root = fragment.requireView()
        val hrButton = root.startStop(R.id.hr_status_and_settings)
        val hrCheckBox = root.section(R.id.hr_status_and_settings)
            .findViewById<CheckBox>(R.id.offline_recording_controls_select_check_box)
        val settings = root.section(R.id.acc_status_and_settings)
            .findViewById<Button>(R.id.offline_recording_controls_settings_button)
        val selectedTint = root.startSelected().backgroundTintList?.getColorForState(root.startSelected().drawableState, 0)
        val settingsTextColor = settings.currentTextColor
        hrCheckBox.isChecked = true

        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        coEvery { api.getOfflineRecordingStatus(deviceId) } coAnswers {
            started.complete(Unit)
            finish.await()
            emptyList()
        }
        // Act
        callback.captured.batteryChargingStatusReceived(deviceId, ChargeState.CHARGING)
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
        HiltTestSupport.awaitUntil { started.isCompleted }
        shadowOf(Looper.getMainLooper()).idle()

        // Assert
        assertTrue(root.startSelected().isEnabled)
        assertTrue(settings.isEnabled)
        assertTrue(hrButton.isEnabled)
        assertTrue(hrCheckBox.isChecked)
        assertEquals(selectedTint, root.startSelected().backgroundTintList?.getColorForState(root.startSelected().drawableState, 0))
        assertEquals(settingsTextColor, settings.currentTextColor)
        root.startSelected().performClick()
        hrButton.performClick()
        settings.performClick()
        assertEquals(fragment.getString(R.string.wait_for_status), ShadowToast.getTextOfLatestToast())
        coVerify(exactly = 0) { api.startOfflineRecording(deviceId, any(), any(), any()) }
        coVerify(exactly = 0) { api.requestOfflineRecordingSettings(deviceId, any()) }

        finish.complete(Unit)
        HiltTestSupport.awaitUntil { viewModel.uiOfflineRecordingState.value is OfflineRecordingUiState.Enabled }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(root.startSelected().isEnabled)
        assertTrue(settings.isEnabled)
        assertTrue(hrCheckBox.isChecked)

        val unplugStarted = CompletableDeferred<Unit>()
        val finishUnplug = CompletableDeferred<Unit>()
        coEvery { api.getOfflineRecordingStatus(deviceId) } coAnswers {
            unplugStarted.complete(Unit)
            finishUnplug.await()
            emptyList()
        }
        callback.captured.batteryChargingStatusReceived(deviceId, ChargeState.DISCHARGING_ACTIVE)
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
        HiltTestSupport.awaitUntil { unplugStarted.isCompleted }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(root.startSelected().isEnabled)
        assertTrue(settings.isEnabled)
        assertEquals(selectedTint, root.startSelected().backgroundTintList?.getColorForState(root.startSelected().drawableState, 0))
        assertEquals(settingsTextColor, settings.currentTextColor)
        assertTrue(hrCheckBox.isChecked)
        finishUnplug.complete(Unit)
        HiltTestSupport.awaitUntil { viewModel.uiOfflineRecordingState.value is OfflineRecordingUiState.Enabled }
        shadowOf(Looper.getMainLooper()).idle()
        root.startSelected().performClick()
        HiltTestSupport.awaitUntil {
            runCatching { coVerify { api.startOfflineRecording(deviceId, PolarDeviceDataType.HR, null, any()) } }.isSuccess
        }
    }

    @Test
    fun `background refresh updates the button when recording stops`() {
        // Arrange
        coEvery { api.getOfflineRecordingStatus(deviceId) } returns listOf(PolarDeviceDataType.PPI)
        val fragment = launch(PolarDeviceDataType.PPI)
        awaitEnabled(fragment)
        val viewModel = ViewModelProvider(
            fragment.requireParentFragment().viewModelStore,
            fragment.defaultViewModelProviderFactory,
            fragment.defaultViewModelCreationExtras
        ).get("OfflineRecordingViewModel_$deviceId", OfflineRecordingViewModel::class.java)
        val button = fragment.requireView().startStop(R.id.ppi_status_and_settings)
        assertEquals(fragment.getString(R.string.stop_uppercase), button.text)

        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        coEvery { api.getOfflineRecordingStatus(deviceId) } coAnswers {
            started.complete(Unit)
            finish.await()
            emptyList()
        }
        // Act
        viewModel.refreshOfflineRecordingStatus()
        HiltTestSupport.awaitUntil { started.isCompleted }
        shadowOf(Looper.getMainLooper()).idle()
        // Assert
        assertTrue(button.isEnabled)
        assertEquals(fragment.getString(R.string.stop_uppercase), button.text)

        finish.complete(Unit)
        HiltTestSupport.awaitUntil { button.text == fragment.getString(R.string.start_uppercase) }
        assertTrue(button.isEnabled)
    }

    @Test
    fun `stop button stops recording when feature is recording`() {
        // Arrange
        coEvery { api.getOfflineRecordingStatus(deviceId) } returns listOf(PolarDeviceDataType.HR)
        val fragment = launch(PolarDeviceDataType.HR)
        awaitEnabled(fragment)

        // Act
        fragment.requireView().startStop(R.id.hr_status_and_settings).performClick()

        // Assert
        HiltTestSupport.awaitUntil {
            runCatching { coVerify { api.stopOfflineRecording(deviceId, PolarDeviceDataType.HR) } }.isSuccess
        }
    }

    @Test
    fun `start selected button shows toast when nothing is selected`() {
        // Arrange
        val fragment = launch(PolarDeviceDataType.HR)
        awaitEnabled(fragment)

        // Act
        fragment.requireView().startSelected().performClick()

        // Assert
        assertEquals(fragment.getString(R.string.none_selected), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `start selected button starts checked features when clicked`() {
        // Arrange
        val fragment = launch(PolarDeviceDataType.HR, PolarDeviceDataType.PPI)
        awaitEnabled(fragment)
        val root = fragment.requireView()
        root.section(R.id.hr_status_and_settings)
            .findViewById<CheckBox>(R.id.offline_recording_controls_select_check_box).isChecked = true

        // Act
        root.startSelected().performClick()

        // Assert
        HiltTestSupport.awaitUntil {
            runCatching { coVerify { api.startOfflineRecording(deviceId, PolarDeviceDataType.HR, null, any()) } }.isSuccess
        }
        coVerify(exactly = 0) { api.startOfflineRecording(deviceId, PolarDeviceDataType.PPI, any(), any()) }
    }

    @Test
    fun `start selected button does not start derived measurement when only acc is selected`() {
        // Arrange
        val fragment = launch(PolarDeviceDataType.ACC)
        awaitEnabled(fragment)
        val root = fragment.requireView()
        root.section(R.id.acc_status_and_settings)
            .findViewById<CheckBox>(R.id.offline_recording_controls_select_check_box).isChecked = true

        // Act
        root.startSelected().performClick()

        // Assert
        coVerify(timeout = 5_000) { api.startOfflineRecording(deviceId, PolarDeviceDataType.ACC, any(), any()) }
        coVerify(exactly = 0) { api.startOfflineRecording(deviceId, PolarDeviceDataType.DERIVED_MEASUREMENT, any(), any()) }
    }

    @Test
    fun `navigation buttons navigate when clicked`() {
        // Arrange
        val fragment = launch(PolarDeviceDataType.HR)
        val root = fragment.requireView()

        // Act
        root.findViewById<Button>(R.id.get_offline_recordings_button).performClick()
        root.findViewById<Button>(R.id.set_offline_triggers_button).performClick()

        // Assert
        verify(exactly = 2) { navController.navigate(any<NavDirections>()) }
    }

    private companion object {
        const val CONTAINER_ID = 4242
    }
}

package com.polar.polarsensordatacollector.ui.landing

import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.View.GONE
import android.view.View.VISIBLE
import android.widget.Button
import android.widget.CheckBox
import android.widget.TextView
import android.widget.Toast
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.findNavController
import com.polar.polarsensordatacollector.R
import com.polar.polarsensordatacollector.ui.utils.DialogUtility.showAllSettingsDialog
import com.polar.polarsensordatacollector.ui.utils.showSnackBar
import com.polar.sdk.api.PolarBleApi.PolarDeviceDataType
import com.polar.sdk.api.model.PolarSensorSetting.SettingType
import dagger.hilt.android.AndroidEntryPoint
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.rx3.await

@AndroidEntryPoint
class OfflineRecFragment : Fragment(R.layout.fragment_offline_rec) {
    companion object {
        private const val TAG = "OfflineRecFragment"
        private const val INTENSITY_SELECTION_ENABLED_ALPHA = 1.0f
        private const val INTENSITY_SELECTION_DISABLED_ALPHA = 0.4f
    }

    private val offlineViewModel: OfflineRecordingViewModel by lazy {
        val deviceId = requireArguments().getString(ONLINE_OFFLINE_KEY_DEVICE_ID)
            ?: throw Exception("OfflineRecFragment has no deviceId")
        ViewModelProvider(
            store = requireParentFragment().viewModelStore,
            factory = defaultViewModelProviderFactory,
            defaultCreationExtras = defaultViewModelCreationExtras
        ).get("OfflineRecordingViewModel_$deviceId", OfflineRecordingViewModel::class.java)
    }

    private lateinit var hrStatusAndSettings: View
    private lateinit var accStatusAndSettings: View
    private lateinit var ecgStatusAndSettings: View
    private lateinit var ppgStatusAndSettings: View
    private lateinit var ppiStatusAndSettings: View
    private lateinit var magStatusAndSettings: View
    private lateinit var gyrStatusAndSettings: View
    private lateinit var pressureStatusAndSettings: View
    private lateinit var locStatusAndSettings: View
    private lateinit var temperatureStatusAndSettings: View
    private lateinit var skinTemperatureStatusAndSettings: View

    private lateinit var recordingStartGroup: ConstraintLayout

    private lateinit var offlineRecStartSelectedButton: Button

    private lateinit var getOfflineRecordingsButton: Button
    private lateinit var setOfflineTriggersButton: Button

    private lateinit var selectedDeviceId: String
    private var awaitingResumeRefresh = true
    private var resumeRefreshWaitJob: Job? = null
    private var displayedRecordingFeatures: Set<PolarDeviceDataType>? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        selectedDeviceId = arguments?.getString(ONLINE_OFFLINE_KEY_DEVICE_ID) ?: throw Exception("OfflineRecFragment has no deviceId")
        awaitingResumeRefresh = true
        displayedRecordingFeatures = null

        setupViews(view)

        viewLifecycleOwner.lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                offlineViewModel.uiAvailableOfflineRecTypesState.collect {
                    availableFeaturesUpdate(it)
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                offlineViewModel.uiOfflineRecordingState.collect {
                    offlineRecordingStateUpdate(it)
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                offlineViewModel.uiOfflineRequestedSettingsState.collect {
                    userSelectsOfflineSettings(it)
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                offlineViewModel.uiShowError.collect {
                        showSnackBar(rootView = requireView(), it.header, it.description ?: "", showAsError = true)
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                offlineViewModel.uiShowInfo.collect {
                        showSnackBar(rootView = requireView(), it.header, it.description ?: "", timeout = it.timeout)
                }
            }
        }

        getOfflineRecordingsButton.setOnClickListener {
            val navigateActionToDevice = MainFragmentDirections.offlineRecNavigateToListAction(selectedDeviceId)
            it.findNavController().navigate(navigateActionToDevice)
        }

        setOfflineTriggersButton.setOnClickListener {
            val navigateToTriggers = MainFragmentDirections.offlineRecNavToTriggerAction(selectedDeviceId)
            it.findNavController().navigate(navigateToTriggers)
        }
    }

    override fun onResume() {
        super.onResume()
        resumeRefreshWaitJob?.cancel()
        awaitingResumeRefresh = true
        offlineRecordingStateUpdate(offlineViewModel.uiOfflineRecordingState.value)
        val refresh = offlineViewModel.refreshOfflineRecordingStatus()
        resumeRefreshWaitJob = viewLifecycleOwner.lifecycleScope.launch {
            refresh?.join()
            awaitingResumeRefresh = false
            offlineRecordingStateUpdate(offlineViewModel.uiOfflineRecordingState.value)
        }
    }

    override fun onPause() {
        resumeRefreshWaitJob?.cancel()
        awaitingResumeRefresh = true
        offlineRecStartSelectedButton.isEnabled = false
        for (feature in PolarDeviceDataType.values()) {
            if (feature == PolarDeviceDataType.DERIVED_MEASUREMENT) continue
            getOfflineRecStartStopButton(feature).isEnabled = false
            getOfflineRecCheckBox(feature).isEnabled = false
            getOfflineRecSettingsButtonView(feature)?.isEnabled = false
        }
        super.onPause()
    }

    private fun availableFeaturesUpdate(streamingFeatureUiState: AvailableOfflineRecordingsState) {
        if (streamingFeatureUiState.offlineRecordingsAvailableOfflineRecordingsState.any { it.value == true }) {
            streamingFeatureUiState.offlineRecordingsAvailableOfflineRecordingsState
                .map {
                    if (it.value) {
                        setOfflineRecStatusAndSettingsView(it.key, enable = true)
                    } else {
                        setOfflineRecStatusAndSettingsView(it.key, enable = false)
                    }
                }

        } else {
            offlineRecStartSelectedButton.isEnabled = false
        }
    }

    private fun userSelectsOfflineSettings(availableStreamSettingsUiState: OfflineAvailableStreamSettingsUiState?) {
        if (availableStreamSettingsUiState == null ||
            availableStreamSettingsUiState.settings.currentlyAvailable == null ||
            availableStreamSettingsUiState.settings.allPossibleSettings == null
        ) return

        offlineViewModel.clearOfflineRecSettingsRequest()

        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val (settings, derivedResult, hadDerivedSection) = showAllSettingsDialog(
                    requireActivity() as android.app.Activity,
                    availableStreamSettingsUiState.settings.currentlyAvailable.settings.toMap(),
                    availableStreamSettingsUiState.settings.allPossibleSettings.settings.toMap(),
                    availableStreamSettingsUiState.settings.selectedSettings,
                    derivedSettingsGroup = availableStreamSettingsUiState.settings.derivedSettingsGroup,
                    previousDerivedSettings = availableStreamSettingsUiState.settings.selectedDerivedSettings?.let {
                        com.polar.polarsensordatacollector.ui.utils.DerivedDialogResult(
                            selectedMethods = it.selectedMethods,
                            selectedSourceRate = it.sourceSampleRate,
                            selectedTimeWindowMs = it.timeWindowMs
                        )
                    }
                )
                    .subscribeOn(AndroidSchedulers.mainThread())
                    .await()

                Log.d(TAG, "Dialog completed with settings $settings derivedResult=$derivedResult hadDerivedSection=$hadDerivedSection")

                offlineViewModel.updateSelectedStreamSettings(
                    availableStreamSettingsUiState.feature,
                    settings,
                    derivedResult,
                    hadDerivedSection
                )
            } catch (e: Throwable) {
                val settingsSelectionFailed =
                    "Error while selecting settings for feature: ${availableStreamSettingsUiState.feature} error: $e"
                Log.e(TAG, settingsSelectionFailed, e)
                showToast(settingsSelectionFailed)
            } finally {
                val feature = availableStreamSettingsUiState.feature
                val stateFeatures = when (val state = offlineViewModel.uiOfflineRecordingState.value) {
                    is OfflineRecordingUiState.Enabled -> state.recordingFeatures
                    is OfflineRecordingUiState.Refreshing -> state.recordingFeatures
                    is OfflineRecordingUiState.FetchingStatus -> null
                }
                val isRecording = stateFeatures?.let {
                    feature in it || (feature == PolarDeviceDataType.ACC && PolarDeviceDataType.DERIVED_MEASUREMENT in it)
                } ?: true
                getOfflineRecSettingsButtonView(feature)?.isEnabled = !awaitingResumeRefresh &&
                    stateFeatures?.toSet() == displayedRecordingFeatures && !isRecording
            }
        }
    }

    private fun askStreamSettingsFromUser(identifier: String, feature: PolarDeviceDataType) {
        getOfflineRecSettingsButtonView(feature)?.isEnabled = false
        offlineViewModel.requestOfflineRecSettings(identifier = identifier, feature = feature)
    }

    private fun runWhenRecordingStatusCurrent(action: () -> Unit) {
        val state = offlineViewModel.uiOfflineRecordingState.value as? OfflineRecordingUiState.Enabled
        if (awaitingResumeRefresh || state == null || state.recordingFeatures.toSet() != displayedRecordingFeatures) {
            showToast(getString(R.string.wait_for_status))
            return
        }
        action()
    }

    private fun setupViews(view: View) {
        hrStatusAndSettings = view.findViewById(R.id.hr_status_and_settings)
        // HR do not have settings
        hrStatusAndSettings.findViewById<Button>(R.id.offline_recording_controls_settings_button)?.visibility = GONE

        accStatusAndSettings = view.findViewById(R.id.acc_status_and_settings)
        ecgStatusAndSettings = view.findViewById(R.id.ecg_status_and_settings)
        ppgStatusAndSettings = view.findViewById(R.id.ppg_status_and_settings)
        ppiStatusAndSettings = view.findViewById(R.id.ppi_status_and_settings)
        // PPI do not have settings
        ppiStatusAndSettings.findViewById<Button>(R.id.offline_recording_controls_settings_button)?.visibility = GONE

        magStatusAndSettings = view.findViewById(R.id.mag_status_and_settings)
        gyrStatusAndSettings = view.findViewById(R.id.gyr_status_and_settings)
        pressureStatusAndSettings = view.findViewById(R.id.pressure_status_and_settings)
        locStatusAndSettings = view.findViewById(R.id.loc_status_and_settings)
        temperatureStatusAndSettings = view.findViewById(R.id.temperature_status_and_settings)
        skinTemperatureStatusAndSettings = view.findViewById(R.id.skin_temperature_status_and_settings)

        recordingStartGroup = view.findViewById(R.id.stream_recording_start_group)

        offlineRecStartSelectedButton = view.findViewById(R.id.offline_recording_button)

        getOfflineRecordingsButton = view.findViewById(R.id.get_offline_recordings_button)
        setOfflineTriggersButton = view.findViewById(R.id.set_offline_triggers_button)
    }

    private fun startAllSelected() {
        val recordingsToStart = mutableListOf<PolarDeviceDataType>()
        for (feature in PolarDeviceDataType.values()) {
            if (feature == PolarDeviceDataType.DERIVED_MEASUREMENT) continue
            val cb = getOfflineRecCheckBox(feature)
            if (cb.isEnabled && cb.isChecked) {
                recordingsToStart.add(feature)
            }
        }
        if (recordingsToStart.isNotEmpty()) {
            offlineViewModel.startOfflineRecording(features = recordingsToStart)
        } else {
            showToast(getString(R.string.none_selected))
        }
    }

    private fun enableView(view: View) {
        view.animate().alpha(INTENSITY_SELECTION_ENABLED_ALPHA).withLayer()
    }

    private fun disableView(view: View) {
        view.animate().alpha(INTENSITY_SELECTION_DISABLED_ALPHA).withLayer()
    }

    private fun showToast(message: String) {
        val toast = Toast.makeText(context, message, Toast.LENGTH_SHORT)
        toast.show()
    }

    private fun offlineRecordingStateUpdate(offlineRecordingUiState: OfflineRecordingUiState) {
        Log.d(TAG, "offlineRecordingStateUpdate $offlineRecordingUiState")
        when (offlineRecordingUiState) {
            is OfflineRecordingUiState.Enabled, is OfflineRecordingUiState.Refreshing -> {
                val controlsEnabled = !awaitingResumeRefresh && offlineRecordingUiState is OfflineRecordingUiState.Enabled
                val recordingFeatures = when (offlineRecordingUiState) {
                    is OfflineRecordingUiState.Enabled -> offlineRecordingUiState.recordingFeatures
                    is OfflineRecordingUiState.Refreshing -> offlineRecordingUiState.recordingFeatures
                    else -> error("Unexpected recording state")
                }
                val recordingFeatureSet = recordingFeatures.toSet()
                if (!awaitingResumeRefresh && offlineRecStartSelectedButton.isEnabled &&
                    displayedRecordingFeatures == recordingFeatureSet) {
                    // A background refresh must not toggle the controls or reset selections.
                    return
                }

                offlineRecStartSelectedButton.isEnabled = controlsEnabled
                offlineRecStartSelectedButton.setOnClickListener {
                    runWhenRecordingStatusCurrent { startAllSelected() }
                }
                offlineRecStartSelectedButton.setText(R.string.start_selected)

                for (feature in PolarDeviceDataType.values()) {
                    if (feature == PolarDeviceDataType.DERIVED_MEASUREMENT) continue
                    
                    val isRecording = recordingFeatures.contains(feature) ||
                            (feature == PolarDeviceDataType.ACC &&
                                    recordingFeatures.contains(PolarDeviceDataType.DERIVED_MEASUREMENT))

                    getOfflineRecStartStopButton(feature).isEnabled = controlsEnabled
                    if (isRecording) {
                        offlineRecCheckBox(feature = feature, isRecording = true, controlsEnabled = controlsEnabled)
                        offlineRecSettingsButton(feature = feature, isRecording = true, controlsEnabled = controlsEnabled)
                        offlineRecStartStopButton(feature = feature, isRecording = true)
                    } else {
                        offlineRecStartStopButton(feature = feature, isRecording = false)
                        offlineRecSettingsButton(feature = feature, isRecording = false, controlsEnabled = controlsEnabled)
                        offlineRecCheckBox(feature = feature, isRecording = false, controlsEnabled = controlsEnabled)
                    }
                }
                displayedRecordingFeatures = recordingFeatureSet
            }
            is OfflineRecordingUiState.FetchingStatus -> {
                displayedRecordingFeatures = null
                offlineRecStartSelectedButton.isEnabled = false
                offlineRecStartSelectedButton.setText(R.string.wait_for_status)
                for (feature in PolarDeviceDataType.values()) {
                    if (feature == PolarDeviceDataType.DERIVED_MEASUREMENT) continue
                    getOfflineRecStartStopButton(feature).apply {
                        isEnabled = false
                        setText(R.string.wait_for_status)
                        setTextColor(resources.getColor(R.color.secondaryColor, null))
                    }
                    getOfflineRecCheckBox(feature).apply {
                        isEnabled = false
                        isChecked = false
                    }
                    getOfflineRecSettingsButtonView(feature)?.isEnabled = false
                }
            }
        }
    }

    private fun getRecStatusAndSettingsView(feature: PolarDeviceDataType): View {
        return when (feature) {
            PolarDeviceDataType.ECG -> ecgStatusAndSettings
            PolarDeviceDataType.ACC, PolarDeviceDataType.DERIVED_MEASUREMENT -> accStatusAndSettings
            PolarDeviceDataType.PPG -> ppgStatusAndSettings
            PolarDeviceDataType.PPI -> ppiStatusAndSettings
            PolarDeviceDataType.GYRO -> gyrStatusAndSettings
            PolarDeviceDataType.MAGNETOMETER -> magStatusAndSettings
            PolarDeviceDataType.PRESSURE -> pressureStatusAndSettings
            PolarDeviceDataType.LOCATION -> locStatusAndSettings
            PolarDeviceDataType.TEMPERATURE -> temperatureStatusAndSettings
            PolarDeviceDataType.SKIN_TEMPERATURE -> skinTemperatureStatusAndSettings
            PolarDeviceDataType.HR -> hrStatusAndSettings
        }
    }

    private fun getOfflineRecCheckBox(feature: PolarDeviceDataType): CheckBox {
        val recordingSettingsView = getRecStatusAndSettingsView(feature)
        return recordingSettingsView.findViewById(R.id.offline_recording_controls_select_check_box)
    }

    private fun getOfflineRecStartStopButton(feature: PolarDeviceDataType): Button {
        val recordingSettingsView = getRecStatusAndSettingsView(feature)
        return recordingSettingsView.findViewById(R.id.offline_recording_controls_start_stop_button)
    }

    private fun getOfflineRecSettingsButtonView(feature: PolarDeviceDataType): Button? {
        val recordingSettingsView = getRecStatusAndSettingsView(feature)
        return when (feature) {
            PolarDeviceDataType.HR,
            PolarDeviceDataType.PPI -> null
            else -> recordingSettingsView.findViewById(R.id.offline_recording_controls_settings_button)
        }
    }

    private fun getRecStatusHeaderText(feature: PolarDeviceDataType): String {
        return when (feature) {
            PolarDeviceDataType.ECG -> "ECG"
            PolarDeviceDataType.ACC, PolarDeviceDataType.DERIVED_MEASUREMENT -> "ACC"
            PolarDeviceDataType.PPG -> "PPG"
            PolarDeviceDataType.PPI -> "PPI"
            PolarDeviceDataType.GYRO -> "GYR"
            PolarDeviceDataType.MAGNETOMETER -> "MAG"
            PolarDeviceDataType.PRESSURE -> "PRE"
            PolarDeviceDataType.LOCATION -> "LOC"
            PolarDeviceDataType.TEMPERATURE -> "TEM"
            PolarDeviceDataType.HR -> "HR"
            PolarDeviceDataType.SKIN_TEMPERATURE -> "SKIN_TEMP"
        }
    }

    private fun setOfflineRecStatusAndSettingsView(feature: PolarDeviceDataType, enable: Boolean) {
        val view = getRecStatusAndSettingsView(feature)
        if (enable) {
            val header: TextView = view.findViewById(R.id.offline_recording_controls_header)
            header.text = getRecStatusHeaderText(feature)
            view.visibility = VISIBLE
        } else {
            view.visibility = GONE
        }
    }

    private fun offlineRecCheckBox(feature: PolarDeviceDataType, isRecording: Boolean, controlsEnabled: Boolean) {
        val cb = getOfflineRecCheckBox(feature)
        cb.isChecked = isRecording
        cb.isEnabled = controlsEnabled && !isRecording
    }

    private fun offlineRecSettingsButton(feature: PolarDeviceDataType, isRecording: Boolean, controlsEnabled: Boolean) {
        val settingsButton = getOfflineRecSettingsButtonView(feature)
        settingsButton?.isEnabled = controlsEnabled && !isRecording
        if (!isRecording) {
            settingsButton?.setOnClickListener {
                runWhenRecordingStatusCurrent { askStreamSettingsFromUser(selectedDeviceId, feature) }
            }
        }
    }

    private fun offlineRecStartStopButton(feature: PolarDeviceDataType, isRecording: Boolean) {
        val button = getOfflineRecStartStopButton(feature)
        if (isRecording) {
            button.setText(R.string.stop_uppercase)
            button.setTextColor(resources.getColor(R.color.colorButtonRecording, null))
            button.setOnClickListener {
                runWhenRecordingStatusCurrent { offlineViewModel.stopOfflineRecording(features = listOf(feature)) }
            }
        } else {
            button.setText(R.string.start_uppercase)
            button.setTextColor(resources.getColor(R.color.secondaryColor, null))
            button.setOnClickListener {
                runWhenRecordingStatusCurrent { offlineViewModel.startOfflineRecording(features = listOf(feature)) }
            }
        }
    }
}
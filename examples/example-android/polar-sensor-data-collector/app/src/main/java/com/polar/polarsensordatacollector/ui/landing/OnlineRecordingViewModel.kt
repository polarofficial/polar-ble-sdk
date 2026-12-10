package com.polar.polarsensordatacollector.ui.landing

import android.net.Uri
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.polar.androidcommunications.api.ble.exceptions.BleDisconnected
import com.polar.androidcommunications.api.ble.model.gatt.client.ChargeState
import com.polar.androidcommunications.api.ble.model.gatt.client.pmd.PmdMeasurementType
import com.polar.polarsensordatacollector.DataCollector
import com.polar.polarsensordatacollector.repository.DeviceConnectionState
import com.polar.polarsensordatacollector.repository.PolarDeviceRepository
import com.polar.polarsensordatacollector.ui.graph.AccDataHolder
import com.polar.polarsensordatacollector.ui.graph.EcgDataHolder
import com.polar.polarsensordatacollector.ui.graph.HrDataHolder
import com.polar.polarsensordatacollector.ui.utils.MessageUiState
import com.polar.polarsensordatacollector.utils.StreamUtils
import com.polar.sdk.api.PolarBleApi
import com.polar.sdk.api.PolarBleRecoveryAction
import com.polar.sdk.api.errors.PolarDeviceDisconnected
import com.polar.sdk.api.model.*
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.util.*
import javax.inject.Inject

data class LiveRecordingUiState(
    val identifier: String = "",
    val streamingRecordingState: EnumMap<PolarBleApi.PolarDeviceDataType, StreamingFeatureState> =
        EnumMap(PolarBleApi.PolarDeviceDataType.values().associateWith { StreamingFeatureState() }),
)

class StreamingFeatureState(
    val state: STATES = STATES.STOPPED,
    val settings: Map<PolarSensorSetting.SettingType, Int> = mutableMapOf(),
) {
    enum class STATES {
        RECORDING,
        PAUSED,
        STOPPED,
    }
}

data class AvailableOnlineStreamDataState(
    val identifier: String = "",
    val streamingFeaturesAvailable: EnumMap<PolarBleApi.PolarDeviceDataType, Boolean> = EnumMap(PolarBleApi.PolarDeviceDataType.values().associateWith { false }),
)

data class OnlineRecordingUiState(
    val identifier: String = "",
    val timer: String = ""
)

data class OnlineAvailableStreamSettingsUiState(
    val feature: PolarBleApi.PolarDeviceDataType,
    val settings: OnlineStreamSettings
)

data class OnlineStreamSettings(
    val currentlyAvailable: PolarSensorSetting?,
    val allPossibleSettings: PolarSensorSetting?,
    val selectedSettings: Map<PolarSensorSetting.SettingType, Int>?
)

data class EcgSampleDataUiState(
    val identifier: String = "",
    val calculatedFrequency: Double?,
    val sampleData: PolarEcgData?,
)

data class AccSampleDataUiState(
    val identifier: String = "",
    val calculatedFrequency: Double?,
    val sampleData: PolarAccelerometerData?,
)

data class GyroSampleDataUiState(
    val identifier: String = "",
    val calculatedFrequency: Double?,
    val sampleData: PolarGyroData?,
)

data class MagnSampleDataUiState(
    val identifier: String,
    val calculatedFrequency: Double?,
    val sampleData: PolarMagnetometerData?
)

data class PpgSampleDataUiState(
    val identifier: String,
    val calculatedFrequency: Double?,
    val sampleData: PolarPpgData?
)

data class PressureSampleDataUiState(
    val identifier: String,
    val calculatedFrequency: Double?,
    val sampleData: PolarPressureData?
)

data class LocationSampleDataUiState(
    val identifier: String,
    val calculatedFrequency: Double?,
    val sampleData: PolarLocationData?
)

data class TemperatureSampleDataUiState(
    val identifier: String,
    val calculatedFrequency: Double?,
    val sampleData: PolarTemperatureData?
)

data class PpiSampleDataUiState(
    val identifier: String,
    val sampleData: PolarPpiData.PolarPpiSample? = null
)

data class HeartRateInformationUiState(
    val identifier: String = "",
    val heartRate: PolarHrData.PolarHrSample? = null,
)

data class SkinTemperatureSampleDataUiState(
    val identifier: String,
    val calculatedFrequency: Double?,
    val sampleData: PolarTemperatureData?
)

@HiltViewModel
class OnlineRecordingViewModel @Inject constructor(
    val polarDeviceStreamingRepository: PolarDeviceRepository,
    private val collector: DataCollector,
    private val state: SavedStateHandle
) : ViewModel() {
    companion object {
        private const val TAG = "OnlineRecordingViewModel"
        private val POLAR_EPOCH_INSTANT: Instant = Instant.parse("2000-01-01T00:00:00Z")
        private const val NANOS_PER_SECOND = 1_000_000_000L
        private const val KEY_VALIDATED_FILE_URIS = "validatedFileUris"
        private const val KEY_MARKER_DATA_URIS = "markerDataUris"
        private const val KEY_MARKER_URIS = "markerUris"
    }

    private fun phoneCalendarTimeAsPolarEpochNs(): Long {
        val now = Instant.now()
        val duration = Duration.between(POLAR_EPOCH_INSTANT, now)
        return duration.seconds * NANOS_PER_SECOND + duration.nano
    }

    private val identifier = state.get<String>(ONLINE_OFFLINE_KEY_DEVICE_ID)
        ?: throw Exception("Online recording viewModel must know the identifier")

    private var settingsCache: EnumMap<PolarBleApi.PolarDeviceDataType, OnlineStreamSettings> =
        EnumMap(PolarBleApi.PolarDeviceDataType.values().associateWith { OnlineStreamSettings(null, null, null) })

    private val streamJobs: MutableMap<PolarBleApi.PolarDeviceDataType, Job?> =
        Collections.synchronizedMap(EnumMap(PolarBleApi.PolarDeviceDataType::class.java))

    private val streamErrorMutex = Mutex()

    private val streamsToRestart: MutableSet<PolarBleApi.PolarDeviceDataType> =
        EnumSet.noneOf(PolarBleApi.PolarDeviceDataType::class.java)
    private var restartJob: Job? = null

    private val _uiAvailableOnlineStreamDataTypesState = MutableStateFlow(AvailableOnlineStreamDataState())
    val uiAvailableOnlineStreamDataTypesState: StateFlow<AvailableOnlineStreamDataState> = _uiAvailableOnlineStreamDataTypesState.asStateFlow()

    private val _uiOnlineRecordingState = MutableStateFlow(OnlineRecordingUiState())
    val uiOnlineRecordingState: StateFlow<OnlineRecordingUiState> = _uiOnlineRecordingState.asStateFlow()

    private val _uiHeartRateInfoState = MutableStateFlow(HeartRateInformationUiState())
    val uiHeartRateInfoState: StateFlow<HeartRateInformationUiState> = _uiHeartRateInfoState.asStateFlow()

    private val _uiStreamingState = MutableStateFlow(LiveRecordingUiState())
    val uiStreamingState: StateFlow<LiveRecordingUiState> = _uiStreamingState.asStateFlow()

    private val _uiHrChargingWarning = MutableStateFlow(false)
    val uiHrChargingWarning: StateFlow<Boolean> = _uiHrChargingWarning.asStateFlow()

    fun acknowledgeHrChargingWarning() {
        _uiHrChargingWarning.value = false
    }

    private val _checkedDataTypes = MutableStateFlow<Set<PolarBleApi.PolarDeviceDataType>>(emptySet())
    val checkedDataTypes: StateFlow<Set<PolarBleApi.PolarDeviceDataType>> = _checkedDataTypes.asStateFlow()

    fun setChecked(feature: PolarBleApi.PolarDeviceDataType, checked: Boolean) {
        _checkedDataTypes.update { current ->
            if (checked) current + feature else current - feature
        }
    }

    fun clearAllChecked() {
        _checkedDataTypes.value = emptySet()
    }

    private val _uiAccStreamDataState = MutableStateFlow(AccSampleDataUiState("", null, null))
    val uiAccStreamDataState: StateFlow<AccSampleDataUiState> = _uiAccStreamDataState.asStateFlow()

    private val _uiGyroStreamDataState = MutableStateFlow(GyroSampleDataUiState("", null, null))
    val uiGyroStreamDataState: StateFlow<GyroSampleDataUiState> = _uiGyroStreamDataState.asStateFlow()

    private val _uiMagnStreamDataState = MutableStateFlow(MagnSampleDataUiState("", null, null))
    val uiMagnStreamDataState: StateFlow<MagnSampleDataUiState> = _uiMagnStreamDataState.asStateFlow()

    private val _uiPpiStreamDataState = MutableStateFlow(PpiSampleDataUiState("", null))
    val uiPpiStreamDataState: StateFlow<PpiSampleDataUiState> = _uiPpiStreamDataState.asStateFlow()

    private val _uiEcgStreamDataState = MutableStateFlow(EcgSampleDataUiState("", null, null))
    val uiEcgStreamDataState: StateFlow<EcgSampleDataUiState> = _uiEcgStreamDataState.asStateFlow()

    private val _uiPpgStreamDataState = MutableStateFlow(PpgSampleDataUiState("", null, null))
    val uiPpgStreamDataState: StateFlow<PpgSampleDataUiState> = _uiPpgStreamDataState.asStateFlow()

    private val _uiPressureStreamDataState = MutableStateFlow(PressureSampleDataUiState("", null, null))
    val uiPressureStreamDataState: StateFlow<PressureSampleDataUiState> = _uiPressureStreamDataState.asStateFlow()

    private val _uiLocationStreamDataState = MutableStateFlow(LocationSampleDataUiState("", null, null))
    val uiLocationStreamDataState: StateFlow<LocationSampleDataUiState> = _uiLocationStreamDataState.asStateFlow()

    private val _uiTemperatureStreamDataState = MutableStateFlow(TemperatureSampleDataUiState("", null, null))
    val uiTemperatureStreamDataState: StateFlow<TemperatureSampleDataUiState> = _uiTemperatureStreamDataState.asStateFlow()

    private val _uiSkinTemperatureStreamDataState = MutableStateFlow(SkinTemperatureSampleDataUiState("", null, null))
    val uiSkinTemperatureStreamDataState: StateFlow<SkinTemperatureSampleDataUiState> = _uiSkinTemperatureStreamDataState.asStateFlow()

    private val _uiOnlineRequestedSettingsState: MutableStateFlow<OnlineAvailableStreamSettingsUiState?> = MutableStateFlow(null)
    val uiOnlineRequestedSettingsState: StateFlow<OnlineAvailableStreamSettingsUiState?> = _uiOnlineRequestedSettingsState.asStateFlow()

    private val _uiShowError = MutableSharedFlow<MessageUiState>(extraBufferCapacity = 1)
    val uiShowError: SharedFlow<MessageUiState> = _uiShowError.asSharedFlow()

    private val _uiDeviceStoppedStream = MutableSharedFlow<PolarBleApi.PolarDeviceDataType>(extraBufferCapacity = 16)
    val uiDeviceStoppedStream: SharedFlow<PolarBleApi.PolarDeviceDataType> = _uiDeviceStoppedStream.asSharedFlow()

    private val _shareFiles: MutableStateFlow<ArrayList<Uri>> = MutableStateFlow(ArrayList<Uri>())
    val shareFiles: StateFlow<ArrayList<Uri>> = _shareFiles.asStateFlow()

    // Accumulates all validated (non-empty) file URIs produced by this device's recording sessions.
    // Persisted in SavedStateHandle (not just an in-memory StateFlow) so the View/Share icons stay
    // visible even if the Fragment/ViewModel is recreated (for example, after the OS reclaims the
    // hosting Activity while the user is viewing data in a separate Activity and navigates back).
    private val _validatedFileUris: MutableStateFlow<List<Uri>> = MutableStateFlow(
        state.get<List<String>>(KEY_VALIDATED_FILE_URIS)?.map { Uri.parse(it) } ?: emptyList()
    )
    val validatedFileUris: StateFlow<List<Uri>> = _validatedFileUris.asStateFlow()

    // Maps a data file to the marker file from the same recording session.
    // A marker belongs only to the streams that ran when the user set it.
    private val _markerUriByDataUri: MutableStateFlow<Map<Uri, Uri>> = MutableStateFlow(
        restoreMarkerUris()
    )

    fun markerUriFor(dataUri: Uri): Uri? = _markerUriByDataUri.value[dataUri]

    fun linkMarkerToDataFiles(markerUri: Uri, dataUris: Collection<Uri>) {
        if (dataUris.isEmpty()) return
        _markerUriByDataUri.update { current -> current + dataUris.associateWith { markerUri } }
        persistMarkerUris()
    }

    // Read the two parallel lists. Item N in the data list matches item N in the marker list.
    private fun restoreMarkerUris(): Map<Uri, Uri> {
        val dataUris = state.get<ArrayList<Uri>>(KEY_MARKER_DATA_URIS) ?: return emptyMap()
        val markerUris = state.get<ArrayList<Uri>>(KEY_MARKER_URIS) ?: return emptyMap()
        return dataUris.zip(markerUris).toMap()
    }

    // Save the map as two parallel lists. This needs no delimiter.
    private fun persistMarkerUris() {
        val entries = _markerUriByDataUri.value.entries
        state[KEY_MARKER_DATA_URIS] = ArrayList(entries.map { it.key })
        state[KEY_MARKER_URIS] = ArrayList(entries.map { it.value })
    }

    fun addValidatedFileUri(uri: Uri) {
        _validatedFileUris.update { current -> if (current.contains(uri)) current else current + uri }
        persistValidatedFileUris()
    }

    // Removes stale file URIs (for example, when the user starts a new recording for a data
    // type that already has a viewable/shareable file from a previous session). This makes the
    // View/Share icons hide again until the new session produces its own validated file.
    fun clearValidatedFileUris(uris: Collection<Uri>) {
        if (uris.isEmpty()) return
        _validatedFileUris.update { current -> current.filterNot { uris.contains(it) } }
        persistValidatedFileUris()
        _markerUriByDataUri.update { current -> current.filterKeys { !uris.contains(it) } }
        persistMarkerUris()
    }

    private fun persistValidatedFileUris() {
        state[KEY_VALIDATED_FILE_URIS] = _validatedFileUris.value.map { it.toString() }
    }

    private var recordingTimerJob: Job? = null
    @Volatile private var recordingSessionStartTime: LocalDateTime? = null
    @Volatile private var finalizeJob: Job? = null

    init {

        viewModelScope.launch {
            combine(polarDeviceStreamingRepository.deviceChargingStates, _uiStreamingState) { states, streaming ->
                states[identifier] == ChargeState.CHARGING &&
                    streaming.streamingRecordingState[PolarBleApi.PolarDeviceDataType.HR]?.state == StreamingFeatureState.STATES.RECORDING
            }.distinctUntilChanged().collect { warn ->
                _uiHrChargingWarning.value = warn
            }
        }

        viewModelScope.launch {
            polarDeviceStreamingRepository.availableFeatures
                .filter { it.identifier == identifier }
                .collect { deviceStreamsAvailable ->
                    updateStreamingFeatureAvailableUiState(deviceStreamsAvailable.identifier, featuresAvailable = deviceStreamsAvailable.availableStreamingFeatures)
                }
        }

        viewModelScope.launch {
            polarDeviceStreamingRepository.deviceConnectionStatus
                .filter { it.identifier == identifier }
                .collect { deviceConnectionState ->
                    when (deviceConnectionState) {
                        is DeviceConnectionState.DeviceDisconnecting -> {
                            discardPendingRestarts()
                            viewModelScope.launch {
                                finalizeCollector()
                            }
                        }
                        is DeviceConnectionState.DeviceConnected -> {
                            val job = synchronized(streamsToRestart) {
                                if (streamsToRestart.isEmpty() || restartJob?.isActive == true) {
                                    null
                                } else {
                                    viewModelScope.launch(start = CoroutineStart.LAZY) {
                                        val toRestart = synchronized(streamsToRestart) { streamsToRestart.toList() }
                                        val (ready, failed) = toRestart.partition { waitForFeatureReady(it) }
                                        currentCoroutineContext().ensureActive()
                                        if (failed.isNotEmpty()) {
                                            failed.forEach { showError(disconnectGuidance(it)) }
                                            finalizeCollector()
                                        }
                                        finalizeJob?.join()
                                        val context = currentCoroutineContext()
                                        synchronized(streamsToRestart) {
                                            context.ensureActive()
                                            streamsToRestart.removeAll(toRestart.toSet())
                                            ready.forEach { startStreamNow(it) }
                                        }
                                    }.also { restartJob = it }
                                }
                            }
                            job?.start()
                        }
                        is DeviceConnectionState.DeviceConnecting -> {
                            synchronized(streamsToRestart) {
                                restartJob?.cancel()
                                restartJob = null
                            }
                        }
                        is DeviceConnectionState.DeviceNotConnected -> {
                            synchronized(streamsToRestart) {
                                restartJob?.cancel()
                                restartJob = null
                            }
                            // Device fully disconnected (not just a transient reconnect-capable
                            // "disconnecting" state). The View/Share icons for this device's
                            // recordings are no longer relevant, so clear them.
                            _validatedFileUris.value.let { uris ->
                                if (uris.isNotEmpty()) {
                                    clearValidatedFileUris(uris)
                                }
                            }
                        }
                        else -> {
                            //NOP
                        }
                    }
                }
        }
    }

    private fun disconnectGuidance(feature: PolarBleApi.PolarDeviceDataType): String {
        return when (polarDeviceStreamingRepository.lastDisconnectInfo.value?.recoveryAction) {
            PolarBleRecoveryAction.REMOVE_PAIRING_AND_PAIR_AGAIN ->
                "Device was disconnected during $feature stream because pairing information is no longer usable. Remove the device from Android Bluetooth settings and from the sensor/watch if required, pair it again, then restart the stream."
            PolarBleRecoveryAction.RETRY_PAIRING ->
                "Device was disconnected during $feature stream because pairing negotiation failed. Remove/forget any old pairing on both the Android phone and the sensor/watch, put the device into pairing mode, then select it again in PSDC and restart the stream."
            PolarBleRecoveryAction.RETRY_OPERATION ->
                "Device was disconnected during $feature stream while security was being restored. Keep the device nearby, wait for reconnection, then restart the stream."
            PolarBleRecoveryAction.RETRY_CONNECTION ->
                "The secure connection was interrupted during $feature stream. Keep the device nearby and powered on, wait for reconnection, then restart the stream."
            PolarBleRecoveryAction.NONE, null ->
                "Device was disconnected during $feature stream. Keep the device nearby and powered on, then reconnect and restart the stream."
        }
    }

    fun addMarkerToLog(isStartMarker: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        try {
            collector.marker(identifier, isStartMarker, System.nanoTime())
        } catch (e: Exception) {
            Log.w(TAG, "Failed to add marker: $e")
        }
    }

    fun fileShareCompleted() {
        _shareFiles.update {
            ArrayList<Uri>()
        }
    }

    private fun updateStreamingFeatureAvailableUiState(identifier: String, featuresAvailable: EnumMap<PolarBleApi.PolarDeviceDataType, Boolean>) {
        _uiAvailableOnlineStreamDataTypesState.update {
            it.copy(identifier = identifier, streamingFeaturesAvailable = featuresAvailable)
        }
    }

    private suspend fun getStreamSettingsToStartStream(feature: PolarBleApi.PolarDeviceDataType): Map<PolarSensorSetting.SettingType, Int> {
        return settingsCache[feature]?.selectedSettings
            ?: run {
                val sensorSetting = polarDeviceStreamingRepository.getAvailableStreamSettings(identifier, feature)
                val selectedSettings = maxSettingsFromStreamSettings(sensorSetting)
                updateSelectedStreamSettings(feature, selectedSettings)
                selectedSettings
            }
    }

    fun clearOnlineRequestedSettings() {
        _uiOnlineRequestedSettingsState.value = null
    }

    fun updateSelectedStreamSettings(feature: PolarBleApi.PolarDeviceDataType, settings: Map<PolarSensorSetting.SettingType, Int>) {
        val newSettings = OnlineStreamSettings(
            currentlyAvailable = settingsCache[feature]?.currentlyAvailable,
            allPossibleSettings = settingsCache[feature]?.allPossibleSettings,
            selectedSettings = settings
        )
        settingsCache[feature] = newSettings
    }

    private fun maxSettingsFromStreamSettings(sensorSetting: PolarSensorSetting): Map<PolarSensorSetting.SettingType, Int> {
        val settings: MutableMap<PolarSensorSetting.SettingType, Int> = mutableMapOf()
        for ((key, value) in sensorSetting.settings) {
            settings[key] = Collections.max(value)
        }
        return settings
    }

    private fun startHrStream(startTime: LocalDateTime) {
        streamJobs[PolarBleApi.PolarDeviceDataType.HR]?.cancel()
        streamJobs[PolarBleApi.PolarDeviceDataType.HR] = viewModelScope.launch(Dispatchers.IO) {
            Log.d(TAG, "Start HR stream")
            polarDeviceStreamingRepository.getDeviceName(identifier)?.let {
                collector.startHrLog(it, startTime)
            } ?: showError("Failed to start HR stream. Device name is not known")
            updateStreamingRecordingState(identifier, PolarBleApi.PolarDeviceDataType.HR, StreamingFeatureState.STATES.RECORDING)
            polarDeviceStreamingRepository.startHrStreaming(identifier)
                .catch { error ->
                    handleStreamError(PolarBleApi.PolarDeviceDataType.HR, "HR stream failed", error)
                }
                .collect { polarHrData ->
                    logHrData(polarHrData)
                    val hrSample = polarHrData.samples.first()
                    HrDataHolder.updateHr(hrSample.hr)
                    _uiHeartRateInfoState.update { it.copy(identifier = identifier, heartRate = hrSample) }
                }
        }
    }

    fun requestStreamSettings(identifier: String, feature: PolarBleApi.PolarDeviceDataType) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val available = polarDeviceStreamingRepository.getAvailableStreamSettings(identifier, feature)
                val all = try {
                    polarDeviceStreamingRepository.requestFullStreamSettings(identifier, feature)
                } catch (e: Exception) {
                    PolarSensorSetting(emptyMap())
                }

                if (available.settings.isEmpty()) {
                    showError("Settings are not available for feature $feature")
                    return@launch
                }

                Log.d(TAG, "Feature $feature available settings ${available.settings}")
                Log.d(TAG, "Feature $feature all settings ${all.settings}")

                val newSettings = OnlineStreamSettings(
                    currentlyAvailable = available,
                    allPossibleSettings = all,
                    selectedSettings = settingsCache[feature]?.selectedSettings
                )
                settingsCache[feature] = newSettings
                _uiOnlineRequestedSettingsState.update {
                    OnlineAvailableStreamSettingsUiState(feature = feature, settings = newSettings)
                }
            } catch (e: Exception) {
                showError("Settings fetch error for feature $feature", e)
            }
        }
    }

    // The user chooses the streams now. Drop any pending restart from an earlier connection error.
    // Return true if a restart was pending.
    private fun discardPendingRestarts(): Boolean = synchronized(streamsToRestart) {
        restartJob?.cancel()
        restartJob = null
        streamsToRestart.isNotEmpty().also { streamsToRestart.clear() }
    }

    fun startStream(feature: PolarBleApi.PolarDeviceDataType) {
        // The files of the old session can still be open after a stream error. Close them before a new session starts.
        if (discardPendingRestarts()) finalizeCollector()
        viewModelScope.launch {
            // Wait for the files to close. Then the new streams do not write to the old files.
            finalizeJob?.join()
            startStreamNow(feature)
        }
    }

    private fun startStreamNow(feature: PolarBleApi.PolarDeviceDataType) {
        val startTime = recordingSessionStartTime ?: LocalDateTime.now().also { recordingSessionStartTime = it }
        when (feature) {
            PolarBleApi.PolarDeviceDataType.ECG -> startEcgStream(startTime)
            PolarBleApi.PolarDeviceDataType.ACC -> startAccStream(startTime)
            PolarBleApi.PolarDeviceDataType.PPG -> startPpgStream(startTime)
            PolarBleApi.PolarDeviceDataType.PPI -> startPpiStream(startTime)
            PolarBleApi.PolarDeviceDataType.GYRO -> startGyroStream(startTime)
            PolarBleApi.PolarDeviceDataType.MAGNETOMETER -> startMagnetometerStream(startTime)
            PolarBleApi.PolarDeviceDataType.PRESSURE -> startPressureStream(startTime)
            PolarBleApi.PolarDeviceDataType.LOCATION -> startLocationStream(startTime)
            PolarBleApi.PolarDeviceDataType.TEMPERATURE -> startTemperatureStream(startTime)
            PolarBleApi.PolarDeviceDataType.SKIN_TEMPERATURE -> startSkinTemperatureStream(startTime)
            PolarBleApi.PolarDeviceDataType.HR -> startHrStream(startTime)
            PolarBleApi.PolarDeviceDataType.DERIVED_MEASUREMENT -> Log.d(TAG, "Derived measurement stream is not supported")
        }
        startRecTimer()
    }

    fun pauseStream(feature: PolarBleApi.PolarDeviceDataType) {
        val job = streamJobs[feature]
        if (job != null) {
            job.cancel()
            streamJobs[feature] = null
            updateStreamingRecordingState(identifier, feature, StreamingFeatureState.STATES.PAUSED)
        } else {
            Log.d(TAG, "Pausing stream which has no job $feature")
        }
    }

    fun stopStream(feature: PolarBleApi.PolarDeviceDataType) {
        discardPendingRestarts()
        streamJobs[feature]?.cancel()
        streamJobs[feature] = null
        when (feature) {
            PolarBleApi.PolarDeviceDataType.ECG -> {
                polarDeviceStreamingRepository.stopStreaming(identifier, PmdMeasurementType.ECG)
                settingsCache[feature]?.selectedSettings?.let { updateStreamingRecordingState(identifier, feature, StreamingFeatureState.STATES.STOPPED, it) }
                EcgDataHolder.clear()
            }
            PolarBleApi.PolarDeviceDataType.ACC -> {
                polarDeviceStreamingRepository.stopStreaming(identifier, PmdMeasurementType.ACC)
                settingsCache[feature]?.selectedSettings?.let { updateStreamingRecordingState(identifier, feature, StreamingFeatureState.STATES.STOPPED, it) }
                AccDataHolder.clear()
            }
            PolarBleApi.PolarDeviceDataType.PPG -> {
                polarDeviceStreamingRepository.stopStreaming(identifier, PmdMeasurementType.PPG)
                settingsCache[feature]?.selectedSettings?.let { updateStreamingRecordingState(identifier, feature, StreamingFeatureState.STATES.STOPPED, it) }
            }
            PolarBleApi.PolarDeviceDataType.PPI -> {
                viewModelScope.launch { polarDeviceStreamingRepository.stopHrStreaming(identifier) }
                updateStreamingRecordingState(identifier, feature, StreamingFeatureState.STATES.STOPPED, emptyMap())
            }
            PolarBleApi.PolarDeviceDataType.GYRO -> {
                polarDeviceStreamingRepository.stopStreaming(identifier, PmdMeasurementType.GYRO)
                settingsCache[feature]?.selectedSettings?.let { updateStreamingRecordingState(identifier, feature, StreamingFeatureState.STATES.STOPPED, it) }
            }
            PolarBleApi.PolarDeviceDataType.MAGNETOMETER -> {
                polarDeviceStreamingRepository.stopStreaming(identifier, PmdMeasurementType.MAGNETOMETER)
                settingsCache[feature]?.selectedSettings?.let { updateStreamingRecordingState(identifier, feature, StreamingFeatureState.STATES.STOPPED, it) }
            }
            PolarBleApi.PolarDeviceDataType.PRESSURE -> {
                polarDeviceStreamingRepository.stopStreaming(identifier, PmdMeasurementType.PRESSURE)
                settingsCache[feature]?.selectedSettings?.let { updateStreamingRecordingState(identifier, feature, StreamingFeatureState.STATES.STOPPED, it) }
            }
            PolarBleApi.PolarDeviceDataType.LOCATION -> {
                polarDeviceStreamingRepository.stopStreaming(identifier, PmdMeasurementType.LOCATION)
                settingsCache[feature]?.selectedSettings?.let { updateStreamingRecordingState(identifier, feature, StreamingFeatureState.STATES.STOPPED, it) }
            }
            PolarBleApi.PolarDeviceDataType.TEMPERATURE -> {
                polarDeviceStreamingRepository.stopStreaming(identifier, PmdMeasurementType.TEMPERATURE)
                settingsCache[feature]?.selectedSettings?.let { updateStreamingRecordingState(identifier, feature, StreamingFeatureState.STATES.STOPPED, it) }
            }
            PolarBleApi.PolarDeviceDataType.SKIN_TEMPERATURE -> {
                polarDeviceStreamingRepository.stopStreaming(identifier, PmdMeasurementType.SKIN_TEMP)
                settingsCache[feature]?.selectedSettings?.let { updateStreamingRecordingState(identifier, feature, StreamingFeatureState.STATES.STOPPED, it) }
            }
            PolarBleApi.PolarDeviceDataType.HR -> {
                viewModelScope.launch { polarDeviceStreamingRepository.stopHrStreaming(identifier) }
                updateStreamingRecordingState(identifier, feature, StreamingFeatureState.STATES.STOPPED, emptyMap())
                HrDataHolder.clear()
            }
            PolarBleApi.PolarDeviceDataType.DERIVED_MEASUREMENT -> Log.d(TAG, "Derived measurement stream is not supported")
        }
        finalizeCollector()
    }

    private fun startEcgStream(startTime: LocalDateTime) {
        streamJobs[PolarBleApi.PolarDeviceDataType.ECG]?.cancel()
        streamJobs[PolarBleApi.PolarDeviceDataType.ECG] = viewModelScope.launch(Dispatchers.IO) {
            val settings = try { getStreamSettingsToStartStream(PolarBleApi.PolarDeviceDataType.ECG) } catch (e: Exception) { showError("Failed to get ECG settings", e); return@launch }
            Log.d(TAG, "Start ECG stream with settings: $settings")
            polarDeviceStreamingRepository.getDeviceName(identifier)?.let { collector.startEcgLog(it, startTime) } ?: showError("Failed start ECG stream. Device name is not known")
            updateStreamingRecordingState(identifier, PolarBleApi.PolarDeviceDataType.ECG, StreamingFeatureState.STATES.RECORDING, settings)
            polarDeviceStreamingRepository.startEcgStream(identifier, PolarSensorSetting(settings))
                .catch { error ->
                    handleStreamError(PolarBleApi.PolarDeviceDataType.ECG, "ECG stream failed", error)
                }
                .collect { polarEcgData ->
                    logEcgData(polarEcgData)
                    polarEcgData.samples.forEach { s ->
                        when (s) {
                            is EcgSample -> EcgDataHolder.updateEcg(s.voltage)
                            is FecgSample -> EcgDataHolder.updateEcg(s.ecg)
                        }
                    }
                    val sampleRate = if (polarEcgData.samples.size > 1) StreamUtils.calculateSampleRate(polarEcgData.samples[0].timeStamp, polarEcgData.samples[1].timeStamp) else 0.0
                    _uiEcgStreamDataState.update { EcgSampleDataUiState(identifier = identifier, sampleRate, polarEcgData) }
                }
        }
    }

    private fun startAccStream(startTime: LocalDateTime) {
        streamJobs[PolarBleApi.PolarDeviceDataType.ACC]?.cancel()
        streamJobs[PolarBleApi.PolarDeviceDataType.ACC] = viewModelScope.launch(Dispatchers.IO) {
            val settings = try { getStreamSettingsToStartStream(PolarBleApi.PolarDeviceDataType.ACC) } catch (e: Exception) { showError("Failed to get ACC settings", e); return@launch }
            Log.d(TAG, "Start ACC stream with settings: $settings")
            polarDeviceStreamingRepository.getDeviceName(identifier)?.let { collector.startAccLog(it, startTime) } ?: showError("Failed start ACC stream. Device name is not known")
            updateStreamingRecordingState(identifier, PolarBleApi.PolarDeviceDataType.ACC, StreamingFeatureState.STATES.RECORDING, settings)
            polarDeviceStreamingRepository.startAccStreaming(identifier, PolarSensorSetting(settings))
                .catch { error ->
                    handleStreamError(PolarBleApi.PolarDeviceDataType.ACC, "ACC stream failed", error)
                }
                .collect { accData ->
                    logAccData(accData)
                    val sampleRate = if (accData.samples.size > 1) StreamUtils.calculateSampleRate(accData.samples[0].timeStamp, accData.samples[1].timeStamp) else 0.0
                    _uiAccStreamDataState.update { AccSampleDataUiState(identifier = identifier, calculatedFrequency = sampleRate, sampleData = accData) }
                    accData.samples.forEach { s -> AccDataHolder.updateAcc(s.x, s.y, s.z) }
                }
        }
    }

    private fun startGyroStream(startTime: LocalDateTime) {
        streamJobs[PolarBleApi.PolarDeviceDataType.GYRO]?.cancel()
        streamJobs[PolarBleApi.PolarDeviceDataType.GYRO] = viewModelScope.launch(Dispatchers.IO) {
            val settings = try { getStreamSettingsToStartStream(PolarBleApi.PolarDeviceDataType.GYRO) } catch (e: Exception) { showError("Failed to get Gyro settings", e); return@launch }
            Log.d(TAG, "Start Gyro stream with settings: $settings")
            polarDeviceStreamingRepository.getDeviceName(identifier)?.let { collector.startGyroLog(it, startTime) } ?: showError("Failed start Gyro stream. Device name is not known")
            updateStreamingRecordingState(identifier, PolarBleApi.PolarDeviceDataType.GYRO, StreamingFeatureState.STATES.RECORDING, settings)
            polarDeviceStreamingRepository.startGyroStreaming(identifier, PolarSensorSetting(settings))
                .catch { error ->
                    handleStreamError(PolarBleApi.PolarDeviceDataType.GYRO, "Gyro stream failed", error)
                }
                .collect { polarGyroData ->
                    logGyroData(polarGyroData)
                    val sampleRate = if (polarGyroData.samples.size > 1) StreamUtils.calculateSampleRate(polarGyroData.samples[0].timeStamp, polarGyroData.samples[1].timeStamp) else 0.0
                    _uiGyroStreamDataState.update { GyroSampleDataUiState(identifier = identifier, sampleRate, polarGyroData) }
                }
        }
    }

    private fun startMagnetometerStream(startTime: LocalDateTime) {
        streamJobs[PolarBleApi.PolarDeviceDataType.MAGNETOMETER]?.cancel()
        streamJobs[PolarBleApi.PolarDeviceDataType.MAGNETOMETER] = viewModelScope.launch(Dispatchers.IO) {
            val settings = try { getStreamSettingsToStartStream(PolarBleApi.PolarDeviceDataType.MAGNETOMETER) } catch (e: Exception) { showError("Failed to get Mag settings", e); return@launch }
            Log.d(TAG, "Start Magnetometer stream with settings: $settings")
            polarDeviceStreamingRepository.getDeviceName(identifier)?.let { collector.startMagnetometerLog(it, startTime) } ?: showError("Failed start Mag stream. Device name is not known")
            updateStreamingRecordingState(identifier, PolarBleApi.PolarDeviceDataType.MAGNETOMETER, StreamingFeatureState.STATES.RECORDING, settings)
            polarDeviceStreamingRepository.startMagnetometerStream(identifier, PolarSensorSetting(settings))
                .catch { error ->
                    handleStreamError(PolarBleApi.PolarDeviceDataType.MAGNETOMETER, "Magnetometer stream failed", error)
                }
                .collect { polarMagData ->
                    logMagnetometerData(polarMagData)
                    val sampleRate = if (polarMagData.samples.size > 1) StreamUtils.calculateSampleRate(polarMagData.samples[0].timeStamp, polarMagData.samples[1].timeStamp) else 0.0
                    _uiMagnStreamDataState.update { MagnSampleDataUiState(identifier = identifier, calculatedFrequency = sampleRate, sampleData = polarMagData) }
                }
        }
    }

    private fun startPpiStream(startTime: LocalDateTime) {
        streamJobs[PolarBleApi.PolarDeviceDataType.PPI]?.cancel()
        streamJobs[PolarBleApi.PolarDeviceDataType.PPI] = viewModelScope.launch(Dispatchers.IO) {
            Log.d(TAG, "Start PPI stream")
            polarDeviceStreamingRepository.getDeviceName(identifier)?.let { collector.startPpiLog(it, startTime) } ?: showError("Failed start PPI stream. Device name is not known")
            updateStreamingRecordingState(identifier, PolarBleApi.PolarDeviceDataType.PPI, StreamingFeatureState.STATES.RECORDING)
            polarDeviceStreamingRepository.startPpiStream(identifier)
                .catch { error ->
                    handleStreamError(PolarBleApi.PolarDeviceDataType.PPI, "PPI stream failed", error)
                }
                .collect { ppiSampleData ->
                    logPpiData(ppiSampleData)
                    _uiPpiStreamDataState.update { it.copy(identifier = identifier, sampleData = ppiSampleData.samples[0]) }
                }
        }
    }

    private fun startPpgStream(startTime: LocalDateTime) {
        streamJobs[PolarBleApi.PolarDeviceDataType.PPG]?.cancel()
        streamJobs[PolarBleApi.PolarDeviceDataType.PPG] = viewModelScope.launch(Dispatchers.IO) {
            val settings = try { getStreamSettingsToStartStream(PolarBleApi.PolarDeviceDataType.PPG) } catch (e: Exception) { showError("Failed to get PPG settings", e); return@launch }
            Log.d(TAG, "Start PPG stream with settings: $settings")
            polarDeviceStreamingRepository.getDeviceName(identifier)?.let { collector.startPpgLog(it, startTime) } ?: showError("Failed start PPG stream. Device name is not known")
            updateStreamingRecordingState(identifier, PolarBleApi.PolarDeviceDataType.PPG, StreamingFeatureState.STATES.RECORDING, settings)
            polarDeviceStreamingRepository.startPpgStream(identifier, PolarSensorSetting(settings))
                .catch { error ->
                    handleStreamError(PolarBleApi.PolarDeviceDataType.PPG, "PPG stream failed", error)
                }
                .collect { polarPpgData ->
                    logPpgData(polarPpgData)
                    val sampleRate = if (polarPpgData.samples.size > 1) StreamUtils.calculateSampleRate(polarPpgData.samples[0].timeStamp, polarPpgData.samples[1].timeStamp) else 0.0
                    when (polarPpgData.type) {
                        PolarPpgData.PpgDataType.PPG3_AMBIENT1,
                        PolarPpgData.PpgDataType.FRAME_TYPE_7,
                        PolarPpgData.PpgDataType.FRAME_TYPE_8,
                        PolarPpgData.PpgDataType.FRAME_TYPE_10,
                        PolarPpgData.PpgDataType.FRAME_TYPE_13,
                        PolarPpgData.PpgDataType.FRAME_TYPE_14 ->
                            _uiPpgStreamDataState.update { PpgSampleDataUiState(identifier = identifier, calculatedFrequency = sampleRate, sampleData = polarPpgData) }
                        else -> { /* log only */ }
                    }
                }
        }
    }

    private fun startPressureStream(startTime: LocalDateTime) {
        streamJobs[PolarBleApi.PolarDeviceDataType.PRESSURE]?.cancel()
        streamJobs[PolarBleApi.PolarDeviceDataType.PRESSURE] = viewModelScope.launch(Dispatchers.IO) {
            val settings = try { getStreamSettingsToStartStream(PolarBleApi.PolarDeviceDataType.PRESSURE) } catch (e: Exception) { showError("Failed to get Pressure settings", e); return@launch }
            Log.d(TAG, "Start Pressure stream with settings: $settings")
            polarDeviceStreamingRepository.getDeviceName(identifier)?.let { collector.startPressureLog(it, startTime) } ?: showError("Failed start Pressure stream. Device name is not known")
            updateStreamingRecordingState(identifier, PolarBleApi.PolarDeviceDataType.PRESSURE, StreamingFeatureState.STATES.RECORDING, settings)
            polarDeviceStreamingRepository.startPressureStream(identifier, PolarSensorSetting(settings))
                .catch { error ->
                    handleStreamError(PolarBleApi.PolarDeviceDataType.PRESSURE, "Pressure stream failed", error)
                }
                .collect { polarPressureData ->
                    logPressureData(polarPressureData)
                    val sampleRate = if (polarPressureData.samples.size > 1) StreamUtils.calculateSampleRate(polarPressureData.samples[0].timeStamp, polarPressureData.samples[1].timeStamp) else 0.0
                    _uiPressureStreamDataState.update { PressureSampleDataUiState(identifier = identifier, calculatedFrequency = sampleRate, sampleData = polarPressureData) }
                }
        }
    }

    private fun startLocationStream(startTime: LocalDateTime) {
        streamJobs[PolarBleApi.PolarDeviceDataType.LOCATION]?.cancel()
        streamJobs[PolarBleApi.PolarDeviceDataType.LOCATION] = viewModelScope.launch(Dispatchers.IO) {
            val settings = try { getStreamSettingsToStartStream(PolarBleApi.PolarDeviceDataType.LOCATION) } catch (e: Exception) { showError("Failed to get Location settings", e); return@launch }
            Log.d(TAG, "Start Location stream with settings: $settings")
            polarDeviceStreamingRepository.getDeviceName(identifier)?.let { collector.startLocationLog(it, startTime) } ?: showError("Failed start Location stream. Device name is not known")
            updateStreamingRecordingState(identifier, PolarBleApi.PolarDeviceDataType.LOCATION, StreamingFeatureState.STATES.RECORDING, settings)
            polarDeviceStreamingRepository.startLocationStream(identifier, PolarSensorSetting(settings))
                .catch { error ->
                    handleStreamError(PolarBleApi.PolarDeviceDataType.LOCATION, "Location stream failed", error)
                }
                .collect { polarLocationData ->
                    logLocationData(polarLocationData)
                    when (val sample = polarLocationData.samples.firstOrNull()) {
                        is GpsCoordinatesSample -> {
                            val sampleRate = if (polarLocationData.samples.size > 1) StreamUtils.calculateSampleRate((polarLocationData.samples[0] as GpsCoordinatesSample).timeStamp, (polarLocationData.samples[1] as GpsCoordinatesSample).timeStamp) else 0.0
                            _uiLocationStreamDataState.update { LocationSampleDataUiState(identifier = identifier, calculatedFrequency = sampleRate, sampleData = polarLocationData) }
                        }
                        else -> { /* satellite/NMEA data logged only */ }
                    }
                }
        }
    }

    private fun startTemperatureStream(startTime: LocalDateTime) {
        streamJobs[PolarBleApi.PolarDeviceDataType.TEMPERATURE]?.cancel()
        streamJobs[PolarBleApi.PolarDeviceDataType.TEMPERATURE] = viewModelScope.launch(Dispatchers.IO) {
            val settings = try { getStreamSettingsToStartStream(PolarBleApi.PolarDeviceDataType.TEMPERATURE) } catch (e: Exception) { showError("Failed to get Temperature settings", e); return@launch }
            Log.d(TAG, "Start Temperature stream with settings: $settings")
            polarDeviceStreamingRepository.getDeviceName(identifier)?.let { collector.startTemperatureLog(it, startTime) } ?: showError("Failed start Temperature stream. Device name is not known")
            updateStreamingRecordingState(identifier, PolarBleApi.PolarDeviceDataType.TEMPERATURE, StreamingFeatureState.STATES.RECORDING, settings)
            polarDeviceStreamingRepository.startTemperatureStreaming(identifier, PolarSensorSetting(settings))
                .catch { error ->
                    handleStreamError(PolarBleApi.PolarDeviceDataType.TEMPERATURE, "Temperature stream failed", error)
                }
                .collect { polarTemperatureData ->
                    logTemperatureData(polarTemperatureData)
                    val sampleRate = if (polarTemperatureData.samples.size > 1) StreamUtils.calculateSampleRate(polarTemperatureData.samples[0].timeStamp, polarTemperatureData.samples[1].timeStamp) else 0.0
                    _uiTemperatureStreamDataState.update { TemperatureSampleDataUiState(identifier = identifier, calculatedFrequency = sampleRate, sampleData = polarTemperatureData) }
                }
        }
    }

    private fun startSkinTemperatureStream(startTime: LocalDateTime) {
        streamJobs[PolarBleApi.PolarDeviceDataType.SKIN_TEMPERATURE]?.cancel()
        streamJobs[PolarBleApi.PolarDeviceDataType.SKIN_TEMPERATURE] = viewModelScope.launch(Dispatchers.IO) {
            val settings = try { getStreamSettingsToStartStream(PolarBleApi.PolarDeviceDataType.SKIN_TEMPERATURE) } catch (e: Exception) { showError("Failed to get SkinTemp settings", e); return@launch }
            Log.d(TAG, "Start Skin Temperature stream with settings: $settings")
            polarDeviceStreamingRepository.getDeviceName(identifier)?.let { collector.startSkinTemperatureLog(it, startTime) } ?: showError("Failed start Skin Temperature stream. Device name is not known")
            updateStreamingRecordingState(identifier, PolarBleApi.PolarDeviceDataType.SKIN_TEMPERATURE, StreamingFeatureState.STATES.RECORDING, settings)
            polarDeviceStreamingRepository.startSkinTemperatureStreaming(identifier, PolarSensorSetting(settings))
                .catch { error ->
                    handleStreamError(PolarBleApi.PolarDeviceDataType.SKIN_TEMPERATURE, "Skin temperature stream failed", error)
                }
                .collect { polarTemperatureData ->
                    logSkinTemperatureData(polarTemperatureData)
                    val sampleRate = if (polarTemperatureData.samples.size > 1) StreamUtils.calculateSampleRate(polarTemperatureData.samples[0].timeStamp, polarTemperatureData.samples[1].timeStamp) else 0.0
                    _uiSkinTemperatureStreamDataState.update { SkinTemperatureSampleDataUiState(identifier = identifier, calculatedFrequency = sampleRate, sampleData = polarTemperatureData) }
                }
        }
    }

    @Throws(IOException::class)
    private fun logEcgData(ecgData: PolarEcgData) {
        for (sample in ecgData.samples) {
            when (sample) {
                is EcgSample -> collector.logEcg(sample.timeStamp, sample.voltage)
                is FecgSample -> collector.logFecg(
                    sample.timeStamp,
                    ecg = sample.ecg,
                    bioz = sample.bioz,
                    status = sample.status
                )
            }
        }
    }

    @Throws(IOException::class)
    private fun logAccData(accData: PolarAccelerometerData) {
        for (sample in accData.samples) {
            collector.logAcc(sample.timeStamp, sample.x, sample.y, sample.z)
        }
    }

    @Throws(IOException::class)
    private fun logGyroData(gyroData: PolarGyroData) {
        for (sample in gyroData.samples) {
            collector.logGyro(sample.timeStamp, sample.x, sample.y, sample.z)
        }
    }

    @Throws(IOException::class)
    private fun logMagnetometerData(magnetometerData: PolarMagnetometerData) {
        for (sample in magnetometerData.samples) {
            collector.logMagnetometer(sample.timeStamp, sample.x, sample.y, sample.z)
        }
    }

    @Throws(IOException::class)
    private fun logPressureData(pressureData: PolarPressureData) {
        for (sample in pressureData.samples) {
            collector.logPressure(sample.timeStamp, sample.pressure)
        }
    }

    @Throws(IOException::class)
    private fun logLocationData(locationData: PolarLocationData) {
        for (sample in locationData.samples) {
            when (sample) {
                is GpsCoordinatesSample -> collector.logLocationCoordinates(sample.timeStamp, sample)
                is GpsSatelliteDilutionSample -> collector.logLocationDilution(sample.timeStamp, sample)
                is GpsSatelliteSummarySample -> collector.logLocationSatelliteSummary(sample.timeStamp, sample)
                is GpsNMEASample -> collector.logLocationNmeaSummary(sample.timeStamp, sample)
            }
        }
    }

    @Throws(IOException::class)
    private fun logTemperatureData(temperatureData: PolarTemperatureData) {
        for (sample in temperatureData.samples) {
            collector.logTemperature(sample.timeStamp, sample.temperature)
        }
    }

    @Throws(IOException::class)
    private fun logPpgData(polarPpgData: PolarPpgData) {
        collector.logPpgData(polarPpgData)
    }

    @Throws(IOException::class)
    private fun logPpiData(ppiSampleData: PolarPpiData) {
        for (sample in ppiSampleData.samples) {
            collector.logPpi(sample.ppi, sample.errorEstimate, sample.blockerBit, sample.skinContactStatus, sample.skinContactSupported, sample.hr, sample.timeStamp)
        }
    }

    @Throws(IOException::class)
    private fun logHrData(hrSampleData: PolarHrData) {
        for (sample in hrSampleData.samples) {
            collector.logHr(phoneCalendarTimeAsPolarEpochNs(), data = sample)
        }
    }

    @Throws(IOException::class)
    private fun logSkinTemperatureData(temperatureData: PolarTemperatureData) {
        for (sample in temperatureData.samples) {
            collector.logSkinTemperature(sample.timeStamp, sample.temperature)
        }
    }

    private fun startRecTimer() {
        if (recordingTimerJob?.isActive == true) return
        recordingTimerJob = viewModelScope.launch(Dispatchers.IO) {
            var time = 0L
            while (true) {
                val hours = (time / 3600).toInt()
                val minutes = (time / 60 % 60).toInt()
                val seconds = (time % 60).toInt()
                updateOnlineRecordingUiState(identifier = "", timer = String.format("%02d:%02d:%02d", hours, minutes, seconds))
                delay(1_000L)
                time++
            }
        }
    }

    private fun stopRecTimer() {
        recordingTimerJob?.cancel()
        recordingTimerJob = null
    }

    private fun updateOnlineRecordingUiState(identifier: String, timer: String = "") {
        _uiOnlineRecordingState.update {
            it.copy(identifier = identifier, timer = "")
        }
    }

    private fun showError(errorDescription: String, errorThrowable: Throwable? = null) {
        Log.e(TAG, "Show error: $errorDescription. Error reason $errorThrowable")
        _uiShowError.tryEmit(MessageUiState(header = errorDescription, description = errorThrowable?.message))
    }

    private fun updateStreamingRecordingState(identifier: String, feature: PolarBleApi.PolarDeviceDataType, state: StreamingFeatureState.STATES, settings: Map<PolarSensorSetting.SettingType, Int> = emptyMap()) {
        if (feature == PolarBleApi.PolarDeviceDataType.HR && state != StreamingFeatureState.STATES.RECORDING) {
            _uiHrChargingWarning.value = false
        }
        _uiStreamingState.update {
            val newSettings: Map<PolarSensorSetting.SettingType, Int> = settings.ifEmpty {
                if (state == StreamingFeatureState.STATES.PAUSED) {
                    // keep the settings
                    _uiStreamingState.value.streamingRecordingState[feature]?.settings ?: emptyMap()
                } else {
                    emptyMap()
                }
            }

            val updatedRecordingStates = it.streamingRecordingState.clone()
            updatedRecordingStates[feature] = StreamingFeatureState(state = state, settings = newSettings)
            it.copy(identifier = identifier, streamingRecordingState = updatedRecordingStates)
        }
    }

    override fun onCleared() {
        super.onCleared()
        synchronized(streamJobs) {
            for (job in streamJobs.values) {
                job?.cancel()
            }
            streamJobs.clear()
        }
        stopRecTimer()
        // Close the files that stay open for a reconnection that did not happen.
        // viewModelScope is cancelled here, so use a new scope. Do the file work off the main thread.
        CoroutineScope(Dispatchers.IO).launch {
            try { collector.finalizeAllStreams() } catch (e: Exception) { Log.e(TAG, "Failed to finalize stream files", e) }
        }
    }

    private suspend fun waitForFeatureReady(feature: PolarBleApi.PolarDeviceDataType): Boolean {
        val sdkFeature = if (feature == PolarBleApi.PolarDeviceDataType.HR) {
            PolarBleApi.PolarBleSdkFeature.FEATURE_HR
        } else {
            PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING
        }
        val pollIntervalMs = 500L
        val maxPolls = 60
        repeat(maxPolls) {
            if (polarDeviceStreamingRepository.isFeatureReady(identifier, sdkFeature)) return true
            delay(pollIntervalMs)
        }
        return false
    }

    internal suspend fun handleStreamError(feature: PolarBleApi.PolarDeviceDataType, errorMsg: String, error: Throwable) {
        if (StreamUtils.isDeviceInitiatedStop(error)) {
            _uiHrChargingWarning.value = false
            // Notify before cleanup cancels this job; channel/SDK errors may wrap the cause.
            _uiDeviceStoppedStream.tryEmit(feature)
        }
        // After a BLE drop, all streams usually fail at about the same time.
        // Their error handlers then run in parallel. The mutex lets one handler run at a time.
        // The first handler stops all stream jobs. A later handler finds no jobs.
        // Remember every running stream here, so that all of them restart after reconnection.
        // Do not close the data files here. After reconnection, the streams write to the same files.
        streamErrorMutex.withLock {
            // An earlier handler can cancel this job before it takes a free lock.
            // Stop here. A late handler must not stop the streams that restarted after reconnect.
            // It must not add an old restart to the queue.
            currentCoroutineContext().ensureActive()
            val jobsToStop = synchronized(streamJobs) {
                streamJobs.entries
                    .filter { it.value != null }
                    .associate { it.key to it.value!! }
                    .also { streamJobs.clear() }
            }
            val activeFeatures = jobsToStop.filterValues { it.isActive }.keys
            synchronized(streamsToRestart) {
                streamsToRestart.add(feature)
                streamsToRestart.addAll(activeFeatures)
            }
            activeFeatures.filter { it != feature }.forEach {
                updateStreamingRecordingState(identifier, it, StreamingFeatureState.STATES.STOPPED)
            }
            updateStreamingRecordingState(identifier, feature, StreamingFeatureState.STATES.STOPPED)
            jobsToStop.values.forEach { it.cancel() }
            // No reconnection follows an error that is not a disconnect. Close the files now.
            if (jobsToStop.isNotEmpty() && !isDisconnectError(error)) {
                finalizeCollector()
            }
            settingsCache[feature]?.selectedSettings?.let { updateStreamingRecordingState(identifier, feature, StreamingFeatureState.STATES.STOPPED, it) }
        }
    }

    private fun isDisconnectError(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.any { it is PolarDeviceDisconnected || it is BleDisconnected }

    private fun finalizeCollector() {
        recordingSessionStartTime = null
        finalizeJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val fileUris = collector.finalizeAllStreams()
                if (fileUris.isNotEmpty()) {
                    // Link the marker to the data files of this session. The fragment can be hidden now.
                    StreamFileUris.findMarkerLinks(fileUris)?.let { (markerUri, dataUris) ->
                        withContext(Dispatchers.Main) { linkMarkerToDataFiles(markerUri, dataUris) }
                    }
                    _shareFiles.update { fileUris }
                }
            } catch (e: Exception) {
                showError("Failed to finalize stream files", e)
            }
        }
    }
}

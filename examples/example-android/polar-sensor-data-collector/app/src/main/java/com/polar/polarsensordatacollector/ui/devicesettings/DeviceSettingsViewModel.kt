package com.polar.polarsensordatacollector.ui.devicesettings

import android.app.Application
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.polar.polarsensordatacollector.repository.PolarDeviceRepository
import com.polar.polarsensordatacollector.repository.ResultOfRequest
import com.polar.polarsensordatacollector.repository.SdkMode
import com.polar.polarsensordatacollector.ui.landing.ONLINE_OFFLINE_KEY_DEVICE_ID
import com.polar.polarsensordatacollector.ui.physicalconfig.PhysicalConfigActivity
import com.polar.polarsensordatacollector.ui.utils.MessageUiState
import com.polar.sdk.api.model.FirmwareUpdateStatus
import com.polar.sdk.api.model.CheckFirmwareUpdateStatus
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import android.content.Context
import android.content.Intent
import com.polar.polarsensordatacollector.R
import com.polar.sdk.api.PolarBleApi
import com.polar.sdk.api.PolarDeviceTelemetryType
import com.polar.sdk.api.errors.PolarBleSdkInternalException
import com.polar.sdk.api.errors.PolarDeviceNotConnected
import com.polar.sdk.api.errors.PolarDeviceNotFound
import com.polar.sdk.api.errors.PolarServiceNotAvailable
import com.polar.sdk.api.model.PolarDiskSpaceData
import com.polar.sdk.api.model.PolarDeviceLog
import com.polar.sdk.api.model.sleep.PolarSleepRecordingStatus
import com.polar.sdk.api.model.PolarPhysicalConfiguration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

sealed class StatusReadTime {
    object Completed : StatusReadTime()
    object InProgress : StatusReadTime()
}

sealed class StatusWriteTime {
    object Completed : StatusWriteTime()
    object InProgress : StatusWriteTime()
}

data class SdkModeUiState(
    val isAvailable: Boolean = false,
    val sdkModeState: SdkMode.STATE = SdkMode.STATE.DISABLED,
    val sdkModeLedState: SdkMode.STATE = SdkMode.STATE.ENABLED,
    val ppiModeLedState: SdkMode.STATE = SdkMode.STATE.ENABLED,
    val isSwitchEnabled: Boolean = true,
    val isLoading: Boolean = false
)

data class SecurityUiState(
    val isAvailable: Boolean = false,
    val isEnabled: Boolean = false,
    val isLoading: Boolean = false
)

data class DeviceSecurityModeUiState(
    val secure: Boolean? = null,
    val isLoading: Boolean = false
)

data class BleMultiConnectionUiState(
    val isEnabled: Boolean = false,
    val isSwitchEnabled: Boolean = true,
    val isLoading: Boolean = false
)

data class SleepRecordingState(
    val status: PolarSleepRecordingStatus?,
    val isLoading: Boolean = false
)

data class SettingsSupportUiState(
    val support: Boolean?
)

data class DeviceToHostNotificationsUiState(
    val isObserving: Boolean = false
)

data class SensorInitiatedSecurityModeUiState(
    val isEnabled: Boolean = false,
    val isSwitchEnabled: Boolean = true,
    val isLoading: Boolean = false
)

data class TelemetryUiState(
    val isEnabled: Boolean = false,
    val isAvailable: Boolean = false
)

@HiltViewModel
internal class DeviceSettingsViewModel @Inject constructor(
    private val polarDeviceStreamingRepository: PolarDeviceRepository,
    private val state: SavedStateHandle,
    private val application: Application
) : ViewModel() {

    companion object {
        private const val TAG = "DeviceSettingsViewModel"

        // Minimum time to keep a loading indicator visible so fast API replies do not
        // finish before the fragment's UI collector starts observing the state.
        private const val MIN_LOADING_DURATION_MS = 400L
    }

    private val identifier: String = state.get<String>(ONLINE_OFFLINE_KEY_DEVICE_ID) ?: throw Exception("Device settings viewModel must know the identifier")

    private val _uiIdentifier = MutableStateFlow(identifier)
    val uiIdentifier: StateFlow<String> = _uiIdentifier.asStateFlow()

    suspend fun exportDeviceLogs(): ResultOfRequest<List<PolarDeviceLog>> =
        polarDeviceStreamingRepository.exportDeviceLogs(identifier)

    private val _uiShowError = MutableSharedFlow<MessageUiState>(extraBufferCapacity = 1)
    val uiShowError: SharedFlow<MessageUiState> = _uiShowError.asSharedFlow()

    private val _uiShowInfo = MutableSharedFlow<MessageUiState>(extraBufferCapacity = 1)
    val uiShowInfo: SharedFlow<MessageUiState> = _uiShowInfo.asSharedFlow()

    private val _uiSdkModeState = MutableStateFlow(SdkModeUiState())
    val uiSdkModeState: StateFlow<SdkModeUiState> = _uiSdkModeState.asStateFlow()

    private val _uiSecurityState: MutableStateFlow<SecurityUiState> = MutableStateFlow(SecurityUiState())
    val uiSecurityState: StateFlow<SecurityUiState> = _uiSecurityState.asStateFlow()

    private val _uiDeviceSecurityMode = MutableStateFlow(DeviceSecurityModeUiState())
    val uiDeviceSecurityMode: StateFlow<DeviceSecurityModeUiState> = _uiDeviceSecurityMode.asStateFlow()

    private val _uiReadTimeStatus = MutableStateFlow<StatusReadTime>(StatusReadTime.Completed)
    val uiReadTimeStatus: StateFlow<StatusReadTime> = _uiReadTimeStatus.asStateFlow()

    private val _uiWriteTimeStatus = MutableStateFlow<StatusWriteTime>(StatusWriteTime.Completed)
    val uiWriteTimeStatus: StateFlow<StatusWriteTime> = _uiWriteTimeStatus.asStateFlow()

    private val _uiFirmwareUpdateStatus = MutableStateFlow<String>("")
    val uiFirmwareUpdateStatus: StateFlow<String> = _uiFirmwareUpdateStatus.asStateFlow()

    private val _uiFirmwareUpdateInProgress = MutableStateFlow(false)
    val uiFirmwareUpdateInProgress: StateFlow<Boolean> = _uiFirmwareUpdateInProgress.asStateFlow()

    private val _uiCheckFirmwareUpdateStatus = MutableStateFlow<CheckFirmwareUpdateStatus>(
        CheckFirmwareUpdateStatus.CheckFwUpdateNotAvailable("Initial state")
    )
    val uiCheckFirmwareUpdateStatus: StateFlow<CheckFirmwareUpdateStatus> = _uiCheckFirmwareUpdateStatus.asStateFlow()
    private var firmwareCheckJob: Job? = null
    private var firmwareUpdateJob: Job? = null

    val currentFirmwareUpdateApiBaseUrl: String?
        get() = polarDeviceStreamingRepository.firmwareUpdateApiBaseUrl

    private var _currentDeviceUserLocationIndex = MutableStateFlow<Int>(0)

    private val _connectionStatus = MutableStateFlow(false)
    val connectionStatus: StateFlow<Boolean> get() = _connectionStatus.asStateFlow()

    private var _uiMultiBleModeState = MutableStateFlow(BleMultiConnectionUiState())
    val uiMultiBleModeState: StateFlow<BleMultiConnectionUiState> = _uiMultiBleModeState.asStateFlow()

    private var _uiSensorInitiatedSecurityModeState = MutableStateFlow(SensorInitiatedSecurityModeUiState())
    val uiSensorInitiatedSecurityModeState: StateFlow<SensorInitiatedSecurityModeUiState> = _uiSensorInitiatedSecurityModeState.asStateFlow()

    private val _sleepRecordingState = MutableStateFlow(SleepRecordingState(status = null))
    val sleepRecordingState: StateFlow<SleepRecordingState> = _sleepRecordingState.asStateFlow()

    var physInfo: PolarPhysicalConfiguration? = null
        private set

    private val _uiSettingsSupportUiState = MutableStateFlow(false)
    val uiSettingsSupportUiState: StateFlow<Boolean> = _uiSettingsSupportUiState.asStateFlow()

    private val _uiDeviceToHostNotificationsState = MutableStateFlow(DeviceToHostNotificationsUiState())
    val uiDeviceToHostNotificationsState: StateFlow<DeviceToHostNotificationsUiState> = _uiDeviceToHostNotificationsState.asStateFlow()

    private val _watchFaceConfigAvailable = MutableStateFlow(false)
    val watchFaceConfigAvailable: StateFlow<Boolean> = _watchFaceConfigAvailable.asStateFlow()

    private var d2hNotificationsJob: Job? = null
    private var sleepRecordingStateJob: Job? = null
    private var telemetryData: MutableList<ByteArray> = mutableListOf()

    private val _telemetryAvailable = MutableStateFlow(false)
    val telemetryAvailable: StateFlow<Boolean> = _telemetryAvailable.asStateFlow()

    private val _uiTelemetryState: MutableStateFlow<TelemetryUiState> = MutableStateFlow(TelemetryUiState())
    val uiTelemetryState: StateFlow<TelemetryUiState> = _uiTelemetryState.asStateFlow()
    lateinit var selectedTelemetryType: PolarDeviceTelemetryType
    private var chunkIndex: Int = 0

    init {
        viewModelScope.launch {
            polarDeviceStreamingRepository.sdkModeState
                .filter { it.identifier == identifier }
                .collect { sdkMode ->
                    updateSdkModeUiState(
                        isAvailable = sdkMode.isAvailable,
                        isEnabled = sdkMode.sdkModeState,
                        sdkModeLedState = sdkMode.sdkModeLedAnimation,
                        ppiModeLedState = sdkMode.ppiModeLedAnimation
                    )
                }
        }

        viewModelScope.launch {
            polarDeviceStreamingRepository.availableFeatures
                .filter { it.identifier == identifier }
                .collect { deviceStreamsAvailable ->
                    if (deviceStreamsAvailable.availableOfflineFeatures.any { it.value == true }) {
                        updateUiOfflineRecordingSettings(offlineRecordingEnabled = true)
                    } else {
                        updateUiOfflineRecordingSettings(offlineRecordingEnabled = false)
                    }
                }
        }

        viewModelScope.launch {
            polarDeviceStreamingRepository.isOfflineRecordingSecurityEnabled
                .collect { isSecurityEnabled ->
                    updateSecurityUiState(isSecurityEnabled)
                }
        }

        viewModelScope.launch {
            polarDeviceStreamingRepository.sdkFeaturesReady
                .filter { it.identifier == identifier }
                .collect { event ->
                    _watchFaceConfigAvailable.update {
                        event.readyFeatures.contains(PolarBleApi.PolarBleSdkFeature.FEATURE_WATCH_FACES_CONFIGURATION)
                    }
                }
        }

        viewModelScope.launch {
            polarDeviceStreamingRepository.sdkFeaturesReady
                .filter { it.identifier == identifier }
                .collect { event -> _telemetryAvailable.update {
                        event.readyFeatures.contains(PolarBleApi.PolarBleSdkFeature.FEATURE_TELEMETRY)
                    }
                }
        }

        viewModelScope.launch {
            var isEnabled = false
            var isAvailable = false
            polarDeviceStreamingRepository.isTelemetryEnabled
                .collect { enabled ->
                    isEnabled = enabled
                }
            polarDeviceStreamingRepository.isTelemetryAvailable
                .collect { available ->
                    isAvailable = available
                }

            updateTelemetryUiState(isEnabled, isAvailable)
        }

        getSdkModeStatus()
        getSecurityStatus()
        getBleMultiConnectionModeStatus()
        getSensorInitiatedSecurityModeEnabledStatus()
        setDeviceUserLocationDefault()
        observeSleepRecordingStatus()
        checkFirmwareUpdate()
        getDeviceSettingsSupportUiState()
    }

    override fun onCleared() {
        super.onCleared()
        d2hNotificationsJob?.cancel()
        sleepRecordingStateJob?.cancel()
    }

    private fun updateUiOfflineRecordingSettings(offlineRecordingEnabled: Boolean) {
        _uiSecurityState.update {
            it.copy(isAvailable = offlineRecordingEnabled)
        }
    }


    fun sdkModeToggle() {
        viewModelScope.launch(Dispatchers.IO) {
            polarDeviceStreamingRepository.sdkModeToggle(identifier)
        }
    }

    fun sdkModeLedAnimation() {
        viewModelScope.launch {
            polarDeviceStreamingRepository.setSdkModeLedConfig(identifier)
        }
    }

    fun ppiModeLedAnimation() {
        viewModelScope.launch {
            polarDeviceStreamingRepository.setPpiModeLedConfig(identifier)
        }
    }

    fun toggleDeviceToHostNotifications() {
        viewModelScope.launch {
            if (_uiDeviceToHostNotificationsState.value.isObserving) {
                stopDeviceToHostNotifications()
            } else {
                startDeviceToHostNotifications()
            }
        }
    }

    private fun startDeviceToHostNotifications() {
        d2hNotificationsJob = viewModelScope.launch {
            _uiDeviceToHostNotificationsState.update { it.copy(isObserving = true) }
            polarDeviceStreamingRepository.observeDeviceToHostNotifications(identifier)
                .catch { error ->
                    _uiDeviceToHostNotificationsState.update { it.copy(isObserving = false) }
                    showError("D2H Notification failed", error.toString())
                    Log.e(TAG, "Device to host notification observation failed: ${error.message}")
                }
                .collect { notification ->
                    val message = "${notification.notificationType} with ${notification.parameters.size} bytes"
                    showInfo("D2H Notification", message)
                    Log.d(TAG, "Device to host notification received: $message, param: ${notification.parsedParameters}")
                }
            _uiDeviceToHostNotificationsState.update { it.copy(isObserving = false) }
            Log.d(TAG, "Device to host notification observation completed")
        }
    }

    private fun stopDeviceToHostNotifications() {
        d2hNotificationsJob?.cancel()
        d2hNotificationsJob = null
        _uiDeviceToHostNotificationsState.update { it.copy(isObserving = false) }
        Log.d(TAG, "Device to host notification observation stopped")
    }

    fun openPhysicalConfigActivity(context: Context) {
        val intent = Intent(context, PhysicalConfigActivity::class.java)
        intent.putExtra(ONLINE_OFFLINE_KEY_DEVICE_ID, identifier)
        context.startActivity(intent)
    }

    fun openDeviceAlarmsActivity(context: Context) {
        val intent = Intent(context, DeviceAlarmsActivity::class.java)
        intent.putExtra(ONLINE_OFFLINE_KEY_DEVICE_ID, identifier)
        context.startActivity(intent)
    }

    fun getFtuInfo() {
        viewModelScope.launch {
            try {
                val result = polarDeviceStreamingRepository.getFtuInfo(identifier)
                showInfo("Has FTU been done", result.toString())
            } catch (error: Exception) {
                showError("Fetching FTU information failed", error.toString())
            }
        }
    }

    suspend fun getUserPhysicalInfo() {
        viewModelScope.run {
            when (val result = polarDeviceStreamingRepository.getUserPhysicalConfiguration(identifier)) {
                is ResultOfRequest.Success -> {
                    physInfo = result.value
                }
                is ResultOfRequest.Failure -> {
                    Log.e(TAG, "Fetching Device Physical Info failed: ${result.throwable?.message ?: result.message}")
                    physInfo = null
                }
            }
        }
    }

    // Fire-and-forget: the device command runs in the repository's own long-lived scope so that
    // it isn't cancelled when this ViewModel's scope is torn down. The caller (DeviceSettingsFragment)
    // immediately removes the device's UI after triggering this, which would otherwise race with
    // and cancel the command mid-flight, misreporting a successful write as "failed".
    fun doRestart() {
        polarDeviceStreamingRepository.doRestart(identifier) { result ->
            result.onSuccess {
                Log.d(TAG, "Device is restarting")
            }.onFailure { error ->
                Log.e(TAG, "Device restart failed: $error")
            }
        }
    }

    fun doFactoryReset(preservePairingInformation: Boolean = false) {
        polarDeviceStreamingRepository.doFactoryReset(identifier, preservePairingInformation) { result ->
            result.onSuccess {
                Log.d(TAG, "Factory reset on device $identifier is ongoing. preservePairingInformation=$preservePairingInformation")
                showInfo(
                    "Factory reset",
                    "Factory reset triggered on device $identifier." +
                            if (preservePairingInformation) " Pairing information will be preserved." else ""
                )
            }.onFailure { error ->
                Log.e(TAG, "Factory reset failed: $error")
                showError("Factory reset failed", error.message ?: error.toString())
            }
        }
    }

    fun setFirmwareUpdateApiBaseUrl(baseUrl: String?) {
        if (_uiFirmwareUpdateInProgress.value) return
        if (polarDeviceStreamingRepository.setFirmwareUpdateApiBaseUrl(baseUrl)) checkFirmwareUpdate()
    }

    fun doFirmwareUpdate(firmwareUrl: String = "") {
        if (_uiFirmwareUpdateInProgress.value) return
        _uiFirmwareUpdateInProgress.value = true
        firmwareCheckJob?.cancel()
        firmwareUpdateJob = viewModelScope.launch {
            polarDeviceStreamingRepository.doFirmwareUpdate(identifier, firmwareUrl)
                .catch { throwable ->
                    _uiFirmwareUpdateStatus.value = FirmwareUpdateStatus.FwUpdateFailed("${throwable.message}").toString()
                    showError("Firmware update failed", errorDescription = throwable.message.toString())
                }
                .collect { status ->
                    _uiFirmwareUpdateStatus.value = status.details
                    if (status is FirmwareUpdateStatus.FwUpdateFailed) {
                        showError("Firmware update failed", errorDescription = status.details)
                    } else {
                        showInfo("Firmware update", description = status.details)
                    }
                }
        }
        firmwareUpdateJob?.invokeOnCompletion { _uiFirmwareUpdateInProgress.value = false }
    }

    fun startTelemetryStream(telemetryType: PolarDeviceTelemetryType) {
        if (telemetryType != null) {
            val telemetryConfig = polarDeviceStreamingRepository.getDeviceTelemetryConfiguration(telemetryType, identifier)
            if (telemetryConfig.supportedFeatures == null || telemetryConfig.supportedFeatures != 0) {
                showInfo(
                    "Telemetry not supported:",
                    "Telemetry type ${telemetryType.name} is not supported on this device."
                )
                return
            }
            selectedTelemetryType = telemetryType
            viewModelScope.launch(Dispatchers.IO) {
                showInfo(
                    "Telemetry configuration:",
                    "deviceIdentifier=${telemetryConfig.deviceIdentifier}, dataUri=${telemetryConfig.dataUri}, supportedFeatures=${telemetryConfig.supportedFeatures}",
                    2
                )
                try {
                    polarDeviceStreamingRepository.startTelemetry(telemetryType, identifier)
                        .collect { event ->
                            chunkIndex++
                            Log.d(
                                TAG,
                                "Telemetry chunk received: ${event.payload.size}  bytes (total $chunkIndex chunks)"
                            )
                            showInfo(
                                "Telemetry chunk #$chunkIndex received bytes (total $chunkIndex chunks)",
                                "${event.payload.size.toString()} from device $identifier",
                                2
                            )
                        }
                } catch (error: Exception) {
                    showError("Telemetry stream failed", error.toString())
                    throw error
                }
            }
        }
    }

    fun stopTelemetryStream() {
        if (selectedTelemetryType != null) {
            viewModelScope.launch {
                try {
                    polarDeviceStreamingRepository.stopTelemetry(selectedTelemetryType, identifier)
                    showInfo("Telemetry stream stopped", "", 10)
                } catch (error: Exception) {
                    Log.e(TAG, "Telemetry stream stop failed: $error.toString()")
                    showError("Telemetry stream stop failed", error.toString())
                }
            }
        }
    }

    private fun checkFirmwareUpdate() {
        firmwareCheckJob?.cancel()
        val checking = application.getString(R.string.firmware_update_checking)
        _uiCheckFirmwareUpdateStatus.value = CheckFirmwareUpdateStatus.CheckFwUpdateNotAvailable(checking)
        firmwareCheckJob = viewModelScope.launch {
            firmwareUpdateJob?.join()
            _uiFirmwareUpdateStatus.value = checking
            polarDeviceStreamingRepository.checkFirmwareUpdate(identifier)
                .catch { throwable ->
                    val message = application.getString(R.string.firmware_update_check_failed)
                    _uiCheckFirmwareUpdateStatus.value = CheckFirmwareUpdateStatus.CheckFwUpdateFailed(message)
                    _uiFirmwareUpdateStatus.value = message
                    showError(message, errorDescription = throwable.message ?: "")
                }
                .collect { status ->
                    _uiCheckFirmwareUpdateStatus.value = status
                    when (status) {
                        is CheckFirmwareUpdateStatus.CheckFwUpdateAvailable -> {
                            _uiFirmwareUpdateStatus.value = application.getString(
                                R.string.firmware_update_available ,
                                status.version
                            ) + if (status.mandatoryUpdate) {
                                " " + application.getString(R.string.firmware_update_mandatory)
                            } else {
                                " " + application.getString(R.string.firmware_update_optional)
                            }
                        }
                        is CheckFirmwareUpdateStatus.CheckFwUpdateNotAvailable -> {
                            _uiFirmwareUpdateStatus.value = status.details
                        }
                        is CheckFirmwareUpdateStatus.CheckFwUpdateFailed -> {
                            _uiFirmwareUpdateStatus.value = FirmwareUpdateStatus.FwUpdateFailed(status.details).toString()
                            showError(application.getString(R.string.firmware_update_check_failed), errorDescription = status.details)
                        }
                    }
                }
        }
    }

    fun openUserDeviceSettingsActivity(context: Context) {
        viewModelScope.launch {
            when (val result = polarDeviceStreamingRepository.getDeviceUserSettings(identifier)) {
                is ResultOfRequest.Success -> {
                    if (result.value != null) {
                        val intent = Intent(context, UserDeviceSettingsActivity::class.java)
                        intent.putExtra("IDENTIFIER", identifier)
                        context.startActivity(intent)
                    } else {
                        showError(
                            application.getString(R.string.cannot_open_user_device_settings),
                            application.getString(R.string.user_device_settings_file_not_readable)
                        )
                    }
                }

                is ResultOfRequest.Failure -> {
                    showError(
                        application.getString(R.string.cannot_open_user_device_settings),
                        describeUserDeviceSettingsError(result.throwable, result.message)
                    )
                }
            }
        }
    }

    private fun setDeviceUserLocationDefault() = viewModelScope.launch {
        try {
            withContext(Dispatchers.IO) {
                if (polarDeviceStreamingRepository.deviceSupportsSettings.value) {
                    when (val result = polarDeviceStreamingRepository.getDeviceUserSettings(identifier)) {
                        is ResultOfRequest.Success -> {
                            result.value?.let {
                                val deviceLocation = it.deviceLocation
                                if (deviceLocation != null) {
                                    _currentDeviceUserLocationIndex.value = deviceLocation
                                } else {
                                    _currentDeviceUserLocationIndex.value = 0
                                }
                            } ?: kotlin.run {
                                showError(
                                    "Setting device user location to spinner failed " +
                                            "due to unsuccessful settings get."
                                )
                            }
                        }

                        is ResultOfRequest.Failure -> {
                            showError(result.message, result.throwable?.toString() ?: "")
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Error setting device user location default: ${e.message}", e)
            showError(e.message ?: "Failed to load device settings")
        }
    }

    fun deleteStoredDeviceFiles(storedDataType: PolarBleApi.PolarStoredDataType, untilDate: LocalDate) = viewModelScope.launch {
        try {
            withContext(Dispatchers.IO) {
                when (val result = polarDeviceStreamingRepository.deleteDeviceData(identifier, storedDataType, untilDate)) {
                    is ResultOfRequest.Success -> {
                        showInfo("Successfully deleted $storedDataType files until $untilDate")
                    }
                    is ResultOfRequest.Failure -> {
                        showError("Failure in deleting $storedDataType files from device $identifier")
                    }
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Error deleting device data: ${e.message}", e)
            showError(e.message ?: "Failed to delete device files")
        }
    }

    fun deleteDateFolders(fromDate: LocalDate?, toDate: LocalDate?) = viewModelScope.launch {
        try {
            withContext(Dispatchers.IO) {
                when (polarDeviceStreamingRepository.deleteDeviceDateFolders(identifier, fromDate, toDate)) {
                    is ResultOfRequest.Success -> {
                        showInfo("Successfully deleted date folders from: $fromDate to: $toDate")
                    }
                    is ResultOfRequest.Failure -> {
                        showError("Failure in deleting files from device: $identifier")
                    }
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Error deleting date folders: ${e.message}", e)
            showError(e.message ?: "Failed to delete date folders")
        }
    }

    fun deleteTelemetryData() = viewModelScope.launch {
        try {
            withContext(Dispatchers.IO) {
                when (polarDeviceStreamingRepository.deleteTelemetryData(identifier)) {
                    is ResultOfRequest.Success -> {
                        showInfo("Successfully deleted all telemetry data files")
                    }
                    is ResultOfRequest.Failure -> {
                        showError("Failure in deleting telemetry data files from device: $identifier")
                    }
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Error deleting telemetry data: ${e.message}", e)
            showError(e.message ?: "Failed to delete telemetry data")
        }
    }

    fun setTime() {
        _uiWriteTimeStatus.value = StatusWriteTime.InProgress

        viewModelScope.launch {
            val timeNow = LocalDateTime.now()

            when (val result = polarDeviceStreamingRepository.setTime(identifier, timeNow)) {
                is ResultOfRequest.Success -> {
                    withContext(Dispatchers.Main) {
                        _uiWriteTimeStatus.value = StatusWriteTime.Completed
                        showInfo("Device time set", DateTimeFormatter.ISO_DATE_TIME.format(timeNow))
                    }
                }
                is ResultOfRequest.Failure -> {
                    withContext(Dispatchers.Main) {
                        _uiWriteTimeStatus.value = StatusWriteTime.Completed
                        showError(result.message, result.throwable?.toString() ?: "")
                    }
                }
            }
        }
    }

    fun readTime() {
        _uiReadTimeStatus.value = StatusReadTime.InProgress
        viewModelScope.launch {
            try {
                val dateTime = polarDeviceStreamingRepository.getTime(identifier)
                _uiReadTimeStatus.value = StatusReadTime.Completed
                showInfo("Device time get", DateTimeFormatter.ISO_DATE_TIME.format(dateTime))
            } catch (error: Exception) {
                _uiReadTimeStatus.value = StatusReadTime.Completed
                showError("Get time failed", error.toString())
            }
        }
    }

    fun toggleSecurity(isChecked: Boolean) {
        Log.d(TAG, "toggleSecret to state $isChecked ")
        viewModelScope.launch(Dispatchers.IO) {
            polarDeviceStreamingRepository.toggleSecurity(identifier, isChecked)
        }
    }

    // Fire-and-forget for the same reason as doRestart()/doFactoryReset() above: the caller tears
    // down this screen's UI right after triggering this, which would cancel a viewModelScope-bound
    // coroutine before the device command finishes.
    fun setWarehouseSleep() {
        polarDeviceStreamingRepository.setWarehouseSleep(identifier) { result ->
            result.onSuccess {
                Log.d(TAG, "Warehouse sleep mode set for device $identifier")
            }.onFailure { error ->
                Log.e(TAG, "Setting warehouse sleep failed: $error")
            }
        }
    }

    fun setHibernateMode() {
        polarDeviceStreamingRepository.setHibernateMode(identifier) { result ->
            result.onSuccess {
                Log.d(TAG, "Hibernate mode set for device $identifier")
            }.onFailure { error ->
                Log.e(TAG, "Setting hibernate mode failed: $error")
            }
        }
    }

    fun setTurnDeviceOff() {
        polarDeviceStreamingRepository.turnDeviceOff(identifier) { result ->
            result.onSuccess {
                Log.d(TAG, "Device $identifier turn off succeeded")
            }.onFailure { error ->
                Log.e(TAG, "Device $identifier turn off failed: $error")
            }
        }
    }

    fun waitForConnection() {
        viewModelScope.launch {
            try {
                polarDeviceStreamingRepository.waitForConnection(identifier)
                _connectionStatus.value = true
            } catch (error: Exception) {
                _connectionStatus.value = false
                Log.e(TAG, "Error while waiting for connection: ${error.message}")
            }
        }
    }

    fun getDiskSpace(onSuccess: (PolarDiskSpaceData) -> Unit, onError: (String) -> Unit) {
        viewModelScope.launch {
            when (val result = polarDeviceStreamingRepository.getDiskSpace(identifier)) {
                is ResultOfRequest.Success -> result.value?.let { onSuccess(it) }
                is ResultOfRequest.Failure -> onError(result.message)
            }
        }
    }

    fun setBleMultiConnection(enabled: Boolean = false) {
        viewModelScope.launch {
            try {
                polarDeviceStreamingRepository.setBleMultiConnectionMode(identifier, enabled)
                Log.d(TAG, "Set BLE dual connection mode to $enabled on device $identifier.")
                _uiMultiBleModeState.update { it.copy(isEnabled = enabled) }
            } catch (error: Exception) {
                Log.e(TAG, "Setting BLE dual connection mode to $enabled failed: $error")
                _uiMultiBleModeState.update { it.copy(isSwitchEnabled = false) }
                showError("Failed to set BLE multi connection mode to $enabled.", error.toString())
            }
        }
    }

    fun setDeviceSecurityMode(secure: Boolean) {
        viewModelScope.launch {
            if (_uiDeviceSecurityMode.value.isLoading) return@launch
            _uiDeviceSecurityMode.update { it.copy(isLoading = true) }
            var confirmedMode: Boolean? = null
            try {
                polarDeviceStreamingRepository.setSecurityMode(identifier, secure)
                confirmedMode = secure
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                showError(application.getString(R.string.device_security_mode_set_failed), error.toString())
            } finally {
                _uiDeviceSecurityMode.value = DeviceSecurityModeUiState(secure = confirmedMode)
            }
        }
    }

    fun setSensorInitiatedSecurityMode(enabled: Boolean = false) {
        viewModelScope.launch {
            try {
                polarDeviceStreamingRepository.setSensorInitiatedSecurityMode(identifier, enabled)
                Log.d(TAG, "Set sensor initiated security mode to $enabled on device $identifier.")
                _uiSensorInitiatedSecurityModeState.update { it.copy(isEnabled = enabled) }
            } catch (error: Exception) {
                Log.e(TAG, "Set sensor initiated security mode to $enabled failed: $error")
                _uiSensorInitiatedSecurityModeState.update { it.copy(isSwitchEnabled = false) }
                showError("Failed to set sensor initiated security mode to  $enabled.", error.toString())
            }
        }
    }

    fun forceStopSleep() = viewModelScope.launch {
        try {
            withContext(Dispatchers.IO) {
                when (val result = polarDeviceStreamingRepository.forceStopSleep(identifier)) {
                    is ResultOfRequest.Success -> {
                        result.value?.let {
                            showInfo("Sleep recording successfully stopped.")
                        } ?: kotlin.run {
                            showError("Failed to stop sleep recording.")
                        }
                    }
                    is ResultOfRequest.Failure -> {
                        showError(result.message, result.throwable?.toString() ?: "")
                    }
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Error stopping sleep: ${e.message}", e)
            showError(e.message ?: "Failed to stop sleep recording")
        }
    }



    fun getSleepRecordingStatus() = viewModelScope.launch {
        _sleepRecordingState.update { it.copy(isLoading = true) }
        try {
            withContext(Dispatchers.IO) {
                when (val result = polarDeviceStreamingRepository.getSleepRecordingStatus(identifier)) {
                    is ResultOfRequest.Success -> {
                        result.value?.let { status ->
                            _sleepRecordingState.update { it.copy(status = status, isLoading = false) }
                            showInfo(application.getString(R.string.sleep_recording_status_info, status.toString()))
                        } ?: kotlin.run {
                            _sleepRecordingState.update { it.copy(isLoading = false) }
                            showError(application.getString(R.string.sleep_recording_status_fetch_failed))
                        }
                    }
                    is ResultOfRequest.Failure -> {
                        _sleepRecordingState.update { it.copy(isLoading = false) }
                        showError(result.message, result.throwable?.toString() ?: "")
                    }
                }
            }
        } catch (e: Throwable) {
            _sleepRecordingState.update { it.copy(isLoading = false) }
            Log.e(TAG, "Error getting sleep recording status: ${e.message}", e)
            showError(e.message ?: application.getString(R.string.sleep_recording_status_fetch_failed))
        }
    }

    fun getChargeState() = viewModelScope.launch {
        try {
            withContext(Dispatchers.IO) {
                when (val result = polarDeviceStreamingRepository.getChargeInformation(identifier)) {
                    is ResultOfRequest.Success -> {
                        result.value?.let {
                            showInfo("Charger information:\n" +
                                    "${result.value.chargerStatus}\n" +
                                    "Battery level is ${result.value.batteryLevel} %")
                        } ?: kotlin.run {
                            showError("Failed to fetch charge information.")
                        }
                    }
                    is ResultOfRequest.Failure -> {
                        showError(result.message, result.throwable?.toString() ?: "")
                    }
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Error getting charge state: ${e.message}", e)
            showError(e.message ?: "Failed to get charge information")
        }
    }

    fun  checkIfDeviceDisconnectedDueRemovedPairing() = viewModelScope.launch {
        try {
            withContext(Dispatchers.IO) {
                when (val result = polarDeviceStreamingRepository. checkIfDeviceDisconnectedDueRemovedPairing(identifier)) {
                    is ResultOfRequest.Success -> {
                        result.value?.let {
                            showInfo("Pairing was disconnected due to pairing problem?\n" +
                                    "${result.value.first}.\n" +
                                    "With BLE GATT status code  ${result.value.second} " +
                                    if (result.value.second == -1) { "(Not set)" } else { "" }
                            )
                        } ?: kotlin.run {
                            showError("Failed to check if device is disconnected due to removed pairing")
                        }
                    }
                    is ResultOfRequest.Failure -> {
                        showError(result.message, result.throwable?.toString() ?: "")
                    }
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Error checking pairing status: ${e.message}", e)
            showError(e.message ?: "Failed to check pairing status")
        }
    }

    fun getBLESignalStrength() = viewModelScope.launch {
        withContext(Dispatchers.IO) {
            when (val result = polarDeviceStreamingRepository.getBleSignalStrength(identifier)) {
                is ResultOfRequest.Success -> {
                    result.value?.let {
                        showInfo("RSSI: ${result.value} dBm")
                    } ?: kotlin.run {
                        showError("Failed to BLE signal strength information.")
                    }
                }
                is ResultOfRequest.Failure -> {
                    showError(result.message, result.throwable?.toString() ?: "")
                }
            }
        }
    }

    private fun observeSleepRecordingStatus() {
        sleepRecordingStateJob?.cancel()
        sleepRecordingStateJob = viewModelScope.launch {
            polarDeviceStreamingRepository.observeSleepRecordingStatus(identifier)
                .catch { error ->
                    Log.w(TAG, "Observing sleep recording status failed: ${error.message ?: error.toString()}")
                }
                .collect { value ->
                    _sleepRecordingState.value = SleepRecordingState(status = value)
                }
        }
    }


    /**
     * Run [block] and, if it finishes faster than [MIN_LOADING_DURATION_MS], suspend for the
     * remaining time. This keeps a "loading" UI state visible long enough for the fragment's
     * lifecycle-aware collector to start observing it, even if the API call resolves almost
     * instantly (for example when a feature is not supported and fails fast).
     */
    private suspend fun <T> withMinLoadingDuration(block: suspend () -> T): T {
        val start = System.currentTimeMillis()
        val result = block()
        val elapsed = System.currentTimeMillis() - start
        if (elapsed < MIN_LOADING_DURATION_MS) {
            delay(MIN_LOADING_DURATION_MS - elapsed)
        }
        return result
    }

    private fun getSdkModeStatus() {
        Log.d(TAG, "getSdkModeStatus()")
        viewModelScope.launch(Dispatchers.IO) {
            _uiSdkModeState.update { it.copy(isLoading = true) }
            when (withMinLoadingDuration { polarDeviceStreamingRepository.isSdkModeEnabled(identifier) }) {
                is ResultOfRequest.Success -> {
                    _uiSdkModeState.update { it.copy(isSwitchEnabled = true, isLoading = false) }
                }
                is ResultOfRequest.Failure -> {
                    _uiSdkModeState.update { it.copy(isSwitchEnabled = false, isLoading = false) }
                }
            }
        }
    }

    private fun getSecurityStatus() {
        Log.d(TAG, "getSdkModeStatus()")
        viewModelScope.launch(Dispatchers.IO) {
            _uiSecurityState.update { it.copy(isLoading = true) }
            try {
                withMinLoadingDuration { polarDeviceStreamingRepository.isSecurityEnabled(identifier) }
            } finally {
                _uiSecurityState.update { it.copy(isLoading = false) }
            }
        }
    }

    private fun getBleMultiConnectionModeStatus() {
        Log.d(TAG, "getBleMultiConnectionMode()")
        viewModelScope.launch(Dispatchers.IO) {
            _uiMultiBleModeState.update { it.copy(isLoading = true) }
            val isEnabled = withMinLoadingDuration { polarDeviceStreamingRepository.getMultiBleModeEnabled(identifier) }
            if (isEnabled != null) {
                _uiMultiBleModeState.update { BleMultiConnectionUiState(isEnabled = isEnabled, isSwitchEnabled = true, isLoading = false) }
            } else {
                _uiMultiBleModeState.update { it.copy(isSwitchEnabled = false, isLoading = false) }
            }
        }
    }

    private fun getSensorInitiatedSecurityModeEnabledStatus() {
        Log.d(TAG, "getSensorInitiatedSecurityMode()")
        viewModelScope.launch(Dispatchers.IO) {
            _uiSensorInitiatedSecurityModeState.update { it.copy(isLoading = true) }
            val isEnabled = withMinLoadingDuration { polarDeviceStreamingRepository.getSensorInitiatedSecurityModeEnabled(identifier) }
            if (isEnabled != null) {
                _uiSensorInitiatedSecurityModeState.update { SensorInitiatedSecurityModeUiState(isEnabled = isEnabled, isSwitchEnabled = true, isLoading = false) }
            } else {
                _uiSensorInitiatedSecurityModeState.update { it.copy(isSwitchEnabled = false, isLoading = false) }
            }
        }
    }

    private fun getDeviceSettingsSupportUiState() {
        Log.d(TAG, "getDeviceSettingsSupportUiState()")
        val supports = polarDeviceStreamingRepository.getDeviceSupportsSettings(identifier)
        _uiSettingsSupportUiState.update { supports }
    }

    private fun updateSdkModeUiState(isAvailable: Boolean = false, isEnabled: SdkMode.STATE, sdkModeLedState: SdkMode.STATE, ppiModeLedState: SdkMode.STATE) {
        _uiSdkModeState.update {
            it.copy(isAvailable = isAvailable, sdkModeState = isEnabled, sdkModeLedState = sdkModeLedState, ppiModeLedState = ppiModeLedState)
        }
    }

    private fun updateSecurityUiState(securityEnabled: Boolean) {
        _uiSecurityState.update {
            it.copy(isEnabled = securityEnabled)
        }
    }

    private fun updateTelemetryUiState(telemetryEnabled: Boolean, telemetryAvailable: Boolean) {
        _uiTelemetryState.update {
            it.copy(isEnabled = telemetryEnabled)
            it.copy(isAvailable = telemetryAvailable)
        }
    }

    private fun showError(errorHeader: String, errorDescription: String = "") {
        Log.e(TAG, " Error: $errorHeader ${if (errorDescription.isNotEmpty()) "Description: $errorDescription" else ""}")
        _uiShowError.tryEmit(MessageUiState(errorHeader, errorDescription))
    }

    private fun describeUserDeviceSettingsError(throwable: Throwable?, fallbackMessage: String): String {
        return when (throwable) {
            is PolarDeviceNotFound -> application.getString(R.string.user_device_settings_device_session_not_found)
            is PolarDeviceNotConnected -> application.getString(R.string.user_device_settings_device_not_connected)
            is PolarServiceNotAvailable -> application.getString(R.string.user_device_settings_service_not_found)
            is PolarBleSdkInternalException -> throwable.message
                ?: application.getString(R.string.user_device_settings_file_not_readable)
            null -> fallbackMessage
            else -> throwable.message ?: fallbackMessage
        }
    }

    private fun showInfo(header: String, description: String = "", timeout: Long? = null) {
        _uiShowInfo.tryEmit(MessageUiState(header, description, timeout))
    }
}
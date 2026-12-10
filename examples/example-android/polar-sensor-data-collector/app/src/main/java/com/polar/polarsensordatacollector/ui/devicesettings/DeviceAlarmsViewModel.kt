package com.polar.polarsensordatacollector.ui.devicesettings

import android.app.Application
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.polar.polarsensordatacollector.R
import com.polar.polarsensordatacollector.repository.PolarDeviceRepository
import com.polar.polarsensordatacollector.repository.ResultOfRequest
import com.polar.polarsensordatacollector.ui.landing.ONLINE_OFFLINE_KEY_DEVICE_ID
import com.polar.polarsensordatacollector.ui.utils.MessageUiState
import com.polar.sdk.api.PolarBleApi
import com.polar.sdk.api.errors.PolarDeviceDisconnected
import com.polar.sdk.api.errors.PolarDeviceNotConnected
import com.polar.sdk.api.errors.PolarDeviceNotFound
import com.polar.sdk.api.errors.PolarOperationNotSupported
import com.polar.sdk.api.errors.PolarServiceNotAvailable
import com.polar.sdk.api.model.alarm.PolarAlarm
import com.polar.sdk.api.model.alarm.PolarAlarmConfig
import com.polar.sdk.api.model.alarm.POLAR_ALARM_MAX_COUNT
import dagger.hilt.android.lifecycle.HiltViewModel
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
import javax.inject.Inject

data class DeviceAlarmsUiState(
    val alarms: List<PolarAlarm> = emptyList(),
    val isObserving: Boolean = false,
    val isLoaded: Boolean = false,
    val isBusy: Boolean = false
) {
    val canAdd: Boolean get() = isLoaded && !isBusy && alarms.size < POLAR_ALARM_MAX_COUNT
}

@HiltViewModel
internal class DeviceAlarmsViewModel @Inject constructor(
    private val repository: PolarDeviceRepository,
    private val state: SavedStateHandle,
    private val application: Application
) : ViewModel() {

    companion object {
        private const val TAG = "DeviceAlarmsViewModel"
        private const val INITIAL_ALARMS_WAIT_MS = 3_000L
    }

    private val identifier: String = state.get<String>(ONLINE_OFFLINE_KEY_DEVICE_ID)
        ?: throw Exception("Device alarms viewModel must know the identifier")

    private val _alarmsAvailable = MutableStateFlow(false)
    val alarmsAvailable: StateFlow<Boolean> = _alarmsAvailable.asStateFlow()

    private val _uiState = MutableStateFlow(DeviceAlarmsUiState())
    val uiState: StateFlow<DeviceAlarmsUiState> = _uiState.asStateFlow()

    private val _uiShowError = MutableSharedFlow<MessageUiState>(extraBufferCapacity = 1)
    val uiShowError: SharedFlow<MessageUiState> = _uiShowError.asSharedFlow()

    private var observeJob: Job? = null

    init {
        viewModelScope.launch {
            repository.sdkFeaturesReady
                .filter { it.identifier == identifier }
                .collect { event ->
                    _alarmsAvailable.value =
                        event.readyFeatures.contains(PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ALARM) &&
                            repository.isAlarmApiAvailable(identifier)
                }
        }
    }

    override fun onCleared() {
        super.onCleared()
        observeJob?.cancel()
    }

    fun startObservingAlarms() {
        observeJob?.cancel()
        _uiState.value = DeviceAlarmsUiState(isObserving = true)
        observeJob = viewModelScope.launch {
            val initialWait = launch { assumeNoAlarmsWhenNoEvent() }
            repository.observeAlarms(identifier)
                .catch { error ->
                    initialWait.cancel()
                    Log.w(TAG, "Observing alarms failed: ${error.message ?: error}")
                    _uiState.value = DeviceAlarmsUiState()
                    showError(application.getString(R.string.device_alarms_observe_failed), describeError(error))
                }
                .collect { alarms ->
                    _uiState.update { it.copy(alarms = alarms, isLoaded = true) }
                }
        }
    }

    // A device without alarms may send no alarms-changed event, so no event within the wait means no alarms.
    private suspend fun assumeNoAlarmsWhenNoEvent() {
        delay(INITIAL_ALARMS_WAIT_MS)
        _uiState.update { if (it.isLoaded) it else it.copy(isLoaded = true) }
    }

    fun stopObservingAlarms() {
        observeJob?.cancel()
        observeJob = null
        _uiState.value = DeviceAlarmsUiState()
    }

    fun addAlarm(alarm: PolarAlarmConfig) =
        modify(R.string.device_alarms_add_failed) { repository.addAlarm(identifier, alarm) }

    fun editAlarm(id: Int, alarm: PolarAlarmConfig) =
        modify(R.string.device_alarms_edit_failed) { repository.editAlarm(identifier, id, alarm) }

    fun removeAlarm(id: Int) =
        modify(R.string.device_alarms_remove_failed) { repository.removeAlarm(identifier, id) }

    private fun modify(errorHeader: Int, request: suspend () -> ResultOfRequest<Nothing>) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true) }
            val result = request()
            _uiState.update { it.copy(isBusy = false) }
            if (result is ResultOfRequest.Failure) {
                showError(application.getString(errorHeader), describeError(result.throwable, result.message))
            }
        }
    }

    private fun showError(header: String, description: String) {
        Log.e(TAG, "Error: $header Description: $description")
        _uiShowError.tryEmit(MessageUiState(header, description))
    }

    private fun describeError(throwable: Throwable?, fallback: String = ""): String = when (throwable) {
        is PolarOperationNotSupported -> application.getString(R.string.device_alarms_not_supported)
        is PolarServiceNotAvailable -> application.getString(R.string.user_device_settings_service_not_found)
        is PolarDeviceNotFound -> application.getString(R.string.user_device_settings_device_session_not_found)
        is PolarDeviceNotConnected, is PolarDeviceDisconnected -> application.getString(R.string.user_device_settings_device_not_connected)
        null -> fallback
        else -> throwable.message ?: fallback
    }
}

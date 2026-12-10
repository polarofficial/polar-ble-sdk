package com.polar.polarsensordatacollector.ui.activity

import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.GsonBuilder
import com.google.gson.JsonPrimitive
import com.google.gson.JsonSerializer
import com.polar.polarsensordatacollector.repository.DeviceConnectionState
import com.polar.polarsensordatacollector.repository.PolarDeviceRepository
import com.polar.polarsensordatacollector.repository.ResultOfRequest
import com.polar.polarsensordatacollector.ui.utils.FileUtils
import com.polar.sdk.impl.utils.CaloriesType
import com.polar.sdk.api.PolarBleApi
import com.polar.sdk.api.model.sleep.PolarSleepData
import com.polar.sdk.api.model.sleep.PolarSleepFetchResult
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.inject.Inject

internal data class ActivityRecordingDataDevConnectionState(
    val isConnected: Boolean
)

sealed class ActivityDataUiState {
    object IsFetching : ActivityDataUiState()
    class FetchedData(val data: ActivityRecordingData, val sleepStatuses: List<String> = emptyList()) : ActivityDataUiState()
    class Failure(
        val message: String,
        val throwable: Throwable?
    ) : ActivityDataUiState()
}

data class ActivityRecordingData(
    val startDate: String,
    val endDate: String,
    val uri: Uri,
    val dataType: PolarBleApi.PolarActivityDataType
)

private const val TAG: String = "ActivityRecordingDataViewModel"

@HiltViewModel
class ActivityRecordingDataViewModel @Inject constructor(
    private val polarDeviceStreamingRepository: PolarDeviceRepository,
    private val fileUtils: FileUtils,
    state: SavedStateHandle
) : ViewModel() {

    private val _devConnectionState = MutableStateFlow(ActivityRecordingDataDevConnectionState(true))
    internal var devConnectionState: StateFlow<ActivityRecordingDataDevConnectionState> = _devConnectionState.asStateFlow()

    private val identifier = state.get<String>("deviceIdFragmentArgument") ?: throw Exception("ActivityRecordingDataViewModel model requires device identifier")
    private val type = state.get<String>("activityTypeFragmentArgument") ?: throw Exception("ActivityRecordingDataViewModel model requires type")
    private val startDate = state.get<String>("activityStartDateFragmentArgument") ?: throw Exception("ActivityRecordingDataViewModel model requires start date")
    private val endDate = state.get<String>("activityEndDateFragmentArgument") ?: throw Exception("ActivityRecordingDataViewModel model requires end date")
    private val caloriesTypeString = state.get<String>("caloriesTypeArgument") ?: "ACTIVITY"
    private val caloriesType = CaloriesType.valueOf(caloriesTypeString)
    var elapsedTime = 0L

    var activityDataUiState: ActivityDataUiState by mutableStateOf(ActivityDataUiState.IsFetching)
        private set

    init {
        viewModelScope.launch {
            polarDeviceStreamingRepository.deviceConnectionStatus
                .collect { connectionStatus ->
                    when (connectionStatus) {
                        is DeviceConnectionState.DeviceConnected -> {
                            _devConnectionState.update {
                                it.copy(isConnected = true)
                            }
                        }
                        is DeviceConnectionState.DeviceConnecting,
                        is DeviceConnectionState.DeviceDisconnecting,
                        is DeviceConnectionState.DeviceNotConnected -> {
                            _devConnectionState.update {
                                it.copy(isConnected = false)
                            }
                        }
                    }
                }
        }

        if (startDate != null && endDate != null) {
            fetchRecording(
                LocalDate.parse(startDate, DateTimeFormatter.BASIC_ISO_DATE),
                LocalDate.parse(endDate, DateTimeFormatter.BASIC_ISO_DATE),
                identifier,
                PolarBleApi.PolarActivityDataType.valueOf(type)
            )
        }
    }

    private fun fetchRecording(
        startDate: LocalDate,
        endDate: LocalDate,
        identifier: String,
        activityRecordingType: PolarBleApi.PolarActivityDataType
    ) {
        Log.d(TAG, "fetchRecording $identifier and type $activityRecordingType")
        viewModelScope.launch(Dispatchers.IO) {
            val startTime = System.currentTimeMillis()
            when (activityRecordingType) {
                PolarBleApi.PolarActivityDataType.SLEEP ->
                    when (val sleepRecording = polarDeviceStreamingRepository.getSleepResults(identifier, startDate, endDate)) {
                        is ResultOfRequest.Success -> {
                            val outcomes = sleepRecording.value
                            if (outcomes != null) {
                                val gson = GsonBuilder()
                                    .registerTypeAdapter(LocalDate::class.java, JsonSerializer<LocalDate> { src, _, _ ->
                                        JsonPrimitive(src?.format(DateTimeFormatter.ofPattern("yyyy-MM-dd")))
                                    })
                                    .registerTypeAdapter(LocalDateTime::class.java, JsonSerializer<LocalDateTime> { src, _, _ ->
                                        JsonPrimitive(src?.format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS")))
                                    })
                                    .registerTypeAdapter(ZonedDateTime::class.java, JsonSerializer<ZonedDateTime> { src, _, _ ->
                                        JsonPrimitive(src?.format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX")))
                                    })
                                    .setPrettyPrinting()
                                    .create()
                                val sleepData = outcomes.filterIsInstance<PolarSleepFetchResult.Available>()
                                    .map { PolarSleepData(it.date, it.result) }
                                val statuses = outcomes.map { outcome ->
                                    val status = when (outcome) {
                                        is PolarSleepFetchResult.Available -> "Available"
                                        is PolarSleepFetchResult.NotFound -> "Not found on device at time of request"
                                        is PolarSleepFetchResult.Failure -> "Fetch failed: ${outcome.cause}"
                                    }
                                    "${outcome.date}: $status"
                                }
                                val json = gson.toJson(sleepData)
                                val fileUri = fileUtils.saveToFile(
                                    json.encodeToByteArray(),
                                    "/SLEEP/$startDate-sleep.json"
                                )
                                val sleepRecordingData = ActivityRecordingData(startDate.toString(), endDate.toString(), fileUri, PolarBleApi.PolarActivityDataType.SLEEP)
                                withContext(Dispatchers.Main) {
                                    activityDataUiState = ActivityDataUiState.FetchedData(sleepRecordingData, statuses)
                                }
                            } else {
                                activityDataUiState = ActivityDataUiState.Failure("fetch sleep recording responded with empty data", null)
                            }
                        }
                        is ResultOfRequest.Failure -> {
                            activityDataUiState = ActivityDataUiState.Failure(sleepRecording.message, sleepRecording.throwable)
                        }
                    }

                PolarBleApi.PolarActivityDataType.STEPS ->
                    when (val stepsRecording = polarDeviceStreamingRepository.getStepsData(
                        identifier,
                        startDate,
                        endDate
                    )) {
                        is ResultOfRequest.Success -> {
                            if (stepsRecording.value != null) {
                                val gson = GsonBuilder().setPrettyPrinting().create()
                                val fileUri = fileUtils.saveToFile(
                                    gson.toJson(stepsRecording.value).encodeToByteArray(),
                                    "/STEPS/$startDate-steps.json"
                                )
                                val stepsRecording =  ActivityRecordingData(startDate.toString(), endDate.toString(), fileUri, PolarBleApi.PolarActivityDataType.STEPS)
                                updateActivityDataUiState(stepsRecording, fileUri, PolarBleApi.PolarActivityDataType.STEPS)
                            } else {
                                activityDataUiState = ActivityDataUiState.Failure("fetch recording responded with empty data", null)
                            }
                        }
                        is ResultOfRequest.Failure -> {
                            activityDataUiState = ActivityDataUiState.Failure(stepsRecording.message, stepsRecording.throwable)
                        }
                    }

                PolarBleApi.PolarActivityDataType.CALORIES ->
                    when (val caloriesRecording = polarDeviceStreamingRepository.getCaloriesData(
                        identifier,
                        startDate,
                        endDate,
                        caloriesType
                    )) {
                        is ResultOfRequest.Success -> {
                            if (caloriesRecording.value != null) {
                                val gson = GsonBuilder().setPrettyPrinting().create()
                                val fileUri = fileUtils.saveToFile(
                                    gson.toJson(caloriesRecording.value).encodeToByteArray(),
                                    "/CALORIES/$startDate-calories.json"
                                )
                                val caloriesRecordingData = ActivityRecordingData(startDate.toString(), endDate.toString(), fileUri, PolarBleApi.PolarActivityDataType.CALORIES)
                                updateActivityDataUiState(caloriesRecordingData, fileUri, PolarBleApi.PolarActivityDataType.CALORIES)
                            } else {
                                activityDataUiState = ActivityDataUiState.Failure("fetch recording responded with empty data", null)
                            }
                        }
                        is ResultOfRequest.Failure -> {
                            activityDataUiState = ActivityDataUiState.Failure(caloriesRecording.message, caloriesRecording.throwable)
                        }
                    }

                PolarBleApi.PolarActivityDataType.HR_SAMPLES ->
                    when (val hrRecording = polarDeviceStreamingRepository.get247HrSamplesData(
                            identifier,
                            startDate,
                            endDate
                    )) {
                        is ResultOfRequest.Success -> {
                            if (hrRecording.value != null) {
                                val gson = GsonBuilder()
                                    .registerTypeAdapter(LocalDate::class.java, JsonSerializer<LocalDate> { src, _, _ ->
                                        JsonPrimitive(src?.format(DateTimeFormatter.ISO_LOCAL_DATE))
                                    })
                                    .registerTypeAdapter(LocalTime::class.java, JsonSerializer<LocalTime> { src, _, _ ->
                                        JsonPrimitive(src?.format(DateTimeFormatter.ISO_LOCAL_TIME))
                                    })
                                    .setPrettyPrinting()
                                    .create()
                                val json = gson.toJson(hrRecording.value)
                                val fileUri = fileUtils.saveToFile(
                                        json.encodeToByteArray(),
                                        "/HR_SAMPLES/$startDate-hr-samples.json"
                                )
                                val hrRecording = ActivityRecordingData(startDate.toString(), endDate.toString(), fileUri, PolarBleApi.PolarActivityDataType.HR_SAMPLES)
                                updateActivityDataUiState(hrRecording, fileUri, PolarBleApi.PolarActivityDataType.HR_SAMPLES)
                            } else {
                                activityDataUiState = ActivityDataUiState.Failure("fetch recording responded with empty data", null)
                            }
                        }
                        is ResultOfRequest.Failure -> {
                            activityDataUiState = ActivityDataUiState.Failure(hrRecording.message, hrRecording.throwable)
                        }
                    }
                PolarBleApi.PolarActivityDataType.NIGHTLY_RECHARGE ->
                    when (val nightlyRechargeRecording = polarDeviceStreamingRepository.getNightlyRechargeData(
                        identifier,
                        startDate,
                        endDate
                    )) {
                        is ResultOfRequest.Success -> {
                            if (nightlyRechargeRecording.value != null) {
                                val gson = GsonBuilder()
                                        .registerTypeAdapter(LocalDateTime::class.java, JsonSerializer<LocalDateTime> { src, _, _ ->
                                            JsonPrimitive(src?.format(DateTimeFormatter.ofPattern("yyyy-MM-dd' 'HH:mm:ss")))
                                        })
                                        .setPrettyPrinting()
                                        .create()
                                val json = gson.toJson(nightlyRechargeRecording.value)
                                val fileUri = fileUtils.saveToFile(
                                        json.encodeToByteArray(),
                                        "/NIGHTLY_RECHARGE/$startDate-nightly-recharge.json"
                                )
                                val nightlyRechargeRecording = ActivityRecordingData(startDate.toString(), endDate.toString(), fileUri, PolarBleApi.PolarActivityDataType.NIGHTLY_RECHARGE)
                                updateActivityDataUiState(nightlyRechargeRecording, fileUri, PolarBleApi.PolarActivityDataType.NIGHTLY_RECHARGE)
                            } else {
                                activityDataUiState = ActivityDataUiState.Failure("fetch recording responded with empty data", null)
                            }
                        }
                        is ResultOfRequest.Failure -> {
                            activityDataUiState = ActivityDataUiState.Failure(nightlyRechargeRecording.message, nightlyRechargeRecording.throwable)
                        }
                    }
                PolarBleApi.PolarActivityDataType.PPI_SAMPLES ->
                    when (val ppiRecording = polarDeviceStreamingRepository.get247PPiSamples (
                        identifier,
                        startDate,
                        endDate
                    )) {
                        is ResultOfRequest.Success -> {
                            if (ppiRecording.value != null) {
                                val gson = GsonBuilder()
                                    .registerTypeAdapter(LocalTime::class.java, JsonSerializer<LocalTime> { src, _, _ ->
                                        JsonPrimitive(src?.format(DateTimeFormatter.ISO_LOCAL_TIME))
                                    })
                                    .registerTypeAdapter(LocalDate::class.java, JsonSerializer<LocalDate> { src, _, _ ->
                                        JsonPrimitive(src?.format(DateTimeFormatter.ISO_LOCAL_DATE))
                                    })
                                    .setPrettyPrinting()
                                    .create()
                                val json = gson.toJson(ppiRecording.value)
                                val fileUri = fileUtils.saveToFile(
                                    json.encodeToByteArray(),
                                    "/PPI_SAMPLES/$startDate-ppi-samples.json"
                                )
                                val hrRecording = ActivityRecordingData(startDate.toString(), endDate.toString(), fileUri, PolarBleApi.PolarActivityDataType.PPI_SAMPLES)
                                updateActivityDataUiState(hrRecording, fileUri, PolarBleApi.PolarActivityDataType.PPI_SAMPLES)
                            } else {
                                activityDataUiState = ActivityDataUiState.Failure("fetch PPi data from a device responded with empty data", null)
                            }
                        }
                        is ResultOfRequest.Failure -> {
                            activityDataUiState = ActivityDataUiState.Failure(ppiRecording.message, ppiRecording.throwable)
                        }
                    }

                PolarBleApi.PolarActivityDataType.SKIN_TEMPERATURE ->
                    when (val skinTemperatureRecording = polarDeviceStreamingRepository.getSkinTemperatureData(
                            identifier, startDate, endDate)) {
                        is ResultOfRequest.Success -> {
                            if (skinTemperatureRecording.value != null) {
                                val gson = GsonBuilder()
                                        .registerTypeAdapter(LocalDate::class.java, JsonSerializer<LocalDate> { src, _, _ ->
                                            JsonPrimitive(src?.format(DateTimeFormatter.ofPattern("yyyy-MM-dd")))
                                        })
                                        .setPrettyPrinting()
                                        .create()
                                val json = gson.toJson(skinTemperatureRecording.value)
                                val fileUri = fileUtils.saveToFile(
                                        json.encodeToByteArray(),
                                        "/SKIN_TEMPERATURE/$startDate-skin-temperature.json"
                                )
                                val skinTemperatureRecording = ActivityRecordingData(startDate.toString(), endDate.toString(), fileUri, PolarBleApi.PolarActivityDataType.SKIN_TEMPERATURE)
                                updateActivityDataUiState(skinTemperatureRecording, fileUri, PolarBleApi.PolarActivityDataType.SKIN_TEMPERATURE)
                            } else {
                                activityDataUiState = ActivityDataUiState.Failure("fetch skin temperature recording responded with empty data", null)
                            }
                        }
                        is ResultOfRequest.Failure -> {
                            activityDataUiState = ActivityDataUiState.Failure(skinTemperatureRecording.message, skinTemperatureRecording.throwable)
                        }
                    }

                PolarBleApi.PolarActivityDataType.ACTIVE_TIME ->
                    when (val activeTimeRecording = polarDeviceStreamingRepository.getActiveTimeData(
                        identifier,
                        startDate,
                        endDate
                    )) {
                        is ResultOfRequest.Success -> {
                            if (activeTimeRecording.value != null) {
                                val gson = GsonBuilder()
                                    .registerTypeAdapter(LocalDate::class.java, JsonSerializer<LocalDate> { src, _, _ ->
                                        JsonPrimitive(src?.format(DateTimeFormatter.ofPattern("yyyy-MM-dd")))
                                    })
                                    .setPrettyPrinting()
                                    .create()
                                val json = gson.toJson(activeTimeRecording.value)
                                val fileUri = fileUtils.saveToFile(
                                    json.encodeToByteArray(),
                                    "/ACTIVE_TIME/$startDate-active-time.json"
                                )
                                val activeTimeRecording = ActivityRecordingData(startDate.toString(), endDate.toString(), fileUri, PolarBleApi.PolarActivityDataType.ACTIVE_TIME)
                                updateActivityDataUiState(activeTimeRecording, fileUri, PolarBleApi.PolarActivityDataType.ACTIVE_TIME)
                            } else {
                                activityDataUiState = ActivityDataUiState.Failure("fetch active time recording responded with empty data", null)
                            }
                        }
                        is ResultOfRequest.Failure -> {
                            activityDataUiState = ActivityDataUiState.Failure(activeTimeRecording.message, activeTimeRecording.throwable)
                        }
                    }

                PolarBleApi.PolarActivityDataType.ACTIVITY_SAMPLES ->
                    when (val activitySamplesData = polarDeviceStreamingRepository.getActivitySamplesData(
                        identifier,
                        startDate,
                        endDate
                    )) {
                        is ResultOfRequest.Success -> {
                            if (activitySamplesData.value != null) {
                                val gson = GsonBuilder()
                                    .registerTypeAdapter(LocalDateTime::class.java, JsonSerializer<LocalDateTime> { src, _, _ ->
                                        JsonPrimitive(src?.format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS")))
                                    })
                                    .setPrettyPrinting()
                                    .create()
                                val json = gson.toJson(activitySamplesData.value)
                                val fileUri = fileUtils.saveToFile(
                                    json.encodeToByteArray(),
                                    "/ACTIVITY_SAMPLES/$startDate-activity-samples.json"
                                )
                                val activitySamplesRecording = ActivityRecordingData(startDate.toString(), endDate.toString(), fileUri, PolarBleApi.PolarActivityDataType.ACTIVITY_SAMPLES)
                                updateActivityDataUiState(activitySamplesRecording, fileUri, PolarBleApi.PolarActivityDataType.ACTIVITY_SAMPLES)
                            } else {
                                activityDataUiState = ActivityDataUiState.Failure("fetch activity samples data responded with empty data", null)
                            }
                        }
                        is ResultOfRequest.Failure -> {
                            activityDataUiState = ActivityDataUiState.Failure(activitySamplesData.message, activitySamplesData.throwable)
                        }
                    }

                PolarBleApi.PolarActivityDataType.DAILY_SUMMARY ->
                    when (val dailySummaryData = polarDeviceStreamingRepository.getDailySummaryData(
                        identifier, startDate, endDate)) {
                        is ResultOfRequest.Success -> {
                            if (dailySummaryData.value != null) {
                                val gson = GsonBuilder()
                                    .registerTypeAdapter(LocalDate::class.java, JsonSerializer<LocalDate> { src, _, _ ->
                                        JsonPrimitive(src?.format(DateTimeFormatter.ofPattern("yyyy-MM-dd")))
                                    })
                                    .setPrettyPrinting()
                                    .create()
                                val json = gson.toJson(dailySummaryData.value)
                                val fileUri = fileUtils.saveToFile(
                                    json.encodeToByteArray(),
                                    "/DAILY_SUMMARY/$startDate-daily_summary.json"
                                )
                                val dailySummaryRecording = ActivityRecordingData(startDate.toString(), endDate.toString(), fileUri, PolarBleApi.PolarActivityDataType.DAILY_SUMMARY)
                                updateActivityDataUiState(dailySummaryRecording, fileUri, PolarBleApi.PolarActivityDataType.DAILY_SUMMARY)
                            } else {
                                activityDataUiState = ActivityDataUiState.Failure("fetch daily summary data responded with empty data", null)
                            }
                        }
                        is ResultOfRequest.Failure -> {
                            activityDataUiState = ActivityDataUiState.Failure(dailySummaryData.message, dailySummaryData.throwable)
                        }
                    }

                PolarBleApi.PolarActivityDataType.SPO2_TEST ->
                    when (val spo2TestData = polarDeviceStreamingRepository.getSpo2TestData(
                        identifier, startDate, endDate)) {
                        is ResultOfRequest.Success -> {
                            if (spo2TestData.value != null) {
                                val gson = GsonBuilder()
                                    .registerTypeAdapter(LocalDate::class.java, JsonSerializer<LocalDate> { src, _, _ ->
                                        JsonPrimitive(src?.format(DateTimeFormatter.ofPattern("yyyy-MM-dd")))
                                    })
                                    .setPrettyPrinting()
                                    .create()
                                val json = gson.toJson(spo2TestData.value)
                                val fileUri = fileUtils.saveToFile(
                                    json.encodeToByteArray(),
                                    "/SPO2_TEST/$startDate-spo2-test.json"
                                )
                                val spo2Recording = ActivityRecordingData(startDate.toString(), endDate.toString(), fileUri, PolarBleApi.PolarActivityDataType.SPO2_TEST)
                                updateActivityDataUiState(spo2Recording, fileUri, PolarBleApi.PolarActivityDataType.SPO2_TEST)
                            } else {
                                withContext(Dispatchers.Main) {
                                    activityDataUiState = ActivityDataUiState.Failure("fetch SpO2 test data responded with empty data", null)
                                }
                            }
                        }
                        is ResultOfRequest.Failure -> {
                            withContext(Dispatchers.Main) {
                                activityDataUiState = ActivityDataUiState.Failure(spo2TestData.message, spo2TestData.throwable)
                            }
                        }
                    }

                else -> { Log.d(TAG, "fetchRecording not implemented for $activityRecordingType") }
            }
            elapsedTime = System.currentTimeMillis() - startTime
        }
    }

    private suspend fun updateActivityDataUiState(activityRecording: ActivityRecordingData, uri: Uri, dataType: PolarBleApi.PolarActivityDataType) {
        val activityRecording = ActivityRecordingData(
            startDate = activityRecording.startDate,
            endDate = activityRecording.startDate,
            uri = uri,
            dataType = dataType
        )
        withContext(Dispatchers.Main) {
            activityDataUiState = ActivityDataUiState.FetchedData(data = activityRecording)
        }
    }
}
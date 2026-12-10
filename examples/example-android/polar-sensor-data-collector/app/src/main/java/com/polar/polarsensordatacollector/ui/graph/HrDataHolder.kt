package com.polar.polarsensordatacollector.ui.graph

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

const val HR_BUFFER_SIZE = 300

object HrDataHolder {
    private const val TAG = "HrDataHolder"

    data class HrSample(
        val hr: Int,
    )

    data class HrState(
        val hrSamples: List<HrSample> = emptyList(),
        val currentHr: Int = 0,
    )

    private val _hrState = MutableStateFlow(HrState())
    val hrState: StateFlow<HrState> = _hrState.asStateFlow()

    private val hrSamplesList = ArrayDeque<HrSample>(HR_BUFFER_SIZE + 1)

    // Callers use many threads. Lock to protect the list.
    @Synchronized
    fun updateHr(hr: Int) {
        val sample = HrSample(hr)
        hrSamplesList.addLast(sample)
        if (hrSamplesList.size > HR_BUFFER_SIZE) hrSamplesList.removeFirst()

        val newState = HrState(
            hrSamples = hrSamplesList.toList(),
            currentHr = hr
        )
        _hrState.value = newState
    }

    @Synchronized
    fun clear() {
        hrSamplesList.clear()
        _hrState.value = HrState()
    }
}
package com.polar.polarsensordatacollector.ui.devicesettings

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.material.MaterialTheme
import androidx.compose.material.darkColors
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import com.polar.polarsensordatacollector.R
import dagger.hilt.android.AndroidEntryPoint

/** Shows the alarms of the device and observes them while the screen is visible. */
@AndroidEntryPoint
internal class DeviceAlarmsActivity : AppCompatActivity() {

    private val viewModel: DeviceAlarmsViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colors = darkColors(
                    primary = Color(getColor(R.color.secondaryColor)),
                    onPrimary = Color(getColor(R.color.colorOnPrimary)),
                    background = Color(getColor(R.color.primaryColor)),
                    surface = Color(getColor(R.color.primaryColor))
                )
            ) {
                val state by viewModel.uiState.collectAsState()
                DeviceAlarmsScreen(
                    state = state,
                    errors = viewModel.uiShowError,
                    onAdd = viewModel::addAlarm,
                    onEdit = viewModel::editAlarm,
                    onRemove = viewModel::removeAlarm,
                    onClose = { finish() }
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.startObservingAlarms()
    }

    override fun onStop() {
        viewModel.stopObservingAlarms()
        super.onStop()
    }
}

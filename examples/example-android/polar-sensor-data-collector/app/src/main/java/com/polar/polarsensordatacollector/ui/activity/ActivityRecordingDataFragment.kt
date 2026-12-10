package com.polar.polarsensordatacollector.ui.activity

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DataObject
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Warning
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Alignment.Companion.CenterHorizontally
import androidx.compose.ui.Alignment.Companion.CenterVertically
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.findNavController
import androidx.navigation.fragment.findNavController
import androidx.navigation.fragment.navArgs
import com.polar.polarsensordatacollector.R
import com.polar.polarsensordatacollector.ui.theme.PolarsensordatacollectorTheme
import com.polar.polarsensordatacollector.ui.utils.DataViewer
import com.polar.sdk.api.PolarBleApi
import com.polar.sdk.api.model.PolarSensorSetting
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

@AndroidEntryPoint
class ActivityDataFragment : Fragment() {
    private val viewModel: ActivityRecordingDataViewModel by viewModels()
    private lateinit var deviceId: String
    private lateinit var startDate: String
    private lateinit var endDate: String
    private lateinit var type: String
    private val args: ActivityDataFragmentArgs by navArgs()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        deviceId = args.deviceIdFragmentArgument
        startDate = args.activityStartDateFragmentArgument
        endDate = args.activityEndDateFragmentArgument
        type = args.activityTypeFragmentArgument
        args.activityStartDateFragmentArgument

        viewLifecycleOwner.lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.devConnectionState.collect {
                    if (!it.isConnected) {
                        val navigateActionToHome = ActivityRecordingFragmentDirections.activityToActivityDataAction(deviceId, startDate, endDate, type)
                        findNavController().navigate(navigateActionToHome)
                    }
                }
            }
        }

        return ComposeView(requireContext()).apply {
            setContent {
                PolarsensordatacollectorTheme {
                    Surface {
                        ShowActivityData(viewModel = viewModel, onNavigateBack = { findNavController().popBackStack() })
                    }
                }
            }
        }
    }
}

@Composable
fun ShowActivityData(viewModel: ActivityRecordingDataViewModel = viewModel(), onNavigateBack: () -> Boolean) {
    when (val uiState = viewModel.activityDataUiState) {
        is ActivityDataUiState.FetchedData -> {
            val context = LocalContext.current
            val dataTypeString = uiState.data.dataType.toString()
            val intent = Intent().apply {
                action = Intent.ACTION_SEND_MULTIPLE
                putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.activity_data_share_subject, dataTypeString))
                type = "plain/text"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(uiState.data.uri))
            }
            showToast(stringResource(R.string.activity_data_fetched_in, viewModel.elapsedTime), context)
            ShowData(
                onShare = { context.startActivity(intent) },
                uiState,
                context
            )
        }
        ActivityDataUiState.IsFetching -> ShowIsLoading()
        is ActivityDataUiState.Failure -> {
            ShowFailed(uiState)
        }
    }
}

@Composable
fun ShowIsLoading() {
    Box(contentAlignment = Alignment.Center) {
        CircularProgressIndicator(
            modifier = Modifier.size(size = 64.dp),
            color = Color.Blue,
            strokeWidth = 6.dp
        )
    }
}

@Composable
fun ShowData(onShare: () -> Unit, recording: ActivityDataUiState.FetchedData, context: Context) {
    Column(modifier = Modifier.verticalScroll(rememberScrollState())) {

        Text(text = stringResource(R.string.path), style = MaterialTheme.typography.h6)
        Text(
            text = recording.data.uri.toString(), modifier = Modifier
                .padding(8.dp)
        )

        Text(text = stringResource(R.string.start_time), style = MaterialTheme.typography.h6)
        Row(
            modifier = Modifier
                .padding(8.dp)
        ) {
            Text(text = recording.data.startDate)
        }

        Row(modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center) {
            Button(
                onClick = { onShare() },
                colors = ButtonDefaults.buttonColors(backgroundColor = Color.Blue),
                contentPadding = PaddingValues(
                    start = 20.dp,
                    top = 12.dp,
                    end = 20.dp,
                    bottom = 12.dp

                ),
                modifier = Modifier.align(CenterVertically)
            ) {
                // Inner content including an icon and a text label
                Icon(
                    Icons.Filled.Share,
                    contentDescription = context.getString(R.string.activity_data_share),
                    modifier = Modifier.size(ButtonDefaults.IconSize)
                )
                Spacer(Modifier.size(ButtonDefaults.IconSpacing))
                Text(context.getString(R.string.activity_data_share))
            }

            Spacer(Modifier.size(ButtonDefaults.IconSpacing))

            Button(
                onClick = { openDataTextView(context, recording.data.uri) },
                colors = ButtonDefaults.buttonColors(backgroundColor = Color.Blue),
                contentPadding = PaddingValues(
                    start = 20.dp,
                    top = 12.dp,
                    end = 20.dp,
                    bottom = 12.dp

                ),
                modifier = Modifier.align(CenterVertically)
            ) {
                Icon(
                    Icons.Filled.DataObject,
                    contentDescription = context.getString(R.string.activity_data_view),
                    modifier = Modifier.size(ButtonDefaults.IconSize)
                )
                Spacer(Modifier.size(ButtonDefaults.IconSpacing))
                Text(context.getString(R.string.activity_data_view) )
            }
        }

        if (recording.sleepStatuses.isNotEmpty()) {
            Text(
                text = stringResource(R.string.activity_sleep_results_by_date),
                style = MaterialTheme.typography.h6,
                modifier = Modifier.padding(8.dp)
            )
            recording.sleepStatuses.forEach { status ->
                Text(status, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
            }
        }
    }
}

fun openDataTextView(context: Context, uri: Uri) {
    val intent = Intent(context, DataViewer::class.java)
    intent.putExtra("DATA_FILES_DIR_PATH", context.filesDir.path)
    intent.putExtra("DATA_URI", uri.toString())
    intent.putExtra("TOAST_TEXT", context.getString(R.string.toast_data_viewer_failed))
    context.startActivity(intent)
}

private fun showToast(message: String, context: Context) {
    val toast = Toast.makeText(context, message, Toast.LENGTH_SHORT)
    toast.show()
}

@Composable
private fun ShowFailed(failure: ActivityDataUiState.Failure) {
    Box(
        Modifier
            .fillMaxSize()
            .padding(10.dp)
    ) {
        Column(modifier = Modifier.align(Alignment.Center)) {
            Column(horizontalAlignment = CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Filled.Warning, contentDescription = stringResource(R.string.warning), tint = Color.Yellow)
                Text(text = failure.message, color = Color.Red, textAlign = TextAlign.Center)

                if (failure.throwable != null) {
                    Column {
                        Text(text = stringResource(R.string.details))
                        Text(text = failure.throwable.toString())
                    }
                }
            }
        }
    }
}

@Preview("ShowIsLoading")
@Composable
private fun ActivityDataLoadingPreview() {
    PolarsensordatacollectorTheme(content = {
        Surface {
            ShowIsLoading()
        }
    })
}

@Preview("Recording")
@Composable
private fun ShowDataPreview() {
    val selectedSetting = mutableMapOf(
        PolarSensorSetting.SettingType.SAMPLE_RATE to 0xFFFF,
        PolarSensorSetting.SettingType.RESOLUTION to 16,
        PolarSensorSetting.SettingType.RANGE to 8,
        PolarSensorSetting.SettingType.CHANNELS to 3
    )

    PolarsensordatacollectorTheme(content = {
        Surface {
            val previewDate = stringResource(R.string.activity_data_preview_date)
            ShowData(
                onShare = {},
                recording = ActivityDataUiState.FetchedData(
                    data = ActivityRecordingData(
                        startDate = previewDate,
                        endDate = previewDate,
                        uri = Uri.EMPTY,
                        dataType = PolarBleApi.PolarActivityDataType.HR_SAMPLES
                    )
                ),
                context = LocalContext.current
            )
        }
    })
}

@Preview("Recording without settings")
@Composable
private fun ShowDataWithOutSettingsPreview() {
    PolarsensordatacollectorTheme(content = {
        Surface {
            val previewDate = stringResource(R.string.activity_data_preview_date)
            ShowData(
                onShare = {},
                recording = ActivityDataUiState.FetchedData(
                    data = ActivityRecordingData(
                        startDate = previewDate,
                        endDate = previewDate,
                        uri = Uri.EMPTY,
                        dataType = PolarBleApi.PolarActivityDataType.HR_SAMPLES
                    )
                ),
                context = LocalContext.current
            )
        }
    })
}

@Preview("Recording entries fetch failed")
@Composable
private fun RecordingFetchFailedPreview() {
    PolarsensordatacollectorTheme(content = {
        Surface {
            ShowFailed(
                ActivityDataUiState.Failure(
                    message = stringResource(R.string.activity_data_preview_failure),
                    throwable = Exception(stringResource(R.string.activity_data_preview_exception))
                )
            )
        }
    })
}
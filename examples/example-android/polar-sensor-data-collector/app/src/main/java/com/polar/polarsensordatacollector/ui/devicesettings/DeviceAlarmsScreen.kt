package com.polar.polarsensordatacollector.ui.devicesettings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.DropdownMenu
import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.ContentAlpha
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Button
import androidx.compose.material.OutlinedButton
import androidx.compose.material.Surface
import androidx.compose.material.Switch
import androidx.compose.material.Scaffold
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.material.rememberScaffoldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.polar.polarsensordatacollector.R
import com.polar.polarsensordatacollector.ui.utils.MessageUiState
import com.polar.sdk.api.model.alarm.PolarAlarm
import com.polar.sdk.api.model.alarm.PolarAlarmConfig
import com.polar.sdk.api.model.alarm.PolarAlarmRepeat
import kotlinx.coroutines.flow.Flow
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.format.DateTimeFormatter

private val timeFormatter = DateTimeFormatter.ofPattern("HH:mm")

internal enum class AlarmRepeatKind { ONCE, DAILY, DAYS }

/** Returns null when the repeat is [AlarmRepeatKind.DAYS] and no day is selected. */
internal fun alarmConfigOf(
    enabled: Boolean,
    hour: Int,
    minute: Int,
    kind: AlarmRepeatKind,
    days: Set<DayOfWeek>
): PolarAlarmConfig? {
    val repeat = when (kind) {
        AlarmRepeatKind.ONCE -> PolarAlarmRepeat.Once
        AlarmRepeatKind.DAILY -> PolarAlarmRepeat.Daily
        AlarmRepeatKind.DAYS -> if (days.isEmpty()) return null else PolarAlarmRepeat.Days(days)
    }
    return PolarAlarmConfig(enabled = enabled, time = LocalTime.of(hour, minute), repeat = repeat)
}

@Composable
private fun dayName(day: DayOfWeek, short: Boolean): String = stringResource(
    when (day) {
        DayOfWeek.MONDAY -> if (short) R.string.device_alarms_day_monday_short else R.string.device_alarms_day_monday
        DayOfWeek.TUESDAY -> if (short) R.string.device_alarms_day_tuesday_short else R.string.device_alarms_day_tuesday
        DayOfWeek.WEDNESDAY -> if (short) R.string.device_alarms_day_wednesday_short else R.string.device_alarms_day_wednesday
        DayOfWeek.THURSDAY -> if (short) R.string.device_alarms_day_thursday_short else R.string.device_alarms_day_thursday
        DayOfWeek.FRIDAY -> if (short) R.string.device_alarms_day_friday_short else R.string.device_alarms_day_friday
        DayOfWeek.SATURDAY -> if (short) R.string.device_alarms_day_saturday_short else R.string.device_alarms_day_saturday
        DayOfWeek.SUNDAY -> if (short) R.string.device_alarms_day_sunday_short else R.string.device_alarms_day_sunday
    }
)

@Composable
private fun repeatText(repeat: PolarAlarmRepeat): String = when (repeat) {
    PolarAlarmRepeat.Once -> stringResource(R.string.device_alarms_once)
    PolarAlarmRepeat.Daily -> stringResource(R.string.device_alarms_daily)
    is PolarAlarmRepeat.Days -> repeat.days.sorted().map { dayName(it, short = true) }.joinToString(", ")
}

/** Lists the device alarms, and adds, edits and removes them through the callbacks. */
@Composable
@OptIn(ExperimentalComposeUiApi::class)
internal fun DeviceAlarmsScreen(
    state: DeviceAlarmsUiState,
    errors: Flow<MessageUiState>,
    onAdd: (PolarAlarmConfig) -> Unit,
    onEdit: (Int, PolarAlarmConfig) -> Unit,
    onRemove: (Int) -> Unit,
    onClose: () -> Unit
) {
    val scaffoldState = rememberScaffoldState()
    var editor by remember { mutableStateOf<AlarmEditorTarget?>(null) }

    LaunchedEffect(errors) {
        errors.collect {
            val description = it.description?.takeIf { text -> text.isNotEmpty() }
            scaffoldState.snackbarHostState.showSnackbar(listOfNotNull(it.header, description).joinToString(": "))
        }
    }

    Scaffold(
        scaffoldState = scaffoldState,
        modifier = Modifier.semantics { testTagsAsResourceId = true }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .padding(16.dp)
        ) {
            Text(
                text = stringResource(R.string.device_alarms_title),
                style = MaterialTheme.typography.h6,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 20.dp)
            )
            Button(
                onClick = { editor = AlarmEditorTarget.Add },
                enabled = state.canAdd,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp)
                    .testTag("device_alarms_add_button")
            ) {
                Text(stringResource(R.string.device_alarms_add))
            }
            if (!state.isLoaded || state.alarms.isEmpty()) {
                Text(
                    text = stringResource(if (state.isLoaded) R.string.device_alarms_empty else R.string.device_alarms_loading),
                    modifier = Modifier
                        .padding(top = 8.dp)
                        .testTag("device_alarms_status")
                )
            }
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .padding(top = 8.dp)
                    .testTag("device_alarms_list")
            ) {
                items(state.alarms, key = { it.id }) { alarm ->
                    AlarmRow(
                        alarm = alarm,
                        onEdit = { editor = AlarmEditorTarget.Edit(alarm) },
                        onRemove = { onRemove(alarm.id) }
                    )
                }
            }
            Button(
                onClick = onClose,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp)
                    .testTag("device_alarms_close_button")
            ) {
                Text(stringResource(R.string.device_alarms_close))
            }
        }
    }

    editor?.let { target ->
        AlarmEditorDialog(
            existing = (target as? AlarmEditorTarget.Edit)?.alarm,
            onSave = { config ->
                when (target) {
                    AlarmEditorTarget.Add -> onAdd(config)
                    is AlarmEditorTarget.Edit -> onEdit(target.alarm.id, config)
                }
                editor = null
            },
            onCancel = { editor = null }
        )
    }
}

private sealed class AlarmEditorTarget {
    object Add : AlarmEditorTarget()
    data class Edit(val alarm: PolarAlarm) : AlarmEditorTarget()
}

@Composable
private fun AlarmRow(alarm: PolarAlarm, onEdit: () -> Unit, onRemove: () -> Unit) {
    val off = if (alarm.enabled) "" else " (${stringResource(R.string.device_alarms_off)})"
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("device_alarm_item_${alarm.id}"),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "${alarm.time.format(timeFormatter)}  ${repeatText(alarm.repeat)}$off",
            modifier = Modifier.weight(1f)
        )
        TextButton(onClick = onEdit, modifier = Modifier.testTag("device_alarm_item_edit_${alarm.id}")) {
            Text(stringResource(R.string.device_alarms_edit))
        }
        TextButton(onClick = onRemove, modifier = Modifier.testTag("device_alarm_item_remove_${alarm.id}")) {
            Text(stringResource(R.string.device_alarms_remove))
        }
    }
}

@Composable
@OptIn(ExperimentalComposeUiApi::class)
private fun AlarmEditorDialog(existing: PolarAlarm?, onSave: (PolarAlarmConfig) -> Unit, onCancel: () -> Unit) {
    var hour by remember { mutableStateOf(existing?.time?.hour ?: 7) }
    var minute by remember { mutableStateOf(existing?.time?.minute ?: 0) }
    var enabled by remember { mutableStateOf(existing?.enabled ?: true) }
    var kind by remember {
        mutableStateOf(
            when (existing?.repeat) {
                PolarAlarmRepeat.Daily -> AlarmRepeatKind.DAILY
                is PolarAlarmRepeat.Days -> AlarmRepeatKind.DAYS
                else -> AlarmRepeatKind.ONCE
            }
        )
    }
    var days by remember { mutableStateOf((existing?.repeat as? PolarAlarmRepeat.Days)?.days ?: emptySet()) }
    val config = alarmConfigOf(enabled, hour, minute, kind, days)

    Dialog(
        onDismissRequest = onCancel,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .padding(horizontal = 8.dp)
                .semantics { testTagsAsResourceId = true }
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(
                    text = stringResource(if (existing == null) R.string.device_alarms_add else R.string.device_alarms_edit),
                    style = MaterialTheme.typography.h6,
                    modifier = Modifier.padding(bottom = 16.dp)
                )
                Column(modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        NumberDropdown(hour, 0..23, "device_alarm_editor_hour") { hour = it }
                        Text(":", modifier = Modifier.padding(horizontal = 8.dp))
                        NumberDropdown(minute, 0..59, "device_alarm_editor_minute") { minute = it }
                        Spacer(Modifier.weight(1f))
                        Text(stringResource(R.string.device_alarms_enabled), modifier = Modifier.padding(end = 8.dp))
                        Switch(
                            checked = enabled,
                            onCheckedChange = { enabled = it },
                            modifier = Modifier.testTag("device_alarm_editor_enabled")
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 16.dp)
                            .selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ToggleChip(
                            text = stringResource(R.string.device_alarms_once),
                            selected = kind == AlarmRepeatKind.ONCE,
                            tag = "device_alarm_editor_repeat_once",
                            modifier = Modifier.weight(1f),
                            role = Role.RadioButton
                        ) { kind = AlarmRepeatKind.ONCE }
                        ToggleChip(
                            text = stringResource(R.string.device_alarms_daily),
                            selected = kind == AlarmRepeatKind.DAILY,
                            tag = "device_alarm_editor_repeat_daily",
                            modifier = Modifier.weight(1f),
                            role = Role.RadioButton
                        ) { kind = AlarmRepeatKind.DAILY }
                        ToggleChip(
                            text = stringResource(R.string.device_alarms_weekdays),
                            selected = kind == AlarmRepeatKind.DAYS,
                            tag = "device_alarm_editor_repeat_days",
                            modifier = Modifier.weight(2f),
                            role = Role.RadioButton
                        ) { kind = AlarmRepeatKind.DAYS }
                    }
                    val daysActive = kind == AlarmRepeatKind.DAYS
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        DayOfWeek.values().toList().chunked(5).forEach { rowDays ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                rowDays.forEach { day ->
                                    ToggleChip(
                                        text = dayName(day, short = true),
                                        selected = daysActive && day in days,
                                        tag = "device_alarm_editor_day_${day.name.lowercase()}",
                                        modifier = Modifier.weight(1f),
                                        enabled = daysActive
                                    ) {
                                        days = if (day in days) days - day else days + day
                                    }
                                }
                                repeat(5 - rowDays.size) {
                                    Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                    }
                    Text(
                        text = if (daysActive && days.isEmpty()) stringResource(R.string.device_alarms_select_day) else "",
                        color = MaterialTheme.colors.error,
                        style = MaterialTheme.typography.caption,
                        modifier = Modifier
                            .padding(top = 4.dp)
                            .heightIn(min = 20.dp)
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 16.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onCancel, modifier = Modifier.testTag("device_alarm_editor_cancel_button")) {
                        Text(stringResource(R.string.device_alarms_cancel))
                    }
                    TextButton(
                        onClick = { config?.let(onSave) },
                        enabled = config != null,
                        modifier = Modifier.testTag("device_alarm_editor_save_button")
                    ) {
                        Text(stringResource(R.string.device_alarms_save))
                    }
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalComposeUiApi::class)
private fun NumberDropdown(value: Int, range: IntRange, tag: String, onSelected: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.testTag(tag)) {
            Text("%02d".format(value))
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.semantics { testTagsAsResourceId = true }
        ) {
            range.forEach { number ->
                DropdownMenuItem(onClick = {
                    onSelected(number)
                    expanded = false
                }, modifier = Modifier.testTag("${tag}_option_$number")) {
                    Text("%02d".format(number))
                }
            }
        }
    }
}

@Composable
private fun ToggleChip(
    text: String,
    selected: Boolean,
    tag: String,
    modifier: Modifier,
    role: Role = Role.Checkbox,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(16.dp)
    val primary = MaterialTheme.colors.primary
    val content = (if (selected) MaterialTheme.colors.onPrimary else MaterialTheme.colors.onSurface)
        .let { if (enabled) it else it.copy(alpha = ContentAlpha.disabled) }
    Box(
        modifier = modifier
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .testTag(tag)
            .clip(shape)
            .background(if (selected) primary else Color.Transparent, shape)
            .border(1.dp, if (selected) primary else content.copy(alpha = content.alpha * 0.4f), shape)
            .then(
                if (role == Role.RadioButton) {
                    Modifier.selectable(selected = selected, enabled = enabled, role = role, onClick = onClick)
                } else {
                    Modifier.toggleable(value = selected, enabled = enabled, role = role, onValueChange = { onClick() })
                }
            )
            .padding(vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text = text, color = content, maxLines = 1, style = MaterialTheme.typography.body2)
    }
}

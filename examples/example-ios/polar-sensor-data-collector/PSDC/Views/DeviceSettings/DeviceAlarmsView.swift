// Copyright © 2026 Polar Electro Oy. All rights reserved.

import SwiftUI
import PolarBleSdk

struct DeviceAlarmsView: View {
    @Environment(\.presentationMode) private var presentationMode
    @StateObject private var viewModel: DeviceAlarmsViewModel
    @State private var editorTarget: AlarmEditorTarget?

    init(source: DeviceAlarmSource) {
        _viewModel = StateObject(wrappedValue: DeviceAlarmsViewModel(source: source))
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            Text("alarm.title")
                .font(.headline)
                .padding()
                .accessibilityIdentifier("psdc.deviceAlarms.title")

            if !viewModel.isLoaded {
                Text("alarm.loading")
                    .font(.caption)
                    .foregroundColor(.secondary)
                    .padding(.horizontal)
                    .accessibilityIdentifier("psdc.deviceAlarms.loading")
            } else if viewModel.alarms.isEmpty {
                Text("alarm.empty")
                    .font(.caption)
                    .foregroundColor(.secondary)
                    .padding(.horizontal)
                    .accessibilityIdentifier("psdc.deviceAlarms.empty")
            }

            List {
                ForEach(viewModel.alarms, id: \.id) { alarm in
                    HStack {
                        Text(alarmText(alarm))
                        Spacer()
                        Button("alarm.edit") { editorTarget = .edit(alarm) }
                            .buttonStyle(.borderless)
                            .accessibilityIdentifier("psdc.deviceAlarms.edit.\(alarm.id)")
                        Button("alarm.remove") {
                            Task { await viewModel.removeAlarm(id: alarm.id) }
                        }
                        .buttonStyle(.borderless)
                        .foregroundColor(.red)
                        .accessibilityIdentifier("psdc.deviceAlarms.remove.\(alarm.id)")
                    }
                    .disabled(viewModel.isBusy)
                }
            }
            .accessibilityIdentifier("psdc.deviceAlarms.list")

            HStack {
                Button("alarm.add") { editorTarget = .add }
                    .disabled(!viewModel.canAdd)
                    .accessibilityIdentifier("psdc.deviceAlarms.add")
                Spacer()
                Button("common.close") { presentationMode.wrappedValue.dismiss() }
                    .accessibilityIdentifier("psdc.deviceAlarms.close")
            }
            .padding()
        }
        .onAppear { viewModel.startObserving() }
        .onDisappear { viewModel.stopObserving() }
        .sheet(item: $editorTarget) { target in
            AlarmEditorView(target: target) { config in
                Task {
                    switch target {
                    case .add: await viewModel.addAlarm(config)
                    case .edit(let alarm): await viewModel.editAlarm(id: alarm.id, alarm: config)
                    }
                }
            }
        }
        .alert(viewModel.error?.header ?? "", isPresented: Binding(
            get: { viewModel.error != nil },
            set: { if !$0 { viewModel.error = nil } }
        )) {
            Button("common.ok", role: .cancel) { viewModel.error = nil }
        } message: {
            Text(viewModel.error?.description ?? "")
        }
    }

    private func alarmText(_ alarm: PolarAlarm) -> String {
        let time = DeviceAlarmsText.time(hour: alarm.hour, minute: alarm.minute)
        return DeviceAlarmsText.summary(
            time: time,
            repeatText: DeviceAlarmsText.repeatText(alarm.repeatMode),
            enabled: alarm.enabled
        )
    }
}

enum AlarmEditorTarget: Identifiable {
    case add
    case edit(PolarAlarm)

    var id: Int {
        switch self {
        case .add: return -1
        case .edit(let alarm): return alarm.id
        }
    }
}

private enum RepeatKind: Hashable {
    case once, daily, days
}

struct AlarmEditorView: View {
    @Environment(\.presentationMode) private var presentationMode
    let onSave: (PolarAlarmConfig) -> Void

    @State private var time: Date
    @State private var enabled: Bool
    @State private var repeatKind: RepeatKind
    @State private var selectedDays: Set<PolarAlarmWeekday>

    fileprivate init(target: AlarmEditorTarget, onSave: @escaping (PolarAlarmConfig) -> Void) {
        self.onSave = onSave
        var hour = 7
        var minute = 0
        var isEnabled = true
        var kind = RepeatKind.once
        var days: Set<PolarAlarmWeekday> = []
        if case .edit(let alarm) = target {
            hour = alarm.hour
            minute = alarm.minute
            isEnabled = alarm.enabled
            switch alarm.repeatMode {
            case .once: kind = .once
            case .daily: kind = .daily
            case .days(let selected):
                kind = .days
                days = selected
            }
        }
        _time = State(initialValue: Calendar.current.date(bySettingHour: hour, minute: minute, second: 0, of: Date()) ?? Date())
        _enabled = State(initialValue: isEnabled)
        _repeatKind = State(initialValue: kind)
        _selectedDays = State(initialValue: days)
    }

    private var canSave: Bool {
        repeatKind != .days || !selectedDays.isEmpty
    }

    var body: some View {
        NavigationView {
            Form {
                DatePicker("alarm.time", selection: $time, displayedComponents: .hourAndMinute)
                    .accessibilityIdentifier("psdc.deviceAlarms.editor.time")
                Toggle("alarm.enabled", isOn: $enabled)
                    .accessibilityIdentifier("psdc.deviceAlarms.editor.enabled")
                Picker("alarm.repeat", selection: $repeatKind) {
                    Text("alarm.repeat.once").tag(RepeatKind.once)
                    Text("alarm.repeat.daily").tag(RepeatKind.daily)
                    Text("alarm.repeat.selectedDays").tag(RepeatKind.days)
                }
                .pickerStyle(.segmented)
                .accessibilityIdentifier("psdc.deviceAlarms.editor.repeat")
                if repeatKind == .days {
                    ForEach(PolarAlarmWeekday.allCases, id: \.self) { day in
                        Toggle(DeviceAlarmsText.weekday(day), isOn: Binding(
                            get: { selectedDays.contains(day) },
                            set: { if $0 { selectedDays.insert(day) } else { selectedDays.remove(day) } }
                        ))
                        .accessibilityIdentifier("psdc.deviceAlarms.editor.weekday.\(DeviceAlarmsText.identifier(day))")
                    }
                    if selectedDays.isEmpty {
                        Text("alarm.selectDay")
                            .font(.caption)
                            .foregroundColor(.red)
                            .accessibilityIdentifier("psdc.deviceAlarms.editor.selectDay")
                    }
                }
            }
            .accessibilityIdentifier("psdc.deviceAlarms.editor")
            .navigationBarTitle("alarm.editor.title", displayMode: .inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("common.cancel") { presentationMode.wrappedValue.dismiss() }
                        .accessibilityIdentifier("psdc.deviceAlarms.editor.cancel")
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("common.save") {
                        onSave(makeConfig())
                        presentationMode.wrappedValue.dismiss()
                    }
                    .disabled(!canSave)
                    .accessibilityIdentifier("psdc.deviceAlarms.editor.save")
                }
            }
        }
    }

    private func makeConfig() -> PolarAlarmConfig {
        let parts = Calendar.current.dateComponents([.hour, .minute], from: time)
        let mode: PolarAlarmRepeat
        switch repeatKind {
        case .once: mode = .once
        case .daily: mode = .daily
        case .days: mode = .days(selectedDays)
        }
        return PolarAlarmConfig(enabled: enabled, hour: parts.hour ?? 0, minute: parts.minute ?? 0, repeatMode: mode)
    }
}

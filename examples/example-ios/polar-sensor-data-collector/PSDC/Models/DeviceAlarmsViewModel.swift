// Copyright © 2026 Polar Electro Oy. All rights reserved.

import Foundation
import PolarBleSdk

protocol DeviceAlarmSource {
    func observeAlarms() -> AsyncThrowingStream<[PolarAlarm], Error>
    func addAlarm(_ alarm: PolarAlarmConfig) async throws
    func editAlarm(id: Int, alarm: PolarAlarmConfig) async throws
    func removeAlarm(id: Int) async throws
}

struct PolarDeviceAlarmSource: DeviceAlarmSource {
    let api: PolarBleApi
    let identifier: String

    func observeAlarms() -> AsyncThrowingStream<[PolarAlarm], Error> {
        api.observeAlarms(identifier: identifier)
    }

    func addAlarm(_ alarm: PolarAlarmConfig) async throws {
        try await DeviceApiCallSerializer.shared.serialize(identifier) {
            try await api.addAlarm(identifier: identifier, alarm: alarm)
        }
    }

    func editAlarm(id: Int, alarm: PolarAlarmConfig) async throws {
        try await DeviceApiCallSerializer.shared.serialize(identifier) {
            try await api.editAlarm(identifier: identifier, id: id, alarm: alarm)
        }
    }

    func removeAlarm(id: Int) async throws {
        try await DeviceApiCallSerializer.shared.serialize(identifier) {
            try await api.removeAlarm(identifier: identifier, id: id)
        }
    }
}

struct DeviceAlarmsError: Equatable {
    let header: String
    let description: String
}

enum DeviceAlarmsText {
    static func localized(_ key: String) -> String {
        NSLocalizedString(key, comment: "Device alarm UI text")
    }

    static func weekday(_ day: PolarAlarmWeekday) -> String {
        switch day {
        case .monday: return localized("alarm.weekday.monday")
        case .tuesday: return localized("alarm.weekday.tuesday")
        case .wednesday: return localized("alarm.weekday.wednesday")
        case .thursday: return localized("alarm.weekday.thursday")
        case .friday: return localized("alarm.weekday.friday")
        case .saturday: return localized("alarm.weekday.saturday")
        case .sunday: return localized("alarm.weekday.sunday")
        }
    }

    static func shortWeekday(_ day: PolarAlarmWeekday) -> String {
        switch day {
        case .monday: return localized("alarm.weekday.short.monday")
        case .tuesday: return localized("alarm.weekday.short.tuesday")
        case .wednesday: return localized("alarm.weekday.short.wednesday")
        case .thursday: return localized("alarm.weekday.short.thursday")
        case .friday: return localized("alarm.weekday.short.friday")
        case .saturday: return localized("alarm.weekday.short.saturday")
        case .sunday: return localized("alarm.weekday.short.sunday")
        }
    }

    static func identifier(_ day: PolarAlarmWeekday) -> String {
        switch day {
        case .monday: return "monday"
        case .tuesday: return "tuesday"
        case .wednesday: return "wednesday"
        case .thursday: return "thursday"
        case .friday: return "friday"
        case .saturday: return "saturday"
        case .sunday: return "sunday"
        }
    }

    static func time(hour: Int, minute: Int) -> String {
        String(format: "%02d:%02d", hour, minute)
    }

    static func repeatText(_ mode: PolarAlarmRepeat) -> String {
        switch mode {
        case .once: return localized("alarm.repeat.once")
        case .daily: return localized("alarm.repeat.daily")
        case .days(let days): return days.sorted().map(shortWeekday).joined(separator: ", ")
        }
    }

    static func summary(time: String, repeatText: String, enabled: Bool) -> String {
        let format = localized("alarm.summary")
        let state = enabled ? "" : localized("alarm.state.off")
        return String(format: format, time, repeatText, state)
    }

    static func describe(_ error: Error) -> String {
        guard let polarError = error as? PolarErrors else {
            return error.localizedDescription
        }
        switch polarError {
        case .operationNotSupported: return localized("alarm.error.unsupported")
        case .serviceNotFound: return localized("alarm.error.serviceNotFound")
        case .deviceNotFound: return localized("alarm.error.deviceNotFound")
        case .deviceNotConnected: return localized("alarm.error.disconnected")
        case .invalidArgument(let description): return description.isEmpty ? localized("alarm.error.invalid") : description
        case .timeout(let description): return description.isEmpty ? localized("alarm.error.timeout") : description
        case .deviceError(let description): return description.isEmpty ? localized("alarm.error.device") : description
        default: return String(describing: polarError)
        }
    }
}

@MainActor
final class DeviceAlarmsViewModel: ObservableObject {
    @Published private(set) var alarms: [PolarAlarm] = []
    @Published private(set) var isObserving = false
    @Published private(set) var isLoaded = false
    @Published private(set) var isBusy = false
    @Published var error: DeviceAlarmsError?

    private let source: DeviceAlarmSource
    private var observeTask: Task<Void, Never>?

    var canAdd: Bool {
        isLoaded && !isBusy && alarms.count < POLAR_ALARM_MAX_COUNT
    }

    init(source: DeviceAlarmSource) {
        self.source = source
    }

    deinit {
        observeTask?.cancel()
    }

    func startObserving() {
        stopObserving()
        isObserving = true
        observeTask = Task { [weak self, source] in
            do {
                for try await list in source.observeAlarms() {
                    guard let self, !Task.isCancelled else { return }
                    self.alarms = list
                    self.isLoaded = true
                }
            } catch {
                guard let self, !Task.isCancelled else { return }
                self.resetState()
                self.show(DeviceAlarmsText.localized("alarm.error.read.title"), error)
            }
        }
    }

    func stopObserving() {
        observeTask?.cancel()
        observeTask = nil
        resetState()
    }

    func addAlarm(_ alarm: PolarAlarmConfig) async {
        await modify(DeviceAlarmsText.localized("alarm.error.add.title")) { try await $0.addAlarm(alarm) }
    }

    func editAlarm(id: Int, alarm: PolarAlarmConfig) async {
        await modify(DeviceAlarmsText.localized("alarm.error.edit.title")) { try await $0.editAlarm(id: id, alarm: alarm) }
    }

    func removeAlarm(id: Int) async {
        await modify(DeviceAlarmsText.localized("alarm.error.remove.title")) { try await $0.removeAlarm(id: id) }
    }

    private func modify(_ header: String, _ request: (DeviceAlarmSource) async throws -> Void) async {
        isBusy = true
        do {
            try await request(source)
        } catch {
            show(header, error)
        }
        isBusy = false
    }

    private func resetState() {
        alarms = []
        isObserving = false
        isLoaded = false
        isBusy = false
    }

    private func show(_ header: String, _ error: Error) {
        AppLogger.log("Error: \(header) Description: \(error)")
        self.error = DeviceAlarmsError(header: header, description: DeviceAlarmsText.describe(error))
    }
}

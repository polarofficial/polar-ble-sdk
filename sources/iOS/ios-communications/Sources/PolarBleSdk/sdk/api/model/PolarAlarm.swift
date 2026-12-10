///  Copyright © 2026 Polar Electro Oy. All rights reserved.

import Foundation

/// Maximum number of alarms a Polar device stores.
public let POLAR_ALARM_MAX_COUNT = 15

/// Day of the week of an alarm repeat. The raw values are the days of the device alarm API, counted from Monday.
public enum PolarAlarmWeekday: Int, CaseIterable, Comparable {
    case monday = 0
    case tuesday
    case wednesday
    case thursday
    case friday
    case saturday
    case sunday

    public static func < (lhs: PolarAlarmWeekday, rhs: PolarAlarmWeekday) -> Bool {
        lhs.rawValue < rhs.rawValue
    }
}

/// When an alarm repeats.
public enum PolarAlarmRepeat: Equatable {
    /// The alarm rings once, at the next occurrence of its time. The device removes it after it has occurred.
    case once

    /// The alarm rings every day.
    case daily

    /// The alarm rings on the given days. Must have 1 to 6 days, use `daily` for all days.
    case days(Set<PolarAlarmWeekday>)
}

/// Settings of an alarm that is added or edited.
public struct PolarAlarmConfig: Equatable {

    /// True if the alarm is on.
    public let enabled: Bool

    /// Hour of the alarm in the local time of the device, 0 to 23.
    public let hour: Int

    /// Minute of the alarm, 0 to 59. The device does not support seconds.
    public let minute: Int

    /// When the alarm repeats.
    public let repeatMode: PolarAlarmRepeat

    public init(enabled: Bool, hour: Int, minute: Int, repeatMode: PolarAlarmRepeat) {
        self.enabled = enabled
        self.hour = hour
        self.minute = minute
        self.repeatMode = repeatMode
    }
}

/// An alarm that is stored in a device.
public struct PolarAlarm: Equatable {

    /// Id of the alarm in the device, 0 to 99. Use it to edit or remove the alarm.
    public let id: Int

    /// True if the alarm is on.
    public let enabled: Bool

    /// Hour of the alarm in the local time of the device, 0 to 23.
    public let hour: Int

    /// Minute of the alarm, 0 to 59.
    public let minute: Int

    /// When the alarm repeats. An alarm that repeats on all seven days is `daily`.
    public let repeatMode: PolarAlarmRepeat

    public init(id: Int, enabled: Bool, hour: Int, minute: Int, repeatMode: PolarAlarmRepeat) {
        self.id = id
        self.enabled = enabled
        self.hour = hour
        self.minute = minute
        self.repeatMode = repeatMode
    }
}

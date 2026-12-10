///  Copyright © 2026 Polar Electro Oy. All rights reserved.

import Foundation

/// Builds ALARM.API requests and parses its `alarms_changed` event.
enum PolarAlarmUtils {

    static let alarmApiPath = "/REST/ALARM.API"
    static let alarmsChangedEvent = "alarms_changed"

    static let unsubscribePath = "\(alarmApiPath)?cmd=unsubscribe&event=\(alarmsChangedEvent)"

    static let subscribePath =
        "\(alarmApiPath)?cmd=subscribe&event=\(alarmsChangedEvent)&resend=1&details=[ids,on,times,repeats]"

    private static let repeatOnce = -1
    private static let repeatDaily = -2
    private static let maxRepeatDays = 6
    private static let maxAlarmId = 99

    static func addAlarmPath(_ alarm: PolarAlarmConfig) throws -> String {
        postPath("add_alarm", try alarmParams(alarm))
    }

    static func editAlarmPath(id: Int, alarm: PolarAlarmConfig) throws -> String {
        try requireValidId(id)
        return postPath("edit_alarm", "id=\(id),\(try alarmParams(alarm))")
    }

    static func removeAlarmPath(id: Int) throws -> String {
        try requireValidId(id)
        return postPath("remove_alarm", "id=\(id)")
    }

    private static func postPath(_ endpoint: String, _ params: String) -> String {
        "\(alarmApiPath)?cmd=post&endpoint=\(endpoint)&params=[\(params)]"
    }

    private static func requireValidId(_ id: Int) throws {
        guard (0...maxAlarmId).contains(id) else {
            throw PolarErrors.invalidArgument(description: "Alarm id must be 0 to \(maxAlarmId): \(id)")
        }
    }

    private static func alarmParams(_ alarm: PolarAlarmConfig) throws -> String {
        let time = try encodeTime(hour: alarm.hour, minute: alarm.minute)
        return "on=\(alarm.enabled ? 1 : 0),time=\(time),repeat=\(try encodeRepeat(alarm.repeatMode))"
    }

    private static func encodeTime(hour: Int, minute: Int) throws -> String {
        guard (0...23).contains(hour), (0...59).contains(minute) else {
            throw PolarErrors.invalidArgument(description: "Alarm time must be 0:00 to 23:59: \(hour):\(minute)")
        }
        return "\(hour):" + (minute < 10 ? "0\(minute)" : "\(minute)")
    }

    private static func encodeRepeat(_ repeatMode: PolarAlarmRepeat) throws -> String {
        switch repeatMode {
        case .once:
            return "[\(repeatOnce)]"
        case .daily:
            return "[\(repeatDaily)]"
        case .days(let days):
            guard !days.isEmpty, days.count <= maxRepeatDays else {
                throw PolarErrors.invalidArgument(
                    description: "Alarm repeat days must have 1 to \(maxRepeatDays) days, use daily for all days")
            }
            return "[" + days.sorted().map { String($0.rawValue) }.joined(separator: ",") + "]"
        }
    }

    private struct AlarmsChanged: Decodable {
        let ids: [Int]
        let on: [Int]
        let times: [String]
        let repeats: [[Int]]
    }

    /// An `alarms_changed` event. Decoding fails if the event is not valid.
    struct AlarmsChangedEvent: Decodable {
        let alarms: [PolarAlarm]

        private enum CodingKeys: String, CodingKey {
            case alarmsChanged = "alarms_changed"
        }

        init(from decoder: Decoder) throws {
            let container = try decoder.container(keyedBy: CodingKeys.self)
            let details = try container.decode(AlarmsChanged.self, forKey: .alarmsChanged)
            guard details.on.count == details.ids.count,
                  details.times.count == details.ids.count,
                  details.repeats.count == details.ids.count else {
                throw DecodingError.dataCorruptedError(forKey: .alarmsChanged, in: container,
                                                       debugDescription: "Alarm lists differ in length")
            }
            alarms = try details.ids.indices.map { index in
                guard let time = PolarAlarmUtils.parseTime(details.times[index]),
                      let repeatMode = PolarAlarmUtils.parseRepeat(details.repeats[index]) else {
                    throw DecodingError.dataCorruptedError(forKey: .alarmsChanged, in: container,
                                                           debugDescription: "Invalid alarm time or repeat")
                }
                return PolarAlarm(id: details.ids[index],
                                  enabled: details.on[index] == 1,
                                  hour: time.hour,
                                  minute: time.minute,
                                  repeatMode: repeatMode)
            }
        }
    }

    fileprivate static func parseTime(_ time: String) -> (hour: Int, minute: Int)? {
        let parts = time.split(separator: ":", omittingEmptySubsequences: false)
        guard parts.count == 2, let hour = Int(parts[0]), let minute = Int(parts[1]),
              (0...23).contains(hour), (0...59).contains(minute) else { return nil }
        return (hour, minute)
    }

    fileprivate static func parseRepeat(_ values: [Int]) -> PolarAlarmRepeat? {
        if values == [repeatOnce] { return .once }
        if values == [repeatDaily] { return .daily }
        guard !values.isEmpty else { return nil }
        var days = Set<PolarAlarmWeekday>()
        for value in values {
            guard let day = PolarAlarmWeekday(rawValue: value) else { return nil }
            days.insert(day)
        }
        // All seven days is a daily alarm, which is the only form that can be written back.
        return days.count == PolarAlarmWeekday.allCases.count ? .daily : .days(days)
    }
}

// Copyright © 2026 Polar Electro Oy. All rights reserved.

import XCTest

@testable import PolarBleSdk

final class PolarAlarmUtilsTests: XCTestCase {

    private func config(enabled: Bool = true, hour: Int = 7, minute: Int = 30,
                        repeatMode: PolarAlarmRepeat = .once) -> PolarAlarmConfig {
        PolarAlarmConfig(enabled: enabled, hour: hour, minute: minute, repeatMode: repeatMode)
    }

    private func assertInvalidArgument(_ expression: @autoclosure () throws -> String,
                                       file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertThrowsError(try expression(), file: file, line: line) { error in
            guard case PolarErrors.invalidArgument = error else {
                return XCTFail("Expected invalidArgument, got \(error)", file: file, line: line)
            }
        }
    }

    // MARK: - Requests

    func test_addAlarmPath_onceAlarm_encodesOnceRepeat() throws {
        XCTAssertEqual(try PolarAlarmUtils.addAlarmPath(config()),
                       "/REST/ALARM.API?cmd=post&endpoint=add_alarm&params=[on=1,time=7:30,repeat=[-1]]")
    }

    func test_addAlarmPath_dailyAlarm_encodesDailyRepeat() throws {
        XCTAssertEqual(try PolarAlarmUtils.addAlarmPath(config(repeatMode: .daily)),
                       "/REST/ALARM.API?cmd=post&endpoint=add_alarm&params=[on=1,time=7:30,repeat=[-2]]")
    }

    func test_addAlarmPath_disabledAlarm_encodesOnZero() throws {
        XCTAssertTrue(try PolarAlarmUtils.addAlarmPath(config(enabled: false)).contains("on=0,"))
    }

    func test_addAlarmPath_singleDigitMinute_isZeroPadded() throws {
        XCTAssertTrue(try PolarAlarmUtils.addAlarmPath(config(hour: 0, minute: 5)).contains("time=0:05,"))
    }

    func test_addAlarmPath_days_areSortedFromMonday() throws {
        let path = try PolarAlarmUtils.addAlarmPath(config(repeatMode: .days([.sunday, .monday, .wednesday])))

        XCTAssertTrue(path.hasSuffix("repeat=[0,2,6]]"))
    }

    func test_addAlarmPath_emptyDays_throwsInvalidArgument() {
        assertInvalidArgument(try PolarAlarmUtils.addAlarmPath(config(repeatMode: .days([]))))
    }

    func test_addAlarmPath_sevenDays_throwsInvalidArgument() {
        assertInvalidArgument(try PolarAlarmUtils.addAlarmPath(config(repeatMode: .days(Set(PolarAlarmWeekday.allCases)))))
    }

    func test_addAlarmPath_hourOutOfRange_throwsInvalidArgument() {
        assertInvalidArgument(try PolarAlarmUtils.addAlarmPath(config(hour: 24)))
    }

    func test_addAlarmPath_minuteOutOfRange_throwsInvalidArgument() {
        assertInvalidArgument(try PolarAlarmUtils.addAlarmPath(config(minute: 60)))
    }

    func test_editAlarmPath_includesIdBeforeSettings() throws {
        XCTAssertEqual(try PolarAlarmUtils.editAlarmPath(id: 3, alarm: config(repeatMode: .daily)),
                       "/REST/ALARM.API?cmd=post&endpoint=edit_alarm&params=[id=3,on=1,time=7:30,repeat=[-2]]")
    }

    func test_editAlarmPath_idAboveRange_throwsInvalidArgument() {
        assertInvalidArgument(try PolarAlarmUtils.editAlarmPath(id: 100, alarm: config()))
    }

    func test_removeAlarmPath_encodesId() throws {
        XCTAssertEqual(try PolarAlarmUtils.removeAlarmPath(id: 99),
                       "/REST/ALARM.API?cmd=post&endpoint=remove_alarm&params=[id=99]")
    }

    func test_removeAlarmPath_negativeId_throwsInvalidArgument() {
        assertInvalidArgument(try PolarAlarmUtils.removeAlarmPath(id: -1))
    }

    // MARK: - Events

    private func parse(_ json: String) -> [PolarAlarm]? {
        (try? JSONDecoder().decode(PolarAlarmUtils.AlarmsChangedEvent.self, from: Data(json.utf8)))?.alarms
    }

    private func event(ids: String = "[0,1]", on: String = "[1,0]", times: String = "[\"7:00\",\"17:30\"]",
                       repeats: String = "[[0,1,2,3,4],[-2]]") -> String {
        "{\"service\":\"ALARM.API\",\"priority\":1,\"alarms_changed\":{\"ids\":\(ids),\"on\":\(on),\"times\":\(times),\"repeats\":\(repeats)}}"
    }

    func test_parseAlarmsChanged_validEvent_returnsAlarms() {
        XCTAssertEqual(parse(event()), [
            PolarAlarm(id: 0, enabled: true, hour: 7, minute: 0,
                       repeatMode: .days([.monday, .tuesday, .wednesday, .thursday, .friday])),
            PolarAlarm(id: 1, enabled: false, hour: 17, minute: 30, repeatMode: .daily)
        ])
    }

    func test_parseAlarmsChanged_onceRepeat_returnsOnce() {
        XCTAssertEqual(parse(event(ids: "[4]", on: "[1]", times: "[\"6:05\"]", repeats: "[[-1]]"))?.first?.repeatMode, .once)
    }

    func test_parseAlarmsChanged_allSevenDays_returnsDaily() {
        XCTAssertEqual(parse(event(ids: "[4]", on: "[1]", times: "[\"6:05\"]", repeats: "[[0,1,2,3,4,5,6]]"))?.first?.repeatMode, .daily)
    }

    func test_parseAlarmsChanged_noAlarms_returnsEmptyList() {
        XCTAssertEqual(parse(event(ids: "[]", on: "[]", times: "[]", repeats: "[]")), [])
    }

    func test_parseAlarmsChanged_listsOfDifferentLength_returnsNil() {
        XCTAssertNil(parse(event(on: "[1]")))
    }

    func test_parseAlarmsChanged_invalidTime_returnsNil() {
        XCTAssertNil(parse(event(times: "[\"7:00\",\"25:00\"]")))
    }

    func test_parseAlarmsChanged_timeWithoutColon_returnsNil() {
        XCTAssertNil(parse(event(times: "[\"7:00\",\"1730\"]")))
    }

    func test_parseAlarmsChanged_emptyRepeat_returnsNil() {
        XCTAssertNil(parse(event(repeats: "[[0],[]]")))
    }

    func test_parseAlarmsChanged_unknownDay_returnsNil() {
        XCTAssertNil(parse(event(repeats: "[[0],[7]]")))
    }

    func test_parseAlarmsChanged_otherEvent_returnsNil() {
        XCTAssertNil(parse("{\"service\":\"ALARM.API\",\"other\":{}}"))
    }

    func test_parseAlarmsChanged_invalidJson_returnsNil() {
        XCTAssertNil(parse("not json"))
    }
}

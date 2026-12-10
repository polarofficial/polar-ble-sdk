//  Copyright © 2024 Polar. All rights reserved.

import Foundation

private let ARABICA_USER_ROOT_FOLDER = "/U/0/"
private let SLEEP_DIRECTORY = "SLEEP/"
private let SLEEP_PROTO = "SLEEPRES.BPB"
private let NRST_DIRECTORY = "NSTRESUL/"
private let NRST_PROTO = "NSTRCONT.BPB"
private let dateFormat: DateFormatter = {
    let formatter = DateFormatter()
    formatter.dateFormat = "yyyyMMdd"
    formatter.locale = Locale(identifier: "en_US_POSIX")
    formatter.timeZone = TimeZone.current
    return formatter
}()
private let TAG = "PolarSleepUtils"

internal class PolarSleepUtils {

    static func dayDirectoryName(for date: Date) -> String {
        "\(dateFormat.string(from: date))/"
    }

    static func listDayDirectories(client: BlePsFtpClient) async throws -> Set<String> {
        let operation = Protocol_PbPFtpOperation.with { $0.command = .get; $0.path = ARABICA_USER_ROOT_FOLDER }
        let response = try await client.request(try operation.serializedBytes())
        let directory = try Protocol_PbPFtpDirectory(serializedBytes: Data(response))
        return Set(directory.entries.map(\.name))
    }

    static func isFileNotFound(_ error: Error) -> Bool {
        guard case let BlePsFtpException.responseError(code) = error else { return false }
        return code == Protocol_PbPFtpError.noSuchFileOrDirectory.rawValue
    }

    /// Reads a date's sleep data, retrying primary read failures with exponential backoff.
    static func readSleepFromDayDirectory(
        client: BlePsFtpClient,
        date: Date,
        maxAttempts: Int = 3,
        baseRetryDelayMs: UInt64 = 500,
        sleepForRetry: (UInt64) async throws -> Void = { try await Task.sleep(nanoseconds: $0) }
    ) async throws -> PolarSleepData.PolarSleepAnalysisResult {
        var attempt = 1
        let result: PolarSleepData.PolarSleepAnalysisResult
        while true {
            try Task.checkCancellation()
            do {
                result = try await readSleepData(client: client, date: date)
                break
            } catch {
                try Task.checkCancellation()
                if error is CancellationError || isFileNotFound(error) || attempt >= maxAttempts {
                    throw error
                }
                let delayMs = baseRetryDelayMs << (attempt - 1) // 1x, 2x, 4x, ... of the base delay
                BleLogger.error(TAG, "readSleepFromDayDirectory failed for date \(date) on attempt \(attempt)/\(maxAttempts), retrying in \(delayMs)ms: \(error)")
                try await sleepForRetry(delayMs * 1_000_000)
                attempt += 1
            }
        }
        try Task.checkCancellation()
        return try await readSleepSkinTemperatureResult(client: client, date: date, sleepAnalysisResult: result)
    }

    static func readSleepData(client: BlePsFtpClient, date: Date) async throws -> PolarSleepData.PolarSleepAnalysisResult {
        let dayDirectory = dayDirectoryName(for: date)
        BleLogger.trace(TAG, "readSleepFromDayDirectory: \(dayDirectory)")
        let sleepDataFilePath = "\(ARABICA_USER_ROOT_FOLDER)\(dayDirectory)\(SLEEP_DIRECTORY)\(SLEEP_PROTO)"
        let operation = Protocol_PbPFtpOperation.with { $0.command = .get; $0.path = sleepDataFilePath }
        do {
            let response = try await client.request(try operation.serializedBytes())
            let proto = try Data_PbSleepAnalysisResult(serializedBytes: Data(response))
            return PolarSleepData.PolarSleepAnalysisResult(
                sleepStartTime: try PolarTimeUtils.pbLocalDateTimeToDate(pbLocalDateTime: proto.sleepStartTime),
                sleepEndTime: try PolarTimeUtils.pbLocalDateTimeToDate(pbLocalDateTime: proto.sleepEndTime),
                lastModified: proto.hasLastModified ? try PolarTimeUtils.pbSystemDateTimeToDate(pbSystemDateTime: proto.lastModified) : nil,
                sleepGoalMinutes: proto.sleepGoalMinutes,
                sleepWakePhases: PolarSleepData.fromPbSleepwakePhasesListProto(pbSleepwakePhasesList: proto.sleepwakePhases),
                snoozeTime: try PolarSleepData.convertSnoozeTimeListToLocalTime(snoozeTimeList: proto.snoozeTime),
                alarmTime: proto.hasAlarmTime ? try PolarTimeUtils.pbLocalDateTimeToDate(pbLocalDateTime: proto.alarmTime) : nil,
                sleepStartOffsetSeconds: proto.sleepStartOffsetSeconds,
                sleepEndOffsetSeconds: proto.sleepStartOffsetSeconds,
                userSleepRating: proto.hasUserSleepRating ? PolarSleepData.SleepRating(rawValue: proto.userSleepRating.rawValue) : nil,
                deviceId: proto.hasRecordingDevice ? proto.recordingDevice.deviceID : nil,
                batteryRanOut: proto.hasBatteryRanOut ? proto.batteryRanOut : nil,
                sleepCycles: PolarSleepData.fromPbSleepCyclesList(pbSleepCyclesList: proto.sleepCycles),
                sleepResultDate: try PolarTimeUtils.pbDateToDateComponents(pbDate: proto.sleepResultDate),
                originalSleepRange: try PolarSleepData.fromPbOriginalSleepRange(pbOriginalSleepRange: proto.originalSleepRange)
            )
        } catch {
            if isFileNotFound(error) {
                BleLogger.trace(TAG, "readSleepData() no sleep file at: \(sleepDataFilePath)")
            } else if !(error is CancellationError) {
                BleLogger.error(TAG, "readSleepData() failed for path: \(sleepDataFilePath), error: \(error)")
            }
            throw error
        }
    }

    static func readSleepSkinTemperatureResult(client: BlePsFtpClient, date: Date, sleepAnalysisResult: PolarSleepData.PolarSleepAnalysisResult) async throws -> PolarSleepData.PolarSleepAnalysisResult {
        let dayDirectory = dayDirectoryName(for: date)
        BleLogger.trace(TAG, "readSleepSkinTemperature: \(dayDirectory)")
        var result = sleepAnalysisResult
        let filePath = "\(ARABICA_USER_ROOT_FOLDER)\(dayDirectory)\(NRST_DIRECTORY)\(NRST_PROTO)"
        let operation = Protocol_PbPFtpOperation.with { $0.command = .get; $0.path = filePath }
        do {
            let response = try await client.request(try operation.serializedBytes())
            try Task.checkCancellation()
            let proto = try Data_PbSleepSkinTemperatureResult(serializedBytes: Data(response))
            result.sleepSkinTemperatureResult = try PolarSleepData.fromPbSleepTemperatureResult(pbSleepTemperatureResult: proto)
        } catch {
            try Task.checkCancellation()
            if error is CancellationError { throw error }
            if isFileNotFound(error) {
                BleLogger.trace(TAG, "readSleepSkinTemperature() no temperature file at: \(filePath)")
            } else {
                BleLogger.error(TAG, "readSleepSkinTemperature() failed for path: \(filePath), error: \(error)")
            }
        }
        return result
    }
}

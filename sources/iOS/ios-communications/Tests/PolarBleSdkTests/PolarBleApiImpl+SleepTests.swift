// Copyright © 2026 Polar. All rights reserved.

import XCTest

@testable import PolarBleSdk

final class PolarBleApiImplSleepTests: XCTestCase {

    private let deviceId = "ABCDEF01"
    private var mockClient: MockBlePsFtpClient!
    private var mockSession: MockBleDeviceSession!
    private var api: PolarBleApiImplWithMockSession!

    override func setUpWithError() throws {
        BlePolarDeviceCapabilitiesUtility.resetAndInitializeForTesting(
            deviceFileSystemTypes: ["h10": .h10FileSystem],
            defaultFileSystemType: .polarFileSystemV2,
            defaultRecordingSupported: false
        )
        mockClient = MockBlePsFtpClient(gattServiceTransmitter: MockPolarGattServiceTransmitter())
        mockSession = MockBleDeviceSession(mockFtpClient: mockClient)
        api = PolarBleApiImplWithMockSession(mockDeviceSession: mockSession)
    }

    override func tearDownWithError() throws {
        api = nil
        mockSession = nil
        mockClient = nil
    }

    func test_stopSleepRecording_success_checksServiceAndSendsStopEndpointNotification() async throws {
        try await api.stopSleepRecording(identifier: deviceId)

        XCTAssertEqual(mockClient.requestCalls.count, 1)
        let getOperation = try Protocol_PbPFtpOperation(serializedBytes: mockClient.requestCalls[0])
        XCTAssertEqual(getOperation.command, .get)
        XCTAssertEqual(getOperation.path, "/REST/SLEEP.API")

        XCTAssertEqual(mockClient.writeCalls.count, 1)
        let putOperation = try Protocol_PbPFtpOperation(serializedBytes: mockClient.writeCalls[0].header as Data)
        XCTAssertEqual(putOperation.command, .put)
        XCTAssertEqual(putOperation.path, "/REST/SLEEP.API?cmd=post&endpoint=stop_sleep_recording")
        XCTAssertEqual(readAll(from: mockClient.writeCalls[0].data), Data("{}".utf8))
    }

    func test_stopSleepRecording_whenServiceProbeFails_propagatesError() async {
        mockClient.requestReturnValue = .failure(NSError(domain: "sleep", code: 42))

        do {
            try await api.stopSleepRecording(identifier: deviceId)
            XCTFail("Expected error")
        } catch let error as PolarErrors {
            if case .deviceError = error {
                XCTAssertTrue(true)
            } else {
                XCTFail("Expected PolarErrors.deviceError, got \(error)")
            }
        } catch {
            XCTFail("Unexpected error type: \(error)")
        }
    }

    func test_getSleepRecordingState_returnsLastValueFromFirstEventBatch() async throws {
        mockClient.receiveNotificationCalls = [
            (restApiNotificationId, [sleepRecordingEvent(enabled: 1), sleepRecordingEvent(enabled: 0)], false)
        ]

        let state = try await api.getSleepRecordingState(identifier: deviceId, timeoutMs: 2_000)

        XCTAssertFalse(state)
        XCTAssertEqual(mockClient.writeCalls.count, 1)
        let operation = try Protocol_PbPFtpOperation(serializedBytes: mockClient.writeCalls[0].header as Data)
        XCTAssertEqual(operation.path, "/REST/SLEEP.API?cmd=subscribe&event=sleep_recording_state&details=[enabled]")
    }

    func test_getSleepRecordingStatus_whenNotificationsHang_throwsTimeout() async {
        let hangingClient = HangingSleepNotificationClient(gattServiceTransmitter: MockPolarGattServiceTransmitter())
        let hangingSession = MockBleDeviceSession(mockFtpClient: hangingClient)
        let hangingApi = PolarBleApiImplWithMockSession(mockDeviceSession: hangingSession)

        do {
            _ = try await hangingApi.getSleepRecordingStatus(identifier: deviceId, timeoutMs: 100)
            XCTFail("Expected timeout")
        } catch let error as PolarErrors {
            if case .timeout = error {
                XCTAssertTrue(true)
            } else {
                XCTFail("Expected PolarErrors.timeout, got \(error)")
            }
        } catch {
            XCTFail("Unexpected error type: \(error)")
        }
    }

    func test_getSleepRecordingStatus_whenNotificationStreamFails_propagatesOriginalError() async {
        let expected = NSError(domain: "sleep.notification", code: 999)
        let failingClient = FailingSleepNotificationClient(
            gattServiceTransmitter: MockPolarGattServiceTransmitter(),
            waitNotificationError: expected
        )
        let failingSession = MockBleDeviceSession(mockFtpClient: failingClient)
        let failingApi = PolarBleApiImplWithMockSession(mockDeviceSession: failingSession)

        do {
            _ = try await failingApi.getSleepRecordingStatus(identifier: deviceId, timeoutMs: 2_000)
            XCTFail("Expected stream failure")
        } catch {
            let nsError = error as NSError
            XCTAssertEqual(nsError.domain, expected.domain)
            XCTAssertEqual(nsError.code, expected.code)
        }
    }

    func test_observeSleepRecordingStatus_subscribesAndYieldsMappedStatusBatches() async throws {
        mockClient.receiveNotificationCalls = [
            (restApiNotificationId, [sleepRecordingEvent(enabled: 1), sleepRecordingEvent(enabled: 0)], false)
        ]

        var values: [[PolarSleepRecordingStatus]] = []
        for try await batch in api.observeSleepRecordingStatus(identifier: deviceId) {
            values.append(batch)
        }

        XCTAssertEqual(values.count, 1)
        XCTAssertEqual(values[0], [.enabled, .disabled])

        XCTAssertEqual(mockClient.requestCalls.count, 1)
        let getOperation = try Protocol_PbPFtpOperation(serializedBytes: mockClient.requestCalls[0])
        XCTAssertEqual(getOperation.path, "/REST/SLEEP.API")

        XCTAssertEqual(mockClient.writeCalls.count, 1)
        let subscribeOperation = try Protocol_PbPFtpOperation(serializedBytes: mockClient.writeCalls[0].header as Data)
        XCTAssertEqual(subscribeOperation.command, .put)
        XCTAssertEqual(subscribeOperation.path, "/REST/SLEEP.API?cmd=subscribe&event=sleep_recording_state&details=[enabled]")
        XCTAssertEqual(readAll(from: mockClient.writeCalls[0].data), Data("{}".utf8))
    }

    func test_observeSleepRecordingStatus_whenEnabledMissing_yieldsUnknown() async throws {
        mockClient.receiveNotificationCalls = [
            (restApiNotificationId, [sleepRecordingEventMissingEnabled()], false)
        ]

        var values: [[PolarSleepRecordingStatus]] = []
        for try await batch in api.observeSleepRecordingStatus(identifier: deviceId) {
            values.append(batch)
        }

        XCTAssertEqual(values.count, 1)
        XCTAssertEqual(values[0], [.unknown])
    }

    func test_getSleepRecordingStatus_returnsLastStatusFromFirstEventBatch() async throws {
        mockClient.receiveNotificationCalls = [
            (restApiNotificationId, [sleepRecordingEvent(enabled: 1), sleepRecordingEvent(enabled: 0)], false)
        ]

        let status = try await api.getSleepRecordingStatus(identifier: deviceId, timeoutMs: 2_000)

        XCTAssertEqual(status, .disabled)
    }

    func test_getSleepRecordingStatus_whenEnabledMissing_returnsUnknown() async throws {
        mockClient.receiveNotificationCalls = [
            (restApiNotificationId, [sleepRecordingEventMissingEnabled()], false)
        ]

        let status = try await api.getSleepRecordingStatus(identifier: deviceId, timeoutMs: 2_000)

        XCTAssertEqual(status, .unknown)
    }

    func test_observeSleepRecordingState_deprecated_whenEnabledMissing_yieldsFalse() async throws {
        mockClient.receiveNotificationCalls = [
            (restApiNotificationId, [sleepRecordingEventMissingEnabled()], false)
        ]

        var values: [[Bool]] = []
        for try await batch in api.observeSleepRecordingState(identifier: deviceId) {
            values.append(batch)
        }

        XCTAssertEqual(values.count, 1)
        XCTAssertEqual(values[0], [false])
    }

    func test_getSleepRecordingStatus_multipleConsumers_firstCancelledSecondSucceeds() async throws {
        let broadcastingClient = BroadcastingMockBlePsFtpClient(gattServiceTransmitter: MockPolarGattServiceTransmitter())
        let broadcastingSession = MockBleDeviceSession(mockFtpClient: broadcastingClient)
        let broadcastingApi = PolarBleApiImplWithMockSession(mockDeviceSession: broadcastingSession)

        // First caller subscribes, then is cancelled before the device answers.
        let firstTask = Task {
            _ = try await broadcastingApi.getSleepRecordingStatus(identifier: deviceId, timeoutMs: 10_000)
        }
        try await waitForSubscriberCount(1, on: broadcastingClient)
        firstTask.cancel()
        // Wait until cancellation has propagated all the way down and the first caller
        // unsubscribed from the shared waitNotification() broadcaster.
        try await waitForSubscriberCount(0, on: broadcastingClient)

        // Second, independent caller starts only after the first one has fully torn down.
        let secondTask = Task { () -> PolarSleepRecordingStatus in
            try await broadcastingApi.getSleepRecordingStatus(identifier: deviceId, timeoutMs: 10_000)
        }
        try await waitForSubscriberCount(1, on: broadcastingClient)

        // Device pushes the sleep_recording_state event — only the still-active second call
        // should receive it and resolve successfully.
        broadcastingClient.pushRestApiEvent(uncompressed: [sleepRecordingEvent(enabled: 1)])

        let status = try await secondTask.value
        XCTAssertEqual(status, .enabled)

        _ = try? await firstTask.value
    }

    func test_getSleep_whenFromDateAfterToDate_throwsInvalidArgument() async {

        let from = makeUtcDate(year: 2026, month: 7, day: 2)
        let to = makeUtcDate(year: 2026, month: 7, day: 1)

        do {
            _ = try await api.getSleep(identifier: deviceId, fromDate: from, toDate: to)
            XCTFail("Expected invalidArgument")
        } catch let error as PolarErrors {
            if case .invalidArgument = error {
                XCTAssertTrue(true)
            } else {
                XCTFail("Expected PolarErrors.invalidArgument, got \(error)")
            }
        } catch {
            XCTFail("Unexpected error type: \(error)")
        }
    }

    func test_getSleep_singleDay_returnsEmptyWhenNoValidSleepFilesFound() async throws {
        let day = makeUtcDate(year: 2026, month: 7, day: 1)
        mockClient.requestReturnValue = .failure(
            BlePsFtpException.responseError(errorCode: Protocol_PbPFtpError.noSuchFileOrDirectory.rawValue)
        )

        let result = try await api.getSleep(identifier: deviceId, fromDate: day, toDate: day)

        XCTAssertTrue(result.isEmpty)
        XCTAssertEqual(mockClient.requestCalls.count, 1)
    }

    func test_getSleep_multiDay_queriesEachDayAndReturnsEmptyWithoutDecodableData() async throws {
        let from = makeUtcDate(year: 2026, month: 7, day: 1)
        let to = makeUtcDate(year: 2026, month: 7, day: 3)
        mockClient.requestReturnValue = .failure(
            BlePsFtpException.responseError(errorCode: Protocol_PbPFtpError.noSuchFileOrDirectory.rawValue)
        )

        let result = try await api.getSleep(identifier: deviceId, fromDate: from, toDate: to)

        XCTAssertTrue(result.isEmpty)
        XCTAssertEqual(mockClient.requestCalls.count, 3)
    }

    func test_getSleepResults_whenFromDateAfterToDate_returnsEmptyWithoutReadingDevice() async throws {
        let from = makeUtcDate(year: 2026, month: 7, day: 2)
        let to = makeUtcDate(year: 2026, month: 7, day: 1)

        let outcomes = try await api.getSleepResults(identifier: deviceId, fromDate: from, toDate: to)

        XCTAssertTrue(outcomes.isEmpty)
        XCTAssertTrue(mockClient.requestCalls.isEmpty)
    }

    func test_getSleepResults_distinguishesMissingFileFromReadFailures() async throws {
        let calendar = Calendar.current
        let from = try XCTUnwrap(calendar.date(from: DateComponents(year: 2026, month: 7, day: 1, hour: 12)))
        let last = try XCTUnwrap(calendar.date(byAdding: .day, value: 3, to: from))
        let to = calendar.startOfDay(for: last)
        let missing = BlePsFtpException.responseError(errorCode: Protocol_PbPFtpError.noSuchFileOrDirectory.rawValue)
        let transferError = BlePsFtpException.responseError(errorCode: 500)
        let malformed = Data([0xFF, 0xFE, 0xFD])
        let responses: [Result<Data, Error>] = [
            .failure(missing),
            .failure(transferError), .failure(transferError), .failure(transferError),
            .success(malformed), .success(malformed), .success(malformed),
            .success(try PolarSleepUtilsTests.minimalValidSleepProtoData()), .success(malformed)
        ]
        mockClient.requestReturnValues = responses

        let outcomes = try await api.getSleepResults(identifier: deviceId, fromDate: from, toDate: to)

        XCTAssertEqual(outcomes.map(\.date), (0...3).compactMap { calendar.date(byAdding: .day, value: $0, to: from) })
        guard outcomes.count == 4 else { return XCTFail("Expected one outcome per date") }
        guard case .notFound = outcomes[0],
              case .failure(_, let transferCause) = outcomes[1],
              case .failure(_, let decodeCause) = outcomes[2],
              case .available(_, let sleep) = outcomes[3] else {
            return XCTFail("Unexpected sleep outcomes: \(outcomes)")
        }
        guard case let BlePsFtpException.responseError(code) = transferCause else {
            return XCTFail("Expected the original transfer error")
        }
        XCTAssertEqual(code, 500)
        XCTAssertFalse(decodeCause is BlePsFtpException)
        XCTAssertNotNil(sleep.sleepStartTime)
        XCTAssertNil(sleep.sleepSkinTemperatureResult)
        XCTAssertEqual(mockClient.requestCalls.count, responses.count)

        mockClient.requestReturnValues = responses
        let legacy = try await api.getSleep(identifier: deviceId, fromDate: from, toDate: to)
        XCTAssertEqual(legacy.count, 1)
    }

    func test_getSleepResults_wideRangeListsOnceAndSkipsMissingDayDirectories() async throws {
        let days = try sleepTestDays(count: 8)
        let listing = Protocol_PbPFtpDirectory.with {
            $0.entries = ["20260708/", "SPROF/", "20260702", "20260701/"].map { name in
                Protocol_PbPFtpEntry.with { $0.name = name; $0.size = 0 }
            }
        }
        mockClient.requestReturnValues = [
            .success(try listing.serializedData()),
            .success(try PolarSleepUtilsTests.minimalValidSleepProtoData()),
            .failure(missingSleepFile),
            .failure(missingSleepFile)
        ]

        let outcomes = try await api.getSleepResults(identifier: deviceId, fromDate: days[0],
                                                     toDate: Calendar.current.startOfDay(for: days[7]))

        XCTAssertEqual(outcomes.map(\.date), days)
        guard case .available = outcomes.first else { return XCTFail("Expected sleep for the first day") }
        XCTAssertTrue(outcomes.dropFirst().allSatisfy { if case .notFound = $0 { return true }; return false })
        XCTAssertEqual(try requestedSleepPaths(), [
            "/U/0/", "/U/0/20260701/SLEEP/SLEEPRES.BPB", "/U/0/20260701/NSTRESUL/NSTRCONT.BPB",
            "/U/0/20260708/SLEEP/SLEEPRES.BPB"
        ])
    }

    func test_getSleepResults_belowThresholdReadsFilesWithoutListing() async throws {
        let days = try sleepTestDays(count: 7)
        mockClient.requestReturnValue = .failure(missingSleepFile)

        let outcomes = try await api.getSleepResults(identifier: deviceId, fromDate: days[0], toDate: days[6])

        XCTAssertEqual(outcomes.map(\.date), days)
        XCTAssertEqual(try requestedSleepPaths(), (1...7).map { "/U/0/2026070\($0)/SLEEP/SLEEPRES.BPB" })
    }

    func test_getSleepResults_invalidDirectoryListingFallsBackToDirectReads() async throws {
        let days = try sleepTestDays(count: 8)
        mockClient.requestReturnValues = [
            .success(Data([0x00])),
            .success(try PolarSleepUtilsTests.minimalValidSleepProtoData())
        ] + Array(repeating: .failure(missingSleepFile), count: 8)

        let outcomes = try await api.getSleepResults(identifier: deviceId, fromDate: days[0], toDate: days[7])

        XCTAssertEqual(outcomes.map(\.date), days)
        guard case .available = outcomes.first else { return XCTFail("Expected sleep after falling back to direct reads") }
        XCTAssertEqual(try requestedSleepPaths(), [
            "/U/0/", "/U/0/20260701/SLEEP/SLEEPRES.BPB", "/U/0/20260701/NSTRESUL/NSTRCONT.BPB"
        ] + (2...8).map { "/U/0/2026070\($0)/SLEEP/SLEEPRES.BPB" })
    }

    func test_getSleepResults_directoryListingCancellationPropagatesWithoutReadingFiles() async throws {
        let days = try sleepTestDays(count: 8)
        mockClient.requestReturnValues = [.failure(CancellationError())]

        do {
            _ = try await api.getSleepResults(identifier: deviceId, fromDate: days[0], toDate: days[7])
            XCTFail("Expected cancellation to propagate")
        } catch is CancellationError {
            XCTAssertEqual(try requestedSleepPaths(), ["/U/0/"])
        }
    }

    func test_getSleepResults_propagatesCancellationWithoutRetryingOrReadingLaterDates() async throws {
        let from = makeUtcDate(year: 2026, month: 7, day: 1)
        let to = makeUtcDate(year: 2026, month: 7, day: 3)
        mockClient.requestReturnValues = [.failure(CancellationError())]

        do {
            _ = try await api.getSleepResults(identifier: deviceId, fromDate: from, toDate: to)
            XCTFail("Expected cancellation to propagate")
        } catch is CancellationError {
            XCTAssertEqual(mockClient.requestCalls.count, 1)
        }
    }

    // GIVEN a date's read fails once for a real (non-"no such file") reason, then succeeds
    // WHEN getSleep reads that date (nights were permanently lost after a degraded session,
    //      even though the device did have the file)
    // THEN getSleep must retry internally and include the night in its result, instead of
    //      permanently excluding it the first time a transient read failure is hit
    func test_getSleep_transientPerDateReadFailure_retriesAndIncludesTheNight() async throws {
        let day = makeUtcDate(year: 2026, month: 7, day: 1)
        mockClient.requestReturnValues.append(.failure(BlePsFtpException.responseError(errorCode: 500)))
        mockClient.requestReturnValues.append(.success(try PolarSleepUtilsTests.minimalValidSleepProtoData()))
        mockClient.requestReturnValues.append(
            .failure(BlePsFtpException.responseError(errorCode: Protocol_PbPFtpError.noSuchFileOrDirectory.rawValue))
        )

        let result = try await api.getSleep(identifier: deviceId, fromDate: day, toDate: day)

        XCTAssertEqual(result.count, 1, "Expected the retried read to succeed and be included")
        XCTAssertEqual(mockClient.requestCalls.count, 3, "Expected: failing sleep GET, retried sleep GET, then skin-temp GET")
    }

    // MARK: - getSleepData (deprecated alias)
    func test_getSleepData_deprecatedAlias_behavesLikeGetSleep() async throws {
        let day = makeUtcDate(year: 2026, month: 7, day: 6)
        mockClient.requestReturnValue = .failure(
            BlePsFtpException.responseError(errorCode: Protocol_PbPFtpError.noSuchFileOrDirectory.rawValue)
        )

        let result = try await api.getSleepData(identifier: deviceId, fromDate: day, toDate: day)

        XCTAssertTrue(result.isEmpty)
        XCTAssertEqual(mockClient.requestCalls.count, 1)
    }

    // MARK: - Helpers
    private var missingSleepFile: BlePsFtpException {
        .responseError(errorCode: Protocol_PbPFtpError.noSuchFileOrDirectory.rawValue)
    }

    private func sleepTestDays(count: Int) throws -> [Date] {
        let calendar = Calendar.current
        let from = try XCTUnwrap(calendar.date(from: DateComponents(year: 2026, month: 7, day: 1, hour: 12)))
        return try (0..<count).map { try XCTUnwrap(calendar.date(byAdding: .day, value: $0, to: from)) }
    }

    private func requestedSleepPaths() throws -> [String] {
        try mockClient.requestCalls.map {
            let operation = try Protocol_PbPFtpOperation(serializedBytes: $0)
            XCTAssertEqual(operation.command, .get)
            return operation.path
        }
    }

    private var restApiNotificationId: Int {
        Protocol_PbPFtpDevToHostNotification.restApiEvent.rawValue
    }

    private func sleepRecordingEvent(enabled: Int) -> Data {
        Data("{\"sleep_recording_state\":{\"enabled\":\(enabled)}}".utf8)
    }

    private func sleepRecordingEventMissingEnabled() -> Data {
        Data("{\"sleep_recording_state\":{}}".utf8)
    }

    private func makeUtcDate(year: Int, month: Int, day: Int) -> Date {
        var comps = DateComponents()
        comps.year = year
        comps.month = month
        comps.day = day
        comps.hour = 0
        comps.minute = 0
        comps.second = 0
        comps.timeZone = TimeZone(secondsFromGMT: 0)
        return Calendar(identifier: .gregorian).date(from: comps)!
    }

    private func readAll(from stream: InputStream) -> Data {
        stream.open()
        defer { stream.close() }
        var data = Data()
        var buffer = [UInt8](repeating: 0, count: 256)
        while stream.hasBytesAvailable {
            let read = stream.read(&buffer, maxLength: buffer.count)
            if read <= 0 { break }
            data.append(buffer, count: read)
        }
        return data
    }
}

private final class HangingSleepNotificationClient: MockBlePsFtpClient, @unchecked Sendable {
    override func waitNotification() -> AsyncThrowingStream<PsFtpNotification, Error> {
        AsyncThrowingStream { _ in }
    }
}

private final class FailingSleepNotificationClient: MockBlePsFtpClient, @unchecked Sendable {
    let waitNotificationError: Error

    init(gattServiceTransmitter: BleAttributeTransportProtocol, waitNotificationError: Error) {
        self.waitNotificationError = waitNotificationError
        super.init(gattServiceTransmitter: gattServiceTransmitter)
    }

    override func waitNotification() -> AsyncThrowingStream<PsFtpNotification, Error> {
        AsyncThrowingStream { continuation in
            continuation.finish(throwing: waitNotificationError)
        }
    }
}

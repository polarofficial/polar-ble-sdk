// Copyright © 2026 Polar Electro Oy. All rights reserved.

import XCTest

@testable import PolarBleSdk

final class PolarBleApiImplAlarmTests: XCTestCase {

    private let deviceId = "ABCDEF01"
    private let servicesWithAlarm = Data("{\"services\":{\"alarm\":\"/REST/ALARM.API\",\"sleep\":\"/REST/SLEEP.API\"}}".utf8)
    private let servicesWithoutAlarm = Data("{\"services\":{\"sleep\":\"/REST/SLEEP.API\"}}".utf8)
    private var mockClient: AlarmTestClient!
    private var mockSession: MockBleDeviceSession!
    private var api: PolarBleApiImplWithMockSession!

    override func setUpWithError() throws {
        BlePolarDeviceCapabilitiesUtility.resetAndInitializeForTesting(
            deviceFileSystemTypes: ["h10": .h10FileSystem],
            defaultFileSystemType: .polarFileSystemV2,
            defaultRecordingSupported: false
        )
        mockClient = AlarmTestClient(gattServiceTransmitter: MockPolarGattServiceTransmitter())
        mockClient.requestReturnValue = .success(servicesWithAlarm)
        mockSession = MockBleDeviceSession(mockFtpClient: mockClient)
        api = PolarBleApiImplWithMockSession(mockDeviceSession: mockSession)
    }

    override func tearDownWithError() throws {
        api = nil
        mockSession = nil
        mockClient = nil
    }

    private var restApiNotificationId: Int {
        Protocol_PbPFtpDevToHostNotification.restApiEvent.rawValue
    }

    private func alarmsEvent(ids: String = "[0]", times: String = "[\"7:00\"]") -> Data {
        let count = ids == "[]" ? 0 : ids.split(separator: ",").count
        let on = "[" + Array(repeating: "1", count: count).joined(separator: ",") + "]"
        let repeats = "[" + Array(repeating: "[-2]", count: count).joined(separator: ",") + "]"
        return Data("{\"alarms_changed\":{\"ids\":\(ids),\"on\":\(on),\"times\":\(times),\"repeats\":\(repeats)}}".utf8)
    }

    private func writtenPaths() throws -> [String] {
        try mockClient.recordedWrites.map { try Protocol_PbPFtpOperation(serializedBytes: $0.header as Data).path }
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

    private func rejectedWrite(errorCode: Int) -> AsyncThrowingStream<UInt, Error> {
        AsyncThrowingStream { $0.finish(throwing: BlePsFtpException.responseError(errorCode: errorCode)) }
    }

    private func makeHangingApi() -> (HangingAlarmNotificationClient, PolarBleApiImplWithMockSession) {
        let client = HangingAlarmNotificationClient(gattServiceTransmitter: MockPolarGattServiceTransmitter())
        client.requestReturnValue = .success(servicesWithAlarm)
        return (client, PolarBleApiImplWithMockSession(mockDeviceSession: MockBleDeviceSession(mockFtpClient: client)))
    }

    private func waitUntil(_ condition: () -> Bool) async {
        for _ in 0..<200 where !condition() {
            try? await Task.sleep(nanoseconds: 10_000_000)
        }
    }

    private let config = PolarAlarmConfig(enabled: true, hour: 7, minute: 30, repeatMode: .daily)

    // MARK: - getAlarms and observeAlarms

    func test_getAlarms_returnsAlarmsOfFirstEvent() async throws {
        mockClient.receiveNotificationCalls = [(restApiNotificationId, [alarmsEvent()], false)]

        let alarms = try await api.getAlarms(identifier: deviceId, timeoutMs: 2_000)

        XCTAssertEqual(alarms, [PolarAlarm(id: 0, enabled: true, hour: 7, minute: 0, repeatMode: .daily)])
    }

    func test_getAlarms_unsubscribesBeforeSubscribing() async throws {
        mockClient.receiveNotificationCalls = [(restApiNotificationId, [alarmsEvent()], false)]

        _ = try await api.getAlarms(identifier: deviceId, timeoutMs: 2_000)

        XCTAssertEqual(Array(try writtenPaths().prefix(2)), [PolarAlarmUtils.unsubscribePath, PolarAlarmUtils.subscribePath])
        XCTAssertEqual(readAll(from: mockClient.recordedWrites[1].data), Data("{}".utf8))
    }

    func test_getAlarms_checksServiceApiForAlarmService() async throws {
        mockClient.receiveNotificationCalls = [(restApiNotificationId, [alarmsEvent()], false)]

        _ = try await api.getAlarms(identifier: deviceId, timeoutMs: 2_000)

        let operation = try Protocol_PbPFtpOperation(serializedBytes: mockClient.requestCalls[0])
        XCTAssertEqual(operation.command, .get)
        XCTAssertEqual(operation.path, "/REST/SERVICE.API")
    }

    func test_getAlarms_whenDeviceHasNoAlarmService_throwsOperationNotSupported() async {
        mockClient.requestReturnValue = .success(servicesWithoutAlarm)

        do {
            _ = try await api.getAlarms(identifier: deviceId, timeoutMs: 2_000)
            XCTFail("Expected error")
        } catch {
            guard case PolarErrors.operationNotSupported = error else { return XCTFail("Unexpected error \(error)") }
        }
        XCTAssertTrue(mockClient.recordedWrites.isEmpty)
    }

    func test_getAlarms_whenNoEventArrives_throwsTimeout() async {
        let (_, hangingApi) = makeHangingApi()

        do {
            _ = try await hangingApi.getAlarms(identifier: deviceId, timeoutMs: 0)
            XCTFail("Expected timeout")
        } catch {
            guard case PolarErrors.timeout = error else { return XCTFail("Unexpected error \(error)") }
        }
    }

    func test_getAlarms_withDefaultTimeout_returnsAlarms() async throws {
        mockClient.receiveNotificationCalls = [(restApiNotificationId, [alarmsEvent(ids: "[]", times: "[]")], false)]

        let alarms = try await api.getAlarms(identifier: deviceId)

        XCTAssertEqual(alarms, [])
    }

    func test_observeAlarms_whenUnsubscribeRejected_stillSubscribes() async throws {
        mockClient.writeReturnValues = [rejectedWrite(errorCode: Protocol_PbPFtpError.invalidCommand.rawValue)]
        mockClient.receiveNotificationCalls = [(restApiNotificationId, [alarmsEvent()], false)]

        var values = [[PolarAlarm]]()
        for try await alarms in api.observeAlarms(identifier: deviceId) { values.append(alarms) }

        XCTAssertEqual(values.count, 1)
        XCTAssertEqual(Array(try writtenPaths().prefix(2)), [PolarAlarmUtils.unsubscribePath, PolarAlarmUtils.subscribePath])
    }

    func test_observeAlarms_whenUnsubscribeFailsWithOtherError_stillSubscribes() async throws {
        mockClient.writeReturnValues = [AsyncThrowingStream { $0.finish(throwing: PolarErrors.deviceError(description: "failed")) }]
        mockClient.receiveNotificationCalls = [(restApiNotificationId, [alarmsEvent()], false)]

        var values = [[PolarAlarm]]()
        for try await alarms in api.observeAlarms(identifier: deviceId) { values.append(alarms) }

        XCTAssertEqual(values.count, 1)
        XCTAssertEqual(Array(try writtenPaths().prefix(2)), [PolarAlarmUtils.unsubscribePath, PolarAlarmUtils.subscribePath])
    }

    func test_getAlarms_whenSessionCloses_throwsDeviceNotConnected() async throws {
        let (client, hangingApi) = makeHangingApi()
        let session = hangingApi.mockDeviceSession
        let closer = Task {
            await waitUntil { client.recordedWrites.count == 2 }
            hangingApi.sessionStates.send((session: session, state: .sessionClosed))
        }

        do {
            _ = try await hangingApi.getAlarms(identifier: deviceId, timeoutMs: 10_000)
            XCTFail("Expected error")
        } catch {
            guard case PolarErrors.deviceNotConnected = error else { return XCTFail("Unexpected error \(error)") }
        }
        closer.cancel()
    }

    func test_observeAlarms_whenOtherSessionCloses_keepsObserving() async throws {
        let (client, hangingApi) = makeHangingApi()
        let other = MockBleDeviceSession(mockFtpClient: client)
        let observer = Task { for try await _ in hangingApi.observeAlarms(identifier: deviceId) {} }
        defer { observer.cancel() }
        await waitUntil { client.recordedWrites.count == 2 }

        hangingApi.sessionStates.send((session: other, state: .sessionClosed))
        try await Task.sleep(nanoseconds: 100_000_000)

        XCTAssertEqual(client.recordedWrites.count, 2)
    }

    func test_observeAlarms_whenLastObserverStops_unsubscribes() async throws {
        let (client, hangingApi) = makeHangingApi()
        let observer = Task { for try await _ in hangingApi.observeAlarms(identifier: deviceId) {} }
        await waitUntil { hangingApi.alarmObservers.hasObservers(deviceId) }
        guard hangingApi.alarmObservers.hasObservers(deviceId) else {
            observer.cancel()
            return XCTFail("Observer did not finish subscribing")
        }

        observer.cancel()
        await waitUntil { client.recordedWrites.count == 3 }

        let paths = try client.recordedWrites.map { try Protocol_PbPFtpOperation(serializedBytes: $0.header as Data).path }
        XCTAssertEqual(paths, [PolarAlarmUtils.unsubscribePath, PolarAlarmUtils.subscribePath, PolarAlarmUtils.unsubscribePath])
    }

    func test_failOnDisconnect_whenCancelled_throwsCancellationError() async {
        let disconnects = AsyncStream<Void> { _ in }
        let task = Task { try await api.failOnDisconnect(disconnects) }
        task.cancel()

        do {
            try await task.value
            XCTFail("Expected cancellation")
        } catch is CancellationError {
        } catch {
            XCTFail("Unexpected error \(error)")
        }
    }

    func test_observeAlarms_whenOtherObserverRemains_doesNotUnsubscribe() async throws {
        let (client, hangingApi) = makeHangingApi()
        let first = Task { for try await _ in hangingApi.observeAlarms(identifier: deviceId) {} }
        await waitUntil { client.recordedWrites.count == 2 }
        let second = Task { for try await _ in hangingApi.observeAlarms(identifier: deviceId) {} }
        await waitUntil { client.recordedWrites.count == 4 }

        first.cancel()
        try await Task.sleep(nanoseconds: 100_000_000)
        XCTAssertEqual(client.recordedWrites.count, 4)

        second.cancel()
        await waitUntil { client.recordedWrites.count == 5 }
        XCTAssertEqual(client.recordedWrites.count, 5)
    }

    func test_alarmSupportCache_doesNotRetainSession() {
        let cache = PolarAlarmSupportCache()
        weak var weakSession: MockBleDeviceSession?
        do {
            let session = MockBleDeviceSession(mockFtpClient: mockClient)
            cache.markChecked(deviceId, session: session)
            XCTAssertTrue(cache.isChecked(deviceId, session: session))
            weakSession = session
        }

        XCTAssertNil(weakSession)
        XCTAssertFalse(cache.isChecked(deviceId, session: mockSession))
    }

    func test_alarmMethods_withoutImplementation_throwOperationNotSupported() async {
        let empty = EmptyAlarmApi()
        let config = self.config

        await assertNotSupported { _ = try await empty.getAlarms(identifier: "id") }
        await assertNotSupported { _ = try await empty.getAlarms(identifier: "id", timeoutMs: 1) }
        await assertNotSupported { try await empty.addAlarm(identifier: "id", alarm: config) }
        await assertNotSupported { try await empty.editAlarm(identifier: "id", id: 1, alarm: config) }
        await assertNotSupported { try await empty.removeAlarm(identifier: "id", id: 1) }
        await assertNotSupported { for try await _ in empty.observeAlarms(identifier: "id") {} }
    }

    private func assertNotSupported(_ body: () async throws -> Void) async {
        do {
            try await body()
            XCTFail("Expected error")
        } catch {
            guard case PolarErrors.operationNotSupported = error else { return XCTFail("Unexpected error \(error)") }
        }
    }

    func test_observeAlarms_skipsRepeatedSameList() async throws {
        mockClient.receiveNotificationCalls = [
            (restApiNotificationId, [alarmsEvent()], false),
            (restApiNotificationId, [alarmsEvent()], false),
            (restApiNotificationId, [alarmsEvent(ids: "[0,1]", times: "[\"7:00\",\"8:00\"]")], false)
        ]

        var values = [[PolarAlarm]]()
        for try await alarms in api.observeAlarms(identifier: deviceId) { values.append(alarms) }

        XCTAssertEqual(values.map { $0.count }, [1, 2])
    }

    func test_observeAlarms_ignoresInvalidEvent() async throws {
        mockClient.receiveNotificationCalls = [
            (restApiNotificationId, [Data("{\"alarms_changed\":{\"ids\":[0]}}".utf8)], false),
            (restApiNotificationId, [alarmsEvent()], false)
        ]

        var values = [[PolarAlarm]]()
        for try await alarms in api.observeAlarms(identifier: deviceId) { values.append(alarms) }

        XCTAssertEqual(values.count, 1)
    }

    func test_observeAlarms_whenAlarmServiceMissing_failsWithOperationNotSupported() async {
        mockClient.requestReturnValue = .success(servicesWithoutAlarm)

        do {
            for try await _ in api.observeAlarms(identifier: deviceId) {}
            XCTFail("Expected error")
        } catch {
            guard case PolarErrors.operationNotSupported = error else { return XCTFail("Unexpected error \(error)") }
        }
    }

    func test_observeAlarms_checksSupportOncePerSession() async throws {
        mockClient.receiveNotificationCalls = [(restApiNotificationId, [alarmsEvent()], false)]

        for try await _ in api.observeAlarms(identifier: deviceId) {}
        for try await _ in api.observeAlarms(identifier: deviceId) {}

        XCTAssertEqual(mockClient.requestCalls.count, 1)
    }

    // MARK: - Mutations

    func test_addAlarm_sendsPostWithEmptyBody() async throws {
        try await api.addAlarm(identifier: deviceId, alarm: config)

        XCTAssertEqual(try writtenPaths(), ["/REST/ALARM.API?cmd=post&endpoint=add_alarm&params=[on=1,time=7:30,repeat=[-2]]"])
        XCTAssertEqual(readAll(from: mockClient.recordedWrites[0].data), Data("{}".utf8))
    }

    func test_editAlarm_sendsPostWithId() async throws {
        try await api.editAlarm(identifier: deviceId, id: 4, alarm: config)

        XCTAssertEqual(try writtenPaths(), ["/REST/ALARM.API?cmd=post&endpoint=edit_alarm&params=[id=4,on=1,time=7:30,repeat=[-2]]"])
    }

    func test_removeAlarm_sendsPostWithId() async throws {
        try await api.removeAlarm(identifier: deviceId, id: 4)

        XCTAssertEqual(try writtenPaths(), ["/REST/ALARM.API?cmd=post&endpoint=remove_alarm&params=[id=4]"])
    }

    func test_addAlarm_whenDeviceHasNoAlarmService_throwsOperationNotSupported() async {
        mockClient.requestReturnValue = .success(servicesWithoutAlarm)

        do {
            try await api.addAlarm(identifier: deviceId, alarm: config)
            XCTFail("Expected error")
        } catch {
            guard case PolarErrors.operationNotSupported = error else { return XCTFail("Unexpected error \(error)") }
        }
        XCTAssertTrue(mockClient.recordedWrites.isEmpty)
    }

    func test_addAlarm_whenDeviceRejectsParameter_throwsInvalidArgument() async {
        mockClient.writeReturnValue = rejectedWrite(errorCode: Protocol_PbPFtpError.invalidParameter.rawValue)

        do {
            try await api.addAlarm(identifier: deviceId, alarm: config)
            XCTFail("Expected error")
        } catch {
            guard case PolarErrors.invalidArgument = error else { return XCTFail("Unexpected error \(error)") }
        }
    }

    func test_addAlarm_whenDeviceFailsOtherwise_propagatesError() async {
        mockClient.writeReturnValue = rejectedWrite(errorCode: Protocol_PbPFtpError.operationNotPermitted.rawValue)

        do {
            try await api.addAlarm(identifier: deviceId, alarm: config)
            XCTFail("Expected error")
        } catch BlePsFtpException.responseError(let errorCode) {
            XCTAssertEqual(errorCode, Protocol_PbPFtpError.operationNotPermitted.rawValue)
        } catch {
            XCTFail("Unexpected error \(error)")
        }
    }

    func test_editAlarm_withInvalidId_throwsInvalidArgumentWithoutWriting() async {
        do {
            try await api.editAlarm(identifier: deviceId, id: 100, alarm: config)
            XCTFail("Expected error")
        } catch {
            guard case PolarErrors.invalidArgument = error else { return XCTFail("Unexpected error \(error)") }
        }
        XCTAssertTrue(mockClient.recordedWrites.isEmpty)
    }

    func test_removeAlarm_withInvalidId_throwsInvalidArgumentWithoutWriting() async {
        do {
            try await api.removeAlarm(identifier: deviceId, id: -1)
            XCTFail("Expected error")
        } catch {
            guard case PolarErrors.invalidArgument = error else { return XCTFail("Unexpected error \(error)") }
        }
        XCTAssertTrue(mockClient.recordedWrites.isEmpty)
    }
}

private class AlarmTestClient: MockBlePsFtpClient, @unchecked Sendable {
    private let writeLock = NSLock()

    var recordedWrites: [(header: NSData, data: InputStream)] {
        writeLock.lock()
        defer { writeLock.unlock() }
        return writeCalls
    }

    override func write(_ header: NSData, data: InputStream) -> AsyncThrowingStream<UInt, Error> {
        writeLock.lock()
        defer { writeLock.unlock() }
        return super.write(header, data: data)
    }
}

private final class HangingAlarmNotificationClient: AlarmTestClient, @unchecked Sendable {
    override func waitNotification() -> AsyncThrowingStream<PsFtpNotification, Error> {
        AsyncThrowingStream { _ in }
    }
}

private struct EmptyAlarmApi: PolarAlarmApi {}

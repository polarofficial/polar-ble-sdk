// Copyright © 2026 Polar. All rights reserved.

import Foundation
import XCTest

@testable import PolarBleSdk

final class PolarBleApiImplFirmwareUpdateDisconnectTests: XCTestCase {

    private let deviceId = "ABCDEF01"
    private let sysUpdate = "/SYSUPDAT.IMG"
    private let firmwareBytes = Data(repeating: 0xAB, count: 100)
    private var mockClient: MockBlePsFtpClient!
    private var mockSession: MockH10BleDeviceSession!
    private var api: PolarBleApiImplWithMockH10Session!

    override func setUpWithError() throws {
        BlePolarDeviceCapabilitiesUtility.resetAndInitializeForTesting(
            deviceFileSystemTypes: ["360": .polarFileSystemV2, "h10": .h10FileSystem]
        )
        mockClient = MockBlePsFtpClient(gattServiceTransmitter: MockPolarGattServiceTransmitter())
        mockClient.queryReturnValue = .success(Data())
        mockSession = MockH10BleDeviceSession(mockFtpClient: mockClient)
        mockSession.state = .sessionClosed
        api = PolarBleApiImplWithMockH10Session(mockDeviceSession: mockSession)
    }

    override func tearDownWithError() throws {
        api = nil
        mockSession = nil
        mockClient = nil
    }

    // MARK: - Factory reset

    func test_factoryResetForFirmwareUpdate_toleratesOperationCanceled() async throws {
        mockClient.sendNotificationError = BlePsFtpException.operationCanceled
        try await api.doFactoryResetForFirmwareUpdate(deviceId)
        XCTAssertEqual(mockClient.sendNotificationCalls.count, 1)
    }

    // The cancel can be raised before the session state leaves .sessionOpen.
    func test_factoryResetForFirmwareUpdate_operationCanceledBeforeStateChange_tolerated() async throws {
        mockSession.state = .sessionOpen
        mockClient.sendNotificationError = BlePsFtpException.operationCanceled
        mockSession.parkAfterStateReads = 3
        try await api.doFactoryResetForFirmwareUpdate(deviceId)
    }

    // The pre-send expected-disconnect marker alone is not evidence that the device disconnected.
    func test_factoryResetForFirmwareUpdate_operationCanceledWhileStillConnected_fails() async {
        mockSession.state = .sessionOpen
        mockClient.sendNotificationError = BlePsFtpException.operationCanceled
        do {
            try await api.doFactoryResetForFirmwareUpdate(deviceId)
            XCTFail("Expected error")
        } catch BlePsFtpException.operationCanceled {
        } catch {
            XCTFail("Unexpected error \(error)")
        }
    }

    func test_waitForSessionDisconnected_taskCancelled_throwsPromptly() async {
        mockSession.state = .sessionOpen
        let session = mockSession!
        let start = Date()
        let task = Task { try await PolarBleApiImpl.waitForSessionDisconnected(session, timeoutSeconds: 10) }
        task.cancel()
        do {
            _ = try await task.value
            XCTFail("Expected CancellationError")
        } catch is CancellationError {
            XCTAssertLessThan(Date().timeIntervalSince(start), 2)
        } catch {
            XCTFail("Unexpected error \(error)")
        }
    }

    // MARK: - Start sync after reconnect

    func test_reconnectAndStartSync_retriesWhenConnectionLost() async throws {
        mockSession.state = .sessionOpen
        mockClient.queryReturnValues = [.failure(PolarBleSdk.BleGattException.gattDisconnected), .success(Data())]
        try await api.reconnectAndStartSyncWithRetry(identifier: deviceId, waitForDeviceDownSeconds: 0)
        XCTAssertEqual(mockClient.queryCalls.count, 2)
        XCTAssertEqual(mockClient.sendNotificationCalls.count, 2)
    }

    func test_reconnectAndStartSync_givesUpAfterMaxAttempts() async {
        mockSession.state = .sessionOpen
        mockClient.queryReturnValue = .failure(PolarBleSdk.BleGattException.gattDisconnected)
        do {
            try await api.reconnectAndStartSyncWithRetry(identifier: deviceId, maxAttempts: 2, waitForDeviceDownSeconds: 0)
            XCTFail("Expected error")
        } catch PolarBleSdk.BleGattException.gattDisconnected {
            XCTAssertEqual(mockClient.queryCalls.count, 2)
        } catch {
            XCTFail("Unexpected error \(error)")
        }
    }

    func test_factoryResetForFirmwareUpdate_toleratesGattDisconnected() async throws {
        mockClient.sendNotificationError = PolarBleSdk.BleGattException.gattDisconnected
        try await api.doFactoryResetForFirmwareUpdate(deviceId)
        XCTAssertEqual(mockClient.sendNotificationCalls.count, 1)
    }

    func test_factoryResetForFirmwareUpdate_propagatesOtherGattErrors() async {
        mockClient.sendNotificationError = PolarBleSdk.BleGattException.gattCharacteristicNotFound
        do {
            try await api.doFactoryResetForFirmwareUpdate(deviceId)
            XCTFail("Expected error")
        } catch {}
    }

    func test_factoryResetForFirmwareUpdate_propagatesOtherPsFtpErrors() async {
        mockClient.sendNotificationError = BlePsFtpException.operationTimeout
        do {
            try await api.doFactoryResetForFirmwareUpdate(deviceId)
            XCTFail("Expected error")
        } catch BlePsFtpException.operationTimeout {
        } catch {
            XCTFail("Unexpected error \(error)")
        }
    }

    // MARK: - tryAgain (SAGRFC60: restart after 1 s until the device returns another code)

    private let tryAgain = BlePsFtpException.responseError(errorCode: Int(Protocol_PbPFtpError.tryAgain.rawValue))

    func test_retryOnTryAgain_keepsRetryingUntilSuccess() async throws {
        var calls = 0
        let result = try await PolarBleApiImpl.retryOnTryAgain(description: "test", delayNanos: 1_000_000) { () -> Int in
            calls += 1
            if calls <= 7 { throw tryAgain }
            return calls
        }
        XCTAssertEqual(result, 8)
    }

    func test_retryOnTryAgain_otherErrorIsNotRetried() async {
        var calls = 0
        do {
            _ = try await PolarBleApiImpl.retryOnTryAgain(description: "test", delayNanos: 1_000_000) { () -> Int in
                calls += 1
                throw BlePsFtpException.operationTimeout
            }
            XCTFail("Expected error")
        } catch BlePsFtpException.operationTimeout {
            XCTAssertEqual(calls, 1)
        } catch {
            XCTFail("Unexpected error \(error)")
        }
    }

    func test_writeFirmware_prepareTryAgain_retriedUntilSuccess() async throws {
        mockClient.queryReturnValues = [.failure(tryAgain), .failure(tryAgain), .success(Data())]
        mockClient.writeReturnValue = AsyncThrowingStream { $0.yield(100); $0.finish() }
        let written = try await collect(sysUpdate)
        XCTAssertEqual(mockClient.queryCalls.count, 3)
        XCTAssertEqual(written.last, 100)
    }

    func test_writeFirmware_tryAgainAtStart_restartsWrite() async throws {
        mockClient.writeReturnValues = [
            stream(yielding: [], finishingWith: tryAgain),
            AsyncThrowingStream { $0.yield(100); $0.finish() }
        ]
        let written = try await collect(sysUpdate)
        XCTAssertEqual(mockClient.writeCalls.count, 2)
        XCTAssertEqual(written.last, 100)
    }

    func test_writeFirmware_tryAgainAfterPartialProgress_restartsWriteFromBeginning() async throws {
        mockClient.writeReturnValues = [
            stream(yielding: [40], finishingWith: tryAgain),
            stream(yielding: [60], finishingWith: tryAgain),
            AsyncThrowingStream { $0.yield(100); $0.finish() }
        ]
        let written = try await collect(sysUpdate)
        XCTAssertEqual(mockClient.writeCalls.count, 3)
        XCTAssertEqual(written, [40, 60, 100])
    }

    func test_writeFirmware_otherErrorAfterPartialProgress_notRetried() async {
        mockClient.writeReturnValue = stream(yielding: [40], finishingWith: BlePsFtpException.operationTimeout)
        do {
            _ = try await collect(sysUpdate)
            XCTFail("Expected error")
        } catch {
            XCTAssertEqual(mockClient.writeCalls.count, 1)
        }
    }

    // MARK: - SYSUPDAT.IMG write

    func test_writeSysUpdate_operationCanceledAfterFullWrite_succeeds() async throws {
        mockClient.writeReturnValue = stream(yielding: [100], finishingWith: BlePsFtpException.operationCanceled)
        let written = try await collect(sysUpdate)
        XCTAssertEqual(written, [100])
    }

    func test_writeSysUpdate_disconnectAfterFullWriteWhileSessionParked_succeeds() async throws {
        mockSession.state = .sessionOpenPark
        mockClient.writeReturnValue = stream(yielding: [100], finishingWith: PolarBleSdk.BleGattException.gattDisconnected)
        let written = try await collect(sysUpdate)
        XCTAssertEqual(written.last, 100)
    }

    // The error can arrive before the session state is updated.
    func test_writeSysUpdate_sessionStateUpdatedShortlyAfterError_succeeds() async throws {
        mockSession.state = .sessionOpen
        mockClient.writeReturnValue = stream(yielding: [100], finishingWith: PolarBleSdk.BleGattException.gattDisconnected)
        mockSession.parkAfterStateReads = 3
        let written = try await collect(sysUpdate)
        XCTAssertEqual(written.last, 100)
    }

    func test_writeSysUpdate_gattDisconnectedAfterFullWrite_succeeds() async throws {
        mockClient.writeReturnValue = stream(yielding: [100], finishingWith: PolarBleSdk.BleGattException.gattDisconnected)
        let written = try await collect(sysUpdate)
        XCTAssertEqual(written, [100])
    }

    func test_writeSysUpdate_operationCanceledAfterFullWriteWhileConnected_fails() async {
        mockSession.state = .sessionOpen
        mockClient.writeReturnValue = stream(yielding: [100], finishingWith: BlePsFtpException.operationCanceled)
        do {
            _ = try await collect(sysUpdate)
            XCTFail("Expected error")
        } catch {}
    }

    func test_writeSysUpdate_operationCanceledBeforeFullWrite_fails() async {
        mockClient.writeReturnValue = stream(yielding: [50], finishingWith: BlePsFtpException.operationCanceled)
        do {
            _ = try await collect(sysUpdate)
            XCTFail("Expected error")
        } catch {}
    }

    func test_writeSysUpdate_otherErrorAfterFullWrite_fails() async {
        mockClient.writeReturnValue = stream(yielding: [100], finishingWith: BlePsFtpException.operationTimeout)
        do {
            _ = try await collect(sysUpdate)
            XCTFail("Expected error")
        } catch {}
    }

    func test_writeOtherFile_operationCanceledAfterFullWrite_fails() async {
        mockClient.writeReturnValue = stream(yielding: [100], finishingWith: BlePsFtpException.operationCanceled)
        do {
            _ = try await collect("/OTHER.BIN")
            XCTFail("Expected error")
        } catch {}
    }

    func test_writeSysUpdate_nonH10DeviceDisconnectedAfterFullWrite_fails() async {
        let otherSession = MockBleDeviceSession(mockFtpClient: mockClient)
        let otherApi = PolarBleApiImplWithMockSession(mockDeviceSession: otherSession)
        mockClient.writeReturnValue = stream(yielding: [100], finishingWith: BlePsFtpException.operationCanceled)
        do {
            for try await _ in otherApi.writeFirmwareToDeviceAsync(identifier: deviceId, firmwareFilePath: sysUpdate, firmwareBytes: firmwareBytes) {}
            XCTFail("Expected error")
        } catch {}
    }

    // MARK: - Helpers

    private func collect(_ path: String) async throws -> [UInt] {
        var result: [UInt] = []
        for try await n in api.writeFirmwareToDeviceAsync(identifier: deviceId, firmwareFilePath: path, firmwareBytes: firmwareBytes) {
            result.append(n)
        }
        return result
    }

    private func stream(yielding values: [UInt], finishingWith error: Error) -> AsyncThrowingStream<UInt, Error> {
        AsyncThrowingStream { continuation in
            values.forEach { continuation.yield($0) }
            continuation.finish(throwing: error)
        }
    }
}

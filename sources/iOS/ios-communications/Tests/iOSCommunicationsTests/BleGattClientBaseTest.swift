//  Copyright © 2021 Polar. All rights reserved.

import XCTest
@testable import iOSCommunications
import CoreBluetooth
import Combine

class BleGattClientBaseTest: XCTestCase {

    var mockGattServiceTransmitterImpl: MockPolarGattServiceTransmitter!
    var bleGattClientBase: BleGattClientBase!
    static let SOME_BLE_SERVICE_UUID = CBUUID(string: "1234")

    override func setUpWithError() throws {
        mockGattServiceTransmitterImpl = MockPolarGattServiceTransmitter()
        bleGattClientBase = BleGattClientBase(
            serviceUuid: BleGattClientBaseTest.SOME_BLE_SERVICE_UUID,
            gattServiceTransmitter: mockGattServiceTransmitterImpl
        )
    }

    override func tearDownWithError() throws {
        mockGattServiceTransmitterImpl = nil
        bleGattClientBase = nil
    }

    func testInvalidateConnectionScopeKeepsClientStateByDefault() {
        // Arrange
        bleGattClientBase.setServiceDiscovered(true)

        // Act
        bleGattClientBase.invalidateConnectionScope()

        // Assert: only disconnected() tears down the client state
        XCTAssertTrue(bleGattClientBase.isServiceDiscovered())
    }

    // MARK: - Helper

    func testQueuedEnableDisableEnableWaitForTheirOwnCallbacks() {
        let transport = DelayedNotificationTransport()
        let client = BleGattClientBase(serviceUuid: Self.SOME_BLE_SERVICE_UUID, gattServiceTransmitter: transport)
        let characteristic = CBUUID(string: "2a37")
        var completions: [String] = []
        let first = client.enableCharacteristicNotification(chr: characteristic)
            .sink(receiveCompletion: { _ in completions.append("first") }, receiveValue: { _ in })
        let disable = client.disableCharacteristicNotification(chr: characteristic)
            .sink(receiveCompletion: { _ in completions.append("disable") }, receiveValue: { _ in })
        let second = client.enableCharacteristicNotification(chr: characteristic)
            .sink(receiveCompletion: { _ in completions.append("second") }, receiveValue: { _ in })

        XCTAssertEqual(transport.setCharacteristicsNotifyCache.map(\.notify), [true, false, true])
        XCTAssertTrue(completions.isEmpty)
        client.notifyDescriptorWritten(characteristic, enabled: true, err: 0)
        XCTAssertEqual(completions, ["first"])
        client.notifyDescriptorWritten(characteristic, enabled: false, err: 0)
        XCTAssertEqual(completions, ["first", "disable"])
        XCTAssertTrue(client.containsNotifyCharacteristic(characteristic))
        client.notifyDescriptorWritten(characteristic, enabled: true, err: 0)
        XCTAssertEqual(completions, ["first", "disable", "second"])
        XCTAssertTrue(client.isCharacteristicNotificationEnabled(characteristic))
        withExtendedLifetime((first, disable, second)) {}
    }

    func testCancelledWriteCallbackDoesNotCompleteLaterWrite() {
        let transport = DelayedNotificationTransport()
        let client = BleGattClientBase(serviceUuid: Self.SOME_BLE_SERVICE_UUID, gattServiceTransmitter: transport)
        let characteristic = CBUUID(string: "2a37")
        var secondCompleted = false
        let first = client.enableCharacteristicNotification(chr: characteristic)
            .sink(receiveCompletion: { _ in XCTFail("Cancelled write completed") }, receiveValue: { _ in })
        first.cancel()
        let disable = client.disableCharacteristicNotification(chr: characteristic)
            .sink(receiveCompletion: { _ in }, receiveValue: { _ in })
        let second = client.enableCharacteristicNotification(chr: characteristic)
            .sink(receiveCompletion: { if case .finished = $0 { secondCompleted = true } }, receiveValue: { _ in })
        client.notifyDescriptorWritten(characteristic, enabled: true, err: 0)
        XCTAssertFalse(secondCompleted)
        client.notifyDescriptorWritten(characteristic, enabled: false, err: 0)
        XCTAssertFalse(secondCompleted)
        client.notifyDescriptorWritten(characteristic, enabled: true, err: 0)
        XCTAssertTrue(secondCompleted)
        withExtendedLifetime((disable, second)) {}
    }

    func testFailedDisableDoesNotCompletePendingEnable() {
        let transport = DelayedNotificationTransport()
        let client = BleGattClientBase(serviceUuid: Self.SOME_BLE_SERVICE_UUID, gattServiceTransmitter: transport)
        let characteristic = CBUUID(string: "2a37")
        client.automaticEnableNotificationsOnConnect(chr: characteristic)
        client.notifyDescriptorWritten(characteristic, enabled: true, err: 0)
        var failed = false
        var enabled = false
        let disable = client.disableCharacteristicNotification(chr: characteristic)
            .sink(receiveCompletion: { if case .failure = $0 { failed = true } }, receiveValue: { _ in })
        let enable = client.enableCharacteristicNotification(chr: characteristic)
            .sink(receiveCompletion: { if case .finished = $0 { enabled = true } }, receiveValue: { _ in })
        client.notifyDescriptorWritten(characteristic, enabled: false, err: 5)
        XCTAssertTrue(failed)
        XCTAssertFalse(enabled)
        client.notifyDescriptorWritten(characteristic, enabled: true, err: 0)
        XCTAssertTrue(enabled)
        withExtendedLifetime((disable, enable)) {}
    }

    func testMismatchedNotificationStateFailsCurrentWriteNotNextWrite() {
        for requested in [true, false] {
            let transport = DelayedNotificationTransport()
            let client = BleGattClientBase(serviceUuid: Self.SOME_BLE_SERVICE_UUID, gattServiceTransmitter: transport)
            let characteristic = CBMutableCharacteristic(
                type: CBUUID(string: "2a37"), properties: [.notify], value: nil, permissions: []
            )
            let queue = AtomicList<CBDeviceSessionImpl.NotifyRequest>()
            client.registerOnDemandNotification(characteristic.uuid)
            var firstFailed = false
            var nextSucceeded = false
            let firstPublisher = requested
                ? client.enableCharacteristicNotification(chr: characteristic.uuid)
                : client.disableCharacteristicNotification(chr: characteristic.uuid)
            let first = firstPublisher.sink(
                receiveCompletion: { if case .failure = $0 { firstFailed = true } }, receiveValue: { _ in })
            let nextPublisher = requested
                ? client.disableCharacteristicNotification(chr: characteristic.uuid)
                : client.enableCharacteristicNotification(chr: characteristic.uuid)
            let next = nextPublisher.sink(
                receiveCompletion: { if case .finished = $0 { nextSucceeded = true } }, receiveValue: { _ in })
            queue.append((characteristic, requested, false))
            queue.append((characteristic, !requested, false))
            let deliver: (Bool, Int, Bool) -> Void = { enabled, status, automatic in
                CBDeviceSessionImpl.deliverNotification(
                    to: client, characteristic: characteristic.uuid, enabled: enabled, status: status, automatic: automatic
                )
            }

            CBDeviceSessionImpl.handleNotificationCallback(
                queue, characteristic: characteristic, isNotifying: !requested, errorCode: 0,
                retry: { _ in false }, deliver: deliver, send: { _, _ in }
            )
            XCTAssertTrue(firstFailed)
            XCTAssertFalse(nextSucceeded)
            CBDeviceSessionImpl.handleNotificationCallback(
                queue, characteristic: characteristic, isNotifying: !requested, errorCode: 0,
                retry: { _ in false }, deliver: deliver, send: { _, _ in }
            )
            XCTAssertTrue(nextSucceeded)
            withExtendedLifetime((first, next)) {}
        }
    }

    func testAutomaticCallbackDoesNotCompleteLaterExplicitWrite() {
        assertAutomaticCallbackDoesNotCompleteLaterExplicitWrite(isNotifying: true)
    }

    func testMismatchedAutomaticCallbackDoesNotCompleteLaterExplicitWrite() {
        assertAutomaticCallbackDoesNotCompleteLaterExplicitWrite(isNotifying: false)
    }

    private func assertAutomaticCallbackDoesNotCompleteLaterExplicitWrite(isNotifying: Bool) {
        let transport = DelayedNotificationTransport()
        let client = BleGattClientBase(serviceUuid: Self.SOME_BLE_SERVICE_UUID, gattServiceTransmitter: transport)
        let characteristic = CBMutableCharacteristic(
            type: CBUUID(string: "2a37"), properties: [.notify], value: nil, permissions: []
        )
        client.automaticEnableNotificationsOnConnect(chr: characteristic.uuid)
        var disabled = false
        var enabled = false
        let disable = client.disableCharacteristicNotification(chr: characteristic.uuid).sink(
            receiveCompletion: { if case .finished = $0 { disabled = true } }, receiveValue: { _ in })
        let enable = client.enableCharacteristicNotification(chr: characteristic.uuid).sink(
            receiveCompletion: { if case .finished = $0 { enabled = true } }, receiveValue: { _ in })
        let queue = AtomicList<CBDeviceSessionImpl.NotifyRequest>()
        queue.append((characteristic, true, true))
        queue.append((characteristic, false, false))
        queue.append((characteristic, true, false))
        let deliver: (Bool, Int, Bool) -> Void = { requested, status, automatic in
            CBDeviceSessionImpl.deliverNotification(
                to: client, characteristic: characteristic.uuid, enabled: requested, status: status, automatic: automatic
            )
        }

        CBDeviceSessionImpl.handleNotificationCallback(
            queue, characteristic: characteristic, isNotifying: isNotifying, errorCode: 0,
            retry: { _ in false }, deliver: deliver, send: { _, _ in }
        )
        XCTAssertFalse(disabled)
        XCTAssertFalse(enabled)
        CBDeviceSessionImpl.handleNotificationCallback(
            queue, characteristic: characteristic, isNotifying: false, errorCode: 0,
            retry: { _ in false }, deliver: deliver, send: { _, _ in }
        )
        XCTAssertTrue(disabled)
        XCTAssertFalse(enabled)
        CBDeviceSessionImpl.handleNotificationCallback(
            queue, characteristic: characteristic, isNotifying: true, errorCode: 0,
            retry: { _ in false }, deliver: deliver, send: { _, _ in }
        )
        XCTAssertTrue(enabled)
        withExtendedLifetime((disable, enable)) {}
    }

    func testCancelledDisableRemovesDynamicRegistrationAfterCallback() {
        let transport = DelayedNotificationTransport()
        let client = BleGattClientBase(serviceUuid: Self.SOME_BLE_SERVICE_UUID, gattServiceTransmitter: transport)
        let characteristic = CBUUID(string: "2a37")
        let enable = client.enableCharacteristicNotification(chr: characteristic)
            .sink(receiveCompletion: { _ in }, receiveValue: { _ in })
        client.notifyDescriptorWritten(characteristic, enabled: true, err: 0)
        let disable = client.disableCharacteristicNotification(chr: characteristic)
            .sink(receiveCompletion: { _ in XCTFail("Cancelled write completed") }, receiveValue: { _ in })
        disable.cancel()
        client.notifyDescriptorWritten(characteristic, enabled: false, err: 0)
        XCTAssertFalse(client.containsNotifyCharacteristic(characteristic))
        XCTAssertTrue(client.containsCharacteristic(characteristic))
        withExtendedLifetime(enable) {}
    }

    func testTearDownWaitsForDisableOnDisconnectNotification() {
        let transport = DelayedNotificationTransport()
        let client = BleGattClientBase(serviceUuid: Self.SOME_BLE_SERVICE_UUID, gattServiceTransmitter: transport)
        let characteristic = CBUUID(string: "2a37")
        client.automaticEnableNotificationsOnConnect(chr: characteristic, disableOnDisconnect: true)
        client.notifyDescriptorWritten(characteristic, enabled: true, err: 0)
        var completed = false

        let subscription = client.tearDown().sink(
            receiveCompletion: { if case .finished = $0 { completed = true } }, receiveValue: { _ in })
        XCTAssertFalse(completed)
        XCTAssertEqual(transport.setCharacteristicsNotifyCache.map(\.notify), [false])
        client.notifyDescriptorWritten(characteristic, enabled: false, err: 0)

        XCTAssertTrue(completed)
        withExtendedLifetime(subscription) {}
    }

    func testHrNotificationsAreStillRegisteredAutomatically() {
        let client = BleHrClient(gattServiceTransmitter: mockGattServiceTransmitterImpl)
        XCTAssertTrue(client.containsNotifyCharacteristic(BleHrClient.HR_MEASUREMENT))
    }

    func testDynamicNotificationIsNotAutomaticallyEnabledAfterDisconnect() {
        let transport = DelayedNotificationTransport()
        let client = BleGattClientBase(serviceUuid: Self.SOME_BLE_SERVICE_UUID, gattServiceTransmitter: transport)
        let dynamic = CBUUID(string: "2a37")
        let automatic = CBUUID(string: "2a38")
        client.automaticEnableNotificationsOnConnect(chr: automatic)
        let subscription = client.enableCharacteristicNotification(chr: dynamic)
            .sink(receiveCompletion: { _ in }, receiveValue: { _ in })
        client.disconnected()

        XCTAssertFalse(client.containsNotifyCharacteristic(dynamic))
        XCTAssertFalse(client.automaticallyEnablesNotification(dynamic))
        XCTAssertTrue(client.automaticallyEnablesNotification(automatic))
        withExtendedLifetime(subscription) {}
    }

    func testDynamicNotificationCanBeEnabledAfterDisconnect() {
        let transport = DelayedNotificationTransport()
        let client = BleGattClientBase(serviceUuid: Self.SOME_BLE_SERVICE_UUID, gattServiceTransmitter: transport)
        let characteristic = CBUUID(string: "2a37")
        let first = client.enableCharacteristicNotification(chr: characteristic)
            .sink(receiveCompletion: { _ in }, receiveValue: { _ in })
        client.notifyDescriptorWritten(characteristic, enabled: true, err: 0)
        client.disconnected()
        let second = client.enableCharacteristicNotification(chr: characteristic)
            .sink(receiveCompletion: { _ in }, receiveValue: { _ in })

        XCTAssertEqual(transport.setCharacteristicsNotifyCache.map(\.notify), [true, true])
        withExtendedLifetime((first, second)) {}
    }

    func testNotificationWritesCompleteOnlyForMatchingState() {
        let transport = DelayedNotificationTransport()
        let client = BleGattClientBase(serviceUuid: Self.SOME_BLE_SERVICE_UUID, gattServiceTransmitter: transport)
        let characteristic = CBUUID(string: "2a37")
        var enabled = false
        var disabled = false
        let enable = client.enableCharacteristicNotification(chr: characteristic).sink(
            receiveCompletion: { if case .finished = $0 { enabled = true } }, receiveValue: { _ in })
        let disable = client.disableCharacteristicNotification(chr: characteristic).sink(
            receiveCompletion: { if case .finished = $0 { disabled = true } }, receiveValue: { _ in })

        XCTAssertEqual(transport.setCharacteristicsNotifyCache.map(\.notify), [true, false])
        client.notifyDescriptorWritten(characteristic, enabled: false, err: 0)
        XCTAssertTrue(disabled)
        XCTAssertFalse(enabled)
        client.notifyDescriptorWritten(characteristic, enabled: true, err: 0)
        XCTAssertTrue(enabled)
        withExtendedLifetime((enable, disable)) {}
    }

    func testCancellingOneNotificationWaitDoesNotCancelAnother() {
        let characteristic = CBUUID(string: "2a37")
        bleGattClientBase.automaticEnableNotificationsOnConnect(chr: characteristic)
        var completed = false
        let first = bleGattClientBase.waitNotificationEnabled(characteristic, checkConnection: true)
            .sink(receiveCompletion: { _ in }, receiveValue: { _ in })
        let second = bleGattClientBase.waitNotificationEnabled(characteristic, checkConnection: true)
            .sink(receiveCompletion: { if case .finished = $0 { completed = true } }, receiveValue: { _ in })
        first.cancel()
        bleGattClientBase.notifyDescriptorWritten(characteristic, enabled: true, err: 0)
        XCTAssertTrue(completed)
        withExtendedLifetime(second) {}
    }

    func testSynchronousNotificationWriteCompletes() {
        var completed = false
        let subscription = bleGattClientBase.enableCharacteristicNotification(chr: CBUUID(string: "2a37"))
            .sink(receiveCompletion: { if case .finished = $0 { completed = true } }, receiveValue: { _ in })
        XCTAssertTrue(completed)
        withExtendedLifetime(subscription) {}
    }

    func testNotificationCanBeReenabledAfterDisable() {
        let characteristic = CBUUID(string: "2a37")
        var completions = 0
        let first = bleGattClientBase.enableCharacteristicNotification(chr: characteristic)
            .sink(receiveCompletion: { if case .finished = $0 { completions += 1 } }, receiveValue: { _ in })
        let disable = bleGattClientBase.disableCharacteristicNotification(chr: characteristic)
            .sink(receiveCompletion: { if case .finished = $0 { completions += 1 } }, receiveValue: { _ in })
        let second = bleGattClientBase.enableCharacteristicNotification(chr: characteristic)
            .sink(receiveCompletion: { if case .finished = $0 { completions += 1 } }, receiveValue: { _ in })
        XCTAssertEqual(completions, 3)
        XCTAssertEqual(mockGattServiceTransmitterImpl.setCharacteristicsNotifyCache.map(\.notify), [true, false, true])
        withExtendedLifetime((first, disable, second)) {}
    }

    func testAutomaticNotificationCanBeReenabledAfterDisable() {
        let characteristic = CBUUID(string: "2a37")
        bleGattClientBase.automaticEnableNotificationsOnConnect(chr: characteristic)
        bleGattClientBase.notifyDescriptorWritten(characteristic, enabled: true, err: 0)
        let disable = bleGattClientBase.disableCharacteristicNotification(chr: characteristic)
            .sink(receiveCompletion: { _ in }, receiveValue: { _ in })
        let enable = bleGattClientBase.enableCharacteristicNotification(chr: characteristic)
            .sink(receiveCompletion: { _ in }, receiveValue: { _ in })
        XCTAssertEqual(mockGattServiceTransmitterImpl.setCharacteristicsNotifyCache.map(\.notify), [false, true])
        XCTAssertTrue(bleGattClientBase.containsNotifyCharacteristic(characteristic))
        withExtendedLifetime((disable, enable)) {}
    }

    func testFailedEnableCanBeRetried() {
        let transport = FailingOnceNotificationTransport()
        let client = BleGattClientBase(serviceUuid: Self.SOME_BLE_SERVICE_UUID, gattServiceTransmitter: transport)
        let characteristic = CBUUID(string: "2a37")
        var failed = false
        var completed = false
        let first = client.enableCharacteristicNotification(chr: characteristic)
            .sink(receiveCompletion: { if case .failure = $0 { failed = true } }, receiveValue: { _ in })
        let second = client.enableCharacteristicNotification(chr: characteristic)
            .sink(receiveCompletion: { if case .finished = $0 { completed = true } }, receiveValue: { _ in })
        XCTAssertTrue(failed)
        XCTAssertTrue(completed)
        XCTAssertEqual(transport.attempts, 2)
        withExtendedLifetime((first, second)) {}
    }

    func testAddNotificationCharacteristic() throws {
        // Arrange
        let someBleCharacteristicsUUID = CBUUID(string: "ffff")

        // Act
        bleGattClientBase.automaticEnableNotificationsOnConnect(chr: someBleCharacteristicsUUID)

        // Assert
        XCTAssertTrue(bleGattClientBase.containsNotifyCharacteristic(someBleCharacteristicsUUID))
        XCTAssertEqual(-1, bleGattClientBase.getNotificationCharacteristicState(someBleCharacteristicsUUID)!.get())
        XCTAssertTrue(bleGattClientBase.containsCharacteristic(someBleCharacteristicsUUID))
        XCTAssertFalse(bleGattClientBase.containsReadCharacteristic(someBleCharacteristicsUUID))
    }

    func testRemoveNotificationCharacteristic() throws {
        // Arrange
        let someBleCharacteristicToRemoveUUID = CBUUID(string: "ffff")
        let someBleCharacteristicToKeepUUID = CBUUID(string: "12ff")
        let someBleCharacteristicToRemoveWhichNotFoundUUID = CBUUID(string: "2112")

        // Act
        bleGattClientBase.automaticEnableNotificationsOnConnect(chr: someBleCharacteristicToKeepUUID)
        bleGattClientBase.automaticEnableNotificationsOnConnect(chr: someBleCharacteristicToRemoveUUID)
        bleGattClientBase.removeCharacteristicNotification(someBleCharacteristicToRemoveUUID)
        bleGattClientBase.removeCharacteristicNotification(someBleCharacteristicToRemoveWhichNotFoundUUID)

        // Assert
        XCTAssertFalse(bleGattClientBase.containsNotifyCharacteristic(someBleCharacteristicToRemoveUUID))
        XCTAssertFalse(bleGattClientBase.containsCharacteristic(someBleCharacteristicToRemoveUUID))
        XCTAssertFalse(bleGattClientBase.containsReadCharacteristic(someBleCharacteristicToRemoveUUID))
        XCTAssertTrue(bleGattClientBase.containsNotifyCharacteristic(someBleCharacteristicToKeepUUID))
        XCTAssertTrue(bleGattClientBase.containsCharacteristic(someBleCharacteristicToKeepUUID))
    }

    func testNotificationEnableResponse_missingCharacteristic() {
        // Arrange
        let someBleCharacteristicUUID = CBUUID(string: "12ff")
        let expectation = expectation(description: "publisher fails with gattCharacteristicNotFound")
        var cancellable: AnyCancellable?

        // Act
        cancellable = bleGattClientBase
            .waitNotificationEnabled(someBleCharacteristicUUID, checkConnection: false)
            .sink(
                receiveCompletion: { completion in
                    if case .failure(let error) = completion {
                        guard case BleGattException.gattCharacteristicNotFound = error else {
                            XCTFail("Expected gattCharacteristicNotFound, got \(error)")
                            expectation.fulfill()
                            return
                        }
                        expectation.fulfill()
                    } else {
                        XCTFail("Expected gattCharacteristicNotFound error to be thrown")
                        expectation.fulfill()
                    }
                    _ = cancellable
                },
                receiveValue: { _ in }
            )

        wait(for: [expectation], timeout: 1.0)
    }

    // GIVEN BLE GATT client has sent enable notification event on BLE GATT server and response is already received
    // WHEN BLE GATT client waitNotificationEnabled() is called
    // THEN BLE GATT client shall respond with already received status
    func testNotificationEnableResponse_receivedAlready() {
        // Arrange
        let someBleCharacteristicUUID = CBUUID(string: "12ff")
        bleGattClientBase.automaticEnableNotificationsOnConnect(chr: someBleCharacteristicUUID)
        bleGattClientBase.notifyDescriptorWritten(someBleCharacteristicUUID, enabled: true, err: 0)
        let expectation = expectation(description: "publisher completes without error")
        var cancellable: AnyCancellable?

        // Act
        cancellable = bleGattClientBase
            .waitNotificationEnabled(someBleCharacteristicUUID, checkConnection: false)
            .sink(
                receiveCompletion: { completion in
                    if case .failure(let error) = completion {
                        XCTFail("Expected success, got \(error)")
                    }
                    expectation.fulfill()
                    _ = cancellable
                },
                receiveValue: { _ in }
            )

        wait(for: [expectation], timeout: 1.0)
    }

    // GIVEN waitDiscovered() is subscribed to before the service has been discovered
    // WHEN setServiceDiscovered(true) is called afterwards
    // THEN the already-registered subscriber completes successfully instead of hanging forever
    func testWaitDiscovered_completesForSubscriberRegisteredBeforeDiscovery() {
        let expectation = expectation(description: "waitDiscovered completes")
        var cancellable: AnyCancellable?
        var completed = false

        cancellable = bleGattClientBase.waitDiscovered(checkConnection: false)
            .sink(
                receiveCompletion: { completion in
                    if case .finished = completion { completed = true }
                    expectation.fulfill()
                    _ = cancellable
                },
                receiveValue: { _ in }
            )

        XCTAssertFalse(completed)
        bleGattClientBase.setServiceDiscovered(true)

        wait(for: [expectation], timeout: 1.0)
        XCTAssertTrue(completed)
    }

    // GIVEN waitDiscovered() is subscribed to before the service has been discovered
    // WHEN disconnected() happens before discovery completes
    // THEN the subscriber fails with gattDisconnected instead of hanging forever
    func testWaitDiscovered_failsOnDisconnectWhilePending() {
        let expectation = expectation(description: "waitDiscovered fails")
        var cancellable: AnyCancellable?
        var caughtError: Error?

        cancellable = bleGattClientBase.waitDiscovered(checkConnection: false)
            .sink(
                receiveCompletion: { completion in
                    if case .failure(let error) = completion { caughtError = error }
                    expectation.fulfill()
                    _ = cancellable
                },
                receiveValue: { _ in }
            )

        bleGattClientBase.disconnected()

        wait(for: [expectation], timeout: 1.0)
        guard case BleGattException.gattDisconnected = caughtError ?? BleGattException.gattCharacteristicNotFound else {
            return XCTFail("Expected gattDisconnected")
        }
    }

    // GIVEN waitCharacteristicsDiscovered() is subscribed to before characteristics have been discovered
    // WHEN setCharacteristicsDiscovered(true) is called afterwards
    // THEN the already-registered subscriber completes successfully instead of hanging forever
    func testWaitCharacteristicsDiscovered_completesForSubscriberRegisteredBeforeDiscovery() {
        let expectation = expectation(description: "waitCharacteristicsDiscovered completes")
        var cancellable: AnyCancellable?
        var completed = false

        cancellable = bleGattClientBase.waitCharacteristicsDiscovered(checkConnection: false)
            .sink(
                receiveCompletion: { completion in
                    if case .finished = completion { completed = true }
                    expectation.fulfill()
                    _ = cancellable
                },
                receiveValue: { _ in }
            )

        XCTAssertFalse(completed)
        bleGattClientBase.setCharacteristicsDiscovered(true)

        wait(for: [expectation], timeout: 1.0)
        XCTAssertTrue(completed)
    }

    // GIVEN the service has been discovered but its characteristics have not
    // THEN waitCharacteristicsDiscovered() must still be pending (service-discovered alone is
    // not sufficient readiness).
    func testWaitCharacteristicsDiscovered_doesNotCompleteWhenOnlyServiceDiscovered() {
        var completed = false
        var cancellable: AnyCancellable?

        bleGattClientBase.setServiceDiscovered(true)
        cancellable = bleGattClientBase.waitCharacteristicsDiscovered(checkConnection: false)
            .sink(
                receiveCompletion: { completion in
                    if case .finished = completion { completed = true }
                    _ = cancellable
                },
                receiveValue: { _ in }
            )

        XCTAssertFalse(completed)
    }

    // GIVEN waitCharacteristicsDiscovered() is subscribed to before discovery completes
    // WHEN disconnected() happens before discovery completes
    // THEN the subscriber fails with gattDisconnected instead of hanging forever
    func testWaitCharacteristicsDiscovered_failsOnDisconnectWhilePending() {
        let expectation = expectation(description: "waitCharacteristicsDiscovered fails")
        var cancellable: AnyCancellable?
        var caughtError: Error?

        cancellable = bleGattClientBase.waitCharacteristicsDiscovered(checkConnection: false)
            .sink(
                receiveCompletion: { completion in
                    if case .failure(let error) = completion { caughtError = error }
                    expectation.fulfill()
                    _ = cancellable
                },
                receiveValue: { _ in }
            )

        bleGattClientBase.disconnected()

        wait(for: [expectation], timeout: 1.0)
        guard case BleGattException.gattDisconnected = caughtError ?? BleGattException.gattCharacteristicNotFound else {
            return XCTFail("Expected gattDisconnected")
        }
    }
}

private final class DelayedNotificationTransport: MockGattServiceTransmitterImpl {
    override func setCharacteristicNotify(_ parent: BleGattClientBase, serviceUuid: CBUUID, characteristicUuid: CBUUID, notify: Bool) throws {
        setCharacteristicsNotifyCache.append((characteristicUuid, notify))
    }
}

private final class FailingOnceNotificationTransport: MockGattServiceTransmitterImpl {
    var attempts = 0
    override func setCharacteristicNotify(_ parent: BleGattClientBase, serviceUuid: CBUUID, characteristicUuid: CBUUID, notify: Bool) throws {
        attempts += 1
        if attempts == 1 { throw BleGattException.gattCharacteristicNotFound }
        parent.notifyDescriptorWritten(characteristicUuid, enabled: notify, err: 0)
    }
}


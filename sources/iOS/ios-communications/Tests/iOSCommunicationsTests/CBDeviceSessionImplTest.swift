// Copyright © 2026 Polar. All rights reserved.

import XCTest
import CoreBluetooth
import Combine
@testable import iOSCommunications

/// Tests for the BLE disconnect classification extension defined in
/// `CBDeviceSessionImpl.swift`.
final class CBDeviceSessionImplTest: XCTestCase {

    private let writer = PeripheralWriteSpy()
    private var logs: [String] = []
    private var acknowledgements = 0
    private let packet = Data(repeating: 0xAB, count: 495)
    private let writeUuid = CBUUID(string: "FB005C51-02E7-F387-1CAD-8ACD2D8DF0C8")

    func testCoreBluetoothDelegatesExposeBridgedCallbacks() {
        let session = makeSession(automaticHr: false).session
        let listener = CBDeviceListenerImpl(DispatchQueue(label: "CBDeviceSessionImplTest.selectors"), clients: [], identifier: 915)

        XCTAssertTrue(session.responds(to: #selector(CBPeripheralDelegate.peripheral(_:didDiscoverServices:))))
        XCTAssertTrue(session.responds(to: #selector(CBPeripheralDelegate.peripheral(_:didDiscoverCharacteristicsFor:error:))))
        XCTAssertTrue(session.responds(to: NSSelectorFromString("peripheral:didUpdateValueForCharacteristic:error:")))
        XCTAssertTrue(session.responds(to: #selector(CBPeripheralDelegate.peripheral(_:didUpdateNotificationStateFor:error:))))
        XCTAssertTrue(listener.responds(to: #selector(CBCentralManagerDelegate.centralManager(_:didConnect:))))
        XCTAssertTrue(listener.responds(to: #selector(CBCentralManagerDelegate.centralManager(_:didFailToConnect:error:))))
        XCTAssertTrue(listener.responds(to: #selector(CBCentralManagerDelegate.centralManager(_:didDisconnectPeripheral:error:))))
    }

    func testDiscoveryRespectsHrOptOutWithoutDisablingBatteryNotifications() throws {
        for automaticHr in [true, false] {
            let fixture = makeSession(automaticHr: automaticHr)
            fixture.session.connected()
            fixture.queue.sync {
                fixture.session.handleDiscoveredCharacteristics(fixture.peripheral, service: fixture.hrService, error: nil)
                fixture.session.handleDiscoveredCharacteristics(fixture.peripheral, service: fixture.batteryService, error: nil)
            }
            fixture.notificationQueue.sync {}

            if automaticHr {
                XCTAssertEqual(fixture.peripheral.notifications.map { $0.characteristic.uuid }, [BleHrClient.HR_MEASUREMENT])
                fixture.queue.sync {
                    fixture.session.handleUpdatedNotificationState(
                        fixture.peripheral, characteristic: fixture.hr, isNotifying: true,
                        serviceUuid: BleHrClient.HR_SERVICE, error: nil
                    )
                }
            }
            XCTAssertEqual(
                fixture.peripheral.notifications.map { $0.characteristic.uuid },
                automaticHr ? [BleHrClient.HR_MEASUREMENT, fixture.battery.uuid] : [fixture.battery.uuid]
            )
            XCTAssertTrue(fixture.peripheral.notifications.allSatisfy { $0.enabled })
            if !automaticHr {
                fixture.queue.sync {
                    fixture.session.handleUpdatedNotificationState(
                        fixture.peripheral, characteristic: fixture.battery, isNotifying: true,
                        serviceUuid: BleBasClient.BATTERY_SERVICE, error: nil
                    )
                }
                XCTAssertEqual(fixture.peripheral.notifications.map { $0.enabled }, [true, false])
                XCTAssertTrue(fixture.peripheral.notifications[1].characteristic === fixture.hr)
            }
        }
    }

    func testOnDemandNotificationWritesAreQueuedAndCompletedByMatchingCallbacks() throws {
        let fixture = makeSession(automaticHr: false)
        let client = try XCTUnwrap(fixture.session.fetchGattClient(BleHrClient.HR_SERVICE))
        prepareOnDemand(fixture)
        var enabled = false
        var disabled = false
        let enable = client.enableCharacteristicNotification(chr: fixture.hr.uuid).sink(
            receiveCompletion: { if case .finished = $0 { enabled = true } }, receiveValue: { _ in })
        let disable = client.disableCharacteristicNotification(chr: fixture.hr.uuid).sink(
            receiveCompletion: { if case .finished = $0 { disabled = true } }, receiveValue: { _ in })

        XCTAssertEqual(fixture.peripheral.notifications.map { $0.enabled }, [true])
        fixture.queue.sync {
            fixture.session.handleUpdatedNotificationState(
                fixture.peripheral, characteristic: fixture.hr, isNotifying: true,
                serviceUuid: BleHrClient.HR_SERVICE, error: nil
            )
        }
        XCTAssertTrue(enabled)
        XCTAssertFalse(disabled)
        XCTAssertEqual(fixture.peripheral.notifications.map { $0.enabled }, [true, false])
        fixture.queue.sync {
            fixture.session.handleUpdatedNotificationState(
                fixture.peripheral, characteristic: fixture.hr, isNotifying: false,
                serviceUuid: BleHrClient.HR_SERVICE, error: nil
            )
        }
        XCTAssertTrue(disabled)
        withExtendedLifetime((enable, disable)) {}
    }

    func testInsufficientEncryptionRetriesQueuedNotificationBeforeNextRequest() throws {
        let fixture = makeSession(automaticHr: false)
        let client = try XCTUnwrap(fixture.session.fetchGattClient(BleHrClient.HR_SERVICE))
        prepareOnDemand(fixture)
        var enabled = false
        var disabled = false
        let enable = client.enableCharacteristicNotification(chr: fixture.hr.uuid).sink(
            receiveCompletion: { if case .finished = $0 { enabled = true } }, receiveValue: { _ in })
        let disable = client.disableCharacteristicNotification(chr: fixture.hr.uuid).sink(
            receiveCompletion: { if case .finished = $0 { disabled = true } }, receiveValue: { _ in })
        let retried = expectation(description: "notification retried")
        fixture.peripheral.onNotify = { _, _ in retried.fulfill() }

        fixture.queue.sync {
            fixture.session.handleUpdatedNotificationState(
                fixture.peripheral, characteristic: fixture.hr, isNotifying: false,
                serviceUuid: BleHrClient.HR_SERVICE, error: makeCBATTError(.insufficientEncryption)
            )
        }
        XCTAssertFalse(enabled)
        XCTAssertFalse(disabled)
        wait(for: [retried], timeout: 2)
        fixture.queue.sync { fixture.peripheral.onNotify = nil }
        XCTAssertEqual(fixture.peripheral.notifications.map { $0.enabled }, [true, true])
        fixture.queue.sync {
            fixture.session.handleUpdatedNotificationState(
                fixture.peripheral, characteristic: fixture.hr, isNotifying: true,
                serviceUuid: BleHrClient.HR_SERVICE, error: nil
            )
        }
        XCTAssertTrue(enabled)
        XCTAssertEqual(fixture.peripheral.notifications.map { $0.enabled }, [true, true, false])
        fixture.queue.sync {
            fixture.session.handleUpdatedNotificationState(
                fixture.peripheral, characteristic: fixture.hr, isNotifying: false,
                serviceUuid: BleHrClient.HR_SERVICE, error: nil
            )
        }
        XCTAssertTrue(disabled)
        withExtendedLifetime((enable, disable)) {}
    }

    func testMismatchedNotificationCallbackFailsOnlyTheCurrentRequest() throws {
        let fixture = makeSession(automaticHr: false)
        let client = try XCTUnwrap(fixture.session.fetchGattClient(BleHrClient.HR_SERVICE))
        prepareOnDemand(fixture)
        var enabledFailed = false
        var disabled = false
        let enable = client.enableCharacteristicNotification(chr: fixture.hr.uuid).sink(
            receiveCompletion: { if case .failure = $0 { enabledFailed = true } }, receiveValue: { _ in })
        let disable = client.disableCharacteristicNotification(chr: fixture.hr.uuid).sink(
            receiveCompletion: { if case .finished = $0 { disabled = true } }, receiveValue: { _ in })

        fixture.queue.sync {
            fixture.session.handleUpdatedNotificationState(
                fixture.peripheral, characteristic: fixture.hr, isNotifying: false,
                serviceUuid: BleHrClient.HR_SERVICE, error: nil
            )
        }
        XCTAssertTrue(enabledFailed)
        XCTAssertFalse(disabled)
        XCTAssertEqual(fixture.peripheral.notifications.map { $0.enabled }, [true, false])
        fixture.queue.sync {
            fixture.session.handleUpdatedNotificationState(
                fixture.peripheral, characteristic: fixture.hr, isNotifying: false,
                serviceUuid: BleHrClient.HR_SERVICE, error: nil
            )
        }
        XCTAssertTrue(disabled)
        withExtendedLifetime((enable, disable)) {}
    }

    func testUnrelatedNotificationCallbackDoesNotAdvancePendingRequest() throws {
        let fixture = makeSession(automaticHr: false)
        let client = try XCTUnwrap(fixture.session.fetchGattClient(BleHrClient.HR_SERVICE))
        prepareOnDemand(fixture)
        var completed = false
        let request = client.enableCharacteristicNotification(chr: fixture.hr.uuid).sink(
            receiveCompletion: { if case .finished = $0 { completed = true } }, receiveValue: { _ in })

        fixture.queue.sync {
            fixture.session.handleUpdatedNotificationState(
                fixture.peripheral, characteristic: fixture.battery, isNotifying: true,
                serviceUuid: BleBasClient.BATTERY_SERVICE, error: nil
            )
        }
        XCTAssertFalse(completed)
        XCTAssertEqual(fixture.peripheral.notifications.count, 1)
        fixture.queue.sync {
            fixture.session.handleUpdatedNotificationState(
                fixture.peripheral, characteristic: fixture.hr, isNotifying: true,
                serviceUuid: BleHrClient.HR_SERVICE, error: nil
            )
        }
        XCTAssertTrue(completed)
        withExtendedLifetime(request) {}
    }

    func testInsufficientEncryptionRetriesRead() {
        let fixture = makeSession(automaticHr: false)
        fixture.session.connected()
        let retried = expectation(description: "protected read retried")
        fixture.peripheral.onRead = { _ in retried.fulfill() }

        fixture.queue.sync {
            fixture.session.handleUpdatedValue(fixture.hr, error: makeCBATTError(.insufficientEncryption))
        }
        wait(for: [retried], timeout: 2)
        fixture.queue.sync {}
        XCTAssertTrue(fixture.peripheral.reads.first === fixture.hr)
    }

    func testSecurityRetryExhaustionDisconnectsThePeripheral() throws {
        let fixture = makeSession(automaticHr: false)
        let client = try XCTUnwrap(fixture.session.fetchGattClient(BleHrClient.HR_SERVICE))
        prepareOnDemand(fixture)
        let request = client.enableCharacteristicNotification(chr: fixture.hr.uuid).sink(
            receiveCompletion: { _ in }, receiveValue: { _ in })

        for _ in 0..<2 {
            let retried = expectation(description: "protected notification retried")
            fixture.peripheral.onNotify = { _, _ in retried.fulfill() }
            fixture.queue.sync {
                fixture.session.handleUpdatedNotificationState(
                    fixture.peripheral, characteristic: fixture.hr, isNotifying: false,
                    serviceUuid: BleHrClient.HR_SERVICE, error: makeCBATTError(.insufficientEncryption)
                )
            }
            wait(for: [retried], timeout: 2)
            fixture.queue.sync { fixture.peripheral.onNotify = nil }
        }
        fixture.queue.sync {
            fixture.session.handleUpdatedNotificationState(
                fixture.peripheral, characteristic: fixture.hr, isNotifying: false,
                serviceUuid: BleHrClient.HR_SERVICE, error: makeCBATTError(.insufficientEncryption)
            )
        }

        XCTAssertEqual(fixture.peripheral.cancelledConnections, 1)
        XCTAssertEqual((fixture.peripheral.disconnectErrors.first as NSError?)?.code, CBATTError.Code.insufficientEncryption.rawValue)
        XCTAssertEqual(fixture.peripheral.notifications.map { $0.enabled }, [true, true, true])
        withExtendedLifetime(request) {}
    }

    func testDisconnectCancelsPendingSecurityRetry() throws {
        let fixture = makeSession(automaticHr: false)
        let client = try XCTUnwrap(fixture.session.fetchGattClient(BleHrClient.HR_SERVICE))
        prepareOnDemand(fixture)
        let enable = client.enableCharacteristicNotification(chr: fixture.hr.uuid).sink(
            receiveCompletion: { _ in }, receiveValue: { _ in })
        let retry = expectation(description: "disconnected request is not retried")
        retry.isInverted = true
        fixture.peripheral.onNotify = { _, _ in retry.fulfill() }
        fixture.queue.sync {
            fixture.session.handleUpdatedNotificationState(
                fixture.peripheral, characteristic: fixture.hr, isNotifying: false,
                serviceUuid: BleHrClient.HR_SERVICE, error: makeCBATTError(.insufficientEncryption)
            )
            fixture.session.reset()
        }
        fixture.session.connected()
        wait(for: [retry], timeout: 0.8)
        XCTAssertEqual(fixture.peripheral.notifications.map { $0.enabled }, [true])
        withExtendedLifetime(enable) {}
    }

    func testListenerDisconnectInvalidatesPendingRequestBeforeReconnect() throws {
        let fixture = makeSession(automaticHr: false)
        let client = try XCTUnwrap(fixture.session.fetchGattClient(BleHrClient.HR_SERVICE))
        prepareOnDemand(fixture)
        fixture.session.state = .sessionOpen
        let targetQueue = DispatchQueue(label: "CBDeviceSessionImplTest.listener")
        let listener = CBDeviceListenerImpl(targetQueue, clients: [], identifier: 913)
        listener.automaticReconnection = false
        listener.sessions.append(fixture.session)
        let blocked = DispatchSemaphore(value: 0)
        let release = DispatchSemaphore(value: 0)
        targetQueue.async {
            blocked.signal()
            release.wait()
        }
        defer { release.signal() }
        XCTAssertEqual(blocked.wait(timeout: .now() + 2), .success)

        var failed = false
        var succeeded = false
        let request = client.enableCharacteristicNotification(chr: fixture.hr.uuid).sink(
            receiveCompletion: {
                if case .failure = $0 { failed = true }
                if case .finished = $0 { succeeded = true }
            }, receiveValue: { _ in })
        let nextRequest = client.disableCharacteristicNotification(chr: fixture.hr.uuid).sink(
            receiveCompletion: { _ in }, receiveValue: { _ in })
        let reconnected = expectation(description: "disconnect and reconnect are processed")
        let cleanedUp = expectation(description: "final disconnect is processed")
        var states: [String] = []
        let stateLock = NSLock()
        var awaitingCleanup = false
        var cleanupReported = false
        let stateSubscription = listener.monitorDeviceSessionState().sink(receiveCompletion: { _ in }, receiveValue: {
            stateLock.lock()
            states.append($0.state.description())
            let reportReconnect = states.count == 2
            let reportCleanup = awaitingCleanup && !cleanupReported && $0.state == .sessionClosed
            if reportCleanup { cleanupReported = true }
            stateLock.unlock()
            if reportReconnect { reconnected.fulfill() }
            if reportCleanup { cleanedUp.fulfill() }
        })

        listener.handleDisconnectedPeripheral(fixture.peripheral, error: nil)
        fixture.queue.sync {
            fixture.session.handleUpdatedValue(fixture.hr, error: makeCBATTError(.insufficientEncryption))
            fixture.session.handleUpdatedNotificationState(
                fixture.peripheral, characteristic: fixture.hr, isNotifying: true,
                serviceUuid: BleHrClient.HR_SERVICE, error: nil
            )
        }
        XCTAssertFalse(succeeded)
        XCTAssertEqual(fixture.session.securityRecoveryAttempts, 0)
        XCTAssertEqual(fixture.peripheral.notifications.map { $0.enabled }, [true])
        XCTAssertThrowsError(try fixture.session.setCharacteristicNotify(
            client, serviceUuid: BleHrClient.HR_SERVICE, characteristicUuid: fixture.hr.uuid, notify: true, ifCurrent: { true }
        )) { error in
            guard case BleGattException.gattDisconnected = error else { return XCTFail("Unexpected error: \(error)") }
        }
        listener.handleConnected(fixture.peripheral)
        release.signal()
        wait(for: [reconnected], timeout: 2)

        XCTAssertTrue(failed)
        stateLock.lock()
        let initialStates = Array(states.prefix(2))
        awaitingCleanup = true
        stateLock.unlock()
        XCTAssertEqual(initialStates, ["sessionClosed", "sessionOpen"])
        listener.handleDisconnectedPeripheral(fixture.peripheral, error: nil)
        wait(for: [cleanedUp], timeout: 2)
        withExtendedLifetime((request, nextRequest, stateSubscription)) {}
    }

    func testListenerReportsConnectionFailureAndTimeout() {
        for timeout in [false, true] {
            let fixture = makeSession(automaticHr: false)
            fixture.session.state = .sessionOpening
            let listener = CBDeviceListenerImpl(
                DispatchQueue(label: "CBDeviceSessionImplTest.listener.failure"), clients: [], identifier: 914
            )
            listener.automaticReconnection = false
            listener.sessions.append(fixture.session)
            let closed = expectation(description: "failed connection closes")
            let subscription = listener.monitorDeviceSessionState().sink(receiveCompletion: { _ in }, receiveValue: {
                if $0.state == .sessionClosed { closed.fulfill() }
            })
            let error = NSError(domain: "CBDeviceSessionImplTest", code: timeout ? 2 : 1)

            if timeout {
                listener.handleConnectionTimeout(fixture.peripheral, error: error)
            } else {
                listener.handleFailedConnection(fixture.peripheral, error: error)
            }
            wait(for: [closed], timeout: 2)
            XCTAssertEqual((fixture.session.lastConnectionError as NSError?)?.code, error.code)
            withExtendedLifetime(subscription) {}
        }
    }

    private func makeSession(automaticHr: Bool) -> SessionFixture {
        let hr = CBMutableCharacteristic(type: BleHrClient.HR_MEASUREMENT, properties: [.notify], value: nil, permissions: [])
        let battery = CBMutableCharacteristic(type: CBUUID(string: "2a19"), properties: [.notify], value: nil, permissions: [])
        let hrService = CBMutableService(type: BleHrClient.HR_SERVICE, primary: true)
        let batteryService = CBMutableService(type: BleBasClient.BATTERY_SERVICE, primary: true)
        hrService.characteristics = [hr]
        batteryService.characteristics = [battery]
        let peripheral = FakePeripheral(services: [hrService, batteryService])
        let queue = DispatchQueue(label: "CBDeviceSessionImplTest.ble")
        let notificationQueue = DispatchQueue(label: "CBDeviceSessionImplTest.hr")
        let factory = BleGattClientFactory([
            { BleHrClient(gattServiceTransmitter: $0, automaticallySubscribeToHrNotifications: automaticHr,
                          notificationQueue: notificationQueue) },
            { BleBasClient(gattServiceTransmitter: $0) }
        ])
        let session = CBDeviceSessionImpl(
            peripheral: peripheral, central: CBCentralManager(delegate: nil, queue: nil),
            scanner: FakeScanner(), factory: factory, queueBle: queue, queue: DispatchQueue(label: "CBDeviceSessionImplTest.work")
        )
        return SessionFixture(
            session: session, peripheral: peripheral, queue: queue, notificationQueue: notificationQueue, hr: hr, battery: battery,
            hrService: hrService, batteryService: batteryService
        )
    }

    private func prepareOnDemand(_ fixture: SessionFixture) {
        fixture.session.connected()
        fixture.queue.sync {
            fixture.session.handleDiscoveredCharacteristics(fixture.peripheral, service: fixture.hrService, error: nil)
        }
        fixture.notificationQueue.sync {}
        fixture.queue.sync {
            fixture.session.handleUpdatedNotificationState(
                fixture.peripheral, characteristic: fixture.hr, isNotifying: false,
                serviceUuid: BleHrClient.HR_SERVICE, error: nil
            )
        }
        fixture.notificationQueue.sync {}
        fixture.queue.sync { fixture.peripheral.notifications.removeAll() }
    }

    func testNotificationQueuePreservesEachRequestedState() {
        let queue = AtomicList<CBDeviceSessionImpl.NotifyRequest>()
        let first = CBMutableCharacteristic(type: CBUUID(string: "2a37"), properties: [.notify], value: nil, permissions: [])
        let second = CBMutableCharacteristic(type: CBUUID(string: "2a19"), properties: [.notify], value: nil, permissions: [])
        var sent: [(Bool, CBCharacteristic)] = []
        let send: (Bool, CBCharacteristic) -> Void = { sent.append(($0, $1)) }
        queue.append((first, true, false))
        CBDeviceSessionImpl.sendNextAttNotify(queue, remove: false, send: send)
        queue.append((second, false, false))
        queue.append((first, true, false))
        CBDeviceSessionImpl.sendNextAttNotify(queue, remove: true, send: send)
        CBDeviceSessionImpl.sendNextAttNotify(queue, remove: true, send: send)
        CBDeviceSessionImpl.sendNextAttNotify(queue, remove: true, send: send)
        XCTAssertEqual(sent.map { $0.0 }, [true, false, true])
        XCTAssertTrue(sent[0].1 === first)
        XCTAssertTrue(sent[1].1 === second)
        XCTAssertTrue(sent[2].1 === first)
    }

    func testSecurityRetryKeepsNotificationAtQueueHeadUntilItsCallback() {
        let queue = AtomicList<CBDeviceSessionImpl.NotifyRequest>()
        let hr = CBMutableCharacteristic(type: CBUUID(string: "2a37"), properties: [.notify], value: nil, permissions: [])
        let battery = CBMutableCharacteristic(type: CBUUID(string: "2a19"), properties: [.notify], value: nil, permissions: [])
        queue.append((hr, true, false))
        queue.append((battery, false, false))
        var retries: [Bool] = []
        var completed: [(Bool, Int)] = []
        var sent: [(Bool, CBCharacteristic)] = []
        let deliver: (Bool, Int, Bool) -> Void = { enabled, status, _ in completed.append((enabled, status)) }
        let send: (Bool, CBCharacteristic) -> Void = { sent.append(($0, $1)) }

        CBDeviceSessionImpl.handleNotificationCallback(
            queue, characteristic: hr, isNotifying: false, errorCode: 15,
            retry: { retries.append($0); return true }, deliver: deliver, send: send
        )
        XCTAssertEqual(retries, [true])
        XCTAssertTrue(completed.isEmpty)
        XCTAssertTrue(sent.isEmpty)
        XCTAssertTrue(queue.list().first?.characteristic === hr)

        CBDeviceSessionImpl.handleNotificationCallback(
            queue, characteristic: battery, isNotifying: false, errorCode: 0,
            retry: { _ in XCTFail("Unmatched callback must not retry"); return false }, deliver: deliver, send: send
        )
        XCTAssertTrue(completed.isEmpty)
        XCTAssertTrue(sent.isEmpty)
        XCTAssertTrue(queue.list().first?.characteristic === hr)

        CBDeviceSessionImpl.handleNotificationCallback(
            queue, characteristic: hr, isNotifying: true, errorCode: 0,
            retry: { _ in false }, deliver: deliver, send: send
        )
        XCTAssertEqual(completed.count, 1)
        XCTAssertEqual(completed.first?.0, true)
        XCTAssertEqual(completed.first?.1, 0)
        XCTAssertEqual(sent.count, 1)
        XCTAssertEqual(sent.first?.0, false)
        XCTAssertTrue(sent.first?.1 === battery)
    }

    func testFailedSecurityRetryReportsOriginalRequestAndAdvancesQueue() {
        let queue = AtomicList<CBDeviceSessionImpl.NotifyRequest>()
        let hr = CBMutableCharacteristic(type: CBUUID(string: "2a37"), properties: [.notify], value: nil, permissions: [])
        let battery = CBMutableCharacteristic(type: CBUUID(string: "2a19"), properties: [.notify], value: nil, permissions: [])
        queue.append((hr, true, false))
        queue.append((battery, false, false))
        var completed: [(Bool, Int)] = []
        var sent: [(Bool, CBCharacteristic)] = []
        let deliver: (Bool, Int, Bool) -> Void = { enabled, status, _ in completed.append((enabled, status)) }
        let send: (Bool, CBCharacteristic) -> Void = { sent.append(($0, $1)) }

        CBDeviceSessionImpl.handleNotificationCallback(
            queue, characteristic: hr, isNotifying: false, errorCode: 15,
            retry: { _ in true }, deliver: deliver, send: send
        )
        CBDeviceSessionImpl.handleNotificationCallback(
            queue, characteristic: hr, isNotifying: false, errorCode: 15,
            retry: { _ in false }, deliver: deliver, send: send
        )

        XCTAssertEqual(completed.count, 1)
        XCTAssertEqual(completed.first?.0, true)
        XCTAssertEqual(completed.first?.1, 15)
        XCTAssertEqual(sent.count, 1)
        XCTAssertTrue(sent.first?.1 === battery)
    }

    func testSubmitConnectionScopedRunsSubmissionWhenRequestIsCurrent() throws {
        // Arrange
        var submitted = false

        // Act
        try CBDeviceSessionImpl.submitConnectionScoped(connectionActive: true, ifCurrent: { true }) { submitted = true }

        // Assert
        XCTAssertTrue(submitted)
    }

    func testSubmitConnectionScopedThrowsGattDisconnectedWhenConnectionIsInactive() {
        // Arrange
        var submitted = false

        // Act & Assert
        XCTAssertThrowsError(
            try CBDeviceSessionImpl.submitConnectionScoped(connectionActive: false, ifCurrent: { true }) { submitted = true }
        ) { error in
            guard case BleGattException.gattDisconnected = error else { return XCTFail("Unexpected error: \(error)") }
        }
        XCTAssertFalse(submitted)
    }

    func testSubmitConnectionScopedThrowsGattDisconnectedWhenRequestIsStale() {
        // Arrange
        var submitted = false

        // Act & Assert
        XCTAssertThrowsError(
            try CBDeviceSessionImpl.submitConnectionScoped(connectionActive: true, ifCurrent: { false }) { submitted = true }
        ) { error in
            guard case BleGattException.gattDisconnected = error else { return XCTFail("Unexpected error: \(error)") }
        }
        XCTAssertFalse(submitted)
    }

    private func send(properties: CBCharacteristicProperties = [.write, .writeWithoutResponse], withResponse: Bool = false) throws -> Bool {
        let characteristic = CBMutableCharacteristic(type: writeUuid, properties: properties, value: nil, permissions: [.writeable])
        return try CBDeviceSessionImpl.transmitPacket(
            packet, for: characteristic, withResponse: withResponse,
            canSendWriteWithoutResponse: writer.canSendWriteWithoutResponse,
            maximumWriteWithResponseLength: writer.maximumWriteValueLength(for: .withResponse),
            writeValue: writer.writeValue,
            acknowledge: {
                self.acknowledgements += 1
                self.writer.events.append("ack")
            },
            log: { self.logs.append($0) }
        )
    }

    func testTransmit_readyUsesWithoutResponseAndAcknowledgesAfterWrite() throws {
        XCTAssertTrue(try send())
        XCTAssertEqual(writer.writes.map { $0.type }, [.withoutResponse])
        XCTAssertEqual(writer.events, ["write", "ack"])
        XCTAssertEqual(acknowledgements, 1)
        XCTAssertEqual(writer.maximumLengthQueries, 0)
        XCTAssertTrue(logs.isEmpty, "Do not log fallback messages on the normal fast path")
    }

    func testTransmit_blockedFallsBackWithoutWaitingForReadinessCallback() throws {
        writer.canSendWriteWithoutResponse = false
        XCTAssertTrue(try send(), "Fallback was submitted and must not be parked for replay")
        XCTAssertEqual(writer.writes.map { $0.type }, [.withResponse])
        XCTAssertEqual(writer.writes.first?.data, packet)
        XCTAssertEqual(writer.writes.first?.uuid, writeUuid)
        XCTAssertEqual(writer.events, ["write"])
        XCTAssertEqual(acknowledgements, 0, "Only didWriteValueFor may acknowledge the fallback")
    }

    func testTransmit_fallbackLogsReasonAndMetadataWithoutPayload() throws {
        writer.canSendWriteWithoutResponse = false
        _ = try send()
        let message = try XCTUnwrap(logs.first)
        XCTAssertEqual(logs.count, 1)
        XCTAssertTrue(message.contains("BLE write fallback"))
        XCTAssertTrue(message.contains("chr=\(writeUuid.uuidString)"))
        XCTAssertTrue(message.contains("bytes=495"))
        XCTAssertTrue(message.contains("canSendWriteWithoutResponse=false"))
        XCTAssertTrue(message.contains("withResponseLimit=512"))
        XCTAssertTrue(message.contains("awaiting didWriteValueFor"))
        XCTAssertFalse(message.lowercased().contains("abab"))
    }

    func testTransmit_fallbackAllowsPacketExactlyAtResponseLimit() throws {
        writer.canSendWriteWithoutResponse = false
        writer.responseLimit = packet.count
        XCTAssertTrue(try send())
        XCTAssertEqual(writer.writes.map { $0.type }, [.withResponse])
        XCTAssertEqual(acknowledgements, 0)
    }

    func testTransmit_oversizedFallbackIsParkedNotTruncatedOrAcknowledged() throws {
        writer.canSendWriteWithoutResponse = false
        writer.responseLimit = packet.count - 1
        XCTAssertFalse(try send())
        XCTAssertTrue(writer.writes.isEmpty)
        XCTAssertEqual(acknowledgements, 0)
        XCTAssertTrue(logs.first?.contains("exceeds withResponseLimit=494") == true)
    }

    func testTransmit_zeroResponseLimitDoesNotForceFallback() throws {
        writer.canSendWriteWithoutResponse = false
        writer.responseLimit = 0
        XCTAssertFalse(try send())
        XCTAssertTrue(writer.writes.isEmpty)
        XCTAssertEqual(acknowledgements, 0)
    }

    func testTransmit_withoutResponseOnlyCharacteristicStaysParkedWhenBlocked() throws {
        writer.canSendWriteWithoutResponse = false
        XCTAssertFalse(try send(properties: [.writeWithoutResponse]))
        XCTAssertTrue(writer.writes.isEmpty)
        XCTAssertEqual(acknowledgements, 0)
        XCTAssertEqual(writer.maximumLengthQueries, 0)
        XCTAssertTrue(logs.first?.contains("write-with-response unsupported") == true)
        XCTAssertTrue(logs.first?.contains("waiting for peripheralIsReady") == true)
    }

    func testTransmit_explicitResponseStillWaitsForDelegateAcknowledgement() throws {
        writer.canSendWriteWithoutResponse = false
        XCTAssertTrue(try send(properties: [.write], withResponse: true))
        XCTAssertEqual(writer.writes.map { $0.type }, [.withResponse])
        XCTAssertEqual(acknowledgements, 0)
        XCTAssertEqual(writer.maximumLengthQueries, 0)
        XCTAssertTrue(logs.isEmpty)
    }

    func testTransmit_requestedResponseOnCommandOnlyCharacteristicPreservesExistingBehavior() throws {
        XCTAssertTrue(try send(properties: [.writeWithoutResponse], withResponse: true))
        XCTAssertEqual(writer.writes.map { $0.type }, [.withoutResponse])
        XCTAssertEqual(acknowledgements, 1)
    }

    func testTransmit_unwritableCharacteristicThrowsWithoutWriteOrAck() {
        XCTAssertThrowsError(try send(properties: [.read])) { error in
            guard case BleGattException.gattCharacteristicError = error else {
                return XCTFail("Unexpected error: \(error)")
            }
        }
        XCTAssertTrue(writer.writes.isEmpty)
        XCTAssertEqual(acknowledgements, 0)
    }

    func testTransmit_returnsToFastPathWhenReadinessRecovers() throws {
        writer.canSendWriteWithoutResponse = false
        XCTAssertTrue(try send())
        writer.canSendWriteWithoutResponse = true
        XCTAssertTrue(try send())
        XCTAssertEqual(writer.writes.map { $0.type }, [.withResponse, .withoutResponse])
        XCTAssertEqual(writer.events, ["write", "write", "ack"])
        XCTAssertEqual(acknowledgements, 1)
        XCTAssertEqual(logs.count, 1)
    }

    // MARK: - System-connected peripheral recognition

    func testSystemConnectedPeripheralRecognitionMatchesIdentifierInsteadOfObjectIdentity() {
        let peripheralIdentifier = UUID()

        XCTAssertTrue(
            CBDeviceSessionImpl.matchesSystemConnectedPeripheral(
                peripheralIdentifier,
                connectedPeripheralIdentifiers: [UUID(), peripheralIdentifier]
            )
        )
        XCTAssertFalse(
            CBDeviceSessionImpl.matchesSystemConnectedPeripheral(
                peripheralIdentifier,
                connectedPeripheralIdentifiers: [UUID()]
            )
        )
    }

    func testSystemConnectedPeripheralQueryUsesHeartRateService() {
        XCTAssertEqual(
            CBDeviceSessionImpl.systemConnectionService,
            BleHrClient.HR_SERVICE
        )
    }

    // MARK: - CBATTError cases

    func testIndicatesBLEPairingProblem_CBATTError_insufficientEncryption_returnsTrue() {
        let error = makeCBATTError(.insufficientEncryption)
        XCTAssertEqual(error.bleDisconnectReason, .insufficientEncryption)
        XCTAssertFalse(error.indicatesBLEPairingProblem)
    }

    func testIndicatesBLEPairingProblem_CBATTError_insufficientAuthentication_returnsFalse() {
        let error = makeCBATTError(.insufficientAuthentication)
        XCTAssertFalse(error.indicatesBLEPairingProblem)
    }

    func testIndicatesBLEPairingProblem_CBATTError_attributeNotFound_returnsFalse() {
        let error = makeCBATTError(.attributeNotFound)
        XCTAssertFalse(error.indicatesBLEPairingProblem)
    }

    func testIndicatesBLEPairingProblem_CBATTError_requestNotSupported_returnsFalse() {
        let error = makeCBATTError(.requestNotSupported)
        XCTAssertFalse(error.indicatesBLEPairingProblem)
    }

    func testIndicatesBLEPairingProblem_CBATTError_readNotPermitted_returnsFalse() {
        let error = makeCBATTError(.readNotPermitted)
        XCTAssertFalse(error.indicatesBLEPairingProblem)
    }

    // MARK: - CBError cases

    func testIndicatesBLEPairingProblem_CBError_encryptionTimedOut_returnsFalse() {
        let error = makeCBError(.encryptionTimedOut)
        XCTAssertEqual(error.bleDisconnectReason, .encryptionTimedOut)
        XCTAssertFalse(error.indicatesBLEPairingProblem)
    }

    func testIndicatesBLEPairingProblem_CBError_peerRemovedPairingInformation_returnsTrue() {
        let error = makeCBError(.peerRemovedPairingInformation)
        XCTAssertEqual(error.bleDisconnectReason, .pairingInformationRemoved)
        XCTAssertTrue(error.indicatesBLEPairingProblem)
    }

    func testIndicatesBLEPairingProblem_CBError_uuidNotAllowed_returnsFalse() {
        let error = makeCBError(.uuidNotAllowed)
        XCTAssertEqual(error.bleDisconnectReason, .uuidNotAllowed)
        XCTAssertFalse(error.indicatesBLEPairingProblem)
    }

    func testIndicatesBLEPairingProblem_CBError_connectionTimeout_returnsFalse() {
        let error = makeCBError(.connectionTimeout)
        XCTAssertFalse(error.indicatesBLEPairingProblem)
    }

    func testIndicatesBLEPairingProblem_CBError_peripheralDisconnected_returnsFalse() {
        let error = makeCBError(.peripheralDisconnected)
        XCTAssertFalse(error.indicatesBLEPairingProblem)
    }

    func testIndicatesBLEPairingProblem_CBError_unknown_returnsFalse() {
        let error = makeCBError(.unknown)
        XCTAssertFalse(error.indicatesBLEPairingProblem)
    }

    func testIndicatesBLEPairingProblem_CBError_operationNotSupported_returnsFalse() {
        let error = makeCBError(.operationNotSupported)
        XCTAssertFalse(error.indicatesBLEPairingProblem)
    }

    // MARK: - Unrelated error domains

    func testIndicatesBLEPairingProblem_genericNSError_returnsFalse() {
        let error = NSError(domain: NSURLErrorDomain, code: NSURLErrorNotConnectedToInternet)
        XCTAssertFalse(error.indicatesBLEPairingProblem)
    }

    func testIndicatesBLEPairingProblem_customError_returnsFalse() {
        let error = CustomTestError.someError
        XCTAssertFalse(error.indicatesBLEPairingProblem)
    }

    func testIndicatesBLEPairingProblem_posixError_returnsFalse() {
        let error = NSError(domain: NSPOSIXErrorDomain, code: Int(ECONNREFUSED))
        XCTAssertFalse(error.indicatesBLEPairingProblem)
    }

    // MARK: - Boundary: codes from CBATTError domain that are not BLE pairing issues

    func testIndicatesBLEPairingProblem_CBATTErrorDomain_unknownCode_returnsFalse() {
        // Use a raw code that does not map to any known CBATTError pairing case
        let error = NSError(domain: CBATTError.errorDomain, code: 9999)
        XCTAssertFalse(error.indicatesBLEPairingProblem)
    }

    func testIndicatesBLEPairingProblem_CBErrorDomain_unknownCode_returnsFalse() {
        let error = NSError(domain: CBError.errorDomain, code: 9999)
        XCTAssertFalse(error.indicatesBLEPairingProblem)
    }
}

// MARK: - Helpers

private struct SessionFixture {
    let session: CBDeviceSessionImpl
    let peripheral: FakePeripheral
    let queue: DispatchQueue
    let notificationQueue: DispatchQueue
    let hr: CBMutableCharacteristic
    let battery: CBMutableCharacteristic
    let hrService: CBMutableService
    let batteryService: CBMutableService
}

private final class FakeScanner: CBScanningProtocol {
    func stopScanning() {}
    func continueScanning() {}
}

private final class FakePeripheral: CBPeripheralOperations {
    let identifier = UUID()
    let description = "Fake peripheral"
    let name: String? = nil
    var state: CBPeripheralState = .connected
    var services: [CBService]?
    weak var delegate: CBPeripheralDelegate?
    let canSendWriteWithoutResponse = true
    var notifications: [(enabled: Bool, characteristic: CBCharacteristic)] = []
    var onNotify: ((Bool, CBCharacteristic) -> Void)?
    var reads: [CBCharacteristic] = []
    var onRead: ((CBCharacteristic) -> Void)?
    var cancelledConnections = 0
    var disconnectErrors: [Error] = []

    init(services: [CBService]) {
        self.services = services
    }

    func discoverServices(_ serviceUUIDs: [CBUUID]?) {}
    func discoverCharacteristics(_ characteristicUUIDs: [CBUUID]?, for service: CBService) {}
    func readValue(for characteristic: CBCharacteristic) {
        reads.append(characteristic)
        onRead?(characteristic)
    }
    func setNotifyValue(_ enabled: Bool, for characteristic: CBCharacteristic) {
        notifications.append((enabled, characteristic))
        onNotify?(enabled, characteristic)
    }
    func writeValue(_ data: Data, for characteristic: CBCharacteristic, type: CBCharacteristicWriteType) {}
    func maximumWriteValueLength(for type: CBCharacteristicWriteType) -> Int { 20 }
    func readRSSI() {}
    func connect(using central: CBCentralManager) {}
    func cancelConnection(using central: CBCentralManager) { cancelledConnections += 1 }
    func notifyDisconnected(using central: CBCentralManager, error: Error) { disconnectErrors.append(error) }
}

private func makeCBATTError(_ code: CBATTError.Code) -> Error {
    return NSError(domain: CBATTError.errorDomain, code: code.rawValue)
}

private func makeCBError(_ code: CBError.Code) -> Error {
    return NSError(domain: CBError.errorDomain, code: code.rawValue)
}

private enum CustomTestError: Error {
    case someError
}

private final class PeripheralWriteSpy {
    var canSendWriteWithoutResponse = true
    var responseLimit = 512
    var maximumLengthQueries = 0
    var writes: [(data: Data, uuid: CBUUID, type: CBCharacteristicWriteType)] = []
    var events: [String] = []

    func maximumWriteValueLength(for type: CBCharacteristicWriteType) -> Int {
        XCTAssertEqual(type, .withResponse)
        maximumLengthQueries += 1
        return responseLimit
    }

    func writeValue(_ data: Data, for characteristic: CBCharacteristic, type: CBCharacteristicWriteType) {
        writes.append((data, characteristic.uuid, type))
        events.append("write")
    }
}

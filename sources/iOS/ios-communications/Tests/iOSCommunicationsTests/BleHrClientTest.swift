//  Copyright © 2021 Polar. All rights reserved.

import XCTest
@testable import iOSCommunications
import CoreBluetooth

class BleHrClientTest: XCTestCase {

    private final class HrDelayedNotificationTransport: MockGattServiceTransmitterImpl, BleConditionalNotificationTransport {
        private let lock = NSLock()
        private var recordedWrites: [Bool] = []
        private var writeWaiters: [(count: Int, reached: () -> Void)] = []
        var writes: [Bool] { lock.withLock { recordedWrites } }
        var beforeConditionalWrite: (() -> Void)?

        override func setCharacteristicNotify(_ parent: BleGattClientBase, serviceUuid: CBUUID, characteristicUuid: CBUUID, notify: Bool) throws {
            let reached: [() -> Void] = lock.withLock {
                recordedWrites.append(notify)
                let count = recordedWrites.count
                let reached = writeWaiters.filter { $0.count <= count }.map(\.reached)
                writeWaiters.removeAll { $0.count <= count }
                return reached
            }
            reached.forEach { $0() }
        }

        func setCharacteristicNotify(
            _ parent: BleGattClientBase, serviceUuid: CBUUID, characteristicUuid: CBUUID,
            notify: Bool, ifCurrent: @escaping () -> Bool
        ) throws {
            beforeConditionalWrite?()
            guard ifCurrent() else { throw BleGattException.gattDisconnected }
            try setCharacteristicNotify(parent, serviceUuid: serviceUuid, characteristicUuid: characteristicUuid, notify: notify)
        }

        /// Calls `reached` when the transport has received `count` notification writes.
        func whenWriteCount(_ count: Int, reached: @escaping () -> Void) {
            let alreadyReached: Bool = lock.withLock {
                guard recordedWrites.count < count else { return true }
                writeWaiters.append((count, reached))
                return false
            }
            if alreadyReached { reached() }
        }
    }

    /// Collects notification timeouts, so that a test fires them instead of waiting for real time.
    private final class ManualTimeoutScheduler {
        private let lock = NSLock()
        private var pending: [DispatchWorkItem] = []

        func schedule(_ timeout: DispatchWorkItem) {
            lock.withLock { pending.append(timeout) }
        }

        /// Runs the timeouts that are not cancelled on `queue` and waits until they complete.
        func fireAll(on queue: DispatchQueue) {
            let timeouts: [DispatchWorkItem] = lock.withLock {
                let timeouts = pending
                pending.removeAll()
                return timeouts
            }
            timeouts.forEach { queue.async(execute: $0) }
            queue.sync {}
        }
    }

    var bleHrClient: BleHrClient!
    var mockGattServiceTransmitterImpl: MockPolarGattServiceTransmitter!

    override func setUpWithError() throws {
        mockGattServiceTransmitterImpl = MockPolarGattServiceTransmitter()
        bleHrClient = BleHrClient(gattServiceTransmitter: mockGattServiceTransmitterImpl)
    }

    override func tearDownWithError() throws {
        mockGattServiceTransmitterImpl = nil
        bleHrClient = nil
    }

    func testOnDemandClientDoesNotAutomaticallySubscribe() {
        // Arrange & Act
        let client = makeOnDemandClient(mockGattServiceTransmitterImpl)

        // Assert
        XCTAssertTrue(client.containsCharacteristic(BleHrClient.HR_MEASUREMENT))
        XCTAssertFalse(client.automaticallyEnablesNotification(BleHrClient.HR_MEASUREMENT))
    }

    func testAutomaticClientStillSubscribes() {
        // Arrange & Act
        let client = BleHrClient(
            gattServiceTransmitter: mockGattServiceTransmitterImpl,
            automaticallySubscribeToHrNotifications: true
        )

        // Assert
        XCTAssertTrue(client.automaticallyEnablesNotification(BleHrClient.HR_MEASUREMENT))
    }

    func testOnDemandNotificationsStayEnabledUntilLastConsumerEnds() async throws {
        // Arrange
        let transport = HrDelayedNotificationTransport()
        let queue = makeNotificationQueue()
        let client = makeOnDemandClient(transport, queue: queue)
        let firstTask = consume(client.observeHrNotifications(true))
        let secondTask = consume(client.observeHrNotifications(true))
        guard await waitForWrites(1, transport) else { return }
        XCTAssertEqual(transport.writes, [true])
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 0)

        // Act: the first consumer ends
        firstTask.cancel()
        _ = try? await firstTask.value
        queue.sync {}

        // Assert: notifications stay enabled for the second consumer
        XCTAssertEqual(transport.writes, [true])

        // Act: the last consumer ends
        secondTask.cancel()
        _ = try? await secondTask.value

        // Assert: notifications are disabled
        guard await waitForWrites(2, transport) else { return }
        XCTAssertEqual(transport.writes, [true, false])
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 0)
    }

    func testStopDuringEnableWaitsForDisableAndAllowsRestart() async throws {
        // Arrange
        let transport = HrDelayedNotificationTransport()
        let queue = makeNotificationQueue()
        let client = makeOnDemandClient(transport, queue: queue)
        let consumer = consume(client.observeHrNotifications(true))
        guard await waitForWrites(1, transport) else { return }

        // Act: stop while the enable request is pending
        let stop = Task { try await client.stopOnDemandHrNotifications() }
        _ = try? await consumer.value
        queue.sync {}

        // Assert: the disable request waits for the enable response
        XCTAssertEqual(transport.writes, [true])

        // Act: the enable request completes
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 0)

        // Assert: stop disables notifications and completes
        guard await waitForWrites(2, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 0)
        try await stop.value

        // Act: a new stream starts
        let restarted = consume(client.observeHrNotifications(true))

        // Assert: notifications are enabled again
        guard await waitForWrites(3, transport) else { return }
        XCTAssertEqual(transport.writes, [true, false, true])

        // Cleanup
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 0)
        restarted.cancel()
        _ = try? await restarted.value
        guard await waitForWrites(4, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 0)
    }

    func testCancellationDuringEnableDisablesAfterEnableCompletes() async throws {
        // Arrange
        let transport = HrDelayedNotificationTransport()
        let client = makeOnDemandClient(transport)
        let consumer = consume(client.observeHrNotifications(true))
        guard await waitForWrites(1, transport) else { return }

        // Act
        consumer.cancel()
        _ = try? await consumer.value
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 0)

        // Assert
        guard await waitForWrites(2, transport) else { return }
        XCTAssertEqual(transport.writes, [true, false])
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 0)
    }

    func testNewConsumerWaitsForPendingDisable() async throws {
        // Arrange
        let transport = HrDelayedNotificationTransport()
        let queue = makeNotificationQueue()
        let client = makeOnDemandClient(transport, queue: queue)
        let firstTask = consume(client.observeHrNotifications(true))
        guard await waitForWrites(1, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 0)
        firstTask.cancel()
        _ = try? await firstTask.value
        guard await waitForWrites(2, transport) else { return }

        // Act: a new consumer starts while the disable request is pending
        let replacementTask = consume(client.observeHrNotifications(true))
        queue.sync {}

        // Assert: the enable request waits for the disable response
        XCTAssertEqual(transport.writes, [true, false])
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 0)
        guard await waitForWrites(3, transport) else { return }
        XCTAssertEqual(transport.writes, [true, false, true])

        // Cleanup
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 0)
        replacementTask.cancel()
        _ = try? await replacementTask.value
        guard await waitForWrites(4, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 0)
    }

    func testStopFinishesAllConsumersWithOneDisable() async throws {
        // Arrange
        let transport = HrDelayedNotificationTransport()
        let client = makeOnDemandClient(transport)
        let firstTask = consume(client.observeHrNotifications(true))
        let secondTask = consume(client.observeHrNotifications(true))
        guard await waitForWrites(1, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 0)

        // Act
        let stop = Task { try await client.stopOnDemandHrNotifications() }
        guard await waitForWrites(2, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 0)

        // Assert
        XCTAssertEqual(transport.writes, [true, false])
        try await stop.value
        try await firstTask.value
        try await secondTask.value
    }

    func testStopWithoutStreamsDisablesUnknownSubscription() async throws {
        // Arrange
        let transport = HrDelayedNotificationTransport()
        let client = makeOnDemandClient(transport)

        // Act
        let stop = Task { try await client.stopOnDemandHrNotifications() }
        guard await waitForWrites(1, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 0)

        // Assert
        try await stop.value
        XCTAssertEqual(transport.writes, [false])
    }

    func testStopFailsWithGattDisconnectedWhenNotConnected() async {
        // Arrange
        let transport = HrDelayedNotificationTransport()
        transport.mockConnectionStatus = false
        let client = makeOnDemandClient(transport)

        // Act & Assert
        do {
            try await client.stopOnDemandHrNotifications()
            XCTFail("Expected disconnection")
        } catch {
            guard case BleGattException.gattDisconnected = error else {
                return XCTFail("Unexpected error: \(error)")
            }
        }
        XCTAssertEqual(transport.writes, [])
    }

    func testOnDemandStreamFailsWithGattDisconnectedWhenNotConnected() async {
        // Arrange
        let transport = HrDelayedNotificationTransport()
        transport.mockConnectionStatus = false
        let client = makeOnDemandClient(transport)

        // Act
        let consumer = consume(client.observeHrNotifications(true))

        // Assert
        do {
            try await consumer.value
            XCTFail("Expected disconnection")
        } catch {
            guard case BleGattException.gattDisconnected = error else {
                return XCTFail("Unexpected error: \(error)")
            }
        }
        XCTAssertEqual(transport.writes, [])
    }

    func testOnDemandStreamFailsWhenTransportCannotGuardRequests() async {
        // Arrange
        let transport = MockGattServiceTransmitterImpl()
        let client = makeOnDemandClient(transport)

        // Act
        let consumer = consume(client.observeHrNotifications(true))

        // Assert
        do {
            try await consumer.value
            XCTFail("Expected notification failure")
        } catch {
            guard case BleGattException.gattCharacteristicNotifyError(let code, let description) = error else {
                return XCTFail("Unexpected error: \(error)")
            }
            XCTAssertEqual(code, -1)
            XCTAssertEqual(description, "Transport cannot guard notification requests")
        }
        XCTAssertTrue(transport.setCharacteristicsNotifyCache.isEmpty)
    }

    func testDisableFailureIsReportedByStop() async throws {
        // Arrange
        let transport = HrDelayedNotificationTransport()
        let client = makeOnDemandClient(transport)
        let consumer = consume(client.observeHrNotifications(true))
        guard await waitForWrites(1, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 0)

        // Act: the disable request and its retry fail
        let stop = Task { try await client.stopOnDemandHrNotifications() }
        guard await waitForWrites(2, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 5)
        guard await waitForWrites(3, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 5)

        // Assert
        do {
            try await stop.value
            XCTFail("Expected notification disable failure")
        } catch {
            guard case BleGattException.gattCharacteristicNotifyError(let code, _) = error else {
                return XCTFail("Unexpected error: \(error)")
            }
            XCTAssertEqual(code, 5)
        }
        _ = try? await consumer.value
    }

    func testEnableFailureEndsStreamAndAttemptsDisable() async throws {
        // Arrange
        let transport = HrDelayedNotificationTransport()
        let client = makeOnDemandClient(transport)
        let consumer = consume(client.observeHrNotifications(true))
        guard await waitForWrites(1, transport) else { return }

        // Act: the enable request and its retry fail
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 5)
        guard await waitForWrites(2, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 5)

        // Assert
        do {
            try await consumer.value
            XCTFail("Expected notification enable failure")
        } catch {
            guard case BleGattException.gattCharacteristicNotifyError(let code, _) = error else {
                return XCTFail("Unexpected error: \(error)")
            }
            XCTAssertEqual(code, 5)
        }
        guard await waitForWrites(3, transport) else { return }
        XCTAssertEqual(transport.writes, [true, true, false])
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 0)
    }

    func testStopRetriesFailedDisableAndCompletes() async throws {
        // Arrange
        let transport = HrDelayedNotificationTransport()
        let client = makeOnDemandClient(transport)
        let consumer = consume(client.observeHrNotifications(true))
        guard await waitForWrites(1, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 0)

        // Act: the first disable request fails, the retry succeeds
        let stop = Task { try await client.stopOnDemandHrNotifications() }
        guard await waitForWrites(2, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 5)
        guard await waitForWrites(3, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 0)

        // Assert
        XCTAssertEqual(transport.writes, [true, false, false])
        try await stop.value
        try await consumer.value
    }

    func testNewStreamRetriesAfterDisableFailure() async throws {
        // Arrange: stop fails to disable notifications
        let transport = HrDelayedNotificationTransport()
        let client = makeOnDemandClient(transport)
        let firstTask = consume(client.observeHrNotifications(true))
        guard await waitForWrites(1, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 0)
        let stop = Task { try await client.stopOnDemandHrNotifications() }
        guard await waitForWrites(2, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 5)
        guard await waitForWrites(3, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 5)
        do {
            try await stop.value
            XCTFail("Expected notification disable failure")
        } catch {}
        try await firstTask.value

        // Act
        let secondTask = consume(client.observeHrNotifications(true))

        // Assert
        guard await waitForWrites(4, transport) else { return }
        XCTAssertEqual(transport.writes, [true, false, false, true])

        // Cleanup
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 0)
        secondTask.cancel()
        _ = try? await secondTask.value
        guard await waitForWrites(5, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 0)
    }

    func testIdleDisableCompletesBeforeEnablingAStream() async throws {
        // Arrange
        let transport = HrDelayedNotificationTransport()
        let queue = makeNotificationQueue()
        let client = makeOnDemandClient(transport, queue: queue)
        client.processCharacteristicDiscovered(BleHrClient.HR_MEASUREMENT, properties: CBCharacteristicProperties.notify.rawValue)
        client.setCharacteristicsDiscovered(true)
        guard await waitForWrites(1, transport) else { return }

        // Act: a stream starts while the idle disable request is pending
        let consumer = consume(client.observeHrNotifications(true))
        queue.sync {}

        // Assert: the enable request waits for the disable response
        XCTAssertEqual(transport.writes, [false])
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 0)
        guard await waitForWrites(2, transport) else { return }
        XCTAssertEqual(transport.writes, [false, true])

        // Cleanup
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 0)
        consumer.cancel()
        _ = try? await consumer.value
        guard await waitForWrites(3, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 0)
    }

    func testIdleDisableDoesNotWriteForUnsupportedMeasurement() {
        // Arrange
        let transport = HrDelayedNotificationTransport()
        let queue = makeNotificationQueue()
        let client = makeOnDemandClient(transport, queue: queue)
        client.processCharacteristicDiscovered(BleHrClient.HR_MEASUREMENT, properties: CBCharacteristicProperties.read.rawValue)

        // Act
        client.setCharacteristicsDiscovered(true)
        queue.sync {}

        // Assert
        XCTAssertTrue(transport.writes.isEmpty)
    }

    func testRediscoveryEnablesNotificationsAgainForActiveStream() async throws {
        // Arrange: a stream is active and notifications are enabled
        let transport = HrDelayedNotificationTransport()
        let queue = makeNotificationQueue()
        let client = makeOnDemandClient(transport, queue: queue)
        client.processCharacteristicDiscovered(BleHrClient.HR_MEASUREMENT, properties: CBCharacteristicProperties.notify.rawValue)
        client.setCharacteristicsDiscovered(true)
        guard await waitForWrites(1, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 0)
        let consumer = consume(client.observeHrNotifications(true))
        guard await waitForWrites(2, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 0)
        queue.sync {}

        // Act: service discovery runs again on the same connection
        client.setCharacteristicsDiscovered(true)

        // Assert
        guard await waitForWrites(3, transport) else { return }
        XCTAssertEqual(transport.writes, [false, true, true])

        // Cleanup
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 0)
        consumer.cancel()
        _ = try? await consumer.value
        guard await waitForWrites(4, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 0)
    }

    func testEnableTimeoutFailsTheStream() async throws {
        // Arrange
        let transport = HrDelayedNotificationTransport()
        let queue = makeNotificationQueue()
        let timeouts = ManualTimeoutScheduler()
        let client = makeOnDemandClient(transport, queue: queue, timeouts: timeouts)
        let consumer = consume(client.observeHrNotifications(true))
        guard await waitForWrites(1, transport) else { return }

        // Act
        timeouts.fireAll(on: queue)

        // Assert: the stream fails with the timeout
        do {
            try await consumer.value
            XCTFail("Expected notification timeout")
        } catch {
            guard case BleGattException.gattCharacteristicNotifyError(let code, _) = error else {
                return XCTFail("Unexpected error: \(error)")
            }
            XCTAssertEqual(code, -1)
        }

        // Act: a new stream starts while the timed-out request is still pending
        let pending = consume(client.observeHrNotifications(true))

        // Assert: the new stream fails without a new request
        do {
            try await pending.value
            XCTFail("Expected pending request timeout")
        } catch {}
        XCTAssertEqual(transport.writes, [true])

        // Act: the late enable response arrives
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 0)

        // Assert: the unused notifications are disabled
        guard await waitForWrites(2, transport) else { return }
        XCTAssertEqual(transport.writes, [true, false])
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 0)
    }

    func testStopFailsWithTimeoutWhenEarlierRequestTimedOut() async throws {
        // Arrange: the enable request times out
        let transport = HrDelayedNotificationTransport()
        let queue = makeNotificationQueue()
        let timeouts = ManualTimeoutScheduler()
        let client = makeOnDemandClient(transport, queue: queue, timeouts: timeouts)
        let consumer = consume(client.observeHrNotifications(true))
        guard await waitForWrites(1, transport) else { return }
        timeouts.fireAll(on: queue)
        _ = try? await consumer.value

        // Act & Assert
        do {
            try await client.stopOnDemandHrNotifications()
            XCTFail("Expected pending request timeout")
        } catch {
            guard case BleGattException.gattCharacteristicNotifyError(let code, _) = error else {
                return XCTFail("Unexpected error: \(error)")
            }
            XCTAssertEqual(code, -1)
        }
        XCTAssertEqual(transport.writes, [true])

        // Cleanup
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 0)
        guard await waitForWrites(2, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 0)
    }

    func testLateEnableFailureAttemptsBoundedCleanup() async throws {
        // Arrange: the enable request times out
        let transport = HrDelayedNotificationTransport()
        let queue = makeNotificationQueue()
        let timeouts = ManualTimeoutScheduler()
        let client = makeOnDemandClient(transport, queue: queue, timeouts: timeouts)
        let consumer = consume(client.observeHrNotifications(true))
        guard await waitForWrites(1, transport) else { return }
        timeouts.fireAll(on: queue)
        _ = try? await consumer.value

        // Act: the late enable response and both cleanup requests fail
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 5)
        guard await waitForWrites(2, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 5)
        guard await waitForWrites(3, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 5)
        queue.sync {}
        timeouts.fireAll(on: queue)

        // Assert: the cleanup stops after one retry
        XCTAssertEqual(transport.writes, [true, false, false])
    }

    func testDisconnectDuringEnableEndsStreamAndAllowsNewConnection() async throws {
        // Arrange
        let transport = HrDelayedNotificationTransport()
        let client = makeOnDemandClient(transport)
        let consumer = consume(client.observeHrNotifications(true))
        guard await waitForWrites(1, transport) else { return }

        // Act
        client.disconnected()

        // Assert: the stream ends with the disconnection
        do {
            try await consumer.value
            XCTFail("Expected disconnection")
        } catch {
            guard case BleGattException.gattDisconnected = error else {
                return XCTFail("Unexpected error: \(error)")
            }
        }

        // Act: a stream starts on the next connection
        let restarted = consume(client.observeHrNotifications(true))

        // Assert
        guard await waitForWrites(2, transport) else { return }
        XCTAssertEqual(transport.writes, [true, true])

        // Cleanup
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 0)
        restarted.cancel()
        _ = try? await restarted.value
        guard await waitForWrites(3, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 0)
    }

    func testQueuedEnableCompletionsFromDisconnectedConnectionDoNotAffectRestart() async throws {
        for status in [0, 5] {
            // Arrange
            let queue = makeNotificationQueue()
            let transport = HrDelayedNotificationTransport()
            let client = makeOnDemandClient(transport, queue: queue)
            let first = consume(client.observeHrNotifications(true))
            guard await waitForWrites(1, transport) else { return }

            // Act: the enable response is queued behind a disconnect
            queue.suspend()
            client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: status)
            client.disconnected()
            queue.resume()

            // Assert
            do {
                try await first.value
                XCTFail("Expected disconnection")
            } catch {
                guard case BleGattException.gattDisconnected = error else {
                    return XCTFail("Unexpected error: \(error)")
                }
            }
            let second = consume(client.observeHrNotifications(true))
            guard await waitForWrites(2, transport) else { return }
            XCTAssertEqual(transport.writes, [true, true])
            client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 0)
            second.cancel()
            _ = try? await second.value
            guard await waitForWrites(3, transport) else { return }
            XCTAssertEqual(transport.writes, [true, true, false])
            client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 0)
        }
    }

    func testDisconnectBeforeNotificationSubmissionRejectsOldWrite() async throws {
        // Arrange: the enable submission stops before the transport check
        let transport = HrDelayedNotificationTransport()
        let entered = expectation(description: "notification submission reached")
        let release = DispatchSemaphore(value: 0)
        transport.beforeConditionalWrite = {
            entered.fulfill()
            if release.wait(timeout: .now() + 5) != .success {
                XCTFail("Timed out waiting to resume notification submission")
            }
        }
        let client = makeOnDemandClient(transport)
        let old = consume(client.observeHrNotifications(true))
        await fulfillment(of: [entered], timeout: 5)

        // Act
        client.disconnected()
        release.signal()

        // Assert: the old request is not sent
        do {
            try await old.value
            XCTFail("Expected disconnection")
        } catch {
            guard case BleGattException.gattDisconnected = error else {
                return XCTFail("Unexpected error: \(error)")
            }
        }
        XCTAssertEqual(transport.writes, [])

        // Act: a stream starts on the next connection
        transport.beforeConditionalWrite = nil
        let restarted = consume(client.observeHrNotifications(true))

        // Assert
        guard await waitForWrites(1, transport) else { return }
        XCTAssertEqual(transport.writes, [true])

        // Cleanup
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 0)
        restarted.cancel()
        _ = try? await restarted.value
        guard await waitForWrites(2, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 0)
    }

    func testStreamQueuedBeforeDisconnectDoesNotStartAfterReconnect() async throws {
        // Arrange
        let queue = makeNotificationQueue()
        let transport = HrDelayedNotificationTransport()
        let client = makeOnDemandClient(transport, queue: queue)

        // Act: a stream request is queued before a disconnect
        queue.suspend()
        let old = consume(client.observeHrNotifications(true))
        client.disconnected()
        queue.resume()

        // Assert
        do {
            try await old.value
            XCTFail("Expected disconnection")
        } catch {
            guard case BleGattException.gattDisconnected = error else {
                return XCTFail("Unexpected error: \(error)")
            }
        }
        XCTAssertEqual(transport.writes, [])

        // Cleanup
        let restarted = consume(client.observeHrNotifications(true))
        guard await waitForWrites(1, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 0)
        restarted.cancel()
        _ = try? await restarted.value
        guard await waitForWrites(2, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 0)
    }

    func testStreamQueuedAfterDisconnectStartsAfterCleanup() async throws {
        // Arrange
        let queue = makeNotificationQueue()
        let transport = HrDelayedNotificationTransport()
        let client = makeOnDemandClient(transport, queue: queue)

        // Act: a stream request is queued after a disconnect
        queue.suspend()
        client.disconnected()
        let restarted = consume(client.observeHrNotifications(true))
        queue.resume()

        // Assert
        guard await waitForWrites(1, transport) else { return }
        XCTAssertEqual(transport.writes, [true])

        // Cleanup
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 0)
        restarted.cancel()
        _ = try? await restarted.value
        guard await waitForWrites(2, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 0)
    }

    func testQueuedDisableCompletionsFromDisconnectedConnectionDoNotAffectRestart() async throws {
        for status in [0, 5] {
            // Arrange
            let queue = makeNotificationQueue()
            let transport = HrDelayedNotificationTransport()
            let client = makeOnDemandClient(transport, queue: queue)
            let first = consume(client.observeHrNotifications(true))
            guard await waitForWrites(1, transport) else { return }
            client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 0)
            let stop = Task { try await client.stopOnDemandHrNotifications() }
            guard await waitForWrites(2, transport) else { return }

            // Act: the disable response is queued behind a disconnect
            queue.suspend()
            client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: status)
            client.disconnected()
            queue.resume()

            // Assert
            do {
                try await stop.value
                XCTFail("Expected disconnection")
            } catch {
                guard case BleGattException.gattDisconnected = error else {
                    return XCTFail("Unexpected error: \(error)")
                }
            }
            _ = try? await first.value
            let second = consume(client.observeHrNotifications(true))
            guard await waitForWrites(3, transport) else { return }
            XCTAssertEqual(transport.writes, [true, false, true])
            client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 0)
            second.cancel()
            _ = try? await second.value
            guard await waitForWrites(4, transport) else { return }
            XCTAssertEqual(transport.writes, [true, false, true, false])
            client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 0)
        }
    }

    func testStopOnReconnectedSessionCompletesBeforeReplacementEnables() async throws {
        // Arrange: the first connection ends while its enable request is pending
        let queue = makeNotificationQueue()
        let transport = HrDelayedNotificationTransport()
        let client = makeOnDemandClient(transport, queue: queue)
        let old = consume(client.observeHrNotifications(true))
        guard await waitForWrites(1, transport) else { return }
        client.disconnected()
        do {
            try await old.value
            XCTFail("Expected disconnection")
        } catch {
            guard case BleGattException.gattDisconnected = error else {
                return XCTFail("Unexpected error: \(error)")
            }
        }
        let consumer = consume(client.observeHrNotifications(true))
        guard await waitForWrites(2, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 0)

        // Act: stop, then start a replacement stream while the disable request is pending
        let stop = Task { try await client.stopOnDemandHrNotifications() }
        guard await waitForWrites(3, transport) else { return }
        let restarted = consume(client.observeHrNotifications(true))
        queue.sync {}

        // Assert: the replacement waits for the disable response
        XCTAssertEqual(transport.writes, [true, true, false])
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 0)
        try await stop.value
        try await consumer.value
        guard await waitForWrites(4, transport) else { return }
        XCTAssertEqual(transport.writes, [true, true, false, true])

        // Cleanup
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: true, err: 0)
        restarted.cancel()
        _ = try? await restarted.value
        guard await waitForWrites(5, transport) else { return }
        client.notifyDescriptorWritten(BleHrClient.HR_MEASUREMENT, enabled: false, err: 0)
    }

    func testOnDemandReadinessRequiresDiscoveredHrCharacteristic() {
        // Arrange
        let client = makeOnDemandClient(mockGattServiceTransmitterImpl)
        client.setServiceDiscovered(true)

        // Act & Assert
        XCTAssertFalse(client.isReadyForStreaming())
        client.processCharacteristicDiscovered(BleHrClient.HR_MEASUREMENT, properties: CBCharacteristicProperties.notify.rawValue)
        XCTAssertFalse(client.isReadyForStreaming())
        client.setCharacteristicsDiscovered(true)
        XCTAssertTrue(client.isReadyForStreaming())
        client.disconnected()
        XCTAssertFalse(client.isReadyForStreaming())
    }

    func testOnDemandReadinessRequiresNotificationProperty() {
        // Arrange
        let client = makeOnDemandClient(mockGattServiceTransmitterImpl)
        client.processCharacteristicDiscovered(BleHrClient.HR_MEASUREMENT, properties: CBCharacteristicProperties.read.rawValue)

        // Act
        client.setCharacteristicsDiscovered(true)

        // Assert
        XCTAssertFalse(client.isReadyForStreaming())
    }

    private func makeNotificationQueue() -> DispatchQueue {
        DispatchQueue(label: "BleHrClientTest.notificationQueue")
    }

    /// Creates an on-demand client. Its timeouts run only when the test fires them.
    private func makeOnDemandClient(
        _ transport: BleAttributeTransportProtocol,
        queue: DispatchQueue? = nil,
        timeouts: ManualTimeoutScheduler = ManualTimeoutScheduler()
    ) -> BleHrClient {
        BleHrClient(
            gattServiceTransmitter: transport,
            automaticallySubscribeToHrNotifications: false,
            notificationQueue: queue ?? makeNotificationQueue(),
            scheduleNotificationTimeout: timeouts.schedule
        )
    }

    private func consume(_ stream: AsyncThrowingStream<BleHrClient.BleHrNotification, Error>) -> Task<Void, Error> {
        Task { for try await _ in stream {} }
    }

    private func waitForWrites(_ count: Int, _ transport: HrDelayedNotificationTransport) async -> Bool {
        let reached = expectation(description: "\(count) HR notification writes")
        transport.whenWriteCount(count) { reached.fulfill() }
        await fulfillment(of: [reached], timeout: 5)
        return transport.writes.count >= count
    }

    // MARK: - Helpers

    /// Collects up to `count` items from a stream, then cancels it.
    private func collect(_ count: Int, from stream: AsyncThrowingStream<BleHrClient.BleHrNotification, Error>) async throws -> [BleHrClient.BleHrNotification] {
        var results: [BleHrClient.BleHrNotification] = []
        for try await item in stream {
            results.append(item)
            if results.count == count { break }
        }

        return results
    }

    // GIVEN that BLE HR Service client observable is subscribed
    // WHEN the connection to device is missing
    // THEN stream should immediately throw gattDisconnected
    func testConnectionToDeviceIsLost() async throws {
        // Arrange
        mockGattServiceTransmitterImpl.mockConnectionStatus = false

        // Act & Assert
        let stream = bleHrClient.observeHrNotifications(true)
        do {
            for try await _ in stream { XCTFail("Should not receive data") }
            XCTFail("Should have thrown an error")
        } catch {
            guard case BleGattException.gattDisconnected = error else {
                return XCTFail("Expected gattDisconnected, got \(error)")
            }
        }
    }

    // GIVEN that BLE HR Service client receives heart rate data updates
    // WHEN hr data stream is being consumed
    // THEN at some point device connection is lost
    func testDeviceDisconnectsWhileStreaming() async throws {
        // Arrange
        let characteristic = CBUUID(string: "2a37")
        let stream = bleHrClient.observeHrNotifications(true)

        // Use a Task that returns its collected results and error so Swift value-
        // semantics don't hide mutations made inside the @Sendable closure.
        let task = Task<(items: [BleHrClient.BleHrNotification], error: Error?), Never> {
            var collected: [BleHrClient.BleHrNotification] = []
            do {
                for try await item in stream { collected.append(item) }
            } catch {
                return (collected, error)
            }
            return (collected, nil)
        }

        try await Task.sleep(nanoseconds: 20_000_000)

        // Act
        bleHrClient.processServiceData(characteristic, data: Data([0x00, 1]), err: 0)
        bleHrClient.processServiceData(characteristic, data: Data([0x00, 2]), err: 0)
        bleHrClient.processServiceData(characteristic, data: Data([0x00, 3]), err: 0)
        bleHrClient.disconnected()

        let (results, thrownError) = await task.value

        // Assert — 3 HR values then a disconnection error
        XCTAssertEqual(3, results.count)
        for item in results { XCTAssertTrue((1...3).contains(item.hr)) }
        XCTAssertNotNil(thrownError)
        guard case BleGattException.gattDisconnected = thrownError! else {
            return XCTFail("Expected gattDisconnected, got \(thrownError!)")
        }
    }

    // GIVEN that BLE HR Service client observable is receiving hr values
    // WHEN stream is subscribed
    // THEN no values in cache
    func testNoCachedValues() async throws {
        // Arrange
        let characteristic = CBUUID(string: "2a37")

        // Emit first value BEFORE subscribing — should NOT be cached
        bleHrClient.processServiceData(characteristic, data: Data([0x00, 101]), err: 0)

        let stream = bleHrClient.observeHrNotifications(true)
        let task = Task { try await self.collect(1, from: stream) }

        try await Task.sleep(nanoseconds: 20_000_000)

        // Emit second value AFTER subscribing — should be received
        bleHrClient.processServiceData(characteristic, data: Data([0x00, 102]), err: 0)

        let results = try await task.value

        // Assert — only the second value should be received
        XCTAssertEqual(1, results.count)
        XCTAssertEqual(102, results[0].hr)
    }

    // GIVEN BLE HR Service client receives heart rate value in uint8 data format
    // WHEN heart rate stream is consumed
    // THEN the values are emitted
    func testHrFormatUint8() async throws {
        // Arrange
        let characteristic = CBUUID(string: "2a37")
        let stream = bleHrClient.observeHrNotifications(true)
        let task = Task { try await self.collect(2, from: stream) }

        try await Task.sleep(nanoseconds: 20_000_000)

        // Act
        bleHrClient.processServiceData(characteristic, data: Data([0x00, 0xFF]), err: 0)
        bleHrClient.processServiceData(characteristic, data: Data([0x00, 0x7F]), err: 0)

        let results = try await task.value

        // Assert
        XCTAssertEqual(2, results.count)
        XCTAssertEqual(255, results[0].hr)
        XCTAssertFalse(results[0].sensorContact)
        XCTAssertFalse(results[0].sensorContactSupported)
        XCTAssertEqual(0, results[0].energy)
        XCTAssertEqual(0, results[0].rrs.count)
        XCTAssertEqual(127, results[1].hr)
        XCTAssertFalse(results[1].sensorContact)
        XCTAssertFalse(results[1].sensorContactSupported)
        XCTAssertEqual(0, results[1].energy)
        XCTAssertEqual(0, results[1].rrs.count)
    }

    // GIVEN BLE HR Service client receives heart rate value in uint16 data format
    // WHEN heart rate stream is consumed
    // THEN the values are emitted
    func testHrFormatUint16() async throws {
        let characteristic = CBUUID(string: "2a37")
        let stream = bleHrClient.observeHrNotifications(true)
        let task = Task { try await self.collect(2, from: stream) }

        try await Task.sleep(nanoseconds: 20_000_000)

        bleHrClient.processServiceData(characteristic, data: Data([0x01, 0x80, 0x80]), err: 0)
        bleHrClient.processServiceData(characteristic, data: Data([0x01, 0x7F, 0x7F]), err: 0)

        let results = try await task.value

        XCTAssertEqual(32896, results[0].hr)
        XCTAssertFalse(results[0].sensorContact)
        XCTAssertFalse(results[0].sensorContactSupported)
        XCTAssertEqual(0, results[0].energy)
        XCTAssertEqual(0, results[0].rrs.count)
        XCTAssertEqual(32639, results[1].hr)
        XCTAssertFalse(results[1].sensorContact)
        XCTAssertFalse(results[1].sensorContactSupported)
        XCTAssertEqual(0, results[1].energy)
        XCTAssertEqual(0, results[1].rrs.count)
    }

    // GIVEN BLE HR Service client receives data
    // WHEN sensor contact is supported
    // THEN sensor contact corresponds the support flag
    func testSensorContactSupported() async throws {
        let characteristic = CBUUID(string: "2a37")
        let stream = bleHrClient.observeHrNotifications(true)
        let task = Task { try await self.collect(2, from: stream) }

        try await Task.sleep(nanoseconds: 20_000_000)

        bleHrClient.processServiceData(characteristic, data: Data([0x06, 0xFF]), err: 0)
        bleHrClient.processServiceData(characteristic, data: Data([0x04, 0xFF]), err: 0)

        let results = try await task.value

        XCTAssertTrue(results[0].sensorContact)
        XCTAssertTrue(results[0].sensorContactSupported)
        XCTAssertFalse(results[1].sensorContact)
        XCTAssertTrue(results[1].sensorContactSupported)
    }

    // GIVEN BLE HR Service client receives data
    // WHEN sensor contact is not supported
    // THEN sensor contact shall be always false
    func testSensorContactNotSupported() async throws {
        let characteristic = CBUUID(string: "2a37")
        let stream = bleHrClient.observeHrNotifications(true)
        let task = Task { try await self.collect(2, from: stream) }

        try await Task.sleep(nanoseconds: 20_000_000)

        bleHrClient.processServiceData(characteristic, data: Data([0x02, 0x00]), err: 0)
        bleHrClient.processServiceData(characteristic, data: Data([0x00, 0x00]), err: 0)

        let results = try await task.value

        XCTAssertFalse(results[0].sensorContact)
        XCTAssertFalse(results[0].sensorContactSupported)
        XCTAssertFalse(results[1].sensorContact)
        XCTAssertFalse(results[1].sensorContactSupported)
    }

    // GIVEN BLE HR Service client receives data
    // WHEN Energy Expended field is present
    // THEN correct energy value is emitted
    func testEnergyExpended() async throws {
        let characteristic = CBUUID(string: "2a37")
        let stream = bleHrClient.observeHrNotifications(true)
        let task = Task { try await self.collect(2, from: stream) }

        try await Task.sleep(nanoseconds: 20_000_000)

        bleHrClient.processServiceData(characteristic, data: Data([0x09, 0x00, 0x00, 0xFF, 0xFF]), err: 0)
        bleHrClient.processServiceData(characteristic, data: Data([0x08, 0x00, 0x7F, 0x80]), err: 0)

        let results = try await task.value

        XCTAssertEqual(65535, results[0].energy)
        XCTAssertEqual(32895, results[1].energy)
    }

    // GIVEN BLE HR Service client receives data
    // WHEN RR-Interval field is present
    // THEN correct rr values are emitted
    func testRRinterval() async throws {
        let characteristic = CBUUID(string: "2a37")
        let stream = bleHrClient.observeHrNotifications(true)
        let task = Task { try await self.collect(3, from: stream) }

        try await Task.sleep(nanoseconds: 20_000_000)

        bleHrClient.processServiceData(characteristic, data: Data([0x10, 0x00, 0xFF, 0xFF]), err: 0)
        bleHrClient.processServiceData(characteristic, data: Data([0x11, 0x00, 0x00, 0xFF, 0xFF, 0x7F, 0x80]), err: 0)
        bleHrClient.processServiceData(characteristic, data: Data([0x10, 0x00, 0x00, 0x00]), err: 0)

        let results = try await task.value

        XCTAssertEqual(3, results.count)

        XCTAssertEqual(0, results[0].hr)
        XCTAssertEqual(1, results[0].rrs.count)
        XCTAssertEqual(1, results[0].rrsMs.count)
        XCTAssertTrue(results[0].rrPresent)
        XCTAssertEqual(65535, results[0].rrs[0])
        XCTAssertEqual(63999, results[0].rrsMs[0])

        XCTAssertEqual(0, results[1].hr)
        XCTAssertEqual(2, results[1].rrs.count)
        XCTAssertEqual(2, results[1].rrsMs.count)
        XCTAssertTrue(results[1].rrPresent)
        XCTAssertEqual(65535, results[1].rrs[0])
        XCTAssertEqual(63999, results[1].rrsMs[0])
        XCTAssertEqual(32895, results[1].rrs[1])
        XCTAssertEqual(32124, results[1].rrsMs[1])

        XCTAssertEqual(0, results[2].hr)
        XCTAssertEqual(1, results[2].rrs.count)
        XCTAssertEqual(1, results[2].rrsMs.count)
        XCTAssertTrue(results[2].rrPresent)
        XCTAssertEqual(0, results[2].rrs[0])
        XCTAssertEqual(0, results[2].rrsMs[0])
    }
}

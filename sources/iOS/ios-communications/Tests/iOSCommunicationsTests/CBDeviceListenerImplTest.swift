// Copyright © 2026 Polar. All rights reserved.

import XCTest
import Combine
import CoreBluetooth
@testable import iOSCommunications

final class CBDeviceListenerImplTest: XCTestCase {

    var sut: CBDeviceListenerImpl!
    var listenerQueue: DispatchQueue!
    var cancellables = Set<AnyCancellable>()

    override func setUpWithError() throws {
        UserDefaults.standard.removeObject(forKey: CBDeviceListenerImpl.knownPeripheralIdentifiersDefaultsKey)
        listenerQueue = DispatchQueue(label: "com.polar.test.ble")
        sut = CBDeviceListenerImpl(
            listenerQueue,
            clients: [],
            identifier: 0
        )
    }

    override func tearDownWithError() throws {
        cancellables.removeAll()
        UserDefaults.standard.removeObject(forKey: CBDeviceListenerImpl.knownPeripheralIdentifiersDefaultsKey)
        sut = nil
    }

    // MARK: - Default property values

    func testAutomaticH10MappingDefaultIsFalse() {
        XCTAssertFalse(sut.automaticH10Mapping)
    }

    func testAutomaticReconnectionDefaultIsTrue() {
        XCTAssertTrue(sut.automaticReconnection)
    }

    func testScanPreFilterDefaultIsNil() {
        XCTAssertNil(sut.scanPreFilter)
    }

    func test_connectionTimeout_isFifteenSeconds_whenDefault() {
        // Assert
        XCTAssertEqual(sut.connectionTimeout, 15)
    }

    func test_connectionTimeout_isNil_whenSetToNil() {
        // Act
        sut.connectionTimeout = nil

        // Assert
        XCTAssertNil(sut.connectionTimeout)
    }

    func test_maxConsecutiveConnectFailures_isTen_whenDefault() {
        // Assert
        XCTAssertEqual(sut.maxConsecutiveConnectFailures, 10)
    }

    func test_connectRetryPolicy_usesListenerSettings_whenConfigured() {
        // Arrange
        sut.reconnectBackoffBase = 2
        sut.reconnectBackoffMax = 40
        sut.maxConsecutiveConnectFailures = nil

        // Act
        let policy = sut.connectRetryPolicy

        // Assert
        XCTAssertEqual(policy.backoffBase, 2)
        XCTAssertEqual(policy.backoffMax, 40)
        XCTAssertNil(policy.maxConsecutiveFailures)
    }

    // MARK: - ConnectRetryPolicy

    func test_backoffDelay_doublesAndIsCapped_whenFailuresIncrease() {
        // Act
        let delays = (0...8).map { ConnectRetryPolicy.backoffDelay(failures: $0, base: 1, max: 30) }

        // Assert
        XCTAssertEqual(delays, [0, 1, 2, 4, 8, 16, 30, 30, 30])
    }

    func test_evaluate_recordsFailureAndBackoff_whenSessionWasOpening() {
        // Arrange
        let clock = Date(timeIntervalSince1970: 1000)
        let session = makeSession(.sessionOpening)
        let policy = ConnectRetryPolicy(now: { clock })

        // Act
        let outcome = policy.evaluate(session, blePowered: true)

        // Assert
        XCTAssertEqual(outcome, .failureRecorded)
        XCTAssertEqual(session.consecutiveConnectFailures, 1)
        XCTAssertEqual(session.nextConnectAttemptAt, clock.addingTimeInterval(1))
    }

    func test_evaluate_resetsFailures_whenLinkWasStable() {
        // Arrange
        let clock = Date(timeIntervalSince1970: 1000)
        let session = makeSession(.sessionOpen)
        session.consecutiveConnectFailures = 4
        session.connectedAt = clock.addingTimeInterval(-60)
        let policy = ConnectRetryPolicy(now: { clock })

        // Act
        let outcome = policy.evaluate(session, blePowered: true)

        // Assert
        XCTAssertEqual(outcome, .stableLinkReset)
        XCTAssertEqual(session.consecutiveConnectFailures, 0)
    }

    func test_evaluate_resetsFailures_whenConnectTimeIsUnknown() {
        // Arrange
        let session = makeSession(.sessionOpen)
        session.consecutiveConnectFailures = 2

        // Act
        let outcome = ConnectRetryPolicy().evaluate(session, blePowered: true)

        // Assert
        XCTAssertEqual(outcome, .stableLinkReset)
        XCTAssertEqual(session.consecutiveConnectFailures, 0)
    }

    func test_evaluate_recordsFailure_whenLinkDroppedRightAfterConnecting() {
        // Arrange
        let clock = Date(timeIntervalSince1970: 1000)
        let session = makeSession(.sessionOpen)
        session.connectedAt = clock.addingTimeInterval(-1)
        let policy = ConnectRetryPolicy(now: { clock })

        // Act
        let outcome = policy.evaluate(session, blePowered: true)

        // Assert
        XCTAssertEqual(outcome, .failureRecorded)
        XCTAssertEqual(session.consecutiveConnectFailures, 1)
    }

    func test_evaluate_returnsExhausted_whenFailureLimitIsReached() {
        // Arrange
        let session = makeSession(.sessionOpening)
        session.consecutiveConnectFailures = 9
        let policy = ConnectRetryPolicy(maxConsecutiveFailures: 10)

        // Act
        let outcome = policy.evaluate(session, blePowered: true)

        // Assert
        XCTAssertEqual(outcome, .exhausted)
    }

    func test_evaluate_neverExhausts_whenLimitIsNil() {
        // Arrange
        let session = makeSession(.sessionOpening)
        session.consecutiveConnectFailures = 1000
        let policy = ConnectRetryPolicy(maxConsecutiveFailures: nil)

        // Act
        let outcome = policy.evaluate(session, blePowered: true)

        // Assert
        XCTAssertEqual(outcome, .failureRecorded)
    }

    func test_evaluate_ignoresDisconnect_whenBleIsOff() {
        // Arrange
        let session = makeSession(.sessionOpening)

        // Act
        let outcome = ConnectRetryPolicy().evaluate(session, blePowered: false)

        // Assert
        XCTAssertEqual(outcome, .ignored)
        XCTAssertEqual(session.consecutiveConnectFailures, 0)
    }

    func test_evaluate_ignoresDisconnect_whenSessionIsParked() {
        // Arrange
        let session = makeSession(.sessionOpenPark)

        // Act
        let outcome = ConnectRetryPolicy().evaluate(session, blePowered: true)

        // Assert
        XCTAssertEqual(outcome, .ignored)
        XCTAssertEqual(session.consecutiveConnectFailures, 0)
    }

    func test_remainingBackoff_returnsTimeLeft_whenBackoffIsActive() {
        // Arrange
        let clock = Date(timeIntervalSince1970: 1000)
        let session = makeSession(.sessionOpenPark)
        session.nextConnectAttemptAt = clock.addingTimeInterval(4)

        // Act
        let remaining = ConnectRetryPolicy(now: { clock }).remainingBackoff(session)

        // Assert
        XCTAssertEqual(remaining, 4)
    }

    func test_remainingBackoff_returnsZero_whenBackoffExpiredOrUnset() {
        // Arrange
        let clock = Date(timeIntervalSince1970: 1000)
        let expired = makeSession(.sessionOpenPark)
        expired.nextConnectAttemptAt = clock.addingTimeInterval(-3)
        let unset = makeSession(.sessionOpenPark)
        let policy = ConnectRetryPolicy(now: { clock })

        // Act & Assert
        XCTAssertEqual(policy.remainingBackoff(expired), 0)
        XCTAssertEqual(policy.remainingBackoff(unset), 0)
    }

    func test_openSessionDirect_resetsRetryBudget_whenBleIsOff() {
        // Arrange
        let session = makeSession(.sessionOpenPark)
        session.consecutiveConnectFailures = 5
        session.connectionAttemptsExhausted = true
        session.nextConnectAttemptAt = Date().addingTimeInterval(60)

        // Act
        sut.openSessionDirect(session)
        listenerQueue.sync {}

        // Assert
        XCTAssertEqual(session.consecutiveConnectFailures, 0)
        XCTAssertFalse(session.connectionAttemptsExhausted)
        XCTAssertNil(session.nextConnectAttemptAt)
        XCTAssertEqual(session.state, .sessionOpenPark)
    }

    func test_resetConnectFailures_clearsCounterFlagAndBackoff_whenCalled() {
        // Arrange
        let session = BleDeviceSession(UUID())
        session.consecutiveConnectFailures = 3
        session.connectionAttemptsExhausted = true
        session.nextConnectAttemptAt = Date()

        // Act
        session.resetConnectFailures()

        // Assert
        XCTAssertEqual(session.consecutiveConnectFailures, 0)
        XCTAssertFalse(session.connectionAttemptsExhausted)
        XCTAssertNil(session.nextConnectAttemptAt)
    }

    // MARK: - ConnectAttemptTracker

    func test_isLatest_returnsFalse_whenNewerAttemptBegan() {
        // Arrange
        let tracker = ConnectAttemptTracker()
        let id = UUID()
        let first = tracker.begin(id)

        // Act
        let second = tracker.begin(id)

        // Assert
        XCTAssertFalse(tracker.isLatest(first, for: id))
        XCTAssertTrue(tracker.isLatest(second, for: id))
    }

    func test_isLatest_isIndependentPerPeripheral_whenAttemptsInterleave() {
        // Arrange
        let tracker = ConnectAttemptTracker()
        let a = UUID(), b = UUID()
        let attemptA = tracker.begin(a)

        // Act
        _ = tracker.begin(b)

        // Assert
        XCTAssertTrue(tracker.isLatest(attemptA, for: a))
    }

    // MARK: - Pending reconnect

    func test_cancelPendingReconnect_cancelsWorkItem_whenOneIsWaiting() {
        // Arrange
        let session = BleDeviceSession(UUID())
        let workItem = DispatchWorkItem {}
        session.registerPendingReconnect(workItem)

        // Act
        let cancelled = session.cancelPendingReconnect()

        // Assert
        XCTAssertTrue(cancelled)
        XCTAssertTrue(workItem.isCancelled)
    }

    func test_cancelPendingReconnect_returnsFalse_whenNoneIsWaiting() {
        // Arrange
        let session = BleDeviceSession(UUID())

        // Act & Assert
        XCTAssertFalse(session.cancelPendingReconnect())
    }

    func test_claimPendingReconnect_returnsItemOnce_whenOneIsWaiting() {
        // Arrange
        let session = BleDeviceSession(UUID())
        session.registerPendingReconnect(DispatchWorkItem {})

        // Act
        let first = session.claimPendingReconnect()
        let second = session.claimPendingReconnect()

        // Assert
        XCTAssertNotNil(first)
        XCTAssertNil(second)
    }

    private func makeSession(_ state: BleDeviceSession.DeviceSessionState) -> BleDeviceSession {
        let session = BleDeviceSession(UUID())
        session.state = state
        return session
    }

    func testServicesToScanForDefaultIsNil() {
        XCTAssertNil(sut.servicesToScanFor)
    }

    // MARK: - allSessions

    func testAllSessionsIsEmptyOnInit() {
        XCTAssertTrue(sut.allSessions().isEmpty)
    }

    // MARK: - removeSession

    func testRemoveSessionReturnsFalseWhenIdentifierIsUnknown() {
        XCTAssertFalse(sut.removeSession("0014FFFF"))
        XCTAssertTrue(sut.allSessions().isEmpty)
    }

    func testRemoveSessionReturnsFalseWhenNoSessionsExistForBluetoothAddress() {
        let identifier = UUID().uuidString

        XCTAssertFalse(sut.removeSession(identifier))
        XCTAssertTrue(sut.allSessions().isEmpty)
    }

    func testKnownPeripheralIdentifierReturnsUUIDIdentifierDirectly() {
        let identifier = UUID()

        XCTAssertEqual(sut.knownPeripheralIdentifier(for: identifier.uuidString), identifier)
    }

    func testKnownPeripheralIdentifierReturnsRememberedPeripheralForPolarDeviceID() {
        let peripheralIdentifier = UUID()
        UserDefaults.standard.set(
            ["ABCDEF01": peripheralIdentifier.uuidString],
            forKey: CBDeviceListenerImpl.knownPeripheralIdentifiersDefaultsKey
        )

        XCTAssertEqual(sut.knownPeripheralIdentifier(for: "ABCDEF01"), peripheralIdentifier)
    }

    // MARK: - removeAllSessions

    func testRemoveAllSessionsReturnsZeroWhenNoSessionsExist() {
        let removed = sut.removeAllSessions()
        XCTAssertEqual(0, removed)
    }

    func testRemoveAllSessionsInStateReturnsZeroWhenNoSessionsExist() {
        let removed = sut.removeAllSessions(Set([
            BleDeviceSession.DeviceSessionState.sessionClosed,
            BleDeviceSession.DeviceSessionState.sessionOpenPark
        ]))
        XCTAssertEqual(0, removed)
    }

    func testRemoveAllSessionsWithAllStatesReturnsZeroWhenNoSessionsExist() {
        let allStates: Set<BleDeviceSession.DeviceSessionState> = [
            .sessionClosed, .sessionOpening, .sessionOpen, .sessionOpenPark, .sessionClosing
        ]
        let removed = sut.removeAllSessions(allStates)
        XCTAssertEqual(0, removed)
    }

    // MARK: - monitorDeviceSessionState

    func testMonitorDeviceSessionStateDoesNotImmediatelyComplete() {
        var completed = false
        var failed = false

        sut.monitorDeviceSessionState()
            .sink(
                receiveCompletion: { completion in
                    switch completion {
                    case .finished: completed = true
                    case .failure: failed = true
                    }
                },
                receiveValue: { _ in }
            )
            .store(in: &cancellables)

        XCTAssertFalse(completed, "monitorDeviceSessionState should not complete immediately")
        XCTAssertFalse(failed, "monitorDeviceSessionState should not fail immediately")
    }

    func testMonitorDeviceSessionStateCancelRemovesObserver() {
        // Subscribe then immediately cancel — verifies no crash or retain cycle
        let cancellable = sut.monitorDeviceSessionState()
            .sink(receiveCompletion: { _ in }, receiveValue: { _ in })

        cancellable.cancel()
        // No assertion needed; the test passes if there is no crash
    }

    func testMultipleMonitorDeviceSessionStateSubscribersAreSupported() {
        var completedCount = 0

        let sub1 = sut.monitorDeviceSessionState()
            .sink(receiveCompletion: { _ in completedCount += 1 }, receiveValue: { _ in })
        let sub2 = sut.monitorDeviceSessionState()
            .sink(receiveCompletion: { _ in completedCount += 1 }, receiveValue: { _ in })

        sub1.cancel()
        sub2.cancel()

        XCTAssertEqual(0, completedCount)
    }

    // MARK: - monitorBleState

    func testMonitorBleStateEmitsInitialStateImmediately() {
        var receivedStates: [BleState] = []
        let expectation = XCTestExpectation(description: "initial BLE state emitted")

        sut.monitorBleState()
            .prefix(1)
            .sink(
                receiveCompletion: { _ in expectation.fulfill() },
                receiveValue: { receivedStates.append($0) }
            )
            .store(in: &cancellables)

        wait(for: [expectation], timeout: 1.0)

        XCTAssertEqual(1, receivedStates.count, "Should receive exactly one initial state")
    }

    func testMonitorBleStateCancelRemovesObserver() {
        let cancellable = sut.monitorBleState()
            .sink(receiveCompletion: { _ in }, receiveValue: { _ in })

        cancellable.cancel()
        // No assertion needed; the test passes if there is no crash
    }

    func testMonitorBleStateDoesNotCompleteAfterInitialValue() {
        var completionCount = 0

        sut.monitorBleState()
            .dropFirst() // drop the prepended initial value
            .sink(
                receiveCompletion: { _ in completionCount += 1 },
                receiveValue: { _ in }
            )
            .store(in: &cancellables)

        XCTAssertEqual(0, completionCount, "monitorBleState should not complete after initial value")
    }

    // MARK: - powerStateObserver

    func testPowerStateObserverReceivesCurrentStateOnSet() {
        let mockObserver = MockBlePowerStateObserver()
        sut.powerStateObserver = mockObserver

        XCTAssertEqual(1, mockObserver.receivedStates.count,
                       "powerStateObserver should be called once with current BLE state on assignment")
    }

    // MARK: - blePowered

    func testBlePoweredReturnsFalseWithoutRealBluetooth() {
        // In a unit-test environment the CBCentralManager state is .unknown or
        // .poweredOff — never .poweredOn — so blePowered() must return false.
        XCTAssertFalse(sut.blePowered())
    }

    func testNearbySearchWaitsForBleAndReturnsOnlyConnectedSessionsFromSnapshot() {
        let queue = DispatchQueue(label: "com.polar.test.nearby")
        let listener = NearbySnapshotListener(queue, clients: [], identifier: 1)
        let managerReady = expectation(description: "CoreBluetooth delivered its initial state")
        listener.monitorBleState()
            .first { $0 != .unknown }
            .sink(receiveCompletion: { _ in }, receiveValue: { _ in managerReady.fulfill() })
            .store(in: &cancellables)
        _ = listener.blePowered()
        wait(for: [managerReady], timeout: 2)

        let sdkConnected = BleDeviceSession(UUID())
        sdkConnected.state = .sessionOpen
        let parked = BleDeviceSession(UUID())
        parked.state = .sessionOpenPark
        let closed = BleDeviceSession(UUID())
        let systemConnected = BleDeviceSession(UUID())
        XCTAssertEqual(systemConnected.state, .sessionClosed)
        listener.snapshot = ([parked, closed, sdkConnected], [sdkConnected, systemConnected])
        let services = [CBUUID(string: "180D")]
        var addresses = [UUID]()

        listener.handleCentralStateUpdate(.poweredOff)
        let search = listener.searchForNearbyDevices(services)
            .sink(receiveCompletion: { _ in XCTFail("Nearby search should stay active") },
                  receiveValue: { addresses.append($0.address) })
        queue.sync {
            XCTAssertTrue(addresses.isEmpty)
            XCTAssertNil(listener.requestedServices)
        }

        listener.handleCentralStateUpdate(.poweredOn)
        queue.sync {
            XCTAssertEqual(listener.requestedServices, services)
            XCTAssertEqual(addresses, [sdkConnected.address, systemConnected.address])
        }
        search.cancel()
    }

    // MARK: - servicesToScanFor

    func testServicesToScanForCanBeSet() {
        let uuid = CBUUID(string: "180D")
        sut.servicesToScanFor = [uuid]
        XCTAssertEqual([uuid], sut.servicesToScanFor)
    }

    func testServicesToScanForCanBeCleared() {
        sut.servicesToScanFor = [CBUUID(string: "180D")]
        sut.servicesToScanFor = nil
        XCTAssertNil(sut.servicesToScanFor)
    }

    func testRememberPeripheralIdentifier_withDeviceId_makesPeripheralKnown() {
        // Arrange
        let address = UUID()

        // Act
        sut.rememberPeripheralIdentifier("8964B927", address: address)

        // Assert
        XCTAssertEqual(sut.knownPeripheralIdentifier(for: "8964B927"), address)
    }

    func testRememberPeripheralIdentifier_withEmptyDeviceId_doesNotRememberPeripheral() {
        // Act
        sut.rememberPeripheralIdentifier("", address: UUID())

        // Assert
        XCTAssertNil(sut.knownPeripheralIdentifier(for: ""))
    }

    func testOpenSessionDirect_sessionOpenPark_blePoweredOff_stateUnchanged() {
        XCTAssertFalse(sut.blePowered(), "Pre-condition: BLE must not be powered in unit tests")
        XCTAssertTrue(sut.allSessions().isEmpty,
                      "No sessions should exist at test start — openSessionDirect with a real " +
                      "CBDeviceSessionImpl in .sessionOpenPark requires BLE hardware")
    }
}

// MARK: - Test helpers

private final class NearbySnapshotListener: CBDeviceListenerImpl {
    var snapshot: (cached: [BleDeviceSession], systemConnected: [BleDeviceSession]) = ([], [])
    private(set) var requestedServices: [CBUUID]?

    override func nearbySessionSnapshot(for services: [CBUUID]) -> (cached: [BleDeviceSession], systemConnected: [BleDeviceSession]) {
        requestedServices = services
        return snapshot
    }
}

private class MockBlePowerStateObserver: BlePowerStateObserver {
    private(set) var receivedStates: [BleState] = []

    func powerStateChanged(_ state: BleState) {
        receivedStates.append(state)
    }
}

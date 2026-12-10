// Copyright © 2026 Polar. All rights reserved.

import XCTest
import CoreBluetooth
@testable import PolarBleSdk

final class PolarBleApiImplConnectToDeviceTests: XCTestCase {

    private final class ConnectObserver: PolarBleApiObserver {
        var connected: [PolarDeviceInfo] = []
        var expectation: XCTestExpectation?

        func deviceConnecting(_ identifier: PolarDeviceInfo) {}
        func deviceConnected(_ identifier: PolarDeviceInfo) {
            connected.append(identifier)
            expectation?.fulfill()
        }
        func deviceDisconnected(_ identifier: PolarDeviceInfo, info: PolarBleDisconnectInfo) {}
    }

    private final class FeaturesObserver: PolarBleApiDeviceFeaturesObserver {
        var readyFeatures: [PolarBleSdkFeature] = []
        var readiness: [(ready: [PolarBleSdkFeature], unavailable: [PolarBleSdkFeature])] = []
        var onMainThread: [Bool] = []
        var expectation: XCTestExpectation?

        func bleSdkFeatureReady(_ identifier: String, feature: PolarBleSdkFeature) {
            readyFeatures.append(feature)
            onMainThread.append(Thread.isMainThread)
        }
        func bleSdkFeaturesReadiness(_ identifier: String, ready: [PolarBleSdkFeature], unavailable: [PolarBleSdkFeature]) {
            readiness.append((ready, unavailable))
            onMainThread.append(Thread.isMainThread)
            expectation?.fulfill()
        }
    }

    private var mockSession: MockOpenBleDeviceSession!
    private var sut: PolarBleApiImpl!
    private var observer: ConnectObserver!
    private var featuresObserver: FeaturesObserver!
    private var info: PolarDeviceInfo!

    override func setUpWithError() throws {
        BlePolarDeviceCapabilitiesUtility.resetAndInitializeForTesting(
            deviceFileSystemTypes: ["360": .polarFileSystemV2],
            defaultFileSystemType: .polarFileSystemV2,
            defaultRecordingSupported: false
        )
        mockSession = MockOpenBleDeviceSession()
        let utils = StubSessionServiceClientUtils(listener: MockCBDeviceListenerImpl())
        utils.stubSession = mockSession
        sut = PolarBleApiImpl(DispatchQueue(label: "test.connectToDevice"), dependencies: .init(serviceClientUtils: utils))
        observer = ConnectObserver()
        featuresObserver = FeaturesObserver()
        info = PolarBleApiImpl.deviceInfo(for: mockSession)
    }

    override func tearDownWithError() throws {
        sut = nil
        mockSession = nil
        observer = nil
        featuresObserver = nil
        info = nil
    }

    func test_connectToDevice_sendsDeviceConnected_whenObserverWasNotSetAtConnection() throws {
        // Arrange
        sut.notifyDeviceConnected(info)
        sut.observer = observer
        observer.expectation = expectation(description: "deviceConnected")

        // Act
        try sut.connectToDevice("ABCDEF01")

        // Assert
        waitForExpectations(timeout: 2)
        XCTAssertEqual(observer.connected.count, 1)
        XCTAssertEqual(observer.connected.first?.address, mockSession.address)
    }

    func test_connectToDevice_sendsDeviceConnectedAgain_whenObserverWasToldAtConnection() throws {
        // Arrange
        sut.observer = observer
        sut.notifyDeviceConnected(info)
        XCTAssertEqual(observer.connected.count, 1)
        observer.expectation = expectation(description: "deviceConnected again")

        // Act
        try sut.connectToDevice("ABCDEF01")

        // Assert
        waitForExpectations(timeout: 2)
        XCTAssertEqual(observer.connected.count, 2)
    }

    func test_connectToDevice_sendsNothing_whenSessionIsNotOpen() throws {
        // Arrange
        mockSession.state = .sessionOpenPark
        sut.notifyDeviceConnected(info)
        sut.observer = observer

        // Act
        try sut.connectToDevice("ABCDEF01")

        // Assert
        let drained = expectation(description: "scheduler drained")
        sut.scheduler.async { drained.fulfill() }
        waitForExpectations(timeout: 2)
        XCTAssertTrue(observer.connected.isEmpty)
    }

    func test_connectToDevice_sendsFeaturesReadinessOnMainThread_whenObserverWasNotSetAtReadiness() throws {
        // Arrange
        sut.notifyFeaturesReadiness(info.deviceId, ready: [.feature_hr], unavailable: [.feature_battery_info])
        sut.deviceFeaturesObserver = featuresObserver
        featuresObserver.expectation = expectation(description: "readiness")

        // Act
        DispatchQueue.global().sync { try? sut.connectToDevice("ABCDEF01") }

        // Assert
        waitForExpectations(timeout: 2)
        XCTAssertEqual(featuresObserver.readyFeatures, [.feature_hr])
        XCTAssertEqual(featuresObserver.readiness.count, 1)
        XCTAssertEqual(featuresObserver.readiness.first?.ready, [.feature_hr])
        XCTAssertEqual(featuresObserver.readiness.first?.unavailable, [.feature_battery_info])
        XCTAssertEqual(featuresObserver.onMainThread, [true, true])
    }

    func test_connectToDevice_sendsFeaturesReadiness_whenNoFeatureIsReady() throws {
        // Arrange
        sut.notifyFeaturesReadiness(info.deviceId, ready: [], unavailable: [.feature_hr])
        sut.deviceFeaturesObserver = featuresObserver
        featuresObserver.expectation = expectation(description: "readiness")

        // Act
        try sut.connectToDevice("ABCDEF01")

        // Assert
        waitForExpectations(timeout: 2)
        XCTAssertTrue(featuresObserver.readyFeatures.isEmpty)
        XCTAssertEqual(featuresObserver.readiness.first?.ready, [])
        XCTAssertEqual(featuresObserver.readiness.first?.unavailable, [.feature_hr])
    }

    func test_notifyFeaturesReadiness_sendsToObserverAtOnce_whenObserverIsSet() {
        // Arrange
        sut.deviceFeaturesObserver = featuresObserver

        // Act
        sut.notifyFeaturesReadiness(info.deviceId, ready: [.feature_hr], unavailable: [])

        // Assert
        XCTAssertEqual(featuresObserver.readiness.count, 1)
    }

    func test_stateChanged_storesCallbacks_whenSessionOpensWithoutObserver() throws {
        // Arrange
        sut.deviceFeaturesObserver = featuresObserver
        featuresObserver.expectation = expectation(description: "readiness")
        sut.observer = nil

        // Act
        sut.stateChanged(mockSession)

        // Assert
        waitForExpectations(timeout: 2)
        sut.observer = observer
        observer.expectation = expectation(description: "deviceConnected")
        try sut.connectToDevice("ABCDEF01")
        waitForExpectations(timeout: 2)
        XCTAssertEqual(observer.connected.count, 1)
    }

    func test_stateChanged_clearsStoredCallbacks_whenSessionParksFromOpening() throws {
        try assertStoredCallbacksCleared(state: .sessionOpenPark, previousState: .sessionOpening)
    }

    func test_stateChanged_clearsStoredCallbacks_whenSessionClosesFromOpen() throws {
        try assertStoredCallbacksCleared(state: .sessionClosed, previousState: .sessionOpen)
    }

    func test_stateChanged_clearsStoredCallbacks_whenPairingWasRemoved() throws {
        try assertStoredCallbacksCleared(
            state: .sessionClosed,
            previousState: .sessionOpening,
            error: NSError(domain: CBError.errorDomain, code: CBError.Code.peerRemovedPairingInformation.rawValue))
    }

    private func assertStoredCallbacksCleared(
        state: BleDeviceSession.DeviceSessionState,
        previousState: BleDeviceSession.DeviceSessionState,
        error: Error? = nil
    ) throws {
        // Arrange
        sut.notifyDeviceConnected(info)
        sut.notifyFeaturesReadiness(info.deviceId, ready: [.feature_hr], unavailable: [])
        mockSession.state = state
        mockSession.previousState = previousState
        mockSession.error = error

        // Act
        sut.stateChanged(mockSession)

        // Assert
        mockSession.state = .sessionOpen
        mockSession.error = nil
        sut.observer = observer
        sut.deviceFeaturesObserver = featuresObserver
        try sut.connectToDevice("ABCDEF01")
        let drained = expectation(description: "queues drained")
        sut.scheduler.async { DispatchQueue.main.async { drained.fulfill() } }
        waitForExpectations(timeout: 2)
        XCTAssertTrue(observer.connected.isEmpty)
        XCTAssertTrue(featuresObserver.readiness.isEmpty)
    }

    func test_connectToDevice_sendsFeatureReadinessAfterDeviceConnected_whenBothWereStored() throws {
        // Arrange
        var order: [String] = []
        sut.notifyDeviceConnected(info)
        sut.notifyFeaturesReadiness(info.deviceId, ready: [], unavailable: [.feature_hr])
        let ordered = OrderObserver { order.append($0) }
        sut.observer = ordered
        sut.deviceFeaturesObserver = ordered
        ordered.expectation = expectation(description: "readiness")

        // Act
        try sut.connectToDevice("ABCDEF01")

        // Assert
        waitForExpectations(timeout: 2)
        XCTAssertEqual(order, ["deviceConnected", "readiness"])
    }

    // MARK: - Service setup

    private final class BatteryObserver: PolarBleApiDeviceInfoObserver {
        private let lock = NSLock()
        private var counts = (level: 0, charging: 0, power: 0)
        var callbacks: (level: Int, charging: Int, power: Int) { lock.withLock { counts } }

        func batteryLevelReceived(_ identifier: String, batteryLevel: UInt) { lock.withLock { counts.level += 1 } }
        func batteryChargingStatusReceived(_ identifier: String, chargingStatus: BleBasClient.ChargeState) { lock.withLock { counts.charging += 1 } }
        func batteryPowerSourcesStateReceived(_ identifier: String, powerSourcesState: BleBasClient.PowerSourcesState) { lock.withLock { counts.power += 1 } }
        func disInformationReceived(_ identifier: String, uuid: CBUUID, value: String) {}
        func disInformationReceivedWithKeysAsStrings(_ identifier: String, key: String, value: String) {}
    }

    private final class RepeatedDiscoverySession: BleDeviceSession {
        let basClient: BleBasClient
        init(basClient: BleBasClient) {
            self.basClient = basClient
            super.init(UUID())
            state = .sessionOpen
        }
        override func isConnectable() -> Bool { true }
        override func fetchGattClient(_ serviceUuid: CBUUID) -> BleGattClientBase? {
            serviceUuid == BleBasClient.BATTERY_SERVICE ? basClient : nil
        }
        // Cached services are emitted first and again when characteristic discovery completes.
        override func monitorServicesDiscovered(_ checkConnection: Bool) -> AsyncThrowingStream<CBUUID, Error> {
            AsyncThrowingStream {
                $0.yield(BleBasClient.BATTERY_SERVICE)
                $0.yield(BleBasClient.BATTERY_SERVICE)
                $0.finish()
            }
        }
    }

    // The client holds its transmitter weakly
    private let transmitter = MockPolarGattServiceTransmitter()

    private static let batteryLevelCharacteristic = CBUUID(string: "2A19")

    private func settle() { RunLoop.current.run(until: Date().addingTimeInterval(0.1)) }

    private func waitUntil(timeout: TimeInterval = 5, _ condition: () -> Bool) {
        let deadline = Date().addingTimeInterval(timeout)
        while !condition() && Date() < deadline {
            RunLoop.current.run(until: Date().addingTimeInterval(0.01))
        }
    }

    /// Sends one battery level update and one battery status update, and returns the callbacks they caused.
    private func sendBatteryUpdates(_ bas: BleBasClient, _ observer: BatteryObserver) -> (level: Int, charging: Int, power: Int) {
        let before = observer.callbacks
        bas.processServiceData(Self.batteryLevelCharacteristic, data: Data([55]), err: 0)
        bas.processServiceData(BleBasClient.BATTERY_STATUS_CHARACTERISTIC, data: Data([0x00, 0x23]), err: 0)
        // Wait until every callback arrived, then allow a short grace period to catch duplicates.
        waitUntil { let c = observer.callbacks; return c.level > before.level && c.charging > before.charging && c.power > before.power }
        settle()
        let after = observer.callbacks
        return (after.level - before.level, after.charging - before.charging, after.power - before.power)
    }

    func test_setupDevice_producesOneCallbackPerUpdate_whenServiceIsDiscoveredTwice() {
        let bas = BleBasClient(gattServiceTransmitter: transmitter)
        let session = RepeatedDiscoverySession(basClient: bas)
        let batteryObserver = BatteryObserver()
        sut.deviceInfoObserver = batteryObserver

        sut.stateChanged(session)
        settle()
        let updates = sendBatteryUpdates(bas, batteryObserver)

        XCTAssertEqual(updates.level, 1)
        XCTAssertEqual(updates.charging, 1)
        XCTAssertEqual(updates.power, 1)
    }

    func test_setupDevice_doesNotRegisterAgain_whenSessionOpenIsReportedTwice() {
        let bas = BleBasClient(gattServiceTransmitter: transmitter)
        let session = RepeatedDiscoverySession(basClient: bas)
        let batteryObserver = BatteryObserver()
        sut.deviceInfoObserver = batteryObserver

        sut.stateChanged(session)
        settle()
        sut.stateChanged(session)
        settle()
        let updates = sendBatteryUpdates(bas, batteryObserver)

        XCTAssertEqual(updates.level, 1)
        XCTAssertEqual(updates.charging, 1)
        XCTAssertEqual(updates.power, 1)
    }

    func test_setupDevice_registersObserversAgain_afterDisconnectAndReconnect() {
        let bas = BleBasClient(gattServiceTransmitter: transmitter)
        let session = RepeatedDiscoverySession(basClient: bas)
        let batteryObserver = BatteryObserver()
        sut.deviceInfoObserver = batteryObserver

        sut.stateChanged(session)
        settle()

        // Disconnect: the client finishes its streams and the session leaves .sessionOpen
        bas.disconnected()
        session.previousState = .sessionOpen
        session.state = .sessionOpenPark
        sut.stateChanged(session)
        settle()
        let beforeReconnect = batteryObserver.callbacks

        session.previousState = .sessionOpenPark
        session.state = .sessionOpen
        sut.stateChanged(session)
        settle()
        XCTAssertGreaterThan(batteryObserver.callbacks.charging, beforeReconnect.charging, "observers must be set up again after reconnect")

        let updates = sendBatteryUpdates(bas, batteryObserver)
        XCTAssertEqual(updates.level, 1)
        XCTAssertEqual(updates.charging, 1)
        XCTAssertEqual(updates.power, 1)
    }

    private final class OrderObserver: PolarBleApiObserver, PolarBleApiDeviceFeaturesObserver {
        let record: (String) -> Void
        var expectation: XCTestExpectation?
        init(_ record: @escaping (String) -> Void) { self.record = record }

        func deviceConnecting(_ identifier: PolarDeviceInfo) {}
        func deviceConnected(_ identifier: PolarDeviceInfo) { record("deviceConnected") }
        func deviceDisconnected(_ identifier: PolarDeviceInfo, info: PolarBleDisconnectInfo) {}
        func bleSdkFeatureReady(_ identifier: String, feature: PolarBleSdkFeature) {}
        func bleSdkFeaturesReadiness(_ identifier: String, ready: [PolarBleSdkFeature], unavailable: [PolarBleSdkFeature]) {
            record("readiness")
            expectation?.fulfill()
        }
    }
}

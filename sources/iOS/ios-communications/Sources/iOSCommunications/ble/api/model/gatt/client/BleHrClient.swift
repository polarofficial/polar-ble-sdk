import Foundation
import CoreBluetooth
import Combine

public class BleHrClient: BleGattClientBase, @unchecked Sendable {
    public static let HR_SERVICE = CBUUID(string: "180D")
    private static let BODY_SENSOR_LOCATION = CBUUID(string: "2a38")
    static let HR_MEASUREMENT = CBUUID(string: "2a37")
    private static let NOTIFICATION_TIMEOUT_MS = 30_000

    /// A tuple representing a Heart Rate (HR) notification received over BLE.
    public typealias BleHrNotification = (hr: Int, sensorContact: Bool, sensorContactSupported: Bool, energy: Int, rrs: [Int], rrsMs: [Int], rrPresent: Bool)

    private let hrStreams = StreamContinuationList<BleHrNotification>()
    private let automaticallySubscribeToHrNotifications: Bool
    private let notificationQueue: DispatchQueue
    private let scheduleNotificationTimeout: (DispatchWorkItem) -> Void
    private let hrMeasurementNotifiable = AtomicBoolean(initialValue: false)
    private enum NotificationState {
        case unknown, off, enabling, on, disabling
        case failed(Error)
        case timedOut(Error)
    }
    private var notificationState: NotificationState = .unknown
    private var notificationWrite: AnyCancellable?
    private var notificationTimeout: DispatchWorkItem?
    private let notificationGeneration = AtomicInteger(initialValue: 0)
    private var onDemandStreams: [UUID: AsyncThrowingStream<BleHrNotification, Error>.Continuation] = [:]
    private var stopWaiters: [CheckedContinuation<Void, Error>] = []

    public convenience init(gattServiceTransmitter: BleAttributeTransportProtocol) {
        self.init(gattServiceTransmitter: gattServiceTransmitter, automaticallySubscribeToHrNotifications: true)
    }

    /// - Parameter scheduleNotificationTimeout: schedules the timeout of a notification request; the work item
    ///   must run on `notificationQueue`. By default it runs there after 30 seconds.
    init(gattServiceTransmitter: BleAttributeTransportProtocol, automaticallySubscribeToHrNotifications: Bool,
         notificationQueue: DispatchQueue = DispatchQueue(label: "BleHrClient.onDemandNotifications"),
         scheduleNotificationTimeout: ((DispatchWorkItem) -> Void)? = nil) {
        self.automaticallySubscribeToHrNotifications = automaticallySubscribeToHrNotifications
        self.notificationQueue = notificationQueue
        self.scheduleNotificationTimeout = scheduleNotificationTimeout ?? { timeout in
            notificationQueue.asyncAfter(deadline: .now() + .milliseconds(BleHrClient.NOTIFICATION_TIMEOUT_MS), execute: timeout)
        }
        super.init(serviceUuid: BleHrClient.HR_SERVICE, gattServiceTransmitter: gattServiceTransmitter)
        addCharacteristicRead(BleHrClient.BODY_SENSOR_LOCATION)
        if automaticallySubscribeToHrNotifications {
            automaticEnableNotificationsOnConnect(chr: BleHrClient.HR_MEASUREMENT, disableOnDisconnect: true)
        } else {
            addCharacteristic(BleHrClient.HR_MEASUREMENT)
        }
    }

    override func invalidateConnectionScope() {
        notificationGeneration.increment()
    }

    override public func disconnected() {
        invalidateConnectionScope()
        hrMeasurementNotifiable.set(false)
        notificationQueue.async {
            self.notificationWrite?.cancel()
            self.notificationWrite = nil
            self.notificationTimeout?.cancel()
            self.notificationTimeout = nil
            self.notificationState = .unknown
            self.finishOnDemandStreams(throwing: BleGattException.gattDisconnected)
            self.finishStopWaiters(.failure(BleGattException.gattDisconnected))
        }
        super.disconnected()
        hrStreams.finish(throwing: BleGattException.gattDisconnected)
    }

    override public func processCharacteristicDiscovered(_ characteristic: CBUUID, properties: UInt) {
        super.processCharacteristicDiscovered(characteristic, properties: properties)
        if characteristic == BleHrClient.HR_MEASUREMENT {
            let notificationProperties = CBCharacteristicProperties.notify.rawValue | CBCharacteristicProperties.indicate.rawValue
            hrMeasurementNotifiable.set((properties & notificationProperties) != 0)
        }
    }

    override public func setCharacteristicsDiscovered(_ value: Bool) {
        super.setCharacteristicsDiscovered(value)
        if value {
            reconcileNotificationsAfterDiscovery()
        }
    }

    override public func processServiceData(_ chr: CBUUID, data: Data, err: Int) {
        if chr.isEqual(BleHrClient.HR_MEASUREMENT) && err == 0 {
            let generation = notificationGeneration.get()
            // HR measurement requires at least 2 bytes: flags + one HR byte
            guard data.count >= 2 else {
                BleLogger.error("HR measurement data too short: \(data.count) bytes")
                return
            }
            var offset = 0
            let hrFormat = data[0] & 0x01
            let sensorContact = ((data[0] & 0x06) >> 1) == 0x03
            let contactSupported = (data[0] & 0x04) != 0
            let energyExpended = (data[0] & 0x08) >> 3
            let rrPresent = (data[0] & 0x10) >> 4
            // 16-bit HR format needs a third byte
            guard hrFormat == 0 || data.count >= 3 else {
                BleLogger.error("HR measurement data too short for 16-bit HR format: \(data.count) bytes")
                return
            }
            let hrValue = hrFormat == 1 ? (Int(data[1]) + (Int(data[2]) << 8)) : Int(data[1])
            offset = Int(hrFormat) + 2
            var energy = 0
            if energyExpended == 1 {
                guard offset + 2 <= data.count else {
                    BleLogger.error("HR measurement data too short for energy expended field: \(data.count) bytes")
                    return
                }
                energy = Int(data[offset]) + (Int(data[offset + 1]) << 8)
                offset += 2
            }
            var rrs = [Int]()
            var rrsMs = [Int]()
            if rrPresent == 1 {
                let len = data.count
                while offset + 1 < len {
                    let rrValueRaw = Int(data[offset]) | (Int(data[offset + 1]) << 8)
                    offset += 2
                    rrs.append(rrValueRaw)
                    rrsMs.append(BleHrClient.mapRr1024ToRrMs(rrsRaw: rrValueRaw))
                }
            }
            let notification: BleHrNotification = (hr: hrValue, sensorContact: sensorContact, sensorContactSupported: contactSupported,
                                                    energy: energy, rrs: rrs, rrsMs: rrsMs, rrPresent: rrPresent == 1)
            hrStreams.yield(notification)
            notificationQueue.async {
                guard self.notificationGeneration.get() == generation else { return }
                self.onDemandStreams.values.forEach { $0.yield(notification) }
            }
        }
    }

    private static func mapRr1024ToRrMs(rrsRaw: Int) -> Int {
        return Int(round((Float(rrsRaw) / 1024.0) * 1000.0))
    }

    /// AsyncThrowingStream for observing heart rate data from BLE HR Service.
    ///
    /// - Parameter checkConnection: if connection is checked on start of observation
    /// - Returns: AsyncThrowingStream of heart rate data
    public func observeHrNotifications(_ checkConnection: Bool) -> AsyncThrowingStream<BleHrNotification, Error> {
        if automaticallySubscribeToHrNotifications {
            return hrStreams.makeStream(transport: gattServiceTransmitter, checkConnection: checkConnection)
        }
        let generation = notificationGeneration.get()
        return AsyncThrowingStream { continuation in
            let id = UUID()
            continuation.onTermination = { [weak self] _ in
                self?.notificationQueue.async {
                    guard let self else { return }
                    self.onDemandStreams.removeValue(forKey: id)
                    self.reconcileNotifications()
                }
            }
            runOnConnection(generation, checkConnection: checkConnection, fail: { continuation.finish(throwing: $0) }) {
                self.onDemandStreams[id] = continuation
                self.reconcileNotifications()
            }
        }
    }

    /// Stop observing heart rate data from BLE HR Service.
    public func stopObserveHrNotifications(checkConnection: Bool) {
        BleLogger.trace("Stop observing HR")
        hrStreams.finish()
    }

    func isReadyForStreaming() -> Bool {
        if automaticallySubscribeToHrNotifications {
            return isCharacteristicNotificationEnabled(BleHrClient.HR_MEASUREMENT)
        }
        return isCharacteristicsDiscovered() && isCharacteristicAvailable(BleHrClient.HR_MEASUREMENT) && hrMeasurementNotifiable.get()
    }

    func reconcileNotificationsAfterDiscovery() {
        guard !automaticallySubscribeToHrNotifications, isReadyForStreaming() else { return }
        let generation = notificationGeneration.get()
        notificationQueue.async {
            guard self.notificationGeneration.get() == generation else { return }
            if case .on = self.notificationState {
                // Discovery ran again on this connection (for example after Service Changed). The subscription of
                // the invalidated characteristic is not kept, so request the notification state again.
                self.getNotificationCharacteristicState(BleHrClient.HR_MEASUREMENT)?.set(self.ATT_NOTIFY_OR_INDICATE_STATE_UNKNOWN)
                self.notificationState = .unknown
            }
            guard case .unknown = self.notificationState else { return }
            if self.onDemandStreams.isEmpty {
                self.writeNotification(enabled: false)
            } else {
                self.reconcileNotifications()
            }
        }
    }

    func stopOnDemandHrNotifications() async throws {
        let generation = notificationGeneration.get()
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            runOnConnection(generation, checkConnection: true, fail: { continuation.resume(throwing: $0) }) {
                self.finishOnDemandStreams()
                self.stopWaiters.append(continuation)
                self.reconcileNotifications()
            }
        }
    }

    /// Runs `work` on `notificationQueue` for the connection of `generation`. Calls `fail` instead when that
    /// connection ended, or when an earlier request on it timed out. A failed earlier request is retried.
    private func runOnConnection(_ generation: Int, checkConnection: Bool, fail: @escaping (Error) -> Void, work: @escaping () -> Void) {
        notificationQueue.async {
            guard self.notificationGeneration.get() == generation,
                  !checkConnection || self.gattServiceTransmitter?.isConnected() == true else {
                fail(BleGattException.gattDisconnected)
                return
            }
            if case .timedOut(let error) = self.notificationState {
                fail(error)
                return
            }
            if case .failed = self.notificationState {
                self.notificationState = .unknown
            }
            work()
        }
    }

    private func reconcileNotifications(expectedGeneration: Int? = nil) {
        if let expectedGeneration, notificationGeneration.get() != expectedGeneration { return }
        switch notificationState {
        case .unknown:
            if !stopWaiters.isEmpty && onDemandStreams.isEmpty {
                writeNotification(enabled: false, expectedGeneration: expectedGeneration)
            } else if !onDemandStreams.isEmpty {
                writeNotification(enabled: true, expectedGeneration: expectedGeneration)
            }
        case .off:
            finishStopWaiters(.success(()))
            if !onDemandStreams.isEmpty {
                writeNotification(enabled: true, expectedGeneration: expectedGeneration)
            }
        case .on:
            if onDemandStreams.isEmpty || !stopWaiters.isEmpty {
                writeNotification(enabled: false, expectedGeneration: expectedGeneration)
            }
        case .enabling, .disabling, .failed, .timedOut:
            break
        }
    }

    private func writeNotification(enabled: Bool, retriesRemaining: Int = 1, expectedGeneration: Int? = nil) {
        let generation = expectedGeneration ?? notificationGeneration.get()
        guard notificationGeneration.get() == generation else { return }
        notificationState = enabled ? .enabling : .disabling
        if !enabled {
            registerOnDemandNotification(BleHrClient.HR_MEASUREMENT)
        }
        let timeout = DispatchWorkItem { [weak self] in
            guard let self, self.notificationGeneration.get() == generation else { return }
            let error = BleGattException.gattCharacteristicNotifyError(errorCode: -1, errorDescription: "HR notification request timed out")
            self.notificationState = .timedOut(error)
            BleLogger.error("Failed to set HR notifications to \(enabled): \(error)")
            self.finishOnDemandStreams(throwing: error)
            self.finishStopWaiters(.failure(error))
        }
        notificationTimeout = timeout
        scheduleNotificationTimeout(timeout)
        let isCurrent = { [weak self] in self?.notificationGeneration.get() == generation }
        let publisher = enabled
            ? enableCharacteristicNotification(chr: BleHrClient.HR_MEASUREMENT, disableOnDisconnect: true, ifCurrent: isCurrent)
            : disableCharacteristicNotification(chr: BleHrClient.HR_MEASUREMENT, ifCurrent: isCurrent)
        notificationWrite = publisher
            .sink(receiveCompletion: { [weak self] completion in
                self?.notificationQueue.async {
                    guard let self, self.notificationGeneration.get() == generation else { return }
                    self.notificationTimeout?.cancel()
                    self.notificationTimeout = nil
                    self.notificationWrite = nil
                    let timedOut: Bool
                    if case .timedOut = self.notificationState {
                        timedOut = true
                    } else {
                        timedOut = false
                    }
                    switch completion {
                    case .finished:
                        self.notificationState = enabled ? .on : .off
                        self.reconcileNotifications(expectedGeneration: generation)
                    case .failure(let error):
                        if !timedOut, retriesRemaining > 0, self.gattServiceTransmitter?.isConnected() == true,
                           !enabled || (!self.onDemandStreams.isEmpty && self.stopWaiters.isEmpty) {
                            BleLogger.error("Failed to set HR notifications to \(enabled), retrying: \(error)")
                            self.writeNotification(enabled: enabled, retriesRemaining: retriesRemaining - 1, expectedGeneration: generation)
                            return
                        }
                        self.notificationState = .failed(error)
                        BleLogger.error("Failed to set HR notifications to \(enabled): \(error)")
                        self.finishOnDemandStreams(throwing: error)
                        if enabled && self.gattServiceTransmitter?.isConnected() == true {
                            self.writeNotification(enabled: false, expectedGeneration: generation)
                        } else {
                            self.finishStopWaiters(.failure(error))
                        }
                    }
                }
            }, receiveValue: { _ in })
    }

    private func finishOnDemandStreams(throwing error: Error? = nil) {
        let streams = Array(onDemandStreams.values)
        onDemandStreams.removeAll()
        streams.forEach { $0.finish(throwing: error) }
    }

    private func finishStopWaiters(_ result: Result<Void, Error>) {
        let waiters = stopWaiters
        stopWaiters.removeAll()
        waiters.forEach { $0.resume(with: result) }
    }
}

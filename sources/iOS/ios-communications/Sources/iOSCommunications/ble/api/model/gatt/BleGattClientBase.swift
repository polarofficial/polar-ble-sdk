import Foundation
import CoreBluetooth
import Combine

open class BleGattClientBase: Hashable, @unchecked Sendable {
    open func hash(into hasher: inout Hasher) {
        hasher.combine(ObjectIdentifier(self).hashValue)
    }

    static func address<T: AnyObject>(o: T) -> Int {
        return unsafeBitCast(o, to: Int.self)
    }

    var baseSerialDispatchQueue: DispatchQueue!
    weak var gattServiceTransmitter: BleAttributeTransportProtocol?
    var mtuSize = 20

    private struct notificationChr {
        let uuid: CBUUID
        var state: AtomicInteger = AtomicInteger.init(initialValue: -1)
        let disableOnDisconnect: Bool
        let enableOnConnect: Bool
    }

    private var notificationCharacteristics = [notificationChr]()
    private var characteristics = Set<CBUUID>()
    private let characteristicsLock = NSRecursiveLock()
    private let availableCharacteristics = AtomicList<CBUUID>()
    private var characteristicsRead = Set<CBUUID>()
    private let availableReadableCharacteristics = AtomicList<CBUUID>()
    private let serviceUuid: CBUUID
    private let serviceDiscovered = AtomicBoolean(initialValue: false)
    private let serviceDiscoveredLock = NSLock()
    private let charsDiscovered = AtomicBoolean(initialValue: false)
    private let charsDiscoveredLock = NSLock()

    let ATT_NOTIFY_OR_INDICATE_STATE_UNKNOWN = -1
    let ATT_NOTIFY_OR_INDICATE_ON = 0
    let ATT_NOTIFY_OR_INDICATE_OFF = 1
    let ATT_NOTIFY_OR_INDICATE_ERROR = 2

    private var notificationWaitObservers = AtomicList<NotificationWaitObserver>()
    private let notificationWaitLock = NSLock()

    /// Wraps a service-wait promise so it can be identified by object identity
    /// and safely resolved exactly once.
    private final class ServiceWaitObserver {
        private let promise: (Result<Void, Error>) -> Void
        private let lock = NSLock()
        private var resolved = false

        init(_ promise: @escaping (Result<Void, Error>) -> Void) {
            self.promise = promise
        }

        func resolve(with result: Result<Void, Error>) {
            lock.lock(); defer { lock.unlock() }
            guard !resolved else { return }
            resolved = true
            promise(result)
        }
    }

    private var serviceWaitObservers = AtomicList<ServiceWaitObserver>()
    private var charsWaitObservers = AtomicList<ServiceWaitObserver>()

    private class NotificationWaitObserver {
        let promise: (Result<Void, Error>) -> Void
        let uuid: CBUUID
        let enabled: Bool
        let isWrite: Bool
        private let lock = NSLock()
        private var cancelled = false

        init(_ promise: @escaping (Result<Void, Error>) -> Void, uuid: CBUUID, enabled: Bool, isWrite: Bool = false) {
            self.promise = promise
            self.uuid = uuid
            self.enabled = enabled
            self.isWrite = isWrite
        }

        /// Mark this observer as cancelled so that a concurrent delivery in
        /// `notifyDescriptorWritten` is safely ignored (mirrors the former RxSwift
        /// `markDisposed` / `isNotDisposed` pattern).
        func markCancelled() {
            lock.lock(); defer { lock.unlock() }
            cancelled = true
        }

        func isActive() -> Bool {
            lock.lock(); defer { lock.unlock() }
            return !cancelled
        }
    }

    public init(serviceUuid: CBUUID, gattServiceTransmitter: BleAttributeTransportProtocol) {
        self.gattServiceTransmitter = gattServiceTransmitter
        self.serviceUuid = serviceUuid
        self.baseSerialDispatchQueue = DispatchQueue(
            label: "BaseDispatchQueue" + serviceUuid.uuidString + "obj\(NSString(format: "%p", BleGattClientBase.address(o: self)))",
            attributes: []
        )
    }

    func addCharacteristicRead(_ chr: CBUUID) {
        characteristicsLock.lock(); defer { characteristicsLock.unlock() }
        characteristics.insert(chr)
        characteristicsRead.insert(chr)
    }

    func addCharacteristic(_ chr: CBUUID) {
        characteristicsLock.lock(); defer { characteristicsLock.unlock() }
        characteristics.insert(chr)
    }

    /// Characteristic notification/indication is automatically enabled on connection establishment.
    func automaticEnableNotificationsOnConnect(chr: CBUUID, disableOnDisconnect: Bool = false) {
        BleLogger.trace("Automatically enable characteristic notification \(chr.uuidString) on connect. Disable on disconnect: \(disableOnDisconnect)")
        addCharacteristicNotification(chr, disableOnDisconnect: disableOnDisconnect, enableOnConnect: true)
    }

    /// Enable characteristic notification/indication.
    func enableCharacteristicNotification(chr: CBUUID, disableOnDisconnect: Bool = false, ifCurrent: (() -> Bool)? = nil) -> AnyPublisher<Never, Error> {
        return Deferred { [weak self] () -> AnyPublisher<Never, Error> in
            guard let self else {
                return Empty(completeImmediately: true).eraseToAnyPublisher()
            }
            if !self.hasPendingNotificationWrite(chr), let state = self.getNotificationCharacteristicState(chr)?.get(),
               state == self.ATT_NOTIFY_OR_INDICATE_ON ||
                (state == self.ATT_NOTIFY_OR_INDICATE_STATE_UNKNOWN && self.automaticallyEnablesNotification(chr)) {
                return Empty(completeImmediately: true).eraseToAnyPublisher()
            }
            BleLogger.trace("GATT Base request notification enable for chr: \(chr)")
            self.addCharacteristicNotification(chr, disableOnDisconnect: disableOnDisconnect)
            return self.writeCharacteristicNotification(chr: chr, enable: true, ifCurrent: ifCurrent)
                .handleEvents(receiveCompletion: { [weak self] completion in
                    guard case .failure = completion, let self else { return }
                    self.notificationWaitLock.lock()
                    self.characteristicsLock.lock()
                    self.notificationCharacteristics.first { $0.uuid.isEqual(chr) }?.state.set(self.ATT_NOTIFY_OR_INDICATE_ERROR)
                    if !self.notificationWaitObservers.list().contains(where: { $0.isWrite && $0.uuid.isEqual(chr) }) {
                        self.notificationCharacteristics.removeAll { $0.uuid.isEqual(chr) && !$0.enableOnConnect }
                    }
                    self.characteristicsLock.unlock()
                    self.notificationWaitLock.unlock()
                })
                .ignoreOutput().eraseToAnyPublisher()
        }
        .eraseToAnyPublisher()
    }

    /// Disable characteristic notification/indication.
    func disableCharacteristicNotification(chr: CBUUID, ifCurrent: (() -> Bool)? = nil) -> AnyPublisher<Never, Error> {
        return Deferred { [weak self] () -> AnyPublisher<Never, Error> in
            guard let self, self.containsNotifyCharacteristic(chr) else {
                return Empty(completeImmediately: true).eraseToAnyPublisher()
            }
            BleLogger.trace("GATT Base request notification disable for chr: \(chr)")
            return self.writeCharacteristicNotification(chr: chr, enable: false, ifCurrent: ifCurrent)
                .handleEvents(receiveCompletion: { [weak self] completion in
                    guard case .finished = completion, let self else { return }
                    self.notificationWaitLock.lock()
                    self.characteristicsLock.lock()
                    if !self.notificationWaitObservers.list().contains(where: { $0.isWrite && $0.uuid.isEqual(chr) }) {
                        self.notificationCharacteristics.removeAll { $0.uuid.isEqual(chr) && !$0.enableOnConnect }
                    }
                    self.characteristicsLock.unlock()
                    self.notificationWaitLock.unlock()
                })
                .ignoreOutput().eraseToAnyPublisher()
        }
        .eraseToAnyPublisher()
    }

    func containsCharacteristic(_ chr: CBUUID) -> Bool {
        characteristicsLock.lock(); defer { characteristicsLock.unlock() }
        return characteristics.contains(chr)
    }

    func containsNotifyCharacteristic(_ chr: CBUUID) -> Bool {
        characteristicsLock.lock(); defer { characteristicsLock.unlock() }
        return notificationCharacteristics.contains { $0.uuid.isEqual(chr) }
    }

    func automaticallyEnablesNotification(_ chr: CBUUID) -> Bool {
        characteristicsLock.lock(); defer { characteristicsLock.unlock() }
        return notificationCharacteristics.contains { $0.uuid.isEqual(chr) && $0.enableOnConnect }
    }

    func registerOnDemandNotification(_ chr: CBUUID) {
        addCharacteristicNotification(chr)
    }

    func isCharacteristicAvailable(_ chr: CBUUID) -> Bool {
        return availableCharacteristics.list().contains(chr)
    }

    /// Called when the connection ends, before the transport tears down the clients. Clients that guard
    /// their requests per connection invalidate the current connection scope here.
    func invalidateConnectionScope() {}

    func containsReadCharacteristic(_ chr: CBUUID) -> Bool {
        characteristicsLock.lock(); defer { characteristicsLock.unlock() }
        return characteristicsRead.contains(chr)
    }

    func getNotificationCharacteristicState(_ chr: CBUUID) -> AtomicInteger? {
        characteristicsLock.lock(); defer { characteristicsLock.unlock() }
        return notificationCharacteristics.first { $0.uuid.isEqual(chr) }?.state ?? nil
    }

    public func disconnected() {
        serviceDiscoveredLock.lock()
        serviceDiscovered.set(false)
        let serviceWaiters = serviceWaitObservers.list()
        serviceWaitObservers.removeAll()
        serviceDiscoveredLock.unlock()
        serviceWaiters.forEach { $0.resolve(with: .failure(BleGattException.gattDisconnected)) }

        charsDiscoveredLock.lock()
        charsDiscovered.set(false)
        let charsWaiters = charsWaitObservers.list()
        charsWaitObservers.removeAll()
        charsDiscoveredLock.unlock()
        charsWaiters.forEach { $0.resolve(with: .failure(BleGattException.gattDisconnected)) }

        mtuSize = 20
        availableCharacteristics.removeAll()
        availableReadableCharacteristics.removeAll()
        characteristicsLock.lock()
        notificationCharacteristics.forEach { pair in
            pair.state.set(ATT_NOTIFY_OR_INDICATE_STATE_UNKNOWN)
        }
        notificationCharacteristics.removeAll { !$0.enableOnConnect }
        characteristicsLock.unlock()
        notificationWaitLock.lock()
        let notificationWaiters = notificationWaitObservers.drain()
        notificationWaitLock.unlock()
        notificationWaiters.filter { $0.isActive() }.forEach { $0.promise(.failure(BleGattException.gattDisconnected)) }
    }

    public func processServiceData(_ chr: CBUUID, data: Data, err: Int) {
        assert(false, "processServiceData not overridden by parent class")
    }

    /// Call when notify descriptor is written on Gatt service.
    public func notifyDescriptorWritten(_ chr: CBUUID, enabled: Bool, err: Int) {
        completeNotificationWrite(chr, enabled: enabled, err: err, automatic: false)
    }

    func notifyAutomaticDescriptorWritten(_ chr: CBUUID, enabled: Bool, err: Int) {
        completeNotificationWrite(chr, enabled: enabled, err: err, automatic: true)
    }

    private func completeNotificationWrite(_ chr: CBUUID, enabled: Bool, err: Int, automatic: Bool) {
        BleLogger.trace("GATT Base notifyDescriptorWritten for chr: \(chr) enabled: \(enabled) err \(err)")

        notificationWaitLock.lock()
        characteristicsLock.lock()
        if let notifChr = notificationCharacteristics.first(where: { $0.uuid.isEqual(chr) }) {
            if err == 0 && enabled {
                notifChr.state.set(ATT_NOTIFY_OR_INDICATE_ON)
            } else if err == 0 && !enabled {
                notifChr.state.set(ATT_NOTIFY_OR_INDICATE_OFF)
            } else {
                notifChr.state.set(ATT_NOTIFY_OR_INDICATE_ERROR)
            }
        }
        characteristicsLock.unlock()

        let matching = notificationWaitObservers.list().filter { $0.uuid.isEqual(chr) && $0.enabled == enabled }
        let writes = automatic ? [] : Array(matching.filter { $0.isWrite }.prefix(1))
        let list = matching.filter { !$0.isWrite } + writes
        for observer in list {
            notificationWaitObservers.remove { $0 === observer }
        }
        if list.contains(where: { $0.isWrite }),
           !notificationWaitObservers.list().contains(where: { $0.isWrite && $0.uuid.isEqual(chr) }),
           (!enabled && err == 0) || (enabled && err != 0) {
            characteristicsLock.lock()
            notificationCharacteristics.removeAll { $0.uuid.isEqual(chr) && !$0.enableOnConnect }
            characteristicsLock.unlock()
        }
        notificationWaitLock.unlock()
        for object in list {
            guard object.isActive() else { continue }
            if err == 0 {
                object.promise(.success(()))
            } else {
                object.promise(.failure(BleGattException.gattCharacteristicNotifyError(
                    errorCode: err,
                    errorDescription: "notify description write failed"
                )))
            }
        }
    }

    public func serviceDataWritten(_ chr: CBUUID, err: Int) {
        // implement if needed
    }

    public func processCharacteristicDiscovered(_ characteristic: CBUUID, properties: UInt) {
        if !availableCharacteristics.list().contains(characteristic) {
            availableCharacteristics.append(characteristic)
        }
        if !availableReadableCharacteristics.list().contains(characteristic) &&
            (properties & CBCharacteristicProperties.read.rawValue) != 0 {
            availableReadableCharacteristics.append(characteristic)
        }
    }

    public func clientReady(_ checkConnection: Bool) -> AnyPublisher<Never, Error> {
        return Empty<Never, Error>().eraseToAnyPublisher()
    }

    public func setServiceDiscovered(_ value: Bool) {
        serviceDiscoveredLock.lock()
        serviceDiscovered.set(value)
        var observers: [ServiceWaitObserver] = []
        if value {
            observers = serviceWaitObservers.list()
            serviceWaitObservers.removeAll()
        }
        serviceDiscoveredLock.unlock()
        observers.forEach { $0.resolve(with: .success(())) }
    }

    public func isServiceDiscovered() -> Bool {
        return serviceDiscovered.get()
    }

    public func setCharacteristicsDiscovered(_ value: Bool) {
        charsDiscoveredLock.lock()
        charsDiscovered.set(value)
        var observers: [ServiceWaitObserver] = []
        if value {
            observers = charsWaitObservers.list()
            charsWaitObservers.removeAll()
        }
        charsDiscoveredLock.unlock()
        observers.forEach { $0.resolve(with: .success(())) }
    }

    public func isCharacteristicsDiscovered() -> Bool {
        return charsDiscovered.get()
    }

    public func serviceBelongsToClient(_ uuid: CBUUID) -> Bool {
        return serviceUuid.isEqual(uuid)
    }

    public func setMtu(_ mtuSize: Int) {
        self.mtuSize = mtuSize
    }

    func hasAllAvailableCharacteristics(_ list: [CBUUID: AnyObject]) -> Bool {
        return Set(availableCharacteristics.list()).isSubset(of: Set(list.keys))
    }

    func hasAllAvailableReadableCharacteristics(_ list: [CBUUID: AnyObject]) -> Bool {
        return Set(availableReadableCharacteristics.list()).isSubset(of: Set(list.keys))
    }

    public func isCharacteristicNotificationEnabled(_ uuid: CBUUID) -> Bool {
        if let integer = getNotificationCharacteristicState(uuid) {
            return integer.get() == 0
        }
        return false
    }

    public func waitDiscovered(checkConnection: Bool) -> AnyPublisher<Never, Error> {
        return Deferred {
            Future<Void, Error> { [weak self] promise in
                guard let self = self else { promise(.failure(BleGattException.gattDisconnected)); return }
                if !checkConnection || self.gattServiceTransmitter?.isConnected() ?? false {
                    self.serviceDiscoveredLock.lock()
                    let alreadyDiscovered = self.serviceDiscovered.get()
                    var observer: ServiceWaitObserver?
                    if !alreadyDiscovered {
                        observer = ServiceWaitObserver(promise)
                        self.serviceWaitObservers.append(observer!)
                    }
                    self.serviceDiscoveredLock.unlock()
                    if alreadyDiscovered {
                        promise(.success(()))
                    }
                } else {
                    promise(.failure(BleGattException.gattDisconnected))
                }
            }
            .handleEvents(receiveCancel: { [weak self] in
                // Cannot identify individual observer by closure identity — mark all as
                // resolved to avoid a double-resume if the service is discovered after
                // cancellation, then remove them all.  This is safe because ServiceWaitObserver
                // resolves exactly once; the promise is already satisfied by the cancel path.
                self?.serviceWaitObservers.remove { _ in true }
            })
        }
        .ignoreOutput()
        .eraseToAnyPublisher()
    }

    public func waitCharacteristicsDiscovered(checkConnection: Bool) -> AnyPublisher<Never, Error> {
        return Deferred {
            Future<Void, Error> { [weak self] promise in
                guard let self = self else { promise(.failure(BleGattException.gattDisconnected)); return }
                if !checkConnection || self.gattServiceTransmitter?.isConnected() ?? false {
                    self.charsDiscoveredLock.lock()
                    let alreadyDiscovered = self.charsDiscovered.get()
                    var observer: ServiceWaitObserver?
                    if !alreadyDiscovered {
                        observer = ServiceWaitObserver(promise)
                        self.charsWaitObservers.append(observer!)
                    }
                    self.charsDiscoveredLock.unlock()
                    if alreadyDiscovered {
                        promise(.success(()))
                    }
                } else {
                    promise(.failure(BleGattException.gattDisconnected))
                }
            }
            .handleEvents(receiveCancel: { [weak self] in
                self?.charsWaitObservers.remove { _ in true }
            })
        }
        .ignoreOutput()
        .eraseToAnyPublisher()
    }

    /// Waits for a notification to be enabled.
    public func waitNotificationEnabled(_ chr: CBUUID, checkConnection: Bool) -> AnyPublisher<Never, Error> {
        return waitNotification(chr, checkConnection, toBeEnabled: true)
    }

    /// Tear down the client before connection is closed.
    public func tearDown() -> AnyPublisher<Never, Error> {
        characteristicsLock.lock()
        let notification = notificationCharacteristics.first(where: {
            $0.state.get() == ATT_NOTIFY_OR_INDICATE_ON && $0.disableOnDisconnect
        })
        characteristicsLock.unlock()
        if let notification {
            return disableCharacteristicNotification(chr: notification.uuid)
        } else {
            return Empty<Never, Error>().eraseToAnyPublisher()
        }
    }

    private func writeCharacteristicNotification(chr: CBUUID, enable: Bool, ifCurrent: (() -> Bool)? = nil) -> AnyPublisher<Void, Error> {
        return Deferred {
            var observer: NotificationWaitObserver?
            return Future<Void, Error> { [weak self] promise in
                guard let self = self else { promise(.failure(BleGattException.gattDisconnected)); return }
                self.notificationWaitLock.lock()
                self.characteristicsLock.lock()
                if let notifChr = self.notificationCharacteristics.first(where: { $0.uuid.isEqual(chr) }) {
                    notifChr.state.set(self.ATT_NOTIFY_OR_INDICATE_STATE_UNKNOWN)
                }
                self.characteristicsLock.unlock()
                let waiter = NotificationWaitObserver(promise, uuid: chr, enabled: enable, isWrite: true)
                observer = waiter
                self.notificationWaitObservers.append(waiter)
                self.notificationWaitLock.unlock()
                do {
                    guard let transport = self.gattServiceTransmitter else { throw BleGattException.gattDisconnected }
                    if let ifCurrent {
                        guard let guarded = transport as? BleConditionalNotificationTransport else {
                            throw BleGattException.gattCharacteristicNotifyError(
                                errorCode: -1, errorDescription: "Transport cannot guard notification requests")
                        }
                        try guarded.setCharacteristicNotify(
                            self, serviceUuid: self.serviceUuid, characteristicUuid: chr,
                            notify: enable, ifCurrent: ifCurrent)
                    } else {
                        try transport.setCharacteristicNotify(
                            self, serviceUuid: self.serviceUuid, characteristicUuid: chr, notify: enable)
                    }
                } catch {
                    self.notificationWaitLock.lock()
                    self.notificationWaitObservers.remove { $0 === waiter }
                    self.notificationWaitLock.unlock()
                    promise(.failure(error))
                }
            }
            .handleEvents(receiveCancel: { [weak self] in
                guard let self, let observer else { return }
                self.notificationWaitLock.lock()
                observer.markCancelled()
                // The BLE operation is already queued and its callback must not resolve a later write.
                self.notificationWaitLock.unlock()
            })
        }
        .eraseToAnyPublisher()
    }

    private func addCharacteristicNotification(_ chr: CBUUID, disableOnDisconnect: Bool = false, enableOnConnect: Bool = false) {
        characteristicsLock.lock(); defer { characteristicsLock.unlock() }
        characteristics.insert(chr)
        if !containsNotifyCharacteristic(chr) {
            let chrNotification = notificationChr(
                uuid: chr,
                state: AtomicInteger.init(initialValue: ATT_NOTIFY_OR_INDICATE_STATE_UNKNOWN),
                disableOnDisconnect: disableOnDisconnect,
                enableOnConnect: enableOnConnect
            )
            notificationCharacteristics.append(chrNotification)
        }
    }

    func removeCharacteristicNotification(_ chr: CBUUID) {
        characteristicsLock.lock(); defer { characteristicsLock.unlock() }
        BleLogger.trace("Remove notification characteristic for \(chr.uuidString)")
        notificationCharacteristics.removeAll { $0.uuid.isEqual(chr) }
        characteristics.remove(chr)
    }

    private func hasPendingNotificationWrite(_ chr: CBUUID) -> Bool {
        notificationWaitLock.lock(); defer { notificationWaitLock.unlock() }
        return notificationWaitObservers.list().contains { $0.isWrite && $0.uuid.isEqual(chr) }
    }

    private func waitNotification(_ chr: CBUUID, _ checkConnection: Bool, toBeEnabled: Bool) -> AnyPublisher<Never, Error> {
        return Deferred {
            var observer: NotificationWaitObserver?
            return Future<Void, Error> { [weak self] promise in
                guard let self = self else { promise(.failure(BleGattException.gattDisconnected)); return }
                let integer = self.getNotificationCharacteristicState(chr)
                guard integer != nil else {
                    promise(.failure(BleGattException.gattCharacteristicNotFound))
                    return
                }
                guard !checkConnection || self.gattServiceTransmitter?.isConnected() ?? false else {
                    promise(.failure(BleGattException.gattDisconnected))
                    return
                }
                self.notificationWaitLock.lock()
                let state = integer!.get()
                if state == self.ATT_NOTIFY_OR_INDICATE_STATE_UNKNOWN {
                    let subscriber = NotificationWaitObserver(promise, uuid: chr, enabled: toBeEnabled)
                    observer = subscriber
                    self.notificationWaitObservers.append(subscriber)
                    self.notificationWaitLock.unlock()
                } else {
                    self.notificationWaitLock.unlock()
                    if (toBeEnabled && state == self.ATT_NOTIFY_OR_INDICATE_ON)
                        || (!toBeEnabled && state == self.ATT_NOTIFY_OR_INDICATE_OFF) {
                        promise(.success(()))
                    } else if toBeEnabled && state == self.ATT_NOTIFY_OR_INDICATE_OFF {
                        promise(.failure(BleGattException.gattCharacteristicNotifyNotEnabled))
                    } else if !toBeEnabled && state == self.ATT_NOTIFY_OR_INDICATE_ON {
                        promise(.failure(BleGattException.gattCharacteristicNotifyNotDisabled))
                    } else {
                        promise(.failure(BleGattException.gattCharacteristicNotifyError(
                            errorCode: -1,
                            errorDescription: "notify description failed. Waiting for enable: \(toBeEnabled). Error code is not known report as -1"
                        )))
                    }
                }
            }
            .handleEvents(receiveCancel: { [weak self] in
                guard let self, let observer else { return }
                self.notificationWaitLock.lock()
                observer.markCancelled()
                self.notificationWaitObservers.remove { $0 === observer }
                self.notificationWaitLock.unlock()
            })
        }
        .ignoreOutput()
        .eraseToAnyPublisher()
    }
}

public func == (lhs: BleGattClientBase, rhs: BleGattClientBase) -> Bool {
    return lhs === rhs
}

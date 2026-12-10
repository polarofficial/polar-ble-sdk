import Foundation
import CoreBluetooth
import Combine


public protocol SDKCBCentralManagerDelegate: CBCentralManagerDelegate {
   func centralManager(_ central: CBCentralManager, connectionTimeoutDidOccurFor peripheral: CBPeripheral, error: Error?)
}

/// Numbers connection attempts per peripheral so that a timer armed for an earlier
/// attempt can tell it has been superseded.
final class ConnectAttemptTracker {
    private let lock = NSLock()
    private var attempts = [UUID: Int]()

    func begin(_ identifier: UUID) -> Int {
        lock.lock()
        defer { lock.unlock() }
        let attempt = (attempts[identifier] ?? 0) + 1
        attempts[identifier] = attempt
        return attempt
    }

    func isLatest(_ attempt: Int, for identifier: UUID) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return attempts[identifier] == attempt
    }
}

public class SDKCBCentralManager: CBCentralManager {
    fileprivate var queue: DispatchQueue?
    /// Timeout applied to plain `connect(_:options:)` calls. `nil` (default) leaves the
    /// connect pending until the peripheral is in range.
    public var connectionTimeout: TimeInterval?
    private let attemptTracker = ConnectAttemptTracker()
    public init(delegate: SDKCBCentralManagerDelegate, queue: dispatch_queue_t?, options: [String: Any]? = nil) {
        self.queue = queue
        super.init(delegate: delegate, queue: queue, options: options)
    }

    public required init?(coder aDecoder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }
    
    public override func connect(_ peripheral: CBPeripheral, options: [String : Any]? = nil) {
        connect(peripheral, options: options, timeout: connectionTimeout)
    }

    /// Connects and cancels the attempt with a connection timeout error when the peripheral
    /// is still `.connecting` after `timeout` seconds.
    func connect(_ peripheral: CBPeripheral, options: [String : Any]?, timeout: TimeInterval?) {
        // Start and timeout check run on the same serial queue, so a stale timer cannot see a
        // newer attempt. No lock is held while CoreBluetooth is called.
        let start = {
            let attempt = self.attemptTracker.begin(peripheral.identifier)
            super.connect(peripheral, options: options)
            guard let timeout else { return }
            self.queue?.asyncAfter(deadline: .now() + timeout) {
                guard self.attemptTracker.isLatest(attempt, for: peripheral.identifier),
                      peripheral.state == .connecting else { return }
                super.cancelPeripheralConnection(peripheral)
                (self.delegate as? SDKCBCentralManagerDelegate)?.centralManager(self, connectionTimeoutDidOccurFor: peripheral, error: CBError(_nsError: NSError(domain: CBError.errorDomain, code: CBError.connectionTimeout.rawValue, userInfo: nil)))
            }
        }
        if let queue {
            queue.async(execute: start)
        } else {
            start()
        }
    }
}

/// Decides, from the session state and an injected clock, how a finished connection
/// attempt affects the retry budget and the backoff window of a session.
struct ConnectRetryPolicy {
    enum Outcome: Equatable {
        /// Not a connection attempt result (BLE off, parked, closing, ...); nothing changed.
        case ignored
        /// The link was stable, so the failure history was cleared.
        case stableLinkReset
        case failureRecorded
        /// Failure recorded and the retry budget is spent.
        case exhausted
    }

    var backoffBase: TimeInterval = 1
    var backoffMax: TimeInterval = 30
    var maxConsecutiveFailures: Int? = 10
    var stableConnectionInterval: TimeInterval = 5
    var now: () -> Date = Date.init

    static func backoffDelay(failures: Int, base: TimeInterval, max maxDelay: TimeInterval) -> TimeInterval {
        guard failures > 0 else { return 0 }
        return min(maxDelay, base * pow(2, Double(min(failures - 1, 16))))
    }

    /// Time left before the session may be connected again; 0 when no backoff is active.
    func remainingBackoff(_ session: BleDeviceSession) -> TimeInterval {
        guard let next = session.nextConnectAttemptAt else { return 0 }
        return max(0, next.timeIntervalSince(now()))
    }

    func evaluate(_ session: BleDeviceSession, blePowered: Bool) -> Outcome {
        guard blePowered else { return .ignored }
        switch session.state {
        case .sessionOpening:
            break
        case .sessionOpen:
            // A link without a recorded connect time (e.g. restored by the system) is treated as stable.
            if let connectedAt = session.connectedAt, now().timeIntervalSince(connectedAt) < stableConnectionInterval {
                break
            }
            session.resetConnectFailures()
            return .stableLinkReset
        default:
            return .ignored
        }
        session.connectedAt = nil
        session.consecutiveConnectFailures += 1
        session.nextConnectAttemptAt = now().addingTimeInterval(
            Self.backoffDelay(failures: session.consecutiveConnectFailures, base: backoffBase, max: backoffMax))
        if let limit = maxConsecutiveFailures, session.consecutiveConnectFailures >= limit {
            return .exhausted
        }
        return .failureRecorded
    }
}


public class CBDeviceListenerImpl: NSObject, SDKCBCentralManagerDelegate {
    
    private let SESSION_TEAR_DOWN_TIMEOUT_MS = 1000
    static let knownPeripheralIdentifiersDefaultsKey = "polar.ble.knownPeripheralIdentifiers"

    fileprivate let restoreIdentifier: String?
    fileprivate lazy var manager: SDKCBCentralManager = {
        var options: [String: Any]? = nil
        if let restoreId = restoreIdentifier {
            options = [CBCentralManagerOptionRestoreIdentifierKey: restoreId]
        }
        return SDKCBCentralManager(delegate: self, queue: queueBle, options: options)
    }()

    /// Timeout for connection attempts that start a session or follow a failed attempt (explicit
    /// connect, advertisement-triggered connect, retry after a failure); a pending attempt is
    /// cancelled and retried with backoff. `nil` disables it. A direct-connection session that
    /// loses a stable link reconnects without a timeout, so its pending connect stays armed until
    /// the device returns (important in the background and on watchOS).
    public var connectionTimeout: TimeInterval? = 15
    /// Delay before the first retry after a failed attempt; doubles on each consecutive failure.
    public var reconnectBackoffBase: TimeInterval = 1
    /// Upper bound of the delay between automatic connection attempts.
    public var reconnectBackoffMax: TimeInterval = 30
    /// Automatic reconnection is abandoned after this many consecutive failed attempts and the
    /// session is closed. `nil` retries forever.
    public var maxConsecutiveConnectFailures: Int? = 10

    var connectRetryPolicy: ConnectRetryPolicy {
        ConnectRetryPolicy(backoffBase: reconnectBackoffBase, backoffMax: reconnectBackoffMax, maxConsecutiveFailures: maxConsecutiveConnectFailures)
    }

    
    let sessions = AtomicList<CBDeviceSessionImpl>()
    fileprivate var queue: DispatchQueue
    fileprivate var queueBle: DispatchQueue
    private let connectionEventQueue: DispatchQueue
    fileprivate let connectionStateSubject = PassthroughSubject<(session: BleDeviceSession, state: BleDeviceSession.DeviceSessionState), Never>()
    fileprivate let bleStateSubject = CurrentValueSubject<BleState, Never>(.unknown)
    fileprivate lazy var scanner = CBScanner(manager, queue: queue, sessions: sessions)
    fileprivate let factory: BleGattClientFactory
    private var readRSSITimer: Timer!
    private var cancellables = Set<AnyCancellable>()
    public var automaticH10Mapping = false
    public var automaticReconnection = true
    public var scanPreFilter: ((_ content: BleAdvertisementContent) -> Bool)?
    public var servicesToScanFor: [CBUUID]? {
        didSet {
            scanner.setServices(servicesToScanFor)
        }
    }
    public weak var deviceSessionStateObserver: BleDeviceSessionStateObserver?
    public weak var powerStateObserver: BlePowerStateObserver? {
        didSet {
            powerStateObserver?.powerStateChanged(bleStateSubject.value)
        }
    }
    
    public init(_ queue: DispatchQueue, clients: [(_ transport: BleAttributeTransportProtocol) -> BleGattClientBase], identifier: Int, restoreIdentifier: String? = nil) {
        self.queue = queue
        self.factory = BleGattClientFactory(clients)
        self.queueBle = DispatchQueue(label: "CBDeviceListenerImplQueue\(identifier)", attributes: [])
        self.connectionEventQueue = DispatchQueue(label: "CBDeviceListenerImplConnectionEvents\(identifier)", target: queue)
        self.restoreIdentifier = restoreIdentifier
        super.init()
    }
    
    fileprivate func session(_ peripheral: CBPeripheralOperations) -> CBDeviceSessionImpl? {
        return sessions.fetch( { (item: CBDeviceSessionImpl) -> Bool in
            return (item.peripheral.identifier == peripheral.identifier)
        })
    }
    
    fileprivate func updateSessionState(_ session: CBDeviceSessionImpl, state: BleDeviceSession.DeviceSessionState, error: Error? = nil) {
        // Leaving .sessionOpening ends the backoff wait of an earlier reconnect.
        if state != .sessionOpening {
            session.cancelPendingReconnect()
        }
        session.updateSessionState(state, error: error)
        connectionStateSubject.send((session: session, state: state))
        deviceSessionStateObserver?.stateChanged(session)
        if scanner.scanningNeeded() {
            scanner.enableScan()
        } else {
            scanner.disableScan()
        }
    }
    
    @available(iOS 10.0, *)
    fileprivate func btState2String(_ state: CBManagerState) -> String {
        switch state {
        case .unknown:
            return "Unknown"
        case .resetting:
            return "Resetting"
        case .unsupported:
            return "Unsupported"
        case .unauthorized:
            return "Unauthorized"
        case .poweredOff:
            return "PoweredOff"
        case .poweredOn:
            return "PoweredOn"
        @unknown default:
            return "Unknown"
        }
    }
    
    // cb central manager callbacks
    public func centralManagerDidUpdateState(_ central: CBCentralManager){
        // Capture synchronously: CoreBluetooth can leave this state before the queued block
        // runs, which would silently skip the .resetting purge and misreport the transition.
        handleCentralStateUpdate(central.state)
    }

    internal func handleCentralStateUpdate(_ state: CBManagerState) {
        connectionEventQueue.async(execute: {
            if #available(iOS 10.0, *) {
                BleLogger.trace("state update to: ", self.btState2String(state))
            }
            switch state {
            case .unknown:
                break
            case .resetting:
                fallthrough
            case .unsupported:
                fallthrough
            case .unauthorized:
                fallthrough
            case .poweredOff:
                self.scanner.powerOff()
                let sessionList = self.sessions.list()
                for session in sessionList {
                    if session.state == .sessionOpening ||
                        session.state == .sessionOpen ||
                        session.state == .sessionClosing {
                        self.handleDisconnected(session, error: nil)
                        session.reset()
                    }
                }
                if state == .resetting {
                    // clear device list
                    self.sessions.removeAll()
                }
                break
            case .poweredOn:
                // Handle peripherals restored via willRestoreState.
                for session in self.sessions.list() {
                    if session.peripheral.state == .connected && session.state == .sessionClosed {
                        session.connected()
                        self.updateSessionState(session, state: .sessionOpen)
                    } else if session.peripheral.state == .connecting && session.state == .sessionClosed {
                        self.updateSessionState(session, state: .sessionOpening)
                    }
                }
                self.scanner.powerOn()
            @unknown default:
                break
            }
            let newBleState = BleState(rawValue: state.rawValue) ?? BleState.unknown
            self.bleStateSubject.send(newBleState)
            self.powerStateObserver?.powerStateChanged(newBleState)
        })
    }
    
    public func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral, advertisementData: [String : Any], rssi RSSI: NSNumber) {
        handleDeviceDiscovered(peripheral, advertisementData: advertisementData, rssi: RSSI, isAdvertisement: true)
    }

    private func handleDeviceDiscovered(_ peripheral: CBPeripheral, advertisementData: [String : Any], rssi RSSI: NSNumber, isAdvertisement: Bool) {
        queue.async {
            guard let sess = self.registerDiscoveredPeripheral(peripheral, advertisementData: advertisementData, rssi: RSSI.int32Value) else { return }
            self.publishDiscovery(sess, isAdvertisement: isAdvertisement)
        }
    }

    private func publishDiscovery(_ session: CBDeviceSessionImpl, isAdvertisement: Bool) {
        scanner.scanSubject.send((session: session, isAdvertisement: isAdvertisement))

        if session.state == .sessionOpenPark {
            guard connectRetryPolicy.remainingBackoff(session) == 0 else { return }
            if session.isConnectable() {
                updateSessionState(session, state: .sessionOpening)
                manager.connect(session.peripheral as! CBPeripheral, options: nil, timeout: connectionTimeout)
            } else {
                BleLogger.trace("connection attempt deferred due to reason device is non connectable")
            }
        }
    }

    private func registerDiscoveredPeripheral(_ peripheral: CBPeripheral, advertisementData: [String: Any], rssi: Int32) -> CBDeviceSessionImpl? {
        if self.session(peripheral) == nil, let filter = self.scanPreFilter {
            let advContent = BleAdvertisementContent()
            
            if peripheral.name != nil && advertisementData[CBAdvertisementDataLocalNameKey] == nil {
                var advData = [String : AnyObject]()
                advData[CBAdvertisementDataLocalNameKey] = peripheral.name as AnyObject?
                advContent.processAdvertisementData(rssi, advertisementData: advData)
            } else {
                advContent.processAdvertisementData(rssi, advertisementData: advertisementData)
            }
            
            if !filter(advContent) {
                return nil
            }
        }

        var session = self.session(peripheral)
        if automaticH10Mapping &&
            peripheral.name?.contains("H10") ?? false ||
            peripheral.name?.contains("H9") ?? false {
            let items = peripheral.name?.split(separator: " ").map(String.init)
            let deviceId = items?.last
            if let old = self.sessions.fetch({ (impl) -> Bool in
                return impl.advertisementContent.polarDeviceIdUntouched == deviceId
            }) {
                if old != session {
                    BleLogger.trace("found old h10 or H9, mapped to new")
                    old.assignNewPeripheral(peripheral)
                    sessions.remove { (impl) -> Bool in
                        return impl == session
                    }
                    session = old
                }
            }
        }
        
        if session == nil {
            self.sessions.append(CBDeviceSessionImpl(peripheral: peripheral, central: self.manager, scanner: self, factory: self.factory, queueBle: self.queueBle, queue: self.queue))
            BleLogger.trace("new peripheral discovered: ", peripheral.description)
        } else {
            BleLogger.trace("peripheral with session discovered: ", peripheral.description)
        }
        
        guard let sess = self.session(peripheral) else {
            BleLogger.error("out of memory")
            return nil
        }

        sess.advertisementContent.processAdvertisementData(rssi, advertisementData: advertisementData)
        rememberPeripheralIdentifier(sess.advertisementContent.polarDeviceIdUntouched, address: sess.address)
        return sess
    }

    private func retrievedPeripheralData(_ peripheral: CBPeripheral, services: [CBUUID]?) -> [String: Any] {
        var data: [String: Any] = [:]
        data[CBAdvertisementDataLocalNameKey] = peripheral.name
        data[CBAdvertisementDataServiceUUIDsKey] = services
        return data
    }

    func nearbySessionSnapshot(for services: [CBUUID]) -> (cached: [BleDeviceSession], systemConnected: [BleDeviceSession]) {
        let systemConnected: [BleDeviceSession] = services.isEmpty ? [] : manager
            .retrieveConnectedPeripherals(withServices: services)
            .compactMap { peripheral in
                if let existing = session(peripheral), !existing.advertisementContent.name.isEmpty {
                    return existing
                }
                // CoreBluetooth supplies no RSSI here. Keep the existing lookup fallback for new sessions.
                return registerDiscoveredPeripheral(peripheral, advertisementData: retrievedPeripheralData(peripheral, services: services), rssi: -20)
            }
        return (allSessions(), systemConnected)
    }
    
    func handleConnected(_ peripheral: CBPeripheralOperations) {
        BleLogger.trace("didConnect: ", peripheral.description)
        connectionEventQueue.async(
            execute: {
                if let device = self.session(peripheral) {
                    device.lastConnectionError = nil
                    device.connectedAt = Date()
                    device.connected()
                    self.updateSessionState(device,state: BleDeviceSession.DeviceSessionState.sessionOpen)
                    self.startReadRSSI()
                } else {
                    BleLogger.error("didConnect: Unknown peripheral received")
                }
            }
        )
    }
    
    func handleConnectionTimeout(_ peripheral: CBPeripheralOperations, error: Error?) {
        BleLogger.trace("connectionTimeoutDidOccurFor: ", peripheral.description, "error: ", error?.localizedDescription ?? "error reason unknown")
        connectionEventQueue.async(execute: {
            if let device = self.session(peripheral) {
                device.lastConnectionError = error
                self.handleDisconnected(device, error: error)
            } else {
                BleLogger.error("connectionTimeoutDidOccurFor: Unknown peripheral received")
            }
        }
        )
    }
    
    func handleFailedConnection(_ peripheral: CBPeripheralOperations, error: Error?) {
        BleLogger.trace("didFailToConnect: ", peripheral.description, "error: ", error?.localizedDescription ?? "error reason unknown")
        connectionEventQueue.async(execute: {
            if let device = self.session(peripheral) {
                device.lastConnectionError = error
                self.handleDisconnected(device, error: error)
            } else {
                BleLogger.error("didFailToConnect: Unknown peripheral received")
            }
        }
        )
    }
    
    func handleDisconnectedPeripheral(_ peripheral: CBPeripheralOperations, error: Error?) {
        BleLogger.trace("didDisconnectPeripheral: ", peripheral.description)
        session(peripheral)?.invalidateConnectionScopedRequests()
        connectionEventQueue.async(execute: {
            if let device = self.session(peripheral) {
                device.lastConnectionError = error
                device.reset()
                self.handleDisconnected(device, error: error)
                self.stopReadRSSI()
            } else {
                BleLogger.error("didDisconnectPeripheral: Unknown peripheral received")
            }
        })
    }
    
    func startReadRSSI() {
        if self.readRSSITimer == nil {
            self.readRSSITimer = Timer.scheduledTimer(timeInterval: 1.0, target: self, selector: #selector(self.readRSSIForConnectedSession), userInfo: nil, repeats: true)
        }
    }

    @objc func readRSSIForConnectedSession() {
        if let session = self.sessions.list().first(where: { $0.state == .sessionOpen }) {
            session.peripheral.readRSSI()
        }
    }

    func stopReadRSSI() {
        if (self.readRSSITimer != nil) {
            self.readRSSITimer.invalidate()
            self.readRSSITimer = nil
        }
    }

    /// Updates the failure counter and backoff window for the connection that just ended.
    /// Returns true when the retry budget is spent.
    fileprivate func recordConnectOutcomeAndCheckExhausted(_ session: CBDeviceSessionImpl) -> Bool {
        let outcome = connectRetryPolicy.evaluate(session, blePowered: blePowered())
        if outcome == .failureRecorded || outcome == .exhausted {
            BleLogger.trace("Connection attempt failed for \(session.address), consecutive failures: \(session.consecutiveConnectFailures)")
        }
        return outcome == .exhausted
    }

    /// Reconnects a direct-connection session whose link just dropped. After a stable link the
    /// connect stays pending without a timeout; after a failed or flapping link it waits out the
    /// backoff and is subject to the connection timeout.
    fileprivate func reconnectDirect(_ session: CBDeviceSessionImpl) {
        guard session.consecutiveConnectFailures > 0 else {
            manager.connect(session.peripheral as! CBPeripheral, options: nil, timeout: nil)
            return
        }
        let delay = connectRetryPolicy.remainingBackoff(session)
        guard delay > 0 else {
            manager.connect(session.peripheral as! CBPeripheral, options: nil, timeout: connectionTimeout)
            return
        }
        // closeSessionDirect cancels this work item while no native attempt has started.
        let workItem = DispatchWorkItem { [weak self, weak session] in
            guard let self, let session, session.claimPendingReconnect() != nil, session.state == .sessionOpening else { return }
            self.manager.connect(session.peripheral as! CBPeripheral, options: nil, timeout: self.connectionTimeout)
        }
        session.registerPendingReconnect(workItem)
        queue.asyncAfter(deadline: .now() + delay, execute: workItem)
    }

    fileprivate func handleDisconnected(_ session: CBDeviceSessionImpl, error: Error?) {
        let isInsufficientEncryption = error?.bleDisconnectReason == .insufficientEncryption
        let recoveryExhausted = isInsufficientEncryption && session.recordSecurityRecoveryAttempt()
        let pairingProblem = error?.bleDisconnectReason == .pairingInformationRemoved ||
            (isInsufficientEncryption && (session.hasEstablishedConnection || recoveryExhausted))
        let canTryReconnect = !pairingProblem

        if automaticReconnection && canTryReconnect && recordConnectOutcomeAndCheckExhausted(session) {
            BleLogger.error("Giving up automatic reconnection to \(session.address) after \(session.consecutiveConnectFailures) consecutive failed connection attempts")
            session.connectionAttemptsExhausted = true
            updateSessionState(session, state: .sessionClosed, error: error)
            return
        }

        if automaticReconnection && canTryReconnect {
            switch (session.state) {
            case .sessionOpen where session.connectionType == .directConnection && self.blePowered():
                updateSessionState(session, state: .sessionOpening, error: error)
                reconnectDirect(session)
            case .sessionOpen: fallthrough
            case .sessionOpening:
                updateSessionState(session, state: .sessionOpenPark, error: error)
            case .sessionClosing:
                updateSessionState(session, state: .sessionClosed)
            default:
                break
            }
        } else {
            updateSessionState(session, state: .sessionClosed, error: error)
        }
    }
    
    public func centralManager(_ central: CBCentralManager, connectionEventDidOccur event: CBConnectionEvent, for peripheral: CBPeripheral) {
        // handle if needed
    }
    
    public func centralManager(_ central: CBCentralManager, willRestoreState dict: [String : Any]) {
        BleLogger.trace("willRestoreState called")
        guard let peripherals = dict[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral] else {
            BleLogger.trace("willRestoreState: no peripherals to restore")
            return
        }
        for peripheral in peripherals {
            BleLogger.trace("willRestoreState: restoring peripheral \(peripheral.identifier) (state: \(peripheral.state.rawValue))")
            if session(peripheral) == nil {
                let restoredSession = CBDeviceSessionImpl(
                    peripheral: peripheral,
                    central: self.manager,
                    scanner: self,
                    factory: self.factory,
                    queueBle: self.queueBle,
                    queue: self.queue
                )
                // Set delegate so we don't miss callbacks, but do NOT call
                // connected() or trigger state transitions yet — the central
                // manager is not powered on at this point.
                peripheral.delegate = restoredSession
                // A restored peripheral does not advertise. Remember it now so that connectToDevice finds it.
                rememberPeripheralIdentifier(restoredSession.advertisementContent.polarDeviceIdUntouched, address: peripheral.identifier)
                sessions.append(restoredSession)
            }
        }
    }
}

extension CBDeviceListenerImpl: CBScanningProtocol {
    public func stopScanning(){
        queue.async(execute: {
            self.scanner.stopScan()
        })
    }
    
    public func continueScanning(){
        queue.async(execute: {
            self.scanner.startScan()
        })
    }
}

extension CBDeviceListenerImpl: BleDeviceListener {
    
    public func blePowered() -> Bool{
        return manager.state == .poweredOn
    }
    
    public func monitorBleState() -> AnyPublisher<BleState, Error> {
        return bleStateSubject
            .setFailureType(to: Error.self)
            .eraseToAnyPublisher()
    }
    
    public func search(_ uuids: [CBUUID]?, identifiers: [UUID]?, fetchKnownDevices: Bool) -> AnyPublisher<BleDeviceSession, Error> {
        return scan {
            var foundPeripherals = [CBPeripheral]()

            if let uuids {
                foundPeripherals = self.manager.retrieveConnectedPeripherals(withServices: uuids)
                    .filter { identifiers?.contains($0.identifier) ?? true }
            } else if let identifiers {
                foundPeripherals = self.manager.retrievePeripherals(withIdentifiers: identifiers)
            }

            for device in foundPeripherals where self.session(device) == nil {
                let advData = self.retrievedPeripheralData(device, services: uuids)
                // Register before taking the cache snapshot; also notify active connection lookups.
                if let session = self.registerDiscoveredPeripheral(device, advertisementData: advData, rssi: -20) {
                    self.queue.async {
                        self.publishDiscovery(session, isAdvertisement: false)
                    }
                }
            }

            let knownSessions = fetchKnownDevices ? self.allSessions() : []
            return self.scanner.scanSubject
                .map(\.session)
                .prepend(knownSessions)
                .eraseToAnyPublisher()
        }
    }

    /// Emits SDK-connected sessions, matching system-connected peripherals and live advertisements.
    public func searchForNearbyDevices(_ services: [CBUUID]) -> AnyPublisher<BleDeviceSession, Error> {
        return scan {
            let snapshot = self.nearbySessionSnapshot(for: services)
            return self.scanner.nearbyResults(knownSessions: snapshot.cached, systemConnectedSessions: snapshot.systemConnected)
        }
    }

    private func scan(_ results: @escaping () -> AnyPublisher<BleDeviceSession, Never>) -> AnyPublisher<BleDeviceSession, Error> {
        return Deferred { () -> AnyPublisher<BleState, Error> in
            _ = self.manager
            return self.monitorBleState()
        }
            .subscribe(on: queue)
            .filter { $0 == .poweredOn }
            .prefix(1)
            .flatMap { _ -> AnyPublisher<BleDeviceSession, Error> in
                self.scanner.addClient()
                return results()
                    .setFailureType(to: Error.self)
                    .handleEvents(receiveCancel: {
                        self.scanner.removeClient()
                    })
                    .eraseToAnyPublisher()
            }
            .eraseToAnyPublisher()
    }
    
    public func openSessionDirect(_ session: BleDeviceSession){
        // Explicit request from the application: start with a clean retry budget. The counters
        // are owned by the listener queue, so the reset must not race its callbacks.
        queue.async { session.resetConnectFailures() }
        if self.blePowered() {
            switch session.state {
            case .sessionClosed where !session.isConnectable():
                updateSessionState(session as! CBDeviceSessionImpl, state: .sessionOpenPark)
            case .sessionClosed:
                updateSessionState(session as! CBDeviceSessionImpl, state: .sessionOpening)
                manager.connect((session as! CBDeviceSessionImpl).peripheral as! CBPeripheral, options: nil, timeout: connectionTimeout)
            case .sessionClosing:
                updateSessionState(session as! CBDeviceSessionImpl, state: .sessionOpenPark)
            case .sessionOpenPark:
                // Previously-connected session waiting to reconnect.
                updateSessionState(session as! CBDeviceSessionImpl, state: .sessionOpening)
                manager.connect((session as! CBDeviceSessionImpl).peripheral as! CBPeripheral, options: nil, timeout: connectionTimeout)
            default:
                break
            }
        } else if session.state == .sessionClosed {
            updateSessionState(session as! CBDeviceSessionImpl, state: .sessionOpenPark)
        }
    }

    public func knownPeripheralIdentifier(for identifier: String) -> UUID? {
        if let identifier = UUID(uuidString: identifier) {
            return identifier
        }
        if let session = sessions.fetch({ $0.advertisementContent.polarDeviceIdUntouched == identifier }) {
            return session.address
        }
        let identifiers = UserDefaults.standard.dictionary(forKey: Self.knownPeripheralIdentifiersDefaultsKey) as? [String: String]
        return identifiers?[identifier].flatMap(UUID.init(uuidString:))
    }

    public func monitorDeviceSessionState() -> AnyPublisher<(session: BleDeviceSession, state: BleDeviceSession.DeviceSessionState), Error> {
        return connectionStateSubject
            .setFailureType(to: Error.self)
            .eraseToAnyPublisher()
    }
    
    public func closeSessionDirect(_ session: BleDeviceSession){
        switch (session.state) {
        case .sessionOpening where session.cancelPendingReconnect():
            // Backoff delay is running and CoreBluetooth has no pending connect, so no
            // didDisconnectPeripheral will come. Close the session here.
            updateSessionState(session as! CBDeviceSessionImpl, state: .sessionClosing)
            updateSessionState(session as! CBDeviceSessionImpl, state: .sessionClosed)
        case .sessionOpening: fallthrough
        case .sessionOpen:
            // Transition to .sessionClosing BEFORE starting teardown so that
            // didDisconnectPeripheral (which may fire during or before the sink
            // callback) sees .sessionClosing in handleDisconnected and correctly
            // moves to .sessionClosed instead of .sessionOpenPark.
            updateSessionState(session as! CBDeviceSessionImpl, state: .sessionClosing)
            completeSessionClose(session)
        case .sessionOpenPark where session.previousState == .sessionClosing:
            updateSessionState(session as! CBDeviceSessionImpl, state: .sessionClosing)
            (session as! CBDeviceSessionImpl).peripheral.cancelConnection(using: manager)
        case .sessionOpenPark:
            // Cancel any pending CoreBluetooth connect() so iOS stops showing the
            // device as connected and the system does not reconnect it automatically.
            updateSessionState(session as! CBDeviceSessionImpl, state: .sessionClosed)
            (session as! CBDeviceSessionImpl).peripheral.cancelConnection(using: manager)
        default: break
        }
    }
    
    public func removeAllSessions(_ inState: Set<BleDeviceSession.DeviceSessionState>) -> Int{
        return sessions.removeIf({ (_ session: CBDeviceSessionImpl) -> Bool in
            return inState.contains(session.state)
        })
    }
    
    public func removeAllSessions() -> Int{
        return removeAllSessions(Set(arrayLiteral: .sessionClosed,.sessionOpenPark))
    }

    @discardableResult
    public func removeSession(_ identifier: String) -> Bool {
        let found = sessions.list().contains { session in
            session.advertisementContent.polarDeviceIdUntouched == identifier ||
                session.address.uuidString == identifier
        }
        if found {
            sessions.remove { session in
                session.advertisementContent.polarDeviceIdUntouched == identifier ||
                    session.address.uuidString == identifier
            }
        }
        forgetPeripheralIdentifier(for: identifier)
        return found
    }
    
    public func allSessions() -> [BleDeviceSession]{
        return sessions.list()
    }
    
    private func completeSessionClose(_ session: BleDeviceSession) {
        let tearDownPublishers = session.gattClients.map { client -> AnyPublisher<Never, Error> in
            return client.tearDown()
        }
        
        Publishers.MergeMany(tearDownPublishers)
            .timeout(.milliseconds(SESSION_TEAR_DOWN_TIMEOUT_MS), scheduler: DispatchQueue.main)
            .catch { error -> Empty<Never, Error> in
                BleLogger.trace("Catched error while closing the session \(session.advertisementContent.name). Error \(error)")
                return Empty()
            }
            .sink(receiveCompletion: { [weak self] _ in
                guard let self = self else { return }
                // State was already set to .sessionClosing in closeSessionDirect.
                // Just cancel the peripheral connection — didDisconnectPeripheral
                // will fire and handleDisconnected will move it to .sessionClosed.
                (session as! CBDeviceSessionImpl).peripheral.cancelConnection(using: self.manager)
                BleLogger.trace("Completed session close tear down for session \(session.advertisementContent.name)")
            }, receiveValue: { _ in })
            .store(in: &cancellables)
    }

    func rememberPeripheralIdentifier(_ deviceId: String, address: UUID) {
        guard !deviceId.isEmpty else { return }
        var identifiers = UserDefaults.standard.dictionary(forKey: Self.knownPeripheralIdentifiersDefaultsKey) as? [String: String] ?? [:]
        identifiers[deviceId] = address.uuidString
        UserDefaults.standard.set(identifiers, forKey: Self.knownPeripheralIdentifiersDefaultsKey)
    }

    private func forgetPeripheralIdentifier(for identifier: String) {
        var identifiers = UserDefaults.standard.dictionary(forKey: Self.knownPeripheralIdentifiersDefaultsKey) as? [String: String] ?? [:]
        if identifiers.removeValue(forKey: identifier) == nil {
            identifiers = identifiers.filter { $0.value != identifier }
        }
        UserDefaults.standard.set(identifiers, forKey: Self.knownPeripheralIdentifiersDefaultsKey)
    }
}

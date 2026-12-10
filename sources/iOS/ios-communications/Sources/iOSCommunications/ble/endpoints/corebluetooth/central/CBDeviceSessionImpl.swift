import Foundation
import CoreBluetooth
import Combine

class CBDeviceSessionImpl: BleDeviceSession, CBPeripheralDelegate, BleAttributeTransportProtocol, BleConditionalNotificationTransport {
    typealias NotifyRequest = (characteristic: CBCharacteristic, enabled: Bool, automatic: Bool)

    private enum SecurityRetryOperation {
        case read(CBCharacteristic)
        case notify(CBCharacteristic, Bool)
    }

    // Polar devices consistently expose the standard Heart Rate service. Do not
    // rely on services from the latest advertisement.
    static let systemConnectionService = BleHrClient.HR_SERVICE

    private(set) var peripheral: CBPeripheralOperations
    private let central: CBCentralManager
    private let scanner: CBScanningProtocol
    private let serviceMonitors = StreamContinuationList<CBUUID>()
    private var serviceCount = AtomicInteger.init(initialValue: 0)
    private var attNotifyQueue = AtomicList<NotifyRequest>()
    private var securityRetryWorkItem: DispatchWorkItem?
    private var pendingSecurityOperation: SecurityRetryOperation?
    private let queueBle: DispatchQueue
    private let queue: DispatchQueue
    private var connectionActive = false
    
    // non nil if there is a pending write-without-response waiting for peripheralIsReady callback
    fileprivate var pendingWriteData: (packet: Data, characteristic: CBCharacteristic, parent: BleGattClientBase, characteristicUuid: CBUUID)?
    
    init(peripheral: CBPeripheralOperations,
         central: CBCentralManager,
         scanner: CBScanningProtocol,
         factory: BleGattClientFactory,
         queueBle: DispatchQueue,
         queue: DispatchQueue) {
        self.peripheral = peripheral
        self.scanner = scanner
        self.central = central
        self.queueBle = queueBle
        self.queue = queue
        super.init(peripheral.identifier)
        self.peripheral.delegate = self
        self.gattClients = factory.loadClients(self)
        // fill advertisement data with name stored in peripheral
        if peripheral.name != nil {
            var advData = [String : AnyObject]()
            advData[CBAdvertisementDataLocalNameKey] = peripheral.name as AnyObject?
            advertisementContent.processAdvertisementData(-100, advertisementData: advData)
        }
    }
    
    func assignNewPeripheral(_ peripheral: CBPeripheral){
        self.peripheral = peripheral
        self.peripheral.delegate = self
    }
    
    deinit {
        self.peripheral.delegate = nil
    }
    
    func updateSessionState(_ newState: BleDeviceSession.DeviceSessionState, error: Error? = nil){
        BleLogger.trace("default session state update from: ", state.description() , " to: ", newState.description())
        previousState = state
        state = newState
        self.error = error
    }
    
    fileprivate func fetchService(_ serviceUuid: CBUUID) -> CBService? {
        return peripheral.services?.filter({ (service) -> Bool in
            return service.uuid.isEqual(serviceUuid)
        }).first
    }
    
    fileprivate func fetchCharacteristic(_ service: CBService, characteristicUuid: CBUUID) -> CBCharacteristic? {
        return service.characteristics?.filter({ (chr) -> Bool in
            return chr.uuid.isEqual(characteristicUuid)
        }).first
    }
    
    override func isConnectable() -> Bool {
        let connectedPeripheralIdentifiers = central
            .retrieveConnectedPeripherals(withServices: [Self.systemConnectionService])
            .map(\.identifier)
        let cbconnected = Self.matchesSystemConnectedPeripheral(
            peripheral.identifier,
            connectedPeripheralIdentifiers: connectedPeripheralIdentifiers
        )
        return cbconnected || peripheral.state == .connected || advertisementContent.isConnectable
    }

    static func matchesSystemConnectedPeripheral(
        _ identifier: UUID,
        connectedPeripheralIdentifiers: [UUID]
    ) -> Bool {
        connectedPeripheralIdentifiers.contains(identifier)
    }

    func connected() {
        if isBleQueue() {
            connectionActive = true
        } else {
            queueBle.sync { connectionActive = true }
        }
        if peripheral.services == nil || peripheral.services?.count == 0 {
            peripheral.delegate = self
            peripheral.discoverServices(nil)
        } else {
            BleLogger.trace("Using cached services")
            handleDiscoveredServices(peripheral, error: nil)
        }
    }

    override func retryServiceDiscovery() {
        serviceCount.set(0)
        serviceMonitors.finish(throwing: BleGattException.gattDisconnected)
        peripheral.discoverServices(nil)
    }
    
    /// Rejects connection-scoped requests until the next `connected()` and lets each client invalidate its own scope.
    func invalidateConnectionScopedRequests() {
        let invalidate = {
            self.connectionActive = false
            self.securityRetryWorkItem?.cancel()
            self.securityRetryWorkItem = nil
            self.pendingSecurityOperation = nil
            self.gattClients.forEach { $0.invalidateConnectionScope() }
        }
        if isBleQueue() { invalidate() } else { queueBle.sync(execute: invalidate) }
    }

    func reset() {
        invalidateConnectionScopedRequests()
        // Dropped before clients are torn down (which can wait): a parked write of the old connection must not be
        // replayed by peripheralIsReady while automatic reconnection is already running.
        if isBleQueue() {
            pendingWriteData = nil
        } else {
            queueBle.sync { pendingWriteData = nil }
        }
        for client in gattClients {
            client.disconnected()
        }
        serviceCount.set(0)
        if isBleQueue() {
            attNotifyQueue.removeAll()
        } else {
            queueBle.sync {
                attNotifyQueue.removeAll()
            }
        }
        serviceMonitors.finish(throwing: BleGattException.gattDisconnected)
    }
    
    override func monitorServicesDiscovered(_ checkConnection: Bool) -> AsyncThrowingStream<CBUUID, Error> {
        guard isConnected() else {
            return AsyncThrowingStream { $0.finish(throwing: BleGattException.gattDisconnected) }
        }
        if let services = peripheral.services, !services.isEmpty,
           serviceCount.get() >= services.count {
            // All services already discovered — emit everything and complete immediately.
            return AsyncThrowingStream { cont in
                services.forEach { cont.yield($0.uuid) }
                cont.finish()
            }
        }
        // Discovery still in progress — collect any already-discovered services as initial
        // values so a late subscriber doesn't miss them, then join the shared monitor list.
        let initialValues: [CBUUID] = peripheral.services?
            .filter { $0.characteristics?.isEmpty == false }
            .map(\.uuid) ?? []
        return serviceMonitors.makeStream(transport: nil, checkConnection: false, initialValues: initialValues)
    }
    
    // from BleGattTransmitter
    func transmitMessage(_ parent: BleGattClientBase, serviceUuid: CBUUID, characteristicUuid: CBUUID, packet: Data, withResponse: Bool) throws {
        if isBleQueue() {
            try doTransmitMessage(parent, serviceUuid: serviceUuid, characteristicUuid: characteristicUuid, packet: packet, withResponse: withResponse)
        } else {
            try queueBle.sync {
                try doTransmitMessage(parent, serviceUuid: serviceUuid, characteristicUuid: characteristicUuid, packet: packet, withResponse: withResponse)
            }
        }
    }
    
    func discardPendingWriteWithoutResponse(_ parent: BleGattClientBase, characteristicUuid: CBUUID) {
        let discard = {
            if let pending = self.pendingWriteData, pending.parent === parent, pending.characteristicUuid == characteristicUuid {
                self.pendingWriteData = nil
            }
        }
        if isBleQueue() { discard() } else { queueBle.sync(execute: discard) }
    }

    // from BleGattTransmitter
    func setCharacteristicNotify(_ parent: BleGattClientBase, serviceUuid: CBUUID, characteristicUuid: CBUUID, notify: Bool) throws {
        if isBleQueue() {
            try enqueueCharacteristicNotify(serviceUuid: serviceUuid, characteristicUuid: characteristicUuid, notify: notify)
        } else {
            try queueBle.sync {
                try enqueueCharacteristicNotify(serviceUuid: serviceUuid, characteristicUuid: characteristicUuid, notify: notify)
            }
        }
    }

    func setCharacteristicNotify(
        _ parent: BleGattClientBase, serviceUuid: CBUUID, characteristicUuid: CBUUID,
        notify: Bool, ifCurrent: @escaping () -> Bool
    ) throws {
        let enqueue = {
            try Self.submitConnectionScoped(connectionActive: self.connectionActive, ifCurrent: ifCurrent) {
                try self.enqueueCharacteristicNotify(serviceUuid: serviceUuid, characteristicUuid: characteristicUuid, notify: notify)
            }
        }
        if isBleQueue() {
            try enqueue()
        } else {
            try queueBle.sync(execute: enqueue)
        }
    }

    /// Runs `submit` only while the connection is active and the request still belongs to it.
    /// Call on `queueBle`, so that a disconnect cannot run between the check and the submission.
    static func submitConnectionScoped(connectionActive: Bool, ifCurrent: () -> Bool, submit: () throws -> Void) throws {
        guard connectionActive, ifCurrent() else {
            throw BleGattException.gattDisconnected
        }
        try submit()
    }

    private func enqueueCharacteristicNotify(serviceUuid: CBUUID, characteristicUuid: CBUUID, notify: Bool) throws {
        if peripheral.state == CBPeripheralState.connected {
            if let service = fetchService(serviceUuid) {
                if let characteristic = fetchCharacteristic(service, characteristicUuid: characteristicUuid) {
                    attNotifyQueue.append((characteristic, notify, false))
                    if attNotifyQueue.size() == 1 {
                        self.sendNextAttNotify(false)
                    }
                    return
                }
                throw BleGattException.gattCharacteristicNotFound
            }
            throw BleGattException.gattServiceNotFound
        }
        throw BleGattException.gattDisconnected
    }
    
    func readValue(_ parent: BleGattClientBase, serviceUuid: CBUUID , characteristicUuid: CBUUID ) throws{
        if isBleQueue() {
            try doReadValue(parent, serviceUuid:  serviceUuid, characteristicUuid: characteristicUuid)
        } else {
            try queueBle.sync {
                try doReadValue(parent, serviceUuid:  serviceUuid, characteristicUuid: characteristicUuid)
            }
        }
    }
    
    func doTransmitMessage(_ parent: BleGattClientBase, serviceUuid: CBUUID , characteristicUuid: CBUUID , packet: Data, withResponse: Bool) throws{
        if( peripheral.state == CBPeripheralState.connected ) {
            if let service = fetchService(serviceUuid) {
                if let characteristic = fetchCharacteristic(service, characteristicUuid: characteristicUuid) {
                    let sent = try Self.transmitPacket(
                        packet, for: characteristic, withResponse: withResponse,
                        canSendWriteWithoutResponse: peripheral.canSendWriteWithoutResponse,
                        maximumWriteWithResponseLength: peripheral.maximumWriteValueLength(for: .withResponse),
                        writeValue: peripheral.writeValue,
                        acknowledge: { parent.serviceDataWritten(characteristicUuid, err: 0) }
                    )
                    if !sent {
                        // Only unsent packets may be replayed by peripheralIsReady.
                        pendingWriteData = (packet, characteristic, parent, characteristicUuid)
                    }
                    return
                }
                throw BleGattException.gattCharacteristicNotFound
            }
            throw BleGattException.gattServiceNotFound
        }
        throw BleGattException.gattDisconnected
    }

    /// Returns false only when the packet must wait for peripheralIsReady.
    /// Acknowledged writes (including fallback) complete exclusively via didWriteValueFor;
    /// only write-without-response is acknowledged locally after submitting the packet.
    /// Readiness and size limits are evaluated lazily, only when needed.
    static func transmitPacket(
        _ packet: Data,
        for characteristic: CBCharacteristic,
        withResponse: Bool,
        canSendWriteWithoutResponse: @autoclosure () -> Bool,
        maximumWriteWithResponseLength: @autoclosure () -> Int,
        writeValue: (Data, CBCharacteristic, CBCharacteristicWriteType) -> Void,
        acknowledge: () -> Void,
        log: (String) -> Void = { BleLogger.trace($0) }
    ) throws -> Bool {
        if withResponse && characteristic.properties.contains(.write) {
            writeValue(packet, characteristic, .withResponse)
            return true
        }
        guard characteristic.properties.contains(.writeWithoutResponse) else {
            throw BleGattException.gattCharacteristicError
        }
        if canSendWriteWithoutResponse() {
            writeValue(packet, characteristic, .withoutResponse)
            acknowledge()
            return true
        }

        let context = "chr=\(characteristic.uuid.uuidString) bytes=\(packet.count)"
        guard characteristic.properties.contains(.write) else {
            log("BLE write parked: \(context), canSendWriteWithoutResponse=false; write-with-response unsupported; waiting for peripheralIsReady")
            return false
        }
        let limit = maximumWriteWithResponseLength()
        guard packet.count <= limit else {
            log("BLE write parked: \(context), canSendWriteWithoutResponse=false; exceeds withResponseLimit=\(limit); waiting for peripheralIsReady")
            return false
        }
        // CoreBluetooth may never send peripheralIsReady on some phones. Prefer the
        // acknowledged path over forcing a write while its no-response buffer is full.
        log("BLE write fallback: \(context), canSendWriteWithoutResponse=false, withResponseLimit=\(limit); using write-with-response, awaiting didWriteValueFor")
        writeValue(packet, characteristic, .withResponse)
        return true
    }

    func doReadValue(_ parent: BleGattClientBase, serviceUuid: CBUUID , characteristicUuid: CBUUID ) throws{
        if( peripheral.state == CBPeripheralState.connected ) {
            if let service = fetchService(serviceUuid) {
                if let characteristic = fetchCharacteristic(service, characteristicUuid: characteristicUuid) {
                    peripheral.readValue(for: characteristic)
                    return
                }
                throw BleGattException.gattCharacteristicNotFound
            }
            throw BleGattException.gattServiceNotFound
        }
        throw BleGattException.gattDisconnected
    }
    
    fileprivate func isBleQueue() -> Bool {
        return String.init(cString: __dispatch_queue_get_label(nil)) == queueBle.label
    }
    
    func sendNextAttNotify(_ remove: Bool) {
        Self.sendNextAttNotify(attNotifyQueue, remove: remove) { [peripheral] enabled, characteristic in
            peripheral.setNotifyValue(enabled, for: characteristic)
        }
    }

    static func sendNextAttNotify(_ queue: AtomicList<NotifyRequest>, remove: Bool,
                                  send: (Bool, CBCharacteristic) -> Void) {
        if remove {
            _ = try? queue.pop()
        }
        if let request = queue.list().first {
            BleLogger.trace("send next att notify: \(request.characteristic.description), enabled: \(request.enabled)")
            send(request.enabled, request.characteristic)
        }
    }

    static func handleNotificationCallback(
        _ queue: AtomicList<NotifyRequest>,
        characteristic: CBCharacteristic, isNotifying: Bool, errorCode: Int,
        retry: (Bool) -> Bool, deliver: (Bool, Int, Bool) -> Void, send: (Bool, CBCharacteristic) -> Void
    ) {
        guard let request = queue.list().first, request.characteristic === characteristic else {
            BleLogger.error("Unexpected notification callback for \(characteristic.uuid.uuidString)")
            return
        }
        if retry(request.enabled) { return }
        let result = errorCode == 0 && request.enabled != isNotifying ? -1 : errorCode
        if errorCode == 0 && result != 0 {
            BleLogger.error("Unexpected notification state for \(characteristic.uuid.uuidString)")
        }
        deliver(request.enabled, result, request.automatic)
        sendNextAttNotify(queue, remove: true, send: send)
    }

    static func deliverNotification(
        to client: BleGattClientBase, characteristic: CBUUID, enabled: Bool, status: Int, automatic: Bool
    ) {
        guard client.containsCharacteristic(characteristic) else { return }
        if automatic {
            client.notifyAutomaticDescriptorWritten(characteristic, enabled: enabled, err: status)
        } else {
            client.notifyDescriptorWritten(characteristic, enabled: enabled, err: status)
        }
    }
    
    func isConnected() -> Bool {
        return self.peripheral.state == CBPeripheralState.connected
    }
    
    func attributeOperationStarted(){
        queue.async {
            self.scanner.stopScanning()
        }
    }
    
    func attributeOperationFinished(){
        queue.async {
            self.scanner.continueScanning()
        }
    }
    
    // from delegate
    func peripheralDidUpdateName(_ peripheral: CBPeripheral) {
        // no need
    }
    
    func peripheral(_ peripheral: CBPeripheral, didModifyServices invalidatedServices: [CBService]) {
        // reset all gatt clients and redo service discovery
        BleLogger.trace("didModifyServices")
        serviceCount.set(0)
        self.peripheral.discoverServices(nil)
    }
    
    func peripheral(_ peripheral: CBPeripheral, didReadRSSI RSSI: NSNumber, error: Error?) {
        // implement if needed
        handlePeripheralError(error)
        self.rssi = RSSI.intValue
    }
    
    func handleDiscoveredServices(_ peripheral: CBPeripheralOperations, error: Error?) {
        BleLogger.trace_if_error("didDiscoverServices: ", error: error)
        handlePeripheralError(error)
        if error == nil {
            // BIG NOTE peripheral.maximumWriteValueLengthForType(CBCharacteristicWriteType.WithResponse) returns incorrect mtu!
            let mtu = peripheral.maximumWriteValueLength(for: CBCharacteristicWriteType.withoutResponse)
            BleLogger.trace("MTU SIZE(WithoutResponse): \(mtu)")
            if mtu > 0 {
                for client in gattClients {
                    client.setMtu(mtu)
                }
            }
            if let services = peripheral.services {
                for service in services {
                    BleLogger.trace("service discovered: ",service.uuid.description)
                    fetchGattClient(service.uuid)?.setServiceDiscovered(true)
                    peripheral.discoverCharacteristics(nil, for: service)
                }
            } else {
                BleLogger.error("No services present")
                serviceMonitors.finish(throwing: BleGattException.gattServicesNotFound)
            }
        } else {
            serviceMonitors.finish(throwing: error!)
        }
    }
    
    func peripheral(_ peripheral: CBPeripheral, didDiscoverIncludedServicesFor service: CBService, error: Error?) {
        // implement if needed
        handlePeripheralError(error)
        BleLogger.trace("didDiscoverIncludedServicesForService")
    }
    
    func handleDiscoveredCharacteristics(_ peripheral: CBPeripheralOperations, service: CBService, error: Error?) {
        BleLogger.trace_if_error("didDiscoverCharacteristicsForService: ", error: error)
        handlePeripheralError(error)
        if error == nil {
            ++serviceCount
            if let client = fetchGattClient(service.uuid) {
                if let chrs = service.characteristics {
                    for chr in chrs {
                        if client.containsCharacteristic(chr.uuid) {
                            client.processCharacteristicDiscovered(chr.uuid, properties: chr.properties.rawValue)
                            if client.automaticallyEnablesNotification(chr.uuid) {
                                attNotifyQueue.append((chr, true, true))
                                if attNotifyQueue.size() == 1 {
                                    self.sendNextAttNotify(false)
                                }
                            }
                            if client.containsReadCharacteristic(chr.uuid) {
                                peripheral.readValue(for: chr)
                            }
                        }
                    }
                } else {
                    BleLogger.error("Service has no characteristics")
                }
                client.setCharacteristicsDiscovered(true)
            }
            serviceMonitors.yield(service.uuid)
            if serviceCount.get() >= (peripheral.services?.count)! {
                serviceMonitors.finish()
            }
        } else {
            serviceMonitors.finish(throwing: error!)
        }
    }
    
    func handleUpdatedValue(_ characteristic: CBCharacteristic, error: Error?) {
        BleLogger.trace_if_error("didUpdateValueFor \(characteristic.uuid): ", error: error)
        handlePeripheralError(error)
        if let error,
           (error as NSError).domain == CBATTError.errorDomain,
           CBATTError(_nsError: error as NSError).code == .insufficientEncryption,
           !hasEstablishedConnection {
            retryInitialSecurityOperation(.read(characteristic))
        }
        if let serviceUuid = characteristic.service?.uuid, let client = fetchGattClient(serviceUuid) {
            if client.containsCharacteristic(characteristic.uuid) {
                let errorCode = (error as NSError?)?.code ?? 0
                let data = characteristic.value ?? Data()
                client.processServiceData(characteristic.uuid, data: data, err: errorCode)
            }
        }
    }
    
    func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        BleLogger.trace_if_error("didWriteValueForCharacteristic \(characteristic.uuid.uuidString): ", error: error)
        handlePeripheralError(error)
        if let serviceUuid = characteristic.service?.uuid, let client = fetchGattClient(serviceUuid) {
            if client.containsCharacteristic(characteristic.uuid) {
                let errorCode = (error as NSError?)?.code ?? 0
                client.serviceDataWritten(characteristic.uuid, err: errorCode)
            }
        }
    }
    
    func handleUpdatedNotificationState(
        _ peripheral: CBPeripheralOperations, characteristic: CBCharacteristic,
        isNotifying: Bool, serviceUuid: CBUUID?, error: Error?
    ) {
        BleLogger.trace_if_error("didUpdateNotificationStateForCharacteristic \(characteristic.uuid.uuidString): ", error: error)
        guard connectionActive else {
            BleLogger.trace("Ignoring notification callback after connection invalidation")
            return
        }
        let errorCode = (error as NSError?)?.code ?? 0
        handlePeripheralError(error)
        Self.handleNotificationCallback(
            attNotifyQueue, characteristic: characteristic, isNotifying: isNotifying, errorCode: errorCode,
            retry: { enabled in
                guard let error,
                      (error as NSError).domain == CBATTError.errorDomain,
                      CBATTError(_nsError: error as NSError).code == .insufficientEncryption,
                      !self.hasEstablishedConnection else { return false }
                return self.retryInitialSecurityOperation(.notify(characteristic, enabled))
            },
            deliver: { enabled, status, automatic in
                if let serviceUuid, let client = self.fetchGattClient(serviceUuid) {
                    Self.deliverNotification(
                        to: client, characteristic: characteristic.uuid, enabled: enabled, status: status, automatic: automatic
                    )
                }
            },
            send: { enabled, next in
                peripheral.setNotifyValue(enabled, for: next)
            }
        )
    }
    
    func peripheral(_ peripheral: CBPeripheral, didDiscoverDescriptorsFor characteristic: CBCharacteristic, error: Error?) {
        // implement if needed
        handlePeripheralError(error)
        BleLogger.trace("didDiscoverDescriptorsForCharacteristic")
    }
    
    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor descriptor: CBDescriptor, error: Error?) {
        // implement if needed
        handlePeripheralError(error)
        BleLogger.trace("didUpdateValueForDescriptor")
    }
    
    func peripheral(_ peripheral: CBPeripheral, didWriteValueFor descriptor: CBDescriptor, error: Error?) {
        // implement if needed
        handlePeripheralError(error)
        BleLogger.trace("didWriteValueForDescriptor")
    }
    
    private func handlePeripheralError(_ error: Error?) {
        
        guard let error = error else { return }
        
        if (error as NSError).domain == CBATTError.errorDomain {
            let cbAttError = CBATTError(_nsError: error as NSError)
            if cbAttError.code == .insufficientEncryption { // pairing removed from iOS
                BleLogger.trace("Special handling needed for security re-establish")
                if !hasEstablishedConnection {
                    // During first pairing, keep the link alive so CoreBluetooth
                    // can complete security negotiation instead of tearing down
                    // the connection before the user can pair the device.
                    return
                }
                attNotifyQueue.removeAll()
                serviceCount.set(0)
                peripheral.cancelConnection(using: central)
                peripheral.notifyDisconnected(using: central, error: cbAttError)
                return
            }
        }
        if (error as NSError).domain == CBError.errorDomain {
            let cbError = CBError(_nsError: error as NSError)
            
            if cbError.code == .encryptionTimedOut {
                BleLogger.trace("Special handling needed for security re-establish")
                attNotifyQueue.removeAll()
                serviceCount.set(0)
                peripheral.cancelConnection(using: central)
                peripheral.notifyDisconnected(using: central, error: cbError)
                return
            }
            if cbError.code == .uuidNotAllowed {
                BleLogger.trace("Special handling needed for security re-establish")
                attNotifyQueue.removeAll()
                serviceCount.set(0)
                peripheral.discoverServices(nil)
                return
            }
        }
        
    }
    
    func peripheralIsReady(toSendWriteWithoutResponse peripheral: CBPeripheral) {
        BleLogger.trace("peripheralIsReadyToSendWriteWithoutResponse")
        if let pending = pendingWriteData {
            pendingWriteData = nil
            peripheral.writeValue(pending.packet, for: pending.characteristic, type: .withoutResponse)
            pending.parent.serviceDataWritten(pending.characteristicUuid, err: 0)
        }
    }

    func requestDisconnect() {
        BleLogger.trace("Disconnect requested by GATT client")
        peripheral.cancelConnection(using: central)
    }

    @discardableResult
    private func retryInitialSecurityOperation(_ operation: SecurityRetryOperation) -> Bool {
        guard connectionActive else {
            BleLogger.trace("Ignoring security retry after connection invalidation")
            return false
        }
        guard securityRetryWorkItem == nil else {
            BleLogger.trace("Security recovery already scheduled; preserving the first failed operation")
            return false
        }
        pendingSecurityOperation = operation
        if recordSecurityRecoveryAttempt() {
            peripheral.cancelConnection(using: central)
            let encryptionError = NSError(
                domain: CBATTError.errorDomain,
                code: CBATTError.Code.insufficientEncryption.rawValue
            )
            peripheral.notifyDisconnected(using: central, error: encryptionError)
            return true
        }
        let workItem = DispatchWorkItem { [weak self] in
            guard let self else { return }
            self.securityRetryWorkItem = nil
            guard let operation = self.pendingSecurityOperation,
                  self.peripheral.state == .connected else { return }
            self.pendingSecurityOperation = nil
            switch operation {
            case .read(let characteristic):
                BleLogger.trace("Retrying protected read after security recovery: \(characteristic.uuid.uuidString)")
                self.peripheral.readValue(for: characteristic)
            case .notify(let characteristic, let enabled):
                BleLogger.trace("Retrying protected notification after security recovery: \(characteristic.uuid.uuidString)")
                self.peripheral.setNotifyValue(enabled, for: characteristic)
            }
        }
        securityRetryWorkItem = workItem
        queueBle.asyncAfter(deadline: .now() + 0.5, execute: workItem)
        return true
    }
}

func == (lhs: CBDeviceSessionImpl, rhs: CBDeviceSessionImpl) -> Bool {
    return lhs === rhs
}


extension Error {

    var bleDisconnectReason: BleDisconnectReason {
        if (self as NSError).domain == CBATTError.errorDomain {
            let cbAttError = CBATTError(_nsError: self as NSError)
            if cbAttError.code == .insufficientEncryption {
                return .insufficientEncryption
            }
        }
        if (self as NSError).domain == CBError.errorDomain {
            let cbError = CBError(_nsError: self as NSError)
            if cbError.code == .encryptionTimedOut {
                return .encryptionTimedOut
            }

            if cbError.code == .peerRemovedPairingInformation {
                return .pairingInformationRemoved
            }
            if cbError.code == .uuidNotAllowed {
                return .uuidNotAllowed
            }
        }

        return .unknown
    }

    var indicatesBLEPairingProblem: Bool {
        return bleDisconnectReason == .pairingInformationRemoved
    }
}

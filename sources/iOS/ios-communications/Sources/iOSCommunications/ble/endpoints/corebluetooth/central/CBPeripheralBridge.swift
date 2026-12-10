import Foundation
import CoreBluetooth

protocol CBPeripheralOperations: AnyObject {
    var identifier: UUID { get }
    var description: String { get }
    var name: String? { get }
    var state: CBPeripheralState { get }
    var services: [CBService]? { get }
    var delegate: CBPeripheralDelegate? { get set }
    var canSendWriteWithoutResponse: Bool { get }

    func discoverServices(_ serviceUUIDs: [CBUUID]?)
    func discoverCharacteristics(_ characteristicUUIDs: [CBUUID]?, for service: CBService)
    func readValue(for characteristic: CBCharacteristic)
    func setNotifyValue(_ enabled: Bool, for characteristic: CBCharacteristic)
    func writeValue(_ data: Data, for characteristic: CBCharacteristic, type: CBCharacteristicWriteType)
    func maximumWriteValueLength(for type: CBCharacteristicWriteType) -> Int
    func readRSSI()
    func connect(using central: CBCentralManager)
    func cancelConnection(using central: CBCentralManager)
    func notifyDisconnected(using central: CBCentralManager, error: Error)
}

extension CBDeviceListenerImpl {
    public func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        handleConnected(peripheral)
    }

    public func centralManager(_ central: CBCentralManager, connectionTimeoutDidOccurFor peripheral: CBPeripheral, error: Error?) {
        handleConnectionTimeout(peripheral, error: error)
    }

    public func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        handleFailedConnection(peripheral, error: error)
    }

    public func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        handleDisconnectedPeripheral(peripheral, error: error)
    }
}

extension CBPeripheral: CBPeripheralOperations {
    func connect(using central: CBCentralManager) {
        central.connect(self, options: nil)
    }

    func cancelConnection(using central: CBCentralManager) {
        central.cancelPeripheralConnection(self)
    }

    func notifyDisconnected(using central: CBCentralManager, error: Error) {
        central.delegate?.centralManager?(central, didDisconnectPeripheral: self, error: error)
    }
}

extension CBDeviceSessionImpl {
    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        handleDiscoveredServices(peripheral, error: error)
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        handleDiscoveredCharacteristics(peripheral, service: service, error: error)
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        handleUpdatedValue(characteristic, error: error)
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        handleUpdatedNotificationState(
            peripheral, characteristic: characteristic, isNotifying: characteristic.isNotifying,
            serviceUuid: characteristic.service?.uuid, error: error
        )
    }
}

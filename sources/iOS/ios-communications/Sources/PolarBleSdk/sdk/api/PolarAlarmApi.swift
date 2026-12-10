///  Copyright © 2026 Polar Electro Oy. All rights reserved.

import Foundation

/// Polar alarm API. Lets a client read and change the alarms of a Polar device.
///
/// The device is the master of the alarms and it can store up to ``POLAR_ALARM_MAX_COUNT`` of them.
/// The SDK does not keep a copy: the alarms can be read only while the device is connected. A once-alarm
/// is removed by the device after it has occurred, and the device can also change the alarms by itself,
/// for example when the user edits them on the device. Use ``observeAlarms(identifier:)`` to follow all changes.
///
/// The API is available only on devices that list the alarm service (ALARM.API) in their REST API
/// services. Each call throws ``PolarErrors/operationNotSupported`` if the device does not.
///
/// - Requires SDK feature(s): `PolarBleSdkFeature.feature_polar_alarm`
public protocol PolarAlarmApi {

    /// Get the alarms that are stored in the device, in id order.
    ///
    /// - Parameters:
    ///   - identifier: The Polar device ID or BT address
    ///   - timeoutMs: Maximum time in milliseconds for the whole call, including the check that the device
    ///     supports the alarm API. Default is 30000 ms.
    /// - Returns: The alarms, or an empty array if the device has none
    /// - Throws: ``PolarErrors/operationNotSupported`` if the device does not support the alarm API,
    ///   ``PolarErrors/serviceNotFound`` if the file transfer service of the device is not available,
    ///   ``PolarErrors/deviceNotConnected`` if the connection is lost while waiting,
    ///   ``PolarErrors/timeout(description:)`` if no response is received within `timeoutMs` milliseconds
    func getAlarms(identifier: String, timeoutMs: UInt64) async throws -> [PolarAlarm]

    /// Observe the alarms of the device. The stream emits the current alarms first and then the whole
    /// list again every time the alarms change in the device, whoever changed them. Observe again after a
    /// reconnection to get the alarms of the connected device. The stream fails with
    /// ``PolarErrors/deviceNotConnected`` when the connection is lost.
    ///
    /// - Parameter identifier: The Polar device ID or BT address
    /// - Returns: Stream of the alarms in id order. Fails with ``PolarErrors/operationNotSupported`` if the
    ///   device does not support the alarm API, and with ``PolarErrors/serviceNotFound`` if the file
    ///   transfer service of the device is not available.
    func observeAlarms(identifier: String) -> AsyncThrowingStream<[PolarAlarm], Error>

    /// Add an alarm. The device gives the alarm the lowest free id. The device does not answer with
    /// the id: use ``observeAlarms(identifier:)`` or ``getAlarms(identifier:timeoutMs:)`` to see the stored alarms.
    ///
    /// Do not call this when the device already stores ``POLAR_ALARM_MAX_COUNT`` alarms: the request fails
    /// until an alarm is removed. The SDK does not check this, because it keeps no copy of the alarms.
    ///
    /// - Parameters:
    ///   - identifier: The Polar device ID or BT address
    ///   - alarm: Settings of the new alarm
    /// - Throws: ``PolarErrors/invalidArgument(description:)`` if `alarm` is not valid, or the device rejects it,
    ///   for example because it already stores the maximum number of alarms,
    ///   ``PolarErrors/operationNotSupported`` if the device does not support the alarm API,
    ///   ``PolarErrors/serviceNotFound`` if the file transfer service of the device is not available
    func addAlarm(identifier: String, alarm: PolarAlarmConfig) async throws

    /// Edit an alarm.
    ///
    /// - Parameters:
    ///   - identifier: The Polar device ID or BT address
    ///   - id: Id of the alarm to edit
    ///   - alarm: New settings of the alarm
    /// - Throws: ``PolarErrors/invalidArgument(description:)`` if `id` (0 to 99) or `alarm` is not valid, or the
    ///   device rejects them, for example because the alarm no longer exists,
    ///   ``PolarErrors/operationNotSupported`` if the device does not support the alarm API,
    ///   ``PolarErrors/serviceNotFound`` if the file transfer service of the device is not available
    func editAlarm(identifier: String, id: Int, alarm: PolarAlarmConfig) async throws

    /// Remove an alarm.
    ///
    /// - Parameters:
    ///   - identifier: The Polar device ID or BT address
    ///   - id: Id of the alarm to remove
    /// - Throws: ``PolarErrors/invalidArgument(description:)`` if `id` (0 to 99) is not valid, or the device
    ///   rejects it, for example because the alarm no longer exists,
    ///   ``PolarErrors/operationNotSupported`` if the device does not support the alarm API,
    ///   ``PolarErrors/serviceNotFound`` if the file transfer service of the device is not available
    func removeAlarm(identifier: String, id: Int) async throws
}

public extension PolarAlarmApi {
    /// Get the alarms with the default timeout of 30 seconds.
    func getAlarms(identifier: String) async throws -> [PolarAlarm] {
        try await getAlarms(identifier: identifier, timeoutMs: 30_000)
    }

    // The defaults below keep existing PolarBleApi implementers source compatible.
    func getAlarms(identifier: String, timeoutMs: UInt64) async throws -> [PolarAlarm] {
        throw PolarErrors.operationNotSupported
    }

    func observeAlarms(identifier: String) -> AsyncThrowingStream<[PolarAlarm], Error> {
        AsyncThrowingStream { $0.finish(throwing: PolarErrors.operationNotSupported) }
    }

    func addAlarm(identifier: String, alarm: PolarAlarmConfig) async throws {
        throw PolarErrors.operationNotSupported
    }

    func editAlarm(identifier: String, id: Int, alarm: PolarAlarmConfig) async throws {
        throw PolarErrors.operationNotSupported
    }

    func removeAlarm(identifier: String, id: Int) async throws {
        throw PolarErrors.operationNotSupported
    }
}

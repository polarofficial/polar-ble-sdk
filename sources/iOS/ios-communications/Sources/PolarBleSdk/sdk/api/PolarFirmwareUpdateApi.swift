//  Copyright © 2024 Polar. All rights reserved.

import Foundation

public protocol PolarFirmwareUpdateApi {
    /// Checks for a firmware update using the Polar production server.
    ///
    /// - Requires SDK feature(s): `PolarBleSdkFeature.feature_polar_firmware_update`
    /// - Parameter identifier: Polar device ID or BT address
    /// - Returns: Publisher emitting status of firmware update check
    func checkFirmwareUpdate(_ identifier: String) -> AsyncThrowingStream<CheckFirmwareUpdateStatus, Error>

    /// Checks for a firmware update using a custom Firmware Management API (FMA) for this call only.
    /// - Parameter identifier: Polar device ID or BT address.
    /// - Parameter fmaBaseURL: HTTPS base URL, optionally with a path prefix. The SDK appends `api/v1/firmware-update/check`.
    /// - Throws: `PolarErrors.invalidArgument` for invalid URLs or URLs with credentials, a query, or a fragment.
    func checkFirmwareUpdate(_ identifier: String, fmaBaseURL: String) throws -> AsyncThrowingStream<CheckFirmwareUpdateStatus, Error>

    /// Updates firmware using package discovery through the Polar production server.
    ///
    /// - Requires SDK feature(s): `PolarBleSdkFeature.feature_polar_firmware_update`
    /// - Parameter identifier: Polar device ID or BT address
    /// - Returns: Publisher emitting status of firmware update
    func updateFirmware(_ identifier: String) -> AsyncThrowingStream<FirmwareUpdateStatus, Error>

    /// Updates firmware using package discovery through a custom FMA for this call only.
    /// - Parameter identifier: Polar device ID or BT address.
    /// - Parameter fmaBaseURL: HTTPS base URL, optionally with a path prefix, not a firmware package URL.
    /// - Throws: `PolarErrors.invalidArgument` for invalid URLs or URLs with credentials, a query, or a fragment.
    func updateFirmware(_ identifier: String, fmaBaseURL: String) throws -> AsyncThrowingStream<FirmwareUpdateStatus, Error>

    /// Updates firmware from specific URL.
    ///
    /// - Requires SDK feature(s): `PolarBleSdkFeature.feature_polar_firmware_update`
    /// - Parameter identifier: Polar device ID or BT address
    /// - Parameter fromFirmwareURL: URL to firmware file. Firmware file must be compatible with target device.
    /// - Returns: Publisher emitting status of firmware update
    func updateFirmware(_ identifier: String, fromFirmwareURL: URL) -> AsyncThrowingStream<FirmwareUpdateStatus, Error>
}

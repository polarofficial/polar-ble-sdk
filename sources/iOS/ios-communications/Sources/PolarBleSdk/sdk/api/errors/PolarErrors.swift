/// Copyright © 2019 Polar Electro Oy. All rights reserved.

import Foundation

/// Polar SDK errors
public enum PolarErrors: Error {
    /// GATT characteristic notification not enabled
    case notificationNotEnabled
    
    /// GATT service not found
    case serviceNotFound
    
    /// Device state != Connected
    case deviceNotConnected
    
    /// Device not found
    case deviceNotFound
    
    /// Requested operation is not supported
    case operationNotSupported

    /// The device did not confirm the security mode write. `statusCode` is the raw device status,
    /// or `nil` if the response header does not match the command.
    case securityModeWriteFailed(reason: SecurityModeWriteFailure, statusCode: UInt8?)

    public enum SecurityModeWriteFailure: Equatable, Sendable {
        case unexpectedResponseCode
        case unexpectedOpcode
        case invalidParameter
        case operationFailed
        case notAllowed
        case unknownStatus
    }

    /// Google protocol buffers encode failed
    case messageEncodeFailed
    
    /// Google protocol buffers decode failed
    case messageDecodeFailed
    
    /// String to date time formatting failed
    case dateTimeFormatFailed(description: String = "")
    
    /// Failed to start streaming
    case unableToStartStreaming
    
    /// invalid argument
    case invalidArgument(description: String = "")

    /// The device does not recognize or support the requested sport identifier.
    case sportProfileNotFound(description: String)

    /// Polar BLE SDK internal exception indicating something went wrong in SDK internal logic
    case polarBleSdkInternalException(description: String)
    
    /// Error on device operation
    case deviceError(description: String)
    
    /// Error related to offline recording
    case polarOfflineRecordingError(description: String)
    
    /// Error due timeout
    case timeout(description: String)
    
    /// Invalid sensor setting value
    case invalidSensorSettingValue(setting: PolarSensorSetting.SettingType, value: UInt32)
    
    /// Error occurred while loading file data from device or while reading the the file data or while writing file data
    case fileError(description: String)

    /// Another SDK device-side API call is already in progress for the same device.
    /// The call is rejected immediately, not queued; callers must serialise calls to the same device.
    /// Long-lived observers and telemetry APIs are not guarded. Note: switches over `PolarErrors` must handle this case.
    case concurrentApiCall(description: String)
}

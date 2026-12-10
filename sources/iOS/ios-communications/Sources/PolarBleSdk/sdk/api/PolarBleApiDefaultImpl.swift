/// Copyright © 2019 Polar Electro Oy. All rights reserved.

import Foundation

/// Class to provide the default implementation of the Polar Ble API
public class PolarBleApiDefaultImpl {
    
    /// New instance of Polar Ble API implementation
    ///
    /// - Parameter queue: context of where the API is used
    /// - Parameter features: set of SDK features to enable. Pass an empty set to enable all SDK features by default.
    /// - Parameter restoreIdentifier: optional Core Bluetooth state restoration identifier for background relaunch support
    /// - Returns: api instance
    public static func polarImplementation(_ queue: DispatchQueue, features: Set<PolarBleSdkFeature>, restoreIdentifier: String? = nil) -> PolarBleApi {
        return PolarBleApiImpl(queue, features: features, restoreIdentifier: restoreIdentifier)
    }

    /// Creates an SDK instance with a snapshot of the supplied options.
    ///
    /// - Parameters:
    ///   - queue: context of where the API is used
    ///   - features: SDK features to enable; an empty set enables all features
    ///   - restoreIdentifier: optional Core Bluetooth state restoration identifier
    ///   - options: SDK configuration
    /// - Returns: API instance
    public static func polarImplementation(_ queue: DispatchQueue, features: Set<PolarBleSdkFeature>, restoreIdentifier: String? = nil, options: PolarBleSdkOptions) -> PolarBleApi {
        return PolarBleApiImpl(queue, features: features, restoreIdentifier: restoreIdentifier, options: options)
    }
    
    /// Return current version
    ///
    /// - Returns: version in format major.minor.patch
    public static func versionInfo() -> String {
        return "9.1.0"
    }
}

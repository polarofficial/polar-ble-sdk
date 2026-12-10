//  Copyright © 2023 Polar. All rights reserved.

import Foundation

/// Online steaming API.
///
/// Online streaming makes it possible to stream live online data from Polar device.
///
/// - Requires SDK feature(s): `PolarBleSdkFeature.feature_polar_online_streaming` or `PolarBleSdkFeature.feature_hr`
///
public protocol PolarOnlineStreamingApi {
    
    ///  Get the data types available in this device for online streaming
    ///
    /// - Requires SDK feature(s): `PolarBleSdkFeature.feature_polar_online_streaming`
    /// - Parameters:
    ///   - identifier: polar device id
    /// - Returns: AnyPublisher emitting a single value, or an error
    ///   - success: set of available online streaming data types in this device
    ///   - onError: see `PolarErrors` for possible errors invoked
    func getAvailableOnlineStreamDataTypes(_ identifier: String) async throws -> Set<PolarDeviceDataType>

    ///  Find out if the HR service is available in the device. Use this API method in a case where the device does not support Polar Measurement Data service.
    ///  In such a case using 'getAvailableOnlineStreamDataTypes' will return error; use this method instead.
    ///
    /// - Requires SDK feature(s): `PolarBleSdkFeature.feature_hr`
    ///
    /// - Parameters:
    ///   - identifier: polar device id
    /// - Returns: AnyPublisher emitting a single value, or an error
    ///   - success: onSuccess the set with HR service, if available
    ///   - onError: see `PolarErrors` for possible errors invoked
    func getAvailableHRServiceDataTypes(identifier: String) async throws -> Set<PolarDeviceDataType>
    
    ///  Request the stream settings available in current operation mode. This request shall be used before the stream is started
    ///  to decide currently available settings. The available settings depend on the state of the device. For example, if any stream(s)
    ///  or optical heart rate measurement is already enabled, then the device may limit the offer of possible settings for other stream feature.
    ///
    /// - Requires SDK feature(s): `PolarBleSdkFeature.feature_polar_online_streaming`
    ///
    /// - Parameters:
    ///   - identifier: polar device id
    ///   - feature: selected feature from`PolarDeviceDataType`
    /// - Returns: AnyPublisher emitting a single value, or an error
    ///   - success: once after settings received from device
    ///   - onError: see `PolarErrors` for possible errors invoked
    func requestStreamSettings(_ identifier: String, feature: PolarDeviceDataType) async throws -> PolarSensorSetting
    
    /// Request full steam settings capabilities. The request returns the all capabilities of the requested streaming feature not limited by the current operation mode.
    /// This request is supported only by Polar Verity Sense firmware 1.1.5
    ///
    /// - Requires SDK feature(s): `PolarBleSdkFeature.feature_polar_online_streaming`
    ///
    /// - Parameters:
    ///   - identifier: polar device id
    ///   - feature: selected feature from`PolarDeviceDataType`
    /// - Returns: AnyPublisher emitting a single value, or an error
    ///   - success: once after full settings received from device
    ///   - onError: see `PolarErrors` for possible errors invoked
    func requestFullStreamSettings(_ identifier: String, feature: PolarDeviceDataType) async throws -> PolarSensorSetting
    
    /// Start heart rate stream. Heart rate stream is stopped if the connection is closed,
    /// error occurs or stream is disposed.
    /// When automatic heart rate notifications are disabled in ``PolarBleSdkOptions``,
    /// the first stream enables notifications and the last stream disables them.
    ///
    /// - Requires SDK feature(s): `PolarBleSdkFeature.feature_hr`
    ///
    /// - Parameters:
    ///   - identifier: Polar device id or device address
    /// - Returns: AnyPublisher emitting multiple values
    ///   - onNext: for every air packet received. see `PolarHrData`
    ///   - onError: see `PolarErrors` for possible errors invoked
    func startHrStreaming(_ identifier: String) -> AsyncThrowingStream<PolarHrData, Error>
    
    /// Start the ECG (Electrocardiography) stream. ECG stream is stopped if the connection is closed, error occurs or stream is disposed.
    ///
    /// - Requires SDK feature(s): `PolarBleSdkFeature.feature_polar_online_streaming`
    ///
    /// - Parameters:
    ///   - identifier: Polar device id or device address
    ///   - settings: selected settings to start the stream
    /// - Returns: AnyPublisher emitting multiple values
    ///   - onNext: for every air packet received. see `PolarEcgData`
    ///   - onError: see `PolarErrors` for possible errors invoked
    func startEcgStreaming(_ identifier: String, settings: PolarSensorSetting) -> AsyncThrowingStream<PolarEcgData, Error>
    
    ///  Start ACC (Accelerometer) stream. ACC stream is stopped if the connection is closed, error occurs or stream is disposed.
    ///
    /// - Requires SDK feature(s): `PolarBleSdkFeature.feature_polar_online_streaming`
    /// - Parameters:
    ///   - identifier: Polar device id or device address
    ///   - settings: selected settings to start the stream
    /// - Returns: AnyPublisher emitting multiple values
    ///   - onNext: for every air packet received. see `PolarAccData`
    ///   - onError: see `PolarErrors` for possible errors invoked
    func startAccStreaming(_ identifier: String, settings: PolarSensorSetting) -> AsyncThrowingStream<PolarAccData, Error>
    
    /// Start Gyro stream. Gyro stream is stopped if the connection is closed, error occurs during start or stream is disposed.
    ///
    /// - Requires SDK feature(s): `PolarBleSdkFeature.feature_polar_online_streaming`
    ///
    /// - Parameters:
    ///   - identifier: Polar device id or device address
    ///   - settings: selected settings to start the stream
    func startGyroStreaming(_ identifier: String, settings: PolarSensorSetting) -> AsyncThrowingStream<PolarGyroData, Error>
    
    /// Start magnetometer stream. Magnetometer stream is stopped if the connection is closed, error occurs or stream is disposed.
    ///
    /// - Requires SDK feature(s): `PolarBleSdkFeature.feature_polar_online_streaming`
    ///
    /// - Parameters:
    ///   - identifier: Polar device id or device address
    ///   - settings: selected settings to start the stream
    func startMagnetometerStreaming(_ identifier: String, settings: PolarSensorSetting) -> AsyncThrowingStream<PolarMagnetometerData, Error>
    
    /// Start optical sensor PPG (Photoplethysmography) stream. PPG stream is stopped if the connection is closed, error occurs or stream is disposed.
    ///
    /// - Requires SDK feature(s): `PolarBleSdkFeature.feature_polar_online_streaming`
    ///
    /// - Parameters:
    ///   - identifier: Polar device id or device address
    ///   - settings: selected settings to start the stream
    /// - Returns: AnyPublisher emitting multiple values
    ///   - onNext: for every air packet received. see `PolarOhrData`
    ///   - onError: see `PolarErrors` for possible errors invoked
    func startPpgStreaming(_ identifier: String, settings: PolarSensorSetting) -> AsyncThrowingStream<PolarPpgData, Error>
    
    /// Start PPI (Pulse to Pulse interval) stream.
    /// PPI stream is stopped if the connection is closed, error occurs or stream is disposed.
    /// Notice that there is a delay before PPI data stream starts.
    ///
    /// - Requires SDK feature(s): `PolarBleSdkFeature.feature_polar_online_streaming`
    ///
    /// - Parameters:
    ///   - identifier: Polar device id or device address
    /// - Returns: AnyPublisher emitting multiple values
    ///   - onNext: for every air packet received. see `PolarPpiData`
    ///   - onError: see `PolarErrors` for possible errors invoked
    func startPpiStreaming(_ identifier: String) -> AsyncThrowingStream<PolarPpiData, Error>
    
    /// Start temperature stream. Temperature stream is stopped if the connection is closed,
    /// error occurs or stream is disposed.
    ///
    /// - Requires SDK feature(s): `PolarBleSdkFeature.feature_polar_online_streaming`
    ///
    /// - Parameters:
    ///   - identifier: Polar device id or device address
    ///   - settings: selected settings to start the stream
    /// - Returns: AnyPublisher emitting multiple values
    ///   - onNext: for every air packet received. see `PolarTemperatureData`
    ///   - onError: see `PolarErrors` for possible errors invoked
    func startTemperatureStreaming(_ identifier: String, settings: PolarSensorSetting) -> AsyncThrowingStream<PolarTemperatureData, Error>
    
    /// Start pressure stream. Pressure stream is stopped if the connection is closed,
    /// error occurs or stream is disposed.
    ///
    /// - Requires SDK feature(s): `PolarBleSdkFeature.feature_polar_online_streaming`
    ///
    /// - Parameters:
    ///   - identifier: Polar device id or device address
    ///   - settings: selected settings to start the stream
    /// - Returns: AnyPublisher emitting multiple values
    ///   - onNext: for every air packet received. see `PolarPressureData`
    ///   - onError: see `PolarErrors` for possible errors invoked
    func startPressureStreaming(_ identifier: String, settings: PolarSensorSetting) -> AsyncThrowingStream<PolarPressureData, Error>
    
    /// Start skin temperature stream. Skin temperature stream is stopped if the connection is closed,
    /// error occurs or stream is disposed.
    ///
    /// - Requires SDK feature(s): `PolarBleSdkFeature.feature_polar_online_streaming`
    ///
    /// - Parameters:
    ///   - identifier: Polar device id or device address
    ///   - settings: selected settings to start the stream
    /// - Returns: AnyPublisher emitting multiple values
    ///   - onNext: for every air packet received. see `PolarTemperatureData`
    ///   - onError: see `PolarErrors` for possible errors invoked
    func startSkinTemperatureStreaming(_ identifier: String, settings: PolarSensorSetting) -> AsyncThrowingStream<PolarTemperatureData, Error>

    /// Stops online data stream of the selected type.
    ///
    /// - Requires SDK feature(s): `PolarBleSdkFeature.feature_polar_online_streaming`
    /// - Parameters:
    ///   - identifier: Polar device id or device address
    ///   - type: PmdMeasurement type to stop. See `PmdMeasurementType` for available types
    ///   Returns:
    ///   - onError: see `PolarErrors` for possible errors invoked
    func stopStreaming(_ identifier: String, type: PmdMeasurementType) async throws

    /// Stops all heart rate streams for the device. When automatic heart rate notifications
    /// are disabled, this waits for the notification disable request to complete.
    ///
    /// - Requires SDK feature(s): `PolarBleSdkFeature.feature_polar_online_streaming`
    /// - Parameters:
    ///   - identifier: Polar device id or device address
    ///   Returns:
    ///   - onError: see `PolarErrors` for possible errors invoked
    func stopHrStreaming(_ identifier: String) async throws

}


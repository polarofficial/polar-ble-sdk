/// Options used when creating the Polar BLE SDK.
public struct PolarBleSdkOptions {
    /// Whether the SDK automatically subscribes to heart rate notifications on connection.
    ///
    /// When `true` (the default), the SDK subscribes on connection and delivers heart rate
    /// to the automatic callback when its observer is set. When `false`, notifications are
    /// enabled for active heart rate streams and automatic callbacks are not delivered.
    ///
    /// Disabling automatic notifications may reduce background processing and battery use.
    /// When notifications are disabled, heart rate notifications do not wake the app.
    /// Other Bluetooth notifications and background events can still wake the app. A failed
    /// notification request is reported as an error; it does not confirm the device state.
    public var automaticallySubscribeToHrNotifications: Bool = true

    public init() {}
}

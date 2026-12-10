package com.polar.sdk.api

/**
 * Options used when creating the Polar BLE SDK.
 */
class PolarBleSdkOptions {
    /**
     * Whether the SDK automatically subscribes to heart rate notifications on connection.
     * The default is true. When false, heart rate notifications are requested only for active
     * heart rate streams and the automatic heart rate callback is not invoked.
     * Applies to [PolarBleApi.PolarBleSdkFeature.FEATURE_HR].
     * In this mode, HR feature readiness means the HR measurement characteristic is
     * available; starting a stream still needs to enable notifications and can fail.
     *
     * Turning automatic notifications off may reduce background processing and battery use.
     * When notifications are disabled, heart rate notifications do not wake the app. Other
     * Bluetooth notifications and background events are unaffected.
     */
    var automaticallySubscribeToHrNotifications: Boolean = true
}

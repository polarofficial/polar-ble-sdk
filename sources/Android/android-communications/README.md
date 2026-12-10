# About Android Communications

The Android Communications library provides three functionalities for communication with Polar devices and sensors over Bluetooth LE:

* **Functionality 1 - Android Communications:** This is the base functionality of the communication library, which provides connection and communication with Polar devices and sensors over Bluetooth LE. It is used by many applications developed by Polar. The source code for this functionality is located in the
  `com.polar.androidcommunications` package.
* **Functionality 2 - Polar BLE SDK:** This functionality provides connection and communication with Polar devices and sensors over Bluetooth LE for 3rd party developers. The functionality is achieved by wrapping the base Android Communications library with an SDK layer. The source code for this functionality is located in the `com.polar.sdk`package, under `sdk` flavor.

The **Functionality 1** is often called android-communications library and respectively the **Functionality 2** is called Polar BLE SDK library in Polar internal discussions. **Functionality 2** source is also open sourced on [GitHub](https://github.com/polarofficial/polar-ble-sdk), the better documentation of **Functionality 2** is also available on GitHub. 

This README concerns mostly about the  **Functionality 1**, since the  **Functionality 2** is explained
on [GitHub](https://github.com/polarofficial/polar-ble-sdk).

* [Environment Requirements](#environment-requirements)
* [Dependencies](#dependencies)
* [Install](#install)
    * [Android Communications](#android-communications)
    * [Polar BLE SDK](#Polar-BLE-SDK)
* [Usage](#usage)
* [Heart rate notifications](#heart-rate-notifications)
* [Companion Device Manager integration](#companion-device-manager-integration)
* [Debugging](#debugging)
    * [Android Communications](#Android-Communications)
    * [Polar BLE SDK](#Polar-Ble-SDK)

## Environment Requirements

* The library can be integrated to apps having minimum SDK version 24

## Dependencies

* Android Communications is dependent on following libraries:
    * [RxJava](https://github.com/ReactiveX/RxJava)
      and [RxAndroid](https://github.com/ReactiveX/RxAndroid)
    * [commons-io](https://commons.apache.org/proper/commons-io/)
* In addition to these dependencies, the SDK is dependent on the following libraries:
    * [Protobuf gradle plugin](https://github.com/google/protobuf-gradle-plugin) for generating
      source files from .proto definition files
    * [Protobuf](https://github.com/protocolbuffers/protobuf/tree/master/java)

## SBOM generation

Generate a CycloneDX SBOM of the release runtime dependencies:

```
./gradlew :library:cyclonedxDirectBom
```

The SBOM is written to `library/build/reports/cyclonedx/bom.json`.

## Install

### Polar BLE SDK 

Polar BLE SDK library is available on [JitPack](https://jitpack.io/#polarofficial/polar-ble-sdk). The installation please refer the instructions on [public GitHub repository](https://github.com/polarofficial/polar-ble-sdk)

To build the .aar
```shell
$ cd android-communications/scripts/
$ ./build_sdk.sh
```
.aar file can be found in `android-communications/SdkBuild/` once build


To use the .aar in your project
1.  Copy the .aar file into your project's __libs__ folder e.g `YourProjectName/app/libs/`
    The `YourProjectName/app/libs/` should now contain the file
```
polar-ble-sdk.aar
```

2. Add the following dependencies to `build.gradle` inside the dependencies clause:
```groovy
dependencies {
    // ...
    implementation files('libs/polar-ble-sdk.aar')
    // ...
}
```

## Usage

Permissions required by android-communications shall be added to the application `AndroidManifest.xml`file:

```
  <!-- Polar SDK needs Bluetooth scan permission to search for BLE devices.-->
    <uses-permission
        android:name="android.permission.BLUETOOTH_SCAN"
        android:usesPermissionFlags="neverForLocation" />

    <!-- Polar SDK needs Bluetooth connect permission to connect for found BLE devices.-->
    <uses-permission android:name="android.permission.BLUETOOTH_CONNECT" />

    <!-- Allows Polar SDK to connect to paired bluetooth devices. Legacy Bluetooth permission,
     which is needed on devices with API 30 (Android Q) or older. -->
    <uses-permission
        android:name="android.permission.BLUETOOTH"
        android:maxSdkVersion="30" />

    <!-- Allows Polar SDK to discover and pair bluetooth devices. Legacy Bluetooth permission,
     which is needed on devices with API 30 (Android Q) or older. -->
    <uses-permission
        android:name="android.permission.BLUETOOTH_ADMIN"
        android:maxSdkVersion="30" />

    <!-- Polar SDK needs the fine location permission to get results for Bluetooth scan. Request
    fine location permission on devices with API 30 (Android Q). -->
    <uses-permission
        android:name="android.permission.ACCESS_FINE_LOCATION"
        android:maxSdkVersion="30" />

    <!-- The coarse location permission is needed, if fine location permission is requested. Request
     coarse location permission on devices with API 30 (Android Q). -->
    <uses-permission
        android:name="android.permission.ACCESS_COARSE_LOCATION"
        android:maxSdkVersion="30" />
        
    <!-- Allow Polar SDK to check and download firmware updates. -->
    <uses-permission android:name="android.permission.INTERNET" />
```

## Heart rate notifications

The SDK automatically subscribes to heart rate notifications on connection by default.
To subscribe only while collecting a heart rate stream, create the SDK with:

```kotlin
val options = PolarBleSdkOptions().apply {
    automaticallySubscribeToHrNotifications = false
}
val api = PolarBleApiDefaultImpl.defaultImplementation(context, features, options)
```

In this mode, collect `startHrStreaming` to receive heart rate data. The automatic
`hrNotificationReceived` callback is not invoked. Notifications are disabled when the last
collector finishes; `stopHrStreaming` stops all heart rate collectors for that device. A stream
ends on disconnect and must be started again after reconnecting.

If a notification request times out, further HR notification requests fail until the
pending callback arrives or the device disconnects. The SDK cannot safely cancel the
underlying Android request; reconnect if the callback never arrives.

The options are copied when the SDK is created. If the Android SDK instance already exists,
requesting it with different options fails; shut down the existing instance before changing them.
Turning off automatic HR notifications may reduce background processing and battery use. HR
notifications cannot wake the app without an active stream, but other device notifications and
background events can still do so, subject to Android's background execution restrictions.

## Companion Device Manager integration

The SDK integrates Android's [Companion Device Manager](https://developer.android.com/guide/topics/connectivity/companion-device-pairing)
(CDM) via `PolarCompanionDeviceApi`, implemented by `BDBleApiImpl`/`PolarCompanionDeviceApiImpl` on
top of `PolarCompanionDeviceManager`. Once a device is associated, host applications can:

* **Discover devices without location permission** – CDM's `AssociationRequest` +
  `BluetoothLeDeviceFilter` based device chooser does not require `ACCESS_FINE_LOCATION` on many
  Android versions.
* **Observe device presence** – once a device is associated, `startObservingDevicePresence` lets
  Android notify the app (optionally waking a declared `CompanionDeviceService`) when the device
  comes in/out of BLE range, instead of the app needing to keep scanning continuously.
* **Request relaxed background limits** – associated "companion" apps can request the
  `REQUEST_COMPANION_RUN_IN_BACKGROUND` privilege (API 33+), relaxing background execution / BLE
  scan throttling normally imposed on backgrounded apps.

This is **complementary** to, not a replacement for, `searchForDevice()` / `connectToDevice()`.
Suggested flow for a host application:

```kotlin
// 1. Create + launch an association request (from an Activity)
val request = api.createAssociationRequest(namePrefix = "Polar")
api.associate(
    request = request,
    onIntentSender = { intentSender ->
        activityResultLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
    },
    callback = object : PolarCompanionDeviceApi.PolarCompanionDeviceCallback {
        override fun onAssociationSucceeded(macAddress: String) {
            // 2. Start observing presence for the associated device
            api.startObservingDevicePresence(macAddress, this)
        }
        override fun onDeviceAppeared(macAddress: String) {
            // 3. Device is back in range -> attempt connection
            api.connectToDevice(macAddress)
        }
        override fun onError(message: String?) { /* handle error */ }
    }
)
```

**Companion service registration is opt-in.** The SDK does not declare a
`CompanionDeviceService` in its manifest, so adding the SDK does not introduce another service
or change which of the app's services receives presence callbacks. Apps handling CDM presence
independently should keep their own service and do not need to register an SDK service.

To forward presence events to `PolarCompanionDeviceApi`, explicitly declare a service inside
the host manifest's `<application>` element. Either declare the ready-to-use
`com.polar.androidcommunications.common.ble.companion.PolarCompanionDeviceService` using the
permission and intent filter below, or declare your own subclass of
`PolarCompanionDeviceServiceBase` from the same package:

```xml
<service
    android:name=".MyCompanionDeviceService"
    android:permission="android.permission.BIND_COMPANION_DEVICE_SERVICE"
    android:exported="true">
    <intent-filter>
        <action android:name="android.companion.CompanionDeviceService" />
    </intent-filter>
</service>
```

When using `.MyCompanionDeviceService`, implement that class by extending
`PolarCompanionDeviceServiceBase`. Overrides of presence callbacks must call `super` to forward
events to the SDK. Android can start a declared service when the app process is not running,
but the app must initialize its SDK instance and register its presence callbacks again;
in-memory listeners do not survive process death.

If an app intentionally declares multiple companion services, Android binds all of them but
delivers presence callbacks only to the primary service. Set the service-level property
`android.companion.PROPERTY_PRIMARY_COMPANION_DEVICE_SERVICE` with `android:value="true"` on
the intended primary service; do not rely on merged manifest order. Only register one service
when multiple services are not needed.

**Notes:**
* Requires API 26+ (CDM), with single-device auto-association and background execution
  privileges only from API 33+.
* The user-facing association dialog is a one-time step per device, separate from Bluetooth
  pairing/bonding.
* `REQUEST_COMPANION_RUN_IN_BACKGROUND` is not part of the public SDK stub jar; the SDK invokes it
  via its documented action string literal.
* Not all Android devices/OEM skins implement CDM presence observation identically; validate
  reliability on target devices.

## Debugging


### Android Communications

To debug the Android communications and step through its source code in your application, follow the
steps provided below:

1. Clone the Android communications repository (this repository) by running `git clone <
   repository_url>.
2. Update your app's Gradle configuration with the following changes:

* In `settings.gradle`, create an `android-communications` module and define its location:

```groovy
include ':android-communications'
project(':android-communications').projectDir = file('<relative_path_to_cloned_repo>/android-communications/library')
```

* Since the Android communications library includes flavors, you must explicitly select one in your
  app's `.gradle` module(s) using the `missingDimensionStrategy` configuration:

```groovy
android {
  defaultConfig {
    ...
    missingDimensionStrategy 'library', 'androidCommunications'
    ...
  }
}
```

* Add the `android-communications` dependency to the relevant module(s):

```groovy
dependencies {
    ...
    implementation project(':android-communications')
    ...
}
```

### Polar BLE SDK

To debug the Polar BLE SDK and step through its source code in your application, follow the steps
provided below:

1. Clone the Android communications repository (this repository) by running `git clone <
   repository_url>.
2. Update your app's Gradle configuration with the following changes:

* In `settings.gradle`, create a `polar-ble-sdk` module and define its location:

```groovy
include ':polar-ble-sdk'
project(':polar-ble-sdk').projectDir = file('<relative_path_to_cloned_repo>/android-communications/library')
```

* Since the Android communications library includes flavors, you must explicitly select one in your
  app's `.gradle` module(s) using the `missingDimensionStrategy` configuration:

```groovy
android {
    defaultConfig {
        ...
        missingDimensionStrategy 'library', 'sdk'
        ...
    }
}
```

* Add the `polar-ble-sdk` dependency to the relevant module(s):

```groovy
dependencies {
    ...
    implementation project(":polar-ble-sdk")
    ...
}
```

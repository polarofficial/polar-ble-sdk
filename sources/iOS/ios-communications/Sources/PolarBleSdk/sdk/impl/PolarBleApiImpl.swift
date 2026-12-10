/// Copyright © 2019 Polar Electro Oy. All rights reserved.

import Foundation
import CoreBluetooth
import Combine
import os

#if os(iOS)
import UIKit
#endif

/// Default implementation
@objc class PolarBleApiImpl: NSObject,
                             BleDeviceSessionStateObserver,
                             BlePowerStateObserver {
    
    weak var deviceHrObserver: PolarBleApiDeviceHrObserver?
    weak var deviceFeaturesObserver: PolarBleApiDeviceFeaturesObserver?
    weak var deviceInfoObserver: PolarBleApiDeviceInfoObserver?
    weak var powerStateObserver: PolarBleApiPowerStateObserver? {
        didSet {
            if listener.blePowered() {
                powerStateObserver?.blePowerOn()
            }
        }
    }
    var deviceSessionState: BleDeviceSession.DeviceSessionState?

    weak var observer: PolarBleApiObserver?
    
    var isBlePowered: Bool {
        get {
            return listener.blePowered()
        }
    }
    weak var logger: PolarBleApiLogger? {
        didSet {
            emitSdkInitializationLog()
        }
    }
    var automaticReconnection: Bool {
        get {
            return listener.automaticReconnection
        }
        set {
            listener.automaticReconnection = newValue
        }
    }
    
    let listener: CBDeviceListenerImpl
    var deviceSessionStateChanges: AnyPublisher<(session: BleDeviceSession, state: BleDeviceSession.DeviceSessionState), Error> {
        listener.monitorDeviceSessionState()
    }
    let queue: DispatchQueue
    let scheduler: DispatchQueue
    var connectSubscriptions = [String: Task<Void, Never>]()
    var featureCheckSubscriptions = [String: AnyCancellable]()
    private var hrMulticasts = [String: MulticastAsyncStream<BleHrClient.BleHrNotification>]()
    /// Tracks which SDK features are currently ready, keyed by device identifier.
    /// Populated as features become ready during device setup; cleared on disconnect.
    private var readyFeaturesMap = [String: Set<PolarBleSdkFeature>]()
    private let readyFeaturesLock = NSLock()
    /// Devices with an open session. `connectToDevice` sends `deviceConnected` again for them.
    private var openedDeviceIds = Set<String>()
    /// Services whose clients are already set up for the current connection; cleared when the session leaves `.sessionOpen`.
    private var initializedServices = [String: Set<CBUUID>]()
    /// Last features readiness result, keyed by device identifier. `connectToDevice` sends it again for an open session.
    private var lastFeaturesReadiness = [String: (ready: [PolarBleSdkFeature], unavailable: [PolarBleSdkFeature])]()
    /// Tracks available telemetry types per device identifier.
    internal var telemetryAvailabilityMap = [String: [PolarDeviceTelemetryType]]()
    internal let telemetryAvailabilityLock = NSLock()
    var serviceList = [CBUUID.init(string: "180D")]

    func nearbyDeviceSessions() -> AnyPublisher<BleDeviceSession, Error> {
        listener.searchForNearbyDevices(serviceList)
    }

#if os(iOS)
    internal var isApplicationInBackground: Bool {
        if Thread.isMainThread {
            return UIApplication.shared.applicationState == .background
        }
        return DispatchQueue.main.sync {
            UIApplication.shared.applicationState == .background
        }
    }
#endif
    let features:Set<PolarBleSdkFeature>
    let automaticallySubscribeToHrNotifications: Bool
    let apiCallGuard: PolarApiCallGuard
    let alarmSupportCache = PolarAlarmSupportCache()
    let alarmObservers = PolarAlarmObserverTracker()
    // MDS uses its own BLE client, so its calls are guarded separately and do not block file system calls.
    let mdsApiCallGuard: PolarApiCallGuard
    let PMDFilePath = "/PMDFILES.TXT"
    public internal(set) var serviceClientUtils: PolarServiceClientUtils
    var fileUtils: PolarFileUtils
    var lastDerivedMethodsCache = [String: [Int: Set<Int>]]()

    required public convenience init(_ queue: DispatchQueue, features: Set<PolarBleSdkFeature>, restoreIdentifier: String? = nil) {
        self.init(queue, features: features, restoreIdentifier: restoreIdentifier, options: PolarBleSdkOptions())
    }

    init(_ queue: DispatchQueue, features: Set<PolarBleSdkFeature>, restoreIdentifier: String? = nil, options: PolarBleSdkOptions) {
        let resolvedFeatures = features.isEmpty ? Set(PolarBleSdkFeature.allCases) : features
        let automaticHr = options.automaticallySubscribeToHrNotifications
        var clientList: [(_ gattServiceTransmitter: BleAttributeTransportProtocol) -> BleGattClientBase] = []
        self.features = resolvedFeatures
        self.automaticallySubscribeToHrNotifications = automaticHr
        
        // BleHrClient
        if(resolvedFeatures.contains(PolarBleSdkFeature.feature_hr) ||
           resolvedFeatures.contains(PolarBleSdkFeature.feature_polar_online_streaming) ) {
            clientList.append { BleHrClient(gattServiceTransmitter: $0, automaticallySubscribeToHrNotifications: automaticHr) }
        }
        
        // BleDisClient
        if(resolvedFeatures.contains(PolarBleSdkFeature.feature_device_info)) {
            clientList.append(BleDisClient.init)
        }
        
        // BleBasClient
        if(resolvedFeatures.contains(PolarBleSdkFeature.feature_battery_info)) {
            clientList.append(BleBasClient.init)
        }
        
        // BlePmdClient
        if(resolvedFeatures.contains(PolarBleSdkFeature.feature_polar_online_streaming) ||
           resolvedFeatures.contains(PolarBleSdkFeature.feature_polar_offline_recording) ||
              resolvedFeatures.contains(PolarBleSdkFeature.feature_polar_sdk_mode) ||
              resolvedFeatures.contains(PolarBleSdkFeature.feature_polar_led_animation)) {
            clientList.append(BlePmdClient.init)
        }
        
        // BlePsFtpClient
        if(resolvedFeatures.contains(PolarBleSdkFeature.feature_polar_offline_recording) ||
           resolvedFeatures.contains(PolarBleSdkFeature.feature_polar_h10_exercise_recording) ||
           resolvedFeatures.contains(PolarBleSdkFeature.feature_polar_device_time_setup) ||
           resolvedFeatures.contains(PolarBleSdkFeature.feature_polar_activity_data) ||
           resolvedFeatures.contains(PolarBleSdkFeature.feature_polar_training_data) ||
           resolvedFeatures.contains(PolarBleSdkFeature.feature_polar_sleep_data) ||
           resolvedFeatures.contains(PolarBleSdkFeature.feature_polar_device_control) ||
           resolvedFeatures.contains(PolarBleSdkFeature.feature_polar_file_transfer) ||
           resolvedFeatures.contains(PolarBleSdkFeature.feature_polar_temperature_data) ||
           resolvedFeatures.contains(PolarBleSdkFeature.feature_polar_firmware_update) ||
           resolvedFeatures.contains(PolarBleSdkFeature.feature_polar_led_animation) ||
           resolvedFeatures.contains(PolarBleSdkFeature.feature_polar_spo2_test_data) ||
           resolvedFeatures.contains(PolarBleSdkFeature.feature_polar_watch_faces_configuration) ||
           resolvedFeatures.contains(PolarBleSdkFeature.feature_polar_alarm)) {
            clientList.append(BlePsFtpClient.init)
            //TODO, why this is needed?
            serviceList.append(CBUUID.init(string: "FEEE"))
        }
        
        // BleHtsClient
        if (resolvedFeatures.contains(PolarBleSdkFeature.feature_hts)) {
            clientList.append(BleHtsClient.init)
        }
        
        // BlePsPFCClient
        if (resolvedFeatures.contains(PolarBleSdkFeature.feature_polar_features_configuration_service)) {
            clientList.append(BlePfcClient.init)
        }
        
        // BleMdsClient
        if (resolvedFeatures.contains(PolarBleSdkFeature.feature_telemetry_data_streaming)) {
            clientList.append(BleMdsClient.init)
        }
            
        self.queue = queue
        self.listener = CBDeviceListenerImpl(queue, clients: clientList, identifier: 0, restoreIdentifier: restoreIdentifier)
        self.listener.automaticH10Mapping = true
        self.scheduler = queue
        self.serviceClientUtils = PolarServiceClientUtils(listener: listener)
        self.fileUtils = PolarFileUtils(listener: listener, serviceClientUtils: serviceClientUtils)
        // Device id and BLE address of the same device must share one guard key.
        let resolveGuardKey = PolarBleApiImpl.makeGuardKeyResolver(serviceClientUtils)
        self.apiCallGuard = PolarApiCallGuard(resolveKey: resolveGuardKey)
        self.mdsApiCallGuard = PolarApiCallGuard(resolveKey: resolveGuardKey)
        super.init()
        self.listener.scanPreFilter = deviceFilter
        self.listener.deviceSessionStateObserver = self
        self.listener.powerStateObserver = self
        BleLogger.setLogLevel(BleLogger.LOG_LEVEL_ALL)
        BleLogger.setLogger(self)
        
#if os(iOS)
        NotificationCenter.default.addObserver(self, selector: #selector(foreground), name: UIApplication.willEnterForegroundNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(background), name: UIApplication.didEnterBackgroundNotification, object: nil)
        // A Bluetooth restoration launch may already be in background, with no transition notification.
        if isApplicationInBackground {
            background()
        }
#endif
        BlePolarDeviceCapabilitiesUtility.initialize()
        emitSdkInitializationLog()
    }
    
    deinit {
#if os(iOS)
        NotificationCenter.default.removeObserver(self, name: UIApplication.willEnterForegroundNotification, object: nil)
        NotificationCenter.default.removeObserver(self, name: UIApplication.didEnterBackgroundNotification, object: nil)
#endif
    }
    
    /// Maps a device id or BLE address to one guard key. A connected session gives its address; otherwise the id is upper-cased.
    static func makeGuardKeyResolver(_ utils: PolarServiceClientUtils) -> (String) -> String {
        return { identifier in
            if let address = (try? utils.fetchSession(identifier))??.address.uuidString {
                return address
            }
            return identifier.uppercased()
        }
    }

    // from BlePowerStateObserver
    func powerStateChanged(_ state: BleState) {
        switch state {
        case .poweredOn:
            self.powerStateObserver?.blePowerOn()
        case .resetting: fallthrough
        case .poweredOff:
            self.powerStateObserver?.blePowerOff()
        case .unknown: fallthrough
        case .unsupported: fallthrough
        case .unauthorized:
            break
        }
    }
    
    static func deviceInfo(for session: BleDeviceSession) -> PolarDeviceInfo {
        let hasSAGRFCFileSystem = (BlePolarDeviceCapabilitiesUtility.fileSystemType(session.advertisementContent.polarDeviceType) == BlePolarDeviceCapabilitiesUtility.FileSystemType.polarFileSystemV2)
        return PolarDeviceInfo(
            session.advertisementContent.polarDeviceIdUntouched.count != 0 ? session.advertisementContent.polarDeviceIdUntouched : session.address.uuidString,
            session.address, Int(session.advertisementContent.rssiFilter.rssi),session.advertisementContent.name,true, hasSAGRFCFileSystem)
    }

    // from BleDeviceSessionStateObserver
    func stateChanged(_ session: BleDeviceSession) {
        deviceSessionState = session.state
        let info = Self.deviceInfo(for: session)
        if session.state != .sessionOpen {
            _ = readyFeaturesLock.withLock { initializedServices.removeValue(forKey: info.deviceId) }
        }
        switch session.state {
        case .sessionOpen:
            notifyDeviceConnected(info)
            self.setupDevice(session)
        case .sessionOpenPark where session.previousState == .sessionOpen: fallthrough
        case .sessionClosed where session.previousState == .sessionOpen: fallthrough
        case .sessionClosed where session.previousState == .sessionClosing:
            let dis1 = readyFeaturesLock.withLock {
                readyFeaturesMap.removeValue(forKey: info.deviceId)
                openedDeviceIds.remove(info.deviceId)
                lastFeaturesReadiness.removeValue(forKey: info.deviceId)
                return featureCheckSubscriptions.removeValue(forKey: info.deviceId)
            }
            dis1?.cancel()
            let hrMulticast1 = readyFeaturesLock.withLock { hrMulticasts.removeValue(forKey: info.deviceId) }
            hrMulticast1?.finish(throwing: BleGattException.gattDisconnected)
            telemetryAvailabilityLock.withLock {
                telemetryAvailabilityMap.removeValue(forKey: info.deviceId)
            }
            let disconnectInfo = PolarBleApiImpl.disconnectInfo(for: session)
            self.observer?.deviceDisconnected(info, info: disconnectInfo)
            self.observer?.deviceDisconnected(info, pairingError: disconnectInfo.recoveryAction == .removePairingAndPairAgain)
        case .sessionOpenPark where session.previousState == .sessionOpening:
            let dis2 = readyFeaturesLock.withLock {
                readyFeaturesMap.removeValue(forKey: info.deviceId)
                openedDeviceIds.remove(info.deviceId)
                lastFeaturesReadiness.removeValue(forKey: info.deviceId)
                return featureCheckSubscriptions.removeValue(forKey: info.deviceId)
            }
            dis2?.cancel()
            let hrMulticast2 = readyFeaturesLock.withLock { hrMulticasts.removeValue(forKey: info.deviceId) }
            hrMulticast2?.finish(throwing: BleGattException.gattDisconnected)
            telemetryAvailabilityLock.withLock {
                telemetryAvailabilityMap.removeValue(forKey: info.deviceId)
            }
            let disconnectInfo = PolarBleApiImpl.disconnectInfo(for: session)
            self.observer?.deviceDisconnected(info, info: disconnectInfo)
            self.observer?.deviceDisconnected(info, pairingError: disconnectInfo.recoveryAction == .removePairingAndPairAgain)
        case .sessionClosed where session.disconnectedDueRemovedPairing || session.connectionAttemptsExhausted:
            let dis3 = readyFeaturesLock.withLock {
                readyFeaturesMap.removeValue(forKey: info.deviceId)
                openedDeviceIds.remove(info.deviceId)
                lastFeaturesReadiness.removeValue(forKey: info.deviceId)
                return featureCheckSubscriptions.removeValue(forKey: info.deviceId)
            }
            dis3?.cancel()
            let hrMulticast3 = readyFeaturesLock.withLock { hrMulticasts.removeValue(forKey: info.deviceId) }
            hrMulticast3?.finish(throwing: BleGattException.gattDisconnected)
            telemetryAvailabilityLock.withLock {
                telemetryAvailabilityMap.removeValue(forKey: info.deviceId)
            }
            let disconnectInfo = PolarBleApiImpl.disconnectInfo(for: session)
            self.observer?.deviceDisconnected(info, info: disconnectInfo)
            self.observer?.deviceDisconnected(info, pairingError: disconnectInfo.recoveryAction == .removePairingAndPairAgain)
        case .sessionOpening:
            self.observer?.deviceConnecting(info)
        case .sessionClosed: fallthrough
        case .sessionOpenPark: fallthrough
        case .sessionClosing:
            break
        }
    }
    
    @objc private func foreground() {
        logMessage("foreground")
        listener.servicesToScanFor = nil
    }
    
    @objc private func background() {
        logMessage("background")
        listener.servicesToScanFor = serviceList
    }
    
    internal enum FeatureState {
        case notAvailable
        case notReady
        case ready
    }
    
    fileprivate func deviceFilter(_ content: BleAdvertisementContent) -> Bool {
        return content.polarDeviceId.count != 0 && content.polarDeviceType != "mobile"
    }

    private func hasHrClient(_ session: BleDeviceSession) -> Bool {
        return session.fetchGattClient(BleHrClient.HR_SERVICE) as? BleHrClient != nil
    }

    private func hasDisClient(_ session: BleDeviceSession) -> Bool {
        return session.fetchGattClient(BleDisClient.DIS_SERVICE) as? BleDisClient != nil
    }

    private func hasBasClient(_ session: BleDeviceSession) -> Bool {
        return session.fetchGattClient(BleBasClient.BATTERY_SERVICE) as? BleBasClient != nil
    }

    private func hasPmdClient(_ session: BleDeviceSession) -> Bool {
        return session.fetchGattClient(BlePmdClient.PMD_SERVICE) as? BlePmdClient != nil
    }

    private func hasPsFtpClient(_ session: BleDeviceSession) -> Bool {
        return session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient != nil
    }

    private func hasPfcClient(_ session: BleDeviceSession) -> Bool {
        return session.fetchGattClient(BlePfcClient.PFC_SERVICE) as? BlePfcClient != nil
    }

    private func hasHtsClient(_ session: BleDeviceSession) -> Bool {
        return session.fetchGattClient(HealthThermometer.HTS_SERVICE) as? BleHtsClient != nil
    }
    
    private func hasMdsClient(_ session: BleDeviceSession) -> Bool {
        return session.fetchGattClient(BleMdsClient.MDS_SERVICE) as? BleMdsClient != nil
    }

    private func isHeartRateFeatureAvailable(_ session: BleDeviceSession, _ discoveredServices: [CBUUID]) -> Bool {
        return discoveredServices.contains(BleHrClient.HR_SERVICE) && hasHrClient(session)
    }

    func isHeartRateFeatureReady(_ session: BleDeviceSession) -> AnyPublisher<FeatureState, Never> {
        guard let hrClient = session.fetchGattClient(BleHrClient.HR_SERVICE) as? BleHrClient else {
            return Just(.notAvailable).eraseToAnyPublisher()
        }
        let state: FeatureState
        if hrClient.isReadyForStreaming() {
            state = .ready
        } else if automaticallySubscribeToHrNotifications {
            state = .notReady
        } else if !hrClient.isCharacteristicsDiscovered() {
            state = .notReady
        } else {
            state = .notAvailable
        }
        return Just(state).eraseToAnyPublisher()
    }

    private func isDeviceInfoFeatureAvailable(_ session: BleDeviceSession, _ discoveredServices: [CBUUID]) -> Bool {
        return discoveredServices.contains(BleDisClient.DIS_SERVICE) && hasDisClient(session)
    }

    private func isDeviceInfoFeatureReady(_ session: BleDeviceSession) -> AnyPublisher<FeatureState, Never> {
        Just(hasDisClient(session) ? .ready : .notAvailable).eraseToAnyPublisher()
    }

    private func isBatteryInfoFeatureAvailable(_ session: BleDeviceSession, _ discoveredServices: [CBUUID]) -> Bool {
        return discoveredServices.contains(BleBasClient.BATTERY_SERVICE) && hasBasClient(session)
    }

    private func isBatteryInfoFeatureReady(_ session: BleDeviceSession) -> AnyPublisher<FeatureState, Never> {
        Just(hasBasClient(session) ? .ready : .notAvailable).eraseToAnyPublisher()
    }

    private func isOnlineStreamingFeatureAvailable(_ session: BleDeviceSession, _ discoveredServices: [CBUUID]) -> Bool {
        let hrAvailable = discoveredServices.contains(BleHrClient.HR_SERVICE) && hasHrClient(session)
        let pmdAvailable = discoveredServices.contains(BlePmdClient.PMD_SERVICE) && hasPmdClient(session)
        return hrAvailable || pmdAvailable
    }

    private func isPmdReady(_ session: BleDeviceSession) -> AnyPublisher<FeatureState, Never> {
        guard let pmdClient = session.fetchGattClient(BlePmdClient.PMD_SERVICE) as? BlePmdClient else {
            return Just(.notAvailable).eraseToAnyPublisher()
        }
        guard PolarServiceClientUtils.pmdNotificationsEnabled(session) else {
            return Just(.notReady).eraseToAnyPublisher()
        }
        return Future<FeatureState, Never> { promise in
            Task {
                let features = (try? await pmdClient.readFeature(true)) ?? Set<PmdMeasurementType>()
                promise(.success(features.contains { $0.isRawMeasurementDataType() } ? .ready : .notAvailable))
            }
        }.eraseToAnyPublisher()
    }

    private func isAnyPmdMeasurementTypeReady(_ session: BleDeviceSession, types: [PmdMeasurementType]) -> AnyPublisher<FeatureState, Never> {
        guard let pmdClient = session.fetchGattClient(BlePmdClient.PMD_SERVICE) as? BlePmdClient else {
            return Just(.notAvailable).eraseToAnyPublisher()
        }
        guard PolarServiceClientUtils.pmdNotificationsEnabled(session) else {
            return Just(.notReady).eraseToAnyPublisher()
        }
        return Future<FeatureState, Never> { promise in
            Task {
                let features = (try? await pmdClient.readFeature(true)) ?? Set<PmdMeasurementType>()
                promise(.success(features.contains(where: { types.contains($0) }) ? .ready : .notAvailable))
            }
        }.eraseToAnyPublisher()
    }

    private func isOnlineStreamingFeatureReady(_ session: BleDeviceSession) -> AnyPublisher<FeatureState, Never> {
        isHeartRateFeatureReady(session).zip(isPmdReady(session))
            .map { hr, pmd -> FeatureState in
                if hr == .ready || pmd == .ready { return .ready }
                if hr == .notAvailable && pmd == .notAvailable { return .notAvailable }
                return .notReady
            }
            .eraseToAnyPublisher()
    }

    private func isFtpReady(_ session: BleDeviceSession) -> AnyPublisher<FeatureState, Never> {
        guard session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient != nil else {
            return Just(.notAvailable).eraseToAnyPublisher()
        }
        let state: FeatureState = PolarServiceClientUtils.psFtpNotificationsEnabled(session) ? .ready : .notReady
        return Just(state).eraseToAnyPublisher()
    }
    
    private func isOfflineRecordingFeatureAvailable(_ session: BleDeviceSession, _ discoveredServices: [CBUUID]) -> Bool {
        return discoveredServices.contains(BlePmdClient.PMD_SERVICE) &&
               discoveredServices.contains(BlePsFtpClient.PSFTP_SERVICE) &&
               hasPmdClient(session) &&
               hasPsFtpClient(session)
    }

    private func isOfflineRecordingFeatureReady(_ session: BleDeviceSession) -> AnyPublisher<FeatureState, Never> {
        isAnyPmdMeasurementTypeReady(session, types: [.offline_recording, .offline_hr]).zip(isFtpReady(session))
            .map { pmd, ftp -> FeatureState in
                if ftp == .notAvailable || pmd == .notAvailable { return .notAvailable }
                if ftp == .ready && pmd == .ready { return .ready }
                return .notReady
            }
            .eraseToAnyPublisher()
    }

    private func isH10ExerciseFeatureAvailable(_ session: BleDeviceSession, _ discoveredServices: [CBUUID]) -> Bool {
        return discoveredServices.contains(BlePsFtpClient.PSFTP_SERVICE) &&
               hasPsFtpClient(session) &&
               BlePolarDeviceCapabilitiesUtility.isRecordingSupported(session.advertisementContent.polarDeviceType)
    }

    private func isH10ExerciseFeatureReady(_ session: BleDeviceSession) -> AnyPublisher<FeatureState, Never> {
        guard BlePolarDeviceCapabilitiesUtility.fileSystemType(session.advertisementContent.polarDeviceType) == .h10FileSystem else {
            return Just(.notAvailable).eraseToAnyPublisher()
        }
        let state: FeatureState = PolarServiceClientUtils.psFtpNotificationsEnabled(session) ? .ready : .notReady
        return Just(state).eraseToAnyPublisher()
    }

    private func isOfflineExerciseV2FeatureReady(_ session: BleDeviceSession) -> AnyPublisher<FeatureState, Never> {
        guard hasPsFtpClient(session) else { return Just(.notAvailable).eraseToAnyPublisher() }
        guard PolarServiceClientUtils.psFtpNotificationsEnabled(session) else { return Just(.notReady).eraseToAnyPublisher() }
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else {
            return Just(.notAvailable).eraseToAnyPublisher()
        }
        return Future<FeatureState, Never> { promise in
            Task {
                do {
                    let supported = try await self.checkDmExerciseSupport(client)
                    promise(.success(supported ? .ready : .notAvailable))
                } catch {
                    promise(.success(.notReady))
                }
            }
        }.eraseToAnyPublisher()
    }

    private func isPolarDeviceTimeFeatureAvailable(_ session: BleDeviceSession, _ discoveredServices: [CBUUID]) -> Bool {
        return discoveredServices.contains(BlePsFtpClient.PSFTP_SERVICE) && hasPsFtpClient(session)
    }

    private func isPolarDeviceTimeFeatureReady(_ session: BleDeviceSession) -> AnyPublisher<FeatureState, Never> {
        let state: FeatureState = PolarServiceClientUtils.psFtpNotificationsEnabled(session) ? .ready : .notReady
        return Just(state).eraseToAnyPublisher()
    }

    private func isSdkModeFeatureAvailable(_ session: BleDeviceSession, _ discoveredServices: [CBUUID]) -> Bool {
        return discoveredServices.contains(BlePmdClient.PMD_SERVICE) && hasPmdClient(session)
    }

    private func isSdkModeFeatureReady(_ session: BleDeviceSession) -> AnyPublisher<FeatureState, Never> {
        isAnyPmdMeasurementTypeReady(session, types: [.sdkMode])
    }

    private func isLedAnimationFeatureAvailable(_ session: BleDeviceSession, _ discoveredServices: [CBUUID]) -> Bool {
        return discoveredServices.contains(BlePmdClient.PMD_SERVICE) &&
               discoveredServices.contains(BlePsFtpClient.PSFTP_SERVICE) &&
               hasPmdClient(session) &&
               hasPsFtpClient(session)
    }

    private func isLedAnimationFeatureReady(_ session: BleDeviceSession) -> AnyPublisher<FeatureState, Never> {
        isAnyPmdMeasurementTypeReady(session, types: [.sdkMode]).zip(isFtpReady(session))
        .map { pmd, ftp -> FeatureState in
            if ftp == .notAvailable || pmd == .notAvailable { return .notAvailable }
            if ftp == .ready && pmd == .ready { return .ready }
            return .notReady
        }
        .eraseToAnyPublisher()
    }

    private func isPolarActivityDataFeatureAvailable(_ session: BleDeviceSession, _ discoveredServices: [CBUUID]) -> Bool {
        return discoveredServices.contains(BlePsFtpClient.PSFTP_SERVICE) &&
               hasPsFtpClient(session) &&
               BlePolarDeviceCapabilitiesUtility.isActivityDataSupported(session.advertisementContent.polarDeviceType)
    }

    private func isPolarActivityDataFeatureReady(_ session: BleDeviceSession) -> AnyPublisher<FeatureState, Never> {
        let deviceModel = PolarAdvDataUtility.extractDeviceModelFromName(session.advertisementContent.name)
        guard BlePolarDeviceCapabilitiesUtility.isActivityDataSupported(deviceModel) else {
            return Just(.notAvailable).eraseToAnyPublisher()
        }
        return isFtpReady(session)
    }

    private func isPolarTrainingDataFeatureAvailable(_ session: BleDeviceSession, _ discoveredServices: [CBUUID]) -> Bool {
        return discoveredServices.contains(BlePsFtpClient.PSFTP_SERVICE) && hasPsFtpClient(session)
    }

    private func isPolarTrainingDataFeatureReady(_ session: BleDeviceSession) -> AnyPublisher<FeatureState, Never> {
        isFtpReady(session)
    }

    private func isPolarSleepFeatureAvailable(_ session: BleDeviceSession, _ discoveredServices: [CBUUID]) -> Bool {
        return discoveredServices.contains(BlePsFtpClient.PSFTP_SERVICE) &&
               hasPsFtpClient(session) &&
               BlePolarDeviceCapabilitiesUtility.isActivityDataSupported(session.advertisementContent.polarDeviceType)
    }

    private func isPolarSleepFeatureReady(_ session: BleDeviceSession) -> AnyPublisher<FeatureState, Never> {
        isFtpReady(session)
    }

    private func isPolarDeviceControlFeatureAvailable(_ session: BleDeviceSession, _ discoveredServices: [CBUUID]) -> Bool {
        return discoveredServices.contains(BlePsFtpClient.PSFTP_SERVICE) && hasPsFtpClient(session)
    }

    private func isPolarDeviceControlFeatureReady(_ session: BleDeviceSession) -> AnyPublisher<FeatureState, Never> {
        isFtpReady(session)
    }

    private func isPolarFileTransferFeatureAvailable(_ session: BleDeviceSession, _ discoveredServices: [CBUUID]) -> Bool {
        return discoveredServices.contains(BlePsFtpClient.PSFTP_SERVICE) && hasPsFtpClient(session)
    }

    private func isPolarFileTransferFeatureReady(_ session: BleDeviceSession) -> AnyPublisher<FeatureState, Never> {
        isFtpReady(session)
    }

    private func isHtsFeatureAvailable(_ session: BleDeviceSession, _ discoveredServices: [CBUUID]) -> Bool {
        return discoveredServices.contains(HealthThermometer.HTS_SERVICE) && hasHtsClient(session)
    }

    private func isHtsFeatureReady(_ session: BleDeviceSession) -> AnyPublisher<FeatureState, Never> {
        guard let htsClient = session.fetchGattClient(HealthThermometer.HTS_SERVICE) as? BleHtsClient else {
            return Just(.notAvailable).eraseToAnyPublisher()
        }
        let state: FeatureState = htsClient.isCharacteristicNotificationEnabled(HealthThermometer.TEMPERATURE_MEASUREMENT) ? .ready : .notReady
        return Just(state).eraseToAnyPublisher()
    }

    private func isPolarTemperatureDataFeatureAvailable(_ session: BleDeviceSession, _ discoveredServices: [CBUUID]) -> Bool {
        return discoveredServices.contains(BlePsFtpClient.PSFTP_SERVICE) &&
               hasPsFtpClient(session) &&
               BlePolarDeviceCapabilitiesUtility.isActivityDataSupported(session.advertisementContent.polarDeviceType)
    }

    private func isPolarTemperatureDataFeatureReady(_ session: BleDeviceSession) -> AnyPublisher<FeatureState, Never> {
        isFtpReady(session)
    }

    private func isPolarFirmwareUpdateFeatureAvailable(_ session: BleDeviceSession, _ discoveredServices: [CBUUID]) -> Bool {
        return discoveredServices.contains(BlePsFtpClient.PSFTP_SERVICE) &&
               hasPsFtpClient(session) &&
               BlePolarDeviceCapabilitiesUtility.isFirmwareUpdateSupported(session.advertisementContent.polarDeviceType)
    }

    private func isPolarFirmwareUpdateFeatureReady(_ session: BleDeviceSession) -> AnyPublisher<FeatureState, Never> {
        isFtpReady(session)
    }

    private func isFeatureConfigurationServiceFeatureAvailable(_ session: BleDeviceSession, _ discoveredServices: [CBUUID]) -> Bool {
        return discoveredServices.contains(BlePfcClient.PFC_SERVICE) && hasPfcClient(session)
    }

    private func isFeatureConfigurationServiceFeatureReady(_ session: BleDeviceSession) -> AnyPublisher<FeatureState, Never> {
        guard let pfcClient = session.fetchGattClient(BlePfcClient.PFC_SERVICE) as? BlePfcClient else {
            return Just(.notAvailable).eraseToAnyPublisher()
        }
        let state: FeatureState = pfcClient.isServiceDiscovered() ? .ready : .notReady
        return Just(state).eraseToAnyPublisher()
    }

    private func isPolarSpo2TestDataFeatureAvailable(_ session: BleDeviceSession, _ discoveredServices: [CBUUID]) -> Bool {
        return discoveredServices.contains(BlePsFtpClient.PSFTP_SERVICE) && hasPsFtpClient(session)
    }

    private func isPolarSpo2TestDataFeatureReady(_ session: BleDeviceSession) -> AnyPublisher<FeatureState, Never> {
        isFtpReady(session)
    }

    private func isWatchFacesConfigurationFeatureAvailable(_ session: BleDeviceSession, _ discoveredServices: [CBUUID]) -> Bool {
        guard !BlePolarDeviceCapabilitiesUtility.isDeviceSensor(session.advertisementContent.polarDeviceType) else {
            return false
        }
        return discoveredServices.contains(BlePsFtpClient.PSFTP_SERVICE) && hasPsFtpClient(session)
    }

    private func isPolarAlarmFeatureAvailable(_ session: BleDeviceSession, _ discoveredServices: [CBUUID]) -> Bool {
        return discoveredServices.contains(BlePsFtpClient.PSFTP_SERVICE) && hasPsFtpClient(session)
    }

    private func isWatchFacesConfigurationFeatureReady(_ session: BleDeviceSession) -> AnyPublisher<FeatureState, Never> {
        return isFtpReady(session)
    }
    
    private func isMemfaultStreamingFeatureAvailable(_ session: BleDeviceSession, _ discoveredServices: [CBUUID]) -> Bool {
        let available = discoveredServices.contains(BleMdsClient.MDS_SERVICE) && hasMdsClient(session)
        let deviceId = session.advertisementContent.polarDeviceId
        if available {
            telemetryAvailabilityLock.lock()
            telemetryAvailabilityMap[deviceId] = [.memfault_mds]
            telemetryAvailabilityLock.unlock()
        }

        return available
    }
    
    private func isFeatureAvailable(_ session: BleDeviceSession, _ discoveredServices: [CBUUID], feature: PolarBleSdkFeature) -> Bool {
        switch feature {
        case .feature_hr:
            return isHeartRateFeatureAvailable(session, discoveredServices)
        case .feature_device_info:
            return isDeviceInfoFeatureAvailable(session, discoveredServices)
        case .feature_battery_info:
            return isBatteryInfoFeatureAvailable(session, discoveredServices)
        case .feature_polar_online_streaming:
            return isOnlineStreamingFeatureAvailable(session, discoveredServices)
        case .feature_polar_offline_recording:
            return isOfflineRecordingFeatureAvailable(session, discoveredServices)
        case .feature_polar_offline_exercise_v2:
            return isOfflineExerciseV2FeatureAvailable(session, discoveredServices)
        case .feature_polar_h10_exercise_recording:
            return isH10ExerciseFeatureAvailable(session, discoveredServices)
        case .feature_polar_device_time_setup:
            return isPolarDeviceTimeFeatureAvailable(session, discoveredServices)
        case .feature_polar_sdk_mode:
            return isSdkModeFeatureAvailable(session, discoveredServices)
        case .feature_polar_led_animation:
            return isLedAnimationFeatureAvailable(session, discoveredServices)
        case .feature_polar_activity_data:
            return isPolarActivityDataFeatureAvailable(session, discoveredServices)
        case .feature_polar_training_data:
            return isPolarTrainingDataFeatureAvailable(session, discoveredServices)
        case .feature_polar_sleep_data:
            return isPolarSleepFeatureAvailable(session, discoveredServices)
        case .feature_polar_device_control:
            return isPolarDeviceControlFeatureAvailable(session, discoveredServices)
        case .feature_polar_firmware_update:
            return isPolarFirmwareUpdateFeatureAvailable(session, discoveredServices)
        case .feature_polar_features_configuration_service:
            return isFeatureConfigurationServiceFeatureAvailable(session, discoveredServices)
        case .feature_polar_file_transfer:
            return isPolarFileTransferFeatureAvailable(session, discoveredServices)
        case .feature_hts:
            return isHtsFeatureAvailable(session, discoveredServices)
        case .feature_polar_temperature_data:
            return isPolarTemperatureDataFeatureAvailable(session, discoveredServices)
        case .feature_polar_spo2_test_data:
            return isPolarSpo2TestDataFeatureAvailable(session, discoveredServices)
        case .feature_polar_watch_faces_configuration:
            return isWatchFacesConfigurationFeatureAvailable(session, discoveredServices)
        case .feature_polar_alarm:
            return isPolarAlarmFeatureAvailable(session, discoveredServices)
        case .feature_telemetry_data_streaming:
            return isMemfaultStreamingFeatureAvailable(session, discoveredServices)
        }
    }

    private func isFeatureReady(_ session: BleDeviceSession, feature: PolarBleSdkFeature) -> AnyPublisher<FeatureState, Never> {
        switch feature {
        case .feature_hr:
            return isHeartRateFeatureReady(session)
        case .feature_device_info:
            return isDeviceInfoFeatureReady(session)
        case .feature_battery_info:
            return isBatteryInfoFeatureReady(session)
        case .feature_polar_online_streaming:
            return isOnlineStreamingFeatureReady(session)
        case .feature_polar_offline_recording:
            return isOfflineRecordingFeatureReady(session)
        case .feature_polar_offline_exercise_v2:
            return isOfflineExerciseV2FeatureReady(session)
        case .feature_polar_h10_exercise_recording:
            return isH10ExerciseFeatureReady(session)
        case .feature_polar_device_time_setup:
            return isPolarDeviceTimeFeatureReady(session)
        case .feature_polar_sdk_mode:
            return isSdkModeFeatureReady(session)
        case .feature_polar_led_animation:
            return isLedAnimationFeatureReady(session)
        case .feature_polar_activity_data:
            return isPolarActivityDataFeatureReady(session)
        case .feature_polar_training_data:
            return isPolarTrainingDataFeatureReady(session)
        case .feature_polar_sleep_data:
            return isPolarSleepFeatureReady(session)
        case .feature_polar_device_control:
            return isPolarDeviceControlFeatureReady(session)
        case .feature_polar_firmware_update:
            return isPolarFirmwareUpdateFeatureReady(session)
        case .feature_polar_features_configuration_service:
            return isFeatureConfigurationServiceFeatureReady(session)
        case .feature_polar_file_transfer:
            return isPolarFileTransferFeatureReady(session)
        case .feature_hts:
            return isHtsFeatureReady(session)
        case .feature_polar_temperature_data:
            return isPolarTemperatureDataFeatureReady(session)
        case .feature_polar_spo2_test_data:
            return isPolarSpo2TestDataFeatureReady(session)
        case .feature_polar_watch_faces_configuration:
            return isWatchFacesConfigurationFeatureReady(session)
        case .feature_polar_alarm:
            return isFtpReady(session)
        case .feature_telemetry_data_streaming:
            return isMdsReady(session)
        }
    }

    private struct FeaturesStates {
        // Features that are not available, due e.g. missing service/client
        let notAvailable: Set<PolarBleSdkFeature>
        // Features that are ready
        let ready: Set<PolarBleSdkFeature>
        // Features not yet ready
        let notReady: Set<PolarBleSdkFeature>
    }

    private func checkFeaturesReady(session: BleDeviceSession, featuresToCheck: [PolarBleSdkFeature]) -> AnyPublisher<FeaturesStates, Never> {
        if featuresToCheck.isEmpty {
            return Just(FeaturesStates(notAvailable: [], ready: [], notReady: [])).eraseToAnyPublisher()
        }
        let publishers = featuresToCheck.map { feature in
            isFeatureReady(session, feature: feature)
                .map { state in (feature, state) }
                .eraseToAnyPublisher()
        }
        return Publishers.MergeMany(publishers)
            .collect()
            .map { results -> FeaturesStates in
                var notAvailable = Set<PolarBleSdkFeature>()
                var ready = Set<PolarBleSdkFeature>()
                var notReady = Set<PolarBleSdkFeature>()
                for (feature, state) in results {
                    switch state {
                    case .notAvailable: notAvailable.insert(feature)
                    case .ready: ready.insert(feature)
                    case .notReady: notReady.insert(feature)
                    }
                }
                return FeaturesStates(notAvailable: notAvailable, ready: ready, notReady: notReady)
            }
            .eraseToAnyPublisher()
    }

    private func isOfflineExerciseV2FeatureAvailable(
        _ session: BleDeviceSession,
        _ discoveredServices: [CBUUID]
    ) -> Bool {
        guard discoveredServices.contains(BlePsFtpClient.PSFTP_SERVICE) else {
            return false
        }
        do {
            let ftpSession = try serviceClientUtils.sessionFtpClientReady(
                session.advertisementContent.polarDeviceIdUntouched
            )
            guard ftpSession.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) is BlePsFtpClient else {
                return false
            }
            return true
        } catch {
            return false
        }
    }

    // hook clients based on services available
    fileprivate func setupDevice(_ session: BleDeviceSession) {
        let deviceId = session.advertisementContent.polarDeviceIdUntouched.count != 0 ?
            session.advertisementContent.polarDeviceIdUntouched :
            session.address.uuidString

        // Collect all discovered services, then kick off feature readiness checking
        Task { [weak self] in
            guard let self = self else { return }
            for attempt in 0..<3 {
                var discoveredServices: [CBUUID] = []
                do {
                    for try await uuid in session.monitorServicesDiscovered(true) {
                        discoveredServices.append(uuid)
                    }
                    let requestedFeatures = self.features.isEmpty ? PolarBleSdkFeature.allCases : Array(self.features)
                    self.makeFeaturesReadyCallbackWhenReady(session: session, discoveredServices: discoveredServices, requestedFeatures: requestedFeatures)
                    return
                } catch {
                    self.logMessage("Error collecting services (attempt \(attempt + 1)/3): \(error)")
                    guard !session.hasEstablishedConnection, attempt < 2 else {
                        let requestedFeatures = self.features.isEmpty ? PolarBleSdkFeature.allCases : Array(self.features)
                        let deviceId = session.advertisementContent.polarDeviceIdUntouched.isEmpty ? session.address.uuidString : session.advertisementContent.polarDeviceIdUntouched
                        self.notifyFeaturesReadiness(deviceId, ready: [], unavailable: requestedFeatures)
                        return
                    }
                    session.retryServiceDiscovery()
                    try? await Task.sleep(nanoseconds: 500_000_000)
                }
            }
        }

        // Setup individual service clients as they are discovered
        Task { [weak self] in
            guard let self = self else { return }
            do {
                for try await uuid in session.monitorServicesDiscovered(true) {
                    guard let client = session.fetchGattClient(uuid) else { continue }
                    // Cached services are emitted again when characteristic discovery completes (e.g. after
                    // state restoration), and .sessionOpen can be reported again without a disconnect.
                    guard self.markServiceInitialized(uuid, deviceId: deviceId) else { continue }
                    switch uuid {
                    case BleHrClient.HR_SERVICE:
                        if self.automaticallySubscribeToHrNotifications, let hrClient = client as? BleHrClient {
                            self.startHrObserver(hrClient, deviceId: deviceId)
                        }
                    case BleBasClient.BATTERY_SERVICE:
                        let batteryClient = client as! BleBasClient
                        Task { [weak self] in
                            guard let self = self else { return }
                            for try await level in batteryClient.monitorBatteryStatus(true) {
                                self.deviceInfoObserver?.batteryLevelReceived(deviceId, batteryLevel: UInt(level))
                            }
                        }
                        Task { [weak self] in
                            guard let self = self else { return }
                            for try await status in batteryClient.monitorChargingStatus(true) {
                                self.deviceInfoObserver?.batteryChargingStatusReceived(deviceId, chargingStatus: status)
                            }
                        }
                        Task { [weak self] in
                            guard let self = self else { return }
                            for try await state in batteryClient.monitorPowerSourcesState(true) {
                                self.deviceInfoObserver?.batteryPowerSourcesStateReceived(deviceId, powerSourcesState: state)
                            }
                        }
                    case BleDisClient.DIS_SERVICE:
                        let disClient = client as! BleDisClient
                        Task { [weak self] in
                            guard let self = self else { return }
                            for try await (cbuuid, value) in disClient.readDisInfo(true) {
                                self.deviceInfoObserver?.disInformationReceived(deviceId, uuid: cbuuid, value: value)
                            }
                        }
                        Task { [weak self] in
                            guard let self = self else { return }
                            for try await (cbuuid, value) in disClient.readDisInfoWithKeysAsStrings(true) {
                                self.deviceInfoObserver?.disInformationReceivedWithKeysAsStrings(deviceId, key: cbuuid, value: value)
                            }
                        }
                    case BlePmdClient.PMD_SERVICE:
                        Task {
                            try? await (client as! BlePmdClient).clientReady(true).awaitCompletion()
                        }
                    case BleMdsClient.MDS_SERVICE:
                        Task { [weak self] in
                            guard let self = self else { return }
                            do {
                                let config = try await self.getDeviceTelemetryConfiguration(telemetryType: .memfault_mds, deviceId)
                                self.logMessage("MDS ready for \(deviceId): deviceId=\(String(describing: config?.deviceIdentifier)) uri=\(String(describing: config?.dataUri)) supportedFeatures=\(String(describing: config?.supportedFeatures))")
                            } catch {
                                self.logMessage("MDS setup failed for \(deviceId): \(error)")
                            }
                        }
                    default:
                        break
                    }
                }
                self.logMessage("device setup completed")
            } catch {
                self.logMessage("device setup error: \(error)")
            }
        }
    }

    /// Returns true only the first time a service is seen for the current connection.
    private func markServiceInitialized(_ uuid: CBUUID, deviceId: String) -> Bool {
        readyFeaturesLock.withLock { initializedServices[deviceId, default: []].insert(uuid).inserted }
    }

    private func makeFeaturesReadyCallbackWhenReady(session: BleDeviceSession, discoveredServices: [CBUUID], requestedFeatures: [PolarBleSdkFeature]) {
        let deviceId = session.advertisementContent.polarDeviceIdUntouched.count != 0 ?
            session.advertisementContent.polarDeviceIdUntouched :
            session.address.uuidString

        let availableFeaturesSet = Set(requestedFeatures.filter { feature in
            isFeatureAvailable(session, discoveredServices, feature: feature)
        })

        if availableFeaturesSet.isEmpty {
            self.notifyFeaturesReadiness(deviceId, ready: [], unavailable: requestedFeatures)
            return
        }

        var featuresToCheck = availableFeaturesSet
        var readyFeatures = Set<PolarBleSdkFeature>()
        var polledUnavailableFeatures = Set<PolarBleSdkFeature>()
        var allReadyCallbackSent = false
        let deadline = Date().addingTimeInterval(10.0)

        let cancellable = Timer.publish(every: 0.25, on: .main, in: .default)
            .autoconnect()
            .prepend(Date())
            .setFailureType(to: Never.self)
            .prefix(while: { [weak self] _ in
                self != nil && !featuresToCheck.isEmpty && Date() < deadline
                    && session.state == BleDeviceSession.DeviceSessionState.sessionOpen
            })
            .flatMap(maxPublishers: .max(1)) { [weak self] _ -> AnyPublisher<FeaturesStates, Never> in
                guard let self else { return Empty().eraseToAnyPublisher() }
                return self.checkFeaturesReady(session: session, featuresToCheck: Array(featuresToCheck))
            }
            .receive(on: DispatchQueue.main)
            .handleEvents(receiveCompletion: { [weak self] _ in
                guard let self else { return }
                if !allReadyCallbackSent {
                    let orderedReadyFeatures = requestedFeatures.filter { readyFeatures.contains($0) }
                    let orderedUnavailableFeatures = requestedFeatures.filter { !availableFeaturesSet.contains($0) || polledUnavailableFeatures.contains($0) }
                    BleLogger.trace("Timeout/disconnect, calling bleSdkFeaturesReadiness with ready: \(orderedReadyFeatures), unavailable: \(orderedUnavailableFeatures)")
                    self.notifyFeaturesReadiness(deviceId, ready: orderedReadyFeatures, unavailable: orderedUnavailableFeatures)
                }
                _ = self.readyFeaturesLock.withLock { self.featureCheckSubscriptions.removeValue(forKey: deviceId) }
            })
            .sink { [weak self] states in
                guard let self else { return }
                let newlyReadyFeatures = states.ready
                let notAvailableFeatures = states.notAvailable

                for feature in newlyReadyFeatures where !readyFeatures.contains(feature) {
                    self.deviceFeaturesObserver?.bleSdkFeatureReady(deviceId, feature: feature)
                    readyFeatures.insert(feature)
                    _ = self.readyFeaturesLock.withLock {
                        self.readyFeaturesMap[deviceId, default: []].insert(feature)
                    }
                }

                featuresToCheck.subtract(newlyReadyFeatures)
                featuresToCheck.subtract(notAvailableFeatures)
                polledUnavailableFeatures.formUnion(notAvailableFeatures)

                if !newlyReadyFeatures.isEmpty || !notAvailableFeatures.isEmpty {
                    BleLogger.trace("Features ready: \(newlyReadyFeatures), not available: \(notAvailableFeatures), still checking: \(featuresToCheck)")
                }

                if !allReadyCallbackSent && featuresToCheck.isEmpty {
                    BleLogger.trace("All features ready, calling bleSdkFeaturesReadiness")
                    session.markConnectionEstablished()
                    let orderedReadyFeatures = requestedFeatures.filter { availableFeaturesSet.contains($0) && !polledUnavailableFeatures.contains($0) }
                    let orderedUnavailableFeatures = requestedFeatures.filter { !availableFeaturesSet.contains($0) || polledUnavailableFeatures.contains($0) }
                    self.notifyFeaturesReadiness(deviceId, ready: orderedReadyFeatures, unavailable: orderedUnavailableFeatures)
                    allReadyCallbackSent = true
                }
            }
        readyFeaturesLock.withLock { featureCheckSubscriptions[deviceId] = cancellable }
    }

    func notifyDeviceConnected(_ info: PolarDeviceInfo) {
        _ = readyFeaturesLock.withLock { openedDeviceIds.insert(info.deviceId) }
        observer?.deviceConnected(info)
    }

    func notifyFeaturesReadiness(_ deviceId: String, ready: [PolarBleSdkFeature], unavailable: [PolarBleSdkFeature]) {
        readyFeaturesLock.withLock { lastFeaturesReadiness[deviceId] = (ready, unavailable) }
        deviceFeaturesObserver?.bleSdkFeaturesReadiness(deviceId, ready: ready, unavailable: unavailable)
    }

    /// Send the stored `deviceConnected` and feature readiness callbacks again for an open session.
    /// An app that asks to connect an open device, for example after the system restored the connection,
    /// can have lost the first callbacks.
    func replayOpenSessionCallbacks(_ info: PolarDeviceInfo) {
        let (connectedOpened, readiness) = readyFeaturesLock.withLock {
            (openedDeviceIds.contains(info.deviceId), lastFeaturesReadiness[info.deviceId])
        }
        let sendReadiness = { [weak self] in
            guard let readiness else { return }
            DispatchQueue.main.async {
                readiness.ready.forEach { self?.deviceFeaturesObserver?.bleSdkFeatureReady(info.deviceId, feature: $0) }
                self?.deviceFeaturesObserver?.bleSdkFeaturesReadiness(info.deviceId, ready: readiness.ready, unavailable: readiness.unavailable)
            }
        }
        if connectedOpened {
            // Send the feature callbacks after deviceConnected, as in the normal flow.
            scheduler.async { [weak self] in
                self?.observer?.deviceConnected(info)
                sendReadiness()
            }
        } else {
            sendReadiness()
        }
    }

    private func startHrObserver(_ client: BleHrClient, deviceId: String) {
        Task { [weak self] in
            do {
                for try await value in client.observeHrNotifications(true) {
                    self?.deviceHrObserver?.hrValueReceived(
                        deviceId, data: (hr: UInt8(clamping: value.hr), rrs: value.rrs, rrsMs: value.rrsMs,
                                         contact: value.sensorContact, contactSupported: value.sensorContactSupported))
                }
            } catch {
                self?.logMessage("HR observer error: \(error)")
            }
        }
    }
}

extension PolarBleApiImpl: BleLoggerProtocol {
    func logMessage(_ message: String, privacy: OSLogPrivacy) {
        logMessage(message)
    }

    func logMessage(_ message: String) {
        logger?.message(message)
    }
}

extension PolarBleApiImpl {
    var sdkPlatformName: String {
#if os(iOS)
        return "iOS"
#elseif os(watchOS)
        return "watchOS"
#elseif os(tvOS)
        return "tvOS"
#elseif os(macOS)
        return "macOS"
#else
        return "Apple"
#endif
    }

    func emitSdkInitializationLog() {
        let featureSummary = features.map { String(describing: $0) }.sorted().joined(separator: ",")
        let message = "SDK initialized sdkVersion=\(PolarBleApiDefaultImpl.versionInfo()) platform=\(sdkPlatformName) osVersion=\(ProcessInfo.processInfo.operatingSystemVersionString) apiLevel=n/a features=[\(featureSummary)]"
        BleLogger.trace(message)
        logger?.message(message)
    }

    func logApiCall(_ method: String, _ params: (String, Any?)...) {
        let args = params.map { key, value in
            "\(key)=\(sanitizeForLog(name: key, value: value))"
        }.joined(separator: ", ")
        let message = args.isEmpty ? "[API] \(method)" : "[API] \(method)(\(args))"
        BleLogger.trace(message)
        logger?.message(message)
    }

    func sanitizeForLog(name: String, value: Any?) -> String {
        guard let value else { return "nil" }
        
        if let stringValue = value as? String {
            if isBLEAddressFormat(stringValue) { return sanitizeBLEAddress(stringValue) }
            if isPolarDeviceIdFormat(stringValue) { return sanitizePolarDeviceId(stringValue) }
            if isPathParameter(name) { return sanitizePathForLog(stringValue) }
        }
        
        if isSensitiveParameter(name) { return "<suppressed>" }
        if let data = value as? Data { return "<\(data.count) bytes>" }
        if let bytes = value as? [UInt8] { return "<\(bytes.count) bytes>" }
        if let collection = value as? any Collection { return "size=\(collection.count)" }
        if value is String || value is NSNumber || value is Bool || value is Date {
            return String(describing: value)
        }
        return "<\(String(describing: type(of: value)))>"
    }

    func isPolarDeviceIdFormat(_ value: String) -> Bool {
        let pattern = "^[0-9A-Fa-f]{8}$"
        return value.range(of: pattern, options: .regularExpression) != nil
    }

    func sanitizePolarDeviceId(_ value: String) -> String {
        guard value.count == 8 else { return "<suppressed>" }
        return "XXXXXX" + value.suffix(2)
    }

    func sanitizeBLEAddress(_ value: String) -> String {
        let components = value.split(separator: ":")
        guard components.count == 6 else { return value }
        return components.prefix(1).joined(separator: ":") + ":XX:XX:XX:XX:" + components.suffix(1).joined(separator: ":")
    }

    func isBLEAddressFormat(_ value: String) -> Bool {
        let pattern = "^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$"
        return value.range(of: pattern, options: .regularExpression) != nil
    }

    func isSensitiveParameter(_ name: String) -> Bool {
        let lower = name.lowercased()
        return lower.contains("identifier") ||
            lower.contains("deviceid") ||
            lower.contains("address") ||
            lower.contains("secret") ||
            lower.contains("token") ||
            lower.contains("password") ||
            lower.contains("email") ||
            lower.contains("phone") ||
            lower.contains("user") ||
            lower.contains("notification")
    }

    func isPathParameter(_ name: String) -> Bool {
        let lower = name.lowercased()
        return lower == "path" ||
            lower == "filepath" ||
            lower == "directorypath" ||
            lower == "folderpath" ||
            lower.hasSuffix(".path")
    }

    func sanitizePathForLog(_ path: String) -> String {
        let normalized = path.replacingOccurrences(of: "\\", with: "/")
        let lastSegment = normalized.split(separator: "/").last.map(String.init) ?? ""
        return lastSegment.isEmpty ? "<path>" : ".../\(lastSegment)"
    }
}

extension PolarBleApiImpl: PolarBleApi  {   
    
    
    func cleanup() {
       logApiCall("cleanup")
        _ = listener.removeAllSessions(
            Set(CollectionOfOne(BleDeviceSession.DeviceSessionState.sessionClosed)))
    }
    
    func polarFilter(_ enable: Bool) {
        logApiCall("polarFilter", ("enable", enable))
        listener.scanPreFilter = enable ? deviceFilter : nil
    }
    
    func searchForDevice() -> AsyncThrowingStream<PolarDeviceInfo, Error> {
        logApiCall("searchForDevice")
        return searchForDevice(withRequiredDeviceNamePrefix: nil)
    }

    func searchForDevice(withRequiredDeviceNamePrefix requiredDeviceNamePrefix: String? = "Polar") -> AsyncThrowingStream<PolarDeviceInfo, Error> {
        logApiCall("searchForDevice", ("withRequiredDeviceNamePrefix", requiredDeviceNamePrefix))
        return nearbyDevices(matching: requiredDeviceNamePrefix)
    }
    
    func searchForDevice(withNameContaining nameContaining: String? = "Polar") -> AsyncThrowingStream<PolarDeviceInfo, Error> {
        logApiCall("searchForDevice", ("withNameContaining", nameContaining))
        return nearbyDevices(matching: nameContaining)
    }

    private func nearbyDevices(matching namePattern: String?) -> AsyncThrowingStream<PolarDeviceInfo, Error> {
        return AsyncThrowingStream { continuation in
            let task = Task {
                var seenDeviceIds = Set<String>()
                do {
                    try await nearbyDeviceSessions()
                        .asyncForEach { sess in
                            let name = sess.advertisementContent.name
                            if let namePattern, !namePattern.isEmpty, !name.containsCaseInsensitive(namePattern) { return }
                            let deviceId = sess.advertisementContent.polarDeviceIdUntouched
                            guard seenDeviceIds.insert(deviceId).inserted else { return }
                            let hasSAGRFCFileSystem = BlePolarDeviceCapabilitiesUtility.fileSystemType(
                                sess.advertisementContent.polarDeviceType) == .polarFileSystemV2
                            continuation.yield((deviceId,
                                address: sess.address,
                                rssi: Int(sess.advertisementContent.medianRssi),
                                name: name,
                                connectable: sess.advertisementContent.isConnectable,
                                hasSAGRFCFileSystem: hasSAGRFCFileSystem))
                        }
                    continuation.finish()
                } catch {
                    continuation.finish(throwing: error)
                }
            }
            continuation.onTermination = { _ in task.cancel() }
        }
    }

    func startAutoConnectToDevice(_ rssi: Int, service: CBUUID?, polarDeviceType: String?) async throws {
        logApiCall("startAutoConnectToDevice", ("rssi", rssi), ("service", service?.uuidString), ("polarDeviceType", polarDeviceType))
        logMessage("[autoConnect] startAutoConnectToDevice: rssi=\(rssi) service=\(service?.uuidString ?? "nil") deviceType=\(polarDeviceType ?? "nil")")

        let timeoutInterval: TimeInterval = 2.0
        var collectedSessions: [BleDeviceSession] = []
        var firstMatchDate: Date? = nil

        try await listener.search(serviceList, identifiers: nil, fetchKnownDevices: false)
            .filter { (sess: BleDeviceSession) -> Bool in
                let medianRssi  = Int(sess.advertisementContent.medianRssi)
                let connectable = sess.isConnectable()
                let typeOk      = polarDeviceType == nil || polarDeviceType == sess.advertisementContent.polarDeviceType
                let serviceOk   = service == nil || sess.advertisementContent.containsService(service!)
                let passes      = medianRssi >= rssi && connectable && typeOk && serviceOk
                if passes && firstMatchDate == nil {
                    firstMatchDate = Date()
                }
                return passes
            }
            .prefix(while: { _ in
                guard let start = firstMatchDate else { return true }
                return Date().timeIntervalSince(start) < timeoutInterval
            })
            .asyncForEach { session in
                collectedSessions.append(session)
            }

        let sorted = collectedSessions.sorted { Int($0.advertisementContent.rssiFilter.rssi) > Int($1.advertisementContent.rssiFilter.rssi) }
        guard let best = sorted.first else {
            logMessage("[autoConnect] search complete — no matching device found")
            return
        }

        let deviceId = best.advertisementContent.polarDeviceIdUntouched.isEmpty
            ? best.address.uuidString : best.advertisementContent.polarDeviceIdUntouched
        logMessage("[autoConnect] connecting to best candidate: device=\(deviceId) rssi=\(best.advertisementContent.rssiFilter.rssi)")
#if os(watchOS)
        best.connectionType = .directConnection
#endif
        listener.openSessionDirect(best)
        logMessage("[autoConnect] search complete")
    }
    
    func connectToDevice(_ identifier: String) throws {
        logApiCall("connectToDevice", ("identifier", identifier))
        var session = try serviceClientUtils.fetchSession(identifier)
        if session?.disconnectedDueRemovedPairing == true {
            listener.removeSession(identifier)
            session = nil
        }
        if session == nil ||
            session?.state == BleDeviceSession.DeviceSessionState.sessionClosed ||
            session?.state == BleDeviceSession.DeviceSessionState.sessionClosing {
            connectSubscriptions[identifier]?.cancel()
            session = nil
        }
        if session != nil {
#if os(watchOS)
            session!.connectionType = .directConnection
#endif
            if session!.state == .sessionOpen {
                replayOpenSessionCallbacks(Self.deviceInfo(for: session!))
            }
            self.listener.openSessionDirect(session!)
        } else {
            let peripheralIdentifier = listener.knownPeripheralIdentifier(for: identifier)
            connectSubscriptions[identifier] = Task {
                do {
                    try await self.listener.search(
                        peripheralIdentifier == nil ? self.serviceList : nil,
                        identifiers: peripheralIdentifier.map { [$0] },
                        fetchKnownDevices: true
                    )
                        .receive(on: self.scheduler)
                        .filter { (sess: BleDeviceSession) -> Bool in
                            if let peripheralIdentifier {
                                return sess.address == peripheralIdentifier
                            }
                            return identifier.contains("-") ? sess.address.uuidString == identifier : sess.advertisementContent.polarDeviceIdUntouched == identifier
                        }
                        .prefix(1)
                        .asyncForEach { value in
#if os(watchOS)
                            value.connectionType = .directConnection
#endif
                            self.listener.openSessionDirect(value)
                        }
                    self.logMessage("connect search complete for \(identifier)")
                } catch {
                    self.logMessage("connect search error with device: \(identifier) error: \(error)")
                }
            }
        }
    }
    
    func disconnectFromDevice(_ identifier: String) throws {
        logApiCall("disconnectFromDevice", ("identifier", identifier))
        if let session = try serviceClientUtils.fetchSession(identifier) {
            if (session.state == BleDeviceSession.DeviceSessionState.sessionOpen ||
                session.state == BleDeviceSession.DeviceSessionState.sessionOpening ||
                session.state == BleDeviceSession.DeviceSessionState.sessionOpenPark){
                listener.closeSessionDirect(session)
            }
        }
        connectSubscriptions.removeValue(forKey: identifier)?.cancel()
    }
    
    func isFeatureReady(_ identifier: String, feature: PolarBleSdkFeature) -> Bool {
        logApiCall("isFeatureReady", ("identifier", identifier))
        return readyFeaturesLock.withLock { readyFeaturesMap[identifier]?.contains(feature) ?? false }
    }
    
    func setLocalTime(_ identifier: String, time: Date, zone: TimeZone) async throws {
        logApiCall("setLocalTime", ("identifier", identifier), ("time", time), ("zone", zone.identifier))
        let session = try self.serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else {
            throw PolarErrors.serviceNotFound
        }
        guard let pbLocalDateTime = PolarTimeUtils.dateToPbPftpSetLocalTime(time: time, zone: zone),
              let pbSystemDateTime = PolarTimeUtils.dateToPbPftpSetSystemTime(time: time) else {
            throw PolarErrors.dateTimeFormatFailed()
        }
        self.logMessage("set local time to \(time) and timeZone \(zone) in device \(identifier)")
        let paramsSetLocalTime = try pbLocalDateTime.serializedData()
        let paramsSetSystemTime = try pbSystemDateTime.serializedData()
        switch BlePolarDeviceCapabilitiesUtility.fileSystemType(session.advertisementContent.polarDeviceType) {
        case .unknownFileSystem: break
        case .h10FileSystem:
            _ = try await client.query(Protocol_PbPFtpQuery.setLocalTime.rawValue, parameters: paramsSetLocalTime as NSData)
        case .polarFileSystemV2:
            async let t1 = client.query(Protocol_PbPFtpQuery.setLocalTime.rawValue, parameters: paramsSetLocalTime as NSData)
            async let t2 = client.query(Protocol_PbPFtpQuery.setSystemTime.rawValue, parameters: paramsSetSystemTime as NSData)
            _ = try await (t1, t2)
        }
    }
    
    func getLocalTime(_ identifier: String) async throws -> Date {
        logApiCall("getLocalTime", ("identifier", identifier))
        let session = try self.serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else {
            throw PolarErrors.serviceNotFound
        }
        self.logMessage("get local time from device \(identifier)")
        switch BlePolarDeviceCapabilitiesUtility.fileSystemType(session.advertisementContent.polarDeviceType) {
        case .h10FileSystem, .unknownFileSystem:
            throw PolarErrors.operationNotSupported
        case .polarFileSystemV2:
            let data = try await client.query(Protocol_PbPFtpQuery.getLocalTime.rawValue, parameters: nil)
            let result = try Protocol_PbPFtpSetLocalTimeParams(serializedBytes: data as Data)
            return try PolarTimeUtils.dateFromPbPftpLocalDateTime(result)
        }
    }
    
    func getLocalTimeWithZone(_ identifier: String) async throws -> (Date, TimeZone) {
        logApiCall("getLocalTimeWithZone", ("identifier", identifier))
        let session = try self.serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else {
            throw PolarErrors.serviceNotFound
        }
        self.logMessage("get local time and timezone from device \(identifier)")
        switch BlePolarDeviceCapabilitiesUtility.fileSystemType(session.advertisementContent.polarDeviceType) {
        case .h10FileSystem, .unknownFileSystem:
            throw PolarErrors.operationNotSupported
        case .polarFileSystemV2:
            let data = try await client.query(Protocol_PbPFtpQuery.getLocalTime.rawValue, parameters: nil)
            let result = try Protocol_PbPFtpSetLocalTimeParams(serializedBytes: data as Data)
            let date = try PolarTimeUtils.dateFromPbPftpLocalDateTime(result)
            let offsetMinutes = Int(result.tzOffset)
            guard let tz = TimeZone(secondsFromGMT: offsetMinutes * 60) else {
                throw PolarErrors.messageDecodeFailed
            }
            return (date, tz)
        }
    }
    
    func getDiskSpace(_ identifier: String) async throws -> PolarDiskSpaceData {
        logApiCall("getDiskSpace", ("identifier", identifier))
        let session = try self.serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else {
            throw PolarErrors.serviceNotFound
        }
        let data = try await client.query(Protocol_PbPFtpQuery.getDiskSpace.rawValue, parameters: nil)
        let proto = try Protocol_PbPFtpDiskSpaceResult(serializedBytes: data as Data)
        return PolarDiskSpaceData.fromProto(proto: proto)
    }
    
    func startRecording(_ identifier: String, exerciseId: String, interval: RecordingInterval = RecordingInterval.interval_1s, sampleType: SampleType) async throws {
        logApiCall("startRecording", ("identifier", identifier), ("exerciseId", exerciseId), ("interval", interval.rawValue), ("sampleType", sampleType))
        guard exerciseId.count > 0 && exerciseId.count < 64 else { throw PolarErrors.invalidArgument() }
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as! BlePsFtpClient
        guard BlePolarDeviceCapabilitiesUtility.isRecordingSupported(session.advertisementContent.polarDeviceType) else { throw PolarErrors.operationNotSupported }
        var duration = PbDuration()
        duration.seconds = UInt32(interval.rawValue)
        var params = Protocol_PbPFtpRequestStartRecordingParams()
        params.recordingInterval = duration
        params.sampleDataIdentifier = exerciseId
        params.sampleType = sampleType == .hr ? PbSampleType.sampleTypeHeartRate : PbSampleType.sampleTypeRrInterval
        let queryParams = try params.serializedData()
        _ = try await client.query(Protocol_PbPFtpQuery.requestStartRecording.rawValue, parameters: queryParams as NSData)
    }

    
    func stopRecording(_ identifier: String) async throws {
        logApiCall("stopRecording", ("identifier", identifier))
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as! BlePsFtpClient
        guard BlePolarDeviceCapabilitiesUtility.isRecordingSupported(session.advertisementContent.polarDeviceType) else { throw PolarErrors.operationNotSupported }
        _ = try await client.query(Protocol_PbPFtpQuery.requestStopRecording.rawValue, parameters: nil)
    }

    
    func requestRecordingStatus(_ identifier: String) async throws -> PolarRecordingStatus {
        logApiCall("requestRecordingStatus", ("identifier", identifier))
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as! BlePsFtpClient
        guard BlePolarDeviceCapabilitiesUtility.isRecordingSupported(session.advertisementContent.polarDeviceType) else { throw PolarErrors.operationNotSupported }
        var data: NSData = NSData()
        do {
            data = try await client.query(Protocol_PbPFtpQuery.requestRecordingStatus.rawValue, parameters: nil)
        } catch let error as BlePsFtpException {
            if error._code == 201 {
                return (ongoing: false, entryId: "", false)
            }
        }
        guard data.length > 0 else {
            self.logMessage("request recording status for \(identifier) returned empty data, defaulting to not recording")
            return (ongoing: false, entryId: "", true)
        }
        let result = try Protocol_PbRequestRecordingStatusResult(serializedBytes: data as Data)
        return (ongoing: result.recordingOn, entryId: result.hasSampleDataIdentifier ? result.sampleDataIdentifier : "", true)
    }

    
    func removeExercise(_ identifier: String, entry: PolarExerciseEntry) async throws {
        logApiCall("removeExercise", ("identifier", identifier))
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as! BlePsFtpClient
        var operation = Protocol_PbPFtpOperation()
        switch BlePolarDeviceCapabilitiesUtility.fileSystemType(session.advertisementContent.polarDeviceType) {
        case .polarFileSystemV2:
            throw PolarErrors.polarBleSdkInternalException(description: "Other than H10 sensor is not supported by removeExercise API method. For other than H10 sensor use API deleteTrainingSession API method instead.")
        case .h10FileSystem:
            operation.command = .remove
            operation.path = entry.path
            let request = try operation.serializedData()
            _ = try await client.request(request)
        default:
            throw PolarErrors.operationNotSupported
        }
    }

    
    func startListenForPolarHrBroadcasts(_ identifiers: Set<String>?) -> AsyncThrowingStream<PolarHrBroadcastData, Error> {
        logApiCall("startListenForPolarHrBroadcasts")
        BleLogger.trace("Start Hr broadcast listener. Filtering: \(identifiers != nil)")
        return AsyncThrowingStream { continuation in
            let task = Task {
                do {
                    try await listener.search(serviceList, identifiers: nil)
                        .asyncForEach { session in
                            let hasSAGRFCFileSystem = BlePolarDeviceCapabilitiesUtility.fileSystemType(
                                session.advertisementContent.polarDeviceType) == .polarFileSystemV2
                            guard (identifiers == nil || identifiers!.contains(session.advertisementContent.polarDeviceIdUntouched)) &&
                                    session.advertisementContent.polarHrAdvertisementData.isPresent &&
                                    session.advertisementContent.polarHrAdvertisementData.isHrDataUpdated else { return }
                            continuation.yield((
                                deviceInfo: (session.advertisementContent.polarDeviceIdUntouched,
                                             address: session.address,
                                             rssi: Int(session.advertisementContent.rssiFilter.rssi),
                                             name: session.advertisementContent.name,
                                             connectable: session.advertisementContent.isConnectable,
                                             hasSAGRFCFileSystem: hasSAGRFCFileSystem),
                                hr: session.advertisementContent.polarHrAdvertisementData.hrValueForDisplay,
                                batteryStatus: session.advertisementContent.polarHrAdvertisementData.batteryStatus))
                        }
                    continuation.finish()
                } catch {
                    continuation.finish(throwing: error)
                }
            }
            continuation.onTermination = { _ in task.cancel() }
        }
    }
    
    func requestStreamSettings(_ identifier: String, feature: PolarDeviceDataType) async throws -> PolarSensorSetting {
        logApiCall("requestStreamSettings", ("identifier", identifier), ("feature", feature))
        BleLogger.trace("Request online stream settings. Feature: \(feature) Device: \(identifier)")
        switch feature {
        case .ecg: return try await querySettings(identifier, type: .ecg, recordingType: .online)
        case .acc: return try await querySettings(identifier, type: .acc, recordingType: .online)
        case .ppg: return try await querySettings(identifier, type: .ppg, recordingType: .online)
        case .magnetometer: return try await querySettings(identifier, type: .mgn, recordingType: .online)
        case .gyro: return try await querySettings(identifier, type: .gyro, recordingType: .online)
        case .temperature: return try await querySettings(identifier, type: .temperature, recordingType: .online)
        case .skinTemperature: return try await querySettings(identifier, type: .skinTemperature, recordingType: .online)
        case .pressure: return try await querySettings(identifier, type: .pressure, recordingType: .online)
        case .ppi, .hr, .derivedMeasurement: throw PolarErrors.operationNotSupported
        }
    }

    
    func requestFullStreamSettings(_ identifier: String, feature: PolarDeviceDataType) async throws -> PolarSensorSetting {
        logApiCall("requestFullStreamSettings", ("identifier", identifier), ("feature", feature))
        BleLogger.trace("Request full online stream settings. Feature: \(feature) Device: \(identifier)")
        switch feature {
        case .ecg: return try await queryFullSettings(identifier, type: .ecg, recordingType: .online)
        case .acc: return try await queryFullSettings(identifier, type: .acc, recordingType: .online)
        case .ppg: return try await queryFullSettings(identifier, type: .ppg, recordingType: .online)
        case .magnetometer: return try await queryFullSettings(identifier, type: .mgn, recordingType: .online)
        case .gyro: return try await queryFullSettings(identifier, type: .gyro, recordingType: .online)
        case .ppi, .hr, .temperature, .pressure, .skinTemperature, .derivedMeasurement: throw PolarErrors.operationNotSupported
        }
    }

    
    func getAvailableOnlineStreamDataTypes(_ identifier: String) async throws -> Set<PolarDeviceDataType> {
        logApiCall("getAvailableOnlineStreamDataTypes", ("identifier", identifier))
        var deviceData: Set<PolarDeviceDataType> = Set()
        if let hrSession = try? serviceClientUtils.sessionHrClientReady(identifier),
           hrSession.fetchGattClient(BleHrClient.HR_SERVICE) as? BleHrClient != nil {
            deviceData.insert(.hr)
        }
        let pmdSession = try serviceClientUtils.sessionPmdClientReady(identifier)
        guard let pmdClient = pmdSession.fetchGattClient(BlePmdClient.PMD_SERVICE) as? BlePmdClient else { return deviceData }
        let pmdFeature = try await pmdClient.readFeature(true)
        if pmdFeature.contains(.ecg) { deviceData.insert(.ecg) }
        if pmdFeature.contains(.acc) { deviceData.insert(.acc) }
        if pmdFeature.contains(.ppg) { deviceData.insert(.ppg) }
        if pmdFeature.contains(.ppi) { deviceData.insert(.ppi) }
        if pmdFeature.contains(.gyro) { deviceData.insert(.gyro) }
        if pmdFeature.contains(.mgn) { deviceData.insert(.magnetometer) }
        if pmdFeature.contains(.temperature) { deviceData.insert(.temperature) }
        if pmdFeature.contains(.pressure) { deviceData.insert(.pressure) }
        if pmdFeature.contains(.skinTemperature) { deviceData.insert(.skinTemperature) }
        return deviceData
    }

    
    func getAvailableHRServiceDataTypes(identifier: String) async throws -> Set<PolarDeviceDataType> {
        logApiCall("getAvailableHRServiceDataTypes", ("identifier", identifier))
        let session = try serviceClientUtils.sessionServiceReady(identifier, service: BleHrClient.HR_SERVICE)
        var deviceData: Set<PolarDeviceDataType> = Set()
        if let bleHrClient = session.fetchGattClient(BleHrClient.HR_SERVICE) as? BleHrClient, bleHrClient.isServiceDiscovered() {
            deviceData.insert(.hr)
        }
        return deviceData
    }

    
    func startEcgStreaming(_ identifier: String, settings: PolarSensorSetting) -> AsyncThrowingStream<PolarEcgData, Error> {
        logApiCall("startEcgStreaming", ("identifier", identifier), ("settings", settings))
        return startStreaming(identifier, type: .ecg, settings: settings) { client in client.observeEcg().map { $0.mapToPolarData() } }
    }

    
    func startAccStreaming(_ identifier: String, settings: PolarSensorSetting) -> AsyncThrowingStream<PolarAccData, Error> {
        logApiCall("startAccStreaming", ("identifier", identifier), ("settings", settings))
        return startStreaming(identifier, type: .acc, settings: settings) { client in client.observeAcc().map { $0.mapToPolarData() } }
    }

    func startGyroStreaming(_ identifier: String, settings: PolarSensorSetting) -> AsyncThrowingStream<PolarGyroData, Error> {
        logApiCall("startGyroStreaming", ("identifier", identifier), ("settings", settings))
        return startStreaming(identifier, type: .gyro, settings: settings) { client in client.observeGyro().map { $0.mapToPolarData() } }
    }

    
    func startMagnetometerStreaming(_ identifier: String, settings: PolarSensorSetting) -> AsyncThrowingStream<PolarMagnetometerData, Error> {
        logApiCall("startMagnetometerStreaming", ("identifier", identifier), ("settings", settings))
        return startStreaming(identifier, type: .mgn, settings: settings) { client in client.observeMagnetometer().map { $0.mapToPolarData() } }
    }


    
    func startPpgStreaming(_ identifier: String, settings: PolarSensorSetting) -> AsyncThrowingStream<PolarPpgData, Error> {
        logApiCall("startPpgStreaming", ("identifier", identifier), ("settings", settings))
        return startStreaming(identifier, type: .ppg, settings: settings) { client in client.observePpg().map { $0.mapToPolarData() } }
    }

    
    func startPpiStreaming(_ identifier: String) -> AsyncThrowingStream<PolarPpiData, Error> {
        logApiCall("startPpiStreaming", ("identifier", identifier))
        return startStreaming(identifier, type: .ppi, settings: PolarSensorSetting()) { client in client.observePpi().map { $0.mapToPolarData() } }
    }

    
    func startHrStreaming(_ identifier: String) -> AsyncThrowingStream<PolarHrData, Error> {
        logApiCall("startHrStreaming", ("identifier", identifier))
        if !automaticallySubscribeToHrNotifications {
            return AsyncThrowingStream { continuation in
                do {
                    let session = try serviceClientUtils.sessionHrClientReady(identifier)
                    guard let client = session.fetchGattClient(BleHrClient.HR_SERVICE) as? BleHrClient else {
                        throw PolarErrors.serviceNotFound
                    }
                    let stream = client.observeHrNotifications(true)
                    let task = Task {
                        do {
                            for try await notification in stream {
                                continuation.yield(Self.polarHrData(from: notification))
                            }
                            continuation.finish()
                        } catch { continuation.finish(throwing: self.handleError(error)) }
                    }
                    continuation.onTermination = { _ in task.cancel() }
                } catch {
                    continuation.finish(throwing: self.handleError(error))
                }
            }
        }
        // Create or reuse a multicast for this device so the BLE upstream is shared.
        let multicast: MulticastAsyncStream<BleHrClient.BleHrNotification> = readyFeaturesLock.withLock {
            if let existing = hrMulticasts[identifier] { return existing }
            let newMulticast = MulticastAsyncStream<BleHrClient.BleHrNotification> { [weak self] in
                AsyncThrowingStream { continuation in
                    guard let self else { continuation.finish(throwing: BleGattException.gattDisconnected); return }
                    let task = Task {
                        do {
                            let session = try self.serviceClientUtils.sessionServiceReady(identifier, service: BleHrClient.HR_SERVICE)
                            guard let bleHrClient = session.fetchGattClient(BleHrClient.HR_SERVICE) as? BleHrClient else {
                                continuation.finish(throwing: PolarErrors.serviceNotFound); return
                            }
                            for try await n in bleHrClient.observeHrNotifications(true) { continuation.yield(n) }
                            continuation.finish()
                        } catch { continuation.finish(throwing: error) }
                    }
                    continuation.onTermination = { _ in task.cancel() }
                }
            }
            hrMulticasts[identifier] = newMulticast
            return newMulticast
        }

        // Pass the HR gatt client's transport for the connection check.
        let transport: (any BleAttributeTransportProtocol)? = (try? serviceClientUtils.sessionServiceReady(identifier, service: BleHrClient.HR_SERVICE))
            .flatMap { ($0.fetchGattClient(BleHrClient.HR_SERVICE) as? BleHrClient)?.gattServiceTransmitter }
        let consumer = multicast.makeStream(transport: transport, checkConnection: true)
        return AsyncThrowingStream { continuation in
            let task = Task {
                do {
                    for try await notification in consumer {
                        continuation.yield(Self.polarHrData(from: notification))
                    }
                    continuation.finish()
                } catch { continuation.finish(throwing: self.handleError(error)) }
            }
            continuation.onTermination = { _ in task.cancel() }
        }
    }


    func startTemperatureStreaming(_ identifier: String, settings: PolarSensorSetting) -> AsyncThrowingStream<PolarTemperatureData, Error> {
        logApiCall("startTemperatureStreaming", ("identifier", identifier), ("settings", settings))
        return startStreaming(identifier, type: .temperature, settings: settings) { client in client.observeTemperature().map { $0.mapToPolarData() } }
    }


    func startPressureStreaming(_ identifier: String, settings: PolarSensorSetting) -> AsyncThrowingStream<PolarPressureData, Error> {
        logApiCall("startPressureStreaming", ("identifier", identifier), ("settings", settings))
        return startStreaming(identifier, type: .pressure, settings: settings) { client in client.observePressure().map { $0.mapToPolarData() } }
    }

    
    func startSkinTemperatureStreaming(_ identifier: String, settings: PolarSensorSetting) -> AsyncThrowingStream<PolarTemperatureData, Error> {
        logApiCall("startSkinTemperatureStreaming", ("identifier", identifier), ("settings", settings))
        return startStreaming(identifier, type: .skinTemperature, settings: settings) { client in client.observeSkinTemperature().map { $0.mapToPolarData() } }
    }


    func stopStreaming(_ identifier: String, type: PmdMeasurementType) async throws {
        logApiCall("stopStreaming", ("identifier", identifier), ("type", type.rawValue))
        do {
            let session = try self.serviceClientUtils.sessionPmdClientReady(identifier)
            let client = session.fetchGattClient(BlePmdClient.PMD_SERVICE) as! BlePmdClient
            try await client.stopMeasurement(type)
        } catch {
            throw PolarErrors.deviceError(description: "\(error)")
        }
    }


    /// Maps one HR notification to a sample. A 16-bit HR value above 255 is clamped to 255.
    static func polarHrData(from notification: BleHrClient.BleHrNotification) -> PolarHrData {
        return [(hr: UInt8(clamping: notification.hr), ppgQuality: 0, correctedHr: 0, rrsMs: notification.rrsMs,
                 rrAvailable: notification.rrPresent, contactStatus: notification.sensorContact,
                 contactStatusSupported: notification.sensorContactSupported)]
    }

    func stopHrStreaming(_ identifier: String) async throws {
        logApiCall("stopHrStreaming", ("identifier", identifier))
        do {
            if !automaticallySubscribeToHrNotifications {
                let session = try self.serviceClientUtils.sessionHrClientReady(identifier)
                guard let hrClient = session.fetchGattClient(BleHrClient.HR_SERVICE) as? BleHrClient else {
                    throw PolarErrors.serviceNotFound
                }
                try await hrClient.stopOnDemandHrNotifications()
                return
            }
            let session = try self.serviceClientUtils.sessionPmdClientReady(identifier)
            let hrClient = session.fetchGattClient(BleHrClient.HR_SERVICE) as! BleHrClient
            BleLogger.trace("Stop heart rate online streaming. Device: \(identifier)")
            hrClient.stopObserveHrNotifications(checkConnection: true)
        } catch {
            throw PolarErrors.deviceError(description: "\(error)")
        }
    }


    func fetchExercise(_ identifier: String, entry: PolarExerciseEntry) async throws -> PolarExerciseData {
        logApiCall("fetchExercise", ("identifier", identifier), ("entry.path", entry.path), ("entry.date", entry.date))
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else { throw PolarErrors.operationNotSupported }
        var operation = Protocol_PbPFtpOperation()
        operation.command = .get
        operation.path = entry.path
        let request = try operation.serializedData()
        let data = try await client.request(request)
        let samples = try Data_PbExerciseSamples(serializedBytes: data as Data)
        var exSamples = [UInt32]()
        if samples.hasRrSamples && samples.rrSamples.rrIntervals.count != 0 {
            for rrInterval in samples.rrSamples.rrIntervals { exSamples.append(rrInterval) }
        } else {
            for hrSample in samples.heartRateSamples { exSamples.append(hrSample) }
        }
        return (samples.recordingInterval.seconds, samples: exSamples)
    }

    
    func listExercises(_ identifier: String) -> AsyncThrowingStream<PolarExerciseEntry, Error> {
        logApiCall("listExercises", ("identifier", identifier))
        return AsyncThrowingStream { continuation in
            Task {
                do {
                    let session = try self.serviceClientUtils.sessionFtpClientReady(identifier)
                    let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as! BlePsFtpClient
                    let fsType = BlePolarDeviceCapabilitiesUtility.fileSystemType(session.advertisementContent.polarDeviceType)
                    let entries: [(name: String, size: UInt64)]
                    let condition: (String) -> Bool
                    if fsType == .polarFileSystemV2 {
                        condition = { e in e.matches("^([0-9]{8})(\\/)") || e.matches("^([0-9]{6})(\\/)") || e == "E/" || e == "SAMPLES.BPB" || e == "00/" }
                        entries = try await self.fetchRecursive("/U/0/", client: client, condition: condition)
                    } else if fsType == .h10FileSystem {
                        condition = { e in e.hasSuffix("/") || e == "SAMPLES.BPB" }
                        entries = try await self.fetchRecursive("/", client: client, condition: condition)
                    } else {
                        continuation.finish(throwing: PolarErrors.operationNotSupported)
                        return
                    }
                    let dateFormatter = DateFormatter()
                    dateFormatter.calendar = .init(identifier: .iso8601)
                    dateFormatter.locale = Locale(identifier: "en_US_POSIX")
                    dateFormatter.dateFormat = "yyyyMMddHHmmss"
                    dateFormatter.timeZone = TimeZone(abbreviation: "UTC")
                    for entry in entries {
                        let components = entry.name.split(separator: "/")
                        if fsType == .polarFileSystemV2, components.count >= 5 {
                            if let date = dateFormatter.date(from: String(components[2] + components[4])) {
                                continuation.yield((entry.name, date: date, entryId: String(components[2] + components[4])))
                            }
                        } else if fsType == .h10FileSystem, !components.isEmpty {
                            continuation.yield((entry.name, date: Date(), entryId: String(components[0])))
                        }
                    }
                    continuation.finish()
                } catch {
                    continuation.finish(throwing: PolarErrors.deviceError(description: "\(error)"))
                }
            }
        }
    }


    @available(*, deprecated, renamed: "listExercises")
    func fetchStoredExerciseList(_ identifier: String) -> AsyncThrowingStream<PolarExerciseEntry, Error> {
        logApiCall("fetchStoredExerciseList", ("identifier", identifier))
        return listExercises(identifier)
    }


    func setLedConfig(_ identifier: String, ledConfig: LedConfig) async throws {
        logApiCall("setLedConfig", ("identifier", identifier), ("ledConfig", ledConfig))
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else { throw PolarErrors.serviceNotFound }
        var builder = Protocol_PbPFtpOperation()
        builder.command = .put
        builder.path = LedConfig.LED_CONFIG_FILENAME
        let proto = try builder.serializedData()
        let sdkModeLedByte: UInt8 = ledConfig.sdkModeLedEnabled ? LedConfig.LED_ANIMATION_ENABLE_BYTE : LedConfig.LED_ANIMATION_DISABLE_BYTE
        let ppiModeLedByte: UInt8 = ledConfig.ppiModeLedEnabled ? LedConfig.LED_ANIMATION_ENABLE_BYTE : LedConfig.LED_ANIMATION_DISABLE_BYTE
        let data = Data([sdkModeLedByte, ppiModeLedByte])
        let inputStream = InputStream(data: data)
        for try await _ in client.write(proto as NSData, data: inputStream) {}
    }


    func doFactoryReset(_ identifier: String, preservePairingInformation: Bool) async throws {
        logApiCall("doFactoryReset", ("identifier", identifier), ("preservePairingInformation", preservePairingInformation))
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else { throw PolarErrors.serviceNotFound }
        var builder = Protocol_PbPFtpFactoryResetParams()
        builder.sleep = false
        builder.otaFwupdate = preservePairingInformation
        BleLogger.trace("Send factory reset notification to device \(identifier)")
        session.markExpectedDeviceCommandDisconnect(.factoryReset)
        try await client.sendNotification(Protocol_PbPFtpHostToDevNotification.reset.rawValue, parameters: try builder.serializedData() as NSData)
    }


    func doFactoryReset(_ identifier: String) async throws {
        logApiCall("doFactoryReset", ("identifier", identifier))
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else { throw PolarErrors.serviceNotFound }
        var builder = Protocol_PbPFtpFactoryResetParams()
        builder.sleep = false
        BleLogger.trace("Send factory reset notification to device \(identifier)")
        session.markExpectedDeviceCommandDisconnect(.factoryReset)
        try await client.sendNotification(Protocol_PbPFtpHostToDevNotification.reset.rawValue, parameters: try builder.serializedData() as NSData)
    }


    func doRestart(_ identifier: String, preservePairingInformation: Bool) async throws {
        logApiCall("doRestart", ("identifier", identifier), ("preservePairingInformation", preservePairingInformation))
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else { throw PolarErrors.serviceNotFound }
        var builder = Protocol_PbPFtpFactoryResetParams()
        builder.sleep = false
        builder.doFactoryDefaults = false
        builder.otaFwupdate = preservePairingInformation
        BleLogger.trace("Send restart notification to device \(identifier)")
        session.markExpectedDeviceCommandDisconnect(.restart)
        do {
            try await client.sendNotification(Protocol_PbPFtpHostToDevNotification.reset.rawValue, parameters: try builder.serializedData() as NSData)
        } catch let err as BleGattException {
            switch err {
            case .gattDisconnected, .gattTransportNotAvailable:
                BleLogger.trace("doRestart() gattDisconnected")
            default:
                throw err
            }
        }
    }


    func doRestart(_ identifier: String) async throws {
        logApiCall("doRestart", ("identifier", identifier))
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else { throw PolarErrors.serviceNotFound }
        var builder = Protocol_PbPFtpFactoryResetParams()
        builder.sleep = false
        builder.doFactoryDefaults = false
        BleLogger.trace("send restart notification to device \(identifier)")
        session.markExpectedDeviceCommandDisconnect(.restart)
        do {
            try await client.sendNotification(Protocol_PbPFtpHostToDevNotification.reset.rawValue, parameters: try builder.serializedData() as NSData)
        } catch let err as BleGattException {
            switch err {
            case .gattDisconnected, .gattTransportNotAvailable:
                BleLogger.trace("doRestart() gattDisconnected")
            default:
                throw err
            }
        }
    }


    func doFirstTimeUse(_ identifier: String, ftuConfig: PolarFirstTimeUseConfig) async throws {
        logApiCall("doFirstTimeUse", ("identifier", identifier))
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else { throw PolarErrors.deviceError(description: "Failed to fetch GATT client.") }
        // Set local time
        let isoFormatter = ISO8601DateFormatter()
        isoFormatter.timeZone = TimeZone.current
        guard let date = isoFormatter.date(from: ftuConfig.deviceTime) else { throw PolarErrors.deviceError(description: "Invalid deviceTime format: \(ftuConfig.deviceTime)") }
        try await sendInitializationAndStartSyncNotifications(identifier: identifier)
        try await setLocalTime(identifier, time: date, zone: TimeZone.current)
        // Write user ID
        var userIdOperation = Protocol_PbPFtpOperation()
        userIdOperation.command = .put
        userIdOperation.path = UserIdentifierType.USER_IDENTIFIER_FILENAME
        let userIdentifier = UserIdentifierType.create()
        let userIdProto = try userIdentifier.toProto().serializedData()
        let userIdHeader = try userIdOperation.serializedData()
        for try await _ in client.write(userIdHeader as NSData, data: InputStream(data: userIdProto)) {}
        BleLogger.trace("User data written to device: \(identifier)")
        // Write FTU config
        let ftuConfigProto = try ftuConfig.toProto()?.serializedData() ?? { throw PolarErrors.deviceError(description: "Serialization of FTU Config failed.") }()
        var physDataOp = Protocol_PbPFtpOperation()
        physDataOp.command = .put
        physDataOp.path = PolarFirstTimeUseConfig.FTU_CONFIG_FILEPATH
        let physDataHeader = try physDataOp.serializedData()
        for try await _ in client.write(physDataHeader as NSData, data: InputStream(data: ftuConfigProto)) {}
        BleLogger.trace("User physical data written to device: \(identifier)")
        // Send initialization and stop sync (acknowledge FTU completion)
        try await sendTerminateAndStopSyncNotifications(identifier: identifier)
        BleLogger.trace("Successfully completed First Time Use writes to device: \(identifier)")
    }

    
    func isFtuDone(_ identifier: String) async throws -> Bool {
        logApiCall("isFtuDone", ("identifier", identifier))
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else { throw PolarErrors.serviceNotFound }
        guard .polarFileSystemV2 == BlePolarDeviceCapabilitiesUtility.fileSystemType(session.advertisementContent.polarDeviceType) else { throw PolarErrors.operationNotSupported }
        var operation = Protocol_PbPFtpOperation()
        operation.command = .get
        operation.path = UserIdentifierType.USER_IDENTIFIER_FILENAME
        let request = try operation.serializedData()
        logMessage("Check if FTU has been done to device \(identifier)")
        do {
            let data = try await client.request(request)
            return try Data_PbUserIdentifier(serializedBytes: data as Data).hasMasterIdentifier
        } catch {
            BleLogger.error("Failed to check if the first time use has been done: \(error)")
            throw error
        }
    }

    
    func getUserPhysicalConfiguration(_ identifier: String) async throws -> PolarPhysicalConfiguration? {
        logApiCall("getUserPhysicalConfiguration", ("identifier", identifier))
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else { throw PolarErrors.deviceError(description: "Failed to fetch GATT client.") }
        var operation = Protocol_PbPFtpOperation()
        operation.command = .get
        operation.path = PolarFirstTimeUseConfig.FTU_CONFIG_FILEPATH
        let requestData = try operation.serializedData()
        do {
            let nsData = try await client.request(requestData)
            let pbUserPhysData = try Data_PbUserPhysData(serializedBytes: nsData as Data)
            return pbUserPhysData.toPolarPhysicalConfiguration()
        } catch {
            if case let BlePsFtpException.responseError(errorCode) = error,
               errorCode == Protocol_PbPFtpError.noSuchFileOrDirectory.rawValue {
                BleLogger.trace("Phys data file does not exist on device \(identifier)")
                return nil
            }
            throw error
        }
    }

    
    private func firmwareUpdateApi(fmaBaseURL: String) throws -> FirmwareUpdateApi {
        do {
            return FirmwareUpdateApi(baseURL: try FirmwareUpdateApi.validatedBaseURL(fmaBaseURL))
        } catch {
            throw PolarErrors.invalidArgument(description: error.localizedDescription)
        }
    }

    func checkFirmwareUpdate(_ identifier: String) -> AsyncThrowingStream<CheckFirmwareUpdateStatus, Error> {
        checkFirmwareUpdate(identifier, fwApi: FirmwareUpdateApi())
    }

    func checkFirmwareUpdate(_ identifier: String, fmaBaseURL: String) throws -> AsyncThrowingStream<CheckFirmwareUpdateStatus, Error> {
        try checkFirmwareUpdate(identifier, fwApi: firmwareUpdateApi(fmaBaseURL: fmaBaseURL))
    }

    func checkFirmwareUpdate(_ identifier: String, fwApi: FirmwareUpdateApi) -> AsyncThrowingStream<CheckFirmwareUpdateStatus, Error> {
        logApiCall("checkFirmwareUpdate", ("identifier", identifier))
        return AsyncThrowingStream { continuation in
            let task = Task {
                do {
                    let session = try self.serviceClientUtils.sessionFtpClientReady(identifier)
                    guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else {
                        continuation.yield(.checkFwUpdateFailed(details: "No BlePsFtpClient available"))
                        continuation.finish()
                        return
                    }
                    guard let deviceInfo = await PolarFirmwareUpdateUtils.readDeviceFirmwareInfo(client: client, deviceId: identifier) else {
                        continuation.yield(.checkFwUpdateFailed(details: "Failed to read device firmware info"))
                        continuation.finish()
                        return
                    }
                    guard let firmwareUpdateRequest = try? FirmwareUpdateRequest(
                        clientId: "polar-sensor-data-collector-ios",
                        uuid: PolarDeviceUuid.fromDeviceId(identifier),
                        firmwareVersion: deviceInfo.deviceFwVersion,
                        hardwareCode: deviceInfo.deviceHardwareCode) else {
                        continuation.yield(.checkFwUpdateFailed(details: "Failed to create FirmwareUpdateRequest"))
                        continuation.finish()
                        return
                    }
                    try Task.checkCancellation()
                    let result = await withCheckedContinuation { cont in
                        fwApi.checkFirmwareUpdate(firmwareUpdateRequest: firmwareUpdateRequest) { response in
                            cont.resume(returning: response)
                        }
                    }
                    switch result {
                    case .success(let result) where result.fileUrl?.isEmpty == false:
                        continuation.yield(.checkFwUpdateAvailable(version: result.version ?? "", mandatory: result.mandatory))
                    case .success:
                        continuation.yield(.checkFwUpdateNotAvailable(details: "No new firmware available"))
                    case .failure(let error):
                        continuation.yield(.checkFwUpdateFailed(details: error.localizedDescription))
                    }
                    continuation.finish()
                } catch {
                    continuation.finish(throwing: error)
                }
            }
            continuation.onTermination = { _ in task.cancel() }
        }
    }
    
    func updateFirmware(_ identifier: String) -> AsyncThrowingStream<FirmwareUpdateStatus, Error> {
        updateFirmware(identifier, fmaApi: FirmwareUpdateApi())
    }

    func updateFirmware(_ identifier: String, fmaBaseURL: String) throws -> AsyncThrowingStream<FirmwareUpdateStatus, Error> {
        try updateFirmware(identifier, fmaApi: firmwareUpdateApi(fmaBaseURL: fmaBaseURL))
    }

    private func updateFirmware(_ identifier: String, fmaApi: FirmwareUpdateApi) -> AsyncThrowingStream<FirmwareUpdateStatus, Error> {
        logApiCall("updateFirmware", ("identifier", identifier))
        return AsyncThrowingStream { continuation in
            Task {
                do {
                    for try await status in self.updateFirmwareAsync(identifier, fmaApi: fmaApi) {
                        continuation.yield(status)
                    }
                    continuation.finish()
                } catch {
                    continuation.finish(throwing: error)
                }
            }
        }
    }


    
    func updateFirmware(_ identifier: String, fromFirmwareURL: URL) -> AsyncThrowingStream<FirmwareUpdateStatus, Error> {
        logApiCall("updateFirmware", ("identifier", identifier))
        return AsyncThrowingStream { continuation in
            Task {
                do {
                    for try await status in self.updateFirmwareAsync(identifier, firmwareURL: fromFirmwareURL) {
                        continuation.yield(status)
                    }
                    continuation.finish()
                } catch {
                    continuation.finish(throwing: error)
                }
            }
        }
    }


        
    private func updateFirmwareAsync(_ identifier: String, firmwareURL: URL? = nil, fmaApi: FirmwareUpdateApi? = nil) -> AsyncThrowingStream<FirmwareUpdateStatus, Error> {
        return AsyncThrowingStream { continuation in
            Task {
                let session = try? self.serviceClientUtils.sessionFtpClientReady(identifier)
                guard let client = session?.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else {
                    continuation.yield(.fwUpdateFailed(details: "No BlePsFtpClient available"))
                    continuation.finish()
                    return
                }
                guard let filesystemType = session?.advertisementContent.polarDeviceType else {
                    continuation.yield(.fwUpdateFailed(details: "Could not get file system type"))
                    continuation.finish()
                    return
                }
                let hasH10FileSystem = (BlePolarDeviceCapabilitiesUtility.fileSystemType(filesystemType) == .h10FileSystem)
                let backupManager = PolarBackupManager(client: client, identifier: identifier, lowLevelApi: self)
                var backupList: [PolarBackupManager.BackupFileData] = []
                let automaticReconnection = self.automaticReconnection
                var firmwareVersionInfo: String = ""
                var firmwareSyncStarted = false
                defer { self.automaticReconnection = automaticReconnection }
                do {
                    // Resolve Firmware URL
                    let (availableVersionInfo, url, lookupStatus): (String?, String?, FirmwareUpdateStatus)
                    if let firmwareURL = firmwareURL {
                        (availableVersionInfo, url, lookupStatus) = (firmwareURL.lastPathComponent, firmwareURL.absoluteString, FirmwareUpdateStatus.preparingDeviceForFwUpdate(details: "Preparing for firmware update"))
                    } else if let fmaApi = fmaApi {
                        (availableVersionInfo, url, lookupStatus) = try await self.checkFirmwareUrlAvailabilityAsync(identifier, fwApi: fmaApi)
                    } else {
                        continuation.finish(throwing: PolarErrors.invalidArgument(description: "Missing firmware package URL or firmware API"))
                        return
                    }
                    firmwareVersionInfo = availableVersionInfo ?? "new version"
                    guard let url = url else {
                        BleLogger.trace("Did not receive url for firmware package, can not update")
                        if case .fwUpdateFailed = lookupStatus {
                            continuation.yield(lookupStatus)
                        } else {
                            continuation.yield(.fwUpdateNotAvailable(details: "Firmware update not available"))
                        }
                        continuation.finish()
                        return
                    }
                    // Fetch firmware package
                    continuation.yield(.fetchingFwUpdatePackage(details: "Fetching firmware package to \(firmwareVersionInfo)"))
                    let firmwareFiles = try await self.getFirmwareUpdatePackageAsync(firmwareUrl: url, fmaApi: fmaApi)
                    guard firmwareFiles.count > 0 else {
                        BleLogger.error("No firmware files available, can not update")
                        continuation.yield(.fwUpdateNotAvailable(details: "Can not update, firmware files were not available"))
                        continuation.finish()
                        return
                    }
                    // Prepare device: backup. H10 file system cannot be backed up.
                    if !hasH10FileSystem {
                        continuation.yield(.preparingDeviceForFwUpdate(details: "Backing up"))
                        backupList = try await backupManager.backupDevice()
                    }
                    // Prepare device: factory reset
                    continuation.yield(.preparingDeviceForFwUpdate(details: "Performing factory reset"))
                    try await self.doFactoryResetForFirmwareUpdate(identifier)
                    let disconnectedDueRemovedPairing = session?.disconnectedDueRemovedPairing
                    if disconnectedDueRemovedPairing ?? false { try self.connectToDevice(identifier) }
                    // Wait for reconnection after factory reset
                    continuation.yield(.preparingDeviceForFwUpdate(details: "Reconnecting after factory reset"))
                    // Speed up for file transfer by sending sync signal
                    firmwareSyncStarted = true
                    try await self.reconnectAndStartSyncWithRetry(identifier: identifier)
                    // Write FW files
                    continuation.yield(.writingFwUpdatePackage(details: "Writing firmware files \(firmwareVersionInfo)"))
                    for try await status in self.writeFirmwareFilesToDeviceAsync(identifier, firmwareFiles: firmwareFiles) {
                        continuation.yield(status)
                    }
                    // The firmware reboot ends the previous sync session.
                    firmwareSyncStarted = false
                    continuation.yield(.finalizingFwUpdate(details: "Waiting for device to update to \(firmwareVersionInfo)"))
                    try await self.waitDeviceSessionWithPftpToOpen(identifier: identifier, timeoutSeconds: 6*60, waitForDeviceDownSeconds: 10)
                    if !hasH10FileSystem {
                        firmwareSyncStarted = true
                        try await self.sendInitializationAndStartSyncNotifications(identifier: identifier)
                        continuation.yield(.finalizingFwUpdate(details: "Restoring backup to device"))
                        try await backupManager.restoreBackup(backupFiles: backupList)
                        backupList = []
                        try await self.sendTerminateSessionNotification(identifier: identifier)
                    }
                    continuation.yield(.finalizingFwUpdate(details: "Setting device time"))
                    try await self.setLocalTime(identifier, time: Date(), zone: TimeZone.current)
                    if BlePolarDeviceCapabilitiesUtility.isDeviceSensor(session!.advertisementContent.polarDeviceType) {
                        continuation.yield(.finalizingFwUpdate(details: "Stopping sync"))
                        try await self.sendStopSyncNotification(identifier: identifier)
                    } else {
                        continuation.yield(.finalizingFwUpdate(details: "Restarting device"))
                        try await self.doRestart(identifier, preservePairingInformation: true)
                        continuation.yield(.finalizingFwUpdate(details: "Reconnecting after restart"))
                        try await self.waitDeviceSessionWithPftpToOpen(identifier: identifier, timeoutSeconds: 6*60, waitForDeviceDownSeconds: 10)
                    }
                    firmwareSyncStarted = false
                    continuation.yield(.fwUpdateCompletedSuccessfully(details: "Firmware update to \(firmwareVersionInfo) completed successfully"))
                    continuation.finish()
                } catch let error {
                    BleLogger.error("Error during updateFirmware() to \(firmwareVersionInfo), error: \(error)")
                    if firmwareSyncStarted {
                        await self.cleanupFirmwareUpdateSession(identifier: identifier)
                    }
                    continuation.yield(.fwUpdateFailed(details: "Error: \(error)"))
                    continuation.finish(throwing: self.handleError(error))
                }
            }
        }
    }

    /// Cleanup must not mark a failed restore as a completed sync or hide its original error.
    func cleanupFirmwareUpdateSession(identifier: String) async {
        guard let session = try? serviceClientUtils.sessionFtpClientReady(identifier),
              let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else { return }
        do {
            var params = Protocol_PbPFtpStopSyncParams()
            params.completed = false
            try await client.sendNotification(Protocol_PbPFtpHostToDevNotification.stopSync.rawValue,
                                              parameters: try params.serializedData() as NSData)
        } catch {
            BleLogger.error("Failed to stop sync after firmware update failure: \(error)")
        }
        // Still terminate the session if stopSync failed.
        do {
            try await client.sendNotification(Protocol_PbPFtpHostToDevNotification.terminateSession.rawValue, parameters: nil)
        } catch {
            BleLogger.error("Failed to terminate session after firmware update failure: \(error)")
        }
    }

    // Returns (availableVersion, firmwareURL, FirmwareUpdateStatus)
    private func checkFirmwareUrlAvailabilityAsync(_ identifier: String, fwApi: FirmwareUpdateApi) async throws -> (String?, String?, FirmwareUpdateStatus) {
        guard let session = try? serviceClientUtils.sessionFtpClientReady(identifier) else {
            return (nil, nil, .fwUpdateFailed(details: "No BleDeviceSession available"))
        }
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else {
            return (nil, nil, .fwUpdateFailed(details: "No BlePsFtpClient available"))
        }
        guard let deviceInfo = await PolarFirmwareUpdateUtils.readDeviceFirmwareInfo(client: client, deviceId: identifier) else {
            return (nil, nil, .fwUpdateFailed(details: "Failed to read device firmware info"))
        }
        guard let firmwareUpdateRequest = try? FirmwareUpdateRequest(
            clientId: "polar-sensor-data-collector-ios",
            uuid: PolarDeviceUuid.fromDeviceId(identifier),
            firmwareVersion: deviceInfo.deviceFwVersion,
            hardwareCode: deviceInfo.deviceHardwareCode) else {
            return (nil, nil, .fwUpdateFailed(details: "Failed to create FirmwareUpdateRequest"))
        }
        return await withCheckedContinuation { cont in
            fwApi.checkFirmwareUpdate(firmwareUpdateRequest: firmwareUpdateRequest) { response in
                switch response {
                case .success(let result):
                    cont.resume(returning: (result.version, result.fileUrl, .preparingDeviceForFwUpdate(details: "Preparing for firmware update")))
                case .failure(let error):
                    cont.resume(returning: (nil, nil, .fwUpdateFailed(details: error.localizedDescription)))
                }
            }
        }
    }

    private func getFirmwareUpdatePackageAsync(firmwareUrl: String, fmaApi: FirmwareUpdateApi?) async throws -> [(String, Data)] {
        guard let firmwarePackage = try await (fmaApi ?? FirmwareUpdateApi()).getFirmwareUpdatePackage(url: firmwareUrl, resolveAgainstBaseURL: fmaApi != nil) else {
            BleLogger.error("Firmware package download fetch failed")
            return []
        }
        BleLogger.trace("Firmware package downloaded, size: \(firmwarePackage.count) bytes")
        guard let unzippedFirmwarePackage = PolarFirmwareUpdateUtils.unzipFirmwarePackage(zippedData: firmwarePackage) else {
            BleLogger.error("Failed to unzip firmware package")
            return []
        }
        BleLogger.trace("Firmware package unzipped, total size: \(unzippedFirmwarePackage.reduce(0) { $0 + $1.value.count }) bytes")
        let sorted = unzippedFirmwarePackage
            .filter { (filename, _) -> Bool in
                if filename == "readme.txt" { BleLogger.trace("Skipping file \(filename)"); return false }
                return true
            }
            .sorted { PolarFirmwareUpdateUtils.FwFileComparator.compare($0.key, $1.key) == .orderedAscending }
        return Array(sorted)
    }

    private func writeFirmwareFilesToDeviceAsync(_ identifier: String, firmwareFiles: [(String, Data)], minPercentageIncrement: Int = 0) -> AsyncThrowingStream<FirmwareUpdateStatus, Error> {
        return AsyncThrowingStream { continuation in
            Task {
                do {
                    for firmwareFile in firmwareFiles {
                        var lastBytesWritten: Int = 0
                        let firmwareFilePath = "/\(firmwareFile.0)"
                        let firmwareFileBytes = firmwareFile.1
                        for try await bytesWritten in self.writeFirmwareToDeviceAsync(identifier: identifier, firmwareFilePath: firmwareFilePath, firmwareBytes: firmwareFileBytes) {
                            let bw = Int(bytesWritten)
                            let delta = bw - lastBytesWritten
                            let deltaPercentage = delta * 100 / firmwareFileBytes.count
                            let updateDownstream = lastBytesWritten == 0 || bytesWritten >= firmwareFileBytes.count || deltaPercentage >= minPercentageIncrement
                            if updateDownstream {
                                lastBytesWritten = bw
                                let percentage = bw * 100 / firmwareFileBytes.count
                                continuation.yield(.writingFwUpdatePackage(
                                    details: "Writing firmware update file \(firmwareFile.0), (\(percentage)%) bytes written: \(bw)/\(firmwareFileBytes.count)"
                                ))
                            }
                        }
                    }
                    continuation.finish()
                } catch {
                    continuation.finish(throwing: error)
                }
            }
        }
    }

    
    public func startExercise(identifier: String, profile: PolarExerciseSession.SportProfile) async throws {
        try await startExercise(identifier: identifier, sportId: UInt64(profile.rawValue))
    }

    public func startExercise(identifier: String, sportId: UInt64) async throws {
        guard sportId > 0, sportId <= UInt64(Int64.max) else {
            throw PolarErrors.invalidArgument(description: "Sport ID must be in the range 1...Int64.max")
        }
        logApiCall("startExercise", ("identifier", identifier), ("sportId", sportId))
        let guardToken = try apiCallGuard.acquire("startExercise", identifier)
        defer { apiCallGuard.release(guardToken) }
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else { throw PolarErrors.serviceNotFound }
        var sportIdentifier = PbSportIdentifier()
        sportIdentifier.value = sportId
        var params = Protocol_PbPFtpStartExerciseParams()
        params.sportIdentifier = sportIdentifier
        let payloadData = try params.serializedData()
        do {
            let response = try await client.query(Protocol_PbPFtpQuery.startExercise.rawValue, parameters: payloadData as NSData)
            let result = try Protocol_PbPftpStartExerciseResult(serializedBytes: response as Data)
            switch result.result {
            case .resultSuccess:
                break
            case .resultUnknownSport:
                throw PolarErrors.sportProfileNotFound(description: "The device does not support sport ID \(sportId)")
            default:
                throw PolarErrors.deviceError(description: "Device rejected exercise start with result \(result.result)")
            }
            BleLogger.trace("Start exercise succeeded for \(identifier)")
        } catch {
            BleLogger.error("Start exercise failed for \(identifier): \(error.localizedDescription)")
            throw error
        }
    }


    public func pauseExercise(identifier: String) async throws {
        logApiCall("pauseExercise", ("identifier", identifier))
        let guardToken = try apiCallGuard.acquire("pauseExercise", identifier)
        defer { apiCallGuard.release(guardToken) }
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else { throw PolarErrors.serviceNotFound }
        do {
            _ = try await client.query(Protocol_PbPFtpQuery.pauseExercise.rawValue, parameters: nil)
            BleLogger.trace("Pause exercise succeeded for \(identifier)")
        } catch {
            BleLogger.error("Pause exercise failed for \(identifier): \(error.localizedDescription)")
            throw error
        }
    }


    public func resumeExercise(identifier: String) async throws {
        logApiCall("resumeExercise", ("identifier", identifier))
        let guardToken = try apiCallGuard.acquire("resumeExercise", identifier)
        defer { apiCallGuard.release(guardToken) }
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else { throw PolarErrors.serviceNotFound }
        do {
            _ = try await client.query(Protocol_PbPFtpQuery.resumeExercise.rawValue, parameters: nil)
            BleLogger.trace("Resume exercise succeeded for \(identifier)")
        } catch {
            BleLogger.error("Resume exercise failed for \(identifier): \(error.localizedDescription)")
            throw error
        }
    }


    public func stopExercise(identifier: String, save: Bool = true) async throws {
        logApiCall("stopExercise", ("identifier", identifier), ("save", save))
        let guardToken = try apiCallGuard.acquire("stopExercise", identifier)
        defer { apiCallGuard.release(guardToken) }
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else { throw PolarErrors.serviceNotFound }
        var params = Protocol_PbPFtpStopExerciseParams()
        params.save = save
        let payloadData = try params.serializedData()
        do {
            _ = try await client.query(Protocol_PbPFtpQuery.stopExercise.rawValue, parameters: payloadData as NSData)
            BleLogger.trace("Stop exercise succeeded for \(identifier)")
        } catch {
            BleLogger.error("Stop exercise failed for \(identifier): \(error.localizedDescription)")
            throw error
        }
    }


    public func getExerciseStatus(identifier: String) async throws -> PolarExerciseSession.ExerciseInfo {
        logApiCall("getExerciseStatus", ("identifier", identifier))
        let guardToken = try apiCallGuard.acquire("getExerciseStatus", identifier)
        defer { apiCallGuard.release(guardToken) }
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else { throw PolarErrors.serviceNotFound }
        do {
            let data = try await client.query(Protocol_PbPFtpQuery.getExerciseStatus.rawValue, parameters: nil)
            let info = try PolarExerciseSession.ExerciseInfo.parse(from: data as Data)
            BleLogger.trace("Get exercise status succeeded for \(identifier): \(info)")
            return info
        } catch {
            BleLogger.error("Get exercise status failed for \(identifier): \(error.localizedDescription)")
            throw error
        }
    }

    
    func observeExerciseStatus(identifier: String) -> AsyncThrowingStream<PolarExerciseSession.ExerciseInfo, Error> {
        logApiCall("observeExerciseStatus", ("identifier", identifier))
        // Long-lived observer: intentionally not guarded so that exercise control calls can run while observing.
        BleLogger.trace("Start observing exercise status for \(identifier)")
        return AsyncThrowingStream { continuation in
            Task {
                do {
                    let session = try self.serviceClientUtils.sessionFtpClientReady(identifier)
                    guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else {
                        continuation.finish(throwing: PolarErrors.serviceNotFound)
                        return
                    }
                    for try await notification in client.waitNotification() {
                        if notification.id == Protocol_PbPFtpDevToHostNotification.exerciseStatus.rawValue {
                            do {
                                let info = try PolarExerciseSession.ExerciseInfo.parse(from: notification.parameters as Data)
                                BleLogger.trace("Exercise status notification received for \(identifier): \(info)")
                                continuation.yield(info)
                            } catch {
                                BleLogger.error("Failed to parse exercise status notification: \(error)")
                            }
                        }
                    }
                    continuation.finish()
                } catch {
                    continuation.finish(throwing: PolarErrors.polarBleSdkInternalException(description: "Exercise status observation failed for \(identifier): \(error.localizedDescription)"))
                }
            }
        }
    }


    @available(*, deprecated, message: "Use setWarehouseSleep(_ identifier: String) instead")
    func setWarehouseSleep(_ identifier: String, enableWarehouseSleep: Bool?) async throws {
        logApiCall("setWarehouseSleep", ("identifier", identifier), ("enableWarehouseSleep", enableWarehouseSleep as Any))
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else { throw PolarErrors.serviceNotFound }
        var builder = Protocol_PbPFtpFactoryResetParams()
        builder.sleep = enableWarehouseSleep ?? false
        builder.otaFwupdate = true
        BleLogger.trace("Setting warehouse sleep, device: \(identifier).")
        session.markExpectedDeviceCommandDisconnect(.warehouseSleep)
        try await client.sendNotification(Protocol_PbPFtpHostToDevNotification.reset.rawValue, parameters: try builder.serializedData() as NSData)
    }


    func setWarehouseSleep(_ identifier: String) async throws {
        logApiCall("setWarehouseSleep", ("identifier", identifier))
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else { throw PolarErrors.serviceNotFound }
        var builder = Protocol_PbPFtpFactoryResetParams()
        builder.sleep = true
        builder.doFactoryDefaults = true
        BleLogger.trace("Setting warehouse sleep to true, device: \(identifier).")
        session.markExpectedDeviceCommandDisconnect(.warehouseSleep)
        try await client.sendNotification(Protocol_PbPFtpHostToDevNotification.reset.rawValue, parameters: try builder.serializedData() as NSData)
    }

    
    func setHibernateMode(_ identifier: String) async throws {
        logApiCall("setHibernateMode", ("identifier", identifier))
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else { throw PolarErrors.serviceNotFound }
        var builder = Protocol_PbPFtpFactoryResetParams()
        builder.sleep = true
        builder.doFactoryDefaults = false
        builder.hibernate = true
        BleLogger.trace("Send hibernate notification to device \(identifier).")
        session.markExpectedDeviceCommandDisconnect(.hibernate)
        try await client.sendNotification(Protocol_PbPFtpHostToDevNotification.reset.rawValue, parameters: try builder.serializedData() as NSData)
    }

    func turnDeviceOff(_ identifier: String) async throws {
        logApiCall("turnDeviceOff", ("identifier", identifier))
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else { throw PolarErrors.serviceNotFound }
        var builder = Protocol_PbPFtpFactoryResetParams()
        builder.sleep = true
        builder.doFactoryDefaults = false
        BleLogger.trace("Turn off device \(identifier).")
        session.markExpectedDeviceCommandDisconnect(.turnOff)
        try await client.sendNotification(Protocol_PbPFtpHostToDevNotification.reset.rawValue, parameters: try builder.serializedData() as NSData)
    }

    
    func setPolarUserDeviceSettings(_ identifier: String, polarUserDeviceSettings: PolarUserDeviceSettings) async throws {
        logApiCall("setPolarUserDeviceSettings", ("identifier", identifier))
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else { throw PolarErrors.serviceNotFound }
        let proto = PolarUserDeviceSettings.toProto(userDeviceSettings: polarUserDeviceSettings)
        _ = try await writeUserDeviceSettings(client: client, session: session, polarUserDeviceSettings: proto)
    }


    func getPolarUserDeviceSettings(identifier: String) async throws -> PolarUserDeviceSettings.PolarUserDeviceSettingsResult {
        logApiCall("getPolarUserDeviceSettings", ("identifier", identifier))
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else { throw PolarErrors.serviceNotFound }
        let (_, settings) = try await readUserDeviceSettings(client: client, session: session)
        return PolarUserDeviceSettings.fromProto(pbUserDeviceSettings: settings)
    }


    func deleteStoredDeviceData(_ identifier: String, dataType: PolarStoredDataType.StoredDataType, until: Date?) async throws {
        logApiCall("deleteStoredDeviceData", ("identifier", identifier), ("dataType", dataType), ("until", until as Any))
        let formatter = DateFormatter()
        formatter.dateFormat = "yyyyMMdd"
        formatter.timeZone = TimeZone(abbreviation: "UTC")
        let entryPattern = dataType.rawValue
        var condition: (_ p: String) -> Bool
        var folderPath: String = "/U/0"
        switch dataType {
        case .AUTO_SAMPLE:
            guard until != nil else { return }
            folderPath = "/U/0/AUTOS"
            condition = { $0.range(of: #"\AAUTOS[0-9]{3}\.BPB\z"#, options: .regularExpression) != nil }
        case .SDLOGS:
            folderPath = "/SDLOGS"
            condition = { e in e.contains("^(\\d{8})(/)") || e == "\(entryPattern)/" || e.contains(".SLG") || e.contains(".TXT") }
        case .ACTIVITY, .DAILY_SUMMARY, .NIGHTLY_RECOVERY, .SLEEP, .SKIN_CONTACT_CHANGES, .SKINTEMP, .SLEEP_SCORE:
            folderPath = "/U/0/"
            condition = { e in
                (e.matches("^([0-9]{8})(\\/)") || e == "\(formatter.string(from: until!))" + "/" || e == "\(entryPattern)/" || e.contains(".BPB")) && !e.contains("USERID.BPB") && !e.contains("HIST")
            }
        case .UNDEFINED: return
        }
        var deletedFiles = [String]()
        for try await file in fileUtils.listFiles(identifier: identifier, folderPath: folderPath, condition: condition) {
            switch dataType {
            case .AUTO_SAMPLE:
                if let until, try await fileUtils.checkAutoSampleFile(identifier: identifier, filePath: file, until: until) {
                    _ = try await fileUtils.removeSingleFile(identifier: identifier, filePath: file)
                }
            case .SDLOGS:
                _ = try await fileUtils.removeSingleFile(identifier: identifier, filePath: file)
                deletedFiles.append(file)
            case .ACTIVITY, .DAILY_SUMMARY, .NIGHTLY_RECOVERY, .SLEEP, .SKIN_CONTACT_CHANGES, .SKINTEMP, .SLEEP_SCORE:
                if formatter.string(from: until!) >= String(file.split(separator: "/")[2]) {
                    _ = try await fileUtils.removeSingleFile(identifier: identifier, filePath: file)
                    deletedFiles.append(file)
                }
            case .UNDEFINED: break
            }
        }
        // Delete empty parent directories
        for path in deletedFiles {
            let indices = path.findIndices(lookable: "/")
            var indexCount = 1
            var currentDir = String(path[...indices[indices.count - indexCount]])
            while currentDir != "/U/0/" {
                try await fileUtils.deleteDataDirectory(identifier: identifier, directoryPath: currentDir)
                indexCount += 1
                if indexCount > indices.count { break }
                currentDir = String(path[...indices[indices.count - indexCount]])
            }
        }
    }

    
    func deleteDeviceDateFolders(_ identifier: String, fromDate: Date?, toDate: Date?) async throws {
        logApiCall("deleteDeviceDateFolders", ("identifier", identifier), ("fromDate", fromDate), ("toDate", toDate))
        BleLogger.trace("Delete empty day folders between: \(String(describing: fromDate)) to \(String(describing: toDate)).")
        let path = "/U/0/"
        let calendar = Calendar.current
        let dateFormatter = DateFormatter()
        dateFormatter.dateFormat = "yyyyMMdd"
        dateFormatter.timeZone = TimeZone(abbreviation: "UTC")
        guard let to = toDate, let from = fromDate else { throw PolarErrors.dateTimeFormatFailed(description: "Invalid from and/or to date") }
        if let from = fromDate, let to = toDate, to < from {
            BleLogger.error("deleteDeviceDateFolders: Invalid date range: toDate \(to) is before fromDate \(from)")
            throw PolarErrors.invalidArgument(description: "toDate must be greater than or equal to fromDate")
        }
        var validDates = Set<Date>()
        var currentDate = try from.localDate()
        let toLocalDate = try to.localDate()
        while currentDate <= toLocalDate {
            validDates.insert(currentDate)
            if let next = calendar.date(byAdding: .day, value: 1, to: currentDate) { currentDate = next } else { break }
        }
        let condition: (_ p: String) -> Bool = { entry in
        let trimmedFolderPath = entry.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
          let folderName = trimmedFolderPath.components(separatedBy: "/").last ?? ""

          let folderRegex = "^[0-9]{8}$"
          let folderTest = NSPredicate(format: "SELF MATCHES %@", folderRegex)

          guard folderTest.evaluate(with: folderName) else {
              BleLogger.trace("Skipping non-date folder: \(entry)")
              return false
          }

          let validDateStrings = validDates.map { dateFormatter.string(from: $0) }
          if validDateStrings.contains(folderName) {
              BleLogger.trace("Folder \(folderName) is in valid date range, deleting")
              return true
          } else {
              return false
          }
        }
        for try await folder in fileUtils.listFiles(identifier: identifier, folderPath: path, condition: condition, recurseDeep: false) {
            let _ = try await fileUtils.removeSingleFile(identifier: identifier, filePath: folder)
        }
    }


    func deleteTelemetryData(_ identifier: String) async throws {
        logApiCall("deleteTelemetryData", ("identifier", identifier))
        let condition: (_ p: String) -> Bool = { e in e.contains("^([A-Za-z]{3}[0-9]{1,3})") && e.contains("TRC") && e.contains(".BIN") }
        do {
             for try await file in fileUtils.listFiles(identifier: identifier, folderPath: "/", condition: condition) {
                 _ = try await fileUtils.removeSingleFile(identifier: identifier, filePath: file)
                 BleLogger.trace("Successfully deleted telemetry data \(file) from device \(identifier).")
             }
         } catch {
             BleLogger.error("Error while trying to delete telemetry files from device \(identifier), error: \(error)")
             throw error
         }
    }


    func waitForConnection(_ identifier: String) async throws {
        logApiCall("waitForConnection", ("identifier", identifier))
        while true {
            if let session = try? serviceClientUtils.fetchSession(identifier), session.state == .sessionOpen { return }
            try await Task.sleep(nanoseconds: 100_000_000)
        }
    }

    
    func setUserDeviceLocation(_ identifier: String, location: Int) async throws {
        logApiCall("setUserDeviceLocation", ("identifier", identifier), ("location", location))
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else { throw PolarErrors.serviceNotFound }
        let (settingsPath, currentProto) = try await readUserDeviceSettings(client: client, session: session)
        var currentSettings = currentProto
        guard let deviceLocation = PbDeviceLocation(rawValue: location) else { throw PolarErrors.invalidArgument(description: "Invalid device location: \(location)") }
        currentSettings.generalSettings.deviceLocation = deviceLocation
        _ = try await writeUserDeviceSettings(client: client, session: session, polarUserDeviceSettings: currentSettings, preferredPath: settingsPath)
    }


    func setUsbConnectionMode(_ identifier: String, enabled: Bool) async throws {
        logApiCall("setUsbConnectionMode", ("identifier", identifier), ("enabled", enabled))
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else { throw PolarErrors.serviceNotFound }
        let (settingsPath, currentProto) = try await readUserDeviceSettings(client: client, session: session)
        var currentSettings = currentProto
        var usbSettings = Data_PbUsbConnectionSettings()
        usbSettings.mode = enabled ? .on : .off
        currentSettings.usbConnectionSettings = usbSettings
        _ = try await writeUserDeviceSettings(client: client, session: session, polarUserDeviceSettings: currentSettings, preferredPath: settingsPath)
    }


    func setAutomaticTrainingDetectionSettings(_ identifier: String, mode: Bool, sensitivity: Int, minimumDuration: Int) async throws {
        logApiCall("setAutomaticTrainingDetectionSettings", ("identifier", identifier), ("mode", mode), ("sensitivity", sensitivity), ("minimumDuration", minimumDuration))
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else { throw PolarErrors.serviceNotFound }
        let (settingsPath, currentProto) = try await readUserDeviceSettings(client: client, session: session)
        var currentSettings = currentProto
        var atdSettings = Data_PbAutomaticTrainingDetectionSettings()
        atdSettings.state = mode ? .on : .off
        atdSettings.sensitivity = UInt32(sensitivity)
        atdSettings.minimumTrainingDurationSeconds = UInt32(minimumDuration)
        currentSettings.automaticMeasurementSettings.automaticTrainingDetectionSettings = atdSettings
        _ = try await writeUserDeviceSettings(client: client, session: session, polarUserDeviceSettings: currentSettings, preferredPath: settingsPath)
    }

    
    func setDaylightSavingTime(_ identifier: String) async throws {
        logApiCall("setDaylightSavingTime", ("identifier", identifier))
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else { throw PolarErrors.serviceNotFound }
        let (settingsPath, currentProto) = try await readUserDeviceSettings(client: client, session: session)
        var currentSettings = currentProto
        guard let nextDSTTransition = TimeZone.current.nextDaylightSavingTimeTransition(after: Date()) else { throw PolarErrors.polarBleSdkInternalException(description: "Could not get next daylight saving time transition for time zone \(TimeZone.current).") }
        let nextDSTOffset = TimeZone.current.daylightSavingTimeOffset(for: nextDSTTransition.addingTimeInterval(24*60*60)) - TimeZone.current.daylightSavingTimeOffset(for: nextDSTTransition.addingTimeInterval(-(24*60*60)))
        currentSettings.daylightSaving.nextDaylightSavingTime = PolarTimeUtils.dateToPbSystemDateTime(date: nextDSTTransition)
        currentSettings.daylightSaving.offset = Int32(nextDSTOffset)
        _ = try await writeUserDeviceSettings(client: client, session: session, polarUserDeviceSettings: currentSettings, preferredPath: settingsPath)
    }


    public func setTelemetryEnabled(_ identifier: String, enabled: Bool) async throws {
        logApiCall("setTelemetryEnabled", ("identifier", identifier), ("enabled", enabled))
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as! BlePsFtpClient
        let (settingsPath, currentSettings) = try await readUserDeviceSettings(client: client, session: session)
        var currentProto = currentSettings
        currentProto.telemetrySettings.telemetryEnabled = enabled
        _ = try await writeUserDeviceSettings(client: client, session: session, polarUserDeviceSettings: currentProto, preferredPath: settingsPath)
        BleLogger.trace("Telemetry enabled=\(enabled) written for \(identifier)")
    }

    
    func setMultiBLEConnectionMode(identifier: String, enable: Bool) async throws {
        logApiCall("setMultiBLEConnectionMode", ("identifier", identifier))
        let session = try serviceClientUtils.sessionPfcClientReady(identifier)
        guard let client = session.fetchGattClient(BlePfcClient.PFC_SERVICE) as? BlePfcClient else { throw PolarErrors.serviceNotFound }
        let enableValue: UInt8 = enable ? 1 : 0
        let response = try await client.sendControlPointCommand(BlePfcClient.PfcMessage.pfcConfigureMultiConnection, value: enableValue)
        if response.status != .success { throw PolarErrors.operationNotSupported }
    }

    
    func getMultiBLEConnectionMode(identifier: String) async throws -> Bool {
        logApiCall("getMultiBLEConnectionMode", ("identifier", identifier))
        let session = try await serviceClientUtils.waitPfcClientReady(identifier)
        guard let client = session.fetchGattClient(BlePfcClient.PFC_SERVICE) as? BlePfcClient else { throw PolarErrors.serviceNotFound }
        let response = try await client.sendControlPointCommand(BlePfcClient.PfcMessage.pfcRequestMultiConnectionSetting, value: UInt8(0))
        if response.payload.isEmpty { return false }
        return response.payload[0] == 1
    }
    
    func setSecurityMode(identifier: String, secure: Bool) async throws {
        logApiCall("setSecurityMode", ("identifier", identifier))
        let session = try serviceClientUtils.sessionPfcClientReady(identifier)
        guard let client = session.fetchGattClient(BlePfcClient.PFC_SERVICE) as? BlePfcClient else { throw PolarErrors.serviceNotFound }
        let command = BlePfcClient.PfcMessage.pfcConfigureSecurityMode
        let mode: UInt8 = secure ? 1 : 0
        let response = try await client.sendControlPointCommand(command, value: mode)
        guard response.responseCode == 0xF0 else {
            throw PolarErrors.securityModeWriteFailed(reason: .unexpectedResponseCode, statusCode: nil)
        }
        guard response.opCode == UInt8(command.rawValue) else {
            throw PolarErrors.securityModeWriteFailed(reason: .unexpectedOpcode, statusCode: nil)
        }

        let reason: PolarErrors.SecurityModeWriteFailure
        switch response.status {
        case .success: return
        case .errorNotSupported: throw PolarErrors.operationNotSupported
        case .errorInvalidParameter: reason = .invalidParameter
        case .errorOperationFailed: reason = .operationFailed
        case .errorNotAllowed: reason = .notAllowed
        case .unknownErrorCode: reason = .unknownStatus
        }
        throw PolarErrors.securityModeWriteFailed(reason: reason, statusCode: response.rawStatusCode)
    }

    func setSensorInitiatedSecurityMode(identifier: String, enable: Bool) async throws {
        logApiCall("setSensorInitiatedSecurityMode", ("identifier", identifier))
        let session = try serviceClientUtils.sessionPfcClientReady(identifier)
        guard let client = session.fetchGattClient(BlePfcClient.PFC_SERVICE) as? BlePfcClient else { throw PolarErrors.serviceNotFound }
        let enableValue: UInt8 = enable ? 1 : 0
        BleLogger.trace("Send sensor initiated security mode value to device \(identifier) with mode \(enable).")
        let response = try await client.sendControlPointCommand(BlePfcClient.PfcMessage.pfcConfigureSensorInitiatedSecurityMode, value: enableValue)
        if response.status != .success { throw PolarErrors.operationNotSupported }
    }

    
    func getSensorInitiatedSecurityMode(identifier: String) async throws -> Bool {
        logApiCall("getSensorInitiatedSecurityMode", ("identifier", identifier))
        let session = try await serviceClientUtils.waitPfcClientReady(identifier)
        guard let client = session.fetchGattClient(BlePfcClient.PFC_SERVICE) as? BlePfcClient else { throw PolarErrors.serviceNotFound }
        BleLogger.trace("Request sensor initiated security mode value from device \(identifier).")
        let response = try await client.sendControlPointCommand(BlePfcClient.PfcMessage.pfcRequestSensorInitiatedSecurityMode, value: UInt8(0))
        if response.payload.isEmpty { return false }
        return response.payload[0] == 1
    }

    
    func sendInitializationAndStartSyncNotifications(identifier: String) async throws {
        logApiCall("sendInitializationAndStartSyncNotifications", ("identifier", identifier))
        BleLogger.trace("sendInitializationAndStartSyncNotifications: start device \(identifier)")
        do {
            let session = try serviceClientUtils.sessionFtpClientReady(identifier)
            let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as! BlePsFtpClient
            _ = try await client.query(Protocol_PbPFtpQuery.requestSynchronization.rawValue, parameters: nil)
            try await client.sendNotification(Protocol_PbPFtpHostToDevNotification.initializeSession.rawValue, parameters: nil)
            try await client.sendNotification(Protocol_PbPFtpHostToDevNotification.startSync.rawValue, parameters: nil)
        } catch {
            BleLogger.error("sendInitializationAndStartSyncNotifications: error \(identifier): \(error)")
            throw error
        }
    }


    /// Waits for the device to reconnect after factory reset and starts sync. The link can drop once more
    /// while the device is still settling after the reset, so a lost connection is retried a few times.
    func reconnectAndStartSyncWithRetry(identifier: String, maxAttempts: Int = 3, waitForDeviceDownSeconds: Int = 10) async throws {
        var attempt = 1
        while true {
            try await waitDeviceSessionWithPftpToOpen(identifier: identifier, timeoutSeconds: 6*60, waitForDeviceDownSeconds: waitForDeviceDownSeconds)
            do {
                try await sendInitializationAndStartSyncNotifications(identifier: identifier)
                return
            } catch {
                guard attempt < maxAttempts, Self.isConnectionLost(error) else { throw error }
                BleLogger.trace("Connection lost while starting sync for \(identifier), retrying (\(attempt)/\(maxAttempts)): \(error)")
                attempt += 1
            }
        }
    }

    private static func isConnectionLost(_ error: Error) -> Bool {
        if case BleGattException.gattDisconnected = error { return true }
        if case BlePsFtpException.operationCanceled = error { return true }
        return false
    }


    func sendTerminateAndStopSyncNotifications(identifier: String) async throws {
        logApiCall("sendTerminateAndStopSyncNotifications", ("identifier", identifier))
        BleLogger.trace("sendTerminateAndStopSyncNotifications: start device \(identifier)")
         do {
             let session = try serviceClientUtils.sessionFtpClientReady(identifier)
             let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as! BlePsFtpClient
             var params = Protocol_PbPFtpStopSyncParams()
             params.completed = true
             let parameters = try params.serializedData() as NSData
             try await client.sendNotification(Protocol_PbPFtpHostToDevNotification.stopSync.rawValue, parameters: parameters)
             try await client.sendNotification(Protocol_PbPFtpHostToDevNotification.terminateSession.rawValue, parameters: nil)
         } catch {
             BleLogger.error("sendTerminateAndStopSyncNotifications: error \(identifier): \(error)")
             throw error
         }
    }

    
    func sendTerminateSessionNotification(identifier: String) async throws {
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as! BlePsFtpClient
        try await client.sendNotification(Protocol_PbPFtpHostToDevNotification.terminateSession.rawValue, parameters: nil)
    }

    
    func sendStopSyncNotification(identifier: String) async throws {
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as! BlePsFtpClient
        var params = Protocol_PbPFtpStopSyncParams()
        params.completed = true
        let parameters = try params.serializedData() as NSData
        try await client.sendNotification(Protocol_PbPFtpHostToDevNotification.stopSync.rawValue, parameters: parameters)
    }

    
    private func getDeviceSettingsPath(_ session: BleDeviceSession) -> String {
        let fsType = BlePolarDeviceCapabilitiesUtility.fileSystemType(session.advertisementContent.polarDeviceType)
        switch fsType {
        case .h10FileSystem:
            return SENSOR_SETTINGS_FILE_PATH
        default:
            return DEVICE_SETTINGS_FILE_PATH
        }
    }

    private func readUserDeviceSettings(
        client: BlePsFtpClient,
        session: BleDeviceSession
    ) async throws -> (String, Data_PbUserDeviceSettings) {
        let settingsPath = getDeviceSettingsPath(session)
        BleLogger.trace("User settings read path for device type \(session.advertisementContent.polarDeviceType): \(sanitizePathForLog(settingsPath))")
        if !(try await userSettingsFileExists(client: client, settingsPath: settingsPath)) {
            BleLogger.error("User settings file does not exist at \(sanitizePathForLog(settingsPath)).")
            throw PolarErrors.deviceError(description: "User device settings file is missing on device")
        }
        BleLogger.trace("Reading user settings from path \(sanitizePathForLog(settingsPath))")
        let settings = try await getUserDeviceSettingsProto(client: client, settingsPath: settingsPath)
        BleLogger.trace("User settings read succeeded from path \(sanitizePathForLog(settingsPath))")
        return (settingsPath, settings)
    }

    private func userSettingsFileExists(client: BlePsFtpClient, settingsPath: String) async throws -> Bool {
        let normalizedPath = settingsPath.hasPrefix("/") ? settingsPath : "/\(settingsPath)"
        let nsPath = normalizedPath as NSString
        let directoryPath = nsPath.deletingLastPathComponent.isEmpty ? "/" : nsPath.deletingLastPathComponent
        let fileName = nsPath.lastPathComponent

        var operation = Protocol_PbPFtpOperation()
        operation.command = .get
        operation.path = directoryPath.hasSuffix("/") ? directoryPath : "\(directoryPath)/"
        let request = try operation.serializedData()

        do {
            let directoryPathForLog = sanitizePathForLog(operation.path)
            BleLogger.trace("Listing directory for user settings check: \(directoryPathForLog) (target file: \(fileName))")
            let data = try await client.request(request)
            let directory = try Protocol_PbPFtpDirectory(serializedBytes: data as Data)
            let fileFound = directory.entries.contains { entry in
                let entryName = entry.name.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
                return entryName == fileName
            }
            if !fileFound {
                BleLogger.trace("User settings file \(sanitizePathForLog(settingsPath)) not present in directory listing \(directoryPathForLog)")
            }
            return fileFound
        } catch let error as BlePsFtpException {
            if case let BlePsFtpException.responseError(code) = error,
               code == Protocol_PbPFtpError.noSuchFileOrDirectory.rawValue {
                BleLogger.trace("Directory not found while checking user settings file \(sanitizePathForLog(settingsPath)): \(sanitizePathForLog(operation.path))")
                return false
            }
            throw error
        }
    }

    private func getUserDeviceSettingsProto(client: BlePsFtpClient, settingsPath: String = DEVICE_SETTINGS_FILE_PATH) async throws -> Data_PbUserDeviceSettings {
        var operation = Protocol_PbPFtpOperation()
        operation.command = .get
        operation.path = settingsPath
        let request = try operation.serializedData()
        let responseData = try await client.request(request)
        let data = Data(responseData)
        do {
            return try Data_PbUserDeviceSettings(serializedBytes: data)
        } catch {
            let preview = data.prefix(32).map { String(format: "%02X", $0) }.joined(separator: " ")
            let directoryHint: String
            if let directory = try? Protocol_PbPFtpDirectory(serializedBytes: data) {
                directoryHint = "looksLikeDirectoryProto(entries=\(directory.entries.count))"
            } else {
                directoryHint = "notDirectoryProto"
            }
            BleLogger.error("User settings decode failed path=\(sanitizePathForLog(settingsPath)) bytes=\(data.count) preview=\(preview) \(directoryHint) error=\(error)")
            throw PolarErrors.deviceError(description: "User device settings file is unreadable or undecodable")
        }
    }

    private func writeUserDeviceSettings(
        client: BlePsFtpClient,
        session: BleDeviceSession,
        polarUserDeviceSettings: Data_PbUserDeviceSettings,
        preferredPath: String? = nil
    ) async throws -> String {
        let settingsPath = preferredPath ?? getDeviceSettingsPath(session)
        BleLogger.trace("Writing user settings using model-selected path: \(sanitizePathForLog(settingsPath))")
        try await setUserDeviceSettingsProto(client: client, polarUserDeviceSettings: polarUserDeviceSettings, settingsPath: settingsPath)
        BleLogger.trace("User settings write succeeded at \(sanitizePathForLog(settingsPath))")
        return settingsPath
    }


    private func setUserDeviceSettingsProto(client: BlePsFtpClient, polarUserDeviceSettings: Data_PbUserDeviceSettings, settingsPath: String = DEVICE_SETTINGS_FILE_PATH) async throws {
        var operation = Protocol_PbPFtpOperation()
        operation.command = .put
        operation.path = settingsPath
        let proto = try operation.serializedData()
        let settingsData = try polarUserDeviceSettings.serializedData()
        let inputStream = InputStream(data: settingsData)
        for try await _ in client.write(proto as NSData, data: inputStream) {}
    }

    
    public func setAutomaticOHRMeasurementEnabled(_ identifier: String, enabled: Bool) async throws {
        logApiCall("setAutomaticOHRMeasurementEnabled", ("identifier", identifier))
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as! BlePsFtpClient
        let (settingsPath, currentSettings) = try await readUserDeviceSettings(client: client, session: session)
        var updated = currentSettings
        var autosSettings = Data_PbAutomaticMeasurementSettings()
        autosSettings.state = enabled ? .alwaysOn : .off
        if !enabled {
            autosSettings.clearTimedSettings()
            autosSettings.clearIntelligentTimedSettings()
        }
        updated.automaticMeasurementSettings.automaticOhrMeasurement = autosSettings
        _ = try await writeUserDeviceSettings(client: client, session: session, polarUserDeviceSettings: updated, preferredPath: settingsPath)
        BleLogger.trace("AUTOS files enabled=\(enabled) written for \(identifier)")
    }


    // Removed: old Single<> version - use the async throws version above
    private func _unused_getUserDeviceSettingsProto_placeholder() -> Never { fatalError() }

    
    func checkIfDirectoryIsEmpty(directoryPath: String, client: BlePsFtpClient) async throws -> Bool {
        return try await fileUtils.checkIfDirectoryIsEmpty(directoryPath: directoryPath, client: client)
    }

    
    func removeSingleFile(identifier: String, filePath: String) async throws -> NSData {
        return try await fileUtils.removeSingleFile(identifier: identifier, filePath: filePath)
    }

    
    private func dateFromStringWOTime(dateFrom: String) -> Date {
        
        let year = Int(String(dateFrom[dateFrom.index(dateFrom.startIndex, offsetBy: 0)..<dateFrom.index(dateFrom.endIndex, offsetBy: -4)]))
        let month = Int(String(dateFrom[dateFrom.index(dateFrom.startIndex , offsetBy: 4)..<dateFrom.index(dateFrom.endIndex, offsetBy: -2)]))
        let day = Int(String(dateFrom[dateFrom.index(dateFrom.startIndex, offsetBy: 6)..<dateFrom.index(dateFrom.endIndex, offsetBy: 0)]))
        
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(abbreviation: "UTC")!
        
        var datecomponents = DateComponents()
        datecomponents.year = year
        datecomponents.month = month
        datecomponents.day = day
        datecomponents.hour = 0
        datecomponents.minute = 0
        datecomponents.second = 0
        
        return calendar.date(from: datecomponents)!
    }

    /// Factory reset for firmware update; the device dropping the connection during the reset is expected.
    func doFactoryResetForFirmwareUpdate(_ identifier: String) async throws {
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        do {
            try await self.doFactoryReset(identifier, preservePairingInformation: true)
        } catch let error as BleGattException {
            if case .gattDisconnected = error { BleLogger.trace("doFactoryReset(preservePairingInformation) gattDisconnected") }
            else { throw self.handleError(error) }
        } catch BlePsFtpException.operationCanceled {
            // H10 drops the connection during factory reset. The cancel can be raised before the session
            // state changes, so give the state a moment to show the disconnect. Any other cancel is an error.
            guard try await Self.waitForSessionDisconnected(session) else { throw BlePsFtpException.operationCanceled }
            BleLogger.trace("doFactoryReset(preservePairingInformation) operationCanceled, device disconnected")
        }
    }

    private static func isSessionDisconnected(_ session: BleDeviceSession) -> Bool {
        return session.state == .sessionClosed || session.state == .sessionClosing || session.state == .sessionOpenPark
    }

    /// The disconnect error can be raised before the session state is updated, so give the state a moment to catch up.
    /// Throws CancellationError when the task is cancelled while it waits.
    static func waitForSessionDisconnected(_ session: BleDeviceSession, timeoutSeconds: Double = 2) async throws -> Bool {
        let deadline = Date().addingTimeInterval(timeoutSeconds)
        while !isSessionDisconnected(session) && Date() < deadline {
            try await Task.sleep(nanoseconds: 100_000_000)
        }
        return isSessionDisconnected(session)
    }

    // On second Try Again the host restarts the operation after 1 second until the device returns another code.
    static let firmwareTryAgainDelayNanos: UInt64 = 1_000_000_000

    private static func isTryAgain(_ error: Error) -> Bool {
        return Protocol_PbPFtpError(rawValue: (error as NSError).code) == .tryAgain
            && (error as NSError).domain.contains("ResponseError")
    }

    /// Restarts the operation after a tryAgain response until the device returns another result. Stops on task cancellation.
    static func retryOnTryAgain<T>(description: String, delayNanos: UInt64 = firmwareTryAgainDelayNanos,
                                   _ operation: () async throws -> T) async throws -> T {
        var attempt = 0
        while true {
            do {
                return try await operation()
            } catch {
                guard isTryAgain(error) else { throw error }
                attempt += 1
                BleLogger.trace("\(description) rejected with tryAgain, retry #\(attempt)")
                try await Task.sleep(nanoseconds: delayNanos)
            }
        }
    }

    func writeFirmwareToDeviceAsync(identifier: String, firmwareFilePath: String, firmwareBytes: Data) -> AsyncThrowingStream<UInt, Error> {
        return AsyncThrowingStream { continuation in
            let writeTask = Task<Void, Never> {
                do {
                    guard let session = try? self.serviceClientUtils.sessionFtpClientReady(identifier) else {
                        continuation.finish(throwing: PolarErrors.deviceNotConnected)
                        return
                    }
                    guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else {
                        continuation.finish(throwing: PolarErrors.serviceNotFound)
                        return
                    }
                    BleLogger.trace("Prepare firmware update for \(firmwareFilePath)")
                    try await Self.retryOnTryAgain(description: "prepare firmware update") {
                        _ = try await client.query(Protocol_PbPFtpQuery.prepareFirmwareUpdate.rawValue, parameters: nil)
                    }
                    BleLogger.trace("Start \(firmwareFilePath) write")
                    var builder = Protocol_PbPFtpOperation()
                    builder.command = .put
                    builder.path = firmwareFilePath
                    let proto = try builder.serializedData()
                    var totalWritten: UInt = 0
                    do {
                        // tryAgain can also interrupt a write that has already made progress; restart it from the beginning.
                        try await Self.retryOnTryAgain(description: "Firmware write") {
                            totalWritten = 0
                            for try await bytesWritten in client.write(proto as NSData, data: InputStream(data: firmwareBytes)) {
                                totalWritten = bytesWritten
                                BleLogger.trace("Writing firmware update file, bytes written: \(bytesWritten)/\(firmwareBytes.count)")
                                continuation.yield(bytesWritten)
                            }
                        }
                    } catch {
                        // H10 exception: the device installs SYSUPDAT.IMG and drops the link before it sends
                        // the final PFTP response. Accept this only if all bytes are written and the session
                        // is closed. The caller then waits for the device to reconnect after the reboot.
                        var disconnectError = false
                        if case BleGattException.gattDisconnected = error { disconnectError = true }
                        if case BlePsFtpException.operationCanceled = error { disconnectError = true }
                        let isH10 = BlePolarDeviceCapabilitiesUtility.fileSystemType(session.advertisementContent.polarDeviceType) == .h10FileSystem
                        let sessionDisconnected = try await (disconnectError ? Self.waitForSessionDisconnected(session) : false)
                        if firmwareFilePath.contains("SYSUPDAT.IMG") && isH10 && disconnectError
                            && sessionDisconnected && totalWritten >= UInt(firmwareBytes.count) {
                            BleLogger.trace("SYSUPDAT.IMG fully written, device disconnected to install")
                            continuation.finish()
                            return
                        }
                        throw error
                    }
                    if firmwareFilePath.contains("SYSUPDAT.IMG") {
                        BleLogger.trace("Firmware file is SYSUPDAT.IMG, waiting for reboot")
                    }
                    continuation.finish()
                } catch {
                    if let pftpError = Protocol_PbPFtpError(rawValue: (error as NSError)._code) {
                        if pftpError == .batteryTooLow {
                            continuation.finish(throwing: PolarErrors.deviceError(description: "Battery too low to perform firmware update"))
                        } else if pftpError == .rebooting && firmwareFilePath.contains("SYSUPDAT.IMG") {
                            BleLogger.trace("PFTP firmware file write success - device is rebooting")
                            continuation.finish()
                        } else {
                            BleLogger.error("PFTP error during firmware write: \(error.localizedDescription)")
                            continuation.finish(throwing: self.handleError(error))
                        }
                    } else {
                        BleLogger.error("PFTP error during firmware write: \(error.localizedDescription)")
                        continuation.finish(throwing: self.handleError(error))
                    }
                }
            }
            continuation.onTermination = { _ in writeTask.cancel() }
        }
    }

    func waitDeviceSessionWithPftpToOpen(identifier: String, timeoutSeconds: Int, waitForDeviceDownSeconds: Int = 0) async throws {
        if waitForDeviceDownSeconds > 0 {
            try await Task.sleep(nanoseconds: UInt64(waitForDeviceDownSeconds) * 1_000_000_000)
        }
        let deadline = Date().addingTimeInterval(Double(timeoutSeconds))
        while Date() < deadline {
            if let session = try? serviceClientUtils.sessionFtpClientReady(identifier), session.state == .sessionOpen { return }
            try await Task.sleep(nanoseconds: 500_000_000)
        }
        throw PolarErrors.polarBleSdkInternalException(description: "Timeout waiting for device \(identifier) to be ready")
    }

    func querySettings(_ identifier: String, type: PmdMeasurementType, recordingType: PmdRecordingType) async throws -> PolarSensorSetting {
        let session = try serviceClientUtils.sessionPmdClientReady(identifier)
        guard let client = session.fetchGattClient(BlePmdClient.PMD_SERVICE) as? BlePmdClient else { throw PolarErrors.serviceNotFound }
        do {
            let setting = try await client.querySettings(type, recordingType)
            return setting.mapToPolarSettings()
        } catch {
            throw PolarErrors.deviceError(description: "\(error)")
        }
    }

    
    func queryFullSettings(_ identifier: String, type: PmdMeasurementType, recordingType: PmdRecordingType) async throws -> PolarSensorSetting {
        let session = try serviceClientUtils.sessionPmdClientReady(identifier)
        guard let client = session.fetchGattClient(BlePmdClient.PMD_SERVICE) as? BlePmdClient else { throw PolarErrors.serviceNotFound }
        do {
            let setting = try await client.queryFullSettings(type, recordingType)
            return setting.mapToPolarSettings()
        } catch {
            throw PolarErrors.deviceError(description: "\(error)")
        }
    }

    
    func startStreaming<T, S: AsyncSequence>(_ identifier: String, type: PmdMeasurementType, settings: PolarSensorSetting, observer: @escaping (_ client: BlePmdClient) -> S) -> AsyncThrowingStream<T, Error> where S.Element == T {
        return AsyncThrowingStream { continuation in
            let task = Task {
                do {
                    let session = try self.serviceClientUtils.sessionPmdClientReady(identifier)
                    let client = session.fetchGattClient(BlePmdClient.PMD_SERVICE) as! BlePmdClient
                    try await client.startMeasurement(type, settings: settings.map2PmdSetting())
                    var stoppedByDevice = false
                    defer {
                        if !stoppedByDevice {
                            Task { try? await client.stopMeasurement(type) }
                        }
                    }
                    do {
                        for try await value in observer(client) { continuation.yield(value) }
                    } catch {
                        if case BlePmdError.bleOnlineStreamClosed = error {
                            stoppedByDevice = true
                        }
                        throw error
                    }
                    continuation.finish()
                } catch {
                    if case BlePmdError.bleOnlineStreamClosed = error {
                        continuation.finish(throwing: error)
                    } else {
                        continuation.finish(throwing: PolarErrors.deviceError(description: "\(error)"))
                    }
                }
            }
            continuation.onTermination = { _ in task.cancel() }  // ← link cancellation
        }
    }
    
    private func fetchDirectoryEntries(_ path: String, client: BlePsFtpClient, condition: @escaping (_ p: String) -> Bool) async throws -> [(name: String, size: UInt64)] {
        var operation = Protocol_PbPFtpOperation()
        operation.command = .get
        operation.path = path
        let request = try operation.serializedData()
        let data = try await client.request(request)
        let dir = try Protocol_PbPFtpDirectory(serializedBytes: data as Data)
        return dir.entries.compactMap { entry -> (name: String, size: UInt64)? in
            condition(entry.name) ? (name: path + entry.name, size: entry.size) : nil
        }
    }

    
    func fetchRecursive(_ path: String, client: BlePsFtpClient, condition: @escaping (_ p: String) -> Bool) async throws -> [(name: String, size: UInt64)] {
        var operation = Protocol_PbPFtpOperation()
        operation.command = .get
        operation.path = path
        let request = try operation.serializedData()
        do {
            let data = try await client.request(request)
            let dir = try Protocol_PbPFtpDirectory(serializedBytes: data as Data)
            var results: [(name: String, size: UInt64)] = []
            for entry in dir.entries {
                if condition(entry.name) {
                    let fullPath = path + entry.name
                    if fullPath.hasSuffix("/") {
                        let sub = try await fetchRecursive(fullPath, client: client, condition: condition)
                        results.append(contentsOf: sub)
                    } else {
                        results.append((name: fullPath, size: entry.size))
                    }
                }
            }
            return results
        } catch {
            if case let BlePsFtpException.responseError(code) = error, code == 103 {
                BleLogger.trace("Directory not found at path: \(sanitizePathForLog(path)). Returning empty list.")
                return []
            }
            throw PolarErrors.deviceError(description: "\(error)")
        }
    }

    
    func enableSDKMode(_ identifier: String) async throws {
        logApiCall("enableSDKMode", ("identifier", identifier))
        let session = try serviceClientUtils.sessionPmdClientReady(identifier)
        guard let client = session.fetchGattClient(BlePmdClient.PMD_SERVICE) as? BlePmdClient else { throw PolarErrors.serviceNotFound }
        try await client.startSdkMode()
    }

    
    func disableSDKMode(_ identifier: String) async throws {
        logApiCall("disableSDKMode", ("identifier", identifier))
        let session = try serviceClientUtils.sessionPmdClientReady(identifier)
        guard let client = session.fetchGattClient(BlePmdClient.PMD_SERVICE) as? BlePmdClient else { throw PolarErrors.serviceNotFound }
        try await client.stopSdkMode()
    }

    
    func isSDKModeEnabled(_ identifier: String) async throws -> Bool {
        logApiCall("isSDKModeEnabled", ("identifier", identifier))
        let session = try await serviceClientUtils.waitPmdClientReady(identifier)
        guard let client = session.fetchGattClient(BlePmdClient.PMD_SERVICE) as? BlePmdClient else { throw PolarErrors.serviceNotFound }
        let mode = try await client.isSdkModeEnabled()
        return mode != PmdSdkMode.disabled
    }


    func getBatteryLevel(identifier: String) throws -> Int {
        logApiCall("getBatteryLevel", ("identifier", identifier))
        do {
            let session = try serviceClientUtils.sessionServiceReady(identifier, service: BleBasClient.BATTERY_SERVICE)
            let client = session.fetchGattClient(BleBasClient.BATTERY_SERVICE) as! BleBasClient
            return client.getBatteryLevel()
        } catch let err {
            throw handleError(err)
        }
    }
    
    func getChargerState(identifier: String) throws -> BleBasClient.ChargeState {
        logApiCall("getChargerState", ("identifier", identifier))
        do {
            let session = try serviceClientUtils.sessionServiceReady(identifier, service: BleBasClient.BATTERY_SERVICE)
            let client = session.fetchGattClient(BleBasClient.BATTERY_SERVICE) as! BleBasClient
            return client.getChargeState()
        } catch let err {
            throw handleError(err)
        }
    }

    func getRSSIValue(_ identifier: String) throws -> Int {
        logApiCall("getRSSIValue", ("identifier", identifier))
        return try self.serviceClientUtils.getRSSIValue(identifier)
    }

    func checkIfDeviceDisconnectedDueRemovedPairing(_ identifier: String) throws -> Bool {
        logApiCall("checkIfDeviceDisconnectedDueRemovedPairing", ("identifier", identifier))
        do {
            return try serviceClientUtils.checkIfDeviceDisconnectedDueRemovedPairing(identifier: identifier)
        } catch let err {
            throw PolarErrors.deviceError(description: "Failed to check if BLE was disconnected due to removed pairing for device \(identifier). Error: \(err.localizedDescription)")
        }
    }


    func handleError(_ error: Error) -> Error {
        let nsError = error as NSError

        if let mapped = Protocol_PbPFtpError(rawValue: nsError.code) {
            return NSError(
                domain: nsError.domain,
                code: nsError.code,
                userInfo: [NSLocalizedDescriptionKey: "\(mapped) (\(nsError.localizedDescription))"]
            )
        }

        return error
    }

}

private extension PolarBleApiImpl {
    static func mapDeviceCommand(_ command: BleDeviceCommand) -> PolarBleDeviceCommand {
        switch command {
        case .restart: return .restart
        case .factoryReset: return .factoryReset
        case .warehouseSleep: return .warehouseSleep
        case .hibernate: return .hibernate
        case .turnOff: return .turnOff
        }
    }

    // CoreBluetooth exposes far less than Android's raw HCI/GATT status — just an optional
    // Error. This formats whatever is available (domain + code) for disconnect log lines.
    static func describeDisconnectError(_ error: Error?) -> String {
        guard let error else { return "nil" }
        let nsError = error as NSError
        return "\(nsError.domain)#\(nsError.code)"
    }

    static func disconnectInfo(for session: BleDeviceSession) -> PolarBleDisconnectInfo {
        let pendingCommand = session.expectedDeviceCommandIfStillValid()
        let result: PolarBleDisconnectInfo
        if session.connectionAttemptsExhausted {
            // Retry budget spent: automatic reconnection stopped; the app may offer a manual connect.
            result = PolarBleDisconnectInfo(reason: .connectionLost, recoveryAction: PolarBleRecoveryAction.none)
            BleLogger.trace("Disconnect classified addr=\(session.address) reason=\(result.reason) after \(session.consecutiveConnectFailures) failed attempts, automatic reconnection stopped")
            return result
        }
        switch session.error?.bleDisconnectReason {
        case .insufficientEncryption:
            result = PolarBleDisconnectInfo(
                reason: session.securityRecoveryExhausted ? .pairingNegotiationFailed : .insufficientEncryption,
                recoveryAction: session.securityRecoveryExhausted
                    ? .retryPairing
                    : (session.hasEstablishedConnection ? .removePairingAndPairAgain : .retryOperation)
            )
        case .encryptionTimedOut:
            // A timeout re-encrypting an already-bonded session (routine reconnect) is almost
            // always plain range/RF interference and self-heals; only flag it when the timeout
            // happens during initial pairing, where it may indicate a real negotiation problem.
            result = PolarBleDisconnectInfo(
                reason: .encryptionTimedOut,
                recoveryAction: session.hasEstablishedConnection ? .none : .retryConnection
            )
        case .pairingInformationRemoved:
            result = PolarBleDisconnectInfo(reason: .pairingInformationRemoved, recoveryAction: .removePairingAndPairAgain)
        case .uuidNotAllowed:
            result = PolarBleDisconnectInfo(reason: .uuidNotAllowed, recoveryAction: .retryOperation)
        case .unknown:
            if let pendingCommand {
                result = PolarBleDisconnectInfo(reason: .deviceCommand, recoveryAction: .none, deviceCommand: mapDeviceCommand(pendingCommand))
            } else {
                result = PolarBleDisconnectInfo(reason: .unknown, recoveryAction: .none)
            }
        case nil:
            if let pendingCommand {
                result = PolarBleDisconnectInfo(reason: .deviceCommand, recoveryAction: .none, deviceCommand: mapDeviceCommand(pendingCommand))
            } else {
                result = PolarBleDisconnectInfo(reason: .connectionLost, recoveryAction: .none)
            }
        }

        BleLogger.trace("Disconnect classified addr=\(session.address) error=\(describeDisconnectError(session.error)) reason=\(result.reason) pendingDeviceCommand=\(String(describing: pendingCommand))")
        if pendingCommand != nil && result.reason != .deviceCommand {
            BleLogger.error("Disconnect for pending device command \(String(describing: pendingCommand)) on \(session.address) arrived with unexpected classification \(result.reason) (error=\(describeDisconnectError(session.error)))")
        }
        return result
    }
}

extension String {
    func matches(_ regex: String) -> Bool {
        if let regex = try? NSRegularExpression(pattern: regex, options: .caseInsensitive) {
            return regex.matches(in: self, options: [], range: NSRange(location: 0, length: self.count)).count == 1
        }
        return false
    }
    
    func contains(_ regex: String) -> Bool {
        if let regex = try? NSRegularExpression(pattern: regex, options: []) {
            return (regex.firstMatch(in: self, options: [], range: NSRange(location: 0, length: self.utf16.count)) != nil)
        }
        return false
    }

    func containsCaseInsensitive(_ regex: String) -> Bool {
        if let regex = try? NSRegularExpression(pattern: regex, options: [.caseInsensitive]) {
            return (regex.firstMatch(in: self, options: [], range: NSRange(location: 0, length: self.utf16.count)) != nil)
        }
        return false
    }
}



extension GyrData {
    func mapToPolarData() -> PolarGyroData {
        var polarSamples: [(timeStamp: UInt64, x: Float, y: Float, z: Float)] = []
        for sample in self.samples {
            polarSamples.append((timeStamp: sample.timeStamp, x: sample.x, y: sample.y, z: sample.z))
        }
        return PolarGyroData(polarSamples)
    }
}

extension AccData {
    func mapToPolarData() -> PolarAccData {
        var polarSamples: [(timeStamp: UInt64, x: Int32, y: Int32, z: Int32)] = []
        for sample in self.samples {
            polarSamples.append((timeStamp: sample.timeStamp, x: sample.x, y: sample.y, z: sample.z))
        }
        return PolarAccData(polarSamples)
    }
}

extension MagData {
    func mapToPolarData() -> PolarMagnetometerData {
        var polarSamples: [(timeStamp: UInt64, x: Float, y: Float, z: Float)] = []
        for sample in self.samples {
            polarSamples.append((timeStamp: sample.timeStamp, x: sample.x, y: sample.y, z: sample.z))
        }
        return PolarMagnetometerData(polarSamples)
    }
}

extension PpiData {
    func mapToPolarData() -> PolarPpiData {
        var polarSamples: [(timeStamp: UInt64, hr: Int, ppInMs: UInt16, ppErrorEstimate: UInt16, blockerBit: Int, skinContactStatus: Int, skinContactSupported: Int)] = []
        for sample in self.samples {
            polarSamples.append((timeStamp: sample.timeStamp, hr: sample.hr, ppInMs: sample.ppInMs, ppErrorEstimate: sample.ppErrorEstimate, blockerBit: sample.blockerBit, skinContactStatus: sample.skinContactStatus, skinContactSupported: sample.skinContactSupported))
        }
        return PolarPpiData(timeStamp: 0, samples: polarSamples)
    }
}

extension OfflineHrData {
    func mapToPolarData() -> PolarHrData {
        var polarSamples: [(hr: UInt8, ppgQuality: UInt8, correctedHr: UInt8, rrsMs: [Int], rrAvailable: Bool, contactStatus: Bool, contactStatusSupported: Bool)] = []
        for sample in self.samples {
            let data = [(hr: sample.hr, ppgQuality: sample.ppgQuality, correctedHr: sample.correctedHr, rrsMs: [], rrAvailable: false, contactStatus: false, contactStatusSupported: false)]
            polarSamples.append((hr: sample.hr, ppgQuality: sample.ppgQuality, correctedHr: sample.correctedHr, rrsMs: [], rrAvailable: false, contactStatus: false, contactStatusSupported: false))
        }
        return polarSamples
    }
}

extension EcgData {
    func mapToPolarData() -> PolarEcgData {
        var polarSamples: [(timeStamp: UInt64, voltage: Int32)] = []
        for sample in self.samples {
            polarSamples.append((timeStamp: sample.timeStamp, voltage: sample.microVolts ))
        }
        return PolarEcgData(polarSamples)
    }
}

extension PpgData {
    func mapToPolarData() -> PolarPpgData {
        var polarSamples: [(timeStamp:UInt64, channelSamples: [Int32], statusBits: [Int8]?) ] = []
        var dataType: PpgDataType! = .unknown

        for sample in self.samples {
            if (sample.frameType == PmdDataFrameType.type_0) {
                let ppgData = sample as! PpgDataFrameType0
                polarSamples.append((timeStamp: sample.timeStamp!, channelSamples: [ppgData.ppgDataSamples[0], ppgData.ppgDataSamples[1], ppgData.ppgDataSamples[2], ppgData.ambientSample ], statusBits: nil ))
                dataType = PpgDataType.ppg3_ambient1
            }  else if (sample.frameType == PmdDataFrameType.type_6) {
                let ppgData = sample as! PpgDataFrameType6
                polarSamples.append((timeStamp: sample.timeStamp!, channelSamples: [ppgData.sportId], statusBits: nil))
                dataType = PpgDataType.ppg1
            } else if (sample.frameType == PmdDataFrameType.type_7) {
                let ppgData = sample as! PpgDataFrameType7
                polarSamples.append((timeStamp: sample.timeStamp!, channelSamples: ppgData.ppgDataSamples, statusBits: nil))
                dataType = PpgDataType.ppg17
            } else if (sample.frameType == PmdDataFrameType.type_10) {
                let ppgData = sample as! PpgDataFrameType10
                polarSamples.append((timeStamp: sample.timeStamp!, channelSamples: ppgData.greenSamples + ppgData.redSamples + ppgData.irSamples, statusBits: ppgData.statusBits))
                dataType = PpgDataType.ppg21
            } else if (sample.frameType == PmdDataFrameType.type_9) {
                let ppgData = sample as! PpgDataFrameType9
                polarSamples.append((timeStamp: sample.timeStamp!, channelSamples: ppgData.ppgDataSamples, statusBits: nil))
                dataType = PpgDataType.ppg3
            } else if (sample.frameType == PmdDataFrameType.type_13) {
                let ppgData = sample as! PpgDataFrameType13
                polarSamples.append((timeStamp: sample.timeStamp!, channelSamples: [ppgData.ppgDataSamples[0], ppgData.ppgDataSamples[1]], statusBits: ppgData.statusBits ))
                dataType = PpgDataType.ppg2
            }
        }
        return PolarPpgData(type: dataType, samples: polarSamples)
    }
}

extension TemperatureData {
    func mapToPolarData() -> PolarTemperatureData {
        var polarSamples: [(timeStamp: UInt64, temperature: Float)] = []
        for sample in self.samples {
            polarSamples.append((timeStamp: sample.timeStamp, temperature: sample.temperature ))
        }
        return PolarTemperatureData(timeStamp: samples[0].timeStamp, samples: polarSamples)
    }
}

extension PressureData {
    func mapToPolarData() -> PolarPressureData {
        var polarSamples: [(timeStamp: UInt64, pressure: Float)] = []
        for sample in self.samples {
            polarSamples.append((timeStamp: sample.timeStamp, pressure: sample.pressure ))
        }
        return PolarPressureData(timeStamp: samples[0].timeStamp, samples: polarSamples)
    }
}

extension SkinTemperatureData {
    func mapToPolarData() -> PolarTemperatureData {
        var polarSamples: [(timeStamp: UInt64, temperature: Float)] = []
        for sample in self.samples {
            polarSamples.append((timeStamp: sample.timeStamp, temperature: sample.skinTemperature ))
        }
        return PolarTemperatureData(timeStamp: samples[0].timeStamp, samples: polarSamples)
    }
}

extension Date {
    
    var onlyDate: Date? {
        get {
            let calender = Calendar.current
            var dateComponents = calender.dateComponents([.year, .month, .day], from: self)
            dateComponents.timeZone = NSTimeZone.system
            return calender.date(from: dateComponents)
        }
    }
}


// This extension keeps the wrong TimeZone information (UTC) in the localDate object although the date and time are returned for the CURRENT time zone.
extension Date {
    func localDate() throws -> Date {
        let nowUTC = Date()
        let timeZoneOffset = Double(TimeZone.current.secondsFromGMT(for: nowUTC))
        guard let localDate = Calendar.current.date(byAdding: .second, value: Int(timeZoneOffset), to: self) else {
            throw PolarErrors.invalidArgument(description: "Null date value found.")
        }
        return localDate
    }
}

extension String {
    func findIndices(lookable: Character) -> [String.Index] {
        var indices: [String.Index] = []
        var index = 0
        for letter in self {
            if letter == lookable {
                indices.append(String.Index(encodedOffset: index))
            }
            index += 1
        }
        return indices
    }
}



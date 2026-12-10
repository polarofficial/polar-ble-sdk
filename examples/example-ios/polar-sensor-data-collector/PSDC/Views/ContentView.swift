/// Copyright © 2021 Polar Electro Oy. All rights reserved.

import SwiftUI
import PolarBleSdk

enum SelectedAction: String, CaseIterable {
    case online = "Online"
    case offline = "Offline"
    case h10Exercise = "H10 Exercise"
    case exerciseV2 = "Exercise"
    case settings = "Settings"
    case logging = "Logging"
    case activityRecordingView = "Load"
}

struct ContentView: View {
    @EnvironmentObject private var appState: AppState
    @State private var isSearchingDevices = false
    @State private var connectedDevicesText = ""
    @State private var showHrBroadcastView = false
    @State private var showAppSettings = false

    @EnvironmentObject private var bleSdkManager: PolarBleSdkManager
    @EnvironmentObject private var bleDeviceManager: PolarBleDeviceManager
    @State private var appHeader: String = NSLocalizedString("APP_NAME", comment: "")
    @State private var localModifications: String = ""
    @State private var presenting: Bool = false
    @State private var isDismissingAlert = false
    @State private var presentedMessageText: String = ""
    @State private var shownMessageIds: Set<UUID> = []
    @State private var presentedStopManager: PolarBleSdkManager?
    @State private var presentedStopMessageId: UUID?

    @State private var isShareSheetPresented = false
    @State private var appLogFileURL: URL?
    @State private var showBuildInfoActions = false

    var body: some View {
        
        Spacer()
        VStack {
            Text(appHeader)
                .multilineTextAlignment(.center)
                .bold()
                .onTapGesture {
                    toggleBuildInformation()
                }
            Text(localModifications)
                .multilineTextAlignment(.center)
                .font(.footnote)
                .foregroundColor(.secondary)
                .onTapGesture {
                    toggleBuildInformation()
                }
            if showBuildInfoActions {
                Button("Export PSDC app logs") {
                    if appLogFileURL == nil {
                        appLogFileURL = AppLogger.ensureLogFile()
                    }
                    isShareSheetPresented = true
                }
                .buttonStyle(SecondaryButtonStyle(buttonState: .released))
                .padding(.top, 4)
                .sheet(isPresented: $isShareSheetPresented) {
                    if let url = appLogFileURL {
                        ExportLogsView(text: "Export PSDC app logs", fileURL: url)
                    } else {
                        Text("No Application logs available.")
                            .padding()
                    }
                }
                Spacer()
            }
            Button("appSettings.title") {
                showAppSettings = true
            }
            .accessibilityIdentifier("psdc.appSettings.open")
            .sheet(isPresented: $showAppSettings) {
                AppSettingsView(activeAutomaticHr: appState.activeAutomaticHr)
            }
            VStack(spacing: 10) {
                if !bleSdkManager.isBluetoothOn {
                    Text("Bluetooth OFF")
                        .bold()
                        .foregroundColor(.red)
                }

                Group {
                    switch bleSdkManager.deviceConnectionState {
                    case .noDevice:
                        Button("No device connected"){}.disabled(true)
                    case .disconnected:
                        Button("No device connected"){}.disabled(true)
                    case .connecting(let device):
                        Button("Connecting \(device.deviceId)", action: {
                            bleSdkManager.updateSelectedDevice(device: device)
                        }).buttonStyle(PrimaryButtonStyle(buttonState: getConnectButtonState()))
                        .disabled(true)
                    case .connected(let device):
                        Button("Disconnect \(device.deviceId)", action: {
                            self.disconnect(device: device, deviceManager: bleDeviceManager)
                        }).buttonStyle(PrimaryButtonStyle(buttonState: getConnectButtonState()))
                        if bleDeviceManager.connectedDevices().count > 1 {
                            Button("Disconnect all", action: {
                                bleDeviceManager.disconnectAll()
                                // Reset AppState to a fresh manager after disconnecting all devices
                                appState.switchTo(bleDeviceManager.makeSdkManager())
                            }).buttonStyle(PrimaryButtonStyle(buttonState: getConnectButtonState()))
                        }
                    }
                    VStack {
                        Button("Select device", action: { self.isSearchingDevices = true})
                            .buttonStyle(PrimaryButtonStyle(buttonState: getSearchButtonState()))
                    }
                    
                }.disabled(!bleSdkManager.isBluetoothOn)
                    .sheet(
                        isPresented: $isSearchingDevices,
                        onDismiss: {
                            bleDeviceManager.stopDevicesSearch()
                        }
                    ) {
                        VStack {
                            DeviceSearchView(isPresented: $isSearchingDevices)
                                .environmentObject(bleDeviceManager)
                                .environmentObject(appState)
#if targetEnvironment(macCatalyst)
                            Button("Close", action: {
                                isSearchingDevices = false
                            })
                            .padding(.bottom)
                            .padding(.top)
#endif
                        }
                    }
                    .onTapGesture {
                        self.isSearchingDevices = !(self.isSearchingDevices)
                    }

                if !bleSdkManager.deviceConnectionState.isConnected {
                    Button("Listen HR Broadcasts", action: {
                        self.showHrBroadcastView = true
                    })
                    .buttonStyle(PrimaryButtonStyle(buttonState: getSearchButtonState()))
                    .disabled(!bleSdkManager.isBluetoothOn)
                    .sheet(isPresented: $showHrBroadcastView) {
                        HrBroadcastView()
                            .environmentObject(bleSdkManager)
                    }
                    Button("Auto Connect", action: {
                        bleSdkManager.autoConnect()
                    })
                    .buttonStyle(PrimaryButtonStyle(buttonState: getSearchButtonState()))
                    .disabled(!bleSdkManager.isBluetoothOn)
                }
                
                Text("\(bleSdkManager.connectedDevicesText)")
                
                ForEach(bleSdkManager.switchableDevices, id: \.deviceId) { connectedDevice in
                    Button(connectedDevice.name, action: {
                        bleSdkManager.connectToDevice(withId: connectedDevice.deviceId)
                    })
                }
                
                Picker("Choose operation", selection: $bleSdkManager.selectedTab) {
                    ForEach(SelectedAction.allCases, id: \.self) { action in
                        if shouldShowTab(action) {
                            Text(action.rawValue)
                        }
                    }
                }.pickerStyle(SegmentedPickerStyle())
                    .padding(.horizontal)
                
                switch bleSdkManager.deviceConnectionState {
                case .noDevice, .disconnected:
                    Spacer()
                case .connecting:
                   ProgressView()
                case .connected:
                    OperationModesTabView(chosenActionView: bleSdkManager.selectedTab)
                        .environmentObject(bleSdkManager)
                    
                }
                
            }.frame(maxWidth: .infinity)
            Spacer()
        }
        .alert("", isPresented: $presenting, actions: {
            // do nothing
        }, message: {
            Text(presentedMessageText)
        })
        .onAppear { showNextMessage() }
        .onChange(of: appState.bleSdkManager.generalMessage?.id) { _ in
            showNextMessage()
        }
        .onChange(of: appState.bleSdkManager.deviceStoppedStreamMessage?.id) { _ in
            showNextMessage()
        }
        .onChange(of: presenting) { isPresented in
            guard !isPresented else { return }
            isDismissingAlert = true
            if let manager = presentedStopManager, let id = presentedStopMessageId {
                manager.acknowledgeDeviceStoppedStreamMessage(id)
            }
            presentedStopManager = nil
            presentedStopMessageId = nil
            // Let SwiftUI finish dismissing the current alert before presenting another.
            DispatchQueue.main.async {
                isDismissingAlert = false
                showNextMessage()
            }
        }
    }

    private func showNextMessage() {
        guard !presenting, !isDismissingAlert else { return }
        let manager = appState.bleSdkManager
        if let message = manager.deviceStoppedStreamMessage {
            presentedStopManager = manager
            presentedStopMessageId = message.id
            presentedMessageText = message.text
            presenting = true
        } else if let message = manager.generalMessage, !shownMessageIds.contains(message.id) {
            // Avoid re-presenting a general message when switching back to a manager.
            shownMessageIds.insert(message.id)
            presentedMessageText = message.text
            presenting = true
        }
    }
    
    private func shouldShowTab(_ action: SelectedAction) -> Bool {
        let isConnected: Bool
        switch bleSdkManager.deviceConnectionState {
        case .connected:
            isConnected = true
        default:
            isConnected = false
        }

        switch action {

        case .settings:
            return isConnected && bleSdkManager.fileTransferFeature.isSupported
            
        case .online:
            return isConnected && bleSdkManager.onlineStreamingFeature.isSupported

        case .offline:
            return isConnected && bleSdkManager.offlineRecordingFeature.isSupported

        case .logging, .activityRecordingView:
            return isConnected && bleSdkManager.activityDataFeature.isSupported

        case .h10Exercise:
            return isConnected && isH10Device()
        case .exerciseV2:
            return isConnected && bleSdkManager.offlineExerciseV2Supported
        }
    }
    
    private func isH10Device() -> Bool {
        guard case .connected(let device) = bleSdkManager.deviceConnectionState else {
            return false
        }
        return device.name.contains("H10")
    }
    
    func toggleBuildInformation() {
        appLogFileURL = AppLogger.ensureLogFile()
        if appHeader == NSLocalizedString("APP_NAME", comment: "") {
            
            appHeader = NSLocalizedString("APP_NAME", comment: "") + "\n" + getBuildInfo()
            showBuildInfoActions = true
            
            let appLocalModifications =
                Bundle.main.object(forInfoDictionaryKey: "GIT_APP_LOCALLY_MODIFIED") as? String ?? ""
            let sdkLocalModifications =
                Bundle.main.object(forInfoDictionaryKey: "GIT_SDK_LOCALLY_MODIFIED") as? String ?? ""
            localModifications = ""
            
            if appLocalModifications != "" {
                localModifications += "\nApp locally modified:\n\(appLocalModifications)\n"
            }
            if sdkLocalModifications != "" {
                localModifications += "\nSDK locally modified:\n\(sdkLocalModifications)\n"
            }
            
        } else {
            appHeader = NSLocalizedString("APP_NAME", comment: "")
            localModifications = ""
            showBuildInfoActions = false
        }
    }
    
    func getBuildInfo() -> String {
        
        let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? ""
        let build = Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? ""
        
        let appCommit = Bundle.main.object(forInfoDictionaryKey: "APP_GIT_COMMIT") as? String ?? ""
        let appBranch = Bundle.main.object(forInfoDictionaryKey: "APP_GIT_BRANCH") as? String ?? ""
        
        let sdkCommit = Bundle.main.object(forInfoDictionaryKey: "SDK_GIT_COMMIT") as? String ?? ""
        let sdkBranch = Bundle.main.object(forInfoDictionaryKey: "SDK_GIT_BRANCH") as? String ?? ""
        
        return "Version: \(String(describing: version)) Build:\(String(describing: build)) \napp commit: \(appCommit)@\(appBranch) \nsdk commit: \(sdkCommit)@\(sdkBranch)"
    }
    
    func getConnectButtonState() -> ButtonState {
        if bleSdkManager.isBluetoothOn {
            switch bleSdkManager.deviceConnectionState {
            case .noDevice(_):
                return ButtonState.disabled
            case .disconnected:
                return ButtonState.released
            case .connecting(_):
                return ButtonState.disabled
            case .connected(_):
                return ButtonState.pressedDown
            }
        }
        return ButtonState.disabled
    }
    
    func getSearchButtonState() -> ButtonState {
        if bleSdkManager.isBluetoothOn {
            switch (bleSdkManager.deviceSearch.isSearching) {
            case .inProgress:
                return ButtonState.pressedDown
            case .notStarted, .success:
                return ButtonState.released
            case .failed(error: _):
                return ButtonState.released
            }
        }
        return ButtonState.disabled
    }
    
    func disconnect(device: PolarDeviceInfo, deviceManager: PolarBleDeviceManager) {
        if let (nextDevice, nextSdkManager) = deviceManager.disconnect(device) {
            nextSdkManager.connectToDevice(withId: nextDevice.deviceId)
            appState.switchTo(nextSdkManager)
        } else {
            appState.switchTo(deviceManager.makeSdkManager())
        }
    }
}

private struct AppSettingsView: View {
    @Environment(\.dismiss) private var dismiss
    @AppStorage(AppState.automaticHrKey) private var automaticHr = true
    let activeAutomaticHr: Bool

    var body: some View {
        NavigationView {
            Form {
                Section(header: Text("appSettings.heartRate")) {
                    Toggle("appSettings.automaticHr", isOn: $automaticHr)
                        .accessibilityIdentifier("psdc.appSettings.automaticHr")
                    Text("appSettings.automaticHr.help")
                        .font(.footnote)
                    if automaticHr != activeAutomaticHr {
                        Text(LocalizedStringKey(activeAutomaticHr ? "appSettings.restart.activeOn" : "appSettings.restart.activeOff"))
                            .accessibilityIdentifier("psdc.appSettings.restartRequired")
                    }
                }
            }
            .navigationTitle("appSettings.title")
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("appSettings.done") { dismiss() }
                        .accessibilityIdentifier("psdc.appSettings.done")
                }
            }
        }
    }
}

struct OperationModesTabView: View {
    @EnvironmentObject private var bleSdkManager: PolarBleSdkManager
    @Environment(\.scenePhase) private var scenePhase
    @State private var displayedHrChargingWarning: Message?
    var chosenActionView: SelectedAction
    
    var body: some View {
        ScrollView {
            switch chosenActionView {
            case .online:
                OnlineStreamsView()
                    .environmentObject(bleSdkManager)
            case .offline:
                OfflineRecordingView()
                    .environmentObject(bleSdkManager)
            case .h10Exercise:
                H10ExerciseView()
                    .environmentObject(bleSdkManager)
            case .settings:
                DeviceSettingsView()
                    .environmentObject(bleSdkManager)
            case .logging:
                LoggingSettingsView()
                    .environmentObject(bleSdkManager)
            case .activityRecordingView:
                ActivityRecordingView()
                    .environmentObject(bleSdkManager)
            case .exerciseV2:
                OfflineExerciseV2View()
                    .id(bleSdkManager.deviceConnectionState.get().deviceId)
                    .environmentObject(bleSdkManager)
            }
        }
        .overlay(alignment: .bottom) {
            if let warning = displayedHrChargingWarning {
                Text(warning.text)
                    .font(.subheadline)
                    .foregroundColor(.white)
                    .padding(12)
                    .background(Color.black.opacity(0.85))
                    .cornerRadius(8)
                    .padding()
                    .accessibilityIdentifier("hrChargerWarning")
            }
        }
        .onAppear { showPendingHrChargingWarning() }
        .onDisappear { displayedHrChargingWarning = nil }
        .onChange(of: scenePhase) { phase in
            if phase == .active { showPendingHrChargingWarning() }
        }
        .onChange(of: chosenActionView) { _ in
            displayedHrChargingWarning = nil
            showPendingHrChargingWarning()
        }
        .onChange(of: bleSdkManager.hrChargingWarning?.id) { _ in
            showPendingHrChargingWarning()
        }
        .onChange(of: bleSdkManager.deviceId) { _ in
            displayedHrChargingWarning = nil
            showPendingHrChargingWarning()
        }
        .onChange(of: bleSdkManager.generalMessage?.id) { _ in
            // A confirmed device stop or other alert takes precedence.
            displayedHrChargingWarning = nil
        }
    }

    private func showPendingHrChargingWarning() {
        guard scenePhase == .active, chosenActionView == .online,
              let warning = bleSdkManager.hrChargingWarning else { return }
        displayedHrChargingWarning = warning
        bleSdkManager.acknowledgeHrChargingWarning(warning.id)
        DispatchQueue.main.asyncAfter(deadline: .now() + 4) {
            if displayedHrChargingWarning?.id == warning.id {
                displayedHrChargingWarning = nil
            }
        }
    }
}

struct ContentView_Previews: PreviewProvider {
    
    private static let offlineRecordingEntries = OfflineRecordingEntries(
        isFetching: false,
        entries: [
            PolarOfflineRecordingEntry(path: "/test/url", size: 500, date:Date(), type: .gyro),
            PolarOfflineRecordingEntry(path: "/test/url", size: 500, date:Date(), type: .acc),
            PolarOfflineRecordingEntry(path: "/test/url", size: 500, date:Date(), type: .magnetometer),
            PolarOfflineRecordingEntry(path: "/test/url", size: 500, date:Date(), type: .temperature)
        ]
    )
    
    private static let offlineRecordingFeature = OfflineRecordingFeature(
        isSupported: true,
        availableOfflineDataTypes: [PolarDeviceDataType.hr: true, PolarDeviceDataType.acc: false, PolarDeviceDataType.ppi: true, PolarDeviceDataType.gyro: false, PolarDeviceDataType.magnetometer: true, PolarDeviceDataType.ecg: false, PolarDeviceDataType.temperature: false, PolarDeviceDataType.skinTemperature: false],
        isRecording: [PolarDeviceDataType.hr: true, PolarDeviceDataType.acc: false, PolarDeviceDataType.ppi: true, PolarDeviceDataType.gyro: false, PolarDeviceDataType.magnetometer: true, PolarDeviceDataType.ecg: true, PolarDeviceDataType.temperature: false, PolarDeviceDataType.skinTemperature: false]
    )
    
    @State static var polarBleSdkManager: PolarBleSdkManager = {
        let polarBleSdkManager = PolarBleSdkManager()
        
        polarBleSdkManager.offlineRecordingFeature = offlineRecordingFeature
        polarBleSdkManager.offlineRecordingEntries = offlineRecordingEntries
        return polarBleSdkManager
    }()
    
    private static let polarBlebleDeviceManager: PolarBleDeviceManager = {
        let polarBlebleDeviceManager = PolarBleDeviceManager()
        return polarBlebleDeviceManager
    }()
    
    private static let appState: AppState = {
        let appState = AppState()
        appState.bleSdkManager = polarBleSdkManager
        appState.bleDeviceManager = polarBlebleDeviceManager

        return appState
    }()

    static var previews: some View {
        let appState = appState
        ForEach(["iPhone 8", "iPAD Pro (12.9-inch)"], id: \.self) { deviceName in
            ContentView()
                .id(nullPolarDeviceInfo.deviceId)
                .previewDevice(PreviewDevice(rawValue: deviceName))
                .previewDisplayName(deviceName)
                .environmentObject(appState)
            
        }
    }
}

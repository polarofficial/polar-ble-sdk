///  Copyright © 2026 Polar Electro Oy. All rights reserved.

import Foundation
import Combine

/// Remembers per device identifier the session in which the device was found to support ALARM.API.
/// The sessions are held weakly, so that the cache does not keep a disconnected session alive.
final class PolarAlarmSupportCache {
    private final class WeakSession {
        weak var session: BleDeviceSession?
        init(_ session: BleDeviceSession) { self.session = session }
    }

    private let lock = NSLock()
    private var sessions = [String: WeakSession]()

    func isChecked(_ identifier: String, session: BleDeviceSession) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return sessions[identifier]?.session === session
    }

    func markChecked(_ identifier: String, session: BleDeviceSession) {
        lock.lock()
        defer { lock.unlock() }
        sessions[identifier] = WeakSession(session)
    }
}

/// Counts per device identifier the observers that have subscribed to the alarms-changed event.
final class PolarAlarmObserverTracker {
    private let lock = NSLock()
    private var counts = [String: Int]()

    func add(_ identifier: String) {
        lock.lock()
        defer { lock.unlock() }
        counts[identifier, default: 0] += 1
    }

    func remove(_ identifier: String) {
        lock.lock()
        defer { lock.unlock() }
        counts[identifier] = max((counts[identifier] ?? 0) - 1, 0)
    }

    func hasObservers(_ identifier: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return (counts[identifier] ?? 0) > 0
    }
}

/// Implementation of PolarAlarmApi
/// Depends on PolarRestServiceApi

extension PolarBleApiImpl: PolarAlarmApi {

    private static let alarmServiceName = "ALARM.API"
    private static let invalidParameterErrorCode = 102

    func getAlarms(identifier: String, timeoutMs: UInt64) async throws -> [PolarAlarm] {
        logApiCall("getAlarms", ("identifier", identifier), ("timeoutMs", timeoutMs))
        return try await withThrowingTaskGroup(of: [PolarAlarm].self) { group in
            group.addTask {
                for try await alarms in self.observeAlarms(identifier: identifier) {
                    return alarms
                }
                throw PolarErrors.deviceNotConnected
            }
            group.addTask {
                try await Task.sleep(nanoseconds: timeoutMs * 1_000_000)
                throw PolarErrors.timeout(description: "getAlarms timed out after \(timeoutMs) ms for device \(identifier).")
            }
            let result = try await group.next()!
            group.cancelAll()
            return result
        }
    }

    func observeAlarms(identifier: String) -> AsyncThrowingStream<[PolarAlarm], Error> {
        logApiCall("observeAlarms", ("identifier", identifier))
        return AsyncThrowingStream { continuation in
            let task = Task {
                var subscribed = false
                var connectionLost = false
                do {
                    let session = try self.serviceClientUtils.sessionFtpClientReady(identifier)
                    try await self.requireAlarmApi(identifier, session)

                    // The event stream is created before the subscribe, because the shared PS-FTP
                    // broadcast loop drops events that arrive with no subscriber. All callers use the
                    // same subscribe request, because the device keeps only one subscription for the event.
                    let events = self.receiveRestApiEvents(identifier: identifier) as AsyncThrowingStream<[PolarAlarmUtils.AlarmsChangedEvent], Error>
                    // The disconnect monitor is subscribed before the subscribe request, because the
                    // session state subject does not replay a disconnect that happens during the request.
                    let disconnects = self.sessionDisconnects(session)
                    await self.unsubscribeAlarms(identifier)
                    // Marked before the request. A cancel or an error during the request can leave
                    // the device subscribed, so the cleanup below must unsubscribe in that case too.
                    subscribed = true
                    self.alarmObservers.add(identifier)
                    try await self.putNotification(identifier: identifier, notification: "{}", path: PolarAlarmUtils.subscribePath)

                    try await withThrowingTaskGroup(of: Void.self) { group in
                        group.addTask { try await self.failOnDisconnect(disconnects) }
                        group.addTask {
                            // The same list again is possible when another call subscribes with resend.
                            var latest: [PolarAlarm]?
                            for try await items in events {
                                guard let alarms = items.last?.alarms, alarms != latest else { continue }
                                latest = alarms
                                continuation.yield(alarms)
                            }
                        }
                        try await group.next()
                        group.cancelAll()
                    }
                    continuation.finish()
                } catch {
                    if case PolarErrors.deviceNotConnected = error { connectionLost = true }
                    continuation.finish(throwing: error)
                }
                if subscribed {
                    self.alarmObservers.remove(identifier)
                    if !connectionLost {
                        // The unsubscribe must not run in the cancelled observer task.
                        Task { await self.unsubscribeWhenNoObservers(identifier) }
                    }
                }
            }
            continuation.onTermination = { _ in task.cancel() }
        }
    }

    func addAlarm(identifier: String, alarm: PolarAlarmConfig) async throws {
        logApiCall("addAlarm", ("identifier", identifier))
        let guardToken = try apiCallGuard.acquire("addAlarm", identifier)
        defer { apiCallGuard.release(guardToken) }
        try await postAlarmRequest(identifier: identifier, path: try PolarAlarmUtils.addAlarmPath(alarm))
    }

    func editAlarm(identifier: String, id: Int, alarm: PolarAlarmConfig) async throws {
        logApiCall("editAlarm", ("identifier", identifier), ("id", id))
        let guardToken = try apiCallGuard.acquire("editAlarm", identifier)
        defer { apiCallGuard.release(guardToken) }
        try await postAlarmRequest(identifier: identifier, path: try PolarAlarmUtils.editAlarmPath(id: id, alarm: alarm))
    }

    func removeAlarm(identifier: String, id: Int) async throws {
        logApiCall("removeAlarm", ("identifier", identifier), ("id", id))
        let guardToken = try apiCallGuard.acquire("removeAlarm", identifier)
        defer { apiCallGuard.release(guardToken) }
        try await postAlarmRequest(identifier: identifier, path: try PolarAlarmUtils.removeAlarmPath(id: id))
    }

    private func postAlarmRequest(identifier: String, path: String) async throws {
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        try await requireAlarmApi(identifier, session)
        do {
            try await putNotification(identifier: identifier, notification: "{}", path: path)
        } catch BlePsFtpException.responseError(let errorCode) where errorCode == Self.invalidParameterErrorCode {
            throw PolarErrors.invalidArgument(description: "Device rejected the alarm request")
        }
    }

    private func unsubscribeWhenNoObservers(_ identifier: String) async {
        guard !alarmObservers.hasObservers(identifier) else { return }
        await unsubscribeAlarms(identifier)
    }

    // Some devices send no current alarms on subscribe when they have none, unless they have been
    // unsubscribed first. A device that rejects the unsubscribe is still subscribed to normally.
    private func unsubscribeAlarms(_ identifier: String) async {
        do {
            try await putNotification(identifier: identifier, notification: "{}", path: PolarAlarmUtils.unsubscribePath)
        } catch BlePsFtpException.responseError(let errorCode) {
            BleLogger.error("Alarm unsubscribe rejected: \(errorCode)")
        } catch {
            BleLogger.error("Alarm unsubscribe failed: \(error)")
        }
    }

    // The notification stream of a disconnected client does not necessarily end, so the end of the
    // connection is detected from the session state. The subscription is made when this is called.
    private func sessionDisconnects(_ session: BleDeviceSession) -> AsyncStream<Void> {
        AsyncStream { continuation in
            let cancellable = self.deviceSessionStateChanges.sink(
                receiveCompletion: { _ in continuation.finish() },
                receiveValue: { change in
                    if change.session === session && change.state != .sessionOpen {
                        continuation.yield(())
                        continuation.finish()
                    }
                }
            )
            continuation.onTermination = { _ in cancellable.cancel() }
        }
    }

    func failOnDisconnect(_ disconnects: AsyncStream<Void>) async throws {
        for await _ in disconnects { throw PolarErrors.deviceNotConnected }
        try Task.checkCancellation()
        throw PolarErrors.deviceNotConnected
    }

    // Support is checked once per session. A new session is checked again, because the device
    // may have been updated or replaced after reconnecting.
    private func requireAlarmApi(_ identifier: String, _ session: BleDeviceSession) async throws {
        if alarmSupportCache.isChecked(identifier, session: session) { return }
        let services = try await listRestApiServices(identifier: identifier)
        guard services.servicePaths.contains(where: { $0.split(separator: "/").last.map(String.init) == Self.alarmServiceName }) else {
            throw PolarErrors.operationNotSupported
        }
        alarmSupportCache.markChecked(identifier, session: session)
    }
}

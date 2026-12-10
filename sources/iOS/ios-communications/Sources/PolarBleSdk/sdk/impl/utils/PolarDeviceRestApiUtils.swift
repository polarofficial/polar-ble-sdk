///  Copyright © 2025 Polar. All rights reserved.

import Foundation
import Combine

extension BlePsFtpClient {

    /// - Parameter strictDecompression: if true, the stream ends with an error when an event is not
    ///   decompressible and is not valid JSON. If false, the original bytes pass through.
    func receiveRestApiEventData(identifier: String, strictDecompression: Bool = false) -> AsyncThrowingStream<[Data], Error> {
        // Register the notification listener synchronously at creation time so callers can
        // guarantee the subscriber exists before sending a subscribe command.
        let notifications = self.waitNotification()
        return AsyncThrowingStream { continuation in
            let task = Task {
                do {
                    for try await notification in notifications {
                        guard notification.id == Protocol_PbPFtpDevToHostNotification.restApiEvent.rawValue else { continue }
                        guard let params = try? Protocol_PbPftpDHRestApiEvent(serializedBytes: notification.parameters as Data) else { continue }
                        let events: [Data]
                        if params.hasUncompressed && params.uncompressed {
                            events = params.event
                        } else {
                            events = try params.event.compactMap { data in
                                guard let uncompressedData = data.inflated() else {
                                    BleLogger.trace_hex("Failed to decompress API event parameters, data: ", data: data)
                                    if strictDecompression && (try? JSONSerialization.jsonObject(with: data, options: [.fragmentsAllowed])) == nil {
                                        throw PolarErrors.messageDecodeFailed
                                    }
                                    return data
                                }
                                return uncompressedData
                            }
                        }
                        continuation.yield(events)
                    }
                    continuation.finish()
                } catch {
                    continuation.finish(throwing: error)
                }
            }
            // Propagate stream termination (consumer gone / Task cancelled) to the inner
            // Task so it stops consuming waitNotification() and the serial
            // waitNotificationOperationQueue is freed for the next caller.
            continuation.onTermination = { _ in task.cancel() }
        }
    }

    func receiveRestApiEvents<T: Decodable>(identifier: String) -> AsyncThrowingStream<[T], Error> {
        // Create the data stream synchronously so the underlying waitNotification()
        // subscriber is registered as soon as this stream is created.
        let dataStream = self.receiveRestApiEventData(identifier: identifier)
        return AsyncThrowingStream { continuation in
            let task = Task {
                do {
                    for try await eventDataList in dataStream {
                        let decoded = eventDataList.compactMap { data -> T? in
                            BleLogger.trace("Received REST API event, JSON: \(String(data: data, encoding: .utf8) ?? "<binary>")")
                            return try? JSONDecoder().decode(T.self, from: data)
                        }
                        continuation.yield(decoded)
                    }
                    continuation.finish()
                } catch {
                    continuation.finish(throwing: error)
                }
            }
            // Same cancellation propagation as receiveRestApiEventData.
            continuation.onTermination = { _ in task.cancel() }
        }
    }
}

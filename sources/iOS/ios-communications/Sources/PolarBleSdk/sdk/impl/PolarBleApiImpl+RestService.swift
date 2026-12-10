/// Copyright © 2025 Polar Electro Oy. All rights reserved.

import Foundation
import CoreBluetooth

/// Lists REST API services and corresponding paths
///
public struct PolarDeviceRestApiServices: Decodable {
    
    /// Maps available REST API service names to corresponding paths
    public let pathsForServices: [String: String]?
    enum CodingKeys: String, CodingKey {
        case pathsForServices = "services"
    }
    
    /// Lists REST API service names
    public var serviceNames: [String] {
        Array((pathsForServices ?? [:]).keys)
    }
    
    /// Lists REST API service paths
    public var servicePaths: [String] {
        Array((pathsForServices ?? [:]).values)
    }
}

/// Describes specific service API per SAGRFC95
///
public struct PolarDeviceRestApiServiceDescription: Decodable {

    private let dictionary: [String: Decodable]?
    
    struct CodingKeys: CodingKey {
        var intValue: Int? = nil
        init?(intValue: Int) {
            self.intValue = intValue
        }
        var stringValue: String = ""
        init?(stringValue: String) {
            self.stringValue = stringValue
        }
    }
    
    // By conforming to Decodable, this struct can be parsed with JSONDecoder the usual way
    
    public init(from decoder: any Decoder) throws {
        let keyedDecodingContainer:KeyedDecodingContainer = try decoder.container(keyedBy: CodingKeys.self)
        var dictionary = Dictionary<String, Decodable>()
        for key in keyedDecodingContainer.allKeys {
            switch key.stringValue {
            case "events":
                if let events = try? keyedDecodingContainer.decode([String].self, forKey: key) {
                    dictionary["events"] = events
                }
            case "endpoints":
                if let endpoints = try? keyedDecodingContainer.decode([String].self, forKey: key) {
                    dictionary["endpoints"] = endpoints
                }
                
            case "cmd":
                if let actions = try? keyedDecodingContainer.decode([String:String].self, forKey: key) {
                    dictionary["cmd"] = actions
                }
            default:
                // rest are event descriptions, with details and/or triggers
                if let eventDescription = try? keyedDecodingContainer.decode([String:[String]].self, forKey: key) {
                    dictionary[key.stringValue] = eventDescription
                }
            }
        }
        self.dictionary = dictionary
    }
    
    /// Events that can be acted upon using actions. Actions are returned in `actions` and `actionNames` properties.
    var events: [String] {
        return dictionary?["events"] as? [String] ?? []
    }
    
    /// Endpoints that can be applied in **endpoint=** parameter in paths from `actions` and `actionPaths`
    var endpoints: [String] {
        return dictionary?["endpoints"] as? [String] ?? []
    }
    
    /// Actions/commands that can be sent, using put operation of corresponding path string
    ///
    /// Path strings can contain following placeholders:
    /// **event=**: event name may follow equal to sign in path. Event names are listed using `events` property. If given, the action targets the event.
    /// **resend=**: true or false may follow equal sign in path. true means client would like to receive old events passed since last drop of connection
    /// **details=[]**: list of detail names may follow equal sign in path, specifying event detailed data. Details are listed using `eventDetails`.
    /// **triggers=[]**: list of triggers may follow equal sign in path, specifying triggering related to action. Triggers are listed using `eventTriggers`.
    /// **endpoint=**: endpoint, listed by `endpoints`, that is related to the action. This can be used in post action paths.
    var actions: [String: String] {
        return dictionary?["cmd"] as? [String: String] ?? [:]
    }
    
    /// Just the action names from `actions` property
    var actionNames: [String] {
        return Array(actions.keys)
    }
    
    /// Just the action paths from `actions` property
    var actionPaths: [String] {
        return Array(actions.values)
    }
    
    /// Lists event details that may be requested as returned event parameter values using action
    /// path containing **details=[]** parameter placeholder
    /// - parameters:
    ///      - eventName: the REST API event to get details for
    /// - returns: detail names
    func eventDetails(for eventName: String) -> [String] {
        return (dictionary?[eventName] as? [String: [String]])?["details"] ?? []
    }
    
    /// Lists triggers that may be used as trigger parameter list values when action path contains
    /// **triggers=[]** parameter placheholder
    /// - parameters:
    ///      - eventName: the REST API event to get triggers for
    /// - returns: triggers for the events
    func eventTriggers(for eventName: String) -> [String] {
        return  (dictionary?[eventName] as? [String: [String]])?["triggers"] ?? []
    }
}

/// Methods related to working with services conforming to SAGRFC95 Service discovery over PFTP
public protocol PolarRestServiceApi {
    func listRestApiServices(identifier: String) async throws -> PolarDeviceRestApiServices
    func getRestApiDescription(identifier: String, path: String) async throws -> PolarDeviceRestApiServiceDescription
    func putNotification(identifier: String, notification: String, path: String) async throws
    func receiveRestApiEvents<T: Decodable>(identifier: String) -> AsyncThrowingStream<[T], Error>

    /// Streams the raw JSON data of the device REST API events, without any decoding.
    ///
    /// Requires feature `PolarBleSdkFeature.feature_polar_file_transfer`.
    /// The SDK registers the notification subscriber when it creates the stream.
    /// This happens before the app sends the subscribe command with `putNotification`.
    /// Each element is one batch of events. Each `Data` is the JSON that the device sends, unchanged.
    ///
    /// - Parameter identifier: Polar device ID or BT address
    /// If an event is compressed and the SDK cannot decompress it, the stream ends with `PolarErrors.messageDecodeFailed`.
    ///
    /// - Returns: stream of event batches. The stream ends with an error if the operation fails.
    /// A conforming type that does not implement this method uses a default that ends with `PolarErrors.operationNotSupported`.
    func receiveRestApiEventData(identifier: String) -> AsyncThrowingStream<[Data], Error>

    /// Streams the device REST API events. The SDK gives the JSON text of each event to `mapper`.
    ///
    /// Requires feature `PolarBleSdkFeature.feature_polar_file_transfer`.
    /// The SDK registers the notification subscriber when it creates the stream.
    /// This happens before the app sends the subscribe command with `putNotification`.
    /// The text is the JSON that the device sends, unchanged. Use `String` as `T` to keep the text.
    /// The stream ends with an error if `mapper` throws, or if an event is not valid UTF-8.
    ///
    /// - Parameters:
    ///   - identifier: Polar device ID or BT address
    ///   - mapper: closure that converts the JSON text of one event to `T`
    /// - Returns: stream of mapped event batches
    func receiveRestApiEvents<T>(identifier: String, mapper: @escaping (String) throws -> T) -> AsyncThrowingStream<[T], Error>
}

/// Default implementations keep existing conformers of `PolarRestServiceApi` source compatible.
public extension PolarRestServiceApi {
    func receiveRestApiEventData(identifier: String) -> AsyncThrowingStream<[Data], Error> {
        return AsyncThrowingStream { $0.finish(throwing: PolarErrors.operationNotSupported) }
    }

    func receiveRestApiEvents<T>(identifier: String, mapper: @escaping (String) throws -> T) -> AsyncThrowingStream<[T], Error> {
        return AsyncThrowingStream { $0.finish(throwing: PolarErrors.operationNotSupported) }
    }
}

extension PolarBleApiImpl: PolarRestServiceApi {

    func listRestApiServices(identifier: String) async throws -> PolarDeviceRestApiServices {
        logApiCall("listRestApiServices", ("identifier", identifier))
        return try await getJSONDecodableFromPath(identifier: identifier, path: "/REST/SERVICE.API")
    }

    func getRestApiDescription(identifier: String, path: String) async throws -> PolarDeviceRestApiServiceDescription {
        logApiCall("getRestApiDescription", ("identifier", identifier), ("path", path))
        return try await getJSONDecodableFromPath(identifier: identifier, path: path)
    }

    private func getJSONDecodableFromPath<T: Decodable>(identifier: String, path: String) async throws -> T {
        let data = try await getDataFromPath(identifier: identifier, path: path)
        return try JSONDecoder().decode(T.self, from: data)
    }

    private func getDataFromPath(identifier: String, path: String) async throws -> Data {
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else {
            throw PolarErrors.serviceNotFound
        }
        var operation = Protocol_PbPFtpOperation()
        operation.command = .get
        operation.path = path
        let requestData = try operation.serializedData()
        let responseData = try await client.request(requestData)
        return responseData as Data
    }

    func putNotification(identifier: String, notification: String, path: String) async throws {
        logApiCall("putNotification", ("identifier", identifier), ("path", path))
        try await pFtpPutOperation(identifier: identifier, path: path, data: notification.data(using: .utf8)!)
    }

    private func pFtpPutOperation(identifier: String, path: String, data: Data) async throws {
        try await pFtpWriteOperation(identifier: identifier, command: .put, path: path, data: data)
    }

    private func pFtpWriteOperation(identifier: String, command: Protocol_PbPFtpOperation.Command, path: String, data: Data) async throws {
        let session = try serviceClientUtils.sessionFtpClientReady(identifier)
        guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else {
            throw PolarErrors.serviceNotFound
        }
        var operation = Protocol_PbPFtpOperation()
        operation.command = command
        operation.path = path
        let proto = try operation.serializedData()
        let inputStream = InputStream(data: data)
        // Consume the write stream to completion (ignore progress values)
        for try await _ in client.write(proto as NSData, data: inputStream) {}
    }

    func receiveRestApiEvents<T: Decodable>(identifier: String) -> AsyncThrowingStream<[T], Error> {
        logApiCall("receiveRestApiEvents", ("identifier", identifier))
        // Resolve the client and create the upstream synchronously so the underlying
        // waitNotification() subscriber is registered as soon as this stream is created,
        // before any subscribe command is sent by the caller.
        let upstream: AsyncThrowingStream<[T], Error>
        do {
            let session = try self.serviceClientUtils.sessionFtpClientReady(identifier)
            guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else {
                return AsyncThrowingStream { $0.finish(throwing: PolarErrors.serviceNotFound) }
            }
            upstream = client.receiveRestApiEvents(identifier: identifier)
        } catch {
            return AsyncThrowingStream { $0.finish(throwing: error) }
        }
        return AsyncThrowingStream { continuation in
            let task = Task {
                do {
                    for try await items in upstream {
                        continuation.yield(items)
                    }
                    continuation.finish()
                } catch {
                    continuation.finish(throwing: error)
                }
            }
            continuation.onTermination = { _ in task.cancel() }
        }
    }

    func receiveRestApiEventData(identifier: String) -> AsyncThrowingStream<[Data], Error> {
        logApiCall("receiveRestApiEventData", ("identifier", identifier))
        return rawRestApiEventStream(identifier: identifier)
    }

    func receiveRestApiEvents<T>(identifier: String, mapper: @escaping (String) throws -> T) -> AsyncThrowingStream<[T], Error> {
        logApiCall("receiveRestApiEvents", ("identifier", identifier), ("mapper", true))
        let upstream = rawRestApiEventStream(identifier: identifier)
        return AsyncThrowingStream { continuation in
            let task = Task {
                do {
                    for try await batch in upstream {
                        let mapped = try batch.map { data -> T in
                            guard let json = String(data: data, encoding: .utf8) else {
                                throw PolarErrors.messageDecodeFailed
                            }
                            return try mapper(json)
                        }
                        continuation.yield(mapped)
                    }
                    continuation.finish()
                } catch {
                    continuation.finish(throwing: error)
                }
            }
            continuation.onTermination = { _ in task.cancel() }
        }
    }

    /// Creates the upstream synchronously so the waitNotification() subscriber is registered
    /// before the caller sends a subscribe command.
    private func rawRestApiEventStream(identifier: String) -> AsyncThrowingStream<[Data], Error> {
        do {
            let session = try self.serviceClientUtils.sessionFtpClientReady(identifier)
            guard let client = session.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else {
                return AsyncThrowingStream { $0.finish(throwing: PolarErrors.serviceNotFound) }
            }
            return client.receiveRestApiEventData(identifier: identifier, strictDecompression: true)
        } catch {
            return AsyncThrowingStream { $0.finish(throwing: error) }
        }
    }
}

//  Copyright © 2024 Polar. All rights reserved.

import Foundation

class FirmwareUpdateApi {

    enum Failure: LocalizedError {
        case responseParseError
        case requestFailed
        case invalidBaseURL
        case httpError(statusCode: Int)

        var errorDescription: String? {
            switch self {
            case .responseParseError: return "Failed to parse firmware update response"
            case .requestFailed:      return "Firmware update request failed"
            case .invalidBaseURL:     return "Firmware Update API base URL must be HTTPS without credentials, a query, or a fragment"
            case .httpError(let statusCode): return "Firmware update request failed (HTTP \(statusCode))"
            }
        }
    }

    private static let productionBaseURL = URL(string: "https://firmware-management.polar.com/")!
    let baseURL: URL
    private let session: URLSession

    static func validatedBaseURL(_ value: String) throws -> URL {
        guard var components = URLComponents(string: value),
              components.scheme?.lowercased() == "https",
              let host = components.host, !host.isEmpty,
              host.rangeOfCharacter(from: .whitespacesAndNewlines.union(.controlCharacters)) == nil,
              components.user == nil, components.password == nil,
              components.query == nil, components.fragment == nil,
              components.port.map({ (1...65535).contains($0) }) ?? true else {
            throw Failure.invalidBaseURL
        }
        components.scheme = "https"
        components.host = host.lowercased()
        if components.port == 443 { components.port = nil }
        if !components.percentEncodedPath.hasSuffix("/") { components.percentEncodedPath += "/" }
        guard let url = components.url else { throw Failure.invalidBaseURL }
        return url
    }

    /// - Parameter session: the `URLSession` used to perform network requests. Defaults to
    ///   `URLSession.shared`; tests can inject a session backed by a stub `URLProtocol`.
    init(baseURL: URL? = nil, session: URLSession = .shared) {
        self.baseURL = baseURL ?? Self.productionBaseURL
        self.session = session
    }

    func checkFirmwareUpdate(firmwareUpdateRequest: FirmwareUpdateRequest, completion: @escaping (Result<FirmwareUpdateResponse, Error>) -> Void) {
        var taskRequest = URLRequest(url: baseURL.appendingPathComponent("api/v1/firmware-update/check"))
        taskRequest.setValue("application/json", forHTTPHeaderField: "Accept")
        taskRequest.setValue("application/json", forHTTPHeaderField: "Content-Type")
        taskRequest.httpMethod = "POST"
        taskRequest.httpBody = try? JSONEncoder().encode(firmwareUpdateRequest)
        let request = taskRequest

        session.dataTask(with: request) { (data, response, error) in
            Task { @MainActor in
                BleLogger.trace("Request URL: \(String(describing: request.url))")
                BleLogger.trace("Request Method: \(request.httpMethod ?? "N/A")")
                BleLogger.trace("Request Headers: \(request.allHTTPHeaderFields ?? [:])")
                BleLogger.trace("Request Body: \(String(describing: firmwareUpdateRequest))")

                guard error == nil, let statusCode = (response as? HTTPURLResponse)?.statusCode else {
                    completion(.failure(error ?? Failure.requestFailed))
                    return
                }
                BleLogger.trace("Response Data: \(data.flatMap { String(data: $0, encoding: .utf8) } ?? "N/A")")
                switch statusCode {
                case 200:
                    guard let data = data,
                          let deviceResponse = try? JSONDecoder().decode(FirmwareUpdateDeviceResponse.self, from: data) else {
                        completion(.failure(Failure.responseParseError))
                        return
                    }
                    let mandatory = deviceResponse.hardwareVersions?.first { $0.hardwareCode == firmwareUpdateRequest.hardwareCode }?.mandatory
                    let fwResponse = FirmwareUpdateResponse(version: deviceResponse.version, fileUrl: deviceResponse.fileUrl, statusCode: statusCode, mandatory: mandatory)
                    completion(.success(fwResponse))
                case 204:
                    completion(.success(FirmwareUpdateResponse(version: nil, fileUrl: nil, statusCode: statusCode, mandatory: nil)))
                default:
                    BleLogger.error("Firmware update check failed with HTTP status \(statusCode)")
                    completion(.failure(Failure.httpError(statusCode: statusCode)))
                }
            }
        }.resume()
    }

    func checkFirmwareUpdateFromFirmwareUrl(_ url: URL, completion: @escaping (Result<FirmwareUpdateResponse, Error>) -> Void) {
        let file = url.lastPathComponent
        if url.isFileURL && FileManager.default.fileExists(atPath: url.path) {
            let responseWithUrl = FirmwareUpdateResponse(version: "custom(\(file))", fileUrl: url.absoluteString, statusCode: 200, mandatory: nil)
            completion(.success(responseWithUrl))
            return
        }
        var request = URLRequest(url: url)
        request.httpMethod = "HEAD"
        session.dataTask(with: request) { (data, response, error) in
            Task { @MainActor in
                let statusCode = (response as? HTTPURLResponse)?.statusCode ?? 0
                let mandatory = (response as? HTTPURLResponse)?.value(forHTTPHeaderField: "mandatory").flatMap { Bool($0) }
                let responseWithUrl = FirmwareUpdateResponse(version: "custom(\(file))", fileUrl: url.absoluteString, statusCode: statusCode, mandatory: mandatory)
                completion(.success(responseWithUrl))
            }
        }.resume()
    }

    /// Download firmware update package from the given URL.
    func getFirmwareUpdatePackage(url: String, resolveAgainstBaseURL: Bool = false) async throws -> Data? {
        guard let packageURL = URL(string: url, relativeTo: resolveAgainstBaseURL ? baseURL : nil)?.absoluteURL,
              packageURL.scheme != nil else { throw Failure.requestFailed }
        if packageURL.isFileURL {
            guard !resolveAgainstBaseURL else { throw Failure.requestFailed }
            return try Data(contentsOf: packageURL)
        }
        return try await withCheckedThrowingContinuation { continuation in
            session.dataTask(with: URLRequest(url: packageURL)) { (data, _, error) in
                if let error = error {
                    continuation.resume(throwing: error)
                } else {
                    continuation.resume(returning: data)
                }
            }.resume()
        }
    }
}

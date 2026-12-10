//  Copyright © 2026 Polar. All rights reserved.

import Foundation

class PolarFileUtils {

    var listener: CBDeviceListenerImpl?
    var serviceClientUtils: PolarServiceClientUtils?
    required init(listener: CBDeviceListenerImpl, serviceClientUtils: PolarServiceClientUtils) {
        self.listener = listener
        self.serviceClientUtils = serviceClientUtils
    }

    func listFiles(identifier: String, folderPath: String = "/", condition: @escaping (_ p: String) -> Bool, recurseDeep: Bool = true) -> AsyncThrowingStream<String, Error> {
        return AsyncThrowingStream { continuation in
            Task {
                do {
                    let session = try self.serviceClientUtils?.sessionFtpClientReady(identifier)
                    guard let client = session?.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else {
                        continuation.finish(throwing: PolarErrors.serviceNotFound)
                        return
                    }
                    var path = folderPath
                    if path.first != "/" { path.insert("/", at: path.startIndex) }
                    if path.last != "/" { path.insert("/", at: path.endIndex) }
                    let entries = try await fetchRecursive(path, client: client, condition: condition, recurseDeep: recurseDeep)
                    for entry in entries { continuation.yield(entry.name) }
                    continuation.finish()
                } catch {
                    continuation.finish(throwing: PolarErrors.deviceError(description: "Error in listing files from \(folderPath) path."))
                }
            }
        }
    }

    func checkAutoSampleFile(identifier: String, filePath: String, until: Date) async throws -> Bool {
        let file = try await getFile(identifier: identifier, filePath: filePath)
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(secondsFromGMT: 0)!

        guard let samples = try? Data_PbAutomaticSampleSessions(serializedBytes: file as Data), samples.hasDay else {
            BleLogger.trace("Removing unreadable automatic sample file: \(filePath)")
            return true
        }
        let day = samples.day
        let date = DateComponents(year: Int(day.year), month: Int(day.month), day: Int(day.day))
        guard (1...9999).contains(day.year), date.isValidDate(in: calendar), let sampleDate = calendar.date(from: date) else {
            BleLogger.trace("Removing automatic sample file with an invalid date: \(filePath)")
            return true
        }
        return calendar.compare(sampleDate, to: until, toGranularity: .day) != .orderedDescending
    }

    func deleteDataDirectory(identifier: String, directoryPath: String) async throws {
        do {
            let session = try serviceClientUtils?.sessionFtpClientReady(identifier)
            guard let client = session?.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else {
                throw PolarErrors.serviceNotFound
            }
            do {
                let isEmpty = try await checkIfDirectoryIsEmpty(directoryPath: directoryPath, client: client)
                if isEmpty { _ = try await removeSingleFile(identifier: identifier, filePath: directoryPath) }
            } catch {
                if case let BlePsFtpException.responseError(code) = error, code == 103 {
                    BleLogger.trace("Directory not found: \(directoryPath). Treating as already deleted.")
                    return
                }
                throw error
            }
        } catch {
            BleLogger.error("Error while getting session \(error)")
            throw PolarErrors.serviceNotFound
        }
    }

    func checkIfDirectoryIsEmpty(directoryPath: String, client: BlePsFtpClient) async throws -> Bool {
        var path = directoryPath
        if !path.hasSuffix("/") { path = path + "/" }
        var operation = Protocol_PbPFtpOperation()
        operation.command = .get
        operation.path = path
        let request = try operation.serializedData()
        do {
            let data = try await client.request(request)
            let directory = try Protocol_PbPFtpDirectory(serializedBytes: data as Data)
            return directory.entries.count == 0
        } catch {
            if case let BlePsFtpException.responseError(code) = error, code == 103 { return true }
            BleLogger.error("Failed to get data from directory \(directoryPath). Error: \(error.localizedDescription)")
            throw error
        }
    }

    func removeSingleFile(identifier: String, filePath: String) async throws -> NSData {
        let session = try serviceClientUtils?.sessionFtpClientReady(identifier)
        guard let client = session?.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else {
            throw PolarErrors.serviceNotFound
        }
        var operation = Protocol_PbPFtpOperation()
        operation.command = .remove
        operation.path = filePath
        let request = try operation.serializedData()
        return try await client.request(request)
    }

    func removeMultipleFiles(identifier: String, filePaths: [String]) async throws {
        let session = try serviceClientUtils?.sessionFtpClientReady(identifier)
        guard let client = session?.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else {
            throw handleError(PolarErrors.serviceNotFound)
        }
        for filePath in filePaths {
            var operation = Protocol_PbPFtpOperation()
            operation.command = .remove
            operation.path = filePath
            let request = try operation.serializedData()
            do {
                _ = try await client.request(request)
            } catch {
                if case let BlePsFtpException.responseError(code) = error, code == 103 {
                    BleLogger.trace("File not found: \(filePath). Treating as already deleted.")
                    continue
                }
                throw error
            }
        }
    }

    func tryFetchFile(client: BlePsFtpClient, path: String) async -> Data? {
        do {
            var operation = Protocol_PbPFtpOperation()
            operation.command = .get
            operation.path = path
            let request = try operation.serializedData()
            let data = try await client.request(request)
            return data as Data
        } catch {
            if case let BlePsFtpException.responseError(code) = error, code == 103 {
                BleLogger.trace("tryFetchFile: \(path) not found on device, skipping")
            } else {
                BleLogger.error("tryFetchFile: \(path) skipped (\(error.localizedDescription))")
            }
            return nil
        }
    }

    func getFile(identifier: String, filePath: String) async throws -> NSData {
        do {
            let session = try serviceClientUtils?.sessionFtpClientReady(identifier)
            guard let client = session?.fetchGattClient(BlePsFtpClient.PSFTP_SERVICE) as? BlePsFtpClient else {
                throw PolarErrors.serviceNotFound
            }
            var operation = Protocol_PbPFtpOperation()
            operation.command = .get
            operation.path = filePath
            let request = try operation.serializedData()
            return try await client.request(request)
        } catch {
            throw PolarErrors.deviceError(description: "Failed to list files from \(filePath) path. Error \(error)")
        }
    }

    private func fetchRecursive(_ path: String, client: BlePsFtpClient, condition: @escaping (_ p: String) -> Bool, recurseDeep: Bool) async throws -> [(name: String, size: UInt64)] {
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
                    if fullPath.hasSuffix("/") && recurseDeep {
                        let subResults = try await fetchRecursive(fullPath, client: client, condition: condition, recurseDeep: recurseDeep)
                        results.append(contentsOf: subResults)
                    } else {
                        results.append((name: fullPath, size: entry.size))
                    }
                }
            }
            return results
        } catch {
            throw handleError(error)
        }
    }

    private func handleError(_ error: Error) -> Error {
        let nsError = error as NSError
        if let mapped = Protocol_PbPFtpError(rawValue: nsError.code) {
            return NSError(domain: nsError.domain, code: nsError.code, userInfo: [NSLocalizedDescriptionKey: "\(mapped) (\(nsError.localizedDescription))"])
        }
        return error
    }


}

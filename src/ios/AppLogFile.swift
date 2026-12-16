import Darwin
import Foundation

struct AppLogOperationResult {
    /** UTF-8 bytes from the submitted batch retained in the committed file. */
    let bytesWritten: Int
    /** Whether the operation replaced the file to enforce its configured cap. */
    let rotated: Bool

    /** Metadata-only object returned through the Cordova bridge. */
    var dictionary: [String: Any] {
        [
            "bytesWritten": bytesWritten,
            "rotated": rotated
        ]
    }
}

/** Failure checkpoints make partial-write and pre-commit recovery tests deterministic. */
struct AppLogFileHooks {
    /** Runs after an append writes bytes but before it synchronises the file. */
    let afterAppendWrite: () throws -> Void
    /** Runs after replacement staging and before the committed path is replaced. */
    let beforeAtomicReplace: () throws -> Void

    /** No-op checkpoints used by production app-log operations. */
    static let none = AppLogFileHooks(afterAppendWrite: {}, beforeAtomicReplace: {})
}

/** Serial app-log file operations that keep the existing Cordova log path and byte cap. */
final class AppLogFile {
    /** Retains 75 percent of the configured cap to leave room for later appends. */
    private static let rotationTargetPercent = 75
    /** Denominator used to calculate the rotation watermark. */
    private static let percentageBase = 100
    /** Bounds memory used while copying and pruning app-log files. */
    private static let copyBufferBytes = 16 * 1024
    /** Bounds each retained header; valid formatted timestamps need fewer than 40 ASCII bytes. */
    private static let maxTimestampHeaderBytes = 128
    /** Byte values used to preserve the current file's exact line endings. */
    private static let carriageReturn: UInt8 = 0x0D
    private static let lineFeed: UInt8 = 0x0A
    /** ASCII delimiters used to identify timestamp-prefixed messages. */
    private static let leftSquareBracket: UInt8 = 0x5B
    private static let rightSquareBracket: UInt8 = 0x5D
    /** Bounds acknowledgement memory used to deduplicate bridge retries. */
    private static let maxRememberedBatches = 1024
    /** Recognises the date and local-time prefix written by the JavaScript app logger. */
    private static let timestampRegex = try! NSRegularExpression(
        pattern: "^\\[(\\d{1,2})/(\\d{1,2})/(\\d{4})\\s+(\\d{1,2}):(\\d{2})(?::(\\d{2}))?\\s*(A\\.?M\\.?|P\\.?M\\.?)?\\]",
        options: [.caseInsensitive]
    )
    /** Identifies invalid date headers that pruning must retain as independent messages. */
    private static let malformedTimestampRegex = try! NSRegularExpression(
        pattern: "^\\[\\d{1,2}/\\d{1,2}/\\d{4}(?:\\s|])"
    )

    /** Parent directory containing the app log and same-directory staging files. */
    private let directoryURL: URL
    /** Existing app-log path shared with Environment.File.getLogFilePath(false). */
    private let currentURL: URL
    /** Injectable failure checkpoints used by native regression tests. */
    private let hooks: AppLogFileHooks
    /** Protects the file and acknowledgement cache if a caller leaves the serial queue. */
    private let lock = NSRecursiveLock()
    /** Recent acknowledgements that make an in-process batch retry idempotent. */
    private var completedBatches: [String: AppLogOperationResult] = [:]
    /** Insertion order used to evict the oldest retained acknowledgement. */
    private var completedBatchOrder: [String] = []

    /** Opens the app-log path and removes this writer's abandoned staging files. */
    init(directoryURL: URL, hooks: AppLogFileHooks = .none) throws {
        self.directoryURL = directoryURL
        self.hooks = hooks
        currentURL = directoryURL.appendingPathComponent("iwalk.log")
        try FileManager.default.createDirectory(at: directoryURL, withIntermediateDirectories: true)
        try removeAbandonedStagingFiles()
        if !FileManager.default.fileExists(atPath: currentURL.path) {
            guard FileManager.default.createFile(atPath: currentURL.path, contents: nil) else {
                throw AppLogFileError("Unable to create app log file")
            }
        }
        try recoverIncompleteTrailingRecord()
    }

    /** Appends a batch or atomically replaces the file with a recent suffix on overflow. */
    func append(batchId: String, contents: String, maxBytes: Int) throws -> AppLogOperationResult {
        lock.lock()
        defer { lock.unlock() }

        if let priorResult = completedBatches[batchId] {
            return priorResult
        }
        let incoming = Data(contents.utf8)
        if maxBytes <= 0 {
            try replaceCurrentFile(with: Data())
            let result = AppLogOperationResult(bytesWritten: 0, rotated: true)
            remember(result, for: batchId)
            return result
        }

        let currentSize = try fileSize()
        let appendContents = try withRecordBoundary(incoming, existingSize: currentSize)
        if currentSize <= maxBytes && appendContents.count <= maxBytes - currentSize {
            try appendAndSynchronize(appendContents, originalSize: currentSize)
            let result = AppLogOperationResult(
                bytesWritten: incoming.count,
                rotated: false
            )
            remember(result, for: batchId)
            return result
        }

        let targetBytes = max(1, Self.percentageOf(maxBytes, Self.rotationTargetPercent))
        let retainedIncoming: Data
        var retainedStart = 0
        if appendContents.count > targetBytes {
            retainedStart = Self.utf8LineStart(appendContents, requestedStart: appendContents.count - targetBytes)
            retainedIncoming = appendContents.subdata(in: retainedStart..<appendContents.count)
        } else {
            retainedIncoming = appendContents
        }

        let previousBytesToKeep = max(0, targetBytes - retainedIncoming.count)
        let stagedURL = try createStagingFile()
        var replaced = false
        defer {
            if !replaced {
                try? FileManager.default.removeItem(at: stagedURL)
            }
        }

        let destination = try FileHandle(forWritingTo: stagedURL)
        do {
            try copyRecentSuffix(from: currentURL, keeping: previousBytesToKeep, to: destination)
            try destination.write(contentsOf: retainedIncoming)
            try destination.synchronize()
            try destination.close()
        } catch {
            try? destination.close()
            throw error
        }
        try atomicReplace(stagedURL)
        replaced = true

        let inputStart = appendContents.count - incoming.count
        let batchBytesWritten = max(0, appendContents.count - max(retainedStart, inputStart))
        let result = AppLogOperationResult(bytesWritten: batchBytesWritten, rotated: true)
        remember(result, for: batchId)
        return result
    }

    /** Removes old timestamped messages while preserving malformed entries and continuation lines. */
    func prune(maxAgeMs: Double) throws -> Int {
        lock.lock()
        defer { lock.unlock() }

        guard maxAgeMs.isFinite, maxAgeMs >= 0 else {
            throw AppLogFileError("Maximum log age must be a non-negative duration")
        }
        guard try fileSize() > 0 else {
            return 0
        }

        let cutoff = Date().addingTimeInterval(-maxAgeMs / 1000)
        let stagedURL = try createStagingFile()
        var removedAny = false
        var replaced = false
        defer {
            if !replaced {
                try? FileManager.default.removeItem(at: stagedURL)
            }
        }

        let reader = try FileHandle(forReadingFrom: currentURL)
        let writer = try FileHandle(forWritingTo: stagedURL)
        do {
            var header = Data()
            header.reserveCapacity(Self.maxTimestampHeaderBytes)
            var outputBuffer = Data()
            outputBuffer.reserveCapacity(Self.copyBufferBytes)
            var keepCurrentMessage = true
            var lineClassified = false
            var keepCurrentLine = true
            var lineHasBytes = false
            var previousByteWasCarriageReturn = false
            var previousLineWasKept = true
            while true {
                let chunk = try reader.read(upToCount: Self.copyBufferBytes) ?? Data()
                let reachedEnd = chunk.isEmpty
                for next in chunk {
                    if previousByteWasCarriageReturn && next == Self.lineFeed {
                        if previousLineWasKept {
                            try buffer(next, for: writer, in: &outputBuffer)
                        }
                        previousByteWasCarriageReturn = false
                        continue
                    }
                    previousByteWasCarriageReturn = false

                    if next == Self.carriageReturn || next == Self.lineFeed {
                        if !lineClassified {
                            keepCurrentLine = shouldKeep(header, cutoff: cutoff, currentMessage: &keepCurrentMessage)
                            if keepCurrentLine {
                                try buffer(header, for: writer, in: &outputBuffer)
                            }
                        }
                        if keepCurrentLine {
                            try buffer(next, for: writer, in: &outputBuffer)
                        } else {
                            removedAny = true
                        }
                        previousLineWasKept = keepCurrentLine
                        previousByteWasCarriageReturn = next == Self.carriageReturn
                        header.removeAll(keepingCapacity: true)
                        lineClassified = false
                        keepCurrentLine = true
                        lineHasBytes = false
                        continue
                    }

                    lineHasBytes = true
                    if !lineClassified {
                        header.append(next)
                        let startsWithNonHeader = header.count == 1 && next != Self.leftSquareBracket
                        if startsWithNonHeader || next == Self.rightSquareBracket || header.count >= Self.maxTimestampHeaderBytes {
                            keepCurrentLine = shouldKeep(header, cutoff: cutoff, currentMessage: &keepCurrentMessage)
                            lineClassified = true
                            if keepCurrentLine {
                                try buffer(header, for: writer, in: &outputBuffer)
                            }
                        }
                    } else if keepCurrentLine {
                        try buffer(next, for: writer, in: &outputBuffer)
                    }
                }
                if reachedEnd {
                    if lineHasBytes {
                        if !lineClassified {
                            keepCurrentLine = shouldKeep(header, cutoff: cutoff, currentMessage: &keepCurrentMessage)
                            if keepCurrentLine {
                                try buffer(header, for: writer, in: &outputBuffer)
                            }
                        }
                        if !keepCurrentLine {
                            removedAny = true
                        }
                    }
                    break
                }
            }
            if !outputBuffer.isEmpty {
                try writer.write(contentsOf: outputBuffer)
            }
            try writer.synchronize()
            try reader.close()
            try writer.close()
        } catch {
            try? reader.close()
            try? writer.close()
            throw error
        }

        if removedAny {
            try atomicReplace(stagedURL)
            replaced = true
        }
        return try fileSize()
    }

    /** Replaces the current log with the newline used by the legacy reset path. */
    func reset() throws {
        lock.lock()
        defer { lock.unlock() }

        try replaceCurrentFile(with: Data([0x0A]))
        completedBatches.removeAll()
        completedBatchOrder.removeAll()
    }

    /** Returns a valid UTF-8 suffix beginning at a complete log-record boundary. */
    static func utf8LineStart(_ data: Data, requestedStart: Int) -> Int {
        var start = min(max(requestedStart, 0), data.count)
        while start < data.count && (data[start] & 0xC0) == 0x80 {
            start += 1
        }
        if let newline = data[start...].firstIndex(of: Self.lineFeed), newline + 1 < data.count {
            return newline + 1
        }
        return start
    }

    /** Appends in place and restores the original file length when the write fails. */
    private func appendAndSynchronize(_ contents: Data, originalSize: Int) throws {
        let output = try FileHandle(forWritingTo: currentURL)
        do {
            try output.seekToEnd()
            try output.write(contentsOf: contents)
            try hooks.afterAppendWrite()
            try output.synchronize()
            try output.close()
        } catch {
            do {
                try output.truncate(atOffset: UInt64(originalSize))
                try output.synchronize()
            } catch {
                // Preserve the write error while retaining the failed rollback as context.
            }
            try? output.close()
            throw error
        }
    }

    /** Adds a record separator when existing bytes do not end at a line boundary. */
    private func withRecordBoundary(_ incoming: Data, existingSize: Int) throws -> Data {
        guard !incoming.isEmpty, existingSize > 0,
              incoming.first != Self.carriageReturn, incoming.first != Self.lineFeed else {
            return incoming
        }
        let input = try FileHandle(forReadingFrom: currentURL)
        defer { try? input.close() }
        try input.seek(toOffset: UInt64(existingSize - 1))
        let finalByte = try input.read(upToCount: 1)?.first
        guard finalByte != Self.carriageReturn && finalByte != Self.lineFeed else {
            return incoming
        }
        var separated = Data([Self.lineFeed])
        separated.append(incoming)
        return separated
    }

    /** Publishes a complete replacement while retaining the committed file on failure. */
    private func replaceCurrentFile(with contents: Data) throws {
        let stagedURL = try createStagingFile()
        var replaced = false
        defer {
            if !replaced {
                try? FileManager.default.removeItem(at: stagedURL)
            }
        }
        try contents.write(to: stagedURL)
        let output = try FileHandle(forWritingTo: stagedURL)
        try output.synchronize()
        try output.close()
        try atomicReplace(stagedURL)
        replaced = true
    }

    /** Creates a unique temporary file beside the committed app log. */
    private func createStagingFile() throws -> URL {
        let url = directoryURL.appendingPathComponent("iwalk.log.\(UUID().uuidString).tmp")
        guard FileManager.default.createFile(atPath: url.path, contents: nil) else {
            throw AppLogFileError("Unable to create app log staging file")
        }
        return url
    }

    /** Replaces the committed path only after staged bytes have been synchronised. */
    private func atomicReplace(_ stagedURL: URL) throws {
        try hooks.beforeAtomicReplace()
        let result = Darwin.rename(stagedURL.path, currentURL.path)
        guard result == 0 else {
            throw AppLogFileError("Unable to atomically replace app log", code: errno)
        }
    }

    /** Removes only abandoned stages created by this app-log writer. */
    private func removeAbandonedStagingFiles() throws {
        let files = try FileManager.default.contentsOfDirectory(
            at: directoryURL,
            includingPropertiesForKeys: [.isRegularFileKey]
        )
        for file in files where file.lastPathComponent.hasPrefix("iwalk.log.") && file.lastPathComponent.hasSuffix(".tmp") {
            let values = try file.resourceValues(forKeys: [.isRegularFileKey])
            guard values.isRegularFile == true else {
                continue
            }
            try FileManager.default.removeItem(at: file)
        }
    }

    /** Atomically discards an incomplete trailing record left by process termination. */
    private func recoverIncompleteTrailingRecord() throws {
        let fileLength = try fileSize()
        guard fileLength > 0 else {
            return
        }
        let scanner = try FileHandle(forReadingFrom: currentURL)
        defer { try? scanner.close() }
        try scanner.seek(toOffset: UInt64(fileLength - 1))
        let finalByte = try scanner.read(upToCount: 1)?.first
        guard finalByte != Self.carriageReturn && finalByte != Self.lineFeed else {
            return
        }

        var scanEnd = fileLength
        var retainedLength: Int?
        while scanEnd > 0 && retainedLength == nil {
            let count = min(Self.copyBufferBytes, scanEnd)
            let scanStart = scanEnd - count
            try scanner.seek(toOffset: UInt64(scanStart))
            let chunk = try scanner.read(upToCount: count) ?? Data()
            if let delimiter = chunk.lastIndex(where: { $0 == Self.carriageReturn || $0 == Self.lineFeed }) {
                retainedLength = scanStart + delimiter + 1
            }
            scanEnd = scanStart
        }
        guard let retainedLength, retainedLength > 0, retainedLength < fileLength else {
            return
        }

        let stagedURL = try createStagingFile()
        var replaced = false
        defer {
            if !replaced {
                try? FileManager.default.removeItem(at: stagedURL)
            }
        }
        let input = try FileHandle(forReadingFrom: currentURL)
        let output = try FileHandle(forWritingTo: stagedURL)
        do {
            var remaining = retainedLength
            while remaining > 0 {
                let chunk = try input.read(upToCount: min(Self.copyBufferBytes, remaining)) ?? Data()
                guard !chunk.isEmpty else {
                    throw AppLogFileError("Unable to recover the last complete app-log record")
                }
                try output.write(contentsOf: chunk)
                remaining -= chunk.count
            }
            try output.synchronize()
            try input.close()
            try output.close()
        } catch {
            try? input.close()
            try? output.close()
            throw error
        }
        try atomicReplace(stagedURL)
        replaced = true
    }

    /** Calculates a percentage without overflowing for a large configured cap. */
    private static func percentageOf(_ value: Int, _ percentage: Int) -> Int {
        (value / percentageBase) * percentage + (value % percentageBase) * percentage / percentageBase
    }

    /** Copies a recent suffix that fits the byte budget, aligning to a full record when possible. */
    private func copyRecentSuffix(from sourceURL: URL, keeping byteCount: Int, to destination: FileHandle) throws {
        guard byteCount > 0 else {
            return
        }
        let sourceSize = try fileSize(at: sourceURL)
        guard sourceSize > 0 else {
            return
        }
        var start = max(0, sourceSize - byteCount)
        if start > 0 {
            let source = try FileHandle(forReadingFrom: sourceURL)
            try source.seek(toOffset: UInt64(start))
            var foundBoundary = false
            var scanOffset = start
            while try source.offset() < UInt64(sourceSize) {
                let chunk = try source.read(upToCount: Self.copyBufferBytes) ?? Data()
                if let newline = chunk.firstIndex(of: Self.lineFeed) {
                    let candidateStart = scanOffset + newline + 1
                    if candidateStart < sourceSize {
                        start = candidateStart
                        foundBoundary = true
                    }
                    break
                }
                scanOffset += chunk.count
            }
            if !foundBoundary {
                start = max(0, sourceSize - byteCount)
                try source.seek(toOffset: UInt64(start))
                while try source.offset() < UInt64(sourceSize) {
                    let chunk = try source.read(upToCount: Self.copyBufferBytes) ?? Data()
                    let continuationBytes = chunk.prefix { ($0 & 0xC0) == 0x80 }.count
                    start += continuationBytes
                    if continuationBytes < chunk.count {
                        break
                    }
                }
            }
            try source.close()
        }

        let source = try FileHandle(forReadingFrom: sourceURL)
        defer { try? source.close() }
        try source.seek(toOffset: UInt64(start))
        while try source.offset() < UInt64(sourceSize) {
            let chunk = try source.read(upToCount: Self.copyBufferBytes) ?? Data()
            if chunk.isEmpty {
                break
            }
            try destination.write(contentsOf: chunk)
        }
    }

    /** Applies local-time timestamp rules and updates continuation-line retention state. */
    private func shouldKeep(_ rawLine: Data, cutoff: Date, currentMessage: inout Bool) -> Bool {
        var line = rawLine
        if line.last == 0x0D {
            line.removeLast()
        }
        guard let string = String(data: line, encoding: .utf8) else {
            return true
        }
        if let timestamp = Self.timestamp(from: string) {
            currentMessage = timestamp >= cutoff
            return currentMessage
        }
        let range = NSRange(string.startIndex..<string.endIndex, in: string)
        if Self.malformedTimestampRegex.firstMatch(in: string, range: range) != nil {
            currentMessage = true
        }
        return currentMessage
    }

    /** Adds one byte to fixed-size output and drains it to the staged file when full. */
    private func buffer(_ byte: UInt8, for writer: FileHandle, in outputBuffer: inout Data) throws {
        outputBuffer.append(byte)
        if outputBuffer.count >= Self.copyBufferBytes {
            try writer.write(contentsOf: outputBuffer)
            outputBuffer.removeAll(keepingCapacity: true)
        }
    }

    /** Adds a short line-header prefix to the fixed-size output buffer. */
    private func buffer(_ bytes: Data, for writer: FileHandle, in outputBuffer: inout Data) throws {
        outputBuffer.append(bytes)
        if outputBuffer.count >= Self.copyBufferBytes {
            try writer.write(contentsOf: outputBuffer)
            outputBuffer.removeAll(keepingCapacity: true)
        }
    }

    /** Parses the JavaScript app-log timestamp prefix in the device's local time zone. */
    private static func timestamp(from line: String) -> Date? {
        let range = NSRange(line.startIndex..<line.endIndex, in: line)
        guard let match = timestampRegex.firstMatch(in: line, range: range),
              match.range.location == 0,
              let day = integerCapture(1, match, line),
              let month = integerCapture(2, match, line),
              let year = integerCapture(3, match, line),
              var hour = integerCapture(4, match, line),
              let minute = integerCapture(5, match, line) else {
            return nil
        }
        let second = integerCapture(6, match, line) ?? 0
        let meridiem = stringCapture(7, match, line)?.replacingOccurrences(of: ".", with: "").uppercased()
        if let meridiem {
            guard hour >= 1 && hour <= 12 else {
                return nil
            }
            if meridiem == "AM" && hour == 12 {
                hour = 0
            } else if meridiem == "PM" && hour < 12 {
                hour += 12
            }
        } else if hour > 23 {
            return nil
        }
        guard minute <= 59 && second <= 59 else {
            return nil
        }

        var components = DateComponents()
        components.year = year
        components.month = month
        components.day = day
        components.hour = hour
        components.minute = minute
        components.second = second
        guard let date = Calendar.current.date(from: components) else {
            return nil
        }
        let resolved = Calendar.current.dateComponents([.year, .month, .day], from: date)
        guard resolved.year == year && resolved.month == month && resolved.day == day else {
            return nil
        }
        return date
    }

    /** Converts a matched numeric capture, returning nil when the regex group is absent. */
    private static func integerCapture(_ index: Int, _ match: NSTextCheckingResult, _ value: String) -> Int? {
        guard let range = Range(match.range(at: index), in: value) else {
            return nil
        }
        return Int(value[range])
    }

    /** Returns a matched string capture, returning nil when the regex group is absent. */
    private static func stringCapture(_ index: Int, _ match: NSTextCheckingResult, _ value: String) -> String? {
        guard let range = Range(match.range(at: index), in: value) else {
            return nil
        }
        return String(value[range])
    }

    /** Returns the size of the committed app-log file. */
    private func fileSize() throws -> Int {
        try fileSize(at: currentURL)
    }

    /** Returns the size of a current or staging file. */
    private func fileSize(at url: URL) throws -> Int {
        let attributes = try FileManager.default.attributesOfItem(atPath: url.path)
        return (attributes[.size] as? NSNumber)?.intValue ?? 0
    }

    /** Retains an operation result for bounded in-process retry deduplication. */
    private func remember(_ result: AppLogOperationResult, for batchId: String) {
        if completedBatches[batchId] != nil {
            return
        }
        completedBatches[batchId] = result
        completedBatchOrder.append(batchId)
        if completedBatchOrder.count > Self.maxRememberedBatches {
            let expired = completedBatchOrder.removeFirst()
            completedBatches.removeValue(forKey: expired)
        }
    }
}

/** File-operation error surfaced to Cordova as a readable native failure. */
private struct AppLogFileError: LocalizedError {
    /** Human-readable operation context. */
    let message: String
    /** POSIX error code when an atomic rename failure supplies one. */
    let code: Int32

    init(_ message: String, code: Int32 = 0) {
        self.message = message
        self.code = code
    }

    /** Supplies the message used by Cordova's error callback. */
    var errorDescription: String? {
        code == 0 ? message : "\(message) (errno \(code))"
    }
}

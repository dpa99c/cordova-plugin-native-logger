import Foundation

@main
enum AppLogFileTest {
    /** Runs the native file, rotation, pruning, failure and concurrency checks. */
    static func main() throws {
        let fixtures = try loadFixtures()
        try testUtf8AndCrlfSuffixes(fixtures)
        try testExactThresholdAndRepeatedRotation()
        try testOversizedLegacyAndSingleLineRecords()
        try testPruningRemovesExpiredMessagesAndPreservesLineEndings()
        try testAppendAndRotationFailuresPreserveCommittedBytes()
        try testAbandonedStagesAreRemovedOnOpen()
        try testUnavailableStorageFailsWithoutReplacingExistingData()
        try testConcurrentOperationsAreSerializedByTheWriter()
        try testResetWritesTheLegacyEmptyMarker()
        print("iOS app log tests passed")
    }

    /** Checks byte-exact UTF-8 suffix handling for LF and CRLF fixtures. */
    private static func testUtf8AndCrlfSuffixes(_ fixtures: [String: Data]) throws {
        let utf8 = fixtures["utf8_boundary_input_hex"]!
        let utf8Marker = fixtures["utf8_boundary_marker_hex"]!
        let utf8MarkerRange = utf8.range(of: utf8Marker)!
        let utf8Start = AppLogFile.utf8LineStart(utf8, requestedStart: utf8MarkerRange.lowerBound + 1)
        try assertEqual(fixtures["utf8_boundary_expected_hex"], utf8.subdata(in: utf8Start..<utf8.count))

        let crlf = fixtures["crlf_boundary_input_hex"]!
        let crlfMarkerRange = crlf.range(of: fixtures["crlf_boundary_marker_hex"]!)!
        let crlfStart = AppLogFile.utf8LineStart(crlf, requestedStart: crlfMarkerRange.upperBound)
        try assertEqual(fixtures["crlf_boundary_expected_hex"], crlf.subdata(in: crlfStart..<crlf.count))
    }

    /** Checks exact-cap writes, rollover, retry deduplication and repeated headroom. */
    private static func testExactThresholdAndRepeatedRotation() throws {
        let directory = try temporaryDirectory("iwalk-app-log-swift-")
        let file = try AppLogFile(directoryURL: directory)
        let exact = try file.append(batchId: "exact", contents: "12345", maxBytes: 5)
        try assertFalse(exact.rotated)
        try assertEqual(5, Data(contentsOf: directory.appendingPathComponent("iwalk.log")).count)
        let empty = try file.append(batchId: "empty", contents: "", maxBytes: 5)
        try assertEqual(0, empty.bytesWritten)
        try assertEqual(5, Data(contentsOf: directory.appendingPathComponent("iwalk.log")).count)

        let oldContents = (0..<10).map { String(format: "old-%03d\n", $0) }.joined()
        _ = try file.append(batchId: "batch-old", contents: oldContents, maxBytes: 1000)
        let newRecord = "new-record-000000000000000000000000000\n"
        let rotated = try file.append(batchId: "batch-new", contents: newRecord, maxBytes: 100)
        let committed = try String(contentsOf: directory.appendingPathComponent("iwalk.log"), encoding: .utf8)
        let duplicate = try file.append(batchId: "batch-new", contents: newRecord, maxBytes: 100)
        try assertTrue(rotated.rotated)
        try assertEqual(newRecord.utf8.count, duplicate.bytesWritten)
        try assertTrue(Data(contentsOf: directory.appendingPathComponent("iwalk.log")).count <= 75)
        try assertTrue(committed.hasSuffix(newRecord))
        try assertFalse(committed.contains("old-000\n"))
        try assertEqual(committed, String(contentsOf: directory.appendingPathComponent("iwalk.log"), encoding: .utf8))

        let nextRecord = "next-" + String(repeating: "y", count: 55) + "\n"
        let next = try file.append(batchId: "batch-next", contents: nextRecord, maxBytes: 100)
        let repeated = try String(contentsOf: directory.appendingPathComponent("iwalk.log"), encoding: .utf8)
        try assertTrue(next.rotated)
        try assertTrue(Data(contentsOf: directory.appendingPathComponent("iwalk.log")).count <= 100)
        try assertTrue(repeated.hasSuffix(nextRecord))
    }

    /** Checks legacy oversize recovery and caps for long records with or without a terminator. */
    private static func testOversizedLegacyAndSingleLineRecords() throws {
        let directory = try temporaryDirectory("iwalk-app-log-oversize-swift-")
        let legacy = String(repeating: "café", count: 100)
        try Data(legacy.utf8).write(to: directory.appendingPathComponent("iwalk.log"))
        let file = try AppLogFile(directoryURL: directory)
        let result = try file.append(batchId: "oversized", contents: "tail\n", maxBytes: 100)
        let content = try Data(contentsOf: directory.appendingPathComponent("iwalk.log"))
        try assertEqual(5, result.bytesWritten)
        try assertTrue(content.count <= 100)
        try assertTrue(String(data: content, encoding: .utf8)?.hasSuffix("tail\n") == true)
        try assertTrue(String(data: content, encoding: .utf8) != nil)

        let terminatedLegacyDirectory = try temporaryDirectory("iwalk-app-log-oversize-terminated-swift-")
        try Data((String(repeating: "café", count: 100) + "\n").utf8).write(to: terminatedLegacyDirectory.appendingPathComponent("iwalk.log"))
        let terminatedLegacyFile = try AppLogFile(directoryURL: terminatedLegacyDirectory)
        _ = try terminatedLegacyFile.append(batchId: "tail", contents: "tail\n", maxBytes: 100)
        let terminatedLegacy = try Data(contentsOf: terminatedLegacyDirectory.appendingPathComponent("iwalk.log"))
        try assertTrue(terminatedLegacy.count <= 100)
        try assertTrue(String(data: terminatedLegacy, encoding: .utf8)?.hasSuffix("tail\n") == true)
        try assertTrue(String(data: terminatedLegacy, encoding: .utf8) != nil)

        let incomingDirectory = try temporaryDirectory("iwalk-app-log-long-input-swift-")
        let incomingFile = try AppLogFile(directoryURL: incomingDirectory)
        let incoming = try incomingFile.append(batchId: "long-line", contents: String(repeating: "x", count: 500), maxBytes: 100)
        try assertEqual(75, incoming.bytesWritten)
        try assertEqual(75, Data(contentsOf: incomingDirectory.appendingPathComponent("iwalk.log")).count)

        let terminatedDirectory = try temporaryDirectory("iwalk-app-log-long-record-swift-")
        let terminatedFile = try AppLogFile(directoryURL: terminatedDirectory)
        let terminated = try terminatedFile.append(batchId: "long-record", contents: String(repeating: "z", count: 500) + "\n", maxBytes: 100)
        try assertEqual(75, terminated.bytesWritten)
        try assertEqual(75, Data(contentsOf: terminatedDirectory.appendingPathComponent("iwalk.log")).count)
        try assertTrue(String(contentsOf: terminatedDirectory.appendingPathComponent("iwalk.log"), encoding: .utf8).hasSuffix("\n"))

        let zeroDirectory = try temporaryDirectory("iwalk-app-log-zero-swift-")
        let zeroFile = try AppLogFile(directoryURL: zeroDirectory)
        _ = try zeroFile.append(batchId: "zero", contents: "ignored\n", maxBytes: 0)
        try assertEqual(0, try Data(contentsOf: zeroDirectory.appendingPathComponent("iwalk.log")).count)
    }

    /** Checks local-time pruning, 12/24-hour headers, malformed records and line endings. */
    private static func testPruningRemovesExpiredMessagesAndPreservesLineEndings() throws {
        let directory = try temporaryDirectory("iwalk-app-log-prune-swift-")
        let file = try AppLogFile(directoryURL: directory)
        let previousTimeZone = NSTimeZone.default
        NSTimeZone.default = TimeZone(identifier: "Pacific/Auckland")!
        defer { NSTimeZone.default = previousTimeZone }

        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_GB")
        formatter.timeZone = TimeZone.current
        formatter.dateFormat = "d/M/yyyy HH:mm:ss"
        let oldDate = Date().addingTimeInterval(-4 * 24 * 60 * 60)
        let recentTimestamp = formatter.string(from: Date())
        let twelveHourFormatter = DateFormatter()
        twelveHourFormatter.locale = Locale(identifier: "en_US_POSIX")
        twelveHourFormatter.timeZone = TimeZone.current
        twelveHourFormatter.dateFormat = "d/M/yyyy h:mm:ss a"
        let original = "[\(formatter.string(from: oldDate))] old message\r\nold detail\r\n" +
            "[\(twelveHourFormatter.string(from: oldDate))] old meridiem message\r\nold meridiem detail\r\n" +
            "[\(formatter.string(from: oldDate))] oversized old record " + String(repeating: "x", count: 2 * 1024 * 1024) + "\r\n" +
            "[99/99/2026 02:03] malformed header\r\nmalformed detail\r\n" +
            "[\(recentTimestamp)] recent message\r\nrecent detail\r\n"
        try Data(original.utf8).write(to: directory.appendingPathComponent("iwalk.log"))

        _ = try file.prune(maxAgeMs: 2 * 24 * 60 * 60 * 1000)

        let contents = try String(contentsOf: directory.appendingPathComponent("iwalk.log"), encoding: .utf8)
        try assertFalse(contents.contains("old message"))
        try assertFalse(contents.contains("old detail"))
        try assertFalse(contents.contains("old meridiem"))
        try assertFalse(contents.contains("oversized old record"))
        try assertTrue(contents.contains("malformed header\r\nmalformed detail"))
        try assertTrue(contents.contains("recent message\r\nrecent detail"))

        let carriageReturnDirectory = try temporaryDirectory("iwalk-app-log-prune-cr-swift-")
        let carriageReturnFile = try AppLogFile(directoryURL: carriageReturnDirectory)
        let crOnly = "[\(formatter.string(from: oldDate))] expired\rold detail\r" +
            "[\(recentTimestamp)] current\rcurrent detail"
        try Data(crOnly.utf8).write(to: carriageReturnDirectory.appendingPathComponent("iwalk.log"))
        _ = try carriageReturnFile.prune(maxAgeMs: 2 * 24 * 60 * 60 * 1000)
        try assertEqual("[\(recentTimestamp)] current\rcurrent detail", String(contentsOf: carriageReturnDirectory.appendingPathComponent("iwalk.log"), encoding: .utf8))
    }

    /** Injects partial append and pre-rename failures and verifies committed bytes survive. */
    private static func testAppendAndRotationFailuresPreserveCommittedBytes() throws {
        let appendDirectory = try temporaryDirectory("iwalk-app-log-partial-swift-")
        let normal = try AppLogFile(directoryURL: appendDirectory)
        _ = try normal.append(batchId: "seed", contents: "committed\n", maxBytes: 1024)
        let committed = try Data(contentsOf: appendDirectory.appendingPathComponent("iwalk.log"))
        let partialWriter = try AppLogFile(directoryURL: appendDirectory, hooks: AppLogFileHooks(
            afterAppendWrite: { throw testError("injected partial append failure") },
            beforeAtomicReplace: {}
        ))
        try assertThrows { _ = try partialWriter.append(batchId: "partial", contents: "uncommitted", maxBytes: 1024) }
        try assertEqual(committed, Data(contentsOf: appendDirectory.appendingPathComponent("iwalk.log")))

        let rotationDirectory = try temporaryDirectory("iwalk-app-log-rename-swift-")
        let rotationWriter = try AppLogFile(directoryURL: rotationDirectory)
        _ = try rotationWriter.append(batchId: "seed", contents: "committed-old-record\n", maxBytes: 1024)
        let beforeRotation = try Data(contentsOf: rotationDirectory.appendingPathComponent("iwalk.log"))
        let failBeforeReplace = try AppLogFile(directoryURL: rotationDirectory, hooks: AppLogFileHooks(
            afterAppendWrite: {},
            beforeAtomicReplace: { throw testError("injected replacement failure") }
        ))
        try assertThrows { _ = try failBeforeReplace.append(batchId: "rotate", contents: "new-record-that-exceeds-cap\n", maxBytes: 20) }
        try assertEqual(beforeRotation, Data(contentsOf: rotationDirectory.appendingPathComponent("iwalk.log")))
        try assertNoStagingFiles(in: rotationDirectory)
    }

    /** Checks startup cleanup of abandoned stages and incomplete trailing records. */
    private static func testAbandonedStagesAreRemovedOnOpen() throws {
        let directory = try temporaryDirectory("iwalk-app-log-stale-swift-")
        let abandoned = directory.appendingPathComponent("iwalk.log.abandoned.tmp")
        try Data("partial stage".utf8).write(to: abandoned)
        var interrupted = Data("complete record\r\npartial UTF-8 ".utf8)
        interrupted.append(0xC3)
        try interrupted.write(to: directory.appendingPathComponent("iwalk.log"))
        _ = try AppLogFile(directoryURL: directory)
        try assertFalse(FileManager.default.fileExists(atPath: abandoned.path))
        try assertEqual("complete record\r\n", String(contentsOf: directory.appendingPathComponent("iwalk.log"), encoding: .utf8))

        let legacyDirectory = try temporaryDirectory("iwalk-app-log-no-boundary-swift-")
        try Data("legacy record".utf8).write(to: legacyDirectory.appendingPathComponent("iwalk.log"))
        let legacyFile = try AppLogFile(directoryURL: legacyDirectory)
        _ = try legacyFile.append(batchId: "next", contents: "next record\n", maxBytes: 1024)
        try assertEqual("legacy record\nnext record\n", String(contentsOf: legacyDirectory.appendingPathComponent("iwalk.log"), encoding: .utf8))
    }

    /** Checks a storage setup failure leaves unrelated existing data untouched. */
    private static func testUnavailableStorageFailsWithoutReplacingExistingData() throws {
        let blocker = FileManager.default.temporaryDirectory.appendingPathComponent("iwalk-app-log-blocker-\(UUID().uuidString)")
        try Data("preserve this file".utf8).write(to: blocker)
        try assertThrows { _ = try AppLogFile(directoryURL: blocker) }
        try assertEqual("preserve this file", String(contentsOf: blocker, encoding: .utf8))
    }

    /** Checks concurrent appends and maintenance leave a serial, readable file. */
    private static func testConcurrentOperationsAreSerializedByTheWriter() throws {
        let directory = try temporaryDirectory("iwalk-app-log-concurrent-swift-")
        let file = try AppLogFile(directoryURL: directory)
        let queue = DispatchQueue(label: "app-log-test.concurrent", attributes: .concurrent)
        let group = DispatchGroup()
        let errors = NSLock()
        var firstError: Error?
        for index in 0..<40 {
            group.enter()
            queue.async {
                defer { group.leave() }
                do {
                    _ = try file.append(batchId: "batch-\(index)", contents: "record-\(index)\n", maxBytes: 4096)
                } catch {
                    errors.lock()
                    firstError = firstError ?? error
                    errors.unlock()
                }
            }
        }
        group.wait()
        if let firstError { throw firstError }
        let contents = try String(contentsOf: directory.appendingPathComponent("iwalk.log"), encoding: .utf8)
        for index in 0..<40 {
            try assertTrue(contents.contains("record-\(index)\n"))
        }
        let maintenanceGroup = DispatchGroup()
        maintenanceGroup.enter()
        queue.async {
            defer { maintenanceGroup.leave() }
            do {
                _ = try file.prune(maxAgeMs: Double.greatestFiniteMagnitude)
            } catch {
                errors.lock()
                firstError = firstError ?? error
                errors.unlock()
            }
        }
        maintenanceGroup.enter()
        queue.async {
            defer { maintenanceGroup.leave() }
            do {
                try file.reset()
            } catch {
                errors.lock()
                firstError = firstError ?? error
                errors.unlock()
            }
        }
        maintenanceGroup.wait()
        if let firstError { throw firstError }
        try file.reset()
        try assertEqual("\n", String(contentsOf: directory.appendingPathComponent("iwalk.log"), encoding: .utf8))
    }

    /** Checks reset keeps the newline marker used by the legacy app writer. */
    private static func testResetWritesTheLegacyEmptyMarker() throws {
        let directory = try temporaryDirectory("iwalk-app-log-reset-swift-")
        let file = try AppLogFile(directoryURL: directory)
        _ = try file.append(batchId: "before-reset", contents: "existing entry\n", maxBytes: 1024)
        try file.reset()
        try assertEqual("\n", String(contentsOf: directory.appendingPathComponent("iwalk.log"), encoding: .utf8))
        _ = try file.append(batchId: "before-reset", contents: "after reset\n", maxBytes: 1024)
        try assertEqual("\nafter reset\n", String(contentsOf: directory.appendingPathComponent("iwalk.log"), encoding: .utf8))
    }

    /** Loads byte-exact hexadecimal cases shared with the Android regression runner. */
    private static func loadFixtures() throws -> [String: Data] {
        let url = URL(fileURLWithPath: "tests/fixtures/app-log-cases.json")
        let dictionary = try JSONSerialization.jsonObject(with: Data(contentsOf: url)) as! [String: String]
        return dictionary.mapValues { hex in
            var result = Data()
            var index = hex.startIndex
            while index < hex.endIndex {
                let next = hex.index(index, offsetBy: 2)
                result.append(UInt8(hex[index..<next], radix: 16)!)
                index = next
            }
            return result
        }
    }

    /** Creates an isolated app-log directory for one native test case. */
    private static func temporaryDirectory(_ prefix: String) throws -> URL {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(prefix + UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        return directory
    }

    /** Creates a test assertion error with a concise message. */
    private static func testError(_ message: String) -> NSError {
        NSError(domain: "AppLogFileTest", code: 1, userInfo: [NSLocalizedDescriptionKey: message])
    }

    /** Requires the expected value to equal the actual optional value. */
    private static func assertEqual<T: Equatable>(_ expected: T?, _ actual: T?) throws {
        guard expected == actual else {
            throw testError("Expected \(String(describing: expected)), got \(String(describing: actual))")
        }
    }

    /** Requires a test condition to be true. */
    private static func assertTrue(_ condition: Bool) throws {
        if !condition { throw testError("Expected true") }
    }

    /** Requires a test condition to be false. */
    private static func assertFalse(_ condition: Bool) throws {
        if condition { throw testError("Expected false") }
    }

    /** Requires a storage operation to propagate an injected failure. */
    private static func assertThrows(_ operation: () throws -> Void) throws {
        do {
            try operation()
        } catch {
            return
        }
        throw testError("Expected an I/O error")
    }

    /** Confirms failed operations remove their private staging files. */
    private static func assertNoStagingFiles(in directory: URL) throws {
        let files = try FileManager.default.contentsOfDirectory(atPath: directory.path)
        try assertFalse(files.contains { $0.hasPrefix("iwalk.log.") && $0.hasSuffix(".tmp") })
    }
}

package uk.co.workingedge.nativelogger;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Standalone native app-log regression checks run by tests/run-app-log-tests.sh. */
public final class AppLogFileTest {
    /** Prevents instances of this standalone test runner. */
    private AppLogFileTest() {}

    /** Runs the storage, rollover, pruning, failure and concurrency regression cases. */
    public static void main(String[] args) throws Exception {
        testUtf8SuffixStartsAtAWholeRecord();
        testCrlfSuffixKeepsLineEndings();
        testExactThresholdAndRepeatedRotationKeepHeadroom();
        testOversizedLegacyAndSingleLineRecordsStayCapped();
        testPruningRemovesExpiredMessagesAndTheirContinuationLines();
        testAppendAndRotationFailuresPreserveCommittedBytes();
        testAbandonedStagesAreRemovedOnOpen();
        testUnavailableStorageFailsWithoutReplacingExistingData();
        testConcurrentOperationsAreSerializedByTheWriter();
        testResetWritesTheLegacyEmptyMarker();
        System.out.println("Android app log tests passed");
    }

    /** Checks that a suffix cut inside a multi-byte character starts at a valid record. */
    private static void testUtf8SuffixStartsAtAWholeRecord() {
        byte[] bytes = fixture("utf8_boundary_input_hex");
        byte[] marker = fixture("utf8_boundary_marker_hex");
        int markerIndex = indexOf(bytes, marker);
        int start = AppLogFile.utf8LineStart(bytes, markerIndex + 1);
        assertArrayEquals(fixture("utf8_boundary_expected_hex"), slice(bytes, start));
    }

    /** Checks byte-exact UTF-8 suffix handling for CRLF-delimited content. */
    private static void testCrlfSuffixKeepsLineEndings() {
        byte[] bytes = fixture("crlf_boundary_input_hex");
        byte[] marker = fixture("crlf_boundary_marker_hex");
        int markerIndex = indexOf(bytes, marker);
        int start = AppLogFile.utf8LineStart(bytes, markerIndex + marker.length);
        assertArrayEquals(fixture("crlf_boundary_expected_hex"), slice(bytes, start));
    }

    /** Checks exact-cap appends, first rollover, retry deduplication and later headroom. */
    private static void testExactThresholdAndRepeatedRotationKeepHeadroom() throws Exception {
        File directory = Files.createTempDirectory("iwalk-app-log-java-").toFile();
        AppLogFile file = new AppLogFile(directory);
        AppLogFile.OperationResult exact = file.append("exact", "12345", 5);
        assertFalse(exact.rotated);
        assertEquals(5L, new File(directory, "iwalk.log").length());
        AppLogFile.OperationResult empty = file.append("empty", "", 5);
        assertEquals(0L, empty.bytesWritten);
        assertEquals(5L, new File(directory, "iwalk.log").length());

        String oldContents = "old-000\nold-001\nold-002\nold-003\nold-004\nold-005\nold-006\nold-007\nold-008\nold-009\n";
        file.append("batch-old", oldContents, 1000);
        AppLogFile.OperationResult rotated = file.append("batch-new", "new-record-000000000000000000000000000\n", 100);
        String contents = Files.readString(new File(directory, "iwalk.log").toPath(), StandardCharsets.UTF_8);
        AppLogFile.OperationResult duplicate = file.append("batch-new", "new-record-000000000000000000000000000\n", 100);

        assertTrue(rotated.rotated);
        assertEquals((long) "new-record-000000000000000000000000000\n".getBytes(StandardCharsets.UTF_8).length, duplicate.bytesWritten);
        assertTrue(new File(directory, "iwalk.log").length() <= 75);
        assertTrue(contents.endsWith("new-record-000000000000000000000000000\n"));
        assertFalse(contents.contains("old-000\n"));
        assertEquals(contents, Files.readString(new File(directory, "iwalk.log").toPath(), StandardCharsets.UTF_8));

        String nextRecord = "next-" + "y".repeat(55) + "\n";
        AppLogFile.OperationResult secondRotation = file.append("batch-next", nextRecord, 100);
        String repeatedContents = Files.readString(new File(directory, "iwalk.log").toPath(), StandardCharsets.UTF_8);
        assertTrue(secondRotation.rotated);
        assertTrue(new File(directory, "iwalk.log").length() <= 100);
        assertTrue(repeatedContents.endsWith(nextRecord));
    }

    /** Checks byte caps with an oversized legacy file and oversized single-line batches. */
    private static void testOversizedLegacyAndSingleLineRecordsStayCapped() throws Exception {
        File directory = Files.createTempDirectory("iwalk-app-log-oversize-java-").toFile();
        String oversized = "café".repeat(100);
        Files.writeString(new File(directory, "iwalk.log").toPath(), oversized, StandardCharsets.UTF_8);
        AppLogFile file = new AppLogFile(directory);
        AppLogFile.OperationResult result = file.append("oversized", "tail\n", 100);
        byte[] contents = Files.readAllBytes(new File(directory, "iwalk.log").toPath());
        assertEquals(5L, result.bytesWritten);
        assertTrue(contents.length <= 100);
        assertTrue(new String(contents, StandardCharsets.UTF_8).endsWith("tail\n"));
        assertTrue(isValidUtf8(contents));

        File terminatedLegacyDirectory = Files.createTempDirectory("iwalk-app-log-oversize-terminated-java-").toFile();
        Files.writeString(new File(terminatedLegacyDirectory, "iwalk.log").toPath(), "café".repeat(100) + "\n", StandardCharsets.UTF_8);
        AppLogFile terminatedLegacyFile = new AppLogFile(terminatedLegacyDirectory);
        terminatedLegacyFile.append("tail", "tail\n", 100);
        byte[] terminatedLegacy = Files.readAllBytes(new File(terminatedLegacyDirectory, "iwalk.log").toPath());
        assertTrue(terminatedLegacy.length <= 100);
        assertTrue(new String(terminatedLegacy, StandardCharsets.UTF_8).endsWith("tail\n"));
        assertTrue(isValidUtf8(terminatedLegacy));

        File incomingDirectory = Files.createTempDirectory("iwalk-app-log-long-input-java-").toFile();
        AppLogFile incomingFile = new AppLogFile(incomingDirectory);
        AppLogFile.OperationResult incomingResult = incomingFile.append("long-line", "x".repeat(500), 100);
        assertEquals(75L, incomingResult.bytesWritten);
        assertEquals(75L, new File(incomingDirectory, "iwalk.log").length());
        File terminatedDirectory = Files.createTempDirectory("iwalk-app-log-long-record-java-").toFile();
        AppLogFile terminatedFile = new AppLogFile(terminatedDirectory);
        AppLogFile.OperationResult terminatedResult = terminatedFile.append("long-record", "z".repeat(500) + "\n", 100);
        assertEquals(75L, terminatedResult.bytesWritten);
        assertEquals(75L, new File(terminatedDirectory, "iwalk.log").length());
        assertTrue(Files.readString(new File(terminatedDirectory, "iwalk.log").toPath(), StandardCharsets.UTF_8).endsWith("\n"));
    }

    /** Checks local-time timestamp pruning, malformed headers, continuations and CRLF. */
    private static void testPruningRemovesExpiredMessagesAndTheirContinuationLines() throws Exception {
        File directory = Files.createTempDirectory("iwalk-app-log-prune-java-").toFile();
        AppLogFile file = new AppLogFile(directory);
        TimeZone previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Auckland"));
        String oldTimestamp;
        String oldTwelveHourTimestamp;
        String recentTimestamp;
        try {
            oldTimestamp = new SimpleDateFormat("d/M/yyyy H:mm:ss", Locale.ROOT)
                .format(new Date(System.currentTimeMillis() - 4L * 24 * 60 * 60 * 1000));
            oldTwelveHourTimestamp = new SimpleDateFormat("d/M/yyyy h:mm:ss a", Locale.US)
                .format(new Date(System.currentTimeMillis() - 4L * 24 * 60 * 60 * 1000));
            recentTimestamp = new SimpleDateFormat("d/M/yyyy H:mm:ss", Locale.ROOT).format(new Date());
        } catch (Exception error) {
            TimeZone.setDefault(previousTimeZone);
            throw error;
        }
        try {
            String original = "[" + oldTimestamp + "] old message\r\nold detail\r\n" +
                "[" + oldTwelveHourTimestamp + "] old meridiem message\r\nold meridiem detail\r\n" +
                "[" + oldTimestamp + "] oversized old record " + "x".repeat(2 * 1024 * 1024) + "\r\n" +
                "[99/99/2026 02:03] malformed header\r\nmalformed detail\r\n" +
                "[" + recentTimestamp + "] recent message\r\nrecent detail\r\n";
            Files.writeString(new File(directory, "iwalk.log").toPath(), original, StandardCharsets.UTF_8);

            file.prune(2L * 24 * 60 * 60 * 1000);

            String contents = Files.readString(new File(directory, "iwalk.log").toPath(), StandardCharsets.UTF_8);
            assertFalse(contents.contains("old message"));
            assertFalse(contents.contains("old detail"));
            assertFalse(contents.contains("old meridiem"));
            assertFalse(contents.contains("oversized old record"));
            assertEquals("[99/99/2026 02:03] malformed header\r\nmalformed detail\r\n" +
                "[" + recentTimestamp + "] recent message\r\nrecent detail\r\n", contents);
        } finally {
            TimeZone.setDefault(previousTimeZone);
        }
    }

    /** Injects partial append and pre-rename failures and verifies committed bytes survive. */
    private static void testAppendAndRotationFailuresPreserveCommittedBytes() throws Exception {
        File appendDirectory = Files.createTempDirectory("iwalk-app-log-partial-java-").toFile();
        AppLogFile normal = new AppLogFile(appendDirectory);
        normal.append("seed", "committed\n", 1024);
        byte[] committed = Files.readAllBytes(new File(appendDirectory, "iwalk.log").toPath());
        AppLogFile partialWriter = new AppLogFile(appendDirectory, new AppLogFile.FileOperationHooks() {
            @Override
            public void afterAppendWrite() throws IOException {
                throw new IOException("injected partial append failure");
            }

            @Override
            public void beforeAtomicReplace() {}
        });
        assertThrows(() -> partialWriter.append("partial", "uncommitted", 1024));
        assertArrayEquals(committed, Files.readAllBytes(new File(appendDirectory, "iwalk.log").toPath()));

        File rotationDirectory = Files.createTempDirectory("iwalk-app-log-rename-java-").toFile();
        AppLogFile rotationWriter = new AppLogFile(rotationDirectory);
        rotationWriter.append("seed", "committed-old-record\n", 1024);
        byte[] beforeRotation = Files.readAllBytes(new File(rotationDirectory, "iwalk.log").toPath());
        AppLogFile failBeforeRename = new AppLogFile(rotationDirectory, new AppLogFile.FileOperationHooks() {
            @Override
            public void afterAppendWrite() {}

            @Override
            public void beforeAtomicReplace() throws IOException {
                throw new IOException("injected replacement failure");
            }
        });
        assertThrows(() -> failBeforeRename.append("rotate", "new-record-that-exceeds-cap\n", 20));
        assertArrayEquals(beforeRotation, Files.readAllBytes(new File(rotationDirectory, "iwalk.log").toPath()));
        assertNoStagingFiles(rotationDirectory);
    }

    /** Checks startup cleanup of abandoned stages and incomplete trailing records. */
    private static void testAbandonedStagesAreRemovedOnOpen() throws Exception {
        File directory = Files.createTempDirectory("iwalk-app-log-stale-java-").toFile();
        File abandoned = new File(directory, "iwalk.log.abandoned.tmp");
        Files.writeString(abandoned.toPath(), "partial stage", StandardCharsets.UTF_8);
        byte[] interrupted = "complete record\r\npartial UTF-8 ".getBytes(StandardCharsets.UTF_8);
        interrupted = java.util.Arrays.copyOf(interrupted, interrupted.length + 1);
        interrupted[interrupted.length - 1] = (byte) 0xC3;
        Files.write(new File(directory, "iwalk.log").toPath(), interrupted);
        new AppLogFile(directory);
        assertFalse(abandoned.exists());
        assertEquals("complete record\r\n", Files.readString(new File(directory, "iwalk.log").toPath(), StandardCharsets.UTF_8));

        File legacyDirectory = Files.createTempDirectory("iwalk-app-log-no-boundary-java-").toFile();
        Files.writeString(new File(legacyDirectory, "iwalk.log").toPath(), "legacy record", StandardCharsets.UTF_8);
        AppLogFile legacyFile = new AppLogFile(legacyDirectory);
        legacyFile.append("next", "next record\n", 1024);
        assertEquals("legacy record\nnext record\n", Files.readString(new File(legacyDirectory, "iwalk.log").toPath(), StandardCharsets.UTF_8));
    }

    /** Checks a storage setup failure leaves unrelated existing data untouched. */
    private static void testUnavailableStorageFailsWithoutReplacingExistingData() throws Exception {
        File blocker = Files.createTempFile("iwalk-app-log-blocker-java-", ".file").toFile();
        Files.writeString(blocker.toPath(), "preserve this file", StandardCharsets.UTF_8);
        assertThrows(() -> new AppLogFile(new File(blocker, "logs")));
        assertEquals("preserve this file", Files.readString(blocker.toPath(), StandardCharsets.UTF_8));
    }

    /** Checks concurrent appends and maintenance leave a serial, readable file. */
    private static void testConcurrentOperationsAreSerializedByTheWriter() throws Exception {
        File directory = Files.createTempDirectory("iwalk-app-log-concurrent-java-").toFile();
        AppLogFile file = new AppLogFile(directory);
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try {
            Future<?> first = executor.submit(() -> file.append("first", "first\n", 1024));
            Future<?> second = executor.submit(() -> file.append("second", "second\n", 1024));
            first.get();
            second.get();
            String contents = Files.readString(new File(directory, "iwalk.log").toPath(), StandardCharsets.UTF_8);
            assertTrue(contents.contains("first\n"));
            assertTrue(contents.contains("second\n"));
            Future<?> prune = executor.submit(() -> file.prune(Long.MAX_VALUE));
            Future<?> reset = executor.submit(() -> {
                file.reset();
                return null;
            });
            prune.get();
            reset.get();
            assertEquals("\n", Files.readString(new File(directory, "iwalk.log").toPath(), StandardCharsets.UTF_8));
        } finally {
            executor.shutdownNow();
        }
    }

    /** Checks reset retains the newline marker used by the legacy app writer. */
    private static void testResetWritesTheLegacyEmptyMarker() throws Exception {
        File directory = Files.createTempDirectory("iwalk-app-log-reset-java-").toFile();
        AppLogFile file = new AppLogFile(directory);
        file.append("before-reset", "existing entry\n", 1024);
        file.reset();
        assertEquals("\n", Files.readString(new File(directory, "iwalk.log").toPath(), StandardCharsets.UTF_8));
        file.append("before-reset", "after reset\n", 1024);
        assertEquals("\nafter reset\n", Files.readString(new File(directory, "iwalk.log").toPath(), StandardCharsets.UTF_8));
    }

    /** Fails with expected and actual values when a test expectation does not match. */
    private static void assertEquals(Object expected, Object actual) {
        if (!expected.equals(actual)) throw new AssertionError("Expected " + expected + " but got " + actual);
    }

    /** Loads a byte-exact hexadecimal case from the fixture shared with iOS tests. */
    private static byte[] fixture(String name) {
        try {
            String json = Files.readString(new File("tests/fixtures/app-log-cases.json").toPath(), StandardCharsets.UTF_8);
            Matcher matcher = Pattern.compile("\\\"" + Pattern.quote(name) + "\\\"\\s*:\\s*\\\"([0-9a-f]+)\\\"")
                .matcher(json);
            if (!matcher.find()) throw new AssertionError("Missing byte fixture " + name);
            String hex = matcher.group(1);
            byte[] bytes = new byte[hex.length() / 2];
            for (int index = 0; index < bytes.length; index++) {
                bytes[index] = (byte) Integer.parseInt(hex.substring(index * 2, index * 2 + 2), 16);
            }
            return bytes;
        } catch (IOException error) {
            throw new AssertionError("Unable to read app-log fixtures", error);
        }
    }

    /** Finds the first occurrence of a byte marker in a fixture. */
    private static int indexOf(byte[] data, byte[] search) {
        for (int start = 0; start <= data.length - search.length; start++) {
            boolean match = true;
            for (int index = 0; index < search.length; index++) {
                if (data[start + index] != search[index]) match = false;
            }
            if (match) return start;
        }
        throw new AssertionError("Fixture marker was not found");
    }

    /** Copies the suffix beginning at the requested byte boundary. */
    private static byte[] slice(byte[] data, int start) {
        byte[] result = new byte[data.length - start];
        System.arraycopy(data, start, result, 0, result.length);
        return result;
    }

    /** Verifies a byte suffix can be decoded without replacement characters. */
    private static boolean isValidUtf8(byte[] data) {
        try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(data));
            return true;
        } catch (CharacterCodingException error) {
            return false;
        }
    }

    /** Fails when the expected and actual byte sequences differ. */
    private static void assertArrayEquals(byte[] expected, byte[] actual) {
        if (!java.util.Arrays.equals(expected, actual)) throw new AssertionError("Byte arrays differ");
    }

    /** Confirms a failed operation cleaned its private staging file. */
    private static void assertNoStagingFiles(File directory) {
        File[] files = directory.listFiles((parent, name) -> name.startsWith("iwalk.log.") && name.endsWith(".tmp"));
        assertTrue(files != null && files.length == 0);
    }

    /** Requires an injected storage failure to propagate to its caller. */
    private static void assertThrows(ThrowingOperation operation) throws Exception {
        try {
            operation.run();
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Expected an IOException");
    }

    /** Test operation whose implementation may raise an I/O failure. */
    private interface ThrowingOperation {
        void run() throws Exception;
    }

    /** Requires a test condition to be true. */
    private static void assertTrue(boolean condition) {
        if (!condition) throw new AssertionError("Expected condition to be true");
    }

    /** Requires a test condition to be false. */
    private static void assertFalse(boolean condition) {
        if (condition) throw new AssertionError("Expected condition to be false");
    }
}

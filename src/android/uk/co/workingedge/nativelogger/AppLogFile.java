package uk.co.workingedge.nativelogger;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Serial app-log file operations that keep the existing Cordova log path and byte cap. */
final class AppLogFile {
    /** Retains 75 percent of the configured cap so the next batches have room to append. */
    private static final long ROTATION_TARGET_PERCENT = 75L;
    /** Denominator used to calculate the rotation watermark. */
    private static final long PERCENTAGE_BASE = 100L;
    /** Bounds memory used while copying and pruning app-log files. */
    private static final int COPY_BUFFER_BYTES = 16 * 1024;
    /** Bounds each line prefix; a valid app-log timestamp header is shorter than 40 ASCII bytes. */
    private static final int MAX_TIMESTAMP_HEADER_BYTES = 128;
    /** Byte values used to preserve the app log's existing line-ending convention. */
    private static final int CARRIAGE_RETURN = '\r';
    private static final int LINE_FEED = '\n';
    /** Bounds memory used to deduplicate acknowledgements after a bridge retry. */
    private static final int MAX_REMEMBERED_BATCHES = 1024;
    /** Recognises the date and local-time prefix written by the JavaScript app logger. */
    private static final Pattern TIMESTAMP_PREFIX = Pattern.compile(
        "^\\[(\\d{1,2})/(\\d{1,2})/(\\d{4})\\s+(\\d{1,2}):(\\d{2})(?::(\\d{2}))?\\s*(A\\.?M\\.?|P\\.?M\\.?)?\\]",
        Pattern.CASE_INSENSITIVE
    );
    /** Identifies invalid date headers that pruning must retain as independent messages. */
    private static final Pattern MALFORMED_TIMESTAMP_PREFIX = Pattern.compile("^\\[\\d{1,2}/\\d{1,2}/\\d{4}(?:\\s|])");

    /** Parent directory containing the app log and same-directory staging files. */
    private final File directory;
    /** Existing app-log path shared with Environment.File.getLogFilePath(false). */
    private final File currentFile;
    /** Injectable failure checkpoints used by native regression tests. */
    private final FileOperationHooks hooks;
    /** Recent acknowledgements that make an in-process batch retry idempotent. */
    private final Map<String, OperationResult> completedBatches = new LinkedHashMap<String, OperationResult>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, OperationResult> eldest) {
            return size() > MAX_REMEMBERED_BATCHES;
        }
    };

    /** Opens the app-log path and removes this writer's abandoned staging files. */
    AppLogFile(File directory) throws IOException {
        this(directory, FileOperationHooks.NONE);
    }

    /**
     * Opens the app-log path with optional failure checkpoints for deterministic I/O tests.
     * Production callers use the no-op checkpoints.
     */
    AppLogFile(File directory, FileOperationHooks hooks) throws IOException {
        this.directory = directory;
        this.hooks = hooks;
        currentFile = new File(directory, "iwalk.log");
        if (!directory.exists() && !directory.mkdirs()) {
            throw new IOException("Unable to create app log directory");
        }
        removeAbandonedStagingFiles();
        if (!currentFile.exists() && !currentFile.createNewFile()) {
            throw new IOException("Unable to create app log file");
        }
        recoverIncompleteTrailingRecord();
    }

    /** Appends a batch or atomically replaces the file with a recent suffix on overflow. */
    synchronized OperationResult append(String batchId, String contents, long maxBytes) throws IOException {
        OperationResult previous = completedBatches.get(batchId);
        if (previous != null) return previous;

        byte[] incoming = (contents == null ? "" : contents).getBytes(StandardCharsets.UTF_8);
        if (maxBytes <= 0) {
            replaceWithBytes(new byte[0]);
            OperationResult result = new OperationResult(0, true);
            completedBatches.put(batchId, result);
            return result;
        }

        long existingBytes = currentFile.length();
        byte[] appendContents = withRecordBoundary(incoming, existingBytes);
        if (existingBytes <= maxBytes && appendContents.length <= maxBytes - existingBytes) {
            appendAndSync(appendContents, existingBytes);
            OperationResult result = new OperationResult(incoming.length, false);
            completedBatches.put(batchId, result);
            return result;
        }

        long targetBytes = Math.max(1, percentageOf(maxBytes, ROTATION_TARGET_PERCENT));
        byte[] retainedIncoming = appendContents;
        long retainedIncomingBytes = appendContents.length;
        int retainedStart = 0;
        if (retainedIncomingBytes > targetBytes) {
            retainedStart = utf8LineStart(appendContents, (int) (retainedIncomingBytes - targetBytes));
            retainedIncoming = slice(appendContents, retainedStart, appendContents.length);
            retainedIncomingBytes = retainedIncoming.length;
        }

        long previousBytesToKeep = Math.max(0, targetBytes - retainedIncomingBytes);
        File stagedFile = createStagingFile();
        boolean replaced = false;
        try {
            try (FileOutputStream output = new FileOutputStream(stagedFile);
                 BufferedOutputStream bufferedOutput = new BufferedOutputStream(output)) {
                copyRecentSuffix(currentFile, previousBytesToKeep, bufferedOutput);
                bufferedOutput.write(retainedIncoming);
                bufferedOutput.flush();
                output.getFD().sync();
            }
            atomicReplace(stagedFile);
            replaced = true;
        } finally {
            if (!replaced) stagedFile.delete();
        }

        int inputStart = appendContents.length - incoming.length;
        long batchBytesWritten = Math.max(0, appendContents.length - Math.max(retainedStart, inputStart));
        OperationResult result = new OperationResult(batchBytesWritten, true);
        completedBatches.put(batchId, result);
        return result;
    }

    /** Removes old timestamped messages while preserving malformed entries and continuation lines. */
    synchronized long prune(long maxAgeMs) throws IOException {
        if (maxAgeMs < 0) throw new IllegalArgumentException("Maximum log age must be non-negative");
        if (!currentFile.exists() || currentFile.length() == 0) return currentFile.length();

        long cutoff = System.currentTimeMillis() - maxAgeMs;
        File stagedFile = createStagingFile();
        boolean removedAny = false;
        boolean replaced = false;
        try {
            try (BufferedInputStream reader = new BufferedInputStream(new FileInputStream(currentFile));
                 FileOutputStream output = new FileOutputStream(stagedFile);
                 BufferedOutputStream writer = new BufferedOutputStream(output)) {
                byte[] readBuffer = new byte[COPY_BUFFER_BYTES];
                ByteArrayOutputStream header = new ByteArrayOutputStream(MAX_TIMESTAMP_HEADER_BYTES);
                boolean keepCurrentMessage = true;
                boolean lineClassified = false;
                boolean keepCurrentLine = true;
                boolean lineHasBytes = false;
                boolean previousByteWasCarriageReturn = false;
                boolean previousLineWasKept = true;
                int readCount;
                while ((readCount = reader.read(readBuffer)) != -1) {
                    for (int index = 0; index < readCount; index++) {
                        int next = readBuffer[index] & 0xFF;
                        if (previousByteWasCarriageReturn && next == LINE_FEED) {
                            if (previousLineWasKept) writer.write(next);
                            previousByteWasCarriageReturn = false;
                            continue;
                        }
                        previousByteWasCarriageReturn = false;

                        if (next == CARRIAGE_RETURN || next == LINE_FEED) {
                            if (!lineClassified) {
                                keepCurrentMessage = shouldKeepMessageHeader(header.toByteArray(), cutoff, keepCurrentMessage);
                                keepCurrentLine = keepCurrentMessage;
                                if (keepCurrentLine) writer.write(header.toByteArray());
                            }
                            if (keepCurrentLine) {
                                writer.write(next);
                            } else {
                                removedAny = true;
                            }
                            previousLineWasKept = keepCurrentLine;
                            previousByteWasCarriageReturn = next == CARRIAGE_RETURN;
                            header.reset();
                            lineClassified = false;
                            keepCurrentLine = true;
                            lineHasBytes = false;
                            continue;
                        }

                        lineHasBytes = true;
                        if (!lineClassified) {
                            header.write(next);
                            boolean startsWithNonHeader = header.size() == 1 && next != '[';
                            if (startsWithNonHeader || next == ']' || header.size() >= MAX_TIMESTAMP_HEADER_BYTES) {
                                keepCurrentMessage = shouldKeepMessageHeader(header.toByteArray(), cutoff, keepCurrentMessage);
                                keepCurrentLine = keepCurrentMessage;
                                lineClassified = true;
                                if (keepCurrentLine) writer.write(header.toByteArray());
                            }
                        } else if (keepCurrentLine) {
                            writer.write(next);
                        }
                    }
                }

                if (lineHasBytes) {
                    if (!lineClassified) {
                        keepCurrentMessage = shouldKeepMessageHeader(header.toByteArray(), cutoff, keepCurrentMessage);
                        keepCurrentLine = keepCurrentMessage;
                        if (keepCurrentLine) writer.write(header.toByteArray());
                    }
                    if (!keepCurrentLine) removedAny = true;
                }
                writer.flush();
                output.getFD().sync();
            }

            if (removedAny) {
                atomicReplace(stagedFile);
                replaced = true;
            }
        } finally {
            if (!replaced) stagedFile.delete();
        }
        return currentFile.length();
    }

    /** Replaces the current log with the newline used by the legacy reset path. */
    synchronized void reset() throws IOException {
        replaceWithBytes(new byte[] {'\n'});
        completedBatches.clear();
    }

    /** Appends bytes in place and rolls back to the previous length if the write fails. */
    private void appendAndSync(byte[] contents, long originalLength) throws IOException {
        try (RandomAccessFile output = new RandomAccessFile(currentFile, "rw")) {
            output.seek(originalLength);
            output.write(contents);
            hooks.afterAppendWrite();
            output.getFD().sync();
        } catch (IOException error) {
            try (RandomAccessFile rollback = new RandomAccessFile(currentFile, "rw")) {
                rollback.setLength(originalLength);
                rollback.getFD().sync();
            } catch (IOException rollbackError) {
                error.addSuppressed(rollbackError);
            }
            throw error;
        }
    }

    /** Adds a record separator when legacy or recovered bytes lack a final line terminator. */
    private byte[] withRecordBoundary(byte[] incoming, long existingLength) throws IOException {
        if (incoming.length == 0 || existingLength == 0 || incoming[0] == CARRIAGE_RETURN || incoming[0] == LINE_FEED) {
            return incoming;
        }
        try (RandomAccessFile input = new RandomAccessFile(currentFile, "r")) {
            input.seek(existingLength - 1);
            int lastByte = input.read();
            if (lastByte == CARRIAGE_RETURN || lastByte == LINE_FEED) return incoming;
        }
        byte[] separated = new byte[incoming.length + 1];
        separated[0] = LINE_FEED;
        System.arraycopy(incoming, 0, separated, 1, incoming.length);
        return separated;
    }

    /** Publishes a complete replacement file while retaining the old file on failure. */
    private void replaceWithBytes(byte[] contents) throws IOException {
        File stagedFile = createStagingFile();
        boolean replaced = false;
        try {
            try (FileOutputStream output = new FileOutputStream(stagedFile)) {
                output.write(contents);
                output.getFD().sync();
            }
            atomicReplace(stagedFile);
            replaced = true;
        } finally {
            if (!replaced) stagedFile.delete();
        }
    }

    /** Creates a unique temporary file beside the committed app log. */
    private File createStagingFile() throws IOException {
        return File.createTempFile("iwalk.log.", ".tmp", directory);
    }

    /** Publishes synchronised staging bytes by replacing the committed path. */
    private void atomicReplace(File stagedFile) throws IOException {
        hooks.beforeAtomicReplace();
        if (!stagedFile.renameTo(currentFile)) {
            throw new IOException("Unable to atomically replace app log");
        }
    }

    /** Removes only staging files that use this writer's private filename pattern. */
    private void removeAbandonedStagingFiles() throws IOException {
        File[] staleFiles = directory.listFiles((parent, name) ->
            name.startsWith("iwalk.log.") && name.endsWith(".tmp")
        );
        if (staleFiles == null) throw new IOException("Unable to inspect app log directory");
        for (File staleFile : staleFiles) {
            if (staleFile.isFile() && !staleFile.delete()) {
                throw new IOException("Unable to remove abandoned app log staging file");
            }
        }
    }

    /** Atomically discards an incomplete trailing record left by process termination. */
    private void recoverIncompleteTrailingRecord() throws IOException {
        long fileLength = currentFile.length();
        if (fileLength == 0) return;
        long retainedLength = -1;
        byte[] scanBuffer = new byte[COPY_BUFFER_BYTES];
        try (RandomAccessFile input = new RandomAccessFile(currentFile, "r")) {
            input.seek(fileLength - 1);
            int finalByte = input.read();
            if (finalByte == CARRIAGE_RETURN || finalByte == LINE_FEED) return;

            long scanEnd = fileLength;
            while (scanEnd > 0 && retainedLength < 0) {
                int count = (int) Math.min(scanBuffer.length, scanEnd);
                scanEnd -= count;
                input.seek(scanEnd);
                input.readFully(scanBuffer, 0, count);
                for (int index = count - 1; index >= 0; index--) {
                    if (scanBuffer[index] == CARRIAGE_RETURN || scanBuffer[index] == LINE_FEED) {
                        retainedLength = scanEnd + index + 1;
                        break;
                    }
                }
            }
        }
        if (retainedLength < 0 || retainedLength == fileLength) return;

        File stagedFile = createStagingFile();
        boolean replaced = false;
        try {
            try (FileInputStream input = new FileInputStream(currentFile);
                 FileOutputStream output = new FileOutputStream(stagedFile)) {
                byte[] buffer = new byte[COPY_BUFFER_BYTES];
                long remaining = retainedLength;
                while (remaining > 0) {
                    int count = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                    if (count < 0) throw new IOException("Unable to recover app log's last complete record");
                    output.write(buffer, 0, count);
                    remaining -= count;
                }
                output.getFD().sync();
            }
            atomicReplace(stagedFile);
            replaced = true;
        } finally {
            if (!replaced) stagedFile.delete();
        }
    }

    /** Calculates a percentage without overflowing for a large configured cap. */
    private static long percentageOf(long value, long percentage) {
        return (value / PERCENTAGE_BASE) * percentage + (value % PERCENTAGE_BASE) * percentage / PERCENTAGE_BASE;
    }

    /** Copies the newest complete records that fit the requested suffix budget. */
    private static void copyRecentSuffix(File source, long bytesToKeep, BufferedOutputStream output) throws IOException {
        if (bytesToKeep <= 0 || !source.exists()) return;

        long fileLength = source.length();
        long start = Math.max(0, fileLength - bytesToKeep);
        if (start > 0) {
            try (RandomAccessFile seek = new RandomAccessFile(source, "r")) {
                long requestedStart = start;
                seek.seek(start);
                boolean foundNewline = false;
                byte[] scanBuffer = new byte[COPY_BUFFER_BYTES];
                while (seek.getFilePointer() < fileLength) {
                    long chunkStart = seek.getFilePointer();
                    int count = seek.read(scanBuffer);
                    if (count < 0) break;
                    for (int index = 0; index < count; index++) {
                        if (scanBuffer[index] == LINE_FEED) {
                            long candidateStart = chunkStart + index + 1;
                            if (candidateStart < fileLength) {
                                start = candidateStart;
                                foundNewline = true;
                            }
                            break;
                        }
                    }
                    if (foundNewline) break;
                }
                if (!foundNewline) {
                    // A single long record has no newline to align to; retain a valid UTF-8 suffix.
                    seek.seek(requestedStart);
                    while (seek.getFilePointer() < fileLength) {
                        int count = seek.read(scanBuffer);
                        if (count < 0) break;
                        int continuationBytes = 0;
                        while (continuationBytes < count && (scanBuffer[continuationBytes] & 0xC0) == 0x80) {
                            continuationBytes++;
                        }
                        start += continuationBytes;
                        if (continuationBytes < count) break;
                    }
                }
            }
        }

        try (FileInputStream input = new FileInputStream(source)) {
            skipFully(input, start);
            byte[] buffer = new byte[COPY_BUFFER_BYTES];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
        }
    }

    /** Advances an input stream to a byte offset even when skip makes no progress. */
    private static void skipFully(FileInputStream input, long bytes) throws IOException {
        long remaining = bytes;
        while (remaining > 0) {
            long skipped = input.skip(remaining);
            if (skipped == 0) {
                if (input.read() == -1) throw new IOException("Unable to seek to retained app log suffix");
                skipped = 1;
            }
            remaining -= skipped;
        }
    }

    /** Returns a UTF-8 suffix start aligned to a full line when one is available. */
    static int utf8LineStart(byte[] data, int requestedStart) {
        int start = Math.min(Math.max(requestedStart, 0), data.length);
        while (start < data.length && (data[start] & 0xC0) == 0x80) start++;
        for (int index = start; index < data.length; index++) {
            if (data[index] == '\n' && index + 1 < data.length) return index + 1;
        }
        return start;
    }

    /** I/O checkpoints for verifying rollback and atomic publication on native hosts. */
    interface FileOperationHooks {
        FileOperationHooks NONE = new FileOperationHooks() {
            @Override
            public void afterAppendWrite() {}

            @Override
            public void beforeAtomicReplace() {}
        };

        /** Runs after bytes are written but before they are synchronised to storage. */
        void afterAppendWrite() throws IOException;

        /** Runs after replacement staging and before publication. */
        void beforeAtomicReplace() throws IOException;
    }

    /** Copies a byte range selected by the UTF-8 suffix calculation. */
    private static byte[] slice(byte[] data, int start, int end) {
        byte[] result = new byte[Math.max(0, end - start)];
        System.arraycopy(data, start, result, 0, result.length);
        return result;
    }

    /** Parses a timestamp prefix in the device's local time zone. */
    private static Long parseTimestamp(String line) {
        Matcher match = TIMESTAMP_PREFIX.matcher(line);
        if (!match.find()) return null;
        int hour = Integer.parseInt(match.group(4));
        String meridiem = match.group(7);
        String pattern;
        if (meridiem != null) {
            String normalised = meridiem.replace(".", "").toUpperCase(Locale.ROOT);
            if (hour < 1 || hour > 12) return null;
            if (normalised.equals("AM") && hour == 12) hour = 0;
            if (normalised.equals("PM") && hour < 12) hour += 12;
            pattern = match.group(6) == null ? "d/M/yyyy H:mm" : "d/M/yyyy H:mm:ss";
        } else {
            if (hour > 23) return null;
            pattern = match.group(6) == null ? "d/M/yyyy H:mm" : "d/M/yyyy H:mm:ss";
        }

        String timestamp = match.group(1) + "/" + match.group(2) + "/" + match.group(3) + " " +
            hour + ":" + match.group(5) + (match.group(6) == null ? "" : ":" + match.group(6));
        SimpleDateFormat parser = new SimpleDateFormat(pattern, Locale.ROOT);
        parser.setLenient(false);
        try {
            Date parsed = parser.parse(timestamp);
            return parsed == null ? null : parsed.getTime();
        } catch (ParseException error) {
            return null;
        }
    }

    /** Applies timestamp retention to a bounded UTF-8 prefix and preserves continuation state. */
    private static boolean shouldKeepMessageHeader(byte[] header, long cutoff, boolean currentMessageIsKept) {
        String linePrefix = new String(header, StandardCharsets.UTF_8);
        Long timestamp = parseTimestamp(linePrefix);
        if (timestamp != null) return timestamp >= cutoff;
        if (MALFORMED_TIMESTAMP_PREFIX.matcher(linePrefix).find()) return true;
        return currentMessageIsKept;
    }

    /** Metadata returned after an append has been committed. */
    static final class OperationResult {
        /** UTF-8 bytes from the submitted batch retained in the committed file. */
        final long bytesWritten;
        /** Whether the operation replaced the file to enforce its configured cap. */
        final boolean rotated;

        /** Creates an immutable app-log operation result. */
        OperationResult(long bytesWritten, boolean rotated) {
            this.bytesWritten = bytesWritten;
            this.rotated = rotated;
        }

        /** Builds the metadata-only result sent through the Cordova bridge. */
        Map<String, Object> toMap() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("bytesWritten", bytesWritten);
            result.put("rotated", rotated);
            return result;
        }
    }
}

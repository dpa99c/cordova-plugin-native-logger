package uk.co.workingedge.nativelogger;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.apache.cordova.CallbackContext;
import org.apache.cordova.CordovaPlugin;
import org.apache.cordova.PluginResult;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

public class NativeLoggerPlugin extends CordovaPlugin implements NativeLogcatReader.Listener {
    private static final String TAG = "NativeLogger";
    private static final long HEARTBEAT_INTERVAL_MS = 30_000L;
    private static final int MAX_RECENT_LINES = 4096;
    /** Defensive payload ceiling, eight times the app's planned 32 KiB bridge batch size. */
    private static final int MAX_APP_LOG_PAYLOAD_BYTES = 256 * 1024;
    private static final String[] NEVER_FORWARD_TAGS = {"NativeLogger", "chromium", "Console"};
    /** Keeps app-log file mutations ordered independently of log capture and SQLite. */
    private static final ExecutorService APP_LOG_EXECUTOR = Executors.newSingleThreadExecutor();
    /** Serialises lazy access to the process-wide writer for the fixed app-log path. */
    private static final Object APP_LOG_FILE_LOCK = new Object();
    private static AppLogFile appLogFile;

    private final Object stateLock = new Object();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    /** Serialises capture start, stop, WebView reset and teardown transitions. */
    private final ExecutorService captureLifecycleExecutor = Executors.newSingleThreadExecutor();
    private final Runnable heartbeat = new Runnable() {
        @Override
        public void run() {
            captureLifecycleExecutor.execute(() -> {
                SessionTracker activeSession = session;
                if (activeSession != null) {
                    try {
                        activeSession.heartbeat("active".equals(appState));
                    } catch (IOException | JSONException exception) {
                        Log.e(TAG, "Failed to persist session heartbeat", exception);
                    }
                }
                if (running) mainHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS);
            });
        }
    };

    private volatile boolean running;
    private boolean starting;
    private volatile String appState = "active";
    private JSONObject options;
    private String fileIncludeAllMinLevel = "F";
    private int fileMaxMessageLength;
    private JSONArray fileIncludeTags;
    private JSONArray fileExcludeTags;
    private LogFile logFile;
    private SessionTracker session;
    private NativeLogcatReader reader;
    private CallbackContext eventCallback;
    private String pendingSessionMarker;
    private String persistedResumeTimestamp;
    private volatile String latestResumeTimestamp;
    private final LinkedHashMap<String, Boolean> recentLines = new LinkedHashMap<>();

    @Override
    protected void pluginInitialize() {
        installUncaughtExceptionHandler();
    }

    @Override
    public boolean execute(String action, org.json.JSONArray args, CallbackContext callback) {
        if ("getCapabilities".equals(action)) {
            try {
                callback.success(capabilities());
            } catch (JSONException exception) {
                sendError(callback, "CAPABILITIES_FAILED", exception.getMessage());
            }
            return true;
        }

        if ("appendAppLog".equals(action) || "pruneAppLog".equals(action) || "resetAppLog".equals(action)) {
            APP_LOG_EXECUTOR.execute(() -> executeAppLogAction(action, args, callback));
            return true;
        }

        if ("start".equals(action)) {
            JSONObject startOptions = args.optJSONObject(0);
            captureLifecycleExecutor.execute(() -> start(startOptions, callback));
            return true;
        }

        captureLifecycleExecutor.execute(() -> executeActiveAction(action, args, callback));
        return true;
    }

    /** Runs one bounded app-log operation on the dedicated serial writer. */
    private void executeAppLogAction(String action, JSONArray args, CallbackContext callback) {
        try {
            AppLogFile activeFile = getAppLogFile();
            if ("appendAppLog".equals(action)) {
                String batchId = args.optString(0, "");
                String contents = args.optString(1, "");
                long maxBytes = args.optLong(2, -1L);
                if (batchId.isEmpty() || maxBytes < 0 ||
                    contents.getBytes(StandardCharsets.UTF_8).length > MAX_APP_LOG_PAYLOAD_BYTES) {
                    sendError(callback, "INVALID_APP_LOG_BATCH", "App log batch ID, size limit or payload is invalid");
                    return;
                }
                callback.success(new JSONObject(activeFile.append(batchId, contents, maxBytes).toMap()));
            } else if ("pruneAppLog".equals(action)) {
                long maxAgeMs = args.optLong(0, -1L);
                if (maxAgeMs < 0) {
                    sendError(callback, "INVALID_APP_LOG_AGE", "Maximum app log age must be non-negative");
                    return;
                }
                activeFile.prune(maxAgeMs);
                callback.success();
            } else if ("resetAppLog".equals(action)) {
                activeFile.reset();
                callback.success();
            } else {
                sendError(callback, "INVALID_APP_LOG_ACTION", "Unknown app log action");
            }
        } catch (Exception exception) {
            sendError(callback, "APP_LOG_OPERATION_FAILED", exception.getMessage());
        }
    }

    /** Returns the process-wide writer for the existing Cordova app-log file. */
    private AppLogFile getAppLogFile() throws IOException {
        synchronized (APP_LOG_FILE_LOCK) {
            if (appLogFile == null) {
                // cordova.file.dataDirectory resolves to the app's files directory on Android.
                appLogFile = new AppLogFile(cordova.getContext().getFilesDir());
            }
            return appLogFile;
        }
    }

    private void start(JSONObject requestedOptions, CallbackContext callback) {
        synchronized (stateLock) {
            if (running || starting) {
                sendError(callback, "ALREADY_STARTED", "Native logger is already started");
                return;
            }
            starting = true;
        }

        JSONObject startOptions = requestedOptions == null ? new JSONObject() : requestedOptions;
        String minimumLevel = startOptions.optString("minLevel", "D");
        String includeAllMinimumLevel = startOptions.optString("includeAllMinLevel", "F");
        JSONObject forward = startOptions.optJSONObject("forward");
        String forwardMinimumLevel = forward == null ? "W" : forward.optString("minLevel", "W");
        Integer maxMessageLength = LogLine.maxMessageLength(startOptions.opt("maxMessageLength"));
        if (LogLine.rank(minimumLevel) < 0 ||
            LogLine.rank(forwardMinimumLevel) < 0 ||
            LogLine.rank(includeAllMinimumLevel) < 0 ||
            maxMessageLength == null) {
            synchronized (stateLock) {
                starting = false;
            }
            sendError(
                callback,
                "INVALID_OPTIONS",
                "minLevel, forward.minLevel and includeAllMinLevel must be V, D, I, W, E or F; " +
                    "maxMessageLength must be a non-negative integer"
            );
            return;
        }

        LogFile openedLog = null;
        SessionTracker openedSession = null;
        try {
            Context context = cordova.getContext().getApplicationContext();
            openedLog = LogFile.open(context, startOptions);
            String resumeTimestamp = openedLog.lastTimestamp();
            openedSession = SessionTracker.begin(context);
            String sessionMarker = openedSession.wasActivityRecreated()
                ? openedSession.describeActivityRecreation()
                : null;
            if (sessionMarker == null) {
                openedLog.writeSessionMarker(openedSession.describeStart());
            }
            NativeLogcatReader openedReader = new NativeLogcatReader(
                this,
                sessionMarker != null
            );

            synchronized (stateLock) {
                options = startOptions;
                fileIncludeAllMinLevel = includeAllMinimumLevel;
                fileMaxMessageLength = maxMessageLength;
                fileIncludeTags = startOptions.optJSONArray("includeTags");
                fileExcludeTags = startOptions.optJSONArray("excludeTags");
                logFile = openedLog;
                session = openedSession;
                eventCallback = callback;
                pendingSessionMarker = sessionMarker;
                reader = openedReader;
                persistedResumeTimestamp = resumeTimestamp;
                latestResumeTimestamp = resumeTimestamp;
                recentLines.clear();
                starting = false;
                running = true;
            }

            try {
                recordSystemExitReasons(context, openedSession);
            } catch (IOException | JSONException exception) {
                Log.e(TAG, "Failed to record system process exit reasons", exception);
                sendStatus("exit-reasons-failed", exception.getMessage(), true);
            }
            mainHandler.removeCallbacks(heartbeat);
            mainHandler.postDelayed(heartbeat, HEARTBEAT_INTERVAL_MS);
            sendStatus("started", null, true);
            openedReader.start();
        } catch (IOException | JSONException exception) {
            synchronized (stateLock) {
                starting = false;
                running = false;
                eventCallback = null;
                pendingSessionMarker = null;
                logFile = null;
                session = null;
                options = null;
                fileIncludeAllMinLevel = "F";
                fileMaxMessageLength = 0;
                fileIncludeTags = null;
                fileExcludeTags = null;
            }
            if (openedLog != null) {
                try {
                    openedLog.close();
                } catch (IOException closeException) {
                    Log.e(TAG, "Failed to close native log after startup failure", closeException);
                }
            }
            if (openedSession != null) {
                try {
                    openedSession.markCleanExit();
                } catch (IOException | JSONException closeException) {
                    Log.e(TAG, "Failed to close session after startup failure", closeException);
                }
            }
            sendError(callback, "START_FAILED", exception.getMessage());
        }
    }

    private void executeActiveAction(String action, org.json.JSONArray args, CallbackContext callback) {
        if ("stop".equals(action)) {
            stop(callback, true);
            return;
        }
        if (!running) {
            sendError(callback, "NOT_STARTED", "Native logger is not started");
            return;
        }

        try {
            if ("flush".equals(action)) {
                logFile.flush();
                callback.success();
            } else if ("resetLogFile".equals(action)) {
                logFile.reset();
                callback.success();
            } else if ("pruneLogFile".equals(action)) {
                JSONObject activeOptions = options == null ? new JSONObject() : options;
                long maxAgeMs = args.optLong(
                    0,
                    activeOptions.optLong("maxAgeMs", LogFile.DEFAULT_MAX_AGE_MS)
                );
                logFile.prune(maxAgeMs);
                callback.success();
            } else if ("getExitReasons".equals(action)) {
                recordSystemExitReasons(cordova.getContext(), session);
                callback.success(session.exitReasons(args.optLong(0, 0L)));
            } else if ("getDiagnostics".equals(action)) {
                callback.success(DeviceDiagnostics.snapshot(cordova.getContext(), appState));
            } else if ("exportLog".equals(action)) {
                callback.success(logFile.exportTo(cordova.getContext().getCacheDir()));
            } else {
                sendError(callback, "INVALID_ACTION", "Unknown NativeLogger action: " + action);
            }
        } catch (IOException | JSONException exception) {
            sendError(callback, "OPERATION_FAILED", exception.getMessage());
        }
    }

    private void stop(CallbackContext callback, boolean sendStoppedEvent) {
        synchronized (stateLock) {
            if (!running) {
                sendError(callback, "NOT_STARTED", "Native logger is not started");
                return;
            }
            running = false;
            pendingSessionMarker = null;
        }

        mainHandler.removeCallbacks(heartbeat);
        NativeLogcatReader activeReader = reader;
        reader = null;
        if (activeReader != null) {
            activeReader.stopAndJoin();
        }

        IOException stopFailure = null;
        LogFile activeLog = logFile;
        if (activeLog != null) {
            try {
                activeLog.flush();
            } catch (IOException exception) {
                stopFailure = exception;
            }
            try {
                activeLog.close();
            } catch (IOException exception) {
                if (stopFailure == null) {
                    stopFailure = exception;
                }
            }
        }

        SessionTracker activeSession = session;
        if (activeSession != null) {
            try {
                activeSession.markCleanExit();
            } catch (IOException | JSONException exception) {
                if (stopFailure == null) {
                    stopFailure = new IOException(exception);
                }
            }
        }

        logFile = null;
        session = null;
        options = null;
        fileIncludeAllMinLevel = "F";
        fileIncludeTags = null;
        fileExcludeTags = null;
        persistedResumeTimestamp = null;
        latestResumeTimestamp = null;
        recentLines.clear();

        if (stopFailure != null) {
            Log.e(TAG, "Failed to stop native logger cleanly", stopFailure);
            sendError(callback, "STOP_FAILED", stopFailure.getMessage());
            closeEventCallback();
            return;
        }

        if (sendStoppedEvent) {
            sendStatus("stopped", null, false);
        } else {
            closeEventCallback();
        }
        logFile = null;
        callback.success();
    }

    private void closeEventCallback() {
        synchronized (stateLock) {
            eventCallback = null;
        }
    }

    @Override
    public String resumeTimestamp() {
        return latestResumeTimestamp;
    }

    @Override
    public void onBacklogFlushed(String timestamp) {
        updateResumeTimestamp(timestamp);
        String marker;
        LogFile activeLog;
        synchronized (stateLock) {
            if (!running || pendingSessionMarker == null) {
                return;
            }
            marker = pendingSessionMarker;
            pendingSessionMarker = null;
            activeLog = logFile;
        }
        if (activeLog == null) {
            IOException exception = new IOException("Native log is unavailable after backlog flush");
            Log.e(TAG, "Failed to write activity recreation marker", exception);
            sendStatus("write-failed", exception.getMessage(), true);
            return;
        }
        try {
            activeLog.writeSessionMarker(marker);
        } catch (IOException exception) {
            Log.e(TAG, "Failed to write activity recreation marker", exception);
            sendStatus("write-failed", exception.getMessage(), true);
        }
    }

    @Override
    public void onLine(String line) {
        if (!running) {
            return;
        }
        LogLine entry = LogLine.parse(line);
        if (entry == null) {
            return;
        }
        String resumeTimestamp = persistedResumeTimestamp;
        if (resumeTimestamp != null && entry.timestamp.compareTo(resumeTimestamp) <= 0) {
            return;
        }
        if (LogLine.rank(entry.level) < LogLine.rank(options.optString("minLevel", "D"))) {
            updateResumeTimestamp(entry.timestamp);
            return;
        }
        if (!shouldWrite(
            entry,
            fileIncludeAllMinLevel,
            fileIncludeTags,
            fileExcludeTags
        )) {
            updateResumeTimestamp(entry.timestamp);
            return;
        }
        if (recentLines.containsKey(line)) {
            updateResumeTimestamp(entry.timestamp);
            return;
        }
        try {
            logFile.append(LogLine.truncateLineMessage(line, fileMaxMessageLength));
            recentLines.put(line, Boolean.TRUE);
            if (recentLines.size() > MAX_RECENT_LINES) {
                recentLines.remove(recentLines.keySet().iterator().next());
            }
            updateResumeTimestamp(entry.timestamp);
        } catch (IOException exception) {
            Log.e(TAG, "Failed to append native log entry", exception);
            sendStatus("write-failed", exception.getMessage(), true);
            return;
        }
        if (shouldForward(entry)) {
            try {
                sendEvent(entry.toJson(), true);
            } catch (JSONException exception) {
                Log.e(TAG, "Failed to encode native log entry", exception);
            }
        }
    }

    private void updateResumeTimestamp(String timestamp) {
        String latestTimestamp = latestResumeTimestamp;
        if (latestTimestamp == null || timestamp.compareTo(latestTimestamp) > 0) {
            latestResumeTimestamp = timestamp;
        }
    }

    @Override
    public void onStatus(String status, String message) {
        sendStatus(status, message, true);
    }

    private boolean shouldForward(LogLine entry) {
        for (String tag : NEVER_FORWARD_TAGS) {
            if (tag.equals(entry.tag)) {
                return false;
            }
        }
        JSONObject forward = options.optJSONObject("forward");
        String minimum = forward == null ? "W" : forward.optString("minLevel", "W");
        if (LogLine.rank(entry.level) < LogLine.rank(minimum)) {
            return false;
        }
        JSONArray excluded = forward == null ? null : forward.optJSONArray("excludeTags");
        if (matchesTag(entry.tag, excluded)) {
            return false;
        }
        JSONArray included = forward == null ? null : forward.optJSONArray("tags");
        return included == null || included.length() == 0 || matchesTag(entry.tag, included);
    }

    private static boolean shouldWrite(
        LogLine entry,
        String includeAllMinimumLevel,
        JSONArray included,
        JSONArray excluded
    ) {
        if (matchesTag(entry.tag, excluded)) {
            return false;
        }
        if (LogLine.rank(entry.level) >= LogLine.rank(includeAllMinimumLevel)) {
            return true;
        }
        return included == null || included.length() == 0 || matchesTag(entry.tag, included);
    }

    private static boolean matchesTag(String tag, JSONArray tags) {
        if (tags == null) {
            return false;
        }
        for (int index = 0; index < tags.length(); index++) {
            Object value = tags.opt(index);
            if (!(value instanceof String)) {
                continue;
            }
            String filter = (String) value;
            if (filter.indexOf('*') >= 0 ? matchesWildcard(tag, filter) :
                tag.equals(filter) || tag.startsWith(filter + "/") || tag.startsWith(filter + ":")) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesWildcard(String value, String pattern) {
        int valueIndex = 0;
        int patternIndex = 0;
        int lastWildcardIndex = -1;
        int valueAfterWildcard = -1;

        while (valueIndex < value.length()) {
            if (patternIndex < pattern.length() && pattern.charAt(patternIndex) == '*') {
                lastWildcardIndex = patternIndex++;
                valueAfterWildcard = valueIndex;
            } else if (patternIndex < pattern.length() && pattern.charAt(patternIndex) == value.charAt(valueIndex)) {
                patternIndex++;
                valueIndex++;
            } else if (lastWildcardIndex >= 0) {
                patternIndex = lastWildcardIndex + 1;
                valueIndex = ++valueAfterWildcard;
            } else {
                return false;
            }
        }
        while (patternIndex < pattern.length() && pattern.charAt(patternIndex) == '*') {
            patternIndex++;
        }
        return patternIndex == pattern.length();
    }

    private void sendStatus(String status, String message, boolean keepCallback) {
        try {
            JSONObject event = new JSONObject()
                .put("type", "status")
                .put("status", status);
            if ("started".equals(status)) {
                event.put("capabilities", capabilities());
                event.put("ignoredOptions", ignoredOptions());
            }
            if (message != null) {
                event.put("message", message);
            }
            sendEvent(event, keepCallback);
        } catch (JSONException exception) {
            Log.e(TAG, "Failed to encode native logger status", exception);
        }
    }

    private void sendEvent(JSONObject event, boolean keepCallback) {
        CallbackContext callback = eventCallback;
        if (callback == null) {
            return;
        }
        PluginResult result = new PluginResult(PluginResult.Status.OK, event);
        result.setKeepCallback(keepCallback);
        callback.sendPluginResult(result);
        if (!keepCallback) {
            closeEventCallback();
        }
    }

    private static JSONObject capabilities() throws JSONException {
        return new JSONObject()
            .put("platform", "android")
            .put("appLog", true)
            .put("liveCapture", "stream")
            .put("previousProcessLogs", true)
            .put("exitReasons", Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ? "system" : "inferred")
            .put("crashReports", "logcat")
            .put("stdio", false);
    }

    private JSONArray ignoredOptions() {
        JSONArray ignored = new JSONArray();
        JSONObject ios = options.optJSONObject("ios");
        if (ios != null && ios.length() > 0) {
            ignored.put("ios.*");
        }
        return ignored;
    }

    private void recordSystemExitReasons(Context context, SessionTracker activeSession)
        throws IOException, JSONException {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || activeSession == null) {
            return;
        }
        ActivityManager activityManager =
            (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (activityManager == null) {
            return;
        }
        List<ApplicationExitInfo> exits = activityManager.getHistoricalProcessExitReasons(
            context.getPackageName(),
            0,
            0
        );
        for (ApplicationExitInfo exit : exits) {
            JSONObject details = new JSONObject()
                .put("pss", exit.getPss())
                .put("rss", exit.getRss())
                .put("importance", exit.getImportance());
            activeSession.recordExit(new JSONObject()
                .put("timestamp", exit.getTimestamp())
                .put("pid", exit.getPid())
                .put("reason", exitReason(exit.getReason()))
                .put("description", exit.getDescription() == null ? "" : exit.getDescription())
                .put("source", "system")
                .put("details", details));
        }
    }

    private static String exitReason(int reason) {
        if (reason == ApplicationExitInfo.REASON_EXIT_SELF) return "exit-self";
        if (reason == ApplicationExitInfo.REASON_SIGNALED) return "signalled";
        if (reason == ApplicationExitInfo.REASON_LOW_MEMORY) return "low-memory";
        if (reason == ApplicationExitInfo.REASON_CRASH) return "crash";
        if (reason == ApplicationExitInfo.REASON_CRASH_NATIVE) return "native-crash";
        if (reason == ApplicationExitInfo.REASON_ANR) return "anr";
        if (reason == ApplicationExitInfo.REASON_INITIALIZATION_FAILURE) return "initialization-failure";
        if (reason == ApplicationExitInfo.REASON_PERMISSION_CHANGE) return "permission-change";
        if (reason == ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE) return "resource-limit";
        if (reason == ApplicationExitInfo.REASON_USER_REQUESTED) return "user-requested";
        if (reason == ApplicationExitInfo.REASON_USER_STOPPED) return "user-stopped";
        if (reason == ApplicationExitInfo.REASON_DEPENDENCY_DIED) return "dependency-died";
        if (reason == ApplicationExitInfo.REASON_FREEZER) return "freezer";
        return "other";
    }

    private void setAppState(String state) {
        appState = state;
        captureLifecycleExecutor.execute(() -> {
            SessionTracker activeSession = session;
            if (activeSession != null) {
                try {
                    activeSession.heartbeat("active".equals(state));
                } catch (IOException | JSONException exception) {
                    Log.e(TAG, "Failed to persist app lifecycle state", exception);
                }
            }
            if ("background".equals(state) && logFile != null) {
                try {
                    logFile.flush();
                } catch (IOException exception) {
                    Log.e(TAG, "Failed to flush native log on pause", exception);
                }
            }
        });
    }

    @Override
    public void onPause(boolean multitasking) {
        setAppState("background");
        super.onPause(multitasking);
    }

    @Override
    public void onResume(boolean multitasking) {
        setAppState("active");
        super.onResume(multitasking);
    }

    /** Closes the outgoing document's capture before a replacement can start its own session. */
    @Override
    public void onReset() {
        captureLifecycleExecutor.execute(this::stopAndClose);
        super.onReset();
    }

    /** Waits for the serial capture queue before releasing resources during native teardown. */
    @Override
    public void onDestroy() {
        mainHandler.removeCallbacks(heartbeat);
        try {
            captureLifecycleExecutor.submit(this::stopAndClose).get();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            Log.e(TAG, "Interrupted while stopping native logger during teardown", exception);
        } catch (ExecutionException exception) {
            Log.e(TAG, "Failed to stop native logger during teardown", exception.getCause());
        } finally {
            captureLifecycleExecutor.shutdown();
        }
        super.onDestroy();
    }

    /** Detaches callbacks and closes capture resources while preserving the shared app log. */
    private void stopAndClose() {
        NativeLogcatReader activeReader;
        LogFile activeLog;
        SessionTracker activeSession;
        synchronized (stateLock) {
            running = false;
            starting = false;
            pendingSessionMarker = null;
            eventCallback = null;
            activeReader = reader;
            reader = null;
            activeLog = logFile;
            activeSession = session;
        }
        mainHandler.removeCallbacks(heartbeat);
        if (activeReader != null) {
            activeReader.stopAndJoin();
        }

        synchronized (stateLock) {
            logFile = null;
            session = null;
            options = null;
            fileIncludeAllMinLevel = "F";
            fileMaxMessageLength = 0;
            fileIncludeTags = null;
            fileExcludeTags = null;
            persistedResumeTimestamp = null;
            latestResumeTimestamp = null;
            recentLines.clear();
        }

        IOException stopFailure = null;
        if (activeLog != null) {
            try {
                activeLog.flush();
            } catch (IOException exception) {
                stopFailure = exception;
            }
            try {
                activeLog.close();
            } catch (IOException exception) {
                if (stopFailure == null) stopFailure = exception;
            }
        }
        if (activeSession != null) {
            try {
                activeSession.markCleanExit();
            } catch (IOException | JSONException exception) {
                if (stopFailure == null) stopFailure = new IOException(exception);
            }
        }
        if (stopFailure != null) Log.e(TAG, "Failed to stop native logger cleanly", stopFailure);
    }

    private void installUncaughtExceptionHandler() {
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            if (logFile != null) {
                try {
                    logFile.flush();
                } catch (IOException exception) {
                    Log.e(TAG, "Failed to flush native log before crash", exception);
                }
            }
            if (previous != null) {
                previous.uncaughtException(thread, error);
            } else {
                thread.getThreadGroup().uncaughtException(thread, error);
            }
        });
    }

    private static void sendError(CallbackContext callback, String code, String message) {
        JSONObject error = new JSONObject();
        try {
            error.put("code", code);
            error.put("message", message == null ? code : message);
        } catch (JSONException exception) {
            callback.error(code);
            return;
        }
        callback.sendPluginResult(new PluginResult(PluginResult.Status.ERROR, error));
    }
}

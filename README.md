# Cordova Native Logger

Captures native logs emitted by the current app process on Android and iOS. The plugin is intended for debug builds and tester/staff diagnostics, not general-user telemetry.

## API

The API is exposed as `cordova.plugins.nativeLogger`. Wait for `deviceready` before calling it:

```js
document.addEventListener('deviceready', function () {
  var nativeLogger = cordova.plugins.nativeLogger;
  nativeLogger.start({
    minLevel: 'D',
    maxAgeMs: 2 * 24 * 60 * 60 * 1000,
    maxFileSizeBytes: 5 * 1024 * 1024,
    maxMessageLength: 500,
    includeTags: ['LocalNotification', 'SpeechSynthesis', 'AndroidRuntime'],
    excludeTags: ['NativeTimers', 'TSLocationManager', 'chromium'],
    includeAllMinLevel: 'E',
    forward: {
      minLevel: 'W',
      tags: ['LocalNotification', 'SpeechSynthesis', 'AndroidRuntime'],
      excludeTags: ['NativeLogger', 'chromium', 'Console'],
    },
    ios: {
      pollIntervalMs: 5000,
      captureStdio: false,
    },
  }, function (event) {
    console.log('Native logger event:', event);
  }).then(function (capabilities) {
    console.log('Native capture running:', capabilities);
  });
});
```

Methods:

| Method | Result |
| --- | --- |
| `start(options, onEvent)` | Capabilities for the running capture |
| `stop()` | Stops capture and closes the log |
| `flush()` | Persists pending entries |
| `resetLogFile()` | Clears the current and rotated native text logs |
| `pruneLogFile(maxAgeMs)` | Removes native log entries older than the supplied age in milliseconds |
| `appendAppLog(batchId, contents, maxBytes)` | Appends one app-log batch and applies the configured byte cap |
| `pruneAppLog(maxAgeMs)` | Removes expired messages from the app log |
| `resetAppLog()` | Clears the app log |
| `getExitReasons(sinceMs)` | Exit records, oldest first |
| `getDiagnostics()` | Device-state snapshot with explicit unavailable fields |
| `exportLog()` | File URL of a private combined export |
| `getCapabilities()` | Platform capture capabilities |

`start()` rejects with code `ALREADY_STARTED` if capture is already running. Operations that require active capture reject with `NOT_STARTED`. Events have `type: 'entry'` or `type: 'status'`; log entries use levels `V`, `D`, `I`, `W`, `E` or `F`.

### App-log file operations

The app-log methods are available independently of `start()` and are advertised by the `appLog` field returned from `getCapabilities()` and `start()`. They operate only on the existing app-log file: Android uses the app's private files directory and iOS uses Documents. They do not read or write `native.log`.

Append, prune and reset requests share one process-wide serial queue, separate from native capture and SQLite. A successful promise resolves after the file operation completes. `appendAppLog` accepts a non-empty batch ID, a non-negative byte cap and at most 256 KiB of UTF-8 input. It returns `{ bytesWritten, rotated }`; pruning and reset resolve with no payload. A zero cap clears the file. On overflow, the writer stages a same-directory replacement containing a recent suffix and targets 75 percent of the configured cap, leaving headroom for following appends. UTF-8 characters are kept intact when a byte cut falls inside a character.

Batch IDs make retries idempotent while the current process retains the most recent 1,024 acknowledgements. Reset clears this cache. The cache is in memory and does not survive process termination, so callers must treat an interrupted operation without an acknowledgement as ambiguous. Failed staged replacements leave the last committed file in place. File-operation errors reject the promise with a native error code.

The top-level `includeTags`, `excludeTags`, and `includeAllMinLevel` options filter entries written to the native files. `excludeTags` always takes precedence; entries at or above `includeAllMinLevel` are otherwise included even when their tag is not in `includeTags`. The threshold defaults to `F`, and an absent or empty `includeTags` list allows all tags. Non-string tag entries are ignored. Patterns containing `*` match the whole tag as a glob; patterns without `*` match the exact tag or a tag followed by `/` or `:`.

The `forward.*` options only filter entries forwarded to the JavaScript callback and app log. They do not control file contents; forwarded entries are always a subset of entries written to the native file.

`maxMessageLength` limits the message portion of entries written to native files. It must be a non-negative integer; `0` or omission disables truncation. Longer messages are shortened to the configured character count and suffixed with `… [+n chars]`. Forwarded entries are not truncated, so the app log retains the full detail.

Inferred `getExitReasons()` records include `debuggerAttached` when the exited session recorded whether a debugger was connected. It is `null` when the platform could not determine the state and may be absent on records created by older plugin versions.

## Platform behaviour and limits

- Android streams the app's accessible logcat entries to private app files. It can recover previous-process lines still retained by the shared log buffer and uses system exit records on Android 11+. Recovery is best-effort because the buffer may wrap. The plugin never clears it. An allowlist, level threshold and exclude list can limit file content.
- iOS polls `OSLogStore` for the current process and writes each batch to private Application Support storage. It cannot read other processes or recover entries not persisted before process termination. Session inference and MetricKit add context but cannot remove that limitation. The same file filters apply to OSLog and captured stdio entries.
- Neither platform can read OS services or the isolated WebView renderer. Forwarded events exclude the plugin's own tag and WebView console output to prevent a feedback loop.
- iOS `captureStdio` is disabled by default. It should only be enabled when a required component logs through `print`/`printf`, and not under Xcode's `OS_ACTIVITY_DT_MODE`.
- Native logs may contain identifiers, URLs or tokens. Keep capture restricted to debug/tester use and only share exported logs when a tester opts to send a support report.

## Development

Run the JavaScript bridge tests with:

```sh
npm test
```

Platform builds and device checks are required to validate logcat access, OSLogStore polling, background persistence, process exits, MetricKit delivery and diagnostics availability. iOS exports include retained MetricKit JSON payloads alongside the combined text logs.

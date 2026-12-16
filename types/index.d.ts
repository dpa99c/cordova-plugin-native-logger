export type NativeLogLevel = 'V' | 'D' | 'I' | 'W' | 'E' | 'F';

export interface NativeLoggerOptions {
  minLevel?: NativeLogLevel;
  includeTags?: string[];
  excludeTags?: string[];
  includeAllMinLevel?: NativeLogLevel;
  forward?: {
    minLevel?: NativeLogLevel;
    tags?: string[];
    excludeTags?: string[];
  };
  maxAgeMs?: number;
  maxFileSizeBytes?: number;
  /** Maximum message characters written to native files; 0 or omitted means unlimited. Forwarded events stay full length. */
  maxMessageLength?: number;
  ios?: {
    pollIntervalMs?: number;
    captureStdio?: boolean;
  };
}

export interface NativeLoggerCapabilities {
  platform: 'android' | 'ios';
  /** True when native app-log append, pruning and reset operations are available. */
  appLog: boolean;
  liveCapture: 'stream' | 'poll';
  previousProcessLogs: boolean;
  exitReasons: 'system' | 'inferred';
  crashReports: 'logcat' | 'metrickit';
  stdio: boolean;
}

export interface NativeLogEntry {
  type: 'entry';
  timestamp: string;
  pid: number;
  tid: number;
  level: NativeLogLevel;
  tag: string;
  message: string;
}

export interface NativeLoggerStatus {
  type: 'status';
  status: string;
  capabilities?: NativeLoggerCapabilities;
  ignoredOptions?: string[];
  message?: string;
}

export interface NativeExitReason {
  timestamp: number;
  pid: number;
  reason: string;
  description: string;
  source: 'system' | 'inferred' | 'metrickit';
  details: Record<string, unknown>;
  /** Whether a debugger was attached to the exited process; null when detection was unavailable. */
  debuggerAttached?: boolean | null;
}

export interface NativeLoggerError extends Error {
  code: string;
}

export interface NativeLoggerPlugin {
  start(
    options?: NativeLoggerOptions,
    onEvent?: (event: NativeLogEntry | NativeLoggerStatus) => void
  ): Promise<NativeLoggerCapabilities>;
  stop(): Promise<void>;
  flush(): Promise<void>;
  resetLogFile(): Promise<void>;
  pruneLogFile(maxAgeMs: number): Promise<void>;
  /**
   * Appends one ordered batch to the existing app log and applies its byte cap.
   * The payload is limited to 256 KiB; the promise resolves after durable completion.
   * Batch IDs deduplicate retries within the current process while retained in the
   * bounded acknowledgement cache. The result contains metadata, never file contents.
   */
  appendAppLog(batchId: string, contents: string, maxBytes: number): Promise<{
    /** UTF-8 bytes from the batch retained after applying the file cap. */
    bytesWritten: number;
    /** True when the file was replaced to enforce the cap. */
    rotated: boolean;
  }>;
  /** Removes expired app-log messages and resolves after the replacement is complete. */
  pruneAppLog(maxAgeMs: number): Promise<void>;
  /** Clears the existing app log in order after earlier app-log operations. */
  resetAppLog(): Promise<void>;
  getExitReasons(sinceMs?: number): Promise<NativeExitReason[]>;
  getDiagnostics(): Promise<Record<string, unknown>>;
  exportLog(): Promise<string>;
  getCapabilities(): Promise<NativeLoggerCapabilities>;
}

declare global {
  interface CordovaPlugins {
    nativeLogger: NativeLoggerPlugin;
  }
}

export {};

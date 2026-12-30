'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

const pluginRoot = path.resolve(__dirname, '..');

function loadModule(exec) {
  const module = { exports: {} };
  vm.runInNewContext(
    fs.readFileSync(path.join(pluginRoot, 'www/native-logger.js'), 'utf8'),
    {
      module: module,
      exports: module.exports,
      require: function (name) {
        assert.equal(name, 'cordova/exec');
        return exec;
      },
      Promise: Promise,
      Error: Error,
      Object: Object,
      String: String,
    },
    { filename: 'www/native-logger.js' }
  );
  return module.exports;
}

/** Models one native logger process across multiple JavaScript WebView documents. */
function createFakeNativeCaptureProcess(options) {
  const processHistory = [];
  let queue = Promise.resolve();
  let activeCapture = null;
  let activeWriters = 0;
  let maximumActiveWriters = 0;
  let holdNextStart = !!(options && options.holdStart);
  let releaseStart;
  const startGate = new Promise(function (resolve) {
    releaseStart = resolve;
  });

  /** Applies native lifecycle requests in arrival order, even when one rejects. */
  function schedule(operation) {
    const result = queue.then(operation);
    queue = result.catch(function () {});
    return result;
  }

  return {
    exec: function (success, failure, _service, action, args) {
      assert.equal(action, 'start');
      schedule(async function () {
        if (activeCapture) {
          failure({ code: 'ALREADY_STARTED', message: 'Native logger is already started' });
          return;
        }
        if (holdNextStart) {
          holdNextStart = false;
          await startGate;
        }
        const writer = { id: processHistory.length + 1, closed: false };
        activeCapture = { success: success, document: args[0].document, writer: writer };
        activeWriters += 1;
        maximumActiveWriters = Math.max(maximumActiveWriters, activeWriters);
        processHistory.push(writer.id);
        success({ type: 'status', status: 'started', capabilities: { platform: 'android' } });
      }).catch(failure);
    },
    reset: function (failClose) {
      return schedule(function () {
        const outgoing = activeCapture;
        if (!outgoing) return;
        try {
          if (failClose) throw new Error('fake writer close failed');
        } finally {
          outgoing.writer.closed = true;
          outgoing.success = null;
          activeCapture = null;
          activeWriters -= 1;
        }
      });
    },
    releaseStart: releaseStart,
    emit: function (event) {
      if (activeCapture && activeCapture.success) activeCapture.success(event);
    },
    snapshot: function () {
      return {
        activeCapture: activeCapture,
        activeWriters: activeWriters,
        maximumActiveWriters: maximumActiveWriters,
        processHistory: processHistory.slice()
      };
    }
  };
}

test('start resolves capabilities and forwards persistent status and entry events', async function () {
  let success;
  let service;
  let action;
  let args;
  const received = [];
  const api = loadModule(function (onSuccess, _onError, serviceName, actionName, callArgs) {
    success = onSuccess;
    service = serviceName;
    action = actionName;
    args = callArgs;
  });

  const start = api.start({ minLevel: 'D' }, function (event) {
    received.push(event);
  });
  assert.equal(service, 'NativeLogger');
  assert.equal(action, 'start');
  assert.equal(args[0].minLevel, 'D');

  const capabilities = { platform: 'android', appLog: true, liveCapture: 'stream' };
  success({ type: 'status', status: 'started', capabilities: capabilities });
  assert.deepEqual(await start, capabilities);

  const entry = { type: 'entry', tag: 'SpeechSynthesis', level: 'W', message: 'warning' };
  success(entry);
  assert.deepEqual(received, [
    { type: 'status', status: 'started', capabilities: capabilities },
    entry,
  ]);
});

test('a new WebView context starts after reset and owns the only live event callback', async function () {
  const process = createFakeNativeCaptureProcess();
  const receivedByDocument = { first: [], second: [] };
  const firstApi = loadModule(process.exec);

  await firstApi.start({ document: 'first' }, function (event) {
    receivedByDocument.first.push(event);
  });
  await assert.rejects(firstApi.start({ document: 'duplicate' }), function (error) {
    assert.equal(error.code, 'ALREADY_STARTED');
    return true;
  });

  await process.reset();
  process.emit({ type: 'entry', tag: 'NativeLogger', level: 'I', message: 'after reset' });
  assert.equal(receivedByDocument.first.length, 1);

  const secondApi = loadModule(process.exec);
  await secondApi.start({ document: 'second' }, function (event) {
    receivedByDocument.second.push(event);
  });
  await assert.rejects(secondApi.start({ document: 'duplicate' }), function (error) {
    assert.equal(error.code, 'ALREADY_STARTED');
    return true;
  });
  process.emit({ type: 'entry', tag: 'NativeLogger', level: 'I', message: 'new document' });

  const snapshot = process.snapshot();
  assert.equal(snapshot.activeCapture.document, 'second');
  assert.equal(snapshot.activeWriters, 1);
  assert.equal(snapshot.maximumActiveWriters, 1);
  assert.deepEqual(snapshot.processHistory, [1, 2]);
  assert.equal(receivedByDocument.first.length, 1);
  assert.equal(receivedByDocument.second.length, 2);
});

test('idle reset, reset queued during start, and failed teardown leave capture state clear', async function () {
  const idleProcess = createFakeNativeCaptureProcess();
  await idleProcess.reset();
  assert.equal(idleProcess.snapshot().activeWriters, 0);

  const process = createFakeNativeCaptureProcess({ holdStart: true });
  const firstApi = loadModule(process.exec);
  const pendingStart = firstApi.start({ document: 'starting-document' });
  const queuedReset = process.reset();
  process.releaseStart();
  await pendingStart;
  await queuedReset;
  assert.equal(process.snapshot().activeWriters, 0);
  assert.equal(process.snapshot().activeCapture, null);

  const secondApi = loadModule(process.exec);
  await secondApi.start({ document: 'after-reset' });
  await assert.rejects(process.reset(true), /fake writer close failed/);
  assert.equal(process.snapshot().activeWriters, 0);
  assert.equal(process.snapshot().activeCapture, null);
  const thirdApi = loadModule(process.exec);
  await thirdApi.start({ document: 'after-close-failure' });
  assert.equal(process.snapshot().activeWriters, 1);
});

test('Android and iOS reset hooks retire document callbacks and close their capture resources', function () {
  const androidSource = fs.readFileSync(
    path.join(pluginRoot, 'src/android/uk/co/workingedge/nativelogger/NativeLoggerPlugin.java'),
    'utf8'
  );
  const iosSource = fs.readFileSync(path.join(pluginRoot, 'src/ios/NativeLoggerPlugin.swift'), 'utf8');

  assert.match(androidSource, /public void onReset\(\)\s*\{\s*captureLifecycleExecutor\.execute\(this::stopAndClose\);/);
  assert.match(androidSource, /private void stopAndClose\(\)[\s\S]*?eventCallback = null;[\s\S]*?activeLog\.flush\(\);[\s\S]*?activeLog\.close\(\);[\s\S]*?activeSession\.markCleanExit\(\);/);
  const resetBody = androidSource.slice(androidSource.indexOf('private void stopAndClose()'));
  assert.ok(resetBody.indexOf('activeReader.stopAndJoin();') < resetBody.indexOf('options = null;'));
  assert.match(iosSource, /override func onReset\(\)\s*\{\s*queue\.async\s*\{\s*self\.stopCaptureForWebViewReset\(\)/);
  assert.match(iosSource, /private func stopCaptureForWebViewReset\(\)[\s\S]*?callbackId = nil[\s\S]*?try stopCapture\(sendStoppedEvent: false\)/);
  assert.match(iosSource, /private func stopCapture\(sendStoppedEvent: Bool = true\)[\s\S]*?try logFile\?\.synchronize\(\)[\s\S]*?try logFile\?\.close\(\)/);
});

test('start rejects coded native errors and can be retried', async function () {
  let error;
  const api = loadModule(function (_onSuccess, onError) {
    error = onError;
  });

  const start = api.start({});
  error({ code: 'ALREADY_STARTED', message: 'Capture is already running' });
  await assert.rejects(start, function (reason) {
    assert.equal(reason.code, 'ALREADY_STARTED');
    assert.equal(reason.message, 'Capture is already running');
    return true;
  });
});

test('start forwards native file-filter options unchanged', function () {
  let args;
  const options = {
    includeTags: ['SpeechSynthesis', 'com.apple.coreaudio/as_client'],
    excludeTags: ['*/NativeTimers', 42],
    includeAllMinLevel: 'E',
    maxMessageLength: 500,
  };
  const api = loadModule(function (_onSuccess, _onError, _service, _action, callArgs) {
    args = callArgs;
  });

  api.start(options);

  assert.equal(args[0], options);
});

test('one-shot actions preserve names, arguments, and native errors', async function () {
  const calls = [];
  const api = loadModule(function (success, failure, service, action, args) {
    calls.push({ success: success, failure: failure, service: service, action: action, args: args });
  });

  const sinceMs = 1234;
  const exits = api.getExitReasons(sinceMs);
  assert.equal(calls[0].action, 'getExitReasons');
  assert.deepEqual(Array.from(calls[0].args), [sinceMs]);
  calls[0].success([{ timestamp: sinceMs + 1, reason: 'reboot' }]);
  assert.equal((await exits)[0].reason, 'reboot');

  const flush = api.flush();
  assert.equal(calls[1].service, 'NativeLogger');
  assert.equal(calls[1].action, 'flush');
  calls[1].failure('Not started');
  await assert.rejects(flush, function (reason) {
    assert.equal(reason.code, 'NATIVE_ERROR');
    return true;
  });
});

test('reset and prune actions forward the native log maintenance requests', async function () {
  const calls = [];
  const api = loadModule(function (success, failure, service, action, args) {
    calls.push({ success: success, failure: failure, service: service, action: action, args: args });
  });

  const reset = api.resetLogFile();
  const prune = api.pruneLogFile(172800000);

  assert.equal(calls[0].service, 'NativeLogger');
  assert.equal(calls[0].action, 'resetLogFile');
  assert.deepEqual(Array.from(calls[0].args), []);
  assert.equal(calls[1].service, 'NativeLogger');
  assert.equal(calls[1].action, 'pruneLogFile');
  assert.deepEqual(Array.from(calls[1].args), [172800000]);

  calls[0].success();
  calls[1].success();
  await Promise.all([reset, prune]);
});

test('app-log actions preserve batch identifiers, caps and native results', async function () {
  const calls = [];
  const api = loadModule(function (success, failure, service, action, args) {
    calls.push({ success: success, failure: failure, service: service, action: action, args: args });
  });

  const append = api.appendAppLog('session-1:batch-1', 'new line\n', 1024);
  const prune = api.pruneAppLog(172800000);
  const reset = api.resetAppLog();

  assert.equal(calls[0].service, 'NativeLogger');
  assert.equal(calls[0].action, 'appendAppLog');
  assert.deepEqual(Array.from(calls[0].args), ['session-1:batch-1', 'new line\n', 1024]);
  assert.equal(calls[1].action, 'pruneAppLog');
  assert.deepEqual(Array.from(calls[1].args), [172800000]);
  assert.equal(calls[2].action, 'resetAppLog');
  assert.deepEqual(Array.from(calls[2].args), []);

  const appendResult = { bytesWritten: 9, rotated: false };
  calls[0].success(appendResult);
  calls[1].success();
  calls[2].success();
  assert.deepEqual(await append, appendResult);
  assert.equal(await prune, undefined);
  await reset;
});

test('app-log bridge errors preserve native error codes', async function () {
  let fail;
  const api = loadModule(function (_success, onError, _service, action) {
    assert.equal(action, 'appendAppLog');
    fail = onError;
  });

  const append = api.appendAppLog('session-1:batch-2', 'record\n', 1024);
  fail({ code: 'APP_LOG_OPERATION_FAILED', message: 'Disk is full' });
  await assert.rejects(append, function (error) {
    assert.equal(error.code, 'APP_LOG_OPERATION_FAILED');
    assert.equal(error.message, 'Disk is full');
    return true;
  });
});

test('shared fixtures use the same timestamped line shape', function () {
  const fixtures = require('./fixtures/log-lines.json');
  assert.equal(fixtures.length, 2);
  fixtures.forEach(function (fixture) {
    assert.match(fixture.line, /^\d{4}-\d\d-\d\d \d\d:\d\d:\d\d\.\d{3}\s+\d+\s+\d+\s+[VDIWEF]\s+/);
    assert.ok(fixture.tag);
    assert.ok(fixture.timestamp);
  });
});

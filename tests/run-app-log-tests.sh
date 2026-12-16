#!/bin/sh
set -eu

PLUGIN_ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
TEST_OUTPUT=$(mktemp -d)
trap 'rm -rf "$TEST_OUTPUT"' EXIT HUP INT TERM
cd "$PLUGIN_ROOT"

if command -v javac >/dev/null 2>&1 && command -v java >/dev/null 2>&1; then
    javac -d "$TEST_OUTPUT/java" \
        "$PLUGIN_ROOT/src/android/uk/co/workingedge/nativelogger/AppLogFile.java" \
        "$PLUGIN_ROOT/tests/android/AppLogFileTest.java"
    java -cp "$TEST_OUTPUT/java" uk.co.workingedge.nativelogger.AppLogFileTest
else
    echo "Skipping Android app log unit tests because javac/java are unavailable"
fi

if command -v swiftc >/dev/null 2>&1; then
    swiftc \
        "$PLUGIN_ROOT/src/ios/AppLogFile.swift" \
        "$PLUGIN_ROOT/tests/ios/AppLogFileTest.swift" \
        -o "$TEST_OUTPUT/ios-app-log-tests"
    "$TEST_OUTPUT/ios-app-log-tests"
else
    echo "Skipping iOS app log unit tests because swiftc is unavailable"
fi

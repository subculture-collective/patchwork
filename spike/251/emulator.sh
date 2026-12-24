#!/usr/bin/env bash
# All tests with WebRTC's network monitor on and ACCESS_NETWORK_STATE granted.
adb logcat -c
apps/android/gradlew -p apps/android --no-daemon :app:connectedDebugAndroidTest "-Pandroid.testInstrumentationRunnerArguments.class=org.example.patchwork.shell.SpikeRtcTest"
code=$?; echo "monitor on, permission granted: exit $code"
adb logcat -d -b crash -b main | grep -aE 'SecurityException|libc    : Fatal' | tail -5
exit $code

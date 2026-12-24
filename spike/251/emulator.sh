#!/usr/bin/env bash
# First one test with WebRTC's network monitor on, then everything with it off.
run() { apps/android/gradlew -p apps/android --no-daemon :app:connectedDebugAndroidTest "-Pandroid.testInstrumentationRunnerArguments.class=org.example.patchwork.shell.SpikeRtcTest$1" "${@:2}"; }
crash() { adb logcat -d -b crash -b main | grep -aE 'AndroidRuntime|DEBUG   :|SecurityException|libc    : Fatal|rtc  *:|NetworkMonitor|UnsatisfiedLink|JNI DETECTED' | tail -60 | sed -E 's/\b[0-9]{1,3}(\.[0-9]{1,3}){3}\b/ADDRESS/g' | cut -c1-260; }
adb logcat -c
echo "=== network monitor on"; run '#a_directWebOffers' -Pandroid.testInstrumentationRunnerArguments.networkMonitor=on; echo "monitor on: exit $?"; crash
adb logcat -c
echo "=== network monitor off"; run ''; code=$?; echo "monitor off: exit $code"; [ $code = 0 ] || crash
exit $code

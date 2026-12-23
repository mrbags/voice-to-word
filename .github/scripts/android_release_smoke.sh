#!/bin/bash
# Install the release build of the Android app on the running emulator, open
# it, and check that it starts, draws its main screen and doesn't crash.
set -euo pipefail
APK="$1"
PKG=com.nativethought.voicetoword

adb uninstall "$PKG" >/dev/null 2>&1 || true   # the test build is signed differently
adb install -r "$APK"
adb logcat -c
adb shell am start -W -n "$PKG/.MainActivity"
sleep 8

# Still running?
adb shell pidof "$PKG" || { echo "The app is not running after launch"; adb logcat -d | tail -80; exit 1; }
# No crash in the log?
if adb logcat -d | grep -A30 "FATAL EXCEPTION"; then echo "The app crashed"; exit 1; fi
# Its screen shows the expected controls?
adb shell uiautomator dump /sdcard/ui.xml >/dev/null
adb shell cat /sdcard/ui.xml > ui.xml
for text in "Phone audio" "Microphone" "Audio file" "Words to expect" "Start listening"; do
    grep -q "$text" ui.xml || { echo "Missing on screen: $text"; exit 1; }
done
echo "Release build starts and shows its screen."

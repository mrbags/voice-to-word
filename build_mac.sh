#!/bin/bash
# ============================================================================
#  build_mac.sh - package Voice-to-Word as a standalone Mac app.
#
#  Produces dist/VoiceToWord.app, which runs on any Mac with the same kind of
#  processor as the one it was built on (Apple Silicon or Intel), macOS 13+,
#  without installing Python. Drag it into Applications.
#
#  Needs Python 3.9+ (python.org or Homebrew) and Apple's command-line
#  developer tools (xcode-select --install).
#
#  The app is "ad-hoc" signed, not notarized by Apple, so the first time you
#  open it macOS may say it can't check it for malware: right-click (or
#  Control-click) the app and choose Open, then Open again.
# ============================================================================
set -euo pipefail
cd "$(dirname "$0")"

PY="${PYTHON:-python3}"

# 1. The Swift helper that records the Mac's audio.
mac/build_helper.sh

# 2. A separate environment just for building, so the app contains only what
#    it needs.
"$PY" -m venv .build-venv
.build-venv/bin/python -m pip install --upgrade pip
.build-venv/bin/python -m pip install -r requirements.txt pyinstaller

# 3. Bundle Python, the app, its libraries and the helper into an .app.
#    --windowed      : a normal Mac app (no Terminal window)
#    --add-binary    : put the helper inside the app, where find_mac_helper()
#                      looks for it
#    --collect-all   : include data files and native libraries these packages
#                      load at runtime, which PyInstaller can't detect itself
.build-venv/bin/pyinstaller --noconfirm --clean --windowed \
  --name VoiceToWord \
  --osx-bundle-identifier com.nativethought.voicetoword \
  --add-binary "mac/build/syscap:." \
  --collect-all faster_whisper \
  --collect-all ctranslate2 \
  --collect-all av \
  --collect-all tokenizers \
  --collect-all onnxruntime \
  --collect-all docx \
  --collect-all sounddevice \
  voice_to_word.py

APP=dist/VoiceToWord.app
PLIST="$APP/Contents/Info.plist"

# 4. Tell macOS why the app needs the microphone (it refuses access without
#    this text) and the minimum macOS version (for ScreenCaptureKit audio).
plutil -replace NSMicrophoneUsageDescription -string \
  "Voice-to-Word listens to the microphone to transcribe a voice playing on another device." "$PLIST"
plutil -replace LSMinimumSystemVersion -string "13.0" "$PLIST"
plutil -replace CFBundleDisplayName -string "Voice-to-Word" "$PLIST"
plutil -replace NSHumanReadableCopyright -string \
  "Copyright (C) 2026 Danny M. Byers, Native Thought. GPLv3." "$PLIST"

# 5. Re-sign everything (editing Info.plist invalidated the signature).
codesign --force --deep --sign - "$APP"

echo
echo "Done! Your app is in:  $(pwd)/$APP"

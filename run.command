#!/bin/bash
# ============================================================================
#  run.command - start Voice-to-Word on a Mac straight from Python.
#  Double-click it in Finder (or run ./run.command in Terminal).
#
#  The first time it runs, it:
#    1. creates a private Python environment in a ".venv" folder and installs
#       the packages from requirements.txt into it (nothing system-wide), and
#    2. compiles the small audio-capture helper (mac/build/syscap), which
#       needs Apple's command-line developer tools.
#  Later runs skip straight to launching the app.
#
#  Started this way, macOS asks for Screen Recording and Microphone permission
#  for *Terminal*, because Terminal is the app that launched Voice-to-Word.
# ============================================================================
set -u

# Work from the folder this script is in, wherever it was started from.
cd "$(dirname "$0")"

# --- Find a Python 3.9+ with a working Tk 8.6 (the window toolkit) ---------
# Apple's own /usr/bin/python3 comes with an old Tk that misbehaves on recent
# macOS, so the python.org and Homebrew versions are tried first.
PY=""
for candidate in \
    /Library/Frameworks/Python.framework/Versions/3.1[0-9]/bin/python3 \
    /opt/homebrew/bin/python3 /usr/local/bin/python3 python3; do
    if command -v "$candidate" >/dev/null 2>&1 && "$candidate" -c \
        'import sys, tkinter; assert sys.version_info >= (3, 9) and tkinter.TkVersion >= 8.6' \
        >/dev/null 2>&1; then
        PY="$candidate"
        break
    fi
done
if [ -z "$PY" ]; then
    echo "Voice-to-Word needs Python 3.9 or newer with Tk 8.6."
    echo "Install it from https://www.python.org/downloads/macos/"
    echo "(or with Homebrew:  brew install python-tk@3.12 )"
    read -n 1 -s -r -p "Press any key to close."
    exit 1
fi

# --- First run: set up the private environment ------------------------------
if [ ! -x .venv/bin/python ]; then
    echo "First run: setting up with $PY ... this takes a minute."
    "$PY" -m venv .venv || exit 1
    .venv/bin/python -m pip install --upgrade pip
    if ! .venv/bin/python -m pip install -r requirements.txt; then
        rm -rf .venv   # try again from scratch next time
        read -n 1 -s -r -p "Installing packages failed (see above). Press any key to close."
        exit 1
    fi
fi

# --- Build the audio-capture helper if needed -------------------------------
if [ ! -x mac/build/syscap ]; then
    if ! mac/build_helper.sh; then
        echo
        echo "The audio-capture helper couldn't be built, so \"This computer's audio\""
        echo "won't work. Microphone and audio-file transcription still will."
        echo "To fix it, run:  xcode-select --install   then start this again."
    fi
fi

# --- Start the app ----------------------------------------------------------
exec .venv/bin/python voice_to_word.py

#!/bin/bash
# ============================================================================
#  build_helper.sh - compile the macOS audio-capture helper (syscap).
#
#  Needs Apple's command-line developer tools. If they're missing, macOS
#  offers to install them; or run:  xcode-select --install
#
#  Produces mac/build/syscap as a "universal" program that runs on both
#  Apple Silicon and Intel Macs (macOS 13 or later).
# ============================================================================
set -euo pipefail

# Work from this script's folder, wherever it was started from.
cd "$(dirname "$0")"
mkdir -p build

if ! xcrun --find swiftc >/dev/null 2>&1; then
    echo "The Swift compiler isn't installed. Run:  xcode-select --install"
    exit 1
fi

# Compile once per processor type, then join them into one file with lipo.
# -swift-version 5 keeps the compiler's newer strict-concurrency checks
# (Swift 6) from rejecting this small single-threaded-by-design program.
for arch in arm64 x86_64; do
    xcrun swiftc -O -swift-version 5 \
        -target "${arch}-apple-macos13.0" \
        -o "build/syscap-${arch}" syscap.swift
done
lipo -create -output build/syscap build/syscap-arm64 build/syscap-x86_64
rm -f build/syscap-arm64 build/syscap-x86_64

# "Ad-hoc" code signature: required for programs to run on Apple Silicon.
codesign --force --sign - build/syscap

echo "Built $(pwd)/build/syscap"

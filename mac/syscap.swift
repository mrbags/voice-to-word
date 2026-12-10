// syscap - stream this Mac's system audio to standard output
// ==============================================================
//
// Part of Voice-to-Word Transcriber.
// Copyright (C) 2026 Danny M. Byers, Native Thought (https://www.nativethought.com)
//
// This program is free software: you can redistribute it and/or modify it
// under the terms of the GNU General Public License as published by the Free
// Software Foundation, either version 3 of the License, or (at your option)
// any later version. It is distributed WITHOUT ANY WARRANTY; see the LICENSE
// file for details.
//
// The capture approach follows FluidVoice by Altic (GPLv3,
// https://github.com/altic-dev/FluidVoice), which records meetings with
// Apple's ScreenCaptureKit: request audio only, shrink the unavoidable video
// stream to 2x2 pixels at one frame per second, and leave out our own sound.
//
// Why a separate program?
// -----------------------
// Windows lets ordinary programs record "what the speakers are playing"
// (WASAPI loopback). On a Mac the supported way is ScreenCaptureKit, a Swift
// / Objective-C framework that Python can't easily call. So the Python app
// starts this small helper and reads raw audio from its standard output,
// exactly as it would read from a sound card.
//
// Usage
// -----
//   syscap --check          Check Screen Recording permission. Prints one
//                           line of JSON: {"ok": true} or
//                           {"ok": false, "error": "..."}. Exit code 0 or 3.
//   syscap --list-apps      Print the running apps that can be captured, as
//                           JSON: [{"bundle_id": ..., "name": ..., "pid": ...}]
//   syscap [--app BUNDLE_ID]
//                           Capture all system audio, or only the audio of
//                           one app (e.g. com.apple.Safari). Writes 48 kHz,
//                           mono, 16-bit little-endian PCM to stdout, and the
//                           line "READY 48000 1" to stderr once audio flows.
//                           Stops on SIGTERM / SIGINT, or when the reader
//                           closes the pipe.
//
// Requirements: macOS 13 (Ventura) or later, and Screen Recording permission
// for the app that starts this helper (Terminal, or VoiceToWord.app).
//
// Build:  swiftc -O -o syscap syscap.swift   (see build_helper.sh)

import CoreMedia
import Foundation
import ScreenCaptureKit

// MARK: - Settings

/// Whisper downsamples to 16 kHz anyway, but 48 kHz is ScreenCaptureKit's
/// native rate, so asking for it avoids an extra conversion inside macOS.
let sampleRate = 48_000
/// Mono is all speech recognition needs, and halves the data we pass on.
let channelCount = 1

/// Exit codes the Python side understands.
enum ExitCode: Int32 {
    case ok = 0
    case usage = 2
    case permission = 3   // Screen Recording permission missing or denied
    case failure = 4      // anything else (no display, app not running, ...)
}

// MARK: - Small helpers

/// Write a message to standard error (the Python app shows these to the user).
func logError(_ message: String) {
    FileHandle.standardError.write((message + "\n").data(using: .utf8)!)
}

/// Print a JSON-encodable value on one line of standard output.
func printJSON(_ value: Any) {
    if let data = try? JSONSerialization.data(withJSONObject: value, options: []),
       let text = String(data: data, encoding: .utf8) {
        print(text)
    }
}

/// Fetch the list of displays, windows and apps that may be captured.
/// This is also where macOS checks (and on first use asks for) Screen
/// Recording permission, so a failure here almost always means "not allowed".
func shareableContent() async -> SCShareableContent? {
    do {
        return try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: false)
    } catch {
        return nil
    }
}

let permissionHelp = "Screen Recording permission is needed to capture the Mac's audio. "
    + "Open System Settings > Privacy & Security > Screen & System Audio Recording, "
    + "turn on the app you started Voice-to-Word from (Terminal or VoiceToWord), "
    + "then quit and reopen it."

// MARK: - The audio receiver

/// Receives audio buffers from ScreenCaptureKit, converts them to 16-bit mono
/// PCM and writes them to standard output.
final class AudioPipe: NSObject, SCStreamOutput, SCStreamDelegate {
    private var announced = false

    /// Called by ScreenCaptureKit for every chunk of audio (roughly every 10-20 ms).
    func stream(_ stream: SCStream, didOutputSampleBuffer sampleBuffer: CMSampleBuffer,
                of type: SCStreamOutputType) {
        guard type == .audio, CMSampleBufferIsValid(sampleBuffer),
              CMSampleBufferDataIsReady(sampleBuffer),
              let samples = Self.monoFloatSamples(from: sampleBuffer), !samples.isEmpty
        else { return }

        // Tell the Python app that audio is flowing (it waits for this line).
        if !announced {
            announced = true
            logError("READY \(sampleRate) \(channelCount)")
        }

        // Float (-1.0 ... 1.0) -> 16-bit integers, clamped so loud audio
        // can't wrap around into noise.
        var pcm = [Int16](repeating: 0, count: samples.count)
        for i in 0..<samples.count {
            let s = max(-1.0, min(1.0, samples[i]))
            pcm[i] = Int16(s * 32767.0)
        }

        // Write with the low-level write() so a closed pipe gives us an error
        // code instead of an exception. A closed pipe means the app stopped
        // listening, so we simply exit.
        let ok = pcm.withUnsafeBytes { raw -> Bool in
            var offset = 0
            while offset < raw.count {
                let n = write(STDOUT_FILENO, raw.baseAddress! + offset, raw.count - offset)
                if n <= 0 { return false }
                offset += n
            }
            return true
        }
        if !ok { exit(ExitCode.ok.rawValue) }
    }

    /// Called if macOS stops the capture (e.g. permission revoked, display
    /// unplugged, or the captured app quit).
    func stream(_ stream: SCStream, didStopWithError error: Error) {
        logError("Capture stopped: \(error.localizedDescription)")
        exit(ExitCode.failure.rawValue)
    }

    /// Pull the audio samples out of a CMSampleBuffer as mono Float32.
    ///
    /// ScreenCaptureKit delivers 32-bit float audio. Depending on the macOS
    /// version it may be "planar" (one buffer per channel) or "interleaved"
    /// (L R L R in one buffer), so both layouts are handled and any extra
    /// channels are averaged into one.
    static func monoFloatSamples(from sampleBuffer: CMSampleBuffer) -> [Float]? {
        guard let format = CMSampleBufferGetFormatDescription(sampleBuffer),
              let asbd = CMAudioFormatDescriptionGetStreamBasicDescription(format)?.pointee,
              asbd.mFormatID == kAudioFormatLinearPCM,
              asbd.mFormatFlags & kAudioFormatFlagIsFloat != 0,
              asbd.mBitsPerChannel == 32
        else { return nil }

        let frames = CMSampleBufferGetNumSamples(sampleBuffer)
        guard frames > 0 else { return nil }

        // Ask how much memory the buffer list needs, then fetch it.
        var needed = 0
        guard CMSampleBufferGetAudioBufferListWithRetainedBlockBuffer(
            sampleBuffer, bufferListSizeNeededOut: &needed, bufferListOut: nil,
            bufferListSize: 0, blockBufferAllocator: nil, blockBufferMemoryAllocator: nil,
            flags: 0, blockBufferOut: nil) == noErr, needed > 0
        else { return nil }

        let raw = UnsafeMutableRawPointer.allocate(
            byteCount: needed, alignment: MemoryLayout<AudioBufferList>.alignment)
        defer { raw.deallocate() }
        let list = raw.bindMemory(to: AudioBufferList.self, capacity: 1)
        var retained: CMBlockBuffer?   // keeps the audio memory alive while we read it
        guard CMSampleBufferGetAudioBufferListWithRetainedBlockBuffer(
            sampleBuffer, bufferListSizeNeededOut: nil, bufferListOut: list,
            bufferListSize: needed, blockBufferAllocator: nil, blockBufferMemoryAllocator: nil,
            flags: UInt32(kCMSampleBufferFlag_AudioBufferList_Assure16ByteAlignment),
            blockBufferOut: &retained) == noErr
        else { return nil }

        let buffers = UnsafeMutableAudioBufferListPointer(list)
        var mono = [Float](repeating: 0, count: frames)

        if buffers.count > 1 {
            // Planar: one buffer per channel. Average them.
            var used = 0
            for buffer in buffers {
                guard let data = buffer.mData else { continue }
                let n = min(frames, Int(buffer.mDataByteSize) / 4)
                let p = data.bindMemory(to: Float.self, capacity: n)
                for i in 0..<n { mono[i] += p[i] }
                used += 1
            }
            if used > 1 { for i in 0..<frames { mono[i] /= Float(used) } }
        } else if let buffer = buffers.first, let data = buffer.mData {
            // Interleaved (or already mono): average across channels.
            let channels = max(1, Int(buffer.mNumberChannels))
            let total = Int(buffer.mDataByteSize) / 4
            let p = data.bindMemory(to: Float.self, capacity: total)
            let n = min(frames, total / channels)
            for i in 0..<n {
                var sum: Float = 0
                for c in 0..<channels { sum += p[i * channels + c] }
                mono[i] = sum / Float(channels)
            }
        } else {
            return nil
        }
        return mono
    }
}

// MARK: - Commands

/// --check: report whether capture is allowed.
func runCheck() async -> Never {
    if await shareableContent() != nil {
        printJSON(["ok": true])
        exit(ExitCode.ok.rawValue)
    }
    printJSON(["ok": false, "error": permissionHelp])
    exit(ExitCode.permission.rawValue)
}

/// --list-apps: the apps the user can choose to capture on their own.
func runListApps() async -> Never {
    guard let content = await shareableContent() else {
        logError(permissionHelp)
        exit(ExitCode.permission.rawValue)
    }
    // Leave out this helper and the app that started it (Voice-to-Word
    // itself, which appears as "Python" when run from source).
    let hiddenPIDs: Set<pid_t> = [ProcessInfo.processInfo.processIdentifier, getppid()]
    // Apps that have an ordinary, visible window of a real size. macOS's own
    // background pieces (Dock, Control Center, Wallpaper, text-cursor
    // helpers, ...) don't, so this lets us leave them out of the list.
    let withNormalWindow = Set(content.windows
        .filter { $0.windowLayer == 0 && $0.isOnScreen && $0.frame.width >= 100 && $0.frame.height >= 100 }
        .compactMap { $0.owningApplication?.processID })
    // Keep real, named apps only: Apple's system background apps are
    // dropped, but any other app is kept even without a window (it may be
    // playing audio in the background). One entry per bundle ID, by name.
    var seen = Set<String>()
    let apps = content.applications
        .filter { !$0.bundleIdentifier.isEmpty && !$0.applicationName.isEmpty && !hiddenPIDs.contains($0.processID) }
        .filter { withNormalWindow.contains($0.processID) || !$0.bundleIdentifier.hasPrefix("com.apple.") }
        .sorted { $0.applicationName.localizedCaseInsensitiveCompare($1.applicationName) == .orderedAscending }
        .filter { seen.insert($0.bundleIdentifier).inserted }
        .map { ["bundle_id": $0.bundleIdentifier, "name": $0.applicationName, "pid": Int($0.processID)] as [String: Any] }
    printJSON(apps)
    exit(ExitCode.ok.rawValue)
}

/// Default command: capture and stream audio until stopped.
func runCapture(appBundleID: String?) async {
    guard let content = await shareableContent() else {
        logError(permissionHelp)
        exit(ExitCode.permission.rawValue)
    }
    // ScreenCaptureKit always captures "a display"; the audio included
    // depends on which apps the filter lets through.
    guard let display = content.displays.first else {
        logError("No display found to capture from.")
        exit(ExitCode.failure.rawValue)
    }

    let filter: SCContentFilter
    if let bundleID = appBundleID {
        // Only this app's sound (all of its windows and processes).
        let matching = content.applications.filter { $0.bundleIdentifier == bundleID }
        guard !matching.isEmpty else {
            logError("The app \(bundleID) isn't running. Open it first, then press Refresh.")
            exit(ExitCode.failure.rawValue)
        }
        filter = SCContentFilter(display: display, including: matching, exceptingWindows: [])
    } else {
        // Everything the Mac plays.
        filter = SCContentFilter(display: display, excludingApplications: [], exceptingWindows: [])
    }

    let config = SCStreamConfiguration()
    // We only want sound, but a stream always carries video too: make it as
    // cheap as possible (2x2 pixels, one frame per second, no cursor).
    config.width = 2
    config.height = 2
    config.minimumFrameInterval = CMTime(value: 1, timescale: 1)
    config.queueDepth = 3
    config.showsCursor = false
    // The audio we actually want.
    config.capturesAudio = true
    config.sampleRate = sampleRate
    config.channelCount = channelCount
    // Don't record our own process (there is no sound from it anyway, but
    // this mirrors how a recorder should behave).
    config.excludesCurrentProcessAudio = true

    let pipe = AudioPipe()
    let stream = SCStream(filter: filter, configuration: config, delegate: pipe)
    let queue = DispatchQueue(label: "syscap.audio")
    do {
        try stream.addStreamOutput(pipe, type: .audio, sampleHandlerQueue: queue)
        try await stream.startCapture()
    } catch {
        let text = error.localizedDescription
        logError("Couldn't start capturing: \(text)")
        exit(text.lowercased().contains("permission") || text.lowercased().contains("declined")
             ? ExitCode.permission.rawValue : ExitCode.failure.rawValue)
    }
    // Keep the stream alive for as long as the process runs.
    activeStream = stream
    activePipe = pipe
}

// Global references so the stream isn't freed while capturing.
var activeStream: SCStream?
var activePipe: AudioPipe?

// MARK: - Entry point

// A closed pipe should be an error code from write(), not a crash.
signal(SIGPIPE, SIG_IGN)

// Stop cleanly when the Python app asks us to (it sends SIGTERM).
for sig in [SIGTERM, SIGINT] {
    signal(sig) { _ in exit(ExitCode.ok.rawValue) }
}

let args = Array(CommandLine.arguments.dropFirst())
Task {
    switch args.first {
    case "--check":
        await runCheck()
    case "--list-apps":
        await runListApps()
    case "--app":
        guard args.count >= 2 else {
            logError("Usage: syscap [--check | --list-apps | --app BUNDLE_ID]")
            exit(ExitCode.usage.rawValue)
        }
        await runCapture(appBundleID: args[1])
    case nil:
        await runCapture(appBundleID: nil)
    case "--help", "-h":
        print("Usage: syscap [--check | --list-apps | --app BUNDLE_ID]")
        exit(ExitCode.ok.rawValue)
    default:
        logError("Unknown option \(args[0]). Usage: syscap [--check | --list-apps | --app BUNDLE_ID]")
        exit(ExitCode.usage.rawValue)
    }
}

// Run forever, handling ScreenCaptureKit's callbacks, until exit() is called.
dispatchMain()

# Voice-to-Word Transcriber (Windows, macOS and Android)

Listens to a computer voice — text-to-speech, a screen reader, narration in a video — and types what it says into a Word document. Runs fully offline after a one-time model download.

![Voice-to-Word transcribing a page read aloud by Microsoft Edge](docs/screenshot.png)

*Transcribing an art-museum page read aloud by Microsoft Edge on Windows. This screenshot was taken before the "Words to expect" box was added: notice the misspelled names, which that box fixes.*

## Three ways to listen
- **This computer's audio** – captures whatever the computer is playing. No cables or extra drivers needed. (The voice is captured even if your volume is low, but not if the app playing it is muted.)
  - **Windows:** pick which speakers or headphones to record.
  - **Mac:** record **All system audio**, or **Only** one app (for example *Only Safari*), so notification sounds from other apps stay out of the transcript.
- **Microphone** – for a voice playing on another device in the room.
- **Audio file** – transcribes an .mp3, .wav, .m4a, .mp4 and similar, with a progress bar.

## Getting it running on Windows
You need **Python 3.9 or newer** from python.org (tick "Add Python to PATH" when installing).

- **Quick start:** double-click `run.bat`. The first run installs what it needs.
- **Standalone app:** double-click `build_exe.bat`. After a few minutes you'll have `dist\VoiceToWord\VoiceToWord.exe` — copy that folder to any Windows PC, no Python needed there.

## Getting it running on a Mac
Needs **macOS 13 (Ventura) or later**, on Apple Silicon or Intel.

**Ready-made app:** every change to this project is built automatically on GitHub. Open the [latest successful CI run](https://github.com/mrbags/voice-to-word/actions/workflows/ci.yml?query=branch%3Amain+is%3Asuccess), download **VoiceToWord-mac** under *Artifacts*, unzip it and drag **VoiceToWord** into Applications. This build is for Apple Silicon Macs. It isn't notarized by Apple, so the first time you open it, **right-click (or Control-click) the app and choose Open**, then **Open** again.

**From source** (also works on Intel Macs):
1. Install **Python 3.9+** from [python.org](https://www.python.org/downloads/macos/) (or `brew install python-tk@3.12`).
2. Install Apple's developer tools if you don't have them: `xcode-select --install`.
3. Double-click `run.command`. The first run installs the packages and compiles the small audio-capture helper.

To make your own app instead, run `./build_mac.sh`. You'll get `dist/VoiceToWord.app`.

### Mac permissions
- **Screen & System Audio Recording** – needed for *This computer's audio*. macOS treats recording the computer's sound like recording the screen, but Voice-to-Word only takes the audio (the picture it has to accept is 2×2 pixels and is thrown away). The first time you press Start, macOS asks; if you said no, open **System Settings → Privacy & Security → Screen & System Audio Recording**, turn on **VoiceToWord** (or **Terminal**, if you started it with `run.command`), then quit and reopen it.
- **Microphone** – needed only for *Microphone* mode. macOS asks the first time.

## Getting it on an Android phone
Needs **Android 10 or later**.

1. On your phone, open **[the latest Android release](https://github.com/mrbags/voice-to-word/releases/tag/android-latest)** and tap **VoiceToWord.apk**.
2. Open the downloaded file. Android asks whether to allow your browser to install apps: allow it, go back, and tap **Install**. (Google Play Protect may say it doesn't recognise the app, because it isn't from the Play Store: choose **Install anyway**.)
3. Open **Voice-to-Word**.

The phone app works like the desktop one, with the same three sources:
- **Phone audio** – records what other apps play, such as a web page read aloud. When you press Start, Android asks to share your screen: choose **Start**. Only the sound is used, never the picture. Then switch to the app that's speaking; Voice-to-Word keeps listening in the background, with a notification you can use to stop it.
- **Microphone** – for a voice playing on another device nearby.
- **Audio file** – pick a recording, or **Share** one to Voice-to-Word from another app.

The first time you press Start, it downloads the speech model you picked (60 MB for *Balanced*; Wi-Fi recommended). Everything after that happens on the phone, offline. Transcripts are saved in **Documents/Voice-to-Word**; tap **Open** to view one in Word or Google Docs, or **Share** to send it.

Limits of Phone audio: Android only lets apps record media, game and similar sounds, and apps can opt out of being recorded (some streaming and calling apps do). Phone calls are never included. If an app's voice isn't picked up, use **Microphone** mode instead.

Updating: until a private signing key is set up for the project (see [android/signing/README.md](android/signing/README.md)), uninstall the old version before installing a newer one.

## The speech model
The first time you press Start, the app downloads the speech model you picked (about 75 MB for *base.en*, 250 MB for *small.en*, 770 MB for *medium.en*). After that it works without internet. On Windows the models are kept in a `models` folder beside the app; on a Mac, in `~/Library/Application Support/Voice-to-Word`.

## Using it
1. Pick the source and device (your usual speakers, or all system audio on a Mac, are pre-selected).
2. Pick an accuracy level. *small.en* is the best balance on most computers; use *base.en* on older laptops if text falls behind the voice.
3. Choose where to save.
4. Optional: in **Words to expect**, list any names or unusual terms, separated by commas (see below).
5. Press **Start listening** and play the voice.
6. Press **Stop** when done, then **Open document**.

Text appears live in the window and the .docx is saved after every sentence, so nothing is lost if the computer shuts down. A pause of more than 2 seconds starts a new paragraph. Tick *Add timestamps* to prefix each paragraph with the time it started.

If the document is open in Word while the app is writing, Word locks the file — the app warns you and catches up once you close it.

## Getting names right: "Words to expect"
Whisper spells words it doesn't know the way they sound, so names come out as "Kehind Wiley" or "Jacob Jordines". Type the names you expect into **Words to expect**, for example `Kehinde Wiley, Nasher, Jacob Jordaens`, and Whisper will use those spellings. The list is remembered for next time. Clear the box when you move on to a different subject.

## Tips
- Computer voices are very clean, so even *base.en* is usually near-perfect. Use *large-v3* for non-English voices.
- For a very long recording, saving it to a file first and using **Audio file** mode is faster than real time.
- On a Mac, choose **Only** the app that's speaking, so alert sounds and other apps' audio don't end up in the transcript.

## How the code is organised
- `voice_to_word.py` – the app, commented throughout. In order:
  - **DocWriter** builds the Word document and saves it after every sentence.
  - **Segmenter** splits live audio into sentences by detecting pauses.
  - **WindowsCapture**, **MacSystemCapture** and **SoundDeviceCapture** read live audio; **list_devices** finds what can be recorded.
  - **App** is the window. Its background threads capture audio and run the Whisper model.
- `android/` – the Android app, written in Kotlin. It uses the same pause detection, "Words to expect" hint and Word output as the desktop app, and runs Whisper on the phone through [whisper.cpp](https://github.com/ggml-org/whisper.cpp).
- `mac/syscap.swift` – the Mac audio-capture helper. It records system audio with Apple's ScreenCaptureKit and streams it to the app.
- `tests/` – automated tests (`python -m unittest discover -s tests`) and an end-to-end transcription check. GitHub runs them on Windows, macOS, Linux and an Android emulator for every change.

## Author
Created by Danny M. Byers, [Native Thought](https://www.nativethought.com).

## Credits
The macOS audio capture follows the approach of [FluidVoice](https://github.com/altic-dev/FluidVoice) by Altic (GPLv3), which records meetings with ScreenCaptureKit. Speech recognition uses OpenAI's Whisper models (MIT) through [faster-whisper](https://github.com/SYSTRAN/faster-whisper) (MIT) on computers and [whisper.cpp](https://github.com/ggml-org/whisper.cpp) (MIT) on Android.

## License
Copyright (C) 2026 Danny M. Byers, Native Thought.

This program is free software: you can redistribute it and/or modify it under the terms of the **GNU General Public License**, either version 3 of the License or (at your option) any later version. It is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY. See [LICENSE](LICENSE) for the full text.

Versions released before December 2026 were published under the MIT License, and copies obtained under those terms remain under it.

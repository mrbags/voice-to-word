"""
End-to-end check: open the real app window, transcribe some speech, and check
the Word document contains the expected words.

Two modes:

  File mode - transcribe an audio file in "Audio file" mode:
    python tests/transcribe_check.py AUDIO_FILE "EXPECTED PHRASE" [...]

  Live mode - record "This computer's audio" while a command speaks aloud
  (for example the Mac's `say`), exactly as a person would use the app:
    python tests/transcribe_check.py --live "say Hello there" "EXPECTED PHRASE" [...]
        [--device "All system audio"]

Options for both: [--words "A, B"] [--model base.en]

Exits with code 0 if every expected phrase is found (ignoring case), 1 if not.
The automated checks on GitHub use it with a sentence spoken by the Mac's own
`say` voice, which is exactly the kind of computer voice the app is for.

Note: the first run downloads the chosen speech model (base.en is ~75 MB).
"""

import argparse
import os
import subprocess
import sys
import tempfile
import time

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import voice_to_word as v  # noqa: E402
import tkinter as tk       # noqa: E402
from docx import Document  # noqa: E402


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("audio", help="audio file, or with --live the command that speaks")
    ap.add_argument("--live", action="store_true",
                    help="record this computer's audio while running the command")
    ap.add_argument("--device", default=None,
                    help="with --live: which entry of the device list to record (default: the pre-selected one)")
    ap.add_argument("expected", nargs="+")
    ap.add_argument("--words", default="")
    ap.add_argument("--model", default="base.en")
    ap.add_argument("--timeout", type=float, default=600)
    args = ap.parse_args()

    # Pop-up dialogs would wait for a click forever: print them instead.
    v.messagebox.showerror = lambda *a: print("ERROR DIALOG:", *a, flush=True)
    v.messagebox.showwarning = lambda *a: print("WARNING DIALOG:", *a, flush=True)

    out_path = os.path.join(tempfile.mkdtemp(), "check.docx")
    root = tk.Tk()
    app = v.App(root)
    root.update()

    def pump(seconds):
        """Keep the window responsive for a while."""
        end = time.time() + seconds
        while time.time() < end:
            root.update()
            time.sleep(0.05)

    # Fill in the window exactly as a person would, then press Start.
    if args.live:
        app.source.set("loopback")
        app._on_source_change()
        print("Devices offered:", [d["name"] for d in app.devices])
        if args.device:
            names = [d["name"] for d in app.devices]
            if args.device not in names:
                print(f"FAIL: '{args.device}' is not offered")
                return 1
            app.device_combo.current(names.index(args.device))
        print("Recording:", app.device_combo.get())
    else:
        app.source.set("file")
        app._on_source_change()
        app.file_var.set(os.path.abspath(args.audio))
    app.out_var.set(out_path)
    app.model_var.set(args.model)
    app.words_var.set(args.words)
    app._start()

    start = time.time()
    if args.live:
        # Wait until the app says it is listening (the model loads first),
        # speak, give it a moment to hear the final pause, then press Stop.
        while not app.status_var.get().startswith("Listening") and app.running \
                and time.time() - start < args.timeout:
            pump(0.2)
        print("Status before speaking:", app.status_var.get())
        if app.running:
            speaker = subprocess.Popen(args.audio, shell=True)
            while speaker.poll() is None:
                pump(0.2)
            pump(3)
            app._stop()

    # Keep the window responsive until the transcription finishes.
    while (app.running or time.time() - start < 1) and time.time() - start < args.timeout:
        pump(0.05)
    root.update()
    status = app.status_var.get()
    root.destroy()

    print("Status:", status)
    if not os.path.exists(out_path):
        print("FAIL: no document was written")
        return 1
    text = " ".join(p.text for p in Document(out_path).paragraphs[2:])
    print("Transcript:", text)
    missing = [e for e in args.expected if e.lower() not in text.lower()]
    if missing:
        print("FAIL: missing", missing)
        return 1
    print("PASS")
    return 0


if __name__ == "__main__":
    sys.exit(main())

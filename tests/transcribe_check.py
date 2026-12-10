"""
End-to-end check: open the real app window, transcribe an audio file in
"Audio file" mode, and check the Word document contains the expected words.

Usage:
    python tests/transcribe_check.py AUDIO_FILE "EXPECTED PHRASE" [...] [--words "A, B"] [--model base.en]

Exits with code 0 if every expected phrase is found (ignoring case), 1 if not.
The automated checks on GitHub use it with a sentence spoken by the Mac's own
`say` voice, which is exactly the kind of computer voice the app is for.

Note: the first run downloads the chosen speech model (base.en is ~75 MB).
"""

import argparse
import os
import sys
import tempfile
import time

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import voice_to_word as v  # noqa: E402
import tkinter as tk       # noqa: E402
from docx import Document  # noqa: E402


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("audio")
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

    # Fill in the window exactly as a person would, then press Start.
    app.source.set("file")
    app._on_source_change()
    app.file_var.set(os.path.abspath(args.audio))
    app.out_var.set(out_path)
    app.model_var.set(args.model)
    app.words_var.set(args.words)
    app._start()

    # Keep the window responsive until the transcription finishes.
    start = time.time()
    while (app.running or time.time() - start < 1) and time.time() - start < args.timeout:
        root.update()
        time.sleep(0.05)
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

"""
Automated tests for Voice-to-Word Transcriber.

Run from the project folder with:   python -m unittest discover -s tests -v

They cover the parts that don't need real sound hardware:
  * the Segmenter that splits live audio at pauses,
  * the Word document writer,
  * the audio conversion helpers,
  * the macOS capture code, driven by a stand-in for the syscap helper
    (so it can be tested on any Mac or Linux machine, without Screen
    Recording permission).

A real end-to-end transcription check lives in tests/transcribe_check.py.
"""

import os
import queue
import stat
import sys
import tempfile
import textwrap
import time
import unittest

import numpy as np

# Import the app from the folder above this one.
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import voice_to_word as v  # noqa: E402


def tone(seconds, rate=48000):
    """A loud 220 Hz tone: stands in for speech in the Segmenter tests."""
    t = np.arange(int(rate * seconds)) / rate
    return (0.2 * np.sin(2 * np.pi * 220 * t)).astype(np.float32)


def quiet(seconds, rate=48000):
    """Faint background noise: stands in for a pause."""
    return np.random.default_rng(0).normal(0, 0.0005, int(rate * seconds)).astype(np.float32)


class SegmenterTests(unittest.TestCase):
    def run_segmenter(self, chunks):
        found = []
        seg = v.Segmenter(48000, lambda audio, new_para, start: found.append(
            (round(len(audio) / v.TARGET_SR, 2), new_para, round(start, 2))))
        for chunk in chunks:
            for i in range(0, len(chunk), 2400):   # feed 50 ms at a time, like a sound card
                seg.feed(chunk[i:i + 2400])
        seg.flush()
        return found

    def test_splits_at_pauses_and_starts_paragraphs_after_long_gaps(self):
        found = self.run_segmenter([quiet(1), tone(2), quiet(1), tone(1.5), quiet(3), tone(3), quiet(1)])
        self.assertEqual(len(found), 3)
        self.assertTrue(found[0][1])     # first utterance: new paragraph
        self.assertFalse(found[1][1])    # 1 s pause: same paragraph
        self.assertTrue(found[2][1])     # 3 s pause: new paragraph
        self.assertAlmostEqual(found[0][2], 0.72, delta=0.1)   # starts ~1 s in (minus pre-roll)

    def test_long_speech_is_cut_before_whisper_limit(self):
        found = self.run_segmenter([tone(40), quiet(1)])
        self.assertGreaterEqual(len(found), 2)
        for length, _, _ in found:
            self.assertLessEqual(length, 30)

    def test_clicks_are_ignored(self):
        self.assertEqual(self.run_segmenter([quiet(1), tone(0.1), quiet(2)]), [])


class DocWriterTests(unittest.TestCase):
    def test_paragraphs_and_timestamps(self):
        from docx import Document
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, "t.docx")
            w = v.DocWriter(path, "Transcript", timestamps=True)
            w.add("Hello there.", True, "00:01")
            w.add("More words.", False)
            w.add("New paragraph.", True, "00:09")
            paras = [p.text for p in Document(path).paragraphs]
        self.assertEqual(paras[0], "Transcript")
        self.assertEqual(paras[2:], ["[00:01] Hello there. More words.", "[00:09] New paragraph."])


class AudioHelperTests(unittest.TestCase):
    def test_stereo_int16_to_mono_float(self):
        stereo = np.array([1000, 3000, -2000, -4000], dtype=np.int16).tobytes()
        mono = v.to_mono_float(stereo, 2)
        np.testing.assert_allclose(mono, [2000 / 32768, -3000 / 32768], rtol=1e-6)

    def test_resample_length(self):
        self.assertEqual(len(v.resample(np.zeros(48000, np.float32), 48000)), 16000)

    def test_fmt_clock(self):
        self.assertEqual(v.fmt_clock(65), "01:05")
        self.assertEqual(v.fmt_clock(3725), "1:02:05")


@unittest.skipIf(os.name == "nt", "the stand-in helper is a POSIX script")
class MacCaptureProtocolTests(unittest.TestCase):
    """Drive MacSystemCapture and the app list with a fake syscap helper that
    follows the same rules as the real one (see mac/syscap.swift)."""

    FAKE_HELPER = textwrap.dedent('''\
        #!{python}
        import sys, time
        args = sys.argv[1:]
        mode = open({mode_file!r}).read().strip()
        if args[:1] == ["--list-apps"]:
            print('[{{"bundle_id": "com.apple.Safari", "name": "Safari", "pid": 42}}]')
            sys.exit(0)
        if mode == "denied":
            sys.stderr.write("Screen Recording permission is needed.\\n"); sys.exit(3)
        with open({args_file!r}, "w") as f:
            f.write(" ".join(args))
        sys.stderr.write("READY 48000 1\\n"); sys.stderr.flush()
        chunk = (1000).to_bytes(2, "little", signed=True) * 2400   # 50 ms of audio
        for _ in range(10):
            sys.stdout.buffer.write(chunk); sys.stdout.buffer.flush(); time.sleep(0.01)
        if mode == "dies":
            sys.stderr.write("Capture stopped: the display was disconnected.\\n"); sys.exit(4)
        time.sleep(30)
        ''')

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        d = self.tmp.name
        self.mode_file = os.path.join(d, "mode")
        self.args_file = os.path.join(d, "args")
        helper = os.path.join(d, "syscap")
        with open(helper, "w") as f:
            f.write(self.FAKE_HELPER.format(python=sys.executable, mode_file=self.mode_file,
                                            args_file=self.args_file))
        os.chmod(helper, os.stat(helper).st_mode | stat.S_IEXEC)
        self._orig = v.find_mac_helper
        v.find_mac_helper = lambda: helper

    def tearDown(self):
        v.find_mac_helper = self._orig
        self.tmp.cleanup()

    def set_mode(self, mode):
        with open(self.mode_file, "w") as f:
            f.write(mode)

    def test_streams_audio_and_passes_app_choice(self):
        self.set_mode("ok")
        q = queue.Queue()
        cap = v.MacSystemCapture({"bundle_id": "com.apple.Safari"}, q)
        try:
            data = b""
            deadline = time.time() + 5
            while len(data) < 4800 * 10 and time.time() < deadline:
                try:
                    data += q.get(timeout=0.5)
                except queue.Empty:
                    pass
            self.assertEqual(len(data), 4800 * 10)                 # every byte arrived
            self.assertEqual((cap.rate, cap.channels), (48000, 1))
            self.assertIsNone(cap.error())                          # still running
            with open(self.args_file) as f:
                self.assertEqual(f.read(), "--app com.apple.Safari")
        finally:
            cap.stop()
        self.assertIsNotNone(cap.proc.poll())                       # helper has gone

    def test_permission_error_is_reported(self):
        self.set_mode("denied")
        with self.assertRaisesRegex(RuntimeError, "Screen Recording permission"):
            v.MacSystemCapture({"bundle_id": None}, queue.Queue())

    def test_helper_dying_midway_is_noticed(self):
        self.set_mode("dies")
        cap = v.MacSystemCapture({"bundle_id": None}, queue.Queue())
        deadline = time.time() + 5
        while cap.error() is None and time.time() < deadline:
            time.sleep(0.05)
        self.assertIn("display was disconnected", cap.error() or "")

    def test_app_list(self):
        self.set_mode("ok")
        devices, idx = v._list_mac_sources()
        self.assertEqual(idx, 0)
        self.assertEqual([d["name"] for d in devices], ["All system audio", "Only Safari"])
        self.assertEqual(devices[1]["bundle_id"], "com.apple.Safari")
        self.assertTrue(all(d["backend"] == "mac-system" for d in devices))


if __name__ == "__main__":
    unittest.main()

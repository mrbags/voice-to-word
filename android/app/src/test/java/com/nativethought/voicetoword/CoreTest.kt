// Part of Voice-to-Word Transcriber. GPLv3 or later; see the LICENSE file.
//
// Plain unit tests (run on the build computer, no phone needed) for the
// parts that don't touch Android: the Segmenter, the Word writer and the
// transcription pipeline. They mirror tests/test_app.py in the desktop app.

package com.nativethought.voicetoword

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random
import java.util.zip.ZipInputStream
import kotlin.math.PI
import kotlin.math.sin

class SegmenterTest {
    private val rate = 48_000

    /** A loud 220 Hz tone: stands in for speech. */
    private fun tone(seconds: Double) = FloatArray((rate * seconds).toInt()) {
        (0.2 * sin(2 * PI * 220 * it / rate)).toFloat()
    }

    /** Faint background noise: stands in for a pause. */
    private fun quiet(seconds: Double): FloatArray {
        val r = Random(0)
        return FloatArray((rate * seconds).toInt()) { (r.nextGaussian() * 0.0005).toFloat() }
    }

    private fun run(vararg chunks: FloatArray): List<Utterance> {
        val found = ArrayList<Utterance>()
        val seg = Segmenter(rate) { found.add(it) }
        for (c in chunks) {
            var i = 0
            while (i < c.size) {   // 50 ms at a time, like a sound card
                val n = minOf(2400, c.size - i)
                seg.feed(c.copyOfRange(i, i + n))
                i += n
            }
        }
        seg.flush()
        return found
    }

    @Test fun splitsAtPausesAndStartsParagraphsAfterLongGaps() {
        val u = run(quiet(1.0), tone(2.0), quiet(1.0), tone(1.5), quiet(3.0), tone(3.0), quiet(1.0))
        assertEquals(3, u.size)
        assertTrue(u[0].newParagraph)
        assertFalse(u[1].newParagraph)   // 1 s pause: same paragraph
        assertTrue(u[2].newParagraph)    // 3 s pause: new paragraph
        assertEquals(0.72, u[0].startSeconds, 0.1)
    }

    @Test fun outputIs16kHz() {
        val u = run(quiet(1.0), tone(2.0), quiet(1.0))
        // ~2 s of speech + pre-roll + trailing pause, at 16 kHz.
        assertEquals(3.0, u[0].audio.size / 16_000.0, 0.1)
    }

    @Test fun longSpeechIsCutBeforeWhisperLimit() {
        val u = run(tone(40.0), quiet(1.0))
        assertTrue(u.size >= 2)
        for (x in u) assertTrue(x.audio.size / 16_000.0 <= 30.0)
    }

    @Test fun clicksAreIgnored() {
        assertEquals(0, run(quiet(1.0), tone(0.1), quiet(2.0)).size)
    }

    @Test fun silenceWhenDeviceSendsNothingEndsUtterance() {
        val found = ArrayList<Utterance>()
        val seg = Segmenter(rate) { found.add(it) }
        seg.feed(quiet(1.0)); seg.feed(tone(1.0))
        seg.feedSilence(1.0)               // device went quiet
        assertEquals(1, found.size)
    }

    @Test fun formatClock() {
        assertEquals("01:05", formatClock(65.0))
        assertEquals("1:02:05", formatClock(3725.0))
    }
}

class DocxWriterTest {
    private fun entries(bytes: ByteArray): Map<String, String> {
        val out = HashMap<String, String>()
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                out[e.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        return out
    }

    @Test fun writesParagraphsTimestampsAndEscapes() {
        val w = DocxWriter("Transcript", "Transcribed today", timestamps = true)
        w.add("Hello there.", true, "00:01")
        w.add("More words.", false)
        w.add("Fish & chips <cheap>.", true, "00:09")
        val buf = ByteArrayOutputStream()
        w.save(buf)
        val files = entries(buf.toByteArray())
        assertEquals(
            setOf("[Content_Types].xml", "_rels/.rels", "word/_rels/document.xml.rels",
                  "word/styles.xml", "word/document.xml"),
            files.keys)
        val doc = files.getValue("word/document.xml")
        assertTrue(doc.contains("[00:01] "))
        assertTrue(doc.contains("Hello there. More words."))
        assertTrue(doc.contains("Fish &amp; chips &lt;cheap&gt;."))
        assertEquals("Hello there. More words.\n\nFish & chips <cheap>.", w.plainText)

        // Leave a copy for the check that opens it with python-docx
        // (tests run from the app folder, so this is app/build/test-docx/).
        File("build/test-docx").apply { mkdirs() }.resolve("unit.docx").writeBytes(buf.toByteArray())
    }

    @Test fun noTimestampsWhenOff() {
        val w = DocxWriter("T", "S", timestamps = false)
        w.add("Hi.", true, "00:01")
        val buf = ByteArrayOutputStream(); w.save(buf)
        assertFalse(entries(buf.toByteArray()).getValue("word/document.xml").contains("[00:01]"))
    }
}

class PipelineTest {
    @Test fun glossaryFormatting() {
        assertEquals("Glossary: Kehinde Wiley, Nasher.",
            TranscriptionPipeline.glossaryFor(" Kehinde Wiley ,Nasher,, "))
        assertEquals("", TranscriptionPipeline.glossaryFor("  , "))
    }

    @Test fun promptCarriesGlossaryAndTail() {
        val prompts = ArrayList<String?>()
        val texts = ArrayList<String>()
        val replies = ArrayDeque(listOf("First sentence.", "", "Second one."))
        val p = TranscriptionPipeline({ _, prompt -> prompts.add(prompt); replies.removeFirst() },
            "Nasher") { t, _, _ -> texts.add(t) }
        repeat(3) { p.process(Utterance(FloatArray(10), true, 0.0)) }
        assertEquals(listOf("First sentence.", "Second one."), texts)   // empty result skipped
        assertEquals("Glossary: Nasher.", prompts[0])
        assertEquals("Glossary: Nasher. First sentence.", prompts[1])
    }

    @Test fun nearMissesOfExpectedWordsAreCorrected() {
        val terms = listOf("Kehinde Wiley", "Nasher", "Jacob Jordaens")
        fun fix(t: String) = TranscriptionPipeline.correctSpellings(t, terms)
        // The emulator's actual output with Android's voice:
        assertEquals("St. John the Baptist II, by Kehinde Wiley, is in the collection of the Nasher Museum of Art.",
            fix("St. John the Baptist II, by Kehinde Wiley, is in the collection of the Nashier Museum of Art."))
        assertEquals("by Kehinde Wiley, the artist", fix("by Kehinde Wily, the artist"))
        assertEquals("the artist Jacob Jordaens.", fix("the artist Jacob Jordans."))
        assertEquals("(Nasher)", fix("(Nashir)"))
    }

    @Test fun ordinaryWordsAreLeftAlone() {
        val terms = listOf("Nasher", "Kehinde Wiley", "Ann")
        fun fix(t: String) = TranscriptionPipeline.correctSpellings(t, terms)
        assertEquals("Put it in the washer.", fix("Put it in the washer."))     // different first letter
        assertEquals("The nastier one.", fix("The nastier one."))               // 2 letters off
        assertEquals("And then and.", fix("And then and."))                     // term too short
        assertEquals("Kevin Wilson came.", fix("Kevin Wilson came."))           // too different
        assertEquals("", fix(""))
    }

    @Test fun pipelineAppliesCorrections() {
        val texts = ArrayList<String>()
        TranscriptionPipeline({ _, _ -> "the Nashier Museum" }, "Nasher") { t, _, _ -> texts.add(t) }
            .process(Utterance(FloatArray(1), true, 0.0))
        assertEquals(listOf("the Nasher Museum"), texts)
    }

    @Test fun noPromptWithoutWordsOrHistory() {
        var seen: String? = "unset"
        TranscriptionPipeline({ _, prompt -> seen = prompt; null }, "") { _, _, _ -> }
            .process(Utterance(FloatArray(1), true, 0.0))
        assertEquals(null, seen)
    }
}

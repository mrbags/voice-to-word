// Part of Voice-to-Word Transcriber. GPLv3 or later; see the LICENSE file.
//
// Tests that run on a real phone or the Android emulator. A computer voice
// reads a sentence with unusual names and the transcript is checked, as the
// desktop app's checks do. The voice is Android's own text-to-speech (what
// "read aloud" apps use) when the device has one, otherwise a recording of
// the espeak-ng voice:
//
//  * fileModeThroughTheService - "Audio file" mode, end to end through the
//    real background service: decoding, the speech model download, Whisper,
//    and the Word document saved in Documents/Voice-to-Word.
//  * phoneAudioWhilePlaying - "Phone audio" mode: accepts Android's consent
//    prompt, plays the recording out loud and transcribes what the phone
//    played.
//
// The first run downloads the "Balanced" speech model (60 MB).

package com.nativethought.voicetoword

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import java.util.zip.ZipInputStream

@RunWith(AndroidJUnit4::class)
class OnPhoneTest {

    companion object {
        const val SENTENCE = "Saint John the Baptist the second, by Kehinde Wiley, is in the collection " +
            "of the Nasher Museum of Art. The pose comes from a painting by the Flemish artist Jacob Jordaens."
        const val WORDS = "Kehinde Wiley, Nasher, Jacob Jordaens"
        val model = WhisperModel.BASE_EN
        private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

        @BeforeClass @JvmStatic fun downloadModel() {
            ModelStore.ensure(context, model, onProgress = {}, cancelled = { false })
        }
    }

    @get:Rule val permissions: GrantPermissionRule = if (Build.VERSION.SDK_INT >= 33)
        GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
    else GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)

    /** Android's text-to-speech voice, or null if this device has none. */
    private fun systemVoice(): TextToSpeech? {
        val ready = CountDownLatch(1)
        var ok = false
        lateinit var tts: TextToSpeech
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            tts = TextToSpeech(context) { status -> ok = status == TextToSpeech.SUCCESS; ready.countDown() }
        }
        ready.await(20, TimeUnit.SECONDS)
        if (!ok || tts.setLanguage(Locale.US) < TextToSpeech.LANG_AVAILABLE) {
            tts.shutdown(); return null
        }
        println("Voice: Android text-to-speech (${tts.defaultEngine})")
        return tts
    }

    /** Run one TextToSpeech job and wait for it to finish. */
    private fun runTts(tts: TextToSpeech, job: (String) -> Int) {
        val finished = CountDownLatch(1)
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { finished.countDown() }
            @Deprecated("Deprecated in Java") override fun onError(id: String?) { finished.countDown() }
        })
        assertEquals(TextToSpeech.SUCCESS, job("sentence"))
        assertTrue("text-to-speech didn't finish", finished.await(60, TimeUnit.SECONDS))
    }

    /** The expected words: espeak's voice is too robotic for "Kehinde" to be reliable. */
    private var expected = listOf("Kehinde Wiley", "Nasher Museum", "Jordaens")

    /** A recording of the sentence: made by Android's voice if possible, else espeak's. */
    private fun recording(): File {
        systemVoice()?.let { tts ->
            val f = File(context.cacheDir, "computer_voice_tts.wav")
            runTts(tts) { id -> tts.synthesizeToFile(SENTENCE, null, f, id) }
            tts.shutdown()
            if (f.length() > 10_000) return f
        }
        println("Voice: espeak-ng recording")
        expected = listOf("Nasher Museum", "Jordaens")
        val f = File(context.cacheDir, "computer_voice.wav")
        InstrumentationRegistry.getInstrumentation().context.assets.open("computer_voice.wav").use { input ->
            f.outputStream().use { input.copyTo(it) }
        }
        return f
    }

    /** Wait until the session reaches [phase] (or fails), up to [seconds]. */
    private fun waitFor(phase: Phase, seconds: Int): SessionState {
        val end = System.currentTimeMillis() + seconds * 1000L
        while (System.currentTimeMillis() < end) {
            val s = Session.state.value
            if (s.phase == phase || s.phase == Phase.ERROR) return s
            Thread.sleep(200)
        }
        return Session.state.value
    }

    /** Text of word/document.xml inside the saved .docx. */
    private fun documentXml(uri: Uri): String {
        context.contentResolver.openInputStream(uri)!!.use { raw ->
            ZipInputStream(raw).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    if (e.name == "word/document.xml") return zip.readBytes().toString(Charsets.UTF_8)
                }
            }
        }
        error("no word/document.xml")
    }

    private fun checkTranscript(s: SessionState) {
        println("Status: ${s.status}")
        println("Transcript: ${s.transcript}")
        assertEquals("session ended with: ${s.status}", Phase.DONE, s.phase)
        for (e in expected) assertTrue("missing '$e' in: ${s.transcript}", s.transcript.contains(e, ignoreCase = true))
        val uri = assertNotNullAndGet(s.documentUri)
        val xml = documentXml(uri)
        assertTrue("document lacks the text", xml.contains("Nasher Museum"))
        assertTrue(s.documentLabel.startsWith("Documents/Voice-to-Word/"))
    }

    private fun <T> assertNotNullAndGet(v: T?): T { assertNotNull(v); return v!! }

    @Test fun fileModeThroughTheService() {
        val f = recording()
        TranscriptionService.start(context, Source.FILE, model, WORDS, timestamps = true,
            file = Uri.fromFile(f), fileName = "computer_voice.wav")
        waitFor(Phase.RUNNING, 60)
        checkTranscript(waitFor(Phase.DONE, 300))
        assertTrue(Session.state.value.documentLabel.endsWith("computer_voice - transcript.docx") ||
            Session.state.value.documentLabel.contains("computer_voice - transcript"))
    }

    @Test fun phoneAudioWhilePlaying() {
        // 1. Get Android's consent, pressing its "Start" button like a person would.
        ProjectionRequestActivity.resultCode = null
        context.startActivity(Intent(context, ProjectionRequestActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val start = Pattern.compile("(?i)(start now|start recording|start|share screen|start sharing)")
        val button = device.wait(Until.findObject(By.text(start).clickable(true)), 15_000)
            ?: device.wait(Until.findObject(By.text(start)), 5_000)
        assertNotNull("couldn't find the consent button", button)
        button.click()
        val end = System.currentTimeMillis() + 15_000
        while (ProjectionRequestActivity.resultCode == null && System.currentTimeMillis() < end) Thread.sleep(100)
        assertEquals(Activity.RESULT_OK, ProjectionRequestActivity.resultCode)

        // 2. Start listening to the phone's audio.
        TranscriptionService.start(context, Source.PHONE, model, WORDS, timestamps = false,
            projectionCode = ProjectionRequestActivity.resultCode!!,
            projectionData = ProjectionRequestActivity.resultData)
        val running = waitFor(Phase.RUNNING, 60)
        assertEquals("didn't start: ${running.status}", Phase.RUNNING, running.phase)

        // 3. Read the sentence aloud with Android's voice, as a "read aloud"
        //    app would (or play the espeak recording if there's no voice).
        val tts = systemVoice()
        if (tts != null) {
            runTts(tts) { id -> tts.speak(SENTENCE, TextToSpeech.QUEUE_FLUSH, null, id) }
            tts.shutdown()
        } else {
            val file = recording()
            val player = MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                setDataSource(file.path)
                prepare()
            }
            val playing = CountDownLatch(1)
            player.setOnCompletionListener { playing.countDown() }
            player.start()
            playing.await(60, TimeUnit.SECONDS)
            player.release()
        }
        Thread.sleep(3000)   // let it hear the final pause

        // 4. Stop, and check what it heard.
        TranscriptionService.stop(context)
        checkTranscript(waitFor(Phase.DONE, 300))
    }
}

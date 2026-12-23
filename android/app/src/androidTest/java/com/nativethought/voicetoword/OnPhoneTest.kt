// Part of Voice-to-Word Transcriber. GPLv3 or later; see the LICENSE file.
//
// Tests that run on a real phone or the Android emulator. They use a
// recording of a computer voice (espeak-ng) reading a sentence with unusual
// names, and check the transcript, as the desktop app's checks do:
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
import java.util.regex.Pattern
import java.util.zip.ZipInputStream

@RunWith(AndroidJUnit4::class)
class OnPhoneTest {

    companion object {
        const val WORDS = "Kehinde Wiley, Nasher, Jacob Jordaens"
        val EXPECTED = listOf("Kehinde Wiley", "Nasher Museum", "Jordaens")
        val model = WhisperModel.BASE_EN
        private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

        @BeforeClass @JvmStatic fun downloadModel() {
            ModelStore.ensure(context, model, onProgress = {}, cancelled = { false })
        }
    }

    @get:Rule val permissions: GrantPermissionRule = if (Build.VERSION.SDK_INT >= 33)
        GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
    else GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)

    /** Copy the test recording somewhere the app can read it. */
    private fun recording(): File {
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
        for (e in EXPECTED) assertTrue("missing '$e' in: ${s.transcript}", s.transcript.contains(e, ignoreCase = true))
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

        // 3. Play the computer voice out loud, as a media app would.
        val player = MediaPlayer().apply {
            setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            setDataSource(recording().path)
            prepare()
        }
        val playing = java.util.concurrent.CountDownLatch(1)
        player.setOnCompletionListener { playing.countDown() }
        player.start()
        playing.await(60, java.util.concurrent.TimeUnit.SECONDS)
        player.release()
        Thread.sleep(3000)   // let it hear the final pause

        // 4. Stop, and check what it heard.
        TranscriptionService.stop(context)
        checkTranscript(waitFor(Phase.DONE, 300))
    }
}
